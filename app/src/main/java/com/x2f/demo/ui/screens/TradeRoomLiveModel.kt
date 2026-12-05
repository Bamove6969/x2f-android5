package com.x2f.demo.ui.screens

import com.x2f.demo.core.state.paySecured
import com.x2f.demo.core.network.X2fStreamState
import com.x2f.demo.core.security.EscrowOutcome
import com.x2f.demo.core.state.LiveChatMessage
import com.x2f.demo.core.state.LiveChatProblem
import com.x2f.demo.core.state.LiveSessionProblem
import com.x2f.demo.core.state.LiveTradeAction
import com.x2f.demo.core.state.LiveTradeUiState
import com.x2f.demo.core.state.ReleaseGate
import com.x2f.demo.core.state.RulingCheck
import java.math.BigDecimal

/*
 * What the live trade room shows, worked out from [LiveTradeUiState] (core/state/LiveTradeViewModel.kt)
 * as plain data so it can be unit tested without Compose.
 *
 * Nothing here decides anything about money: the release gate, the ruling check and the payout
 * prompt are the ViewModel's. This only maps them to labels. [LiveTradeUiState] holds no addresses
 * or payout amounts (they stay inside the device's escrow store), so neither does this, except the
 * payout prompt's glance (first 6 and last 8 characters, as the web's PayoutConfirm.tsx shows it).
 */

/** One step of the room's progress row. */
enum class TradeRoomStep(val label: String) {
    FUNDING("Funding"),
    SECURED("Secured"),
    PAID("Paid"),
    SETTLING("Settling"),
    CLOSED("Closed"),
}

/** The dispute ruling as the room shows it. */
sealed interface TradeRoomRulingUi {
    /** No dispute, or no statement yet: nothing to show. */
    data object Hidden : TradeRoomRulingUi

    /** A statement exists but this device holds no escrow to check it against: never acted on. */
    data object Unverifiable : TradeRoomRulingUi

    /** Verified on this device against the pinned moderation key. */
    data class Verified(val winner: String, val round: Int, val paysYou: Boolean, val headline: String, val detail: String) : TradeRoomRulingUi

    /** Refused on this device: never co-signed against. */
    data class Unverified(val reason: String, val detail: String) : TradeRoomRulingUi
}

/** The device-computed payout check and the signing action it allows. */
sealed interface TradeRoomReleaseUi {
    /** Nothing this device may sign in this state (closed, unfunded, ...). */
    data object Hidden : TradeRoomReleaseUi

    /**
     * The settlement offered for signing equals the payout set this device worked out itself.
     * [needsConfirmation]: a seller's release this device did not start; holding the button is the
     * explicit confirmation ([com.x2f.demo.core.state.LiveTradeViewModel.onRelease] with `confirmFinish`).
     */
    data class Ready(val outcome: EscrowOutcome, val actionLabel: String, val needsConfirmation: Boolean) : TradeRoomReleaseUi

    /** Signing is refused; [reason] is the ViewModel's code, [detail] the text shown. */
    data class Blocked(val reason: String, val detail: String) : TradeRoomReleaseUi
}

/**
 * Why the chat has no session on this device ([LiveTradeUiState.chatProblem]), as one plain line.
 * [danger]: a check failed (never "try again"); otherwise a state to wait out or a closed chat.
 * [status]: a state to wait out, shown as the web's plain status line (ChatPanel's `role="status"`
 * box: "Securing this chat…", OTHER_DEVICE), never as a caution notice.
 */
data class TradeRoomChatNotice(val code: String, val text: String, val danger: Boolean, val status: Boolean = false)

/**
 * One chat line. [privateLane]: a line of this trader's private moderator lane (web ChatPanel's private
 * colour and [PRIVATE_MARKER]). [system]: the moderator's private mode switch, a system line whose
 * [body] is [PRIVATE_MODE_ON] or [PRIVATE_MODE_OFF], not a bubble.
 */
data class TradeRoomChatLine(
    val id: String,
    val header: String,
    val body: String,
    val mine: Boolean,
    val unreadable: Boolean,
    val privateLane: Boolean = false,
    val system: Boolean = false,
)

