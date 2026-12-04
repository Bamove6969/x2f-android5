package com.x2f.demo

import com.x2f.demo.core.network.LockedRateDto
import com.x2f.demo.core.network.TradeViewDto
import com.x2f.demo.core.network.TraderSummaryDto
import com.x2f.demo.core.state.RefundEvent
import com.x2f.demo.core.state.RefundTimerRefusal
import com.x2f.demo.core.state.SellerRefundRules
import com.x2f.demo.core.state.SellerRefundSlot
import com.x2f.demo.core.state.ServerClock
import com.x2f.demo.core.state.TradeRuleCode
import com.x2f.demo.core.state.UnreadableRefundView
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.Timeout
import java.math.BigInteger
import java.time.Instant

/** Shared fixtures for the seller refund tests. */
internal object RefundFixtures {
    const val CODE = "ABCD-EFGH-JKMN-PQRS"
    const val MIN = 60_000L
    val SECURED_AT: Long = Instant.parse("2026-12-01T10:00:00Z").toEpochMilli()
    const val WINDOW = 60
    val PAY_BY: Long = SECURED_AT + WINDOW * MIN

    fun iso(ms: Long): String = Instant.ofEpochMilli(ms).toString()

    fun view(
        role: String = "seller",
        state: String = "secured",
        payBy: Long? = PAY_BY,
        securedAt: Long? = SECURED_AT,
        payWindowMin: Int = WINDOW,
        extensions: Int = 0,
        paidAt: String? = null,
        pausedAt: String? = null,
        settling: String? = null,
        serverNow: Long = PAY_BY + MIN,
        fiatCents: String = "15000",
        amountAtomic: String = "1000000000000",
        receivedAtomic: String = "1010000000000",
        takenAt: String = iso(SECURED_AT - 30 * MIN),
        txHash: String? = null,
    ) = TradeViewDto(
        code = CODE,
        role = role,
        poster = "seller",
        state = state,
        counterparty = TraderSummaryDto(displayName = "Sam", tradeTag = "sam_b"),
        methodId = "sepa",
        amountAtomic = amountAtomic,
        fiatCents = fiatCents,
        lockedRate = LockedRateDto("EUR", "15000"),
        maxFiatCents = "15000",
        receivedAtomic = receivedAtomic,
        extensions = extensions,
        settling = settling,
        takenAt = takenAt,
        securedAt = securedAt?.let(::iso),
        payBy = payBy?.let(::iso),
        payWindowMin = payWindowMin,
        paidAt = paidAt,
        pausedAt = pausedAt,
        txHash = txHash,
        serverNow = iso(serverNow),
    )
}

class SellerRefundRulesTest {
    @get:Rule
    val timeout: Timeout = Timeout.seconds(30)

    private val v = RefundFixtures.view()
    private val payBy = RefundFixtures.PAY_BY
    private val min = RefundFixtures.MIN

    @Test
    fun refundOpensOnlyStrictlyAfterPayByOnTheServerClock() {
        assertFalse(SellerRefundRules.canRequestRefund(v, payBy - 1))
        assertEquals(TradeRuleCode.TOO_EARLY, SellerRefundRules.refusalFor(v, RefundEvent.RequestRefund, "seller", payBy))
        assertFalse(SellerRefundRules.sellerRefundOpen(v, payBy))
        assertTrue(SellerRefundRules.canRequestRefund(v, payBy + 1))
        assertTrue(SellerRefundRules.sellerRefundOpen(v, payBy + 1))
        assertEquals(SellerRefundSlot.WINDOW_ENDED, SellerRefundRules.slotOf(v, payBy + 1))
        assertNull(SellerRefundRules.slotOf(v, payBy))
        // No payBy at all: never.
        assertFalse(SellerRefundRules.canRequestRefund(RefundFixtures.view(payBy = null), payBy + 10 * min))
    }

    @Test
    fun extendIsAcceptedFromPayByItselfAtMostTwice() {
        assertEquals(TradeRuleCode.TOO_EARLY, SellerRefundRules.refusalFor(v, RefundEvent.Extend, "seller", payBy - 1))
        assertTrue(SellerRefundRules.canExtend(v, payBy))
        assertTrue(SellerRefundRules.canExtend(RefundFixtures.view(extensions = 1), payBy + 1))
        val two = RefundFixtures.view(extensions = 2)
        assertEquals(TradeRuleCode.NO_EXTENSIONS_LEFT, SellerRefundRules.refusalFor(two, RefundEvent.Extend, "seller", payBy + 1))
        assertFalse(SellerRefundRules.canExtend(two, payBy + 1))
        // The refund itself is not limited by extensions.
        assertTrue(SellerRefundRules.canRequestRefund(two, payBy + 1))
        assertFalse(SellerRefundRules.canExtend(RefundFixtures.view(payBy = null), payBy + 1))
    }

