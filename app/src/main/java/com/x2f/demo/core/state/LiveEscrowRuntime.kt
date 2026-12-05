package com.x2f.demo.core.state

import com.x2f.demo.core.crypto.AttestationSelf
import com.x2f.demo.core.crypto.AttestationVerdict
import com.x2f.demo.core.crypto.AttestationErrorCode
import com.x2f.demo.core.crypto.ChatIdentity
import com.x2f.demo.core.crypto.ChatProtocolV2
import com.x2f.demo.core.crypto.ChatRole
import com.x2f.demo.core.crypto.ChatSodium
import com.x2f.demo.core.crypto.ConfirmedDeal
import com.x2f.demo.core.crypto.ModAttestation
import com.x2f.demo.core.crypto.PayloadValue
import com.x2f.demo.core.crypto.VerifiedAttestation
import com.x2f.demo.core.escrow.ConfirmedTradeRecord
import com.x2f.demo.core.escrow.DerivedEscrowAddress
import com.x2f.demo.core.escrow.EscrowAddressCheck
import com.x2f.demo.core.escrow.EscrowEngineException
import com.x2f.demo.core.escrow.EscrowPartyChannel
import com.x2f.demo.core.escrow.EscrowSettlePolicy
import com.x2f.demo.core.escrow.EscrowTransport
import com.x2f.demo.core.escrow.EscrowWalletEngine
import com.x2f.demo.core.escrow.Funds
import com.x2f.demo.core.escrow.LocalEscrowException
import com.x2f.demo.core.escrow.LocalEscrowStore
import com.x2f.demo.core.escrow.MoneroNetwork
import com.x2f.demo.core.escrow.Outcome
import com.x2f.demo.core.escrow.PaidPayload
import com.x2f.demo.core.escrow.PartyError
import com.x2f.demo.core.escrow.PartyListener
import com.x2f.demo.core.escrow.PolicyContext
import com.x2f.demo.core.escrow.PolicyDeal
import com.x2f.demo.core.escrow.PolicyOwn
import com.x2f.demo.core.escrow.PolicyRuling
import com.x2f.demo.core.escrow.PolicySignedTerms
import com.x2f.demo.core.escrow.PolicyTakeDeal
import com.x2f.demo.core.escrow.PolicyTrade
import com.x2f.demo.core.escrow.SettledCheck
import com.x2f.demo.core.escrow.SettledExpected
import com.x2f.demo.core.escrow.SettledProof
import com.x2f.demo.core.escrow.partyHasCache
import com.x2f.demo.core.escrow.restoredForRun
import com.x2f.demo.core.escrow.SignalDeal
import com.x2f.demo.core.escrow.SignalType
import com.x2f.demo.core.escrow.SignalsChannel
import com.x2f.demo.core.escrow.SignalsListener
import com.x2f.demo.core.escrow.SignalsSession
import com.x2f.demo.core.escrow.SignalsStateStore
import com.x2f.demo.core.escrow.PartyState
import com.x2f.demo.core.escrow.PartyStateStore
import com.x2f.demo.core.escrow.SignalsVault
import com.x2f.demo.core.network.ChatAttestationDto
import com.x2f.demo.core.network.ChatIdentityRequest
import com.x2f.demo.core.network.RelayTransport
import com.x2f.demo.core.network.RulingStatementEnvelopeDto
import com.x2f.demo.core.network.TradeViewDto
import com.x2f.demo.core.network.X2fApiEndpoints
import com.x2f.demo.core.network.X2fApiException
import com.x2f.demo.core.security.AfterRefundStatementCheck
import com.x2f.demo.core.security.PayoutPinStore
import com.x2f.demo.core.security.verifyAfterRefundStatement
import com.x2f.demo.core.security.RulingStatementCheck
import com.x2f.demo.core.security.SettlementKind
import com.x2f.demo.core.security.SignedRecovery
import com.x2f.demo.core.security.normalizeTradeCode
import com.x2f.demo.core.security.verifyRulingStatement
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Deferred
import kotlinx.coroutines.Job
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import java.math.BigInteger
import java.util.Base64

/*
 * The live escrow runtime (Track 14): web apps/web/src/escrow/runtime.ts for one trade at a time, as far as
 * Android runs it. Per trade ([TradeEscrowRun]):
 *
 *   1. the trade identity: made once (seed in KeystoreVault, [EscrowRunStore]) and registered with its proof
 *      (`POST /v1/trades/:code/identity`; 409 identity-exists counts as registered);
 *   2. the moderation attestation: polled (`GET /v1/trades/:code/attestation`, 202 = pending; 409
 *      attestation-refused is `participants-mismatch`, 409 trade-closed stops quietly) and VERIFIED on this
 *      device ([ModAttestation.verifyAttestation]) against the pinned modSigningPublic, the trade this device
 *      confirmed, its own address, and the time to pay and method the trade view shows (the first time to pay
 *      that verified is kept). Kept as served and verified again on every start;
 *   3. the signals channel (trade.terms, trade.paid) and the multisig party
 *      ([EscrowPartyChannel.forAttestation], the selected wallet engine) on the relay
 *      ([EscrowTransportFactory]: RelayTransport wss in production), each resumed from its own store;
 *   4. once the party's ready() resolves: the derived address is checked and committed
 *      ([EscrowAddressCheck.commit] into [LocalEscrowStore]) and only then shown;
 *   5. a loop (every pollMs) that reads the trade view and this device's own funds(), grows the trade size by
 *      [EscrowSettlePolicy.deviceAmount] before paid, and settles only outcomes [EscrowSettlePolicy.cosignPolicy]
 *      allows: the release by agreement (the seller's tap builds it, the buyer co-signs it on its own as the web's
 *      autoKind), refunds the view asks for, and in a dispute ONLY the set a ruling statement verified on this
 *      device against modSigningPublic and this party's own derived escrow address fixes.
 *
 * Invariants kept 1:1 with the web: nothing pays the buyer unless its payout address is pinned here
 * ([PayoutPinStore], `PinnedPayout`); the buyer is asked to confirm it (`payoutToConfirm`) only while a payout
 * to it is still ahead: never on a closed or lapsed trade, never while settling anything but a release, and
 * never under a verified seller ruling that does not pay the buyer (round 1 or 2). The amount: the buyer fixes
 * it at its own "I've paid" tap; the seller only from the buyer's signed trade.paid; a release is bound to the
 * amount of the first release handed over. A stored intent goes back to the party first after a restart.
 *
 * The payment instructions (web `instructionsAttested`, Task 34 review I1): the view's method must be the attested
 * one and its text must hash to the attested `instructionsSha256`; a malformed value, or none once the escrow is
 * secured ([EscrowRunRecord.securedSeen], kept across restarts), is a mismatch. On a mismatch the status carries no
 * text, nothing is settled that tick (`view-mismatch`), and the buyer's "I've paid" is refused.
 *
 * After the close (web afterClose): the settled-without-device proof (its statement branch and legacy rule;
 * core/escrow/SettledProof.kt), the landed proof of an own settle (its intent, a refused rebind's prior, the intent a
 * ruling replaced), the emptied-elsewhere alarm, and the keep rule (30 days from closedSeenAt, then every store goes
 * once the escrow reads empty in a block and settled). The buyer's growth rebind before paid (gap 2) is ported too.
 * The buyer's cancel and the mutual cancel's accept (web act `buyer-cancel`, `propose-cancel-sign`) are taps like the
 * release: checked against a fresh view (web `fresh`, [viewSupports]) and saved before anything leaves (`trade.cancel`
 * for the buyer's cancel). Nothing is built for them before the policy allows it (a mutual cancel only once the trade
 * settles as one). Not ported: chat preparation.
 */

/** The API calls the escrow runtime makes. */
interface EscrowRuntimeApi {
    suspend fun trade(code: String): TradeViewDto

    /** Throws X2fApiException; 409 identity-exists is handled by the caller. */
    suspend fun registerIdentity(code: String, body: ChatIdentityRequest)

    suspend fun attestation(code: String): ChatAttestationDto

    suspend fun rulingStatement(code: String): RulingStatementEnvelopeDto?

    /** `GET /v1/trades/:code/after-refund-statement` (untrusted until verified here); null on 204. */
    suspend fun afterRefundStatement(code: String): RulingStatementEnvelopeDto?

    /** `GET /v1/trades/:code/settled-statement` (untrusted until verified here); null on 204. */
    suspend fun settledStatement(code: String): RulingStatementEnvelopeDto?
}

fun X2fApiEndpoints.asEscrowRuntimeApi(): EscrowRuntimeApi {
    val api = this
    return object : EscrowRuntimeApi {
        override suspend fun trade(code: String): TradeViewDto = api.trades.get(code)
        override suspend fun registerIdentity(code: String, body: ChatIdentityRequest) = api.trades.postIdentity(code, body)
        override suspend fun attestation(code: String): ChatAttestationDto = api.trades.attestation(code)
        override suspend fun rulingStatement(code: String): RulingStatementEnvelopeDto? = api.trades.rulingStatement(code)
        override suspend fun afterRefundStatement(code: String): RulingStatementEnvelopeDto? = api.trades.afterRefundStatement(code)
        override suspend fun settledStatement(code: String): RulingStatementEnvelopeDto? = api.trades.settledStatement(code)
    }
}

/** Opens a relay transport for one role on one channel (the web's `deps.transport`). */
fun interface EscrowTransportFactory {
    fun open(channel: String, role: ChatRole, me: ChatIdentity, scope: CoroutineScope): EscrowTransport

    companion object {
        /** RelayTransport (wss) to [relayUrl]. */
        fun relay(relayUrl: String) = EscrowTransportFactory { channel, role, me, scope -> RelayTransport(relayUrl, channel, role, me, scope) }
    }
}

/**
 * Web EscrowPhase. [SETTLED_WITHOUT_DEVICE]: closed by the other two parties in a way that needed nothing from this
 * device, and proven on it (core/escrow/SettledProof.kt). Not an error.
 */
enum class EscrowRunPhase { IDLE, REGISTERING, VERIFYING, SETTING_UP, READY, SIGNING, DONE, SETTLED_WITHOUT_DEVICE, ERROR }

/**
 * The view's payment instructions as last checked against the attestation (web runtime.ts `this.instructions`).
 * [text] is set ONLY when [ok]: a screen shows payment details from here, never from the trade view. [toString]
 * never shows the text.
 */
data class InstructionsCheck(val text: String?, val ok: Boolean) {
    override fun toString(): String = "InstructionsCheck(ok=$ok)"
}

/**
 * What the trade room shows of the run (web EscrowStatus). [escrowAddress] is ONLY the address this device's
 * own party derived, both peers confirmed and [EscrowAddressCheck] committed; [payoutToConfirm] the buyer's
 * payout while the prompt shows. [toString] shows neither.
 */
data class EscrowRunStatus(
    val phase: EscrowRunPhase = EscrowRunPhase.IDLE,
    /** `participants-mismatch`, `deal-mismatch`, `bad-record` (never retried), `escrow-failed`, or null. */
    val error: String? = null,
    val retryable: Boolean = false,
    /** Web EscrowRefusal, or null. */
    val refusal: String? = null,
    val role: String? = null,
    val escrowAddress: String? = null,
    /** funds().balance at the last reading. */
    val receivedAtomic: BigInteger? = null,
    /** The confirmed (>= 1) incoming sum at the last reading. */
    val confirmedAtomic: BigInteger? = null,
    /** The amount this device accepts for a release now, and its fiat total at the locked rate. */
    val amountAtomic: BigInteger? = null,
    val fiatCents: BigInteger? = null,
    val payoutToConfirm: String? = null,
    val paidRecorded: Boolean = false,
    val intentKind: String? = null,
    /** This device's part of the settle in flight is handed to the counterpart (party settleSent). */
    val handedOff: Boolean = false,
    /** The verified ruling's winner, or null. */
    val rulingWinner: String? = null,
    /**
     * The last 4 characters of this device's own address (its confirmed payout or refund address) when the ruling
     * statement this run verified pays it; null otherwise (none verified in this run, or it pays elsewhere).
     */
    val rulingPaysOwnEnd: String? = null,
    /** Null while the view carries no instructions (before the escrow is secured, or before any check ran). */
    val instructions: InstructionsCheck? = null,
    /**
     * Web EscrowStatus `restitution` (seller only): where an after-refund `seller-sends-xmr` ruling's payment goes and
     * how much, from the attested buyer payout and this device's own accepted amount, and only while the moderation
     * service's signed after-refund statement verified on this device for exactly that amount and address. Null: no
     * pay form.
     */
    val restitution: Restitution? = null,
    /** The moderator's attested time to pay (minutes), once this run verified the attestation; null before. */
    val attestedPayWindowMin: Int? = null,
    /**
     * The seller's funding (web TradeFund `planOf(escrow.deal, …)`): escrowPlan over the VERIFIED attested deal and the
     * seller's attested lien recovery and owed fee, set with [escrowAddress]; null for the buyer and before then.
     */
    val sellerFunding: SellerFundingFacts? = null,
    /**
     * The after-refund ruling in force as this device verified it (either role, Android): the outcome and round of the
     * moderation service's signed after-refund statement, verified here against the pinned key, this trade, this
     * device's own accepted amount and the attested buyer payout, and never of a round below the highest verified here.
     * Null: none verified (none served, refused, a lower round, or the amount or payout it was checked against changed).
     */
    val afterRefundRuling: VerifiedAfterRefund? = null,
) {
    /** Web EscrowStatus `paymentInstructions`: the text only when it is the attested one. */
    val paymentInstructions: String? get() = instructions?.takeIf { it.ok }?.text

    /** Web EscrowStatus `instructionsMismatch`: warn, never show the text. */
    val instructionsMismatch: Boolean get() = instructions != null && !instructions.ok

    override fun toString(): String = "EscrowRunStatus(phase=$phase, error=$error, refusal=$refusal, role=$role, ready=${escrowAddress != null}, intent=$intentKind)"
}