data class TradeRoomUi(
    val code: String,
    val loading: Boolean,
    /** Null until the trade has loaded. */
    val counterparty: String?,
    val role: String?,
    val state: String?,
    val stateLabel: String,
    val step: TradeRoomStep?,
    val closed: Boolean,
    val xmrAmount: String?,
    val fiatAmount: String?,
    /** A connection or session notice, or null while connected. */
    val connectionNotice: String?,
    /** True when the session needs the user (logged out / blocked): every action is locked. */
    val sessionBlocked: Boolean,
    val ruling: TradeRoomRulingUi,
    val release: TradeRoomReleaseUi,
    /** Ask the buyer to confirm and pin the payout address before anything pays it. */
    val payoutPrompt: Boolean,
    /** The address the prompt asks about, as "4AdUnd…k3Fzq9Xs"; null when [payoutPrompt] is false. */
    val payoutGlance: String?,
    /** The token of the prompt shown, sent back on the tap; null when [payoutPrompt] is false. */
    val payoutPromptToken: String?,
    /** The confirm button accepts a tap: nothing is running and the session is fine. */
    val confirmPayoutEnabled: Boolean,
    /** The hold-to-sign button accepts a hold: [release] is Ready, nothing is running, the session is fine. */
    val releaseEnabled: Boolean,
    val showMarkPaid: Boolean,
    val markPaidEnabled: Boolean,
    val markPaidBlockedText: String?,
    val busyLabel: String?,
    val errorText: String?,
    val lastTxHash: String?,
    val messages: List<TradeRoomChatLine>,
    /** Why the chat cannot be used on this device now, or null. */
    val chatNotice: TradeRoomChatNotice?,
    val canSendChat: Boolean,
    /** The moderator's private mode is on: the composer is tinted, marked, and says [PRIVATE_PLACEHOLDER]. */
    val chatPrivateMode: Boolean = false,
    /** "A moderator has been called by the system." (web ChatPanel's T2 line), or null. */
    val chatSystemLine: String? = null,
    /** A draft handed back after `mode-changed`, for the composer to put back. */
    val returnedDraft: com.x2f.demo.core.state.ReturnedDraft? = null,
    /** This device's escrow party (Track 14), or null when none runs here. */
    val escrowParty: TradeRoomEscrowUi? = null,
    /**
     * The payment instructions locked at take, ONLY when this device's escrow run found them to hash to the attested
     * ones (web EscrowStatus `paymentInstructions`); never taken from the trade view. Null otherwise.
     */
    val paymentInstructions: String? = null,
    /** The run found other instructions (or another method) than the attested ones: a warning, never the text. */
    val instructionsWarning: String? = null,
    /** The seller's payment-proof form (web TxProofForm), only while [LiveTradeUiState.paymentProofDue]; null otherwise. */
    val paymentProof: TradeRoomPaymentProofUi? = null,
    /** The seller's funding card (web TradeFund), or null; while it shows, it alone may show the escrow address. */
    val sellerFund: SellerFundUi? = null,
)

/**
 * What the payment-proof form shows: where to send and exactly how much, from the escrow run's restitution alone
 * (the attested buyer payout and this device's own amount, under a statement verified on this device). Shown only in
 * the live room (TRADE_ROOM, in SENSITIVE_ROUTES). [toString] shows neither.
 */
data class TradeRoomPaymentProofUi(val address: String, val amountXmr: String, val sending: Boolean = false) {
    override fun toString(): String = "TradeRoomPaymentProofUi(<redacted>)"
}

/**
 * The escrow party card: where setup is, what this device's own wallet has seen, and why nothing is settled when
 * something is refused. [address] is the one this device's own party derived and committed; [tradeRoomUiOf] always
 * clears it (the room shows the escrow address only in the seller's funding card, as the web does).
 */
data class TradeRoomEscrowUi(
    val headline: String,
    val detail: String?,
    val address: String?,
    val received: String?,
    val failed: Boolean,
)

