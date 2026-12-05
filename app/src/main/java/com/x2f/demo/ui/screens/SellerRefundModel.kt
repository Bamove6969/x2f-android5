package com.x2f.demo.ui.screens

import com.x2f.demo.core.network.TradeViewDto
import com.x2f.demo.core.state.EscrowRunPhase
import com.x2f.demo.core.state.EscrowRunView
import com.x2f.demo.core.state.RefundBusy
import com.x2f.demo.core.state.RefundCantDo
import com.x2f.demo.core.state.RefundPending
import com.x2f.demo.core.state.RefundTimerRefusal
import com.x2f.demo.core.state.RefundTimers
import com.x2f.demo.core.state.SellerRefundRules
import com.x2f.demo.core.state.SellerRefundSlot
import com.x2f.demo.core.state.SellerRefundState
import com.x2f.demo.core.state.formatXmr
import com.x2f.demo.core.state.formatXmrExact
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import java.math.BigInteger

/*
 * What the seller's refund screens show (web screens/trade/SellerRefund.tsx and SellerCancelled.tsx), worked out as
 * plain data so it can be tested without Compose. The rules are SellerRefundRules' (server clock); this only maps
 * them to words and enabled flags. Shown inside the live trade room (TRADE_ROOM, in SENSITIVE_ROUTES: FLAG_SECURE).
 *
 * COPY-UNSIGNED, as on the web: the lead and nudge lines and the refund-in-progress and refunded views. "Keep this
 * page open" reads "Keep X2F open on this trade" on Android.
 */

/** What the refund needs from this device now (web SellerRefund.tsx `HandOff`). */
enum class RefundHandOffKind { STOPPED_RETRYABLE, STOPPED_FOR_GOOD, NOT_HERE, DONE, HANDED_OFF, KEEP_OPEN }

data class RefundHandOffUi(val kind: RefundHandOffKind, val text: String)

sealed interface SellerRefundUi {
    val name: String

    /** "Time to pay ended": Cancel and get refund (the one primary), Give 30 more min, Nudge. */
    data class WindowEnded(
        override val name: String,
        val heldXmr: String,
        val owedXmr: String,
        val methodName: String,
        val cancelEnabled: Boolean,
        /** Why Cancel is locked by this device's own timer check, or null. */
        val cancelLockedText: String?,
        val offerExtend: Boolean,
        val extendEnabled: Boolean,
        val error: Boolean,
        val nudgeLine: String?,
        val extendRefused: RefundCantDo?,
        val nudgeLimit: RefundCantDo?,
        val busy: RefundBusy?,
        /** The last tap was refused because another room action was still running ([SellerRefundCopy.ROOM_BUSY]), or null. */
        val busyLine: String? = null,
    ) : SellerRefundUi

    /** "Refund in progress": what the refund needs from this device, and Retry when this device's part failed. */
    data class Refunding(
        override val name: String,
        val heldXmr: String,
        val owedXmr: String,
        val handOff: RefundHandOffUi,
        val retry: Boolean,
        /** Retry is tappable: not while another room action (or this card's own run) holds the room's lock. */
        val retryEnabled: Boolean = retry,
        val busyLine: String? = null,
    ) : SellerRefundUi

    /** "Refund sent" / "Trade complete": the refund's confirmations. */
    data class Refunded(
        override val name: String,
        val owedXmr: String,
        val done: Boolean,
        val confirmationsLine: String,
        /** Only when the escrow stopped on this device (review M1). */
        val handOff: RefundHandOffUi?,
    ) : SellerRefundUi

    /** The buyer's view of the seller's cancel (web SellerCancelled.tsx). */
    data class SellerCancelled(override val name: String) : SellerRefundUi
}

internal object SellerRefundText {
    const val NOT_HERE = "This device doesn’t hold this trade’s escrow yet. If you set the trade up on another device, open it there."
    const val STOPPED_FOR_GOOD =
        "The escrow on this device stopped for good, so it can’t finish this refund. If the refund doesn’t reach your wallet, open a dispute."
    const val STOPPED_RETRYABLE = "The escrow stopped on this device, so the refund is waiting for it. Reopen the trade to try again."
    const val DONE = "The refund is in a block. You can close X2F now."
    const val HANDED_OFF = "The moderator has sent the refund. Keep X2F open on this trade a few minutes while it confirms."
    const val KEEP_OPEN =
        "Keep X2F open on this trade while this device signs the refund. If you close it, the refund waits until you open this trade again on this device."
    const val LOCKED_UNATTESTED = "This device hasn’t verified this trade’s time to pay yet, so cancelling is locked for now."
    const val LOCKED_MISMATCH = "The server’s time to pay doesn’t match what the moderator signed for this trade. Cancelling is locked; open a dispute if this doesn’t clear."
    const val LOCKED_CLOCK = "This device’s clock says the time to pay isn’t over yet. Check the date and time settings."
    const val WAITING_CONFIRMATIONS = "Waiting for the network to count the refund's confirmations."

    /** Unattested because no escrow run is here at all: in [NOT_HERE]'s words, open it where the escrow is. */
    const val LOCKED_NOT_HERE =
        "This device doesn’t hold this trade’s escrow, so it can’t cancel it. If you set the trade up on another device, open it there."

    fun locked(code: String, notHere: Boolean = false): String = when (code) {
        RefundTimerRefusal.UNATTESTED -> if (notHere) LOCKED_NOT_HERE else LOCKED_UNATTESTED
        RefundTimerRefusal.CLOCK -> LOCKED_CLOCK
        else -> LOCKED_MISMATCH
    }
}

/** Web `methodOf(view).name`: the profile's name when the view carries one, else the method id. */
internal fun refundMethodName(v: TradeViewDto): String =
    ((v.profile as? JsonObject)?.get("name") as? JsonPrimitive)?.takeIf { it.isString }?.content ?: v.methodId