/** Web EscrowStatus `restitution`. [toString] shows neither the address nor the amount. */
data class Restitution(val address: String, val amountAtomic: BigInteger) {
    override fun toString(): String = "Restitution(<redacted>)"
}

/**
 * An after-refund ruling verified on this device: its outcome (AFTER_REFUND_OUTCOMES), round, and the XMR amount the
 * signed statement names (checked equal to this device's own accepted amount). [toString] leaves the amount out.
 */
data class VerifiedAfterRefund(val outcome: String, val round: Int, val amountAtomic: BigInteger) {
    override fun toString(): String = "VerifiedAfterRefund(outcome=$outcome, round=$round)"
}

/**
 * [LiveEscrowRuntime.open] after [LiveEscrowRuntime.shutdown]: the graph is closing, which says nothing about whether
 * this device holds the trade, so it is never the "no run here" answer (null).
 */
class EscrowRuntimeShutException : IllegalStateException("escrow: runtime shut down")

/** A tap on the trade room (web EscrowAction, the parts Android runs). */
sealed interface EscrowRunAction {
    /** The seller's release. */
    data object Release : EscrowRunAction

    /** The buyer's "I've paid" with the total it confirmed. */
    data class Paid(val fiatCents: BigInteger) : EscrowRunAction

    /**
     * Web act `buyer-cancel`: the buyer's own cancel before "I've paid". The intent is saved before `trade.cancel`
     * leaves, so a restart still builds the refund to the seller (the buyer builds it, the moderator co-signs).
     */
    data object BuyerCancel : EscrowRunAction

    /**
     * Web act `propose-cancel-sign`: accepting the seller's standing mutual-cancel proposal is saved on this device
     * first (escrow first, then the API's `accept-cancel`); it is built only once the trade settles as a mutual cancel.
     */
    data object ProposeCancelSign : EscrowRunAction

    /** The buyer confirmed [address] (as the prompt showed it) is its own wallet. */
    data class ConfirmPayout(val address: String) : EscrowRunAction {
        override fun toString(): String = "ConfirmPayout(<redacted>)"
    }

    /** Web act `build-refund` (seller): the refund the view now settles (`auto-refund`, or `lapse-refund` when lapsed). */
    data object BuildRefund : EscrowRunAction

    /** Web act `signal`: a user signal other than `trade.paid` (SellerRefundRuntime.kt). */
    data class Signal(val type: SignalType) : EscrowRunAction
}

/** A tap the run refused; [reason] is a fixed code (never secret text). */
class EscrowRunRefused(val reason: String) : Exception(reason)

/** What the room holds of a run. */
interface EscrowRunHandle {
    val status: StateFlow<EscrowRunStatus>

    /** Throws [EscrowRunRefused]. */
    suspend fun act(action: EscrowRunAction)
}

/** The room's way to the process's runs: [open] the run of a trade this device confirmed (null: none here), [close] it on teardown. */
interface EscrowRunSource {
    suspend fun open(code: String): EscrowRunHandle?

    fun close(code: String)
}

/** Everything a run needs (one set per process). */
class EscrowRuntimeDeps(
    val api: EscrowRuntimeApi,
    /** KeystoreVault (durable writes): the run record, the party state, the signals state. */
    val vault: SignalsVault,
    val localStore: LocalEscrowStore,
    val pins: PayoutPinStore,
    val engine: () -> EscrowWalletEngine,
    val transports: EscrowTransportFactory,
    val modSigningPublicHex: String,
    val feeWallets: FeeWallets,
    /** The network the build's wallets are made for (`-Px2f.moneroNetwork`): the derived escrow address must be its primary address. */
    val network: MoneroNetwork,
    val pollMs: Long = 5_000,
    val rulingPollMs: Long = 30_000,
    val partyResendMs: Long = 3_000,
    /**
     * Web `settledElsewhereMs`: how long a close by the other two parties that expects a settled statement may stay
     * unproven before it is escrow-failed (an integrity alarm, rechecked for SettledProof.RECHECK_WINDOW_MS).
     */
    val settledElsewhereMs: Long = 5 * 60 * 1000,
    val now: () -> Long = System::currentTimeMillis,
    val newSeed: () -> ByteArray = { ChatSodium.randomBytes(32) },
    /** Where runs work (verification, the party's steps, signals): never the main thread. */
    val dispatcher: CoroutineDispatcher = Dispatchers.Default,
    /** Where the vault is read and written. */
    val ioDispatcher: CoroutineDispatcher = Dispatchers.IO,
    /**
     * Web RuntimeDeps `prepareChat` (gap 9, TradeChatPrepare.kt): registers this device's identity for the trade's chat.
     * Called in the background once the trade identity is registered, tried again every [pollMs] while it throws, and
     * kept done in the record (`chatPrepared`). The escrow never waits on it. Null: a chat is attested only after both
     * traders opened it.
     */
    val prepareChat: (suspend (String) -> Unit)? = null,
) {
    override fun toString(): String = "EscrowRuntimeDeps"
}

/**
 * The process's escrow runs, one per trade code ([open] / [close]); [starter] is the trade start's hand-off
 * ([TradeEscrowStarter]). Runs live in children of [scope].
 */
class LiveEscrowRuntime(private val deps: EscrowRuntimeDeps, private val scope: CoroutineScope) : EscrowRunSource {
    /** The network the runs check escrow addresses against ([EscrowRuntimeDeps.network]). */
    val network: MoneroNetwork get() = deps.network

    private val lock = Mutex()

    /**
     * The latest run of each code, running or halting. A halting run stays here until a new one replaces it, so
     * [open] waits for its stop to finish first: never two parties on the same trade keys and party state.
     */
    private val runs = java.util.concurrent.ConcurrentHashMap<String, TradeEscrowRun>()

    /**
     * The running run of [code], starting it (resumed from its stores) when none runs. Null only when this device
     * confirmed no such trade; see [open].
     */
    override suspend fun open(code: String): TradeEscrowRun? = open(code, null)

    /**
     * The running run of [code], or a new one once the previous run's halt has fully finished (its party stopped
     * and its wallet closed). Never returns a run that is halting.
     *
     * Null is an answer: this device holds no confirmed trade for [code] (none, or a record that does not read:
     * LocalEscrowStore.readConfirmed). The room takes it for "no run here", which lets the local purge go on without
     * an integrity verdict, so nothing else may become null (PR #67 review B1): a vault that cannot be read right now
     * ([LocalEscrowException.UNAVAILABLE]) or any other failure is thrown, and the room asks again
     * (openEscrowRunRetrying). A runtime already shut down throws [EscrowRuntimeShutException], never null either.
     */
    suspend fun open(code: String, confirmed: ConfirmedTradeRecord?): TradeEscrowRun? = lock.withLock {
        val c = normalizeTradeCode(code) ?: return null
        if (shut) throw EscrowRuntimeShutException()
        runs[c]?.let { prev ->
            if (!prev.halted) return prev
            prev.awaitStopped()
        }
        // Throws UNAVAILABLE (and anything else) through: only "no record" is null.
        val rec = confirmed ?: withContext(deps.ioDispatcher) { deps.localStore.readConfirmed(c) } ?: return null
        if (rec.code != c) return null
        if (shut) throw EscrowRuntimeShutException()
        val parent = scope.coroutineContext[Job]
        TradeEscrowRun(
            c, rec, deps,
            CoroutineScope(scope.coroutineContext + SupervisorJob(parent) + deps.dispatcher),
            CoroutineScope(scope.coroutineContext + SupervisorJob(parent) + deps.dispatcher),
        ).also {
            runs[c] = it
            it.start()
            if (shut) it.beginHalt() // a shutdown that raced this open: the new run halts too
        }
    }

    /**
     * Stops the run of [code] (party.stop(), signals stop). It is halting from this call on (a later [open]
     * waits for the stop to finish and then starts a new run); the stop itself runs in the runtime's scope.
     */
    override fun close(code: String) {
        val c = normalizeTradeCode(code) ?: return
        runs[c]?.beginHalt()
    }

    @Volatile private var shut = false

    /** Begins halting every run (the graph's close) and refuses any later [open]; see [closeAll] to wait for them. */
    fun shutdown() {
        shut = true
        runs.values.forEach { it.beginHalt() }
    }

    /** Halts every run and waits until each one stopped. */
    suspend fun closeAll() {
        val all = runs.values.toList()
        withContext(NonCancellable) { all.map { it.beginHalt() }.forEach { it.join() } }
    }

    /**
     * The trade start's hand-off: starts the run of [code] from [confirmed] and returns once the trade identity
     * is registered (the attestation then needs the counterparty too, which may take long: the room shows the
     * rest). Throws when the run failed before that.
     */
    fun starter(): TradeEscrowStarter = TradeEscrowStarter { code, confirmed ->
        val run = open(code, confirmed) ?: throw IllegalStateException("escrow: not started")
        val s = run.status.first { it.phase == EscrowRunPhase.ERROR || it.phase.ordinal >= EscrowRunPhase.VERIFYING.ordinal }
        if (s.phase == EscrowRunPhase.ERROR) throw IllegalStateException("escrow: ${s.error}")
    }

    override fun toString(): String = "LiveEscrowRuntime"
}