internal fun escrowUiOf(v: com.x2f.demo.core.state.EscrowRunView?): TradeRoomEscrowUi? {
    v ?: return null
    val headline = when (v.phase) {
        com.x2f.demo.core.state.EscrowRunPhase.IDLE -> "Escrow not running"
        com.x2f.demo.core.state.EscrowRunPhase.REGISTERING -> "Registering this device's trade key"
        com.x2f.demo.core.state.EscrowRunPhase.VERIFYING -> "Waiting for the moderator's attestation"
        com.x2f.demo.core.state.EscrowRunPhase.SETTING_UP -> "Setting up the 2-of-3 escrow"
        com.x2f.demo.core.state.EscrowRunPhase.READY -> "Escrow ready"
        com.x2f.demo.core.state.EscrowRunPhase.SIGNING -> if (v.handedOff) "Signed: waiting for the network" else "Signing the settlement"
        com.x2f.demo.core.state.EscrowRunPhase.DONE -> "Settled from this device"
        com.x2f.demo.core.state.EscrowRunPhase.SETTLED_WITHOUT_DEVICE -> "Settled without this device"
        com.x2f.demo.core.state.EscrowRunPhase.ERROR -> "Escrow stopped"
    }
    val detail = when {
        v.error != null -> escrowErrorText(v.error, v.retryable)
        v.refusal != null -> escrowRefusalText(v.refusal)
        else -> null
    }
    val received = v.receivedAtomic?.let { "This device's wallet sees ${formatXmr(it.toString()) ?: it} XMR in escrow" }
    return TradeRoomEscrowUi(headline, detail, v.escrowAddress, received, v.phase == com.x2f.demo.core.state.EscrowRunPhase.ERROR)
}

internal fun escrowErrorText(code: String, retryable: Boolean): String = when (code) {
    "participants-mismatch" -> "The moderator's attestation did not verify on this device. Nothing was signed."
    "deal-mismatch" -> "The trade does not match what you confirmed. Nothing was signed."
    "bad-record" -> "This device's escrow record for the trade cannot be read. Nothing was signed. Contact support."
    // Web SetupStatus.tsx errorSentence; the not-retryable one is also the status of every confirmed trade when this
    // build cannot make the escrow runtime (web RUNTIME_FAILED, FailedEscrowRuns).
    "escrow-failed" -> if (retryable) "Escrow setup stopped. Check your connection and try again." else ESCROW_CANNOT_RUN_TEXT
    else -> if (retryable) "The escrow stopped. Reopen the trade to try again." else "The escrow stopped for good. Contact support."
}

/** Web SetupStatus.tsx errorSentence for a not-retryable `escrow-failed`. */
internal const val ESCROW_CANNOT_RUN_TEXT = "The escrow can't be set up on this device."

internal fun escrowRefusalText(code: String): String = when (code) {
    "payout-not-confirmed" -> "Confirm your payout wallet first: nothing pays you until you do."
    "view-mismatch" -> "The server's trade view does not match your deal. Nothing is settled while it does not."
    "amount-out-of-range", "amount-changed", "amount-unknown", "paid-amount-refused", "paid-amount-waiting" -> "The trade amount is not one this device accepts yet. Nothing is signed for it."
    "attempts-exhausted" -> "The settlement could not be completed. It needs a dispute."
    "release-unbuildable" -> "This settlement cannot be built. It needs another outcome."
    else -> "Waiting: $code"
}

private const val ROLE_BUYER = "buyer"
private const val ROLE_SELLER = "seller"
private val CLOSED = setOf("released", "refunded", "cancelled", "lapsed")
private val ATOMIC_PER_XMR = BigDecimal("1000000000000")
private val HUNDRED = BigDecimal(100)

