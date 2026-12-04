package com.x2f.demo.core.state

import com.x2f.demo.core.crypto.ModAttestation
import com.x2f.demo.core.network.TradeViewDto
import java.math.BigInteger
import java.time.Instant

/*
 * When the seller's refund screens open and what their buttons allow (web screens/trade/refundRules.ts, Task 25).
 *
 * The web turns the view back into a `Trade` and dry-runs @x2f/trade's `apply` for three events only: `extend`,
 * `request-refund` and `mark-paid`. Android has no copy of the machine, so [refusalFor] is the machine's code for
 * exactly those three events (packages/trade/src/machine.ts `apply`, the paused gate and the three cases), checked
 * against the view as the web's `tradeFromView` reads it: a view it cannot read throws [UnreadableRefundView] and
 * allows nothing.
 *
 * Every answer runs on the SERVER clock (`serverNow` re-anchored to the device clock, web api/client.ts
 * `serverClock`), never the device clock alone.
 *
 * On top of the web's rules, Cancel and get refund also needs [refundTimerCheck] (fail closed): the time to pay is
 * checked against the moderator's ATTESTED `payWindowMin` (verified on this device by the escrow run), not the API's
 * fields alone, and the device clock must not be far behind the server's claim that the time to pay is over.
 */

/** The machine's rule codes these screens can meet (`TradeRuleCode`, the parts the three events use). */
object TradeRuleCode {
    const val WRONG_STATE = "wrong-state"
    const val WRONG_PARTY = "wrong-party"
    const val TOO_EARLY = "too-early"
    const val NO_EXTENSIONS_LEFT = "no-extensions-left"
    const val TOTAL_CHANGED = "total-changed"
}

/** @x2f/trade TIMERS (the parts these rules read). */
object RefundTimers {
    /** The instant methods' time to pay, the default when the view gives none. */
    const val PAY_MIN = 90
    const val EXTEND_MIN = 30
    const val MAX_EXTENSIONS = 2

    /** The nudge limit (one per 15 min, as often as needed). */
    const val NUDGE_EVERY_MIN = 15

    /** The refund's confirmations before the trade is complete (owner 8 Nov). */
    const val REFUND_CONFIRMATIONS = 10
}

/** The events these screens post (web `RefundEvent`). */
sealed interface RefundEvent {
    val wire: String

    data object Extend : RefundEvent { override val wire = "extend" }

    data object RequestRefund : RefundEvent { override val wire = "request-refund" }

    data class MarkPaid(val fiatCents: BigInteger) : RefundEvent { override val wire = "mark-paid" }
}

/** Web tradeFromView's RangeError: a field the rules cannot read. Nothing is allowed on such a view. */
class UnreadableRefundView(field: String) : IllegalArgumentException("unreadable $field")

/** Which of the refund screens the trade room shows (web refundScreens.ts REFUND_SLOTS). */
enum class SellerRefundSlot {
    /** Seller × `secured`, past `payBy` by the server clock, unpaid, not paused: "Time to pay ended". */
    WINDOW_ENDED,

    /** Seller × `settling` as `auto-refund`: "Refund in progress". */
    REFUNDING,

    /** Seller × `refunded` as `auto-refund`: the refund's confirmations. */
    REFUNDED,

    /** Buyer × `settling` as `auto-refund`: SellerCancelled. */
    SELLER_CANCELLED,
}

/** Why Cancel and get refund is locked by [refundTimerCheck]. */
object RefundTimerRefusal {
    /** No escrow run on this device has verified the moderator's attestation yet (or none runs here). */
    const val UNATTESTED = "timer-unattested"

    /** The view's time to pay is not the attested one, or its `payBy` comes before `securedAt` + the attested time. */
    const val MISMATCH = "timer-mismatch"

    /** The server says the time to pay is over, but this device's clock is more than the skew allowance behind. */
    const val CLOCK = "timer-clock"
}

object SellerRefundRules {
    private val ATOMIC = Regex("^(0|[1-9][0-9]*)$")
    private const val SELLER = "seller"
    private const val BUYER = "buyer"
    private const val MIN_MS = 60_000L

    /** Client events still accepted while the trade is paused (machine.ts WHILE_PAUSED). */
    private val WHILE_PAUSED = setOf("mark-paid", "buyer-cancel", "fund-started", "walk-away", "open-dispute")

    /** An ISO instant as ms; null stays null; anything else throws. */
    internal fun date(s: String?, name: String): Long? {
        if (s == null) return null
        return try {
            Instant.parse(s).toEpochMilli()
        } catch (_: Exception) {
            throw UnreadableRefundView(name)
        }
    }