/** One trade's run (web runtime.ts `Run`). Make it through [LiveEscrowRuntime]. */
class TradeEscrowRun internal constructor(
    val code: String,
    private val confirmed: ConfirmedTradeRecord,
    private val deps: EscrowRuntimeDeps,
    private val scope: CoroutineScope,
    /** Where the halt runs: outlives [scope] (which the halt cancels). */
    private val haltScope: CoroutineScope,
) : EscrowRunHandle {
    private val role: ChatRole = ChatRole.of(confirmed.role) ?: throw IllegalArgumentException("not a trader")
    private val runStore = EscrowRunStore(deps.vault)
    private val signalsStore = SignalsStateStore(deps.vault)
    private val _status = MutableStateFlow(EscrowRunStatus(role = confirmed.role))
    override val status: StateFlow<EscrowRunStatus> = _status.asStateFlow()

    private val saveLock = Mutex()
    private val tickLock = Mutex()
    private val recLock = Any()
    private lateinit var rec: EscrowRunRecord
    private var me: ChatIdentity? = null

    @Volatile var halted = false
        private set

    @Volatile private var attested: VerifiedAttestation? = null
    @Volatile private var channel: EscrowPartyChannel? = null
    @Volatile private var signals: SignalsChannel? = null
    @Volatile private var signalsSession: SignalsSession? = null
    @Volatile private var derived: DerivedEscrowAddress? = null
    @Volatile private var view: TradeViewDto? = null
    @Volatile private var pinned = false
    @Volatile private var ruling: VerifiedRulingRef? = null
    @Volatile private var rulingAskedAt: Long? = null
    @Volatile private var lastFunds: Funds? = null

    /** Web inRecheck(): an escrow-failed alarm for an unproven settlement is shown and still rechecked. */
    @Volatile private var alarm = false

    /** Web emptiedWhileSettling: device clock when the escrow was first seen emptied while this device's settle was open. */
    @Volatile private var emptiedWhileSettling: Long? = null

    /** The keep rules are met: the halt forgets the trade's stores, and nothing is saved after that. */
    @Volatile private var forgetting = false
    @Volatile private var forgotten = false

    /** Web statementWaitSince / settledAskedAt: when this run first judged the close, and last read the statement. */
    @Volatile private var statementWaitSince: Long? = null
    @Volatile private var settledAskedAt: Long? = null

    /** Web afterRefund / afterRefundAskedAt: the pay form's target, only while a statement verified here (seller). */
    @Volatile private var afterRefund: Restitution? = null
    @Volatile private var afterRefundAskedAt: Long? = null
    /** The verified after-refund ruling in force (either role), with the amount and payout it was verified against. */
    @Volatile private var afterRefundVerified: Pair<VerifiedAfterRefund, Restitution>? = null
    @Volatile private var refusal: String? = null
    /** Web priorHanded: resumePrior handed the saved prior release to this run's party (once per run). */
    @Volatile private var priorHanded = false
    /** The main loop's one waker ([poke]). */
    private val wake = kotlinx.coroutines.channels.Channel<Unit>(kotlinx.coroutines.channels.Channel.CONFLATED)

    /** Web `this.instructions`: the last check of the view's payment instructions; null while the view has none. */
    @Volatile private var instructions: InstructionsCheck? = null

    /**
     * Web `instructionsHashOk`: the hash check of a text, kept per text for this run (the attested terms do not
     * change once verified). Keyed by the exact text; at most [HASH_CACHE_MAX] entries, least recently used evicted
     * (insertion order, a hit moves to the end).
     */
    private val instructionsHashOk = LinkedHashMap<String, Boolean>()

    private val inflight = HashSet<String>()
    private val refused = HashSet<String>()
    private val exhausted = HashSet<String>()
    private val unbuildable = HashSet<String>()

    private class VerifiedRulingRef(val statement: RulingStatementEnvelopeDto, val winner: String, val paysTo: List<String>)

    private val deal = confirmed.deal
    private val takeAtomic = BigInteger(deal.takeAmountAtomic)
    private val centsPerXmr = BigInteger(deal.centsPerXmr)

    // ── lifecycle ────────────────────────────────────────────────────

    internal fun start() {
        scope.launch {
            try {
                run()
            } catch (e: CancellationException) {
                throw e
            } catch (e: LocalEscrowException) {
                // A stored record that cannot be read back is never retried into a fresh run (fail closed).
                if (!halted) fail(if (e.code == LocalEscrowException.BAD_RECORD) "bad-record" else "escrow-failed", retryable = e.code != LocalEscrowException.BAD_RECORD)
            } catch (_: Exception) {
                if (!halted) fail("escrow-failed", retryable = true)
            }
        }
    }

    @Volatile private var haltJob: Job? = null
    private val haltSync = Any()

    /**
     * Stops the run for good: [halted] at once (no step starts after this), then the party stops (its wallet
     * closes) and the signals stop in [haltScope]. Idempotent: the same job every time.
     */
    fun beginHalt(): Job = synchronized(haltSync) {
        haltJob ?: run {
            halted = true
            haltScope.launch(NonCancellable) {
                try {
                    // Taken under the lock [adopt] installs under: whatever was adopted is stopped here.
                    val (sig, ch) = synchronized(haltSync) { signals to channel }
                    sig?.stop()
                    ch?.stop()
                    if (forgetting) forgetStores()
                } finally {
                    scope.cancel()
                }
            }.also { haltJob = it }
        }
    }

    /**
     * Runs [install] (assign a started part to this run and start it) unless a halt has begun, under the halt's
     * lock: the halt job reads [channel] / [signals] only after taking that lock, so a part is either never
     * started or found and stopped by the halt. False when halted (the caller closes what it built).
     */
    private inline fun adopt(install: () -> Unit): Boolean = synchronized(haltSync) {
        if (halted) return false
        install()
        true
    }

    /** [beginHalt] and wait until the stop finished. */
    suspend fun halt() = beginHalt().join()

    /** Waits for a halt already begun to finish (nothing when none began). */
    internal suspend fun awaitStopped() {
        synchronized(haltSync) { haltJob }?.join()
    }

    private fun set(phase: EscrowRunPhase) {
        if (!halted && _status.value.phase != EscrowRunPhase.ERROR) _status.update { it.copy(phase = phase) }
    }

    private fun fail(code: String, retryable: Boolean = false) {
        // A failed run prompts for nothing (its prompt could be stale, and no payout goes ahead through it).
        _status.update { it.copy(phase = EscrowRunPhase.ERROR, error = code, retryable = retryable, payoutToConfirm = null) }
        beginHalt()
    }

    private fun mutate(change: (EscrowRunRecord) -> EscrowRunRecord): EscrowRunRecord = synchronized(recLock) { change(rec).also { rec = it } }

    private fun current(): EscrowRunRecord = synchronized(recLock) { rec }

    /** Tests only: the record in memory ([current]). */
    internal fun recordInMemory(): EscrowRunRecord = current()

    /** Tests only: a change to the record in memory, as the run's own code makes one ([mutate]: a settle's completion, a tick). */
    internal fun mutateInMemory(change: (EscrowRunRecord) -> EscrowRunRecord): EscrowRunRecord = mutate(change)

    private suspend fun persist() = saveLock.withLock {
        if (forgotten) return@withLock
        val snap = current()
        withContext(deps.ioDispatcher) { runStore.save(snap) }
        saved = snap
    }

    /**
     * Web act `save()` for a tap. Under [saveLock]: [apply] changes the record (so no other save, a signals seq or a
     * tick, can store the tap before the tap's own save does), and the record is saved. When that save fails, [undo]
     * gets the record now, as it was right before the tap, and right after it, and puts back the fields the tap set
     * (only those nobody changed meanwhile); the restored record is saved again behind it, a second failure ignored.
     * All of it runs before [saveLock] is let go, so no save queued behind the failed one ever stores a tap whose
     * message never left, and under [NonCancellable], so a cancelled caller never leaves a tap applied but not undone.
     * Throws the first failure.
     */
    private suspend fun persistTap(
        apply: (EscrowRunRecord) -> EscrowRunRecord,
        undo: (now: EscrowRunRecord, prior: EscrowRunRecord, mine: EscrowRunRecord) -> EscrowRunRecord,
    ) {
        tapSaveGate?.invoke()
        val failure: Exception = saveLock.withLock {
            withContext(NonCancellable) {
                var prior: EscrowRunRecord? = null
                val mine = mutate { r -> apply(r).also { prior = r } }
                if (forgotten) return@withContext null
                val snap = current()
                try {
                    withContext(deps.ioDispatcher) { runStore.save(snap) }
                    saved = snap
                    null
                } catch (e: Exception) {
                    val restored = mutate { undo(it, prior!!, mine) }
                    try {
                        withContext(deps.ioDispatcher) { runStore.save(restored) }
                        saved = restored
                    } catch (_: Exception) {
                        // The restored record holds no tap; the next save stores it.
                    }
                    e
                }
            }
        } ?: return
        tapSaveFailedGate?.invoke()
        throw failure
    }

    /** Tests only: runs once a settle the party finished is about to be marked done (a tap may land here). */
    @Volatile internal var settleDoneGate: (suspend () -> Unit)? = null

    /** Tests only: runs in [persistTap] before it takes [saveLock] (another save may run here). */
    @Volatile internal var tapSaveGate: (suspend () -> Unit)? = null

    /** Tests only: runs once a tap's failed save has let go of [saveLock], before the tap throws (a queued save runs). */
    @Volatile internal var tapSaveFailedGate: (suspend () -> Unit)? = null

    /**
     * Tests only (null in the app): awaited in a tick's release binding with the amount it would bind, after
     * priorTaken() and before mayRebindUp(), so a test can have the party take the rebound release in between (gap 2:
     * one rebind at a time, web mayRebindUp's `releasePrior` check). The tick holds [tickLock] meanwhile.
     */
    @Volatile internal var rebindGate: (suspend (BigInteger) -> Unit)? = null

    /**
     * The record as last stored. Web `doneUnsaved` (apps/web/src/escrow/runtime.ts on main: declared at L549, set
     * around the saves that make an intent `done` in settle() L1405-L1407 and afterClose() L1788/L1871, read by
     * refresh() L1483 `if (i?.done && !this.doneUnsaved) return this.set('done')`).
     * Android keeps the stored snapshot instead of a flag: [refresh] shows DONE only once the record holding that same
     * done intent is stored, never from memory before its save.
     *
     * Deliberately stricter than the web (not a web rule): [refresh] also shows SETTLED_WITHOUT_DEVICE only once the
     * record that says so is stored. The web's refresh() reads `settledWithoutDevice` from memory unguarded.
     */
    @Volatile private var saved: EscrowRunRecord? = null

    // ── the run (web run()) ──────────────────────────────────────────

    private suspend fun run() {
        val stored = runStore.load(code, confirmed.role) // bad-record throws: never a fresh identity over a lost one
        rec = stored ?: EscrowRunRecord(
            code = code,
            role = confirmed.role,
            identitySeed = Base64.getEncoder().encodeToString(deps.newSeed()),
            identityCreatedAt = deps.now(),
            sizeAtomic = deal.takeAmountAtomic,
            fundedSeen = false,
        ).also { r -> runStore.save(r) } // the identity is stored before it is ever registered
        saved = rec // as loaded or just stored
        // A forget that began and was cut short: finish it and nothing else (no party, no signals, no API call). The
        // party state may be gone already, so starting a party here would build a fresh one on a closed trade.
        if (current().forgetting) return forget()
        // Web run() (Plan 6 Task 18): a record restored from a backup runs only as restoredForRun makes it (a fresh
        // export/import round before any build or co-sign, both seqs past the lost device's, R26), stored before
        // anything else runs.
        if (stored?.restored == true) {
            rec = withContext(deps.ioDispatcher) { restoredForRun(deps.vault, stored) }
            saved = rec // as restoredForRun stored it
        }
        // N5: once the restored party stored its wallet's cache, an empty cache no longer opens (fail closed).
        if (current().restoredKeysOnly && withContext(deps.ioDispatcher) { partyHasCache(deps.vault, code) }) {
            mutate { it.copy(restoredKeysOnly = false) }
            persist()
        }
        // Web run(): a record stopped for good stays stopped; an escrow-failed alarm for an unproven settlement stays
        // shown, but the run goes on (read-only: [tickLocked] does nothing but the proof) for its recheck window.
        current().failed?.let { failed ->
            if (failed != "escrow-failed" || !SettledProof.rechecking(current().settledRecheckFrom, deps.now())) return fail(failed)
            raiseAlarm()
        }
        val identity = ChatIdentity.fromSeed(Base64.getDecoder().decode(current().identitySeed))
        me = identity

        if (!current().registered) {
            set(EscrowRunPhase.REGISTERING)
            val proof = ModAttestation.signIdentityProof(code, role, identity)
            while (!halted) {
                val ok = try {
                    deps.api.registerIdentity(code, ChatIdentityRequest(identity.signPublic, identity.boxPublic, proof))
                    true
                } catch (e: CancellationException) {
                    throw e
                } catch (e: X2fApiException) {
                    if (e.status == 409 && e.error.code == "identity-exists") true
                    else if (e.status == 409 && e.error.code == "identity-conflict") return fail("participants-mismatch")
                    else false
                } catch (_: Exception) {
                    false
                }
                if (ok) break
                delay(deps.pollMs)
            }
            if (halted) return
            mutate { it.copy(registered = true) }
            persist()
        }
        // Gap 9 (web runtime.ts): the trade's chat identity, in the background (never awaited: the escrow goes on). Marked
        // done in memory only: the run's next save keeps it; a run that ends before one simply asks again next time.
        deps.prepareChat?.let { ask ->
            if (!current().chatPrepared) {
                scope.launch {
                    if (prepareTradeChat(code, deps.api::trade, ask, deps.pollMs) { halted } && !halted) mutate { it.copy(chatPrepared = true) }
                }
            }
        }

        set(EscrowRunPhase.VERIFYING)
        var att: Pair<kotlinx.serialization.json.JsonObject, String>? = current().attestation?.let { a -> a to (current().sig ?: "") }
        while (att == null && !halted) {
            val got = try {
                deps.api.attestation(code)
            } catch (e: CancellationException) {
                throw e
            } catch (e: X2fApiException) {
                if (e.status == 409 && e.error.code == "attestation-refused") return fail("participants-mismatch")
                if (e.status == 409 && e.error.code == "trade-closed") return closedUnattested()
                null
            } catch (_: Exception) {
                null
            }
            val a = got?.attestation as? kotlinx.serialization.json.JsonObject
            if (got != null && !got.pending && a != null) att = a to (got.sig ?: "") else delay(deps.pollMs)
        }
        val (attestation, sig) = att ?: return
        val view0 = retrying { deps.api.trade(code) } ?: return
        val shown = view0.payWindowMin.takeIf { it > 0 } ?: return fail("deal-mismatch")
        val first = current().payWindowMin
        if (first != null && first != shown) return fail("deal-mismatch")
        val verdict = ModAttestation.verifyAttestation(
            attestation,
            sig,
            ModAttestation.attestationKeys(deps.modSigningPublicHex),
            AttestationSelf(
                trade = code,
                role = role,
                signPublic = identity.signPublic,
                boxPublic = identity.boxPublic,
                deal = ConfirmedDeal(
                    poster = deal.poster,
                    takeAmountAtomic = takeAtomic,
                    currency = deal.currency,
                    centsPerXmr = centsPerXmr,
                    maxFiatCents = BigInteger(deal.maxFiatCents),
                    lienRecoveryAtomic = confirmed.lienRecoveryAtomic?.let(::BigInteger),
                    sellerLienRecoveryAtomic = confirmed.sellerLienRecoveryAtomic?.let(::BigInteger),
                    buyerFeeOwedAtomic = confirmed.buyerFeeOwedAtomic?.let(::BigInteger),
                    sellerFeeOwedAtomic = confirmed.sellerFeeOwedAtomic?.let(::BigInteger),
                ),
                ownAddress = confirmed.ownAddress,
                payWindowMin = shown,
                methodId = view0.methodId,
                nowMs = deps.now(),
                identityCreatedAtMs = current().identityCreatedAt,
                takenAt = view0.takenAt,
            ),
        )
        val verified = when (verdict) {
            is AttestationVerdict.Refused -> return fail(
                ModAttestation.escrowFailureFor(verdict.code),
                retryable = verdict.code == AttestationErrorCode.BAD_TIME,
            )
            is AttestationVerdict.Verified -> verdict.attestation
        }
        attested = verified
        synchronized(instructionsHashOk) { instructionsHashOk.clear() }
        if (current().attestation == null || first == null) {
            mutate { it.copy(attestation = attestation, sig = sig, payWindowMin = shown) }
            persist()
        }
        if (halted) return
        startSignals(verified, identity)
        if (halted) return
        startParty(verified, identity)
        set(EscrowRunPhase.SETTING_UP)

        // A stored outcome goes back to the party first, so a resumed party carries on with exactly it.
        loadView()
        checkPin()
        if (!alarm) current().intent?.let { i -> if (!i.done) i.outcome?.toOutcome()?.let { settle(it) } }
        while (!halted) {
            tick()
            withTimeoutOrNull(deps.pollMs) { wake.receive() }
        }
    }

    /** Web poke(): the main loop's next tick runs now instead of after [EscrowRuntimeDeps.pollMs]. */
    private fun poke() {
        wake.trySend(Unit)
    }

    private suspend fun <T> retrying(call: suspend () -> T): T? {
        while (!halted) {
            try {
                return call()
            } catch (e: CancellationException) {
                throw e
            } catch (_: Exception) {
                delay(deps.pollMs)
            }
        }
        return null
    }

    private fun startSignals(a: VerifiedAttestation, identity: ChatIdentity) {
        val terms = a.terms ?: return fail("participants-mismatch")
        val signalDeal = SignalDeal.of(deal) ?: return fail("deal-mismatch")
        val ch = ChatProtocolV2.channelFor(code, "signals")
        val listener = object : SignalsListener {
            // Folded into the run record (idempotent) and saved before the signals state is.
            override fun absorb(type: SignalType, from: ChatRole, payload: PayloadValue.Obj) {
                if (type != SignalType.PAID || from != ChatRole.BUYER || role != ChatRole.SELLER) return
                val amount = (payload["amountAtomic"] as? PayloadValue.Big)?.value ?: return
                val total = (payload["fiatCents"] as? PayloadValue.Big)?.value ?: return
                mutate { absorbPaid(it, amount, total) }
            }
        }
        // The session sends through the transport the channel owns.
        val transport = deps.transports.open(ch, role, identity, scope)
        val sending = SignalsSession(
            channel = ch,
            role = role,
            me = identity,
            participants = a.participants,
            initial = signalsStore.load(ch),
            ownAddress = confirmed.ownAddress,
            deal = signalDeal,
            attestedTheirAddress = if (role == ChatRole.BUYER) terms.sellerRefund else terms.buyerPayout,
            save = { s ->
                persist()
                signalsStore.save(s)
            },
            sendFrame = transport::send,
            listener = listener,
        )
        val ch2 = SignalsChannel(sending, transport, listener)
        // Adopted and started only if no halt began (atomically with beginHalt): else nothing started, transport closed.
        if (!adopt { signalsSession = sending; signals = ch2; ch2.start(scope) }) transport.close()
    }

    private fun startParty(a: VerifiedAttestation, identity: ChatIdentity) {
        val transport = deps.transports.open(ChatProtocolV2.channelFor(code, "escrow"), role, identity, scope)
        val c = EscrowPartyChannel.forAttestation(
            attestation = a,
            me = identity,
            engine = deps.engine(),
            vault = deps.vault,
            transport = transport,
            listener = object : PartyListener {
                // Inside the party's step: the commit runs after it, never under the party's lock.
                override fun onReady(address: DerivedEscrowAddress) {
                    scope.launch { commitAddress(address) }
                }

                override fun onReadyRefused(code: String) {
                    if (code != PartyError.STOPPED && !halted) fail("escrow-failed", retryable = code !in INTEGRITY)
                }
            },
            resendMs = deps.partyResendMs,
            keysOnlyResume = current().restoredKeysOnly,
        )
        // Adopted and started only if no halt began (atomically with beginHalt): a halt that begins afterwards finds
        // [channel] and stops it; one that began before never sees a party start (its wallet is never opened).
        if (!adopt { channel = c; c.start(scope) }) transport.close()
    }

    /** ready(): the derived address is checked against the attestation and the confirmed trade, written once, and only then shown. */
    private suspend fun commitAddress(address: DerivedEscrowAddress) {
        val a = attested ?: return
        try {
            EscrowAddressCheck.commit(deps.localStore, address, a, confirmed, deps.network)
        } catch (e: CancellationException) {
            throw e
        } catch (_: Exception) {
            return fail("escrow-failed")
        }
        derived = address
        _status.update { it.copy(escrowAddress = address.address, sellerFunding = if (role == ChatRole.SELLER) sellerFundingOf(a.terms) else null) }
        set(EscrowRunPhase.READY)
        tickNow()
    }

    private fun tickNow() {
        scope.launch { tick() }
    }

    // ── the loop (web tick()) ────────────────────────────────────────

    private suspend fun loadView() {
        view = try {
            deps.api.trade(code)
        } catch (e: CancellationException) {
            throw e
        } catch (_: Exception) {
            view
        }
    }

    private suspend fun checkPin() {
        if (role != ChatRole.BUYER) return
        pinned = deps.pins.isPinned(confirmed.ownAddress)
    }

    /** One pass. Public for tests (the loop runs it every pollMs). */
    suspend fun tick() = tickLock.withLock {
        try {
            tickLocked()
        } finally {
            ticksDone++
        }
    }

    /** Tests only: the ticks ([tick]) finished so far, early returns included (counted under [tickLock]). */
    @Volatile internal var ticksDone = 0L
        private set

    private suspend fun tickLocked() {
        val c = channel ?: return
        if (halted) return
        checkPin()
        loadView()
        val v = view ?: return
        if (alarm) {
            // Web p3 follow-up 3: during the recheck nothing but the proof runs, and only for a view that still shows
            // the trade closed (no growth, no paid, no settle; for an open view not even the wallet is read).
            if (!SettledProof.rechecking(current().settledRecheckFrom, deps.now())) return fail("escrow-failed") // final
            if (v.state !in CLOSED) return
        }
        // Web tick: before any early return but the open view's recheck above, so also while a closed trade is rechecked.
        // Android: both roles verify the statement (the API serves it to either participant); only the seller's pays.
        if (v.state in CLOSED || v.state == "disputed") loadAfterRefund()
        val f = try {
            c.funds()
        } catch (e: CancellationException) {
            throw e
        } catch (e: PartyError) {
            if (e.code != PartyError.STOPPED) fail("escrow-failed", retryable = e.code !in INTEGRITY)
            return
        } catch (e: EscrowEngineException) {
            if (e.code != EscrowEngineException.DAEMON_UNAVAILABLE) fail("escrow-failed", retryable = true)
            return refresh()
        } catch (_: Exception) {
            return refresh()
        }
        lastFunds = f
        // Web fundedSeen: saved at once (every later branch may return early, and a reload must still know).
        if (current().fundedSeen != true && (f.balance.signum() > 0 || f.incoming.isNotEmpty())) {
            mutate { it.copy(fundedSeen = true) }
            persist()
        }
        // Re-verify R1: once any view showed the escrow secured, the text stays due on this device (saved at once).
        if (!current().securedSeen && securedPer(v)) {
            mutate { it.copy(securedSeen = true) }
            persist()
        }
        if (v.state in CLOSED) {
            // Web: the after-close rules need no address of this run (the settled proof falls back to the party's saved one).
            if (afterClose(c, f, v)) return
            // Web tick: a closed trade's tick goes on past afterClose (on a view that matches), so a rebind the party
            // took still drops its prior and a refused one still hands the prior back; nothing else is settled here.
            // Not during a recheck (web tick `if (this.inRecheck()) return this.refresh()`): it re-proves the close only.
            if (!alarm && derived != null && viewMatches(v) && instructionsAttested(v)) {
                if (priorTaken()) persist()
                resumePrior()
            }
            return refresh()
        }
        if (derived == null) return refresh() // nothing is settled before this party checked the address itself
        if (!viewMatches(v)) {
            refusal = "view-mismatch"
            return refresh()
        }
        // Task 34 review I1: the method and the payment instructions the view shows must be the attested ones;
        // otherwise the text is never shown, the mismatch is, and nothing is settled this tick (a buyer may be about
        // to pay someone else).
        if (!instructionsAttested(v)) {
            refusal = "view-mismatch"
            return refresh()
        }
        var changed = false
        val r0 = current()
        if (!r0.paidSeen && (v.paidAt != null || v.state == "paid")) {
            mutate { it.copy(paidSeen = true) }
            changed = true
        }
        val r1 = current()
        val sellerWaiting = role == ChatRole.SELLER && r1.acceptedAtomic == null && !r1.paidRefused
        if ((!r1.paidSeen || sellerWaiting) && (v.state in GROW_STATES || (sellerWaiting && v.state in SELLER_WAIT_STATES)) && f.balance.signum() > 0) {
            val terms = attested?.terms
            val size = try {
                EscrowSettlePolicy.deviceAmount(
                    PolicyTakeDeal(deal.poster, takeAtomic.longValueExact(), deal.currency, centsPerXmr, BigInteger(deal.maxFiatCents)),
                    BigInteger(r1.sizeAtomic).longValueExact(),
                    f.balance.longValueExact(),
                    f.unlocked.longValueExact(),
                    terms?.sellerLienRecovery?.amountAtomic?.longValueExact() ?: 0L,
                    terms?.sellerFeeOwedAtomic?.longValueExact() ?: 0L,
                )
            } catch (_: Exception) {
                null
            }
            if (size != null && size.toString() != r1.sizeAtomic) {
                mutate { it.copy(sizeAtomic = size.toString()) }
                changed = true
            }
        }
        if (fixPending()) changed = true
        if (priorTaken()) changed = true
        resumePrior()
        val outcomeKey = current().intent?.outcome?.toOutcome()?.let(::key)
        refusal = refusalFor(v)
            ?: (if (payoutUnconfirmed()) "payout-not-confirmed" else null)
            ?: (if (outcomeKey != null && outcomeKey in unbuildable) "release-unbuildable" else if (outcomeKey != null && outcomeKey in exhausted) "attempts-exhausted" else null)

        if (v.state == "disputed" && rulingTick(f, changed)) return refresh()
        val r = current()
        val tapped = r.intent != null && !r.intent.auto
        val tapHolds = tapped && (r.intent!!.done || (r.intent.kind != KIND_RULING && viewSupports(r.intent.kind, v)))
        val committedHold = r.intent?.outcome != null && !r.intent.done && committedTo(r.intent.outcome.builder)
        if (!tapHolds && !committedHold && !(r.intent?.auto == true && r.intent.done)) {
            val kind = autoKind(v)
            if (kind != null && (tapped || r.intent?.kind != kind)) {
                mutate { it.copy(intent = IntentRecord(kind, null, done = false, auto = true)) }
                changed = true
            } else if (kind == null && tapped) {
                mutate { it.copy(intent = null) }
                changed = true
            }
        }
        val i = current().intent
        if (i != null && i.kind != KIND_RULING && !i.done && f.balance.signum() > 0 && f.balance == f.unlocked) {
            val ctx = context(f.balance, refundOnly = i.kind != "release")
            var o = ctx?.let { EscrowSettlePolicy.outcomeFor(kindOf(i.kind) ?: return@let null, it) }
            if (o != null && ctx != null && i.kind == "release") {
                // I1: a release is bound to the amount of the first release ever handed over; another amount is
                // refused, whatever the intents did in between.
                val bound = EscrowRunStore.big(current().releaseBoundAtomic)
                val amount = BigInteger.valueOf(ctx.deal.amountAtomic)
                rebindGate?.invoke(amount)
                if (bound != null && amount != bound && mayRebindUp(v, bound, amount)) {
                    // Gap 2: growth before paid moves the bound up; saved below, with the prior bound and outcome,
                    // before the party gets the new outcome (I8, review M2).
                    mutate {
                        it.copy(
                            releasePrior = ReleasePriorRecord(bound.toString(), it.intent!!.outcome!!),
                            releaseBoundAtomic = amount.toString(),
                            releaseRebound = true,
                        )
                    }
                    changed = true
                } else if (bound != null && amount != bound) {
                    o = null
                    // Review m6: a bound above this device's own size is out of range, not a changed amount.
                    val r2 = current()
                    refusal = if (role == ChatRole.BUYER && r2.acceptedAtomic == null && bound > BigInteger(r2.sizeAtomic)) "amount-out-of-range" else "amount-changed"
                } else if (bound == null) {
                    mutate { it.copy(releaseBoundAtomic = amount.toString()) }
                    changed = true
                }
            }
            if (o != null && key(o) != i.outcome?.toOutcome()?.let(::key)) {
                mutate { it.copy(intent = i.copy(outcome = OutcomeRecord.of(o))) }
                changed = true
            }
            if (changed) persist()
            if (o != null) settle(o)
        } else if (changed) {
            persist()
        }
        refresh()
    }

    /**
     * Web deviceAcceptedAmount: the amount this device accepts (the release bound, else the amount it fixed, else the
     * API's amount only within [take, its own escrow-funded size]); null for none. The bound is [effectiveBound]: the
     * one before an untaken rebind. A rebind the party refused: it is committed to an earlier release whose amount
     * this device no longer knows, so no sum is shown and no tap is taken (gap 2).
     */
    private fun deviceAcceptedAmount(): BigInteger? {
        val r = current()
        if (r.releaseRebindRefused) return null
        effectiveBound()?.let { bound ->
            if (role == ChatRole.BUYER && r.acceptedAtomic == null && bound > BigInteger(r.sizeAtomic)) return null
            return bound
        }
        EscrowRunStore.big(r.acceptedAtomic)?.let { return it }
        val v = view ?: return null
        if (r.paidRefused) return null
        val va = v.amountAtomic.toBigIntegerOrNull() ?: return null
        return if (inRange(va, r)) va else null
    }

    /**
     * Web loadAfterRefund (review p4t22 M2; trade closed or disputed): the moderation service's signed after-refund
     * statement, verified here against the pinned key, this trade, this device's own accepted amount and the attested
     * buyer payout. Only a `seller-sends-xmr` of the highest round verified here shows the pay form (seller).
     * Android also runs it for the buyer, and keeps any outcome of the highest round verified here
     * ([EscrowRunStatus.afterRefundRuling]), so the ruling card can show it. Asked at most once per rulingPollMs; a
     * failed read keeps what was verified before, anything else verified nothing leaves neither.
     */
    private suspend fun loadAfterRefund() {
        val t = deps.now()
        afterRefundAskedAt?.let { if (t - it < deps.rulingPollMs) return }
        afterRefundAskedAt = t
        val got = try {
            deps.api.afterRefundStatement(code)
        } catch (e: CancellationException) {
            throw e
        } catch (_: Exception) {
            return
        }
        if (halted) return
        val amount = deviceAcceptedAmount()
        val buyerPayout = attested?.terms?.buyerPayout
        if (got == null || buyerPayout == null || amount == null) {
            afterRefund = null
            afterRefundVerified = null
            return
        }
        val check = verifyAfterRefundStatement(got.statement, got.sig, deps.modSigningPublicHex, code, amount, buyerPayout)
        if (check is AfterRefundStatementCheck.Ok && check.statement.round > (current().afterRefundRound ?: 0)) {
            mutate { it.copy(afterRefundRound = check.statement.round) }
            persist()
            if (halted) return
        }
        val inForce = (check as? AfterRefundStatementCheck.Ok)?.statement?.takeIf { it.round >= (current().afterRefundRound ?: 0) }
        val pays = inForce?.outcome == "seller-sends-xmr"
        afterRefund = if (pays) Restitution(buyerPayout, amount) else null
        afterRefundVerified = inForce?.let { VerifiedAfterRefund(it.outcome, it.round, amount) to Restitution(buyerPayout, amount) }
    }

    // ── after the close: the settled-without-device proof (web afterClose, settled.ts) ──

    /** Shows the escrow-failed alarm for an unproven settlement without stopping the run (web fail(integrity) in recheck). */
    private fun raiseAlarm() {
        alarm = true
        _status.update { it.copy(phase = EscrowRunPhase.ERROR, error = "escrow-failed", retryable = false, payoutToConfirm = null) }
    }

    /**
     * Web afterClose, the settled-without-device part. A close by the other two parties in a way that needed nothing
     * from this device (the seller in a buyer cancel; a buyer that never tapped paid in an auto or lapse refund; the
     * other trader's co-sign of a ruling this device verified): for a trade that expects the moderation service's
     * settled statement, the API's closed kind is never enough. The statement must verify for this trade, escrow and a
     * kind this device's own state allows, and its tx must pay, on this device's own daemon, every payout this device
     * works out for that kind over the whole escrow it read; else escrow-failed (integrity, kept, rechecked hourly for
     * a week) once [EscrowRuntimeDeps.settledElsewhereMs] ran out. An older trade (no statement will come): the API's
     * kind with this device's own wallet reading the escrow empty, as the web's legacy rule.
     */
    private suspend fun afterClose(c: EscrowPartyChannel, f: Funds, v: TradeViewDto): Boolean {
        val t = deps.now()
        var changed = false
        if (current().closedSeenAt == null) {
            mutate { it.copy(closedSeenAt = t) }
            changed = true
        }
        val emptyInBlock = f.balance.signum() == 0 && f.unlocked.signum() == 0 && f.incoming.all { it.confirmations > 0 }
        val r0 = current()
        var ownDone = r0.intent?.done == true
        var ownOpen = r0.intent != null && r0.intent.outcome != null && !r0.intent.done
        var provenDone = false
        // Fail closed: every sign of coins counts, and a record without fundedSeen is unknown.
        val coins = r0.fundedSeen == true || r0.intent?.outcome != null || r0.paidSeen || r0.acceptedAtomic != null ||
            f.balance.signum() > 0 || f.incoming.isNotEmpty()
        val neverFunded = r0.fundedSeen == false && !coins
        // Review M1 (20 Nov): an own settle still open when the trade closed is done once the party proves from the chain
        // that THIS outcome landed; only an emptying it cannot prove counts as settled elsewhere below. Nothing is
        // signed or sent for it. After a refused rebind the saved prior release is the one that can have landed, and
        // (review M2) so can the intent a ruling replaced: both are asked too.
        if (emptyInBlock && ownOpen && !alarm) {
            val i = r0.intent!!
            val prior = if (r0.releaseRebindRefused) r0.releasePrior?.outcome else null
            val replaced = if (i.kind == KIND_RULING) i.prior?.outcome else null
            val candidates = listOfNotNull(i.outcome, prior, replaced)
            var landedAt = -1
            for ((n, cand) in candidates.withIndex()) {
                val o = cand.toOutcome() ?: continue
                val h = try {
                    c.landed(o)
                } catch (e: CancellationException) {
                    throw e
                } catch (_: Exception) {
                    null
                }
                if (h != null) {
                    landedAt = n
                    break
                }
            }
            val now = current().intent
            if (landedAt >= 0 && now != null && now.outcome != null && !now.done) {
                val landedAs = candidates[landedAt]
                val replacedLanded = replaced != null && landedAt == candidates.size - 1 && now.kind == KIND_RULING && now.prior != null
                val was = if (replacedLanded) now.prior!!.asIntent() else now
                mutate { it.copy(intent = IntentRecord(was.kind, landedAs, done = true, auto = was.auto)) }
                provenDone = true
                emptiedWhileSettling = null
                ownDone = true
                ownOpen = false
                changed = true
            }
        }
        if (emptyInBlock && ownDone && current().settleSeenAt == null) {
            mutate { it.copy(settleSeenAt = t) }
            changed = true
        }
        val r = current()
        val i = r.intent
        val tappedOpen = i != null && !i.auto && i.outcome != null && !i.done
        // Review M1: only a winner this device verified (`rulingWinner`, or the legacy `rulingLost`) makes a ruling's
        // close count as by the other two parties, and only in that winner's direction.
        val winner = r.rulingWinner ?: if (r.rulingLost) (if (role == ChatRole.BUYER) "seller" else "buyer") else null
        val rulingByOthers = winner != null && v.settling == null && ((winner == "buyer" && v.state == "released") || (winner == "seller" && v.state == "refunded"))
        val acceptedAtomic = EscrowRunStore.big(r.acceptedAtomic)
        val byOthers = rulingByOthers || (
            v.state == "refunded" && (
                (role == ChatRole.SELLER && v.settling == "buyer-cancel") ||
                    (role == ChatRole.BUYER && (v.settling == "auto-refund" || v.settling == "lapse-refund") && acceptedAtomic == null)
                )
            )
        val kinds = SettledProof.settledKindsFor(role.wire, v.state, v.settling, winner, acceptedAtomic)
        val expect = byOthers && kinds != null && statementExpected(v)
        if (expect && !ownDone && !tappedOpen) {
            emptiedWhileSettling = null
            if (!r.settledWithoutDevice) {
                val since = statementWaitSince ?: t.also { statementWaitSince = it }
                val recheck = alarm
                val check = proveSettled(c, f, kinds!!, if (recheck) SettledProof.RECHECK_EVERY_MS else deps.rulingPollMs)
                if (halted) return false
                when (SettledProof.settledVerdict(check, since, t, deps.settledElsewhereMs)) {
                    SettledProof.Verdict.SETTLED -> {
                        statementWaitSince = null
                        mutate {
                            if (recheck) it.copy(settledWithoutDevice = true, failed = null, settledRecheckFrom = null, settledRecoveredAt = t)
                            else it.copy(settledWithoutDevice = true)
                        }
                        changed = true
                        if (recheck) {
                            // Saved before it is shown, as the alarm is: a recovery on screen is one the record holds.
                            persist()
                            // Q3: a proof that passed within the recheck window clears the alarm; the record keeps when.
                            alarm = false
                            _status.update { it.copy(phase = EscrowRunPhase.SETTLED_WITHOUT_DEVICE, error = null, retryable = false) }
                        }
                    }
                    SettledProof.Verdict.FAILED -> if (!recheck) {
                        mutate { it.copy(failed = "escrow-failed", settledRecheckFrom = t) }
                        persist()
                        raiseAlarm()
                        return false
                    }
                    SettledProof.Verdict.WAIT -> Unit
                }
            }
        } else if (!expect && emptyInBlock && !ownDone && byOthers && !tappedOpen && !alarm) {
            // Legacy rule: the API's closed kind, with this device's own wallet reading the escrow empty and in a block.
            emptiedWhileSettling = null
            if (!r.settledWithoutDevice) {
                mutate { it.copy(settledWithoutDevice = true) }
                changed = true
            }
        } else if (emptyInBlock && !ownDone && (ownOpen || coins)) {
            // Emptied elsewhere: a funded escrow emptied without this device's own settle done (or its open settle
            // unproven for the grace) was settled by others in a way this device cannot prove: escrow-failed, kept.
            val since = emptiedWhileSettling ?: (if (!ownOpen) t - deps.settledElsewhereMs else t).also { emptiedWhileSettling = it }
            if (!alarm && t - since >= deps.settledElsewhereMs) {
                mutate { it.copy(failed = "escrow-failed") }
                persist()
                fail("escrow-failed")
                return false
            }
        } else {
            emptiedWhileSettling = null
        }
        if (changed) persist()
        if (provenDone) refresh()
        val rr = current()
        val settled = rr.settleSeenAt != null || neverFunded || rr.settledWithoutDevice
        if (!alarm && emptyInBlock && settled && t >= rr.closedSeenAt!! + KEEP_AFTER_CLOSE_MS) {
            forget()
            return true
        }
        return false
    }

    /**
     * Web closedUnattested (review M2): the trade closed before any attestation, so no escrow ever existed and nothing
     * was signed. The run waits no more (idle, no error) and the record is kept only for the after-close rule: a run
     * after that forgets it.
     */
    private suspend fun closedUnattested() {
        val t = deps.now()
        if (current().closedSeenAt == null) {
            mutate { it.copy(closedSeenAt = t) }
            persist()
        }
        if (t >= current().closedSeenAt!! + KEEP_AFTER_CLOSE_MS) return forget()
        set(EscrowRunPhase.IDLE)
    }

    /**
     * Web close(): the keep rules are met, so the trade is forgotten on this device. The run halts (party stopped,
     * wallet closed) and then its stores go: the run record, the party and signals states, the confirmed trade.
     * The phase stays what it was.
     */
    private fun forget() {
        forgetting = true
        beginHalt()
    }

    /** In the halt, after the party and signals stopped: nothing is saved from here on, and every store of the trade goes. */
    private suspend fun forgetStores() {
        saveLock.withLock {
            // The marker first: once it is stored, any run that resumes this record only forgets (see [run]). Not
            // stored (the vault refused or threw) means nothing was erased, and the next run's keep rules forget again.
            try {
                val marked = mutate { it.copy(forgetting = true) }
                if (saved?.forgetting != true) withContext(deps.ioDispatcher) { runStore.save(marked) }
                saved = marked
            } catch (e: CancellationException) {
                throw e
            } catch (_: Exception) {
                forgotten = true
                return@withLock
            }
            forgotten = true
            try {
                // The confirmed trade goes last but for the run record (#55 review): a forget cut short (a vault that
                // refuses or throws) keeps both, so the trade still opens, its run loads the marked record and only
                // forgets again (whatever the engine does); erasing what is already gone is harmless.
                // The run record outlives the confirmed trade so a confirmed trade never opens without it (that run
                // would make and register a fresh identity); only a failure of that very last erase leaves it behind,
                // unreachable (no confirmed trade opens it).
                val gone = withContext(deps.ioDispatcher) {
                    deps.vault.erase(PartyStateStore.KEY_PREFIX + ChatProtocolV2.channelFor(code, "escrow")) &&
                        deps.vault.erase(SignalsStateStore.KEY_PREFIX + ChatProtocolV2.channelFor(code, "signals"))
                }
                if (!gone || !deps.localStore.forget(code)) return@withLock // the escrow record, then the confirmed trade
                withContext(deps.ioDispatcher) { deps.vault.erase(EscrowRunStore.KEY_PREFIX + code) }
            } catch (e: CancellationException) {
                throw e
            } catch (_: Exception) {
                // Kept: the next run reads the same record and the same rules forget it then.
            }
        }
    }

    /** The escrow address this device's own party saved (a run resumed over a closed relay, whose ready() never resolves). */
    private suspend fun savedPartyAddress(): String? = try {
        val ch = ChatProtocolV2.channelFor(code, "escrow")
        withContext(deps.ioDispatcher) { PartyStateStore(deps.vault, ch).load() }?.let { PartyState.fromWire(it, ch).address }
    } catch (e: CancellationException) {
        throw e
    } catch (_: Exception) {
        null
    }

    /**
     * settled.ts statementExpected: the API says so, or the attestation this run verified against the pinned key was
     * issued at or after SETTLED_STATEMENT_REQUIRED_FROM. The API can only add to it.
     */
    private fun statementExpected(v: TradeViewDto): Boolean {
        val issuedAt = if (attested != null) {
            (current().attestation?.get("issuedAt") as? kotlinx.serialization.json.JsonPrimitive)?.takeIf { it.isString }?.content
        } else {
            null
        }
        return SettledProof.statementExpected(v.settledStatementExpected, issuedAt)
    }

    /**
     * Web settledExpected: what a sweep of [kind] must pay over [total], never from the API's amount. Every kind but a
     * buyer ruling pays the whole escrow to the seller's signed refund address. A buyer ruling: the amount this device
     * fixed itself gives the exact set; none fixed, the bounded check between the take amount and its own largest size.
     */
    private suspend fun settledExpected(kind: String, total: BigInteger): SettledExpected? {
        val r = current()
        val k = settledKindOf(kind) ?: return null
        if (k != SettlementKind.DISPUTE_BUYER) {
            val ctx = context(total, refundOnly = true) ?: return null
            return EscrowSettlePolicy.settledPayouts(k, ctx)?.let { SettledExpected.Exact(it) }
        }
        val fixed = EscrowRunStore.big(r.acceptedAtomic)
        if (fixed != null) {
            val ctx = context(total, refundOnly = true, amount = fixed) ?: return null
            return EscrowSettlePolicy.settledPayouts(k, ctx)?.let { SettledExpected.Exact(it) }
        }
        val lo = context(total, refundOnly = true, amount = takeAtomic) ?: return null
        val hi = context(total, refundOnly = true, amount = BigInteger(r.sizeAtomic)) ?: return null
        val minSet = EscrowSettlePolicy.settledPayouts(k, lo) ?: return null
        val maxSet = EscrowSettlePolicy.settledPayouts(k, hi) ?: return null
        return SettledExpected.Bounded(minSet, maxSet, hi.signedTerms.payout, hi.signedTerms.refund)
    }

    /**
     * Web proveSettled: reads the settled statement (at most once per [everyMs]) and checks it (SettledProof.checkSettled)
     * against the pinned key, this trade, the escrow address this device's own party derived and [kinds], its tx proven
     * on this device's own daemon. Null when nothing was asked this time.
     */
    private suspend fun proveSettled(c: EscrowPartyChannel, f: Funds, kinds: List<String>, everyMs: Long): SettledCheck? {
        val t = deps.now()
        settledAskedAt?.let { if (t - it < everyMs) return null }
        settledAskedAt = t
        // Web: the address this device's own party derived (ready()), else as its saved state holds it.
        val escrowAddress = derived?.address ?: savedPartyAddress() ?: return null
        val got = try {
            deps.api.settledStatement(code)
        } catch (e: CancellationException) {
            throw e
        } catch (_: Exception) {
            return null
        }
        if (halted) return null
        return SettledProof.checkSettled(
            got = got?.let { SettledProof.Got(it.statement, it.sig) },
            modSigningPublicHex = deps.modSigningPublicHex,
            trade = code,
            escrowAddress = escrowAddress,
            kinds = kinds,
            incoming = f.incoming,
            walletHeight = f.chainHeight,
            payouts = { kind, total -> settledExpected(kind, total) },
            txHeight = { h -> c.txHeight(h) },
            keyPays = { h, k, to -> c.keyPays(h, k, to) },
            keyReceived = { h, k, a -> c.keyReceived(h, k, a) },
        )
    }

    /** Web rulingTick: a verified ruling's set is the one outcome this device works toward while disputed. */
    private suspend fun rulingTick(f: Funds, changedIn: Boolean): Boolean {
        var changed = changedIn
        val saved = current().intent?.takeIf { it.kind == KIND_RULING }
        if (saved?.done == true) {
            if (changed) persist()
            return true
        }
        if (committedElsewhere()) {
            // Review M2: a ruling intent saved before the party committed gives the earlier intent back: the old path
            // keeps handing it, and the close asks for it.
            if (saved != null) {
                mutate { it.copy(intent = saved.prior?.asIntent()) }
                changed = true
            }
            if (changed) persist()
            return false
        }
        loadRuling()
        val g = ruling
        val ctx = if (g != null && f.balance.signum() > 0 && f.balance == f.unlocked) context(f.balance, refundOnly = g.winner == "seller", ruling = true) else null
        val o = if (ctx != null && g != null) EscrowSettlePolicy.rulingOutcomeFor(ctx, ChatRole.of(g.winner)!!) else null
        if (o == null) {
            if (saved == null) return false
            if (changed) persist()
            return true
        }
        if (saved == null || saved.outcome?.toOutcome()?.let(::key) != key(o)) {
            // Review M2: the intent this ruling replaces is kept with it (the party may be committed to its outcome).
            val prior = if (saved != null) saved.prior else current().intent?.asPrior()
            mutate { it.copy(intent = IntentRecord(KIND_RULING, OutcomeRecord.of(o), done = false, auto = true, prior = prior)) }
            changed = true
        }
        if (changed) persist()
        settle(o)
        return true
    }

    /**
     * Web loadRuling: the moderation service's signed statement (untrusted), verified HERE against the pinned
     * modSigningPublic, this trade and the escrow address this device's own party derived. The first verified
     * winner is recorded; a later statement with another winner is never taken.
     */
    private suspend fun loadRuling() {
        if (ruling != null) return
        val address = derived ?: return
        val t = deps.now()
        rulingAskedAt?.let { if (t - it < deps.rulingPollMs) return }
        rulingAskedAt = t
        val got = try {
            deps.api.rulingStatement(code)
        } catch (e: CancellationException) {
            throw e
        } catch (_: Exception) {
            return
        } ?: return
        val check = verifyRulingStatement(got.statement, got.sig, deps.modSigningPublicHex, code, address.address)
        if (check !is RulingStatementCheck.Ok) return
        val winner = check.statement.winner
        val r0 = current()
        // Web: the winner recorded, or (records from before 26 Nov) the side the legacy `rulingLost` leaves.
        val recorded = r0.rulingWinner ?: if (r0.rulingLost) (if (role == ChatRole.BUYER) "seller" else "buyer") else null
        if (recorded != null && recorded != winner) return
        val paysTo = check.statement.payouts.map { it.address }
        val sparesBuyer = role == ChatRole.BUYER && winner == "seller" && check.statement.round in 1..2 && confirmed.ownAddress !in paysTo
        // Recorded before it is used: the winner, and (buyer) that the seller's ruling pays it nothing.
        if (r0.rulingWinner != winner || (sparesBuyer && !r0.sellerRulingPaysBuyerNothing)) {
            mutate {
                it.copy(
                    rulingWinner = winner,
                    rulingLost = it.rulingLost || winner != role.wire,
                    sellerRulingPaysBuyerNothing = it.sellerRulingPaysBuyerNothing || sparesBuyer,
                )
            }
            persist()
        }
        ruling = VerifiedRulingRef(got, winner, paysTo)
    }

    private fun committedTo(builder: String): Boolean = channel?.party?.committedBuilder()?.wire == builder

    private fun committedElsewhere(): Boolean {
        val b = channel?.party?.committedBuilder() ?: return false
        return b != ChatRole.MOD
    }

    /** Web settle(): the one place this device hands an outcome to its party, through cosignPolicy over exactly what it pays. */
    private suspend fun settle(o: Outcome, approvedPrior: Boolean = false) {
        val c = channel ?: return
        val k = key(o)
        synchronized(inflight) { if (k in inflight || k in refused || k in exhausted || k in unbuildable) return }
        // `approvedPrior` only from resumePrior (review M2): an outcome the policy passed when it was first handed over.
        if (!approvedPrior) {
            val refundAddress = if (role == ChatRole.SELLER) confirmed.ownAddress else attested?.terms?.sellerRefund
            val refundShaped = o.to.size == 1 && o.to[0].address == refundAddress
            val ctx = context(o.to.fold(BigInteger.ZERO) { s, p -> s + p.amountAtomic }, refundShaped, o.builder == ChatRole.MOD) ?: return
            if (!EscrowSettlePolicy.cosignPolicy(ctx, o)) return
        }
        synchronized(inflight) { inflight += k }
        val pending: Deferred<String?> = try {
            c.settle(o)
        } catch (e: CancellationException) {
            throw e
        } catch (_: Exception) {
            synchronized(inflight) { inflight -= k }
            return
        }
        set(EscrowRunPhase.SIGNING)
        scope.launch {
            try {
                pending.await()
                settleDoneGate?.invoke()
                // Read and changed in one step (web: one synchronous turn): a tap landing meanwhile is never overwritten.
                mutate { r -> r.intent?.let { i -> r.copy(intent = i.copy(outcome = OutcomeRecord.of(o), done = true)) } ?: r }
                persist()
                synchronized(inflight) { inflight -= k }
                refresh()
            } catch (e: CancellationException) {
                throw e
            } catch (e: PartyError) {
                synchronized(inflight) { inflight -= k }
                when {
                    e.code == PartyError.UNBUILDABLE -> synchronized(inflight) { unbuildable += k }.also { refusal = "release-unbuildable" }
                    e.code == PartyError.BAD_OUTCOME && e.message?.contains("already signed") == true -> {
                        synchronized(inflight) { refused += k }
                        tickLock.withLock {
                            rebindRefused(o)
                            rulingRefused(o)
                        }
                    }
                    e.code == PartyError.BAD_OUTCOME && e.message?.contains("used up") == true -> synchronized(inflight) { exhausted += k }.also { refusal = "attempts-exhausted" }
                    e.code == PartyError.BAD_OUTCOME || e.code == PartyError.STOPPED -> Unit
                    else -> if (!halted) fail("escrow-failed", retryable = e.code !in INTEGRITY)
                }
                refresh()
            } catch (_: Exception) {
                synchronized(inflight) { inflight -= k }
                if (!halted) fail("escrow-failed", retryable = true)
            }
        }
    }

    /** Web context(): this device's own facts, the attested terms, the view (checked against them), and a ruling verified here. */
    private suspend fun context(balance: BigInteger, refundOnly: Boolean = false, ruling: Boolean = false, amount: BigInteger? = null): PolicyContext? {
        val v = view ?: return null
        val a = attested?.terms ?: return null
        val r = current()
        // The counterparty's terms adopted on the signals channel, and they are the attested ones.
        val theirs = signalsSession?.state?.theirAddress ?: return null
        val attestedTheirs = if (role == ChatRole.BUYER) a.sellerRefund else a.buyerPayout
        if (theirs != attestedTheirs) return null
        val size = when {
            // `amount` (with refundOnly, settled proof only): an amount this device fixed or bounds itself.
            amount != null -> amount
            refundOnly -> EscrowRunStore.big(r.acceptedAtomic) ?: BigInteger(r.sizeAtomic)
            ruling -> rulingAmount(v)
            else -> acceptedAmount(v)
        } ?: return null
        val g = this.ruling
        val d = derived
        val policyRuling = if (v.state == "disputed" && g != null && d != null) {
            PolicyRuling(code, d, deps.modSigningPublicHex, g.statement.statement, g.statement.sig)
        } else {
            null
        }
        return try {
            PolicyContext(
                role = role,
                own = if (role == ChatRole.BUYER) {
                    PolicyOwn(
                        payout = deps.pins.pinned(confirmed.ownAddress),
                        lienRecoveryAtomic = confirmed.lienRecoveryAtomic?.toLong(),
                        buyerFeeOwedAtomic = confirmed.buyerFeeOwedAtomic?.toLong(),
                    )
                } else {
                    PolicyOwn(
                        refund = confirmed.ownAddress,
                        sellerLienRecoveryAtomic = confirmed.sellerLienRecoveryAtomic?.toLong(),
                        sellerFeeOwedAtomic = confirmed.sellerFeeOwedAtomic?.toLong(),
                    )
                },
                balance = balance,
                trade = PolicyTrade(
                    state = v.state,
                    poster = v.poster,
                    amountAtomic = if (refundOnly) size.longValueExact() else v.amountAtomic.toLong(),
                    feeWallet = deps.feeWallets.feeWallet,
                    payrollWallet = deps.feeWallets.payrollWallet,
                    paidAt = v.paidAt,
                    settling = v.settling,
                ),
                deal = PolicyDeal(deal.poster, size.longValueExact()),
                signedTerms = PolicySignedTerms(
                    payout = a.buyerPayout,
                    refund = a.sellerRefund,
                    lienRecovery = a.lienRecovery?.let { SignedRecovery(it.address, it.amountAtomic.longValueExact()) },
                    sellerLienRecovery = a.sellerLienRecovery?.let { SignedRecovery(it.address, it.amountAtomic.longValueExact()) },
                    buyerFeeOwedAtomic = a.buyerFeeOwedAtomic?.longValueExact(),
                    sellerFeeOwedAtomic = a.sellerFeeOwedAtomic?.longValueExact(),
                ),
                ruling = policyRuling,
            )
        } catch (_: Exception) {
            null
        }
    }

    // ── the amount (web I1–I5, the parts Android runs) ───────────────

    private fun inRange(x: BigInteger, r: EscrowRunRecord): Boolean = x >= takeAtomic && x <= BigInteger(r.sizeAtomic)

    private fun rulingAmount(v: TradeViewDto): BigInteger? {
        val r = current()
        val va = v.amountAtomic.toBigIntegerOrNull() ?: return null
        EscrowRunStore.big(r.acceptedAtomic)?.let { fixed -> return if (va == fixed) fixed else null }
        if (role == ChatRole.SELLER || r.paidSeen) return null
        return if (inRange(va, r)) va else null
    }

    private fun acceptedAmount(v: TradeViewDto): BigInteger? = current().let { r -> if (r.paidRefused || r.releaseRebindRefused) null else rulingAmount(v) }

    // ── gap 2: the buyer's growth rebind before paid (web mayRebindUp, effectiveBound, priorTaken, resumePrior) ──

    /**
     * Web mayRebindUp: a buyer's standing co-sign may move from [bound] up to [next] only while the trade may still
     * grow on this device (its view is `secured`, it knows nothing of paid, nothing is fixed or refused), one rebind
     * at a time, [next] lies within [take, this device's own escrow-funded size], the party took the outcome this
     * device last handed it, and the party says it is committed to no outcome. Never downward.
     */
    private fun mayRebindUp(v: TradeViewDto, bound: BigInteger, next: BigInteger): Boolean {
        val r = current()
        if (role != ChatRole.BUYER || v.state != "secured" || r.paidSeen || v.paidAt != null) return false
        if (r.acceptedAtomic != null || r.paidRefused || r.releaseRebindRefused) return false
        val i = r.intent
        if (r.releasePrior != null || i?.kind != "release" || i.outcome == null) return false
        if (next <= bound || next < takeAtomic || next > BigInteger(r.sizeAtomic)) return false
        val taken = channel?.party?.acceptedOutcome() ?: return false
        val last = i.outcome.toOutcome() ?: return false
        if (key(taken) != key(last)) return false
        return partyUncommitted()
    }

    /** Web partyUncommitted: the party reports no committed outcome (no party counts as committed: fail closed). */
    private fun partyUncommitted(): Boolean {
        val p = channel?.party ?: return false
        return p.committedBuilder() == null
    }

    /** Web effectiveBound: the bound before the latest rebind while the party has not taken it, else releaseBoundAtomic. */
    private fun effectiveBound(): BigInteger? {
        val r = current()
        val prior = r.releasePrior
        if (prior != null && !r.releaseRebindRefused) return EscrowRunStore.big(prior.boundAtomic)
        return EscrowRunStore.big(r.releaseBoundAtomic)
    }

    /** Web priorTaken: the party took the rebound outcome, so the prior is no longer needed. True when cleared now. */
    private fun priorTaken(): Boolean {
        val r = current()
        if (r.releasePrior == null || r.releaseRebindRefused) return false
        val last = r.intent?.outcome?.toOutcome() ?: return false
        val taken = channel?.party?.acceptedOutcome() ?: return false
        if (key(taken) != key(last)) return false
        mutate { it.copy(releasePrior = null) }
        return true
    }

    /**
     * Web resumePrior (review M2): after a refused rebind the saved prior release goes back to the party once per run,
     * so the release it is committed to can complete. It skips cosignPolicy on purpose: this device passed exactly
     * this outcome through the policy (and its payout pin) when it first handed it over, and the party is committed to
     * it; no new payout address can enter here.
     */
    private suspend fun resumePrior() {
        val r = current()
        val prior = r.releasePrior ?: return
        if (!r.releaseRebindRefused || priorHanded) return
        val o = prior.outcome.toOutcome() ?: return
        priorHanded = true
        settle(o, approvedPrior = true)
    }

    /**
     * Web rebindRefused (gap 2): the party refused a seller-built, buyer-co-signed outcome while a rebind is untaken,
     * because it is committed to the earlier release. That one goes on in the party; this device no longer knows its
     * amount, so it shows no sum and takes no tap (fail closed), and hands the prior back.
     */
    private suspend fun rebindRefused(o: Outcome) {
        val r = current()
        if (role != ChatRole.BUYER || r.releasePrior == null || r.releaseRebindRefused) return
        if (o.builder != ChatRole.SELLER || o.cosigner != ChatRole.BUYER) return
        mutate { it.copy(releaseRebindRefused = true) }
        refusal = "amount-changed"
        try {
            persist()
        } catch (e: CancellationException) {
            throw e
        } catch (_: Exception) {
            if (!halted) fail("escrow-failed", retryable = true)
            return
        }
        refresh()
        resumePrior()
    }

    /**
     * Web rulingRefused (review M2): the party refused the ruling set because it committed to another outcome
     * meanwhile. The ruling intent gives the earlier intent back, saved, so that outcome is handed again and asked
     * for at the close.
     */
    private suspend fun rulingRefused(o: Outcome) {
        val i = current().intent
        if (o.builder != ChatRole.MOD || i?.kind != KIND_RULING || i.done || i.outcome?.toOutcome()?.let(::key) != key(o)) return
        mutate { it.copy(intent = i.prior?.asIntent()) }
        try {
            persist()
        } catch (e: CancellationException) {
            throw e
        } catch (_: Exception) {
            if (!halted) fail("escrow-failed", retryable = true)
            return
        }
        poke()
    }

    private fun absorbPaid(r: EscrowRunRecord, amount: BigInteger, total: BigInteger): EscrowRunRecord {
        var n = r.copy(paidSeen = true)
        val first = n.paidPending
        if (first != null) {
            return if (first.amountAtomic != amount.toString() || first.fiatCents != total.toString()) n.copy(paidRefused = true) else n
        }
        if (n.paidRefused) return n
        if (amount < takeAtomic || total != fiatCentsOf(amount, centsPerXmr)) return n.copy(paidRefused = true)
        n = n.copy(paidPending = PaidRecord(amount.toString(), total.toString()))
        return fixPendingOf(n) ?: n
    }

    private fun fixPendingOf(r: EscrowRunRecord): EscrowRunRecord? {
        val p = r.paidPending ?: return null
        if (role != ChatRole.SELLER || r.paidRefused || r.acceptedAtomic != null) return null
        val amount = BigInteger(p.amountAtomic)
        if (!inRange(amount, r)) return null
        val bound = r.releaseBoundAtomic
        if (bound != null && bound != p.amountAtomic) return r.copy(paidRefused = true)
        return r.copy(acceptedAtomic = p.amountAtomic)
    }

    private fun fixPending(): Boolean = synchronized(recLock) {
        val n = fixPendingOf(rec) ?: return false
        rec = n
        true
    }

    private fun refusalFor(v: TradeViewDto): String? {
        if (acceptedAmount(v) != null) return null
        val r = current()
        if (r.paidRefused) return "paid-amount-refused"
        if (r.acceptedAtomic != null || r.releaseRebindRefused) return "amount-changed"
        if (role == ChatRole.SELLER && r.paidPending != null) return "paid-amount-waiting"
        if (role == ChatRole.SELLER) return if (r.paidSeen || r.intent?.kind == "release") "amount-unknown" else null
        if (r.paidSeen) return "amount-unknown"
        return "amount-out-of-range"
    }

    /**
     * Web `instructionsAttested`: the view's method is the attested one and its payment instructions, if it carries
     * any, hash to the attested `instructionsSha256`. Records the result for the status (the text is passed on only
     * when it holds). False before the attestation. Review M1: a value that is not text is malformed, and once the
     * escrow is secured the view must carry the text: null or missing then is a mismatch too (fails closed).
     */
    internal fun instructionsAttested(v: TradeViewDto): Boolean {
        val terms = attested?.terms
        val methodOk = terms != null && v.methodId.isNotEmpty() && v.methodId == terms.deal.methodId
        val text = v.paymentInstructions
        if (v.instructionsMalformed || (text == null && (current().securedSeen || securedPer(v)))) {
            instructions = InstructionsCheck(null, false)
            return false
        }
        if (text == null) {
            instructions = null
            return methodOk
        }
        val hashOk = synchronized(instructionsHashOk) {
            val known = instructionsHashOk.remove(text)
            if (known != null) {
                // Most recently used last, so a run of other texts evicts the oldest first.
                instructionsHashOk[text] = known
                known
            } else if (terms == null) {
                false
            } else {
                val ok = ModAttestation.instructionsMatch(text, terms)
                instructionsHashOk[text] = ok
                while (instructionsHashOk.size > HASH_CACHE_MAX) instructionsHashOk.remove(instructionsHashOk.keys.first())
                ok
            }
        }
        val ok = methodOk && hashOk
        instructions = InstructionsCheck(if (ok) text else null, ok)
        return ok
    }

    /** The texts [instructionsHashOk] holds now, least recently used first (tests). */
    internal fun cachedInstructionTexts(): List<String> = synchronized(instructionsHashOk) { instructionsHashOk.keys.toList() }

    private fun viewMatches(v: TradeViewDto): Boolean =
        v.role == confirmed.role && v.poster == deal.poster && v.lockedRate.currency == deal.currency &&
            v.lockedRate.centsPerXmr.toBigIntegerOrNull() == centsPerXmr && v.maxFiatCents.toBigIntegerOrNull() == BigInteger(deal.maxFiatCents)

    // ── the payout prompt (web payoutUnconfirmed / sellerRuling) ─────

    /**
     * Buyer: the payout address is not pinned here and a payout to it is still ahead. Never on a closed or
     * lapsed trade, never while settling anything but a release, and never under a verified seller ruling
     * that pays the buyer nothing (any round: the first verified winner is kept).
     */
    private fun payoutUnconfirmed(): Boolean {
        if (role != ChatRole.BUYER || pinned || confirmed.ownAddress.isEmpty()) return false
        val v = view ?: return false
        if (v.state in CLOSED || v.state == "lapsed") return false
        if (v.state == "disputed" && sellerRuling()) return false
        return !(v.state == "settling" && v.settling != null && v.settling != "release")
    }

    /** In memory (this process verified it) or as recorded when it was first verified (a restart, a 204 since). */
    private fun sellerRuling(): Boolean {
        if (current().sellerRulingPaysBuyerNothing) return true
        val g = ruling ?: return false
        return g.winner == "seller" && confirmed.ownAddress !in g.paysTo
    }

    private fun autoKind(v: TradeViewDto): String? {
        if (role == ChatRole.SELLER) {
            if (v.state == "lapsed") return "lapse-refund"
            if (v.state == "settling" && v.settling == "auto-refund") return "auto-refund"
            if (v.state == "settling" && v.settling == "mutual-cancel") return "mutual-cancel"
            return null
        }
        if (v.state == "lapsed") return "lapse-refund"
        if (v.state == "settling" && v.settling != null && v.settling != "release") return null
        if (v.state in BUYER_RELEASE_STATES) return "release"
        return null
    }

    /**
     * Web emit() `restitution`: the pay form's target only while it is still this seller's own accepted amount and the
     * attested buyer payout (a later bound, a fixed amount or a new attestation makes a target read earlier stale).
     */
    private fun restitutionNow(): Restitution? {
        val r = afterRefund ?: return null
        val payout = attested?.terms?.buyerPayout ?: return null
        val amount = deviceAcceptedAmount() ?: return null
        return r.takeIf { role == ChatRole.SELLER && it.amountAtomic == amount && it.address == payout }
    }

    /**
     * [EscrowRunStatus.afterRefundRuling]: only while the amount and payout it was verified against are still this
     * device's own accepted amount and the attested buyer payout (as [restitutionNow]).
     */
    private fun afterRefundRulingNow(): VerifiedAfterRefund? {
        val (ruling, against) = afterRefundVerified ?: return null
        val payout = attested?.terms?.buyerPayout ?: return null
        val amount = deviceAcceptedAmount() ?: return null
        return ruling.takeIf { against.amountAtomic == amount && against.address == payout }
    }

    private fun refresh() {
        val v = view
        val r = current()
        val amount = deviceAcceptedAmount() // web emit(): this device's own accepted amount
        val i = r.intent
        val handed = i?.outcome?.toOutcome()?.let { o -> runCatching { channel?.party?.settleSent(o) }.getOrNull() } ?: false
        val f = lastFunds
        _status.update {
            it.copy(
                // Web emit(): the pin refusal lasts only while the prompt does (confirmed, or the trade closed), also
                // when this tick returned before recomputing it (a daemon that stays unreachable after the confirm).
                refusal = if (refusal == "payout-not-confirmed" && !payoutUnconfirmed()) null else refusal,
                receivedAtomic = f?.balance,
                confirmedAtomic = f?.incoming?.fold(BigInteger.ZERO) { s, x -> if (x.confirmations >= 1) s + x.amountAtomic else s },
                amountAtomic = amount,
                fiatCents = amount?.let { a -> fiatCentsOf(a, centsPerXmr) },
                payoutToConfirm = if (it.phase != EscrowRunPhase.ERROR && !halted && payoutUnconfirmed()) confirmed.ownAddress else null,
                paidRecorded = role == ChatRole.BUYER && r.acceptedAtomic != null && r.paidSeen,
                intentKind = i?.takeIf { x -> !x.auto }?.kind,
                handedOff = handed,
                rulingWinner = ruling?.winner ?: r.rulingWinner,
                rulingPaysOwnEnd = ruling?.takeIf { confirmed.ownAddress in it.paysTo }?.let { confirmed.ownAddress.takeLast(4) },
                instructions = instructions,
                restitution = restitutionNow(),
                attestedPayWindowMin = attested?.terms?.payWindowMin,
                afterRefundRuling = afterRefundRulingNow(),
            )
        }
        val s = saved
        if (i?.done == true && s?.intent == i && derived != null) set(EscrowRunPhase.DONE)
        else if (r.settledWithoutDevice && s?.settledWithoutDevice == true && derived != null) set(EscrowRunPhase.SETTLED_WITHOUT_DEVICE)
        else if (derived != null && _status.value.phase == EscrowRunPhase.SIGNING && synchronized(inflight) { inflight.isEmpty() }) set(EscrowRunPhase.READY)
    }

    // ── taps (web act()) ─────────────────────────────────────────────

    override suspend fun act(action: EscrowRunAction) = withContext(deps.dispatcher) { actHere(action) }

    private suspend fun actHere(action: EscrowRunAction) {
        if (halted || _status.value.phase == EscrowRunPhase.ERROR) throw EscrowRunRefused("escrow-not-running")
        when (action) {
            is EscrowRunAction.ConfirmPayout -> {
                if (role != ChatRole.BUYER) throw EscrowRunRefused("not-buyer")
                if (action.address != confirmed.ownAddress) throw EscrowRunRefused("payout-changed")
                try {
                    deps.pins.pin(confirmed.ownAddress)
                } catch (e: CancellationException) {
                    throw e
                } catch (_: Exception) {
                    throw EscrowRunRefused("payout-not-saved")
                }
                checkPin()
                if (!pinned) throw EscrowRunRefused("payout-not-saved")
                refresh()
                tickNow()
            }
            EscrowRunAction.Release -> tickLock.withLock {
                if (role != ChatRole.SELLER) throw EscrowRunRefused("not-seller")
                if (channel == null) throw EscrowRunRefused("escrow-not-running")
                loadView()
                val v = view ?: throw EscrowRunRefused("not-loaded")
                if (!viewSupports("release", v)) throw EscrowRunRefused("wrong-state")
                val tap = IntentRecord("release", null, done = false, auto = false)
                try {
                    // On a failed save only the intent this tap set goes back, before any queued save can store it.
                    persistTap({ it.copy(intent = tap) }) { now, prior, _ -> if (now.intent === tap) now.copy(intent = prior.intent) else now }
                } catch (e: CancellationException) {
                    throw e
                } catch (_: Exception) {
                    throw EscrowRunRefused("not-saved")
                }
                tickLocked()
            }
            EscrowRunAction.BuyerCancel -> tickLock.withLock { cancelTap("buyer-cancel") }
            EscrowRunAction.ProposeCancelSign -> tickLock.withLock { cancelTap("mutual-cancel") }
            is EscrowRunAction.Paid -> tickLock.withLock {
                if (role != ChatRole.BUYER) throw EscrowRunRefused("not-buyer")
                checkPin()
                loadView()
                if (payoutUnconfirmed() || !pinned) throw EscrowRunRefused("payout-not-confirmed")
                val v = view ?: throw EscrowRunRefused("not-loaded")
                if (v.state != "secured" && v.state != "paid") throw EscrowRunRefused("not-secured")
                // Re-verify R1: saved at once, so it holds across a restart even when this tap is refused below.
                if (!current().securedSeen) {
                    mutate { it.copy(securedSeen = true) }
                    try {
                        persist()
                    } catch (e: CancellationException) {
                        throw e
                    } catch (_: Exception) {
                        // Kept in memory; the next tick's save stores it (web: "saved with the tap, or at the next tick's save").
                    }
                }
                if (!viewMatches(v)) throw EscrowRunRefused("view-mismatch")
                // Nor on payment instructions (or a method) that are not the attested ones (Task 34 review I1): the
                // buyer may have paid someone else, so the tap is not taken on this device.
                if (!instructionsAttested(v)) {
                    refresh()
                    throw EscrowRunRefused("instructions-mismatch")
                }
                val s = signals ?: throw EscrowRunRefused("escrow-not-running")
                val r = current()
                val va = v.amountAtomic.toBigIntegerOrNull()
                val fixed = EscrowRunStore.big(r.acceptedAtomic)
                val amount = when {
                    va == null || r.paidRefused -> null
                    fixed != null -> if (va == fixed) fixed else null
                    inRange(va, r) -> va
                    else -> null
                }
                if (amount == null || action.fiatCents != fiatCentsOf(amount, centsPerXmr)) throw EscrowRunRefused("total-wrong")
                // I1: a release already handed over is bound to its amount; paying for another is refused. Review M1:
                // while the party has not taken a rebound release, the bound is the prior one.
                val bound = effectiveBound()
                if (bound != null && bound != amount) throw EscrowRunRefused("amount-changed")
                if (r.releaseRebindRefused) throw EscrowRunRefused("amount-changed")
                // Review M1: after any rebind, the party must also say it is committed to nothing.
                if (r.releaseRebound && !partyUncommitted()) throw EscrowRunRefused("amount-changed")
                // Web act `save()`: the fields this tap sets, applied under the save lock (restored on a failed save).
                val tapFields: (EscrowRunRecord) -> EscrowRunRecord = {
                    it.copy(
                        acceptedAtomic = it.acceptedAtomic ?: amount.toString(),
                        paidSeen = true,
                        // A tap at the prior amount while the rebind is untaken binds the release back to it.
                        releaseBoundAtomic = if (it.releasePrior != null) amount.toString() else it.releaseBoundAtomic,
                        // No cancel after "I've paid" (web Task 39 review I2): a cancel tapped earlier and not yet
                        // settled is dropped, so this device never goes on signing it in `paid`.
                        intent = it.intent?.takeUnless { x -> !x.done && (x.kind == "buyer-cancel" || x.kind == "mutual-cancel") },
                    )
                }
                try {
                    // Fixed before the signal leaves. On a failed save each field this tap set goes back to its value
                    // before the tap, unless someone else changed it meanwhile, before any queued save can store it.
                    persistTap(tapFields) { cur, prior, mine ->
                        cur.copy(
                            intent = if (cur.intent === mine.intent) prior.intent else cur.intent,
                            paidSeen = if (cur.paidSeen == mine.paidSeen) prior.paidSeen else cur.paidSeen,
                            acceptedAtomic = if (cur.acceptedAtomic == mine.acceptedAtomic) prior.acceptedAtomic else cur.acceptedAtomic,
                            releaseBoundAtomic = if (cur.releaseBoundAtomic == mine.releaseBoundAtomic) prior.releaseBoundAtomic else cur.releaseBoundAtomic,
                        )
                    }
                } catch (e: CancellationException) {
                    throw e
                } catch (_: Exception) {
                    throw EscrowRunRefused("not-saved")
                }
                try {
                    s.send(SignalType.PAID, PaidPayload(amount, action.fiatCents))
                } catch (e: CancellationException) {
                    throw e
                } catch (_: Exception) {
                    throw EscrowRunRefused("signal-not-sent")
                }
                tickLocked()
            }
            EscrowRunAction.BuildRefund, is EscrowRunAction.Signal -> refundAct(action)
        }
    }

    /** Web act `build-refund` and `signal` (SellerRefundRuntime.kt holds the rules; this applies them to the record). */
    private suspend fun refundAct(action: EscrowRunAction) = tickLock.withLock {
        when (action) {
            EscrowRunAction.BuildRefund -> {
                if (role != ChatRole.SELLER) throw EscrowRunRefused("not-seller")
                if (channel == null) throw EscrowRunRefused("escrow-not-running")
                loadView()
                val v = view ?: throw EscrowRunRefused("not-loaded")
                val kind = SellerRefundRuntime.buildRefundKind(v) ?: throw EscrowRunRefused("wrong-state")
                val tap = IntentRecord(kind, null, done = false, auto = false)
                try {
                    // As the other taps: the intent is set and saved under the save lock; on a failed save only this
                    // tap's intent goes back (when nobody changed it meanwhile).
                    persistTap({ it.copy(intent = tap) }) { now, prior, _ -> if (now.intent === tap) now.copy(intent = prior.intent) else now }
                } catch (e: CancellationException) {
                    throw e
                } catch (_: Exception) {
                    throw EscrowRunRefused("not-saved")
                }
            }
            is EscrowRunAction.Signal -> {
                SellerRefundRuntime.signalRefusal(action.type, role)?.let { throw EscrowRunRefused(it) }
                val s = signals ?: throw EscrowRunRefused("escrow-not-running")
                try {
                    s.send(action.type)
                } catch (e: CancellationException) {
                    throw e
                } catch (_: Exception) {
                    throw EscrowRunRefused("signal-not-sent")
                }
                try {
                    persist()
                } catch (e: CancellationException) {
                    throw e
                } catch (_: Exception) {
                    // The signal left; the next tick's save stores the record (web: save() after the switch).
                }
            }
            else -> Unit
        }
        tickLocked()
    }

    /**
     * Web act `buyer-cancel` / `propose-cancel-sign` (under [tickLock]). Refusals: `not-buyer` (only the buyer cancels
     * alone), `escrow-not-running` (no party or, for the buyer's cancel, no signals yet: web "escrow not running" /
     * "signals channel is not running yet"), `not-loaded` / `wrong-state` (the fresh view does not allow [kind]: web
     * "the trade does not allow"), `not-saved` (the tap is undone), `signal-not-sent` (saved, `trade.cancel` did not
     * leave: the saved tap still builds the refund, as on the web).
     */
    private suspend fun cancelTap(kind: String) {
        val buyerCancel = kind == "buyer-cancel"
        if (buyerCancel && role != ChatRole.BUYER) throw EscrowRunRefused("not-buyer")
        if (channel == null) throw EscrowRunRefused("escrow-not-running")
        loadView()
        val v = view ?: throw EscrowRunRefused("not-loaded")
        if (!viewSupports(kind, v)) throw EscrowRunRefused("wrong-state")
        val s = if (buyerCancel) signals ?: throw EscrowRunRefused("escrow-not-running") else null
        val tap = IntentRecord(kind, null, done = false, auto = false)
        try {
            // The intent is saved before trade.cancel leaves: a restart still builds the refund. On a failed save only
            // the intent this tap set goes back (an intent someone else set meanwhile is left alone).
            persistTap({ it.copy(intent = tap) }) { now, prior, _ -> if (now.intent === tap) now.copy(intent = prior.intent) else now }
        } catch (e: CancellationException) {
            throw e
        } catch (_: Exception) {
            throw EscrowRunRefused("not-saved")
        }
        if (s != null) {
            try {
                s.send(SignalType.CANCEL)
            } catch (e: CancellationException) {
                throw e
            } catch (_: Exception) {
                throw EscrowRunRefused("signal-not-sent")
            }
        }
        tickLocked()
    }

    override fun toString(): String = "TradeEscrowRun($code, ${role.wire})"

    companion object {
        private const val KIND_RULING = "ruling"
        private val CLOSED = setOf("released", "refunded", "cancelled")

        /**
         * Web KEEP_AFTER_CLOSE_MS: a closed trade's stores stay 30 days from when this device first saw it closed, and
         * then only go once the escrow reads empty in a block and settled (own settle done, never funded, or proven
         * settled without this device).
         */
        const val KEEP_AFTER_CLOSE_MS = 30L * 24 * 60 * 60 * 1000

        /**
         * Web INSTRUCTIONS_DUE: states in which the escrow has been secured, so the view must carry the payment
         * instructions (review M1). Closed states are judged by the after-close rules, never by this check.
         */
        private val INSTRUCTIONS_DUE = setOf("secured", "paid", "settling")

        /** Web HASH_CACHE_MAX: the attested text and the last other. */
        internal const val HASH_CACHE_MAX = 2

        /** Web securedPer: `securedAt` set, or a state past securing that needs the text. */
        internal fun securedPer(v: TradeViewDto): Boolean = v.securedSeen || v.state in INSTRUCTIONS_DUE
        private val GROW_STATES = setOf("funding", "securing", "secured")
        private val SELLER_WAIT_STATES = setOf("paid", "settling")
        private val BUYER_RELEASE_STATES = setOf("secured", "paid", "settling")
        private val CANCEL_STATES = setOf("funding", "securing", "secured")
        private val INTEGRITY = setOf(PartyError.EQUIVOCATION, PartyError.ADDRESS_MISMATCH, PartyError.SETTLED_ELSEWHERE)

        /** Web viewSupports. */
        fun viewSupports(kind: String, v: TradeViewDto): Boolean {
            if (v.state == "settling") return v.settling == kind
            return when (kind) {
                "mutual-cancel" -> v.cancelProposedBy != null && v.state in CANCEL_STATES
                "buyer-cancel" -> v.state in CANCEL_STATES
                "release" -> v.state == "secured" || v.state == "paid"
                "lapse-refund" -> v.state == "lapsed"
                else -> false
            }
        }

        /** A settled statement's kind (settle and ruling kinds). */
        internal fun settledKindOf(kind: String): SettlementKind? = when (kind) {
            "dispute-buyer" -> SettlementKind.DISPUTE_BUYER
            "dispute-seller" -> SettlementKind.DISPUTE_SELLER
            else -> kindOf(kind)
        }

        fun kindOf(kind: String): SettlementKind? = when (kind) {
            "release" -> SettlementKind.RELEASE
            "lapse-refund" -> SettlementKind.LAPSE_REFUND
            "auto-refund" -> SettlementKind.AUTO_REFUND
            "mutual-cancel" -> SettlementKind.MUTUAL_CANCEL
            "buyer-cancel" -> SettlementKind.BUYER_CANCEL
            else -> null
        }

        /** Web key(): the fee marks are part of what the tx pays. */
        internal fun key(o: Outcome): String =
            listOf(o.builder.wire, o.cosigner.wire, o.to.joinToString(";") { "${it.address},${it.amountAtomic},${it.bearsNetworkFee}" }).joinToString("|")
    }
}