/** Maps the ViewModel's state to what the trade room renders. Pure: no I/O, no decisions about money. */
fun tradeRoomUiOf(s: LiveTradeUiState): TradeRoomUi {
    val trade = s.trade
    val ruling = rulingUiOf(s.ruling)
    val closed = trade != null && trade.state in CLOSED
    val sessionBlocked = s.sessionProblem != null
    val release = when {
        trade == null || closed -> TradeRoomReleaseUi.Hidden
        else -> releaseUiOf(s.releaseGate, trade.role, startsSettlement(trade.role, trade.state, s.ruling))
    }.let { r ->
        // The gate is worked out at load; a later session problem must not leave "matches" on screen.
        if (sessionBlocked && r is TradeRoomReleaseUi.Ready) TradeRoomReleaseUi.Blocked("session", releaseBlockText("session")) else r
    }
    val showMarkPaid = trade?.role == ROLE_BUYER && trade.state == "secured"
    val sellerFund = sellerFundUiOf(s)
    return TradeRoomUi(
        code = trade?.code ?: s.tradeCode,
        loading = s.loading && trade == null,
        counterparty = trade?.counterparty?.let { it.tradeTag.ifEmpty { it.displayName } },
        role = trade?.role,
        state = trade?.state,
        stateLabel = trade?.state?.let(::stateLabelOf) ?: if (s.loading) "Loading" else "Unavailable",
        step = trade?.state?.let(::stepOf),
        closed = closed,
        xmrAmount = trade?.amountAtomic?.let(::formatXmr),
        fiatAmount = trade?.let { formatFiat(it.fiatCents, it.lockedRate.currency) },
        connectionNotice = connectionNoticeOf(s.sessionProblem, s.stream),
        sessionBlocked = sessionBlocked,
        ruling = ruling,
        release = release,
        payoutPrompt = payoutPromptOf(s),
        payoutGlance = if (payoutPromptOf(s)) s.payoutToConfirmGlance else null,
        payoutPromptToken = if (payoutPromptOf(s)) s.payoutPromptToken else null,
        confirmPayoutEnabled = payoutPromptOf(s) && s.payoutToConfirmGlance != null && s.payoutPromptToken != null && s.busy == null && !sessionBlocked,
        releaseEnabled = release is TradeRoomReleaseUi.Ready && s.busy == null && !sessionBlocked,
        showMarkPaid = showMarkPaid,
        markPaidEnabled = showMarkPaid && s.canMarkPaid && s.busy == null,
        markPaidBlockedText = if (showMarkPaid) s.markPaidBlock?.let { markPaidBlockText(it, s.escrowRun) } else null,
        busyLabel = s.busy?.let(::busyLabelOf),
        errorText = s.lastError?.let(::errorTextOf),
        lastTxHash = s.lastTxHash,
        messages = s.messages.map(::chatLineOf),
        chatNotice = s.chatProblem?.let(::chatNoticeOf),
        // As the web ChatPanel: the composer only while the chat is ready on this device.
        canSendChat = trade != null && !sessionBlocked && s.busy == null && s.chatProblem == null,
        chatPrivateMode = s.chatPrivateMode && s.chatProblem == null,
        chatSystemLine = if (s.chatSystemCalled && s.chatProblem == null) SYSTEM_CALLED else null,
        returnedDraft = s.returnedDraft,
        // The party card never shows the escrow address (web): the buyer never sees one (BuyerWaitFund: "No address,
        // QR code or wallet link"), and the seller sees it only in the funding card, never again once funded.
        escrowParty = escrowUiOf(s.escrowRun)?.copy(address = null),
        sellerFund = sellerFund,
        // Owner Q12 (web paySecured): the payment details only once the escrow is secured or paid, as the server says.
        paymentInstructions = s.escrowRun?.takeIf { !it.instructionsMismatch && paySecured(trade?.state) }?.paymentInstructions,
        instructionsWarning = if (s.escrowRun?.instructionsMismatch == true) {
            if (trade?.role == ROLE_SELLER) INSTRUCTIONS_MISMATCH_SELLER_TEXT else INSTRUCTIONS_MISMATCH_TEXT
        } else {
            null
        },
        paymentProof = s.escrowRun?.restitution?.takeIf { s.paymentProofDue }?.let {
            TradeRoomPaymentProofUi(it.address, com.x2f.demo.core.state.formatXmrExact(it.amountAtomic), s.paymentProofSending)
        },
    )
}

/** The label the web gives payment instructions (screens/post/offerForm.ts POST_COPY.instructions). */
internal const val PAYMENT_INSTRUCTIONS_LABEL = "Payment instructions"