    @Test
    fun onlyTheSellerAndOnlyWhileSecuredAndUnpaid() {
        val buyer = RefundFixtures.view(role = "buyer")
        assertFalse(SellerRefundRules.canRequestRefund(buyer, payBy + 1))
        assertFalse(SellerRefundRules.canExtend(buyer, payBy + 1))
        assertNull(SellerRefundRules.slotOf(buyer, payBy + 1))
        assertEquals(TradeRuleCode.WRONG_PARTY, SellerRefundRules.refusalFor(v, RefundEvent.RequestRefund, "buyer", payBy + 1))
        assertEquals(TradeRuleCode.WRONG_PARTY, SellerRefundRules.refusalFor(v, RefundEvent.Extend, "buyer", payBy + 1))
        assertEquals(TradeRuleCode.WRONG_PARTY, SellerRefundRules.refusalFor(v, RefundEvent.RequestRefund, "mod", payBy + 1))
        val paid = RefundFixtures.view(state = "paid", paidAt = RefundFixtures.iso(payBy - min))
        assertEquals(TradeRuleCode.WRONG_STATE, SellerRefundRules.refusalFor(paid, RefundEvent.RequestRefund, "seller", payBy + 1))
        assertEquals(TradeRuleCode.WRONG_STATE, SellerRefundRules.refusalFor(paid, RefundEvent.Extend, "seller", payBy + 1))
        // secured with a paidAt (a view in between): still no cancel after "I've paid".
        val securedPaid = RefundFixtures.view(paidAt = RefundFixtures.iso(payBy - min))
        assertEquals(TradeRuleCode.WRONG_STATE, SellerRefundRules.refusalFor(securedPaid, RefundEvent.RequestRefund, "seller", payBy + 1))
        assertNull(SellerRefundRules.refusalFor(securedPaid, RefundEvent.Extend, "seller", payBy + 1))
        assertFalse(SellerRefundRules.canRequestRefund(RefundFixtures.view(state = "securing"), payBy + 1))
    }

    @Test
    fun maintenanceKeepsBothClosedButNotIvePaid() {
        val paused = RefundFixtures.view(pausedAt = RefundFixtures.iso(payBy - min))
        assertEquals(TradeRuleCode.WRONG_STATE, SellerRefundRules.refusalFor(paused, RefundEvent.RequestRefund, "seller", payBy + 1))
        assertEquals(TradeRuleCode.WRONG_STATE, SellerRefundRules.refusalFor(paused, RefundEvent.Extend, "seller", payBy + 1))
        assertFalse(SellerRefundRules.sellerRefundOpen(paused, payBy + 1))
        val pausedBuyer = RefundFixtures.view(role = "buyer", pausedAt = RefundFixtures.iso(payBy - min))
        assertTrue(SellerRefundRules.canMarkPaid(pausedBuyer, payBy + 1))
    }

    @Test
    fun ivePaidStaysPossibleAfterPayByUntilTheSellersCancel() {
        val buyer = RefundFixtures.view(role = "buyer")
        assertTrue(SellerRefundRules.canMarkPaid(buyer, payBy + 60 * min))
        assertFalse(SellerRefundRules.canMarkPaid(v, payBy + 1)) // the seller never
        val cancelled = RefundFixtures.view(role = "buyer", state = "settling", settling = "auto-refund")
        assertFalse(SellerRefundRules.canMarkPaid(cancelled, payBy + 1))
        assertEquals(TradeRuleCode.TOO_EARLY, SellerRefundRules.refusalFor(RefundFixtures.view(role = "buyer", state = "securing"), RefundEvent.MarkPaid(BigInteger("15000")), "buyer", payBy))
        assertEquals(TradeRuleCode.TOTAL_CHANGED, SellerRefundRules.refusalFor(buyer, RefundEvent.MarkPaid(BigInteger("14999")), "buyer", payBy))
        assertFalse(SellerRefundRules.canMarkPaid(RefundFixtures.view(role = "buyer", fiatCents = "x"), payBy))
        assertEquals(SellerRefundSlot.SELLER_CANCELLED, SellerRefundRules.slotOf(cancelled, payBy + 1))
    }

    @Test
    fun isSellerCancelIsTheAutoRefundOnly() {
        assertTrue(SellerRefundRules.isSellerCancel(RefundFixtures.view(state = "settling", settling = "auto-refund")))
        assertTrue(SellerRefundRules.isSellerCancel(RefundFixtures.view(state = "refunded", settling = "auto-refund")))
        for (k in listOf("release", "buyer-cancel", "mutual-cancel", "lapse-refund", null)) {
            assertFalse(k.toString(), SellerRefundRules.isSellerCancel(RefundFixtures.view(state = "settling", settling = k)))
        }
        assertFalse(SellerRefundRules.isSellerCancel(RefundFixtures.view(state = "disputed", settling = "auto-refund")))
        assertEquals(SellerRefundSlot.REFUNDING, SellerRefundRules.slotOf(RefundFixtures.view(state = "settling", settling = "auto-refund"), 0))
        assertEquals(SellerRefundSlot.REFUNDED, SellerRefundRules.slotOf(RefundFixtures.view(state = "refunded", settling = "auto-refund"), 0))
        assertNull(SellerRefundRules.slotOf(RefundFixtures.view(role = "buyer", state = "refunded", settling = "auto-refund"), 0))
        assertNull(SellerRefundRules.slotOf(RefundFixtures.view(state = "settling", settling = "release"), 0))
    }

