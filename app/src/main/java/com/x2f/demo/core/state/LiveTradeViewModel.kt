package com.x2f.demo.core.state

import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import com.x2f.demo.core.crypto.Ed25519RulingVerifier
import com.x2f.demo.core.crypto.JcaEd25519RulingVerifier
import com.x2f.demo.core.escrow.EscrowWalletEngine
import com.x2f.demo.core.escrow.SignTxResult
import com.x2f.demo.core.network.ChatEnvelopeDto
import com.x2f.demo.core.network.TradeEventRequest
import com.x2f.demo.core.network.TradeViewDto
import com.x2f.demo.core.network.X2fApiEndpoints
import com.x2f.demo.core.network.X2fApiException
import com.x2f.demo.core.network.X2fEventStream
import com.x2f.demo.core.network.X2fLiveEvent
import com.x2f.demo.core.network.X2fStreamSignal
import com.x2f.demo.core.network.X2fStreamState
import com.x2f.demo.core.security.CosignDecision
import com.x2f.demo.core.security.EscrowOutcome
import com.x2f.demo.core.security.PayoutOutput
import com.x2f.demo.core.security.RulingStatementCheck
import com.x2f.demo.core.security.VerifiedRuling
import com.x2f.demo.core.security.evaluateCosign
import com.x2f.demo.core.security.normalizeTradeCode
import com.x2f.demo.core.security.shouldPromptPayoutConfirmation
import com.x2f.demo.core.security.toVerifiedRuling
import com.x2f.demo.core.security.verifyRulingStatement
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.filterNotNull
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.serialization.json.JsonObject

/*
 * The live trade room for one trade code: REST state (apps/api/src/trades/routes.ts), the trade's
 * chat, Mark Paid and Release, kept fresh by the live stream (apps/api/src/events/routes.ts).
 *
 * Server truth this follows:
 *  - Stream events are hints with no replay: every [X2fStreamSignal.Resync] reloads the trade, its
 *    chat and (while disputed) the ruling statement from REST.
 *  - `POST /v1/trades/:code/events` takes `{ type }`, plus `fiatCents` (a decimal string) on
 *    `mark-paid` only; the answer is the trade after the event.
 *  - A release is the seller's `release-started` followed by this device's signature (web
 *    SellerConfirm.tsx); the buyer co-signs the seller-built set. A dispute payout is co-signed only
 *    against the moderation service's statement verified on this device (RulingStatementVerifier).
 *
 * Security invariants (CLAUDE.md, apps/web/src/escrow/runtime.ts):
 *  - Nothing is released unless [evaluateCosign] allows it for this device's own facts
 *    ([LiveTradeEscrowSource]); the check runs before any request or signature.
 *  - The API's dispute fields are never enough: only a statement verified against the pinned
 *    `modSigningPublic`, this trade and this device's escrow address becomes a [VerifiedRuling].
 *  - The payout-confirmation prompt is [shouldPromptPayoutConfirmation]'s: never under a verified
 *    seller ruling that does not pay the buyer.
 *  - Nothing here is written to disk; payout addresses stay inside [LiveTradeEscrowSource] and are
 *    never put in [LiveTradeUiState].
 */

// ---------------------------------------------------------------------------------------------
// Seams
// ---------------------------------------------------------------------------------------------

/** What the room reads from the process's live stream ([X2fEventStream]; a fake in tests). */
interface LiveTradeEventSource {
    val state: StateFlow<X2fStreamState>
    val signals: Flow<X2fStreamSignal>
    val resync: StateFlow<X2fStreamSignal.Resync?>
}

/** The process's [X2fEventStream] as a [LiveTradeEventSource]. The room never starts or stops it. */
fun X2fEventStream.asLiveTradeEventSource(): LiveTradeEventSource {
    val stream = this
    return object : LiveTradeEventSource {
        override val state: StateFlow<X2fStreamState> get() = stream.state
        override val signals: Flow<X2fStreamSignal> get() = stream.signals
        override val resync: StateFlow<X2fStreamSignal.Resync?> get() = stream.resync
    }
}

/**
 * The trade's end-to-end encrypted chat: envelopes are sealed and opened on the device (the server
 * stores them opaque, chat/routes.ts).
 */