/**
 * The warning on a payment-instructions mismatch. The web's screens do not render `instructionsMismatch` on their own
 * yet; its runtime reports the mismatch as the `view-mismatch` refusal, whose buyer copy (PaidFlowSheet.tsx
 * refusalText) this is.
 */
internal const val INSTRUCTIONS_MISMATCH_TEXT =
    "The trade's details on the server don't match what you agreed to. Don't send any money. Open a dispute if this doesn't clear."

/** The seller's words for the same refusal (web screens/trade/release/view.ts, `view-mismatch`). */
internal const val INSTRUCTIONS_MISMATCH_SELLER_TEXT =
    "The trade details from X2F don\u2019t match what you confirmed on this device. Nothing is signed while they differ."

/** Web PaidFlowSheet.tsx `refusalText`: the escrow's refusals that block paying, in the buyer's words; null for none. */
internal fun payRefusalText(refusal: String?): String? = when (refusal) {
    null, "amount-out-of-range", "amount-unknown" -> null
    "amount-changed" -> "The trade's amount changed on the server after you paid. Your device settles only the amount you paid. Open a dispute if this doesn't clear."
    "view-mismatch" -> INSTRUCTIONS_MISMATCH_TEXT
    "attempts-exhausted" -> "Your device couldn't settle this trade. Open a dispute."
    "release-unbuildable" -> "This trade is too small to pay out after network fees. Contact support."
    "payout-not-confirmed" -> PAYOUT_NOT_CONFIRMED_TEXT
    else -> "Your device can't settle this trade as the server shows it. Don't send any money. Open a dispute if this doesn't clear."
}

internal const val PAYOUT_NOT_CONFIRMED_TEXT = "Confirm your payout wallet on this device first. Don't send any money until you have."

/** Web SetupStatus.tsx `errorSentence` + PaidFlowSheet.tsx `stoppedText`. */
internal fun payStoppedText(error: String?, retryable: Boolean): String {
    val sentence = when (error) {
        "escrow-failed" -> if (retryable) "Escrow setup stopped. Check your connection and try again." else ESCROW_CANNOT_RUN_TEXT
        else -> null
    }
    return "${sentence ?: "The escrow stopped on this device."} Don't send any money until it runs again."
}

/**
 * The ViewModel's prompt flag, never widened. Defensively also never shown under a verified seller
 * ruling (rounds 1 and 2) that does not pay this device (CLAUDE.md security invariant; the
 * ViewModel already applies [com.x2f.demo.core.security.shouldPromptPayoutConfirmation]).
 */
internal fun payoutPromptOf(s: LiveTradeUiState): Boolean {
    if (!s.promptPayoutConfirmation) return false
    if (s.trade?.role != ROLE_BUYER) return false
    val r = s.ruling
    if (r is RulingCheck.Verified && r.summary.winner == ROLE_SELLER && r.summary.round in 1..2 && !r.summary.paysThisDevice) return false
    return true
}

internal fun rulingUiOf(r: RulingCheck): TradeRoomRulingUi = when (r) {
    RulingCheck.None -> TradeRoomRulingUi.Hidden
    RulingCheck.NoLocalEscrow -> TradeRoomRulingUi.Unverifiable
    is RulingCheck.Verified -> TradeRoomRulingUi.Verified(
        winner = r.summary.winner,
        round = r.summary.round,
        paysYou = r.summary.paysThisDevice,
        headline = "Ruling verified on this device: ${r.summary.winner} wins (round ${r.summary.round})",
        detail = if (r.summary.paysThisDevice) {
            "The signed payout set pays your address."
        } else {
            "The signed payout set does not pay your address."
        },
    )
    is RulingCheck.Refused -> TradeRoomRulingUi.Unverified(r.reason, rulingRefusalText(r.reason))
}

/**
 * Whether [role]'s side builds the settlement others co-sign, so a missing one is worth explaining:
 * the seller for a release, the verified winner for a ruling payout.
 */
internal fun startsSettlement(role: String, state: String, ruling: RulingCheck): Boolean = when (state) {
    "disputed" -> ruling is RulingCheck.Verified && ruling.summary.winner == role
    else -> role == ROLE_SELLER
}