    internal fun atomic(s: String?, name: String): BigInteger {
        if (s == null || !ATOMIC.matches(s)) throw UnreadableRefundView(name)
        return BigInteger(s)
    }

    /**
     * Web tradeFromView: every field the rebuilt trade carries must read, or the view allows nothing. Returns the
     * fields the three events use.
     */
    private class Read(val state: String, val paused: Boolean, val extensions: Int, val payBy: Long?, val paidAt: Long?, val fiatCents: BigInteger)

    private fun read(v: TradeViewDto): Read {
        atomic(v.amountAtomic, "amount")
        atomic(v.receivedAtomic, "received")
        atomic(v.lockedRate.centsPerXmr, "rate")
        val fiat = atomic(v.fiatCents, "fiat total")
        atomic(v.maxFiatCents, "offer maximum")
        date(v.takenAt, "takenAt") ?: throw UnreadableRefundView("takenAt")
        date(v.setupBy, "setupBy")
        date(v.fundBy, "fundBy")
        date(v.fundingSeenAt, "fundingSeenAt")
        date(v.fundStartedAt, "fundStartedAt")
        date(v.securedAt, "securedAt")
        val payBy = date(v.payBy, "payBy")
        val paidAt = date(v.paidAt, "paidAt")
        date(v.confirmBy, "confirmBy")
        date(v.settleBy, "settleBy")
        date(v.releaseClaimedAt, "releaseClaimedAt")
        val paused = date(v.pausedAt, "pausedAt") != null
        date(v.closedAt, "closedAt")
        date(v.cancelConfirmedAt, "cancelConfirmedAt")
        date(v.cancelConfirmableAt, "cancelConfirmableAt")
        date(v.sellerNudgedAt, "sellerNudgedAt")
        if (v.extensions < 0) throw UnreadableRefundView("extensions")
        return Read(v.state, paused, v.extensions, payBy, paidAt, fiat)
    }

    /**
     * The machine's rule code for [e] by [by] at [nowMs] (server clock), or null when it would accept it (web
     * `refusalFor`). Throws [UnreadableRefundView] on a view it cannot read.
     */
    fun refusalFor(v: TradeViewDto, e: RefundEvent, by: String, nowMs: Long): String? {
        val t = read(v)
        if (by != BUYER && by != SELLER) return TradeRuleCode.WRONG_PARTY
        // Paused (maintenance or a hold): only WHILE_PAUSED goes through.
        if (t.paused && e.wire !in WHILE_PAUSED) return TradeRuleCode.WRONG_STATE
        val s = t.state
        return when (e) {
            is RefundEvent.MarkPaid -> when {
                by != BUYER -> TradeRuleCode.WRONG_PARTY
                s == "securing" -> TradeRuleCode.TOO_EARLY
                s != "secured" -> TradeRuleCode.WRONG_STATE
                e.fiatCents != t.fiatCents -> TradeRuleCode.TOTAL_CHANGED
                else -> null
            }
            RefundEvent.Extend -> when {
                by != SELLER -> TradeRuleCode.WRONG_PARTY
                s != "secured" -> TradeRuleCode.WRONG_STATE
                t.extensions >= RefundTimers.MAX_EXTENSIONS -> TradeRuleCode.NO_EXTENSIONS_LEFT
                t.payBy == null || nowMs < t.payBy -> TradeRuleCode.TOO_EARLY
                else -> null
            }
            RefundEvent.RequestRefund -> when {
                by != SELLER -> TradeRuleCode.WRONG_PARTY
                s != "secured" || t.paidAt != null -> TradeRuleCode.WRONG_STATE
                // machine.ts `past`: strictly after payBy.
                t.payBy == null || nowMs <= t.payBy -> TradeRuleCode.TOO_EARLY
                else -> null
            }
        }
    }

    /** Accepted now; an unreadable view allows nothing (web `allowed`). */
    private fun allowed(v: TradeViewDto, e: RefundEvent, by: String, nowMs: Long): Boolean = try {
        refusalFor(v, e, by, nowMs) == null
    } catch (_: UnreadableRefundView) {
        false
    }

    /** Web canRequestRefund: the seller may tap Cancel and get refund now (server clock). No nudge is needed. */
    fun canRequestRefund(v: TradeViewDto, nowMs: Long): Boolean = v.role == SELLER && allowed(v, RefundEvent.RequestRefund, SELLER, nowMs)

    /** Web canExtend: the window has ended and fewer than two extensions were used. */
    fun canExtend(v: TradeViewDto, nowMs: Long): Boolean = v.role == SELLER && allowed(v, RefundEvent.Extend, SELLER, nowMs)

