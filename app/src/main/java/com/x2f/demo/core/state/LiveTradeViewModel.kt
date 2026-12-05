package com.x2f.demo.core.state

import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import com.x2f.demo.core.crypto.ChatProtocolV2
import com.x2f.demo.core.crypto.Ed25519RulingVerifier
import com.x2f.demo.core.crypto.JcaEd25519RulingVerifier
import com.x2f.demo.core.escrow.EscrowWalletEngine
import com.x2f.demo.core.escrow.SignTxResult
import com.x2f.demo.core.network.ChatEnvelopeDto
import com.x2f.demo.core.network.DisputeViewDto
import com.x2f.demo.core.network.RulingStatementEnvelopeDto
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
import com.x2f.demo.core.security.PayoutFacts
import com.x2f.demo.core.security.PayoutOutput
import com.x2f.demo.core.security.PayoutPinException
import com.x2f.demo.core.security.PayoutPinStore
import com.x2f.demo.core.security.RulingStatementCheck
import com.x2f.demo.core.security.SettlementKind
import com.x2f.demo.core.security.SettlementPayout
import com.x2f.demo.core.security.SignedRecovery
import com.x2f.demo.core.security.VerifiedRuling
import com.x2f.demo.core.security.evaluateCosign
import com.x2f.demo.core.security.normalizeTradeCode
import com.x2f.demo.core.security.payoutsFor
import com.x2f.demo.core.security.shouldPromptPayoutConfirmation
import com.x2f.demo.core.security.toVerifiedRuling
import com.x2f.demo.core.security.verifyRulingStatement
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.filterNotNull
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.serialization.json.JsonObject
import java.util.UUID

/*
 * The live trade room for one trade code: REST state (apps/api/src/trades/routes.ts), the trade's
 * chat, Mark Paid and Release, kept fresh by the live stream (apps/api/src/events/routes.ts).
 *
 * Server truth this follows:
 *  - Stream events are hints with no replay: every [X2fStreamSignal.Resync] reloads the trade, its
 *    chat and (while disputed) the ruling statement from REST.
 *  - `POST /v1/trades/:code/events` takes `{ type }`, plus `fiatCents` (a decimal string) on
 *    `mark-paid` only; the answer is the trade after the event.
 *
 * What this ports from the web app, and how far (it is NOT a full port of apps/web/src/escrow):
 *  - Mark Paid (web payModel.ts `payBlock`, PaidFlowSheet.tsx): the total sent is this device's own
 *    ([LocalEscrowFacts.deviceFiatCents]), never the API's, and only while it equals the API's; it is
 *    refused while the buyer's payout is not pinned; after the API accepts it the device records it
 *    ([LiveTradeEscrowSource.recordPaid], the web's `escrow.markPaid`).
 *  - Release and ruling payouts (web policy.ts `cosignPolicy` / `expected` / `ruled`): the payout set
 *    is worked out on this device ([payoutsFor]) from its own balance, deal and signed terms
 *    ([SettlementFacts]); the settlement offered for signing must equal it exactly (addresses,
 *    amounts, order and network-fee bearers); a dispute payout additionally needs the moderation
 *    statement verified against the pinned key, this trade, this device's escrow address, the
 *    winner and that exact set. Then [evaluateCosign] and the wallet engine check again. Without
 *    [SettlementFacts] nothing is signed (fail closed).
 *  - Not done here, and the responsibility of [LiveTradeEscrowSource]: verifying the attestation
 *    that binds the signed terms (web runtime `verifyAttestation`), the device-side trade growth
 *    (`deviceAmount`) and reading the balance only while balance == unlocked.
 *  - The first verified ruling winner is recorded on the device and a later different winner is
 *    refused (web runtime.ts `loadRuling`).
 *  - The payout-confirmation prompt follows web runtime.ts `payoutUnconfirmed`: never on a closed or
 *    lapsed trade, nor while settling anything but a release, nor under a verified seller ruling
 *    that does not pay the buyer ([shouldPromptPayoutConfirmation]).
 *  - A seller's release that this device did not start needs an explicit confirmation (web
 *    SellerConfirm.tsx): the API's `settling` is never consent.
 *  - Confirming the payout address (web runtime.ts `confirm-payout`, PayoutConfirm.tsx): [confirmPayout]
 *    pins, in [PayoutPinStore] (KeystoreVault), exactly the address the prompt showed, reads the pin
 *    back and re-runs the escrow view. It is local only: no API call (the web posts nothing either).
 *    When a [PayoutPinStore] is given it is the only source of the buyer's `payoutPinned`.
 *
 * Nothing here is written to disk except the payout pin (through KeystoreVault); addresses stay inside
 * [LiveTradeEscrowSource] and are never put in [LiveTradeUiState], except the prompt's glance (first 6
 * and last 8 characters, web ui/addressEnd.ts `addressGlance`).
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

    /**
     * [envelope] as a line: its text, whether it is this trader's private moderator lane, and for the
     * moderator's private mode switch its `on`; [LiveChatOpen.NotYet] when it may open on a later read
     * (the cursor stops before it); null when this device cannot open or verify it. Default: [open].
     */
    suspend fun openLine(chat: String, envelope: ChatEnvelopeDto): LiveChatOpen? = open(chat, envelope)?.let { LiveChatOpen.Line(it) }

    /**
     * The envelope to post for [text]: in this trader's private moderator lane while the moderator's
     * private mode is on, else the shared chat. [expectPrivate] is the lane the draft was written in (null:
     * whichever is current); when it is not the current one nothing is sealed (`mode-changed`). Default: a
     * codec with no lanes seals the shared line, and never one meant for the moderator alone.
     */
    suspend fun sealLine(chat: String, text: String, expectPrivate: Boolean?): JsonObject =
        if (expectPrivate == true) throw LiveChatUnavailableException(ProtocolLiveChatCodec.MODE_CHANGED) else seal(chat, text)

    /** The moderator's private mode with this trader is on (a dispute open, the verified lane key held). */
    suspend fun privateMode(chat: String): Boolean = false

    /**
     * Called once before each read of [chat]: re-reads the chat's session from the API (which device
     * holds the role, whether a dispute is open) and sets it up on first use. Default: a codec with no
     * session to refresh, under which no moderator line is accepted.
     */
    suspend fun refresh(chat: String): LiveChatStatus = LiveChatStatus()

    /**
     * The caller has just read [chat] from its first envelope through [open] (a cold re-read);
     * [highestOwnSeq] is the highest verified seq it saw from this device's role (null for none). Codecs
     * whose seals need it ([ProtocolLiveChatCodec.resynced]) refuse to seal until then.
     */
    suspend fun resynced(chat: String, highestOwnSeq: Long?, highestOwnLaneSeq: Long? = null) {}

    /**
     * The API answered 410 `chat-purged` for [chat] (web engine.ts `purging`): erase everything this
     * device holds for it (identity, record, state, receipts). Default: a codec that holds nothing.
     */
    suspend fun purged(chat: String) {}

    /**
     * web engine.ts `grant` (design build task 6): this trader's signed grant of [chat]'s key to the attested
     * moderator, for the dispute request the API answered 400 `grant-required`. Throws while this device holds no
     * session for the chat (web `not-ready`). Default: a codec with no chat key makes none.
     */
    suspend fun grant(chat: String, disputeAt: String): JsonObject = throw LiveChatUnavailableException(GRANT_NOT_READY)
}

/** [LiveChatCodec.grant]'s refusal while the chat has no session (web ChatSendFailed `not-ready`). */
const val GRANT_NOT_READY = "not-ready"

/**
 * What a chat read may show (web engine.ts snapshot): [modMayPost] is the API's `disputeOpen` (a
 * moderator line is accepted only while a dispute is open), [problem] why this device has no chat
 * session now ([LiveChatProblem]), or null.
 */
data class LiveChatStatus(val modMayPost: Boolean = false, val problem: String? = null, val systemCalled: Boolean = false)

/** What [LiveChatCodec.openLine] makes of one envelope. */
sealed interface LiveChatOpen {
    /** A verified line: [privateLane] for this trader's own moderator lane; [mode] for the moderator's private mode switch (text ''). */
    data class Line(val text: String, val privateLane: Boolean = false, val mode: Boolean? = null) : LiveChatOpen

    /** Not openable yet (a private lane line before this device holds the lane key): read again later. */
    data object NotYet : LiveChatOpen
}

/** X2F's fee and payroll wallets, from the build config: never from the API. */
data class FeeWallets(val feeWallet: String, val payrollWallet: String) {
    override fun toString(): String = "FeeWallets(…)"
}

/**
 * What a payout set is worked out from (web policy.ts `PolicyContext`): this device's escrow
 * reading, the deal it stored at trade start, and the signed terms from the verified attestation.
 */
data class SettlementFacts(
    /** The escrow's whole balance from this device's own wallet, only while balance == unlocked. */
    val balanceAtomic: Long,
    /** `seller` | `buyer`: the deal's poster as this device stored it. */
    val poster: String,
    /** The trade's size as this device worked it out (amount at take, or device-grown). */
    val amountAtomic: Long,
    /** The buyer's payout and the seller's refund address both sides signed in trade.terms. */
    val signedBuyerPayout: String,
    val signedSellerRefund: String,
    val signedLienRecovery: SignedRecovery? = null,
    val signedSellerLienRecovery: SignedRecovery? = null,
    val signedBuyerFeeOwedAtomic: Long = 0,
    val signedSellerFeeOwedAtomic: Long = 0,
    /** The figures this side accepted before committing (none accepted: 0). */
    val acceptedLienRecoveryAtomic: Long = 0,
    val acceptedSellerLienRecoveryAtomic: Long = 0,
    val acceptedBuyerFeeOwedAtomic: Long = 0,
    val acceptedSellerFeeOwedAtomic: Long = 0,
) {
    override fun toString(): String = "SettlementFacts(balanceAtomic=$balanceAtomic, poster=$poster, amountAtomic=$amountAtomic)"
}

/** This device's own escrow facts for a trade: never taken from the API. */
data class LocalEscrowFacts(
    /** The 2-of-3 address this device's own party derived (`make_multisig`). */
    val escrowAddress: String,
    /** The buyer's payout or the seller's refund address, as held in KeystoreVault. */
    val ownPayoutAddress: String,
    /** Whether [ownPayoutAddress] is cryptographically pinned on this device (pins are per address, PayoutPinStore). */
    val payoutPinned: Boolean,
    /** The winner of the first verified ruling this device recorded for the trade, if any. */
    val firstRecordedWinner: String? = null,
    /** The fiat total (minor units, decimal string) this device accepted; null when unknown. */
    val deviceFiatCents: String? = null,
    /** Null when this device cannot work out a payout set yet: then nothing is signed. */
    val settlement: SettlementFacts? = null,
) {
    override fun toString(): String =
        "LocalEscrowFacts(payoutPinned=$payoutPinned, firstRecordedWinner=$firstRecordedWinner, deviceFiatCents=$deviceFiatCents, settlement=$settlement)"
}