internal fun releaseUiOf(gate: ReleaseGate, role: String, startsSettlement: Boolean = true): TradeRoomReleaseUi = when (gate) {
    is ReleaseGate.Ready -> TradeRoomReleaseUi.Ready(
        outcome = gate.outcome,
        actionLabel = when {
            gate.needsConfirmation -> "Hold to confirm and finish release"
            gate.outcome == EscrowOutcome.RELEASE -> "Hold to sign release"
            else -> "Hold to co-sign ruling payout"
        },
        needsConfirmation = gate.needsConfirmation,
    )
    is ReleaseGate.Blocked -> when {
        // Not something to explain: there is simply nothing for this side to sign yet.
        gate.reason in QUIET_GATE_REASONS -> TradeRoomReleaseUi.Hidden
        gate.reason == "not-releasable" && role != ROLE_SELLER -> TradeRoomReleaseUi.Hidden
        // The other side has not built the settlement yet: nothing for this side to do.
        gate.reason == "no-settlement" && !startsSettlement -> TradeRoomReleaseUi.Hidden
        else -> TradeRoomReleaseUi.Blocked(gate.reason, releaseBlockText(gate.reason))
    }
}

private val QUIET_GATE_REASONS = setOf("not-loaded", "wrong-state", "not-a-release")

internal fun releaseBlockText(reason: String): String = when (reason) {
    "session" -> "Sign in again before signing anything."
    "missing-ruling" -> "Waiting for a moderation ruling this device can verify."
    "not-releasable" -> "Not releasable yet: the escrow is still confirming."
    "no-local-escrow" -> "This device holds no escrow keys for this trade."
    "no-settlement-facts", "no-payout-set" -> "This device cannot work out the payout set yet, so nothing is signed."
    "no-balance" -> "The escrow balance on this device is empty or still locked."
    "deal-mismatch" -> "The server's trade does not match the deal stored on this device."
    "terms-not-accepted" -> "The signed terms differ from what you accepted."
    "no-settlement" -> "No settlement is waiting for your signature yet."
    "settlement-mismatch" -> "The offered settlement does not match the payout set this device computed. Not signed."
    "ruling-winner-flip" -> "The ruling winner changed from the one first verified. Not signed."
    "confirm-required" -> "Confirm that you want to finish this release."
    else -> "Signing refused on this device ($reason)."
}

internal fun rulingRefusalText(reason: String): String = when (reason) {
    "ruling-winner-flip" -> "The ruling names a different winner than the one first verified on this device."
    "amount-out-of-range" -> "The ruling's amounts are out of range."
    "ruling-not-recorded" -> "The ruling could not be recorded on this device; it will be checked again."
    else -> "The ruling failed verification on this device ($reason). It is not acted on."
}

/** Why "I've paid" is locked, in words: web PaidFlowSheet.tsx `payBlockText` for its codes ([run]'s refusal and error). */
internal fun markPaidBlockText(reason: String, run: com.x2f.demo.core.state.EscrowRunView? = null): String = when (reason) {
    "escrow-stopped" -> payStoppedText(run?.error, run?.retryable ?: false)
    "escrow-refused" -> payRefusalText(run?.refusal ?: if (run?.instructionsMismatch == true) "view-mismatch" else null)
        ?: "Your device can't settle this trade as the server shows it. Don't send any money."
    "payout-not-confirmed" -> PAYOUT_NOT_CONFIRMED_TEXT
    "not-secured" -> "Opens once the escrow is secured."
    "escrow-not-ready" -> "Your device is still checking the escrow. Keep this page open, and don't send any money yet."
    "no-amount" -> "Your device can't confirm the trade amount. Don't send any money yet. Ask in the chat, or open a dispute if it doesn't clear."
    "amount-differs" -> "Your device is checking the new total. Don't send any money yet."
    "total-wrong" -> "The trade's total on the server doesn't match your trade. Don't send any money. Ask in the chat, or open a dispute if it doesn't clear."
    "no-local-escrow" -> "This device holds no escrow for this trade."
    "not-buyer" -> "Only the buyer marks paid."
    "not-loaded" -> "Loading the trade."
    else -> "\"I've paid\" is locked ($reason)."
}

