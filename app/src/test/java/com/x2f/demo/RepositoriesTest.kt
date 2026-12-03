package com.x2f.demo

import com.x2f.demo.core.repo.OffersRepository
import com.x2f.demo.core.repo.TradesRepository
import com.x2f.demo.core.security.CosignDecision
import com.x2f.demo.model.DemoFixtures
import com.x2f.demo.model.DemoOffer
import com.x2f.demo.model.EscrowStage
import com.x2f.demo.model.TradeSide
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class RepositoriesTest {

    // --- OffersRepository tests ---

    @Test
    fun filterOffersFiltersBySideMethodAndQuery() {
        val repo = OffersRepository()

        val buyOffers = repo.filterOffers(side = TradeSide.BUY, method = null, query = "")
        assertEquals(3, buyOffers.size)
        assertTrue(buyOffers.all { it.side == TradeSide.BUY })

        val sellInterac = repo.filterOffers(
            side = TradeSide.SELL,
            method = "Interac e-Transfer",
            query = "",
        )
        assertEquals(1, sellInterac.size)
        assertEquals("pacific_otc", sellInterac.first().traderName)

        val queryByTrader = repo.filterOffers(
            side = TradeSide.BUY,
            method = "All",
            query = "  cascadia ",
        )
        assertEquals(1, queryByTrader.size)
        assertEquals("ofr-2", queryByTrader.first().id)

        val queryByBadge = repo.filterOffers(
            side = TradeSide.BUY,
            method = null,
            query = "pgp verified",
        )
        assertEquals(1, queryByBadge.size)
        assertEquals("maple_cash", queryByBadge.first().traderName)
    }

    @Test
    fun togglePauseOfferSetsAndClearsHiddenReason() {
        val repo = OffersRepository()

        // my-1 starts active (paused = false, hiddenReason = null)
        val initialActive = repo.myOffers.value.first { it.id == "my-1" }
        assertFalse(initialActive.paused)
        assertNull(initialActive.hiddenReason)

        repo.togglePauseOffer("my-1")
        val afterPause = repo.myOffers.value.first { it.id == "my-1" }
        assertTrue(afterPause.paused)
        assertEquals(OffersRepository.PAUSED_HIDDEN_REASON, afterPause.hiddenReason)

        repo.togglePauseOffer("my-1")
        val afterResume = repo.myOffers.value.first { it.id == "my-1" }
        assertFalse(afterResume.paused)
        assertNull(afterResume.hiddenReason)
    }

    @Test
    fun publishOfferPrependsNewOfferToMyOffers() {
        val repo = OffersRepository()
        val initialCount = repo.myOffers.value.size

        val newOffer = DemoOffer(
            id = "my-99",
            traderName = "you",
            initials = "YO",
            side = TradeSide.SELL,
            method = "SEPA Instant",
            priceCad = 255.00,
            spreadPct = 2.66,
            minCad = 100,
            maxCad = 2500,
            tradesCount = 47,
            avgReleaseMin = 4,
            badges = listOf("Security key verified"),
        )

        repo.publishOffer(newOffer)

        assertEquals(initialCount + 1, repo.myOffers.value.size)
        assertEquals("my-99", repo.myOffers.value.first().id)
    }

    @Test
    fun replaceBrowseOffersFromApiUpdatesBrowseOffersStateFlow() {
        val repo = OffersRepository()
        val liveOffer = DemoOffer(
            id = "live-1",
            traderName = "staging_maker",
            initials = "SM",
            side = TradeSide.BUY,
            method = "Interac e-Transfer",
            priceCad = 251.00,
            spreadPct = 1.05,
            minCad = 50,
            maxCad = 1500,
            tradesCount = 12,
            avgReleaseMin = 5,
            badges = listOf("Live API"),
        )

        repo.replaceBrowseOffersFromApi(listOf(liveOffer))

        assertEquals(1, repo.browseOffers.value.size)
        assertEquals("live-1", repo.browseOffers.value.first().id)
        assertEquals("staging_maker", repo.browseOffers.value.first().traderName)
    }

    // --- TradesRepository tests ---

    @Test
    fun createTradeFromOfferAddsSecuredTradeAtTop() {
        val repo = TradesRepository()
        val initialCount = repo.trades.value.size
        val offer = DemoFixtures.offers.first()

        val created = repo.createTradeFromOffer(
            offer = offer,
            fiatCad = 505.60,
            xmrAmount = 2.0,
        )

        assertEquals(initialCount + 1, repo.trades.value.size)
        assertEquals(created, repo.trades.value.first())
        assertEquals(offer.traderName, created.counterparty)
        assertEquals(offer.method, created.paymentMethod)
        assertEquals("2.0000", created.xmrAmount)
        assertEquals("$505.60 CAD", created.fiatAmount)
        assertEquals(EscrowStage.SECURED, created.stage)
        assertEquals(0, created.confirmations)
        assertFalse(created.sellerSigned)
        assertFalse(created.buyerSigned)
    }

    @Test
    fun advanceConfirmationsAndMarkPaidUpdateTargetTrade() {
        val repo = TradesRepository()
        val securedCode = "X2F-1M8C-5T"

        repo.advanceConfirmations(securedCode, 10)
        val afterConfirm = repo.trades.value.first { it.code == securedCode }
        assertEquals(10, afterConfirm.confirmations)
        assertEquals(EscrowStage.SECURED, afterConfirm.stage)

        repo.markPaid(securedCode)
        val afterPaid = repo.trades.value.first { it.code == securedCode }
        assertEquals(EscrowStage.PAID, afterPaid.stage)
    }

    @Test
    fun attemptReleaseBlockedWhenPayoutNotPinned() {
        val repo = TradesRepository()
        val targetTrade = DemoFixtures.initialTrade
        assertEquals(EscrowStage.PAID, targetTrade.stage)

        val decision = repo.attemptRelease(
            tradeCode = targetTrade.code,
            ownPayoutAddress = targetTrade.payoutAddress,
            payoutPinned = false,
        )

        assertEquals(CosignDecision.Reject("payout-not-confirmed"), decision)

        val updated = repo.trades.value.first { it.code == targetTrade.code }
        assertEquals(EscrowStage.PAID, updated.stage)
        assertFalse(updated.sellerSigned)
        assertFalse(updated.buyerSigned)
    }

    @Test
    fun attemptReleaseBlockedWhenOwnPayoutAddressMismatches() {
        val repo = TradesRepository()
        val targetTrade = DemoFixtures.initialTrade

        val decision = repo.attemptRelease(
            tradeCode = targetTrade.code,
            ownPayoutAddress = "8DifferentAddress1111111111111111111111111111111111111111111111111111111111111111111111111111111",
            payoutPinned = true,
        )

        assertEquals(CosignDecision.Reject("missing-buyer-payout"), decision)

        val updated = repo.trades.value.first { it.code == targetTrade.code }
        assertEquals(EscrowStage.PAID, updated.stage)
        assertFalse(updated.sellerSigned)
        assertFalse(updated.buyerSigned)
    }

    @Test
    fun attemptReleaseAllowedWhenPayoutPinnedTransitionsToReleased() {
        val repo = TradesRepository()
        val targetTrade = DemoFixtures.initialTrade

        val decision = repo.attemptRelease(
            tradeCode = targetTrade.code,
            ownPayoutAddress = targetTrade.payoutAddress,
            payoutPinned = true,
        )

        assertEquals(CosignDecision.Allow, decision)

        val updated = repo.trades.value.first { it.code == targetTrade.code }
        assertEquals(EscrowStage.RELEASED, updated.stage)
        assertTrue(updated.sellerSigned)
        assertTrue(updated.buyerSigned)
        assertEquals(0, updated.minutesLeft)
    }

    @Test
    fun appendChatMessageAppendsNonBlankMessages() {
        val repo = TradesRepository()
        val initialCount = repo.messages.value.size

        repo.appendChatMessage(sender = "you", body = "   ", isMe = true)
        assertEquals(initialCount, repo.messages.value.size)

        repo.appendChatMessage(
            sender = "you",
            body = "  Payment sent, reference #4421  ",
            isMe = true,
        )

        assertEquals(initialCount + 1, repo.messages.value.size)
        val last = repo.messages.value.last()
        assertNotNull(last)
        assertEquals("you", last.sender)
        assertEquals("Payment sent, reference #4421", last.body)
        assertTrue(last.isMe)
    }
}