interface LiveChatCodec {
    /** The envelope to post for [text] in [chat] (at most 16 KiB once encoded). */
    suspend fun seal(chat: String, text: String): JsonObject

    /** The plain text of [envelope], or null when this device cannot open or verify it. */
    suspend fun open(chat: String, envelope: ChatEnvelopeDto): String?
}

/** This device's own escrow facts for a trade: never taken from the API. */
data class LocalEscrowFacts(
    /** The 2-of-3 address this device's own party derived (`make_multisig`). */
    val escrowAddress: String,
    /** The buyer's payout or the seller's refund address, as held in KeystoreVault. */
    val ownPayoutAddress: String,
    /** Whether [ownPayoutAddress] is cryptographically pinned on this device for this trade. */
    val payoutPinned: Boolean,
    /** The winner of the first ruling this device recorded for the trade, if any (no winner flips). */
    val firstRecordedWinner: String? = null,
)

/** A settlement transaction waiting for this device's signature. */
data class UnsignedSettlement(val outputs: List<PayoutOutput>, val unsignedTxHex: String)

/** The device-side escrow store (keys, pinned payout, multisig session). */
interface LiveTradeEscrowSource {
    /** This device's facts for [tradeCode] in [role], or null when it holds no escrow for it. */
    suspend fun localFacts(tradeCode: String, role: String): LocalEscrowFacts?

    /** The settlement of [outcome] this device's wallet built or received, or null when there is none yet. */
    suspend fun pendingSettlement(tradeCode: String, outcome: EscrowOutcome): UnsignedSettlement?

    /** Hands this device's signature on to the multisig session (the other signer, then broadcast). */
    suspend fun handOff(tradeCode: String, outcome: EscrowOutcome, signed: SignTxResult.Signed)
}

// ---------------------------------------------------------------------------------------------
// State
// ---------------------------------------------------------------------------------------------

/** Why the session cannot go on without the user (from the stream or a REST answer). */
sealed interface LiveSessionProblem {
    /** 401. [needsSessionProof]: renew the device-bound cookie rather than log in again. */
    data class LoggedOut(val errorCode: String?, val needsSessionProof: Boolean) : LiveSessionProblem

    /** 403 that no retry resolves ([X2fStreamState.TERMINAL_403_CODES]): the account must act first. */
    data class Blocked(val httpStatus: Int, val errorCode: String) : LiveSessionProblem
}

/** The dispute ruling as this device sees it. */
sealed interface RulingCheck {
    /** No dispute, or no statement served yet. */
    data object None : RulingCheck

    /** A statement exists but this device holds no escrow to check it against. */
    data object NoLocalEscrow : RulingCheck

    /** Verified against the pinned key, this trade and this device's escrow address. */
    data class Verified(val ruling: VerifiedRuling) : RulingCheck

    /** Refused ([RulingStatementCheck.Refused.reason], or `amount-out-of-range`): never co-signed against. */
    data class Refused(val reason: String) : RulingCheck
}

/** One chat envelope as shown. [text] is null when this device could not open it. */
data class LiveChatMessage(
    val id: String,
    val senderRole: String,
    val mine: Boolean,
    val at: String,
    val text: String?,
    /** True for the caller's private moderator lane (`to` set). */
    val privateLane: Boolean,
)

enum class LiveTradeAction { MARK_PAID, SEND_CHAT, RELEASE }

/** Whether Release can go ahead now, by the same check [LiveTradeViewModel.release] runs. */
sealed interface ReleaseGate {
    data class Ready(val outcome: EscrowOutcome) : ReleaseGate
    data class Blocked(val reason: String) : ReleaseGate
}

data class LiveTradeUiState(
    val tradeCode: String,
    val loading: Boolean = true,
    val trade: TradeViewDto? = null,
    val chatId: String? = null,
    val messages: List<LiveChatMessage> = emptyList(),
    val stream: X2fStreamState = X2fStreamState.Idle,
    val sessionProblem: LiveSessionProblem? = null,
    val ruling: RulingCheck = RulingCheck.None,
    val releaseGate: ReleaseGate = ReleaseGate.Blocked("not-loaded"),
    /** Ask the buyer to confirm and pin the payout address before anything pays it. */
    val promptPayoutConfirmation: Boolean = false,
    val busy: LiveTradeAction? = null,
    /** The last refused or failed action or load, as an API error code or a local reason. */
    val lastError: String? = null,
    val lastTxHash: String? = null,
) {
    /** The buyer marks paid once the escrow is secured (the machine refuses it elsewhere). */
    val canMarkPaid: Boolean get() = trade?.role == ROLE_BUYER && trade.state == "secured" && sessionProblem == null
}