/** A settlement transaction waiting for this device's signature. */
data class UnsignedSettlement(val payouts: List<SettlementPayout>, val unsignedTxHex: String) {
    override fun toString(): String = "UnsignedSettlement(payouts=$payouts)"
}

/** The device-side escrow store (keys, pinned payout, multisig session, signed terms). */
interface LiveTradeEscrowSource {
    /** This device's facts for [tradeCode] in [role], or null when it holds no escrow for it. */
    suspend fun localFacts(tradeCode: String, role: String): LocalEscrowFacts?

    /** The settlement of [outcome] this device's wallet built or received, or null when there is none yet. */
    suspend fun pendingSettlement(tradeCode: String, outcome: EscrowOutcome): UnsignedSettlement?

    /** Hands this device's signature on to the multisig session (the other signer, then broadcast). */
    suspend fun handOff(tradeCode: String, outcome: EscrowOutcome, signed: SignTxResult.Signed)

    /** Records "I've paid" with [fiatCents] on this device (the web's `escrow.markPaid`, `trade.paid`). */
    suspend fun recordPaid(tradeCode: String, fiatCents: String)

    /** Records the first verified ruling's [winner] for the trade (later winners must match it). */
    suspend fun recordRulingWinner(tradeCode: String, winner: String)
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

/** A verified ruling as the UI may show it: no addresses or amounts. */
data class RulingSummary(val winner: String, val round: Int, val paysThisDevice: Boolean)

/** The dispute ruling as this device sees it. */
sealed interface RulingCheck {
    /** No dispute, or no statement served yet. */
    data object None : RulingCheck

    /** A statement exists but this device holds no escrow to check it against. */
    data object NoLocalEscrow : RulingCheck

    /** Verified against the pinned key, this trade and this device's escrow address. */
    data class Verified(val summary: RulingSummary) : RulingCheck

    /** Refused (a verifier reason, `ruling-winner-flip` or `amount-out-of-range`): never co-signed against. */
    data class Refused(val reason: String) : RulingCheck
}

/** One chat envelope as shown. [text] is null when this device could not open it. */
data class LiveChatMessage(
    val id: String,
    val senderRole: String,
    val mine: Boolean,
    val at: String,
    val text: String?,
    /** True for the caller's private moderator lane (a verified v3 line under the lane key). */
    val privateLane: Boolean,
    /** The moderator switched private mode on (true) or off (false) with this trader: a system line, [text] ''. */
    val mode: Boolean? = null,
)

enum class LiveTradeAction { MARK_PAID, SEND_CHAT, RELEASE, CONFIRM_PAYOUT, CANCEL, OPEN_DISPUTE, REFUND }

/** The escrow run as the room shows it ([EscrowRunStatus] without the buyer's payout address). */
data class EscrowRunView(
    val phase: EscrowRunPhase,
    val error: String?,
    val retryable: Boolean,
    val refusal: String?,
    val escrowAddress: String?,
    val receivedAtomic: java.math.BigInteger?,
    val confirmedAtomic: java.math.BigInteger?,
    val amountAtomic: java.math.BigInteger?,
    val fiatCents: java.math.BigInteger?,
    val paidRecorded: Boolean,
    val intentKind: String?,
    val handedOff: Boolean,
    val rulingWinner: String?,
    /** Web EscrowStatus `paymentInstructions`: ONLY the text that hashes to the attested one; the only text a screen shows. */
    val paymentInstructions: String? = null,
    /** Web EscrowStatus `instructionsMismatch`: the server showed other instructions (or method); warn, never show them. */
    val instructionsMismatch: Boolean = false,
    /** Web EscrowStatus `restitution` (seller): the after-refund pay form's target, only from a statement verified here. */
    val restitution: Restitution? = null,
    /** The moderator's attested time to pay, once the run verified the attestation (the seller's refund timer check). */
    val attestedPayWindowMin: Int? = null,
    /** Web TradeFund `planOf(escrow.deal, …)` (seller only): what to fund, from the verified attested terms; null otherwise. */
    val sellerFunding: SellerFundingFacts? = null,
    /** The run's verified ruling pays this device's own address: its last 4 characters (else null). */
    val rulingPaysOwnEnd: String? = null,
    /** The after-refund ruling in force as this device verified it (either role); null when none is. */
    val afterRefundRuling: VerifiedAfterRefund? = null,
) {
    override fun toString(): String =
        "EscrowRunView(phase=$phase, error=$error, refusal=$refusal, ready=${escrowAddress != null}, instructionsMismatch=$instructionsMismatch)"

    companion object {
        fun of(s: EscrowRunStatus) = EscrowRunView(
            s.phase, s.error, s.retryable, s.refusal, s.escrowAddress, s.receivedAtomic, s.confirmedAtomic, s.amountAtomic, s.fiatCents,
            s.paidRecorded, s.intentKind, s.handedOff, s.rulingWinner, s.paymentInstructions, s.instructionsMismatch, s.restitution,
            sellerFunding = s.sellerFunding,
            attestedPayWindowMin = s.attestedPayWindowMin,
            rulingPaysOwnEnd = s.rulingPaysOwnEnd,
            afterRefundRuling = s.afterRefundRuling,
        )
    }
}

/** A draft handed back to the composer; [token] tells one return from the next. */
data class ReturnedDraft(val text: String, val private: Boolean, val token: Long)

/** Whether Release can go ahead now, by the same check [LiveTradeViewModel.release] runs. */
sealed interface ReleaseGate {
    data class Ready(val outcome: EscrowOutcome, val needsConfirmation: Boolean = false) : ReleaseGate
    data class Blocked(val reason: String) : ReleaseGate
}

data class LiveTradeUiState(
    val tradeCode: String,
    val loading: Boolean = true,
    val trade: TradeViewDto? = null,
    val chatId: String? = null,
    val messages: List<LiveChatMessage> = emptyList(),
    /**
     * Why this device has no chat session now ([LiveChatProblem]), or null. A load failure
     * ([LiveChatProblem.isLoadFailure]) shows here only until a chat read has settled once; after that
     * the last settled value stays (web ChatPanel keeps its last snapshot on a failed re-sync).
     */
    val chatProblem: String? = null,
    /**
     * The moderator's private mode with this trader is on (web snapshot `privateMode`): what is typed now
     * goes to the moderator alone, and the composer says so.
     */
    val chatPrivateMode: Boolean = false,
    /** The dispute was opened by the system, by a notice the attested moderator signed (web snapshot `systemCalled`). */
    val chatSystemCalled: Boolean = false,
    /**
     * A draft the chat did not send because the moderator's private mode changed while it was typed
     * (`mode-changed`): the composer puts it back. A new [ReturnedDraft] each time.
     */
    val returnedDraft: ReturnedDraft? = null,
    val stream: X2fStreamState = X2fStreamState.Idle,
    val sessionProblem: LiveSessionProblem? = null,
    val ruling: RulingCheck = RulingCheck.None,
    val releaseGate: ReleaseGate = ReleaseGate.Blocked("not-loaded"),
    /** Ask the buyer to confirm and pin the payout address before anything pays it. */
    val promptPayoutConfirmation: Boolean = false,
    /** The payout address the prompt asks about, as a glance ("4AdUnd…k3Fzq9Xs"); null when no prompt. */
    val payoutToConfirmGlance: String? = null,
    /**
     * Opaque token of the prompt on screen: the tap sends it back ([LiveTradeViewModel.confirmPayout]),
     * as the web sends back the address it rendered. A new one is made whenever the prompted address changes.
     */
    val payoutPromptToken: String? = null,
    /** This device's own fiat total for "I've paid" (what Mark Paid sends), when known. */
    val deviceFiatCents: String? = null,
    /** Why "I've paid" is locked (web `payBlock`), or null when it may be sent. */
    val markPaidBlock: String? = "not-loaded",
    val busy: LiveTradeAction? = null,
    /** The last refused or failed action or load, as an API error code or a local reason. */
    val lastError: String? = null,
    val lastTxHash: String? = null,
    /**
     * This device's escrow party for the trade (Track 14, web EscrowStatus), or null when no run is held here
     * (no confirmed trade on this device, or a build that runs no party). Its [EscrowRunView.escrowAddress] is
     * the one address this state may carry in full: the deposit address this device's own party derived, both
     * peers confirmed and EscrowAddressCheck committed (the web's funding screen shows only that one).
     */
    val escrowRun: EscrowRunView? = null,
    /**
     * The dispute's latest ruling outcome as the API shows it (`GET /v1/trades/:code/dispute`), read for the seller of a
     * trade with a dispute mark; null otherwise. It only selects the pay form: the form's address and amount come from
     * [EscrowRunView.restitution] alone (attested terms and a statement verified on this device).
     */
    val disputeOutcome: String? = null,
    /**
     * Gap 12: the dispute's status, round and outcome from the dispute room's last read (either side, a trade with a
     * dispute), for the rating's re-read only (web DisputeRuling `watch`); null otherwise.
     */
    val disputeWatch: DisputeWatch? = null,
    /** A payment proof is being sent from this view model: the form stays busy (also when it is shown again mid-send). */
    val paymentProofSending: Boolean = false,
    /** The buyer's cancel and the mutual cancel (TradeCancel.kt). */
    val cancel: LiveTradeCancelState = LiveTradeCancelState(),
    /** The dispute this room opened ([LiveTradeViewModel.openDispute]'s answer), until the trade view shows it. */
    val openedDispute: DisputeViewDto? = null,
    /** fund.ts mark `opened`: the seller's hold opened the wallet for this trade on this device (once per trade). */
    val fundOpened: Boolean = false,
    /** fund.ts mark `funded`: confirmed coins covered the funding once, so the address is never shown again. */
    val fundFundedMark: Boolean = false,
) {
    /** DisputeRuling.tsx proofDue: the seller's payment-proof form shows. */
    val paymentProofDue: Boolean
        get() = PaymentProofRules.proofDue(disputeOutcome, trade?.role, escrowRun?.restitution, trade?.amountAtomic)

    /** The buyer marks paid once the escrow is secured and nothing in [markPaidBlock] holds it. */
    val canMarkPaid: Boolean get() = trade?.role == ROLE_BUYER && trade.state == "secured" && markPaidBlock == null && sessionProblem == null
}

sealed interface LiveActionResult {
    data object Done : LiveActionResult

    /** Nothing was sent or signed. */
    data class Refused(val reason: String) : LiveActionResult