internal fun connectionNoticeOf(problem: LiveSessionProblem?, stream: X2fStreamState): String? = when (problem) {
    is LiveSessionProblem.LoggedOut -> if (problem.needsSessionProof) "Session needs renewing on this device." else "Signed out. Sign in again to continue."
    is LiveSessionProblem.Blocked -> "Account action required (${problem.errorCode})."
    null -> when (stream) {
        X2fStreamState.Connected, X2fStreamState.Idle -> null
        X2fStreamState.Connecting -> "Connecting to live updates…"
        is X2fStreamState.Waiting -> "Live updates paused, reconnecting…"
        is X2fStreamState.LoggedOut -> "Signed out. Sign in again to continue."
        is X2fStreamState.Blocked -> "Account action required (${stream.errorCode})."
    }
}

internal fun stepOf(state: String): TradeRoomStep? = when (state) {
    "setup", "funding", "securing" -> TradeRoomStep.FUNDING
    "secured" -> TradeRoomStep.SECURED
    "paid" -> TradeRoomStep.PAID
    "settling" -> TradeRoomStep.SETTLING
    in CLOSED -> TradeRoomStep.CLOSED
    else -> null // disputed: off the happy path
}

internal fun stateLabelOf(state: String): String = when (state) {
    "setup" -> "Setting up"
    "funding" -> "Funding"
    "securing" -> "Securing"
    "secured" -> "Secured"
    "paid" -> "Paid"
    "settling" -> "Settling"
    "released" -> "Released"
    "refunded" -> "Refunded"
    "lapsed" -> "Lapsed"
    "cancelled" -> "Cancelled"
    "disputed" -> "Disputed"
    else -> state
}

private fun busyLabelOf(a: LiveTradeAction): String? = when (a) {
    LiveTradeAction.MARK_PAID -> "Marking paid…"
    LiveTradeAction.SEND_CHAT -> "Sending…"
    LiveTradeAction.RELEASE -> "Signing on this device…"
    LiveTradeAction.CONFIRM_PAYOUT -> "Pinning your payout address on this device…"
    LiveTradeAction.CANCEL -> "Cancelling…"
    LiveTradeAction.OPEN_DISPUTE -> "Opening the dispute…" // COPY-UNSIGNED
    LiveTradeAction.REFUND -> null // the refund card shows its own progress (SellerRefundSection.kt)
}

private fun errorTextOf(code: String): String = when (code) {
    "network" -> "Could not reach X2F. Tap Refresh to retry."
    "busy" -> "Another action is still running."
    "payout-not-saved" -> "Not saved on this device. Try again."
    "payout-changed" -> "The payout address changed since it was shown. Check it again."
    "mode-changed" -> MODE_CHANGED_TEXT
    "cancel-too-late" -> CANCEL_TOO_LATE_TEXT
    "cannot-cancel" -> CANCEL_TOO_LATE_TEXT
    "instructions-mismatch", "view-mismatch" -> INSTRUCTIONS_MISMATCH_TEXT
    else -> code
}

/** Web ChatPanel's copy where it has one (CHAT_CLOSED, OTHER_DEVICE, the security and refused lines). */
internal const val CHAT_CLOSED = "This chat has been closed."
internal const val CHAT_OTHER_DEVICE = "This conversation is open on another device"
internal const val CHAT_CANT_OPEN = "Couldn't open the chat. Check your connection and try again."