/** Web `stillNeeded`: the refund still needs this device now (no error, runs here, not handed off, not done). */
fun refundStillNeeded(e: EscrowRunView?): Boolean =
    e != null && e.error == null && e.phase != EscrowRunPhase.IDLE && !e.handedOff && e.phase != EscrowRunPhase.DONE

/** Web `HandOff`. No run on this device reads as idle (not held here). */
internal fun handOffOf(e: EscrowRunView?): RefundHandOffUi = when {
    e != null && (e.error != null || e.phase == EscrowRunPhase.ERROR) ->
        if (e.retryable) RefundHandOffUi(RefundHandOffKind.STOPPED_RETRYABLE, SellerRefundText.STOPPED_RETRYABLE)
        else RefundHandOffUi(RefundHandOffKind.STOPPED_FOR_GOOD, SellerRefundText.STOPPED_FOR_GOOD)
    e == null || e.phase == EscrowRunPhase.IDLE -> RefundHandOffUi(RefundHandOffKind.NOT_HERE, SellerRefundText.NOT_HERE)
    e.phase == EscrowRunPhase.DONE -> RefundHandOffUi(RefundHandOffKind.DONE, SellerRefundText.DONE)
    e.handedOff -> RefundHandOffUi(RefundHandOffKind.HANDED_OFF, SellerRefundText.HANDED_OFF)
    else -> RefundHandOffUi(RefundHandOffKind.KEEP_OPEN, SellerRefundText.KEEP_OPEN)
}

private fun xmr6(atomic: String): String = atomic.toBigIntegerOrNull()?.let { formatXmr(it) } ?: atomic

/**
 * Web LateDispute: the XMR owed after a lost dispute is the amount this device accepts (the run's), never the API's
 * while the device has one; exact, never cut at 6 places.
 */
internal fun owedXmr(v: TradeViewDto, e: EscrowRunView?): String {
    val owed: BigInteger? = e?.amountAtomic ?: v.amountAtomic.toBigIntegerOrNull()
    return owed?.let(::formatXmrExact) ?: v.amountAtomic
}

/**
 * The refund screen for [v] now, or null when none shows. [serverNowMs] is the server clock (null: no screen that
 * needs the clock); [deviceNowMs] is only for the timer check.
 */
fun sellerRefundUiOf(
    v: TradeViewDto?,
    escrow: EscrowRunView?,
    s: SellerRefundState,
    serverNowMs: Long?,
    deviceNowMs: Long,
    sessionBlocked: Boolean = false,
    /** Another room action (a cancel, I've paid, Release) holds the room's action lock: no refund tap meanwhile. */
    roomBusy: Boolean = false,
    /** This device holds no escrow run for the trade: the lock says to open it on the device that does. */
    escrowNotHere: Boolean = false,
): SellerRefundUi? {
    if (v == null || serverNowMs == null) return null
    val name = v.counterparty.tradeTag
    return when (SellerRefundRules.slotOf(v, serverNowMs)) {
        null -> null
        SellerRefundSlot.WINDOW_ENDED -> {
            val locked = SellerRefundRules.refundTimerCheck(v, escrow?.attestedPayWindowMin, deviceNowMs)
            val offerExtend = SellerRefundRules.canExtend(v, serverNowMs)
            SellerRefundUi.WindowEnded(
                name = name,
                heldXmr = xmr6(v.receivedAtomic),
                owedXmr = owedXmr(v, escrow),
                methodName = refundMethodName(v),
                cancelEnabled = SellerRefundRules.canRequestRefund(v, serverNowMs) && locked == null && s.busy == null && !roomBusy && !sessionBlocked,
                cancelLockedText = locked?.let { SellerRefundText.locked(it, escrowNotHere) },
                offerExtend = offerExtend,
                extendEnabled = offerExtend && s.busy == null && !roomBusy && !sessionBlocked,
                error = s.error,
                nudgeLine = s.nudgeLine,
                extendRefused = s.extendRefused,
                nudgeLimit = s.nudgeLimit,
                busy = s.busy,
                busyLine = busyLineOf(s),
            )
        }
        SellerRefundSlot.REFUNDING -> SellerRefundUi.Refunding(
            name = name,
            heldXmr = xmr6(v.receivedAtomic),
            owedXmr = owedXmr(v, escrow),
            handOff = handOffOf(escrow),
            retry = s.pending == RefundPending.FAILED,
            retryEnabled = s.pending == RefundPending.FAILED && s.busy == null && !roomBusy && !sessionBlocked,
            busyLine = busyLineOf(s),
        )
        SellerRefundSlot.REFUNDED -> {
            val got = s.confirmations
            val target = got?.target ?: RefundTimers.REFUND_CONFIRMATIONS
            val count = got?.confirmations
            val done = count != null && count >= target
            SellerRefundUi.Refunded(
                name = name,
                owedXmr = owedXmr(v, escrow),
                done = done,
                confirmationsLine = if (count == null) {
                    SellerRefundText.WAITING_CONFIRMATIONS
                } else {
                    "${minOf(count, target)} of $target confirmations. " + if (done) "The trade is complete." else "The trade is complete at 10."
                },
                handOff = handOffOf(escrow).takeIf { it.kind == RefundHandOffKind.STOPPED_RETRYABLE || it.kind == RefundHandOffKind.STOPPED_FOR_GOOD },
            )
        }
        SellerRefundSlot.SELLER_CANCELLED -> SellerRefundUi.SellerCancelled(name)
    }
}

private fun busyLineOf(s: SellerRefundState): String? =
    if (s.busyRefused) com.x2f.demo.core.state.SellerRefundCopy.ROOM_BUSY else null