sealed interface LiveActionResult {
    data object Done : LiveActionResult

    /** Nothing was sent or signed. */
    data class Refused(val reason: String) : LiveActionResult

    /** The API refused or could not be reached. */
    data class Failed(val code: String) : LiveActionResult
}

private const val ROLE_BUYER = "buyer"
private const val ROLE_SELLER = "seller"
private val RELEASE_STATES = setOf("secured", "paid", "settling")
private val CENTS = Regex("^(0|[1-9][0-9]{0,17})$")
private const val MAX_ENVELOPE_PAGES = 50

// ---------------------------------------------------------------------------------------------
// ViewModel
// ---------------------------------------------------------------------------------------------

/**
 * @param modSigningPublicHex the pinned moderation Ed25519 key (64 lower-case hex, build config).
 * @param scope where the room's collectors and actions run; null uses [viewModelScope].
 */
class LiveTradeViewModel(
    tradeCode: String,
    private val api: X2fApiEndpoints,
    private val events: LiveTradeEventSource,
    private val wallet: EscrowWalletEngine,
    private val escrow: LiveTradeEscrowSource,
    private val chatCodec: LiveChatCodec,
    private val modSigningPublicHex: String,
    private val rulingVerifier: Ed25519RulingVerifier = JcaEd25519RulingVerifier(),
    scope: CoroutineScope? = null,
) : ViewModel() {

    private val code = tradeCode.trim()
    private val scope: CoroutineScope = scope ?: viewModelScope

    private val _state = MutableStateFlow(LiveTradeUiState(tradeCode = code))
    val state: StateFlow<LiveTradeUiState> = _state.asStateFlow()

    private val loadLock = Mutex()
    private val chatLock = Mutex()
    private val actionLock = Mutex()
    private var lastEnvelopeId: String? = null
    private var handledResync: Long = events.resync.value?.connection ?: Long.MIN_VALUE

    /** From the stream (cleared when it leaves its terminal state) and from REST (cleared by a successful load). */
    @Volatile private var streamProblem: LiveSessionProblem? = null
    @Volatile private var restProblem: LiveSessionProblem? = null

    init {
        this.scope.launch { reload() }
        this.scope.launch {
            events.state.collect { s ->
                streamProblem = problemOf(s)
                _state.update { it.copy(stream = s, sessionProblem = streamProblem ?: restProblem) }
            }
        }
        this.scope.launch {
            events.resync.filterNotNull().collect { r ->
                if (r.connection != handledResync) {
                    handledResync = r.connection
                    reload()
                }
            }
        }
        this.scope.launch {
            events.signals.collect { signal -> if (signal is X2fStreamSignal.Event) onLiveEvent(signal.event) }
        }
    }

    // ----- UI entry points (fire and forget) ------------------------------------------------

    fun refresh() {
        scope.launch { reload() }
    }

    fun onMarkPaid(fiatCents: String) {
        scope.launch { markPaid(fiatCents) }
    }

    fun onSendChat(text: String) {
        scope.launch { sendChat(text) }
    }

    fun onRelease() {
        scope.launch { release() }
    }

    // ----- Loading --------------------------------------------------------------------------

    /** Reloads the trade, the chat (new envelopes) and, while disputed, the ruling statement. */
    suspend fun reload() {
        loadLock.withLock {
            val trade = try {
                api.trades.get(code)
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                fail(e)
                _state.update { it.copy(loading = false) }
                return
            }
            restProblem = null
            _state.update { it.copy(trade = trade, loading = false, lastError = null, sessionProblem = streamProblem) }
            loadChat()
            updateEscrowView(trade)
        }
    }

    private suspend fun reloadTradeOnly() {
        loadLock.withLock {
            val trade = try {
                api.trades.get(code)
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                fail(e)
                return
            }
            _state.update { it.copy(trade = trade) }
            updateEscrowView(trade)
        }
    }

    private suspend fun loadChat() {
        chatLock.withLock {
            try {
                val chat = _state.value.chatId ?: api.chat.forTrade(code).chat.also { id ->
                    _state.update { it.copy(chatId = id) }
                }
                val myRole = _state.value.trade?.role
                var pages = 0
                while (pages++ < MAX_ENVELOPE_PAGES) {
                    val page = api.chat.envelopes(chat, after = lastEnvelopeId)
                    if (page.envelopes.isEmpty()) break
                    val decoded = page.envelopes.map { env ->
                        LiveChatMessage(
                            id = env.id,
                            senderRole = env.senderRole,
                            mine = env.senderRole == myRole,
                            at = env.at,
                            text = runCatching { chatCodec.open(chat, env) }.getOrNull(),
                            privateLane = env.to != null,
                        )
                    }
                    lastEnvelopeId = page.envelopes.last().id
                    _state.update { s ->
                        val known = s.messages.mapTo(HashSet()) { it.id }
                        s.copy(messages = s.messages + decoded.filter { it.id !in known })
                    }
                    if (!page.more) break
                }
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                fail(e)
            }
        }
    }

    /** The ruling check, the payout prompt and the release gate, from this device's own facts. */
    private suspend fun updateEscrowView(trade: TradeViewDto) {
        val facts = runCatching { escrow.localFacts(code, trade.role) }.getOrNull()
        val ruling = checkRuling(trade, facts)
        val verified = (ruling as? RulingCheck.Verified)?.ruling
        val prompt = facts != null && shouldPromptPayoutConfirmation(
            ownRole = trade.role,
            ownPayoutAddress = facts.ownPayoutAddress,
            payoutPinned = facts.payoutPinned,
            ruling = verified,
        )
        val gate = when (val plan = plan(trade, facts, verified)) {
            is Plan.No -> ReleaseGate.Blocked(plan.reason)
            is Plan.Go -> ReleaseGate.Ready(plan.outcome)
        }
        _state.update { it.copy(ruling = ruling, promptPayoutConfirmation = prompt, releaseGate = gate) }
    }

    private suspend fun checkRuling(trade: TradeViewDto, facts: LocalEscrowFacts?): RulingCheck {
        if (trade.state != "disputed" && trade.dispute == null) return RulingCheck.None
        // A ruling verified once for this escrow is kept (the web keeps the first one too).
        val current = _state.value.ruling
        if (current is RulingCheck.Verified && facts != null && current.ruling.escrowAddress == facts.escrowAddress) return current
        val served = try {
            api.trades.rulingStatement(code)
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            fail(e)
            return current.takeIf { it is RulingCheck.Verified } ?: RulingCheck.None
        } ?: return RulingCheck.None
        if (facts == null) return RulingCheck.NoLocalEscrow
        return when (
            val check = verifyRulingStatement(
                statement = served.statement,
                sig = served.sig,
                modSigningPublicHex = modSigningPublicHex,
                expectTrade = code,
                expectEscrowAddress = facts.escrowAddress,
                verifier = rulingVerifier,
            )
        ) {
            is RulingStatementCheck.Refused -> RulingCheck.Refused(check.reason)
            is RulingStatementCheck.Ok -> check.statement.toVerifiedRuling(code, facts.escrowAddress)
                ?.let { RulingCheck.Verified(it) } ?: RulingCheck.Refused("amount-out-of-range")
        }
    }

    // ----- Live events ----------------------------------------------------------------------

    private suspend fun onLiveEvent(event: X2fLiveEvent) {
        when (event) {
            is X2fLiveEvent.Trade -> if (sameTrade(event.code)) reloadTradeOnly()
            is X2fLiveEvent.Accepted -> if (sameTrade(event.code)) reloadTradeOnly()
            is X2fLiveEvent.ModeratorJoined -> if (sameTrade(event.code)) reloadTradeOnly()
            is X2fLiveEvent.ProofRequested -> if (sameTrade(event.code)) reloadTradeOnly()
            is X2fLiveEvent.Chat -> if (event.chat == _state.value.chatId) loadChat()
            else -> Unit
        }
    }

    private fun sameTrade(other: String): Boolean {
        val a = normalizeTradeCode(other) ?: other.trim().uppercase()
        val b = normalizeTradeCode(code) ?: code.uppercase()
        return a == b
    }

    // ----- Actions --------------------------------------------------------------------------

    /**
     * The buyer's "I've paid": `{ type: "mark-paid", fiatCents }`, only for exactly the total the
     * loaded trade shows (a grown trade is re-read first). 409 `total-changed`, `wrong-state` and
     * `too-early` re-read the trade.
     */
    suspend fun markPaid(fiatCents: String): LiveActionResult = action(LiveTradeAction.MARK_PAID) {
        val trade = _state.value.trade ?: return@action LiveActionResult.Refused("not-loaded")
        if (trade.role != ROLE_BUYER) return@action LiveActionResult.Refused("not-buyer")
        if (!CENTS.matches(fiatCents)) return@action LiveActionResult.Refused("bad-total")
        if (fiatCents != trade.fiatCents) return@action LiveActionResult.Refused("total-changed")
        try {
            val next = api.trades.postEvent(code, TradeEventRequest(type = "mark-paid", fiatCents = fiatCents))
            _state.update { it.copy(trade = next) }
            updateEscrowView(next)
            LiveActionResult.Done
        } catch (e: X2fApiException) {
            fail(e)
            if (e.status == 409) reloadTradeOnly()
            LiveActionResult.Failed(e.error.code)
        }
    }

    /** Seals [text] on the device and posts it to the trade's chat, then reads new envelopes. */
    suspend fun sendChat(text: String): LiveActionResult = action(LiveTradeAction.SEND_CHAT) {
        val body = text.trim()
        if (body.isEmpty()) return@action LiveActionResult.Refused("empty")
        val chat = _state.value.chatId ?: run {
            loadChat()
            _state.value.chatId
        } ?: return@action LiveActionResult.Refused("no-chat")
        try {
            api.chat.postEnvelope(chat, chatCodec.seal(chat, body))
        } catch (e: X2fApiException) {
            fail(e)
            return@action LiveActionResult.Failed(e.error.code)
        }
        loadChat()
        LiveActionResult.Done
    }

    /**
     * Release (or a verified dispute payout). [evaluateCosign] runs first on this device's own facts
     * and settlement; on a refusal nothing is posted and nothing is signed. The seller's plain
     * release posts `release-started` before signing (web SellerConfirm.tsx); the wallet engine
     * re-checks the same policy before it signs.
     */
    suspend fun release(): LiveActionResult = action(LiveTradeAction.RELEASE) {
        val trade = _state.value.trade ?: return@action LiveActionResult.Refused("not-loaded")
        val facts = runCatching { escrow.localFacts(code, trade.role) }.getOrNull()
        val ruling = (_state.value.ruling as? RulingCheck.Verified)?.ruling
        val go = when (val plan = plan(trade, facts, ruling)) {
            is Plan.No -> {
                _state.update { it.copy(releaseGate = ReleaseGate.Blocked(plan.reason), lastError = plan.reason) }
                return@action LiveActionResult.Refused(plan.reason)
            }
            is Plan.Go -> plan
        }
        if (go.outcome == EscrowOutcome.RELEASE && trade.role == ROLE_SELLER && trade.state != "settling") {
            try {
                val next = api.trades.postEvent(code, TradeEventRequest(type = "release-started"))
                _state.update { it.copy(trade = next) }
            } catch (e: X2fApiException) {
                fail(e)
                return@action LiveActionResult.Failed(e.error.code)
            }
        }
        val signed = wallet.cosignTransaction(
            tradeCode = code,
            escrowAddress = go.facts.escrowAddress,
            outcome = go.outcome,
            ownRole = trade.role,
            ownPayoutAddress = go.facts.ownPayoutAddress,
            payoutPinned = go.facts.payoutPinned,
            outputs = go.settlement.outputs,
            ruling = go.ruling,
            firstRecordedWinner = go.facts.firstRecordedWinner,
            unsignedTxHex = go.settlement.unsignedTxHex,
        )
        when (signed) {
            is SignTxResult.Refused -> {
                _state.update { it.copy(releaseGate = ReleaseGate.Blocked(signed.reason), lastError = signed.reason) }
                LiveActionResult.Refused(signed.reason)
            }
            is SignTxResult.Signed -> {
                escrow.handOff(code, go.outcome, signed)
                _state.update { it.copy(lastTxHash = signed.txHash, lastError = null) }
                reloadTradeOnly()
                LiveActionResult.Done
            }
        }
    }

    private sealed interface Plan {
        data class No(val reason: String) : Plan
        data class Go(
            val outcome: EscrowOutcome,
            val facts: LocalEscrowFacts,
            val settlement: UnsignedSettlement,
            val ruling: VerifiedRuling?,
        ) : Plan
    }

    /** The outcome this device may co-sign now, checked by [evaluateCosign], or why not. */
    private suspend fun plan(trade: TradeViewDto, facts: LocalEscrowFacts?, ruling: VerifiedRuling?): Plan {
        if (_state.value.sessionProblem != null) return Plan.No("session")
        if (trade.role != ROLE_BUYER && trade.role != ROLE_SELLER) return Plan.No("invalid-role")
        val outcome = when {
            trade.state == "disputed" -> when (ruling?.winner) {
                ROLE_BUYER -> EscrowOutcome.DISPUTE_BUYER
                ROLE_SELLER -> EscrowOutcome.DISPUTE_SELLER
                else -> return Plan.No("missing-ruling")
            }
            trade.state in RELEASE_STATES -> EscrowOutcome.RELEASE
            else -> return Plan.No("wrong-state")
        }
        if (outcome == EscrowOutcome.RELEASE && trade.role == ROLE_SELLER && trade.state != "settling" && !trade.releasable) {
            return Plan.No("not-releasable")
        }
        if (facts == null) return Plan.No("no-local-escrow")
        val settlement = runCatching { escrow.pendingSettlement(code, outcome) }.getOrNull()
            ?: return Plan.No("no-settlement")
        val decision = evaluateCosign(
            outcome = outcome,
            ownRole = trade.role,
            ownPayoutAddress = facts.ownPayoutAddress,
            payoutPinned = facts.payoutPinned,
            outputs = settlement.outputs,
            ruling = ruling,
            expectedTradeCode = code,
            expectedEscrowAddress = facts.escrowAddress,
            firstRecordedWinner = facts.firstRecordedWinner,
        )
        return when (decision) {
            is CosignDecision.Reject -> Plan.No(decision.reason)
            CosignDecision.Allow -> Plan.Go(outcome, facts, settlement, ruling)
        }
    }

    // ----- Helpers --------------------------------------------------------------------------

    private suspend fun action(kind: LiveTradeAction, block: suspend () -> LiveActionResult): LiveActionResult {
        if (!actionLock.tryLock()) return LiveActionResult.Refused("busy")
        _state.update { it.copy(busy = kind) }
        return try {
            val result = block()
            if (result is LiveActionResult.Refused) _state.update { it.copy(lastError = result.reason) }
            result
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            fail(e)
            LiveActionResult.Failed((e as? X2fApiException)?.error?.code ?: "network")
        } finally {
            _state.update { it.copy(busy = null) }
            actionLock.unlock()
        }
    }

    /** Records a failed request; a 401 or a terminal 403 becomes the session problem. */
    private fun fail(e: Exception) {
        val api = e as? X2fApiException
        api?.let { sessionProblemOf(it) }?.let { restProblem = it }
        _state.update {
            it.copy(
                lastError = api?.error?.code ?: "network",
                sessionProblem = streamProblem ?: restProblem,
            )
        }
    }

    private fun sessionProblemOf(e: X2fApiException): LiveSessionProblem? = when {
        e.status == 401 -> LiveSessionProblem.LoggedOut(e.error.code, e.error.code == X2fStreamState.SESSION_PROOF_REQUIRED)
        e.status == 403 && e.error.code in X2fStreamState.TERMINAL_403_CODES -> LiveSessionProblem.Blocked(403, e.error.code)
        else -> null
    }

    private fun problemOf(s: X2fStreamState): LiveSessionProblem? = when (s) {
        is X2fStreamState.LoggedOut -> LiveSessionProblem.LoggedOut(s.errorCode, s.needsSessionProof)
        is X2fStreamState.Blocked -> LiveSessionProblem.Blocked(s.httpStatus, s.errorCode)
        else -> null
    }
}