    /** The API refused or could not be reached. */
    data class Failed(val code: String) : LiveActionResult
}

/**
 * Web payModel.ts `payBlock` over the run, in the web's order: a stopped escrow (`escrow-stopped`); any refusal but
 * `amount-out-of-range` (`escrow-refused`: a `view-mismatch` can leave the totals agreeing, and then the device would
 * settle nothing for a payment; `payout-not-confirmed` is one too, worded as such); the payout not pinned; the trade
 * not secured (`paySecured`); the run not ready; then the totals (`no-amount`, `total-wrong`, `amount-differs`).
 * Also `escrow-refused` while the run reports a payment-instructions mismatch (which it reports as `view-mismatch`
 * from its tick; this covers the window before one). Null: "I've paid" may be sent.
 */
internal fun runPayBlock(trade: TradeViewDto, st: EscrowRunStatus): String? {
    if (trade.role != ROLE_BUYER) return "not-buyer"
    if (st.phase == EscrowRunPhase.ERROR || st.error != null) return "escrow-stopped"
    if (st.refusal != null && st.refusal != "amount-out-of-range") return "escrow-refused"
    if (st.instructionsMismatch) return "escrow-refused"
    if (st.payoutToConfirm != null) return "payout-not-confirmed"
    if (!paySecured(trade.state)) return "not-secured"
    if (st.phase != EscrowRunPhase.READY || st.escrowAddress == null) return "escrow-not-ready"
    val mine = st.fiatCents ?: return "no-amount"
    if (mine.toString() == trade.fiatCents) return null
    return if (st.amountAtomic != null && st.amountAtomic.toString() == trade.amountAtomic) "total-wrong" else "amount-differs"
}

/**
 * Web payModel.ts `paySecured` (owner Q12): the seller's payment details and "I've paid" only once the escrow is
 * secured, as the server says, and still in `paid` (the details the buyer paid to stay on screen).
 */
fun paySecured(state: String?): Boolean = state == "secured" || state == "paid"

private const val ROLE_BUYER = "buyer"
private const val ROLE_SELLER = "seller"
private val CLOSED_STATES = setOf("released", "refunded", "cancelled")
private val CENTS = Regex("^(0|[1-9][0-9]{0,17})$")
private const val MAX_ENVELOPE_PAGES = 50
private const val ROLE_MOD = "mod"
private const val STALE_SEQ = "stale-seq"

/** Most pages one cold re-read reads (web engine.ts MAX_TOTAL_PAGES). */
private const val MAX_COLD_PAGES = 1_000

// ---------------------------------------------------------------------------------------------
// ViewModel
// ---------------------------------------------------------------------------------------------

/**
 * @param modSigningPublicHex the pinned moderation Ed25519 key (64 lower-case hex, build config).
 * @param feeWallets X2F's fee and payroll wallets (build config).
 * @param payoutPins the device's payout pins (KeystoreVault); when given, the buyer's `payoutPinned`
 *   comes only from it and [confirmPayout] pins there. Null: `payoutPinned` is the escrow source's and
 *   [confirmPayout] is refused.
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
    private val feeWallets: FeeWallets,
    private val rulingVerifier: Ed25519RulingVerifier = JcaEd25519RulingVerifier(),
    private val payoutPins: PayoutPinStore? = null,
    scope: CoroutineScope? = null,
    /**
     * The process's escrow runs (Track 14). When the device holds a run for this trade, the room shows it,
     * the payout prompt, "I've paid", Release and the payout confirmation go through it (the party settles),
     * and [closeEscrow] stops it on teardown. Null (or no run for the trade): the room's earlier path.
     */
    private val escrowRuns: EscrowRunSource? = null,
    /** `POST /v1/trades/:code/payment-proof` (the seller's proof of a `seller-sends-xmr` payment). */
    private val proofSender: PaymentProofSender = api.asPaymentProofSender(),
    /** How often the seller's dispute outcome is read again while the trade's dispute mark and state stay the same. */
    private val disputeReadMs: Long = DISPUTE_READ_MS,
    /** How often the open dispute room reads the trade and the dispute again (web seams.ts POLL_MS). */
    private val disputePollMs: Long = DISPUTE_POLL_MS,
    /** The clock of that interval, and the device clock under the server's ([serverNow]). */
    private val clockMs: () -> Long = System::currentTimeMillis,
    /** `POST /v1/trades/:code/dispute` (web dispute/api.ts `openDispute`). */
    private val disputeOpener: DisputeOpenCall = api.asDisputeOpenCall(),
    /** The seller's funding marks (web fund.ts, localStorage there; KeystoreVault through the graph here). */
    private val fundMarks: FundMarkStore = FundMarkStore(),
    /** The trade marks (TradeLocalMarks.kt): the self-destruct purge and the "once per trade" warnings; null: neither. */
    localMarks: TradeLocalMarks? = null,
    /** `GET /v1/trades/:code/dispute` and `POST /v1/trades/:code/appeal` for the dispute room ([disputeRoom]). */
    disputeCalls: DisputeRoomCalls = api.asDisputeRoomCalls(),
    /** The finished trade's rating (web TradeReview.tsx); null: no rating card in this room. */
    reviewApi: TradeReviewApi? = null,
    /** The first wait before [EscrowRunSource.open] is asked again after it failed (doubling, capped; EscrowRunOpen.kt). */
    private val escrowOpenRetryMs: Long = ESCROW_OPEN_RETRY_MS,
) : ViewModel() {

    private val code = tradeCode.trim()
    private val normalizedCode = normalizeTradeCode(code) ?: code.uppercase()
    private val scope: CoroutineScope = scope ?: viewModelScope

    private val _state = MutableStateFlow(LiveTradeUiState(tradeCode = code))
    val state: StateFlow<LiveTradeUiState> = _state.asStateFlow()

    private val loadLock = Mutex()

    /**
     * The live dispute room, its ruling and the appeal (web DisputeSlot): the one reader of the dispute, read outside
     * [loadLock], again with each trade view (at most once per [disputeReadMs] while the trade's dispute mark and
     * state stay the same); declared before init starts any load.
     */
    val disputeRoom: LiveDisputeRoom = LiveDisputeRoom(
        code = code,
        calls = disputeCalls,
        trade = { _state.value.trade },
        serverNow = { serverNow() },
        refresh = { reloadTradeOnly() },
        ownAddressEnd = { role -> localFacts(role)?.ownPayoutAddress?.takeLast(4) },
        minReadMs = disputeReadMs,
        clockMs = clockMs,
    )
    /** [sendPaymentProof] is running. */
    private val proofInFlight = java.util.concurrent.atomic.AtomicBoolean(false)
    private val chatLock = Mutex()
    private val actionLock = Mutex()
    private var lastEnvelopeId: String? = null

    /** [ReturnedDraft.token]s: a new one for every draft handed back, so a cleared one never comes back under an old token. */
    private val returnedDraftTokens = java.util.concurrent.atomic.AtomicLong()

    /** The chat this room has re-read cold and resynced the codec for (guarded by [chatLock]). */
    private var resyncedChat: String? = null

    /** A chat read has settled once in this room (web ChatPanel: `snap !== null`). */
    private var chatSettled = false
    private var handledResync: Long = events.resync.value?.connection ?: Long.MIN_VALUE

    /** From the stream (cleared when it leaves its terminal state) and from REST (cleared by a successful load). */
    @Volatile private var streamProblem: LiveSessionProblem? = null
    @Volatile private var restProblem: LiveSessionProblem? = null

    /** The verified ruling and the statement it came from (kept off the UI state: it holds addresses). */
    @Volatile private var verified: VerifiedStatement? = null

    /** This device posted `release-started` (or the user confirmed finishing a release) for this trade. */
    @Volatile private var releaseAskedHere = false

    /** The full address the payout prompt currently shows (only its glance reaches the UI state). */
    @Volatile private var promptedPayout: String? = null

    /** The token of the prompt for [promptedPayout]; renewed whenever that address changes. */
    @Volatile private var promptToken: String? = null

    private class VerifiedStatement(val ruling: VerifiedRuling, val served: RulingStatementEnvelopeDto)

    /** This trade's escrow run, once [escrowRuns] opened one. */
    @Volatile private var run: EscrowRunHandle? = null

    @Volatile private var escrowClosed = false

    /** Web TradeFund `fundSent`: `fund-started` is being, or was, posted from this room (reset when it failed). */
    private val fundSent = java.util.concurrent.atomic.AtomicBoolean(false)

    /** The server's clock, anchored at the last trade view read (web useServerClock); null before one. */
    @Volatile private var serverClock: ServerClock? = null

    /** The server's time now (ms), as the last trade view anchored it; null before a view was read. */
    fun serverNow(): Long? = serverClock?.now()

    /**
     * With [escrowRuns] (live mode), the run is the only way this room acts on the escrow: until [EscrowRunSource.open]
     * answered, and when it found no run here, "I've paid", Release and the payout confirmation are refused and the
     * room's earlier (wallet-direct) path never runs.
     */
    private val runMode = escrowRuns != null

    /**
     * Gap 12 (web TradeReview.tsx): the rating under a released trade, and on a disputed one once the API says it may be
     * rated. Fed every trade view (and the dispute outcome read) this room shows; null without [reviewApi].
     */
    val tradeReview: TradeReviewFlow? = reviewApi?.let { reviews ->
        TradeReviewFlow(code, reviews, this.scope).also { flow ->
            this.scope.launch {
                state.map { s -> s.trade?.takeUnless { roomIntegrityFailed(s) }?.let { tradeReviewMountOf(it, s.disputeWatch) } }
                    .distinctUntilChanged()
                    .collect { flow.mount(it) }
            }
        }
    }

    /** [EscrowRunSource.open] answered that this device holds no run for the trade (run mode only). */
    private val noRunHere = MutableStateFlow(false)

    /** The seller's refund after the time to pay (SellerRefundController.kt): its taps, state and the refund run. */
    val sellerRefund = SellerRefundController(
        code = code,
        api = api.asSellerRefundApi(),
        scope = this.scope,
        trades = _state.map { it.trade }.distinctUntilChanged(),
        escrow = { run },
        refresh = { reloadTradeOnly() },
        exclusive = { block -> roomExclusive(block) },
        escrowNotHere = noRunHere.asStateFlow(),
    )

    /**
     * The refund taps under [actionLock], as the room's own actions and the cancel's: `busy` while another runs. While a
     * refund tap holds the lock the room is busy with [LiveTradeAction.REFUND], so its other buttons are off too.
     */
    private suspend fun roomExclusive(block: suspend () -> LiveActionResult): LiveActionResult {
        if (!actionLock.tryLock()) return LiveActionResult.Refused("busy")
        _state.update { it.copy(busy = LiveTradeAction.REFUND) }
        return try {
            block()
        } finally {
            _state.update { it.copy(busy = null) }
            actionLock.unlock()
        }
    }

    /** This room saw the run past verifying (review F2, [pastVerifying]); an ERROR keeps it. */
    private val runPassedVerification = MutableStateFlow(false)

    /** The buyer's cancel, the mutual cancel and the seller's confirm (TradeCancel.kt); declared before init loads. */
    private val cancelFlow = LiveTradeCancelFlow(
        code,
        api,
        object : LiveTradeCancelFlow.Host {
            override fun trade() = _state.value.trade
            override fun run() = this@LiveTradeViewModel.run
            override fun runView() = _state.value.escrowRun
            override suspend fun applyTrade(trade: TradeViewDto) = this@LiveTradeViewModel.applyTrade(trade)
            override suspend fun reload() = this@LiveTradeViewModel.reload()
            override fun update(f: (LiveTradeCancelState) -> LiveTradeCancelState) = _state.update { it.copy(cancel = f(it.cancel)) }
            override fun cancelState() = _state.value.cancel
            override fun apiFailed(e: X2fApiException) {
                sessionProblemOf(e)?.let { p ->
                    restProblem = p
                    _state.update { it.copy(sessionProblem = streamProblem ?: restProblem) }
                }
            }
        },
        this.scope,
        clockMs,
    )

    /**
     * Gap 10 (web SelfDestruct.tsx `useSelfDestruct`): fed every trade view this room shows; null without marks. In run
     * mode nothing is purged before the run's integrity verdict (review N1, [integrityVerdictReady]).
     */
    val selfDestruct: TradeSelfDestruct? = localMarks?.let { marks ->
        TradeSelfDestruct(normalizedCode, marks, this.scope).also { sd ->
            this.scope.launch {
                kotlinx.coroutines.flow.combine(state, noRunHere, runPassedVerification) { s, none, passed ->
                    s.trade to (roomIntegrityFailed(s) || !integrityVerdictReady(runMode, none, s.escrowRun, passed))
                }.distinctUntilChanged().collect { (t, broken) -> if (t != null) sd.onView(t, broken) }
            }
        }
    }

    /** Gap 11 (web warned.ts, ReleaseWarning.tsx): the seller's release warning, once per trade; null without marks. */
    val releaseWarnings: ReleaseWarnings? = localMarks?.let { ReleaseWarnings(it, normalizedCode, this.scope) }

    /** Web confirmSkip.ts `setConfirmUser` (the trade room sets it from the session): whose "Do not show again" ticks apply. */
    fun setConfirmUser(name: String?) {
        releaseWarnings?.setConfirmUser(name)
    }

    init {
        escrowRuns?.let { source ->
            this.scope.launch {
                // A failed open is asked again while the room is open, and is never "no run here" (review F1).
                val opened = openEscrowRunRetrying(source, code, { escrowClosed }, escrowOpenRetryMs, onFailure = { refreshEscrowView() })
                val h: EscrowRunHandle = when (opened) {
                    EscrowRunOpen.Closed -> return@launch
                    EscrowRunOpen.NoRun -> {
                        noRunHere.value = true
                        return@launch refreshEscrowView()
                    }
                    is EscrowRunOpen.Opened -> opened.handle
                }
                if (escrowClosed) return@launch source.close(code)
                run = h
                h.status.collect { st ->
                    if (pastVerifying(st.phase)) runPassedVerification.value = true // before the view shows the phase
                    onRunStatus(st)
                }
            }
        }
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

    /** The user's (or a sent proof's) refresh: the dispute is read again too, whatever its interval. */
    fun refresh() {
        scope.launch { reload(forceDispute = true) }
    }

    /**
     * Web DisputeScreen `setInterval(reload, POLL_MS)`: while the dispute room shows (the screen runs this in its
     * composition and cancels it on leaving), the trade and the dispute are read again every [disputePollMs]; a
     * moderator's join or ruling may have no live event of its own.
     */
    suspend fun pollDisputeWhileShown() {
        while (true) {
            delay(disputePollMs)
            reloadTradeOnly(forceDispute = true)
        }
    }

    fun onMarkPaid() {
        scope.launch { markPaid() }
    }

    /** [expectPrivate]: the lane the draft was started in (the composer's private tint then); null for whichever is current. */
    fun onSendChat(text: String, expectPrivate: Boolean? = null) {
        scope.launch { sendChat(text, expectPrivate) }
    }

    /**
     * The composer took back the [LiveTradeUiState.returnedDraft] with [token]: it is cleared, so it is
     * never put back twice (a rotation, a return to the room). A newer one is kept.
     */
    fun onReturnedDraftTaken(token: Long) {
        _state.update { s -> if (s.returnedDraft?.token == token) s.copy(returnedDraft = null) else s }
    }

    /** [confirmFinish]: the user explicitly confirmed finishing a release this device did not start. */
    fun onRelease(confirmFinish: Boolean = false) {
        scope.launch { release(confirmFinish) }
    }

    /**
     * The payment-proof form's "Send proof" ([PaymentProofRules]); [done] gets the outcome on the main scope. The tx key
     * is passed through, never kept here.
     */
    fun onSendPaymentProof(txHash: String, txKey: String, done: (PaymentProofResult) -> Unit) {
        scope.launch { done(sendPaymentProof(txHash, txKey)) }
    }

    /**
     * Sends the seller's proof only while the form is due; reloads after the API took it. One send at a time: the form
     * that left the screen mid-send and came back (its own busy flag gone) can never send a second one meanwhile.
     */
    suspend fun sendPaymentProof(txHash: String, txKey: String): PaymentProofResult {
        if (!_state.value.paymentProofDue) return PaymentProofResult.Refused("not-due", PaymentProofRules.proofRefusalText("wrong-state"))
        if (!proofInFlight.compareAndSet(false, true)) return PaymentProofResult.Refused("in-flight", PaymentProofRules.proofRefusalText("proof-in-flight"))
        _state.update { it.copy(paymentProofSending = true) }
        try {
            val r = PaymentProofs.send(proofSender, code, txHash, txKey)
            if (r is PaymentProofResult.Sent) refresh()
            return r
        } finally {
            proofInFlight.set(false)
            _state.update { it.copy(paymentProofSending = false) }
        }
    }

    /** "Yes, it's my wallet" on the payout prompt; [promptToken] is the [LiveTradeUiState.payoutPromptToken] it showed. */
    fun onConfirmPayout(promptToken: String) {
        scope.launch { confirmPayout(promptToken) }
    }

    // ----- Loading --------------------------------------------------------------------------

    /** Reloads the trade, the chat (new envelopes) and, while disputed, the ruling statement; [forceDispute] reads the dispute whatever its interval. */
    suspend fun reload(forceDispute: Boolean = false) {
        val ok = loadLock.withLock {
            val trade = fetchTrade() ?: run {
                _state.update { it.copy(loading = false) }
                return@withLock false
            }
            restProblem = null
            _state.update { it.copy(loading = false, lastError = null, sessionProblem = streamProblem) }
            applyTradeLocked(trade)
            true
        }
        if (ok) {
            loadDisputeOutcome(forceDispute)
            loadChat()
        }
    }

    private suspend fun reloadTradeOnly(forceDispute: Boolean = false) {
        if (loadLock.withLock { fetchTrade()?.let { applyTradeLocked(it) } } != null) loadDisputeOutcome(forceDispute)
    }

    /** Writes [trade] and the escrow view under [loadLock], so a stale read never overwrites a newer one. */
    private suspend fun applyTrade(trade: TradeViewDto) {
        loadLock.withLock { applyTradeLocked(trade) }
        loadDisputeOutcome()
    }

    private suspend fun applyTradeLocked(trade: TradeViewDto) {
        // web useServerClock: a new `serverNow` re-anchors the clock deadlines are read against.
        ServerClock.of(trade.serverNow, clockMs)?.let { serverClock = it }
        _state.update { it.copy(trade = trade) }
        cancelFlow.onTrade(trade)
        updateEscrowView(trade)
    }

    /**
     * The dispute room reads the dispute for the trade view just applied ([LiveDisputeRoom.onTrade]); the seller of a
     * trade with a dispute gets the latest ruling's outcome from it (web DisputeScreen), for the pay form only. A
     * failed re-read keeps the last, as the web keeps its last view.
     */
    private suspend fun loadDisputeOutcome(force: Boolean = false) {
        val trade = _state.value.trade ?: return
        disputeRoom.onTrade(trade, force)
        // One read path (the dispute room, both roles): the outcome is only ever the seller's (pay form); the rating's
        // re-read watches the dispute's status, round and outcome for either side (gap 12, web DisputeRuling `watch`).
        val d = if (DisputeRoomRules.hasDispute(trade)) disputeRoom.state.value.dispute else null
        val outcome = d?.ruling?.outcome
        _state.update {
            it.copy(
                disputeOutcome = if (trade.role == ROLE_SELLER) outcome else null,
                disputeWatch = d?.let { v -> DisputeWatch(v.status, v.round, outcome) },
            )
        }
    }

    private suspend fun fetchTrade(): TradeViewDto? = try {
        api.trades.get(code)
    } catch (e: CancellationException) {
        throw e
    } catch (e: Exception) {
        fail(e)
        null
    }

    private suspend fun loadChat() {
        chatLock.withLock {
            try {
                readChatLocked(chatIdLocked(), cold = false)
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                fail(e)
            }
        }
    }

    private suspend fun chatIdLocked(): String = _state.value.chatId ?: api.chat.forTrade(code).chat.also { id ->
        _state.update { it.copy(chatId = id) }
    }

    /**
     * How a read went: it reached the chat's end, the highest verified seq seen from this device's role,
     * and why nothing was read ([LiveChatStatus.problem]), or null.
     */
    private class ChatRead(
        val complete: Boolean,
        val highestOwnSeq: Long?,
        val problem: String? = null,
        val highestOwnLaneSeq: Long? = null,
        /** A private lane line waited for the lane key ([LiveChatOpen.NotYet]): the next refresh reads the lane. */
        val laneWanted: Boolean = false,
    )

    /**
     * Reads envelopes past the cursor ([cold]: from the chat's first envelope) and opens each through the
     * codec, after refreshing the chat's session. As the web (engine.ts readAll): a moderator line is
     * shown only once it opens, which it does only while a dispute is open; one that does not open is
     * never shown, and outside a dispute it holds the cursor (it is read again on a later load, so it
     * shows once a dispute opens). Lines are kept by id, in the server's order.
     */
    private suspend fun readChatLocked(chat: String, cold: Boolean): ChatRead {
        val first = readPagesLocked(chat, cold)
        // A lane line came before this device held the lane key: one more read, whose refresh reads the
        // lane (web engine.ts reads it at once, inside the same sync); the cursor stopped before that line.
        val read = if (first.problem == null && first.laneWanted) {
            val again = readPagesLocked(chat, cold = false)
            ChatRead(
                complete = first.complete && again.complete,
                highestOwnSeq = maxOfNullable(first.highestOwnSeq, again.highestOwnSeq),
                problem = again.problem,
                highestOwnLaneSeq = maxOfNullable(first.highestOwnLaneSeq, again.highestOwnLaneSeq),
                laneWanted = again.laneWanted,
            )
        } else {
            first
        }
        if (read.problem == null) {
            val on = try {
                chatCodec.privateMode(chat)
            } catch (e: CancellationException) {
                throw e
            } catch (_: Exception) {
                false
            }
            _state.update { it.copy(chatPrivateMode = on) }
        } else {
            _state.update { it.copy(chatPrivateMode = false) }
        }
        return read
    }

    private fun maxOfNullable(a: Long?, b: Long?): Long? = if (a == null) b else if (b == null) a else maxOf(a, b)

    private suspend fun readPagesLocked(chat: String, cold: Boolean): ChatRead {
        val status = chatCodec.refresh(chat)
        // The refresh met a purge and the codec erased the chat: what this room held for it goes too.
        if (status.problem == LiveChatProblem.PURGED) return purgedLocked(chat, erased = true)
        // As the web ChatPanel: a failed re-sync keeps the last snapshot (its lines, its phase and the
        // composer); "Couldn't open the chat" is only for a chat that never loaded.
        if (!LiveChatProblem.isLoadFailure(status.problem)) chatSettled = true
        if (!(chatSettled && LiveChatProblem.isLoadFailure(status.problem))) _state.update { it.copy(chatProblem = status.problem) }
        // As the web (engine.ts syncLocked): no session, no read. Envelopes read now could not be opened,
        // and moving the cursor past them would leave them unreadable once the session comes up.
        status.problem?.let { return ChatRead(false, null, it) }
        _state.update { it.copy(chatSystemCalled = status.systemCalled) }
        val myRole = _state.value.trade?.role
        val channel = runCatching { ChatProtocolV2.chatChannel(chat) }.getOrNull()
        var after = if (cold) null else lastEnvelopeId
        var cursor = after
        var held = false
        var laneWanted = false
        var highestOwn: Long? = null
        var highestOwnLane: Long? = null
        val maxPages = if (cold) MAX_COLD_PAGES else MAX_ENVELOPE_PAGES
        var pages = 0
        while (pages++ < maxPages) {
            val page = try {
                api.chat.envelopes(chat, after = after)
            } catch (e: X2fApiException) {
                if (LiveChatProblem.isPurged(e)) return purgedLocked(chat, erased = false)
                throw e
            }
            if (page.envelopes.isEmpty()) return ChatRead(true, highestOwn, null, highestOwnLane, laneWanted).also { lastEnvelopeId = cursor }
            val decoded = ArrayList<LiveChatMessage>(page.envelopes.size)
            for (env in page.envelopes) {
                val opened = try {
                    chatCodec.openLine(chat, env)
                } catch (e: CancellationException) {
                    throw e
                } catch (_: Exception) {
                    null
                }
                val line = opened as? LiveChatOpen.Line
                if (opened == LiveChatOpen.NotYet) {
                    // web LaneNotYet: no line, and the cursor stops before it until the lane key is held.
                    held = true
                    laneWanted = true
                } else if (env.senderRole == ROLE_MOD && line == null) {
                    if (!status.modMayPost) held = true
                } else {
                    decoded += LiveChatMessage(
                        id = env.id,
                        senderRole = env.senderRole,
                        mine = env.senderRole == myRole,
                        at = env.at,
                        text = line?.text,
                        // Only a line opened with the verified lane key is private; the server's `to` never marks one.
                        privateLane = line?.privateLane == true,
                        mode = line?.mode,
                    )
                }
                // Only a line that opened (its signature verified) counts toward this device's own seq, in its own lane.
                if (line != null && myRole != null && env.senderRole == myRole && channel != null) {
                    if (line.privateLane) {
                        ChatProtocolV2.seqOf((env.envelope as? JsonObject)?.get("seq"))?.let { seq -> highestOwnLane = maxOf(highestOwnLane ?: seq, seq) }
                    } else {
                        runCatching { ChatProtocolV2.checkChatEnvelopeV2(env.envelope, channel).seq }.getOrNull()?.let { seq ->
                            highestOwn = maxOf(highestOwn ?: seq, seq)
                        }
                    }
                }
                if (!held) cursor = env.id
            }
            after = page.envelopes.last().id
            lastEnvelopeId = cursor
            _state.update { s -> s.copy(messages = mergeMessages(s.messages, decoded)) }
            if (!page.more) return ChatRead(true, highestOwn, null, highestOwnLane, laneWanted)
        }
        return ChatRead(false, highestOwn, null, highestOwnLane, laneWanted)
    }

    /**
     * The API purged [chat] (410 `chat-purged`): the codec erases this device's copy (unless the refresh
     * already did), the room forgets its cursor and resync, and the chat shows as purged. The lines
     * already on screen stay (web ChatPanel: the lines stay, the composer goes).
     */
    private suspend fun purgedLocked(chat: String, erased: Boolean): ChatRead {
        if (!erased) {
            try {
                chatCodec.purged(chat)
            } catch (e: CancellationException) {
                throw e
            } catch (_: Exception) {
                // Reported as purged all the same; what an erase left behind fails closed on the next read.
            }
        }
        lastEnvelopeId = null
        resyncedChat = null
        chatSettled = true
        _state.update { it.copy(chatProblem = LiveChatProblem.PURGED) }
        return ChatRead(false, null, LiveChatProblem.PURGED)
    }

    /** [old] with [new] added by id (a known id gets the text it now opens to), in the server's id order. */
    private fun mergeMessages(old: List<LiveChatMessage>, new: List<LiveChatMessage>): List<LiveChatMessage> {
        val byId = LinkedHashMap<String, LiveChatMessage>()
        old.forEach { byId[it.id] = it }
        new.forEach { m -> byId[m.id] = byId[m.id]?.let { o -> if (o.text == null) m else o } ?: m }
        // Stable: ids that are not numbers keep their arrival order.
        return byId.values.sortedWith(compareBy(nullsLast()) { it.id.toBigIntegerOrNull() })
    }

    /**
     * A cold re-read of [chat] from its first envelope through the codec, then [LiveChatCodec.resynced]
     * with the highest own seq it verified: what [ProtocolLiveChatCodec] needs before it seals on a new,
     * lost or reset state, so no seq this device already sent is sealed again. Null when done, else the
     * refusal.
     */
    private suspend fun resyncLocked(chat: String): String? {
        val read = readChatLocked(chat, cold = true)
        read.problem?.let { return it }
        if (!read.complete) return "chat-too-long"
        chatCodec.resynced(chat, read.highestOwnSeq, read.highestOwnLaneSeq)
        resyncedChat = chat
        return null
    }

    /** The ruling check, the payout prompt, the Mark Paid block and the release gate, from this device's own facts. */
    private suspend fun updateEscrowView(trade: TradeViewDto) {
        val facts = localFacts(trade.role)
        val ruling = checkRuling(trade, facts)
        val gate = when (val plan = plan(trade, facts, confirmFinish = false)) {
            is Plan.No -> ReleaseGate.Blocked(plan.reason)
            is Plan.Go -> ReleaseGate.Ready(plan.outcome)
            is Plan.NeedsConfirmation -> ReleaseGate.Ready(plan.outcome, needsConfirmation = true)
        }
        val held = run
        // With a run: its prompt, AND this room's own check (a ruling it verified that goes to the seller and pays
        // the buyer nothing never prompts, whatever the run says); never while the run failed.
        val runPrompt = held?.status?.value?.takeIf { it.phase != EscrowRunPhase.ERROR }?.payoutToConfirm?.takeIf {
            shouldPromptPayoutConfirmation(ownRole = trade.role, ownPayoutAddress = it, payoutPinned = false, ruling = verified?.ruling)
        }
        val prompt = if (runMode) runPrompt != null else payoutUnconfirmed(trade, facts)
        val next = if (runMode) runPrompt else if (prompt) facts?.ownPayoutAddress else null
        if (next != promptedPayout || (next != null && promptToken == null)) {
            promptToken = next?.let { UUID.randomUUID().toString() }
        }
        promptedPayout = next
        val funding = held?.status?.value?.takeIf { trade.role == ROLE_SELLER }
        // Web TradeFund: the `funded` mark only from confirmed coins (fundedForGood), never from a 0-conf reading.
        if (trade.role == ROLE_SELLER && fundedForGood(trade, funding?.confirmedAtomic, funding?.sellerFunding?.fundsAtomic)) {
            fundMarks.set(code, FundMark.FUNDED)
        }
        val opened = trade.role == ROLE_SELLER && fundMarks.has(code, FundMark.OPENED)
        val fundedMark = trade.role == ROLE_SELLER && fundMarks.has(code, FundMark.FUNDED)
        // Web TradeFund's effect: re-sent on a later read while this device remembers the hold and the API does not.
        if (opened) scope.launch { fundStarted() }
        _state.update {
            it.copy(
                fundOpened = opened,
                fundFundedMark = fundedMark,
                ruling = ruling,
                promptPayoutConfirmation = prompt,
                payoutToConfirmGlance = promptedPayout?.let(PayoutPinStore::glance),
                payoutPromptToken = promptToken,
                deviceFiatCents = if (runMode) held?.status?.value?.fiatCents?.toString() else facts?.deviceFiatCents,
                markPaidBlock = when {
                    held != null -> runMarkPaidBlock(trade, held.status.value)
                    runMode -> "escrow-not-ready"
                    else -> markPaidBlock(trade, facts)
                },
                releaseGate = when {
                    held != null -> runReleaseGate(trade, held.status.value)
                    runMode -> ReleaseGate.Blocked("escrow-not-ready")
                    else -> gate
                },
            )
        }
    }

    /**
     * This device's facts for the trade. With a [payoutPins] store, the buyer's `payoutPinned` is
     * whether the store holds [LocalEscrowFacts.ownPayoutAddress] (pins are per address, as on the web:
     * one confirmed on another trade counts here too). A failed read is not pinned (fail closed).
     */
    private suspend fun localFacts(role: String): LocalEscrowFacts? {
        val facts = try {
            escrow.localFacts(code, role)
        } catch (e: CancellationException) {
            throw e
        } catch (_: Exception) {
            null
        } ?: return null
        val pins = payoutPins ?: return facts
        if (role != ROLE_BUYER) return facts
        return facts.copy(payoutPinned = pins.isPinned(facts.ownPayoutAddress))
    }

    /** Web runtime.ts `payoutUnconfirmed`, with [shouldPromptPayoutConfirmation] for the ruling case. */
    private fun payoutUnconfirmed(trade: TradeViewDto, facts: LocalEscrowFacts?): Boolean {
        if (facts == null || trade.role != ROLE_BUYER) return false
        if (trade.state in CLOSED_STATES || trade.state == "lapsed") return false
        if (trade.state == "settling" && trade.settling != null && trade.settling != "release") return false
        return shouldPromptPayoutConfirmation(
            ownRole = trade.role,
            ownPayoutAddress = facts.ownPayoutAddress,
            payoutPinned = facts.payoutPinned,
            ruling = verified?.ruling,
        )
    }

    /** Web payModel.ts `payBlock`: why "I've paid" is locked, or null. */
    private fun markPaidBlock(trade: TradeViewDto, facts: LocalEscrowFacts?): String? {
        if (trade.role != ROLE_BUYER) return "not-buyer"
        if (facts == null) return "no-local-escrow"
        if (!facts.payoutPinned) return "payout-not-confirmed"
        if (trade.state != "secured" && trade.state != "paid") return "not-secured"
        val mine = facts.deviceFiatCents ?: return "no-amount"
        if (!CENTS.matches(mine)) return "no-amount"
        if (mine != trade.fiatCents) {
            return if (facts.settlement?.amountAtomic?.toString() == trade.amountAtomic) "total-wrong" else "amount-differs"
        }
        return null
    }

    private suspend fun checkRuling(trade: TradeViewDto, facts: LocalEscrowFacts?): RulingCheck {
        if (trade.state != "disputed" && trade.dispute == null) {
            verified = null
            return RulingCheck.None
        }
        // A ruling verified once for this escrow is kept (the web keeps the first one too).
        verified?.let { v ->
            if (facts != null && v.ruling.escrowAddress == facts.escrowAddress) return RulingCheck.Verified(summaryOf(v.ruling, facts))
        }
        val served = try {
            api.trades.rulingStatement(code)
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            fail(e)
            return RulingCheck.None
        } ?: return RulingCheck.None
        if (facts == null) return RulingCheck.NoLocalEscrow
        val check = verifyRulingStatement(
            statement = served.statement,
            sig = served.sig,
            modSigningPublicHex = modSigningPublicHex,
            expectTrade = code,
            expectEscrowAddress = facts.escrowAddress,
            verifier = rulingVerifier,
        )
        if (check is RulingStatementCheck.Refused) return RulingCheck.Refused(check.reason)
        val statement = (check as RulingStatementCheck.Ok).statement
        // Web runtime.ts loadRuling: a verified winner other than the one recorded first is refused.
        val recorded = facts.firstRecordedWinner
        if (recorded != null && recorded != statement.winner) return RulingCheck.Refused("ruling-winner-flip")
        val ruling = statement.toVerifiedRuling(code, facts.escrowAddress) ?: return RulingCheck.Refused("amount-out-of-range")
        if (recorded == null) {
            try {
                escrow.recordRulingWinner(code, statement.winner)
            } catch (e: CancellationException) {
                throw e
            } catch (_: Exception) {
                // Not recorded: not kept either, so the next load asks again (fail closed).
                return RulingCheck.Refused("ruling-not-recorded")
            }
        }
        verified = VerifiedStatement(ruling, served)
        return RulingCheck.Verified(summaryOf(ruling, facts))
    }

    private fun summaryOf(r: VerifiedRuling, facts: LocalEscrowFacts) =
        RulingSummary(winner = r.winner, round = r.round, paysThisDevice = r.payouts.any { it.address == facts.ownPayoutAddress })

    // ----- Live events ----------------------------------------------------------------------

    private suspend fun onLiveEvent(event: X2fLiveEvent) {
        when (event) {
            is X2fLiveEvent.Trade -> if (sameTrade(event.code)) reloadTradeOnly()
            is X2fLiveEvent.Accepted -> if (sameTrade(event.code)) reloadTradeOnly()
            // The trade's state and dispute mark stay the same: the dispute is read whatever its interval.
            is X2fLiveEvent.ModeratorJoined -> if (sameTrade(event.code)) reloadTradeOnly(forceDispute = true)
            is X2fLiveEvent.ProofRequested -> if (sameTrade(event.code)) reloadTradeOnly(forceDispute = true)
            is X2fLiveEvent.Chat -> if (event.chat == _state.value.chatId) loadChat()
            else -> Unit
        }
    }

    private fun sameTrade(other: String): Boolean = (normalizeTradeCode(other) ?: other.trim().uppercase()) == normalizedCode

    // ----- Actions --------------------------------------------------------------------------

    /** The open form's "Open dispute": runs [openDispute] in the view model's scope, so it completes whatever the screen does. */
    fun onOpenDispute(reason: String, note: String, done: (LiveActionResult) -> Unit) {
        scope.launch { done(openDispute(reason, note)) }
    }

    /**
     * Opens a dispute (web DisputeScreen `onOpen` over dispute/api.ts `openDispute`): only while the trade allows one
     * now by the server's clock ([DisputeOpenRules.entry]), with one of this side's reasons and a note of at most
     * [DisputeOpenRules.NOTE_MAX] characters. A 400 `grant-required` is answered once with this trader's signed grant
     * of the chat key to the attested moderator, made on this device ([LiveChatCodec.grant]). Then the trade is read
     * again. Nothing is sent while another action runs.
     */
    suspend fun openDispute(reason: String, note: String): LiveActionResult = action(LiveTradeAction.OPEN_DISPUTE) {
        val trade = _state.value.trade ?: return@action LiveActionResult.Refused("not-loaded")
        val now = serverNow() ?: return@action LiveActionResult.Refused("not-loaded")
        if (DisputeOpenRules.entry(trade, now) != DisputeOpenRules.Entry.Open) {
            return@action LiveActionResult.Refused(if (DisputeOpenRules.refundWindowClosed(trade, now)) "too-late" else "dispute-not-open")
        }
        if (DisputeOpenRules.reasonsFor(trade.role).none { it.first == reason }) return@action LiveActionResult.Refused("bad-reason")
        if (note.length > DisputeOpenRules.NOTE_MAX) return@action LiveActionResult.Refused("note-too-long")
        val opened = try {
            openDispute(
                call = disputeOpener,
                code = code,
                reason = reason,
                note = note,
                chatOf = { chatLock.withLock { chatIdLocked() } },
                grant = chatCodec::grant,
                disputeAt = { isoMsOf(clockMs()) },
            )
        } catch (e: X2fApiException) {
            fail(e)
            if (e.status == 409) reloadTradeOnly()
            return@action LiveActionResult.Failed(e.error.code)
        } catch (e: DisputeOpenRefused) {
            _state.update { it.copy(lastError = e.code) }
            return@action LiveActionResult.Failed(e.code)
        }
        _state.update { it.copy(openedDispute = opened, lastError = null) }
        reloadTradeOnly()
        LiveActionResult.Done
    }

    /**
     * The buyer's "I've paid" (web PaidFlowSheet.tsx): sends `{ type: "mark-paid", fiatCents }` with
     * this device's own total, only while [markPaidBlock] is clear (payout pinned, secured, the
     * device's total equals the API's); then records it on the device. 409 re-reads the trade.
     */
    suspend fun markPaid(): LiveActionResult = action(LiveTradeAction.MARK_PAID) {
        val trade = _state.value.trade ?: return@action LiveActionResult.Refused("not-loaded")
        run?.let { return@action runMarkPaid(it, trade) }
        if (runMode) return@action LiveActionResult.Refused("escrow-not-ready")
        val facts = localFacts(trade.role)
        markPaidBlock(trade, facts)?.let { return@action LiveActionResult.Refused(it) }
        if (trade.state != "secured") return@action LiveActionResult.Refused("wrong-state")
        val cents = facts!!.deviceFiatCents!!
        val next = try {
            api.trades.postEvent(code, TradeEventRequest(type = "mark-paid", fiatCents = cents))
        } catch (e: X2fApiException) {
            fail(e)
            if (e.status == 409) reloadTradeOnly()
            return@action LiveActionResult.Failed(e.error.code)
        }
        // As the web: a failure here leaves the trade paid on the server and not recorded on this device.
        runCatching { escrow.recordPaid(code, cents) }
        applyTrade(next)
        LiveActionResult.Done
    }

    /**
     * Web TradeFund `WalletFooter.open`: the seller's hold completed. True only the first time for this trade on this
     * device (the caller then opens the wallet with the `monero:` link it was shown); records the `opened` mark and
     * posts `fund-started` after it. Refused (false) for anything but the seller of a trade in setup or funding.
     */
    fun claimWalletOpen(): Boolean {
        val trade = _state.value.trade ?: return false
        if (trade.role != ROLE_SELLER || (trade.state != "setup" && trade.state != "funding")) return false
        if (fundMarks.has(code, FundMark.OPENED)) return false
        fundMarks.set(code, FundMark.OPENED)
        _state.update { it.copy(fundOpened = true) }
        scope.launch { fundStarted() }
        return true
    }

    /** Web FundFallback: copying the address or amount counts as tapping "Fund escrow". */
    fun onFundStarted() {
        scope.launch { fundStarted() }
    }

    /**
     * Web TradeFund `fundStarted` (Revision 2026-10-29b): posts `{ type: "fund-started" }` once, only for the seller
     * of a trade in `funding` the API has not recorded it for. From then on the seller can never walk away. A refusal
     * or a lost answer is retried only on a later read (while the `opened` mark is kept). True when it was posted now.
     */
    suspend fun fundStarted(): Boolean {
        val trade = _state.value.trade ?: return false
        if (trade.role != ROLE_SELLER || trade.state != "funding" || trade.fundStartedAt != null) return false
        if (!fundSent.compareAndSet(false, true)) return false
        val next = try {
            api.trades.postEvent(code, TradeEventRequest(type = "fund-started"))
        } catch (e: CancellationException) {
            fundSent.set(false)
            throw e
        } catch (_: Exception) {
            fundSent.set(false)
            return false
        }
        applyTrade(next)
        return true
    }

    fun onCancelTrade() {
        scope.launch { cancelTrade() }
    }

    /**
     * Web SetupStatus.tsx `CancelTrade` for the seller: `walk-away` while [sellerMayWalkAway] (setup, or funding before
     * "Fund escrow" and before any coins), else `propose-cancel` in funding while none is proposed (the buyer must
     * accept it). A 409 means the trade moved on (`cancel-too-late`).
     */
    suspend fun cancelTrade(): LiveActionResult = action(LiveTradeAction.CANCEL) {
        val trade = _state.value.trade ?: return@action LiveActionResult.Refused("not-loaded")
        if (trade.role != ROLE_SELLER) return@action LiveActionResult.Refused("not-seller")
        val type = when {
            sellerMayWalkAway(trade) -> "walk-away"
            trade.state == "funding" && trade.cancelProposedBy == null -> "propose-cancel"
            else -> return@action LiveActionResult.Refused("cannot-cancel")
        }
        val next = try {
            api.trades.postEvent(code, TradeEventRequest(type = type))
        } catch (e: X2fApiException) {
            fail(e)
            if (e.status == 409) {
                _state.update { it.copy(lastError = "cancel-too-late") }
                reloadTradeOnly()
                return@action LiveActionResult.Failed("cancel-too-late")
            }
            return@action LiveActionResult.Failed(e.error.code)
        }
        applyTrade(next)
        LiveActionResult.Done
    }

    /**
     * Seals [text] on the device and posts it to the trade's chat, then reads new envelopes. The text is
     * sent as typed, not trimmed (web ChatPanel sends its draft as is; only a blank one is not sent).
     * Before the first send on the chat in this room, and again whenever the codec says its state was
     * reset, the chat is re-read cold and [LiveChatCodec.resynced] called. A post the API refuses as
     * `stale-seq` is sealed again once, after reading what is new (web engine.ts `post`).
     *
     * Private moderator lanes (web engine.ts `send`): the line goes to the moderator alone (v3, this
     * trader's lane) while the moderator's private mode is on, as the read just before sealing finds it,
     * else to the shared chat. [expectPrivate] is the lane the draft was started in: when the mode is no
     * longer that one, nothing is sealed or sent (`mode-changed`) and the draft is handed back
     * ([LiveTradeUiState.returnedDraft]), so a private draft never reaches the other trader.
     */
    suspend fun sendChat(text: String, expectPrivate: Boolean? = null): LiveActionResult = action(LiveTradeAction.SEND_CHAT) {
        if (text.isBlank()) return@action LiveActionResult.Refused("empty")
        if (_state.value.trade == null) return@action LiveActionResult.Refused("not-loaded")
        val chat = chatLock.withLock { chatIdLocked() }
        for (attempt in 0..1) {
            val envelope = try {
                sealResynced(chat, text, expectPrivate)
            } catch (e: LiveChatUnavailableException) {
                if (e.reason == ProtocolLiveChatCodec.MODE_CHANGED) {
                    _state.update { it.copy(returnedDraft = ReturnedDraft(text, expectPrivate == true, returnedDraftTokens.incrementAndGet())) }
                }
                return@action LiveActionResult.Refused(e.reason)
            }
            try {
                api.chat.postEnvelope(chat, envelope)
            } catch (e: X2fApiException) {
                if (attempt == 0 && e.status == 409 && e.error.code == STALE_SEQ) {
                    loadChat()
                    continue
                }
                if (LiveChatProblem.isPurged(e)) {
                    chatLock.withLock { purgedLocked(chat, erased = false) }
                    return@action LiveActionResult.Refused(LiveChatProblem.PURGED)
                }
                fail(e)
                return@action LiveActionResult.Failed(e.error.code)
            }
            break
        }
        loadChat()
        LiveActionResult.Done
    }

    /**
     * Seals under [chatLock], resyncing first when this room has not yet (or the codec's state was reset).
     * With [expectPrivate] (a draft from the composer), what is new is read first, as the web's send syncs
     * first, so the lane is chosen by the moderator's latest private mode.
     */
    private suspend fun sealResynced(chat: String, text: String, expectPrivate: Boolean?): JsonObject = chatLock.withLock {
        if (resyncedChat != chat) {
            resyncLocked(chat)?.let { throw LiveChatUnavailableException(it) }
        } else if (expectPrivate != null) {
            readChatLocked(chat, cold = false).problem?.let { throw LiveChatUnavailableException(it) }
        }
        try {
            chatCodec.sealLine(chat, text, expectPrivate)
        } catch (e: LiveChatUnavailableException) {
            if (e.reason != ProtocolLiveChatCodec.RESYNC_REQUIRED) throw e
            resyncedChat = null
            resyncLocked(chat)?.let { throw LiveChatUnavailableException(it) }
            chatCodec.sealLine(chat, text, expectPrivate)
        }
    }

    /**
     * Release (or a verified dispute payout). Every check of [plan] runs first; on a refusal nothing
     * is posted and nothing is signed. The seller's release posts `release-started` before signing
     * (web SellerConfirm.tsx); one this device did not start needs [confirmFinish]. The wallet engine
     * re-checks [evaluateCosign] before it signs.
     */
    suspend fun release(confirmFinish: Boolean = false): LiveActionResult = action(LiveTradeAction.RELEASE) {
        val trade = _state.value.trade ?: return@action LiveActionResult.Refused("not-loaded")
        run?.let { return@action runRelease(it, trade) }
        if (runMode) return@action blocked("escrow-not-ready")
        val facts = localFacts(trade.role)
        val go = when (val plan = plan(trade, facts, confirmFinish)) {
            is Plan.No -> return@action blocked(plan.reason)
            is Plan.NeedsConfirmation -> return@action blocked("confirm-required")
            is Plan.Go -> plan
        }
        if (go.outcome == EscrowOutcome.RELEASE && trade.role == ROLE_SELLER) {
            releaseAskedHere = true
            if (trade.state != "settling") {
                try {
                    applyTrade(api.trades.postEvent(code, TradeEventRequest(type = "release-started")))
                } catch (e: X2fApiException) {
                    // The API answered: nothing was started.
                    releaseAskedHere = false
                    fail(e)
                    return@action LiveActionResult.Failed(e.error.code)
                }
            }
        }
        val signed = wallet.cosignTransaction(
            tradeCode = code,
            escrowAddress = go.facts.escrowAddress,
            outcome = go.outcome,
            ownRole = trade.role,
            ownPayoutAddress = go.facts.ownPayoutAddress,
            payoutPinned = go.facts.payoutPinned,
            outputs = go.settlement.payouts.map { PayoutOutput(it.address, it.amountAtomic) },
            ruling = go.ruling,
            firstRecordedWinner = go.facts.firstRecordedWinner,
            unsignedTxHex = go.settlement.unsignedTxHex,
        )
        when (signed) {
            is SignTxResult.Refused -> blocked(signed.reason)
            is SignTxResult.Signed -> {
                escrow.handOff(code, go.outcome, signed)
                _state.update { it.copy(lastTxHash = signed.txHash, lastError = null) }
                reloadTradeOnly()
                LiveActionResult.Done
            }
        }
    }

    /**
     * The buyer confirmed on this device that the prompted payout address is their own wallet (web
     * runtime.ts `confirm-payout`): pins exactly the address the prompt showed ([promptToken] is the
     * token of the prompt the user tapped; a stale one is `payout-changed`), reads it back, and
     * re-runs the escrow view (prompt, "I've paid" block, release gate). Nothing is sent to the API.
     * Idempotent: an address already pinned (here or on another trade) is Done with nothing written.
     * Refused when there is no prompt (so never under a verified seller ruling that does not pay the
     * buyer) or when the device's address changed since the prompt.
     */
    suspend fun confirmPayout(promptToken: String): LiveActionResult = action(LiveTradeAction.CONFIRM_PAYOUT) {
        val pins = payoutPins ?: return@action LiveActionResult.Refused("no-pin-store")
        val trade = _state.value.trade ?: return@action LiveActionResult.Refused("not-loaded")
        if (trade.role != ROLE_BUYER) return@action LiveActionResult.Refused("not-buyer")
        run?.let { return@action runConfirmPayout(it, promptToken) }
        if (runMode) return@action LiveActionResult.Refused("no-payout-prompt")
        val facts = localFacts(trade.role) ?: return@action LiveActionResult.Refused("no-local-escrow")
        val address = facts.ownPayoutAddress
        if (address.isEmpty()) return@action LiveActionResult.Refused("no-payout-address")
        if (facts.payoutPinned) {
            refreshEscrowView()
            return@action LiveActionResult.Done
        }
        val shown = promptedPayout ?: return@action LiveActionResult.Refused("no-payout-prompt")
        // The tap must be on the prompt now current, for the address the device holds now.
        if (promptToken != this.promptToken || shown != address) {
            refreshEscrowView()
            return@action LiveActionResult.Refused("payout-changed")
        }
        try {
            pins.pin(address)
        } catch (_: PayoutPinException) {
            _state.update { it.copy(lastError = "payout-not-saved") }
            return@action LiveActionResult.Failed("payout-not-saved")
        }
        // Read back: confirmed only once the pin is stored (web: checkPin(true), then `payoutPinned`).
        if (!pins.isPinned(address)) {
            _state.update { it.copy(lastError = "payout-not-saved") }
            return@action LiveActionResult.Failed("payout-not-saved")
        }
        refreshEscrowView()
        _state.update { it.copy(lastError = null) }
        LiveActionResult.Done
    }

    // ----- The escrow run (Track 14) --------------------------------------------------------

    private suspend fun onRunStatus(st: EscrowRunStatus) {
        _state.update { it.copy(escrowRun = EscrowRunView.of(st)) }
        refreshEscrowView()
    }

    private fun runMarkPaidBlock(trade: TradeViewDto, st: EscrowRunStatus): String? = runPayBlock(trade, st)

    /**
     * Release over the run: only the seller taps it (web act `release`); the buyer's party co-signs a release on its
     * own (web autoKind), only to its pinned payout, so the buyer has no button.
     */
    private fun runReleaseGate(trade: TradeViewDto, st: EscrowRunStatus): ReleaseGate {
        if (_state.value.sessionProblem != null) return ReleaseGate.Blocked("session")
        if (st.phase == EscrowRunPhase.ERROR) return ReleaseGate.Blocked(st.error ?: "escrow-failed")
        if (st.escrowAddress == null) return ReleaseGate.Blocked("escrow-not-ready")
        if (trade.role != ROLE_SELLER) return ReleaseGate.Blocked("buyer-cosigns")
        if (st.intentKind == "release") return ReleaseGate.Blocked("release-under-way")
        if (trade.state != "secured" && trade.state != "paid") return ReleaseGate.Blocked("wrong-state")
        if (!trade.releasable) return ReleaseGate.Blocked("not-releasable")
        return ReleaseGate.Ready(EscrowOutcome.RELEASE)
    }

    private suspend fun runMarkPaid(h: EscrowRunHandle, trade: TradeViewDto): LiveActionResult {
        val st = h.status.value
        runMarkPaidBlock(trade, st)?.let { return LiveActionResult.Refused(it) }
        if (trade.state != "secured") return LiveActionResult.Refused("wrong-state")
        val cents = st.fiatCents!!
        try {
            h.act(EscrowRunAction.Paid(cents)) // fixed and signed (trade.paid) on the device first, as the web
        } catch (e: EscrowRunRefused) {
            return LiveActionResult.Refused(e.reason)
        }
        val next = try {
            api.trades.postEvent(code, TradeEventRequest(type = "mark-paid", fiatCents = cents.toString()))
        } catch (e: X2fApiException) {
            fail(e)
            if (e.status == 409) reloadTradeOnly()
            return LiveActionResult.Failed(e.error.code)
        }
        applyTrade(next)
        return LiveActionResult.Done
    }

    private suspend fun runRelease(h: EscrowRunHandle, trade: TradeViewDto): LiveActionResult {
        when (val g = runReleaseGate(trade, h.status.value)) {
            is ReleaseGate.Blocked -> return blocked(g.reason)
            is ReleaseGate.Ready -> Unit
        }
        try {
            // The API records the release first (web SellerConfirm.tsx), then the device's party builds it.
            applyTrade(api.trades.postEvent(code, TradeEventRequest(type = "release-started")))
        } catch (e: X2fApiException) {
            fail(e)
            return LiveActionResult.Failed(e.error.code)
        }
        return try {
            h.act(EscrowRunAction.Release)
            LiveActionResult.Done
        } catch (e: EscrowRunRefused) {
            blocked(e.reason)
        }
    }

    private suspend fun runConfirmPayout(h: EscrowRunHandle, promptToken: String): LiveActionResult {
        val shown = promptedPayout ?: return LiveActionResult.Refused("no-payout-prompt")
        if (promptToken != this.promptToken || shown != h.status.value.payoutToConfirm) {
            refreshEscrowView()
            return LiveActionResult.Refused("payout-changed")
        }
        return try {
            h.act(EscrowRunAction.ConfirmPayout(shown))
            refreshEscrowView()
            _state.update { it.copy(lastError = null) }
            LiveActionResult.Done
        } catch (e: EscrowRunRefused) {
            if (e.reason == "payout-not-saved") _state.update { it.copy(lastError = e.reason) }
            if (e.reason == "payout-not-saved") LiveActionResult.Failed(e.reason) else LiveActionResult.Refused(e.reason)
        }
    }

    /**
     * Stops this room's escrow run (its party: channel.stop(), the wallet closed; its signals). Called when the
     * room is torn down (LiveTradeGraph.releaseRoom, [onCleared]). Idempotent.
     */
    fun closeEscrow() {
        cancelFlow.stop()
        if (escrowClosed) return
        escrowClosed = true
        run = null
        escrowRuns?.close(code)
    }

    override fun onCleared() {
        closeEscrow()
        super.onCleared()
    }

    /** Re-runs the escrow view on the trade already loaded (the web's `poke`), without a request. */
    private suspend fun refreshEscrowView() {
        loadLock.withLock { _state.value.trade?.let { updateEscrowView(it) } }
    }

    private fun blocked(reason: String): LiveActionResult {
        _state.update { it.copy(releaseGate = ReleaseGate.Blocked(reason), lastError = reason) }
        return LiveActionResult.Refused(reason)
    }

    private sealed interface Plan {
        data class No(val reason: String) : Plan
        data class NeedsConfirmation(val outcome: EscrowOutcome) : Plan
        class Go(
            val outcome: EscrowOutcome,
            val facts: LocalEscrowFacts,
            val settlement: UnsignedSettlement,
            val ruling: VerifiedRuling?,
        ) : Plan
    }

    /**
     * The outcome this device may sign now, or why not (web policy.ts `check`): the kind from the
     * trade's state; this device's own facts; the expected set from [payoutsFor]; the offered set
     * equal to it; for a ruling, the statement re-verified with that winner and set; [evaluateCosign].
     */
    private suspend fun plan(trade: TradeViewDto, facts: LocalEscrowFacts?, confirmFinish: Boolean): Plan {
        if (_state.value.sessionProblem != null) return Plan.No("session")
        val role = trade.role
        if (role != ROLE_BUYER && role != ROLE_SELLER) return Plan.No("invalid-role")
        val v = verified
        val (outcome, kind) = when {
            trade.state == "disputed" -> when (v?.ruling?.winner) {
                ROLE_BUYER -> EscrowOutcome.DISPUTE_BUYER to SettlementKind.DISPUTE_BUYER
                ROLE_SELLER -> EscrowOutcome.DISPUTE_SELLER to SettlementKind.DISPUTE_SELLER
                else -> return Plan.No("missing-ruling")
            }
            trade.state == "secured" || trade.state == "paid" -> EscrowOutcome.RELEASE to SettlementKind.RELEASE
            trade.state == "settling" && trade.settling == "release" -> EscrowOutcome.RELEASE to SettlementKind.RELEASE
            trade.state == "settling" -> return Plan.No("not-a-release")
            else -> return Plan.No("wrong-state")
        }
        val startsRelease = outcome == EscrowOutcome.RELEASE && role == ROLE_SELLER && trade.state != "settling"
        if (startsRelease && !trade.releasable) return Plan.No("not-releasable")
        if (facts == null) return Plan.No("no-local-escrow")
        val s = facts.settlement ?: return Plan.No("no-settlement-facts")

        // The API's view must agree with the deal this device holds (web policy.ts check).
        if (s.balanceAtomic <= 0) return Plan.No("no-balance")
        if (trade.poster != s.poster || trade.amountAtomic != s.amountAtomic.toString()) return Plan.No("deal-mismatch")
        val signedMine = if (role == ROLE_BUYER) s.signedBuyerPayout else s.signedSellerRefund
        if (signedMine.isEmpty()) return Plan.No("deal-mismatch")
        val accepted = if (role == ROLE_BUYER) {
            (s.signedLienRecovery?.amountAtomic ?: 0L) == s.acceptedLienRecoveryAtomic && s.signedBuyerFeeOwedAtomic == s.acceptedBuyerFeeOwedAtomic
        } else {
            (s.signedSellerLienRecovery?.amountAtomic ?: 0L) == s.acceptedSellerLienRecoveryAtomic && s.signedSellerFeeOwedAtomic == s.acceptedSellerFeeOwedAtomic
        }
        if (!accepted) return Plan.No("terms-not-accepted")
        // Plan 6 Task 17: the buyer's own payout counts as pinned only when it is the signed one.
        val payoutPinned = facts.payoutPinned && (role != ROLE_BUYER || facts.ownPayoutAddress == s.signedBuyerPayout)

        val expected = try {
            payoutsFor(
                PayoutFacts(
                    kind = kind,
                    amountAtomic = s.amountAtomic,
                    poster = s.poster,
                    balanceAtomic = s.balanceAtomic,
                    buyerPayout = s.signedBuyerPayout,
                    sellerRefund = s.signedSellerRefund,
                    feeWallet = feeWallets.feeWallet,
                    payrollWallet = feeWallets.payrollWallet,
                    lienRecovery = s.signedLienRecovery,
                    sellerLienRecovery = s.signedSellerLienRecovery,
                    buyerFeeOwedAtomic = s.signedBuyerFeeOwedAtomic,
                    sellerFeeOwedAtomic = s.signedSellerFeeOwedAtomic,
                ),
            )
        } catch (e: CancellationException) {
            throw e
        } catch (_: Exception) {
            return Plan.No("no-payout-set")
        }
        val settlement = runCatching { escrow.pendingSettlement(code, outcome) }.getOrNull()
            ?: return Plan.No("no-settlement")
        if (settlement.payouts != expected) return Plan.No("settlement-mismatch")

        var ruling: VerifiedRuling? = null
        if (kind == SettlementKind.DISPUTE_BUYER || kind == SettlementKind.DISPUTE_SELLER) {
            val r = v!!
            val check = verifyRulingStatement(
                statement = r.served.statement,
                sig = r.served.sig,
                modSigningPublicHex = modSigningPublicHex,
                expectTrade = code,
                expectEscrowAddress = facts.escrowAddress,
                expectWinner = r.ruling.winner,
                expectPayouts = expected.map { PayoutOutput(it.address, it.amountAtomic) },
                verifier = rulingVerifier,
            )
            if (check is RulingStatementCheck.Refused) return Plan.No(check.reason)
            if (facts.firstRecordedWinner != null && facts.firstRecordedWinner != r.ruling.winner) return Plan.No("ruling-winner-flip")
            ruling = r.ruling
        }

        val decision = evaluateCosign(
            outcome = outcome,
            ownRole = role,
            ownPayoutAddress = facts.ownPayoutAddress,
            payoutPinned = payoutPinned,
            outputs = settlement.payouts.map { PayoutOutput(it.address, it.amountAtomic) },
            ruling = ruling,
            expectedTradeCode = code,
            expectedEscrowAddress = facts.escrowAddress,
            firstRecordedWinner = facts.firstRecordedWinner,
        )
        if (decision is CosignDecision.Reject) return Plan.No(decision.reason)

        // Web SellerConfirm.tsx: a release the API says is settling but this device never asked for
        // is finished only on an explicit confirmation (the API's word is never consent).
        val foreignRelease = outcome == EscrowOutcome.RELEASE && role == ROLE_SELLER && trade.state == "settling" && !releaseAskedHere
        if (foreignRelease && !confirmFinish) return Plan.NeedsConfirmation(outcome)
        return Plan.Go(outcome, facts.copy(payoutPinned = payoutPinned), settlement, ruling)
    }

    // ----- Cancel (TradeCancel.kt) ----------------------------------------------------------

    /** "Cancel trade" on "Cancelling is likely final" (the buyer). */
    fun onBuyerCancel() { scope.launch { buyerCancel() } }

    /** Accept on the seller's cancel proposal (the buyer; escrow first). */
    fun onAcceptCancel() { scope.launch { acceptCancel() } }

    /** Decline on the seller's cancel proposal: hides the card here only. */
    fun onDeclineCancel() = cancelFlow.decline()

    /** BuyerCancelling's Try again (the escrow step only). */
    fun onRetryCancel() { scope.launch { retryCancel() } }

    /** The seller's Withdraw of its own proposal. */
    fun onWithdrawCancel() { scope.launch { withdrawCancel() } }

    /** The seller's Confirm cancel once the returned XMR has its confirmations. */
    fun onConfirmCancel() { scope.launch { confirmCancel() } }

    suspend fun buyerCancel(): LiveActionResult = cancelAction { cancelFlow.buyerCancel() }
    suspend fun acceptCancel(): LiveActionResult = cancelAction { cancelFlow.acceptCancel() }
    suspend fun retryCancel(): LiveActionResult = cancelAction { cancelFlow.retryCancel() }
    suspend fun withdrawCancel(): LiveActionResult = cancelAction { cancelFlow.withdrawCancel() }
    suspend fun confirmCancel(): LiveActionResult = cancelAction { cancelFlow.confirmCancel() }

    /** One action at a time, as [action]; the cancel's sentences are its own ([LiveTradeCancelState.error]), never [LiveTradeUiState.lastError]. */
    private suspend fun cancelAction(block: suspend () -> LiveActionResult): LiveActionResult {
        if (_state.value.sessionProblem != null) return LiveActionResult.Refused("session")
        if (!actionLock.tryLock()) return LiveActionResult.Refused("busy")
        _state.update { it.copy(busy = LiveTradeAction.CANCEL) }
        return try {
            block()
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

/** How often the seller's dispute outcome is read again while the trade's dispute mark and state stay the same. */
internal const val DISPUTE_READ_MS = 15_000L

/** Web trade/seams.ts POLL_MS: the open dispute room's re-read. */
internal const val DISPUTE_POLL_MS = 15_000L