    @Test
    fun anUnreadableViewAllowsNothing() {
        val bad = listOf(
            RefundFixtures.view(payBy = null).copy(payBy = "soon"),
            RefundFixtures.view().copy(amountAtomic = "-1"),
            RefundFixtures.view().copy(receivedAtomic = "01"),
            RefundFixtures.view().copy(maxFiatCents = ""),
            RefundFixtures.view().copy(takenAt = "x"),
            RefundFixtures.view().copy(lockedRate = LockedRateDto("EUR", "1.5")),
            RefundFixtures.view().copy(settleBy = "never"),
            RefundFixtures.view().copy(extensions = -1),
        )
        for (b in bad) {
            assertFalse(b.toString(), SellerRefundRules.canRequestRefund(b, payBy + 1))
            assertFalse(SellerRefundRules.canExtend(b, payBy + 1))
            assertNull(SellerRefundRules.slotOf(b, payBy + 1))
            try {
                SellerRefundRules.refusalFor(b, RefundEvent.RequestRefund, "seller", payBy + 1)
                throw AssertionError("read $b")
            } catch (_: UnreadableRefundView) {
            }
        }
    }

    @Test
    fun theTimerCheckNeedsTheAttestedWindowAndAgreeingClocks() {
        val now = payBy + 1
        assertNull(SellerRefundRules.refundTimerCheck(v, RefundFixtures.WINDOW, now))
        assertEquals(RefundTimerRefusal.UNATTESTED, SellerRefundRules.refundTimerCheck(v, null, now))
        assertEquals(RefundTimerRefusal.UNATTESTED, SellerRefundRules.refundTimerCheck(v, 0, now))
        // The view's window is not the attested one.
        assertEquals(RefundTimerRefusal.MISMATCH, SellerRefundRules.refundTimerCheck(v, 90, now))
        // A view that claims a longer time to pay than the attested one is a mismatch too, not trusted either way.
        assertEquals(RefundTimerRefusal.MISMATCH, SellerRefundRules.refundTimerCheck(v, 30, now))
        // A payBy before securedAt + the attested window (the API shortened the time to pay).
        val short = RefundFixtures.view(payBy = payBy - 1)
        assertEquals(RefundTimerRefusal.MISMATCH, SellerRefundRules.refundTimerCheck(short, RefundFixtures.WINDOW, now))
        assertNull(SellerRefundRules.refundTimerCheck(RefundFixtures.view(payBy = payBy + 30 * min, extensions = 1), RefundFixtures.WINDOW, payBy + 31 * min))
        assertEquals(RefundTimerRefusal.MISMATCH, SellerRefundRules.refundTimerCheck(RefundFixtures.view(securedAt = null), RefundFixtures.WINDOW, now))
        assertEquals(RefundTimerRefusal.MISMATCH, SellerRefundRules.refundTimerCheck(RefundFixtures.view(payBy = null), RefundFixtures.WINDOW, now))
        assertEquals(RefundTimerRefusal.MISMATCH, SellerRefundRules.refundTimerCheck(v.copy(securedAt = "x"), RefundFixtures.WINDOW, now))
        // The device clock: within the 10 min allowance of payBy is fine, more behind is not.
        assertNull(SellerRefundRules.refundTimerCheck(v, RefundFixtures.WINDOW, payBy - 10 * min + 1))
        assertEquals(RefundTimerRefusal.CLOCK, SellerRefundRules.refundTimerCheck(v, RefundFixtures.WINDOW, payBy - 10 * min))
        assertTrue(SellerRefundRules.mayRequestRefund(v, payBy + 1, RefundFixtures.WINDOW, payBy))
        assertFalse(SellerRefundRules.mayRequestRefund(v, payBy, RefundFixtures.WINDOW, payBy))
        assertFalse(SellerRefundRules.mayRequestRefund(v, payBy + 1, null, payBy))
    }

    @Test
    fun theServerClockIsTheServersTimePlusDeviceTimeElapsed() {
        var device = 1_000L
        fun advance(ms: Long) { device += ms }
        val c = assertNotNull(ServerClock.of(RefundFixtures.iso(payBy), { device }))
        assertEquals(payBy, c!!.nowMs())
        advance(5_000)
        assertEquals(payBy + 5_000, c.nowMs())
        assertNull(ServerClock.of("not a time", { device }))
    }

    private fun <T> assertNotNull(x: T?): T? {
        org.junit.Assert.assertNotNull(x)
        return x
    }
}