    /** Web sellerRefundOpen: the seller, in `secured`, once the time to pay has passed (server clock) with no "I've paid". */
    fun sellerRefundOpen(v: TradeViewDto, nowMs: Long): Boolean = v.state == "secured" && canRequestRefund(v, nowMs)

    /** Web isSellerCancel: the seller's cancel after the time to pay, settling or refunded (the trade's `auto-refund`). */
    fun isSellerCancel(v: TradeViewDto): Boolean = (v.state == "settling" || v.state == "refunded") && v.settling == "auto-refund"

    /** Web canMarkPaid: the buyer may still tap I've paid until the seller cancels, also after the time to pay. */
    fun canMarkPaid(v: TradeViewDto, nowMs: Long): Boolean {
        val cents = v.fiatCents.takeIf { ATOMIC.matches(it) }?.let(::BigInteger) ?: return false
        return v.role == BUYER && allowed(v, RefundEvent.MarkPaid(cents), BUYER, nowMs)
    }

    /** Web REFUND_SLOTS: the refund screen the room shows for [v] at [nowMs] (server clock), or null. */
    fun slotOf(v: TradeViewDto, nowMs: Long): SellerRefundSlot? = when {
        v.role == SELLER && v.state == "secured" && sellerRefundOpen(v, nowMs) -> SellerRefundSlot.WINDOW_ENDED
        v.role == SELLER && v.state == "settling" && isSellerCancel(v) -> SellerRefundSlot.REFUNDING
        v.role == SELLER && v.state == "refunded" && isSellerCancel(v) -> SellerRefundSlot.REFUNDED
        v.role == BUYER && v.state == "settling" && isSellerCancel(v) -> SellerRefundSlot.SELLER_CANCELLED
        else -> null
    }

    /**
     * Android's fail-closed check before Cancel and get refund (on top of the machine's rule): null when the time to
     * pay is over by facts this device can check, else a [RefundTimerRefusal] code.
     *
     * - [attestedPayWindowMin]: the moderator's attested time to pay, from an escrow run that verified the attestation
     *   on this device. None: [RefundTimerRefusal.UNATTESTED].
     * - The view's `payWindowMin` must be the attested one, and its `payBy` must not come before `securedAt` + the
     *   attested time to pay (extensions and maintenance only move it later): else [RefundTimerRefusal.MISMATCH].
     * - [deviceNowMs] + the attestation's clock skew allowance must be past `payBy` too: a server clock that runs far
     *   ahead of this device cannot open the refund early ([RefundTimerRefusal.CLOCK]).
     */
    fun refundTimerCheck(v: TradeViewDto, attestedPayWindowMin: Int?, deviceNowMs: Long): String? {
        val window = attestedPayWindowMin?.takeIf { it > 0 } ?: return RefundTimerRefusal.UNATTESTED
        if (v.payWindowMin != window) return RefundTimerRefusal.MISMATCH
        val securedAt: Long
        val payBy: Long
        try {
            securedAt = date(v.securedAt, "securedAt") ?: return RefundTimerRefusal.MISMATCH
            payBy = date(v.payBy, "payBy") ?: return RefundTimerRefusal.MISMATCH
        } catch (_: UnreadableRefundView) {
            return RefundTimerRefusal.MISMATCH
        }
        if (payBy < securedAt + window * MIN_MS) return RefundTimerRefusal.MISMATCH
        if (deviceNowMs + ModAttestation.CLOCK_SKEW_MS <= payBy) return RefundTimerRefusal.CLOCK
        return null
    }

    /** Cancel and get refund may be tapped now: the machine's rule on the server clock and [refundTimerCheck]. */
    fun mayRequestRefund(v: TradeViewDto, serverNowMs: Long, attestedPayWindowMin: Int?, deviceNowMs: Long): Boolean =
        canRequestRefund(v, serverNowMs) && refundTimerCheck(v, attestedPayWindowMin, deviceNowMs) == null
}

/**
 * Web api/client.ts `serverClock`: the server's time from a view's `serverNow`, plus the device time elapsed since it
 * was read. Null when `serverNow` cannot be read (then nothing that needs the clock is allowed).
 */
class ServerClock private constructor(private val offsetMs: Long, private val deviceNow: () -> Long) {
    fun nowMs(): Long = deviceNow() + offsetMs

    companion object {
        fun of(serverNow: String, deviceNow: () -> Long): ServerClock? {
            val server = try {
                Instant.parse(serverNow).toEpochMilli()
            } catch (_: Exception) {
                return null
            }
            return ServerClock(server - deviceNow(), deviceNow)
        }
    }
}