/** One plain line per [com.x2f.demo.core.state.LiveChatProblem] code; anything else is the web's "couldn't open". */
internal fun chatNoticeOf(code: String): TradeRoomChatNotice = when (code) {
    LiveChatProblem.SECURITY -> TradeRoomChatNotice(code, "Security check failed. Don't share payment details in this chat.", danger = true)
    LiveChatProblem.REFUSED -> TradeRoomChatNotice(code, "This chat couldn't be secured.", danger = true)
    LiveChatProblem.PENDING -> TradeRoomChatNotice(code, "Securing this chat…", danger = false, status = true)
    LiveChatProblem.OTHER_DEVICE -> TradeRoomChatNotice(code, CHAT_OTHER_DEVICE, danger = false, status = true)
    // A 410 purge erased this device's copy; the web shows it as a 404 does.
    LiveChatProblem.PURGED, LiveChatProblem.NOT_FOUND -> TradeRoomChatNotice(code, CHAT_CLOSED, danger = false)
    LiveChatProblem.UNCONFIGURED -> TradeRoomChatNotice(code, "Chat isn't available in this version of the app.", danger = false)
    else -> TradeRoomChatNotice(code, CHAT_CANT_OPEN, danger = false)
}

// COPY-UNSIGNED on the web (apps/web/src/chat/ChatPanel.tsx, owner 27 Nov): its words, as they are.
/** The marker on a private line and on the private composer. */
internal const val PRIVATE_MARKER = "Private · only you and the moderator see this"
internal const val PRIVATE_MODE_ON = "The moderator started a private conversation with you. Only you and the moderator see these messages."
internal const val PRIVATE_MODE_OFF = "The moderator ended the private conversation. Messages are seen by both traders again."
internal const val PRIVATE_PLACEHOLDER = "Private message to the moderator"
internal const val MODE_CHANGED_TEXT = "Not sent: the moderator's private conversation changed while you were typing. Check who will see it, then send again."
internal const val SYSTEM_CALLED = "A moderator has been called by the system."

private fun chatLineOf(m: LiveChatMessage): TradeRoomChatLine {
    // The moderator's signed private mode switch: a system line, never a bubble (only ever a verified lane line).
    if (m.mode != null && m.privateLane && m.text != null) {
        return TradeRoomChatLine(m.id, header = m.at, body = if (m.mode) PRIVATE_MODE_ON else PRIVATE_MODE_OFF, mine = false, unreadable = false, privateLane = true, system = true)
    }
    val private = m.privateLane && m.text != null
    return TradeRoomChatLine(
        id = m.id,
        header = buildString {
            append(if (m.mine) "you" else m.senderRole)
            append(" · ")
            append(m.at)
        },
        body = m.text ?: "Could not decrypt this message on this device.",
        mine = m.mine,
        unreadable = m.text == null,
        privateLane = private,
    )
}

/** Atomic units (1e-12 XMR) as an XMR decimal, at least 4 places; null when not a number. */
internal fun formatXmr(atomic: String): String? {
    val v = atomic.toBigIntegerOrNull()?.toBigDecimal() ?: return null
    val xmr = v.divide(ATOMIC_PER_XMR).stripTrailingZeros()
    val scaled = if (xmr.scale() < 4) xmr.setScale(4) else xmr
    return scaled.toPlainString()
}

/** Minor units as "12.34 USD"; null when not a number. */
internal fun formatFiat(cents: String, currency: String): String? {
    val v = cents.toBigIntegerOrNull()?.toBigDecimal() ?: return null
    return "${v.divide(HUNDRED).setScale(2).toPlainString()} $currency"
}

/**
 * The press-and-hold state machine behind the hold-to-sign button, kept pure so it can be tested.
 * A hold confirms only if it began while enabled, stayed down, and the button stayed enabled the
 * whole time: disabling clears the hold, and re-enabling never brings it back (a new press is needed).
 */
data class HoldToSignState(val holding: Boolean = false) {
    /** A finger went down. Ignored while disabled. */
    fun press(enabled: Boolean): HoldToSignState = if (enabled) HoldToSignState(holding = true) else this

    /** The finger lifted, or the gesture was cancelled. */
    fun lift(): HoldToSignState = HoldToSignState(holding = false)

    /** The button's enabled flag changed. Disabling drops any hold in progress. */
    fun enabledChanged(enabled: Boolean): HoldToSignState = if (enabled) this else HoldToSignState(holding = false)

    /** The countdown ran out: the new state and whether to confirm (only an unbroken, enabled hold). */
    fun countdownFinished(enabled: Boolean): Pair<HoldToSignState, Boolean> = HoldToSignState(holding = false) to (holding && enabled)
}
