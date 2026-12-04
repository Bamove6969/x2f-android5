package com.x2f.demo

import com.x2f.demo.core.network.CardMethodDto
import com.x2f.demo.core.network.OfferCardDto
import com.x2f.demo.core.network.OfferPricingDto
import com.x2f.demo.core.network.OfferTierDto
import com.x2f.demo.core.network.TraderSummaryDto
import com.x2f.demo.core.state.MarketNow
import com.x2f.demo.core.state.OfferRange
import com.x2f.demo.core.state.Quote
import com.x2f.demo.core.state.QuoteOffer
import com.x2f.demo.core.state.QuoteTier
import com.x2f.demo.core.state.RangeCheck
import com.x2f.demo.core.state.amountText
import com.x2f.demo.core.state.atomicForFiat
import com.x2f.demo.core.state.currencyExponent
import com.x2f.demo.core.state.dealMaxFiat
import com.x2f.demo.core.state.feeFor
import com.x2f.demo.core.state.fiatCentsOf
import com.x2f.demo.core.state.fiatWhole
import com.x2f.demo.core.state.formatMinor
import com.x2f.demo.core.state.formatXmr
import com.x2f.demo.core.state.formatXmrExact
import com.x2f.demo.core.state.maxText
import com.x2f.demo.core.state.minTradeXmr
import com.x2f.demo.core.state.offerRate
import com.x2f.demo.core.state.parseAmount
import com.x2f.demo.core.state.quote
import com.x2f.demo.core.state.quoteExponent
import com.x2f.demo.core.state.quoteOfferOf
import com.x2f.demo.core.state.rangeAllows
import com.x2f.demo.core.state.rangeText
import com.x2f.demo.core.state.rateFor
import com.x2f.demo.core.state.sellerFundsAtomic
import com.x2f.demo.core.state.xmrText
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test
import java.math.BigInteger

/**
 * The live quote's maths and text, with the web's own vectors: apps/web/test/quote.test.ts (Task 18, J-16)
 * and packages/trade money.ts / offerRange.ts as quoted there.
 */
class LiveQuoteModelTest {

    private fun b(v: Long): BigInteger = BigInteger.valueOf(v)
    private val xmr: BigInteger = BigInteger.TEN.pow(12)

    private val marketUsd = MarketNow(b(33_000), 2, b(33_000))

    /** satoshi_ghost's sell ad on the BuyQuote board: Zelle, USD, $330.00 / XMR, $50 to $1,500. */
    private val sellAd = QuoteOffer(
        id = "offer-ghost", side = "sell", currency = "USD", posterTag = "satoshi_ghost", posterStage = "graduated",
        pricingMode = "market", marginBps = 0, amountUnit = "fiat", minAtomic = null, maxAtomic = null,
        minFiatCents = b(5_000), maxFiatCents = b(150_000), minTrades = 0, methodId = "ZELLE", adjustBps = 0,
        tiers = emptyList(), viewerTrades = null,
    )
    private val buyAd = sellAd.copy(id = "offer-mira", side = "buy", posterTag = "mira.k")

    private fun ok(q: Quote): Quote.Ok = q as? Quote.Ok ?: throw AssertionError("expected a quote, got $q")

    // --- parseAmount -----------------------------------------------------------------------

    @Test
    fun parseAmount_readsFiatToCents_andXmrToAtomic() {
        assertEquals(b(41_250), parseAmount("412.50", "fiat"))
        assertEquals(b(150_000), parseAmount("1,500", "fiat"))
        assertEquals(b(50), parseAmount(".5", "fiat"))
        assertEquals(b(1_250_000_000_000), parseAmount("1.25", "xmr"))
        assertEquals(BigInteger.ONE, parseAmount("0.000000000001", "xmr"))
    }

    @Test
    fun parseAmount_refusesWhatIsNotAPlainAmount() {
        for (bad in listOf("", " ", "abc", "1.234", "1e3", "-5", "1.2.3", "$5", "0x10")) assertNull(bad, parseAmount(bad, "fiat"))
        assertNull(parseAmount("1.0000000000001", "xmr"))
    }

    @Test
    fun parseAmount_honoursTheExponent() {
        assertEquals(b(41_250), parseAmount("41250", "fiat", 0))
        assertNull(parseAmount("412.5", "fiat", 0))
        assertEquals(b(1_234), parseAmount("1.234", "fiat", 3))
        assertNull(parseAmount("1.2345", "fiat", 3))
        assertEquals(b(1_250_000_000_000), parseAmount("1.25", "xmr", 0))
    }

    // --- exponent-aware fiat text ----------------------------------------------------------

    @Test
    fun formatMinor_writesTheExponent_exactly_andFiatWholeDropsAZeroFraction() {
        assertEquals("$412.50", formatMinor(b(41_250), "USD", 2))
        assertEquals("¥41,250", formatMinor(b(41_250), "JPY", 0))
        assertEquals("KWD 1.234", formatMinor(b(1_234), "KWD", 3))
        assertEquals("KWD 0.005", formatMinor(b(5), "KWD", 3))
        assertEquals("¥5,000", fiatWhole(b(5_000), "JPY", 0))
        assertEquals("$1,500", fiatWhole(b(150_000), "USD", 2))
        assertEquals("KWD 1.500", fiatWhole(b(1_500), "KWD", 3))
        assertEquals("$50", fiatWhole(b(5_000), "USD"))
        assertEquals("$412.50", fiatWhole(b(41_250), "USD"))
        // Exact for any size: no Double anywhere.
        assertEquals("$123,456,789,012,345,678.90", formatMinor(BigInteger("12345678901234567890"), "USD", 2))
    }

    @Test
    fun amountText_fillsTheBoxWithTheExponent() {
        assertEquals("150000", amountText(b(150_000), "fiat", b(33_000), 0))
        assertEquals("1.500", amountText(b(1_500), "fiat", b(100_000), 3))
        assertEquals("1500.00", amountText(b(150_000), "fiat", b(33_000), 2))
    }

    @Test
    fun exponent_fromTheFeed_elseFromTheCurrency() {
        val jpy = sellAd.copy(currency = "JPY")
        assertEquals(0, quoteExponent(jpy, MarketNow(b(33_000), 0, b(33_000))))
        assertEquals(0, quoteExponent(jpy, null))
        assertEquals(0, currencyExponent("JPY"))
        assertEquals(3, currencyExponent("KWD"))
        assertEquals(2, currencyExponent("USD"))
        assertEquals(2, currencyExponent("XXX"))
    }

    @Test
    fun jpy_quotesWholeYen() {
        val jpy = sellAd.copy(currency = "JPY")
        val market = MarketNow(b(33_000), 0, b(33_000))
        val q = ok(quote(jpy, market, "41250", "fiat"))
        assertEquals(b(1_250_000_000_000), q.amountAtomic)
        assertEquals(b(41_250), q.fiatCents)
        assertTrue(quote(jpy, market, "412.50", "fiat") is Quote.Enter)
    }

    // --- quote -----------------------------------------------------------------------------

    @Test
    fun buyQuoteBoard_41250_at_330_is_1_25_xmr_andTheTotalIsWhatTheTradeStores() {
        val q = ok(quote(sellAd, marketUsd, "412.50", "fiat"))
        val rate = offerRate("market", 0, marketUsd)!!
        assertEquals(rate, q.rate)
        assertEquals(atomicForFiat(b(41_250), rate), q.amountAtomic)
        assertEquals("1.250000", formatXmr(q.amountAtomic))
        assertEquals(fiatCentsOf(q.amountAtomic, rate), q.fiatCents)
        assertEquals(b(41_250), q.fiatCents)
    }

    @Test
    fun theShownTotal_alwaysEqualsFiatCentsOfTheAmountSent() {
        for (cents in listOf(32_990L, 33_000L, 33_123L, 1_234_567L)) {
            for (text in listOf("50", "50.01", "99.99", "412.50", "777.77", "1499.99", "1500")) {
                val q = quote(sellAd, MarketNow(b(cents), 2, b(cents)), text, "fiat") as? Quote.Ok ?: continue
                assertEquals(fiatCentsOf(q.amountAtomic, q.rate), q.fiatCents)
                assertEquals(parseAmount(text, "fiat"), q.fiatCents)
            }
        }
    }

    @Test
    fun theTakerNeverPaysAFee() {
        val buy = ok(quote(sellAd, marketUsd, "412.50", "fiat"))
        val sell = ok(quote(buyAd, marketUsd, "1.25", "xmr"))
        assertEquals(buy.amountAtomic, buy.receiveAtomic)
        assertEquals(b(1_250_000_000_000), sell.amountAtomic)
        assertEquals(sell.amountAtomic, sell.sellerFundsAtomic)
        // A seller-poster funds amount + 1% (escrowPlan); feeFor floors.
        assertEquals(b(1_262_500_000_000), sellerFundsAtomic(b(1_250_000_000_000), "seller"))
        assertEquals(b(1), feeFor(b(199)))
    }

    @Test
    fun withTheFeedDown_noOfferQuotes_andAFixedPriceIsRefused() {
        for (m in listOf(-5000, 0, 5000)) assertEquals(Quote.PriceUnavailable, quote(sellAd.copy(marginBps = m), null, "340", "fiat"))
        try {
            quote(sellAd.copy(pricingMode = "fixed"), marketUsd, "340", "fiat")
            fail("fixed pricing")
        } catch (_: IllegalArgumentException) {
        }
        try {
            quote(sellAd.copy(pricingMode = "fixed"), null, "340", "fiat")
            fail("fixed pricing")
        } catch (_: IllegalArgumentException) {
        }
    }

    @Test
    fun checksTheRangeOnTheFiatTotal_forEitherUnit() {
        assertTrue(quote(sellAd, marketUsd, "49.99", "fiat") is Quote.TooLow)
        assertTrue(quote(sellAd, marketUsd, "1500.01", "fiat") is Quote.TooHigh)
        assertTrue(quote(sellAd, marketUsd, "1500", "fiat") is Quote.Ok)
        assertTrue(quote(sellAd, marketUsd, "5", "xmr") is Quote.TooHigh)
        assertTrue(quote(sellAd, marketUsd, "0.1", "xmr") is Quote.TooLow)
        assertTrue(quote(sellAd, marketUsd, "", "fiat") is Quote.Enter)
        assertTrue(quote(sellAd, marketUsd, "x", "fiat") is Quote.Enter)
    }

    @Test
    fun opensAt_isNotTakeable() {
        assertEquals(Quote.OpensAt("building"), quote(sellAd.copy(opensAt = "building"), marketUsd, "412.50", "fiat"))
    }

    @Test
    fun theSitesMinimumTradeSize_isBelowMin_overTheOffersOwnRange() {
        val min = b(4_000_000_000) // 0.004 XMR
        val q = quote(sellAd.copy(minFiatCents = b(1)), marketUsd, "1", "fiat", min)
        assertTrue(q.toString(), q is Quote.BelowMin)
        assertEquals(min, (q as Quote.BelowMin).minAtomic)
        // Under the offer's range too: the site's minimum is said when it is the higher.
        assertTrue(quote(sellAd, marketUsd, "0.5", "fiat", min) is Quote.BelowMin)
        assertTrue(quote(sellAd, marketUsd, "412.50", "fiat", min) is Quote.Ok)
        assertEquals("0.004 XMR", minTradeXmr(min))
    }

    @Test
    fun usDollars_besideANonUsdTrade() {
        val eur = sellAd.copy(currency = "EUR")
        val q = ok(quote(eur, MarketNow(b(30_000), 2, b(33_000)), "300", "fiat"))
        assertEquals(b(30_000), q.rate)
        assertEquals(b(33_000), q.usdCents)
        assertNull(ok(quote(sellAd, marketUsd, "300", "fiat")).usdCents)
    }

    @Test
    fun usDollars_carryTheOffersMargin_halfUp() {
        val margin = ok(quote(sellAd.copy(currency = "EUR", marginBps = 500), MarketNow(b(30_000), 2, b(33_000)), "315", "fiat"))
        assertEquals(b(31_500), margin.rate)
        assertEquals(xmr, margin.amountAtomic)
        assertEquals(b(34_650), margin.usdPerXmrCents)
        assertEquals(b(34_650), margin.usdCents)
        val half = ok(quote(sellAd.copy(currency = "EUR", marginBps = -5000), MarketNow(b(30_000), 2, b(33_000)), "150", "fiat"))
        assertEquals(b(15_000), half.rate)
        assertEquals(b(16_500), half.usdPerXmrCents)
        assertEquals(b(16_500), half.usdCents)
        val tiny = ok(quote(sellAd.copy(currency = "EUR", minFiatCents = BigInteger.ONE), MarketNow(b(30_000), 2, b(33_000)), "1", "fiat"))
        assertEquals(b(110), tiny.usdCents)
    }

    @Test
    fun xmrText_showsExactlyWhatIsSent() {
        assertEquals("1.250000", xmrText(b(1_250_000_000_000)))
        assertEquals("1.0000009", xmrText(b(1_000_000_900_000)))
        assertEquals("1.000000000001", xmrText(b(1_000_000_000_001)))
        assertEquals("4.545454545454", xmrText(b(4_545_454_545_454)))
        assertEquals("0.000000", xmrText(BigInteger.ZERO))
        assertEquals("1.0000001", xmrText(b(1_000_000_100_000)))
        assertEquals("0.9999999", xmrText(b(999_999_900_000)))
        assertEquals(formatXmrExact(b(610_529_733_574)), "0.610529733574")
    }

    // --- an offer set in XMR (review M1) ------------------------------------------------------

    private val cad = MarketNow(b(1_500_033), 2, b(1_100_000))
    private val cadRate = b(1_500_033)
    private val xmrAd = sellAd.copy(currency = "CAD", amountUnit = "xmr", minAtomic = xmr / b(10), maxAtomic = xmr / b(2), minFiatCents = null, maxFiatCents = null)
    private fun qx(text: String, unit: String) = quote(xmrAd, cad, text, unit)

    @Test
    fun xmrRange_typedInXmr_theBoundsPass_oneAtomicPastIsRefused() {
        assertTrue(qx("0.1", "xmr") is Quote.Ok)
        assertTrue(qx("0.5", "xmr") is Quote.Ok)
        assertTrue(qx("0.099999999999", "xmr") is Quote.TooLow)
        assertTrue(qx("0.500000000001", "xmr") is Quote.TooHigh)
    }

    @Test
    fun xmrRange_typedInFiat_theCardsEdgesQuoteTheExactBounds() {
        assertEquals(xmr / b(10), ok(qx("1500.03", "fiat")).amountAtomic)
        assertEquals(xmr / b(2), ok(qx("7500.17", "fiat")).amountAtomic)
        assertTrue(qx("1500.02", "fiat") is Quote.TooLow)
        assertTrue(qx("7500.18", "fiat") is Quote.TooHigh)
        assertEquals(atomicForFiat(b(300_000), cadRate), ok(qx("3000", "fiat")).amountAtomic)
    }

    @Test
    fun xmrRange_everyAmountTheQuotePasses_theTakeWouldPass() {
        for (t in listOf("1500.03", "1500.04", "2222.22", "7500.16", "7500.17")) {
            assertEquals(t, RangeCheck.OK, rangeAllows(OfferRange("xmr", xmr / b(10), xmr / b(2)), ok(qx(t, "fiat")).amountAtomic, cadRate))
        }
    }

    @Test
    fun xmrRange_rangeTextAndMax() {
        assertEquals("0.100000 XMR" to "0.500000 XMR", rangeText(xmrAd, 2))
        assertEquals("$50" to "$1,500", rangeText(sellAd, 2))
        for (unit in listOf("xmr", "fiat")) assertEquals(unit, xmr / b(2), ok(qx(maxText(xmrAd, unit, cadRate, 2), unit)).amountAtomic)
        assertEquals("1500.00", maxText(sellAd, "fiat", b(33_000), 2))
    }

    @Test
    fun theTradeRoomIsHandedTheLimitTheTakeRecords() {
        assertEquals(b(750_017), dealMaxFiat(xmrAd, cadRate))
        assertEquals(b(150_000), dealMaxFiat(sellAd, cadRate))
    }

    @Test
    fun xmrRange_withTheFeedDown_isPriceUnavailable() {
        assertEquals(Quote.PriceUnavailable, quote(xmrAd, null, "0.2", "xmr"))
    }

    // --- J-16 bands ---------------------------------------------------------------------------

    private fun at(bps: Int) = rateFor(b(33_000), bps)

    private val banded = sellAd.copy(
        minFiatCents = b(20_000), maxFiatCents = b(80_000), methodId = "PAYPAL", adjustBps = 200,
        tiers = listOf(QuoteTier(b(20_000), b(50_099), 100, null), QuoteTier(b(50_100), b(80_000), 0, null)),
    )

    @Test
    fun bands_eachAmountAtItsOwnBandsPrice_theBandIsTheRangeTheTradeRecords() {
        val low = ok(quote(banded, marketUsd, "300", "fiat"))
        assertEquals(at(300), low.rate)
        assertEquals(OfferRange("fiat", b(20_000), b(50_099)), low.range)
        assertEquals(b(50_099), dealMaxFiat(banded, low.rate, low.range))
        val high = ok(quote(banded, marketUsd, "600", "fiat"))
        assertEquals(at(200), high.rate)
        assertEquals(b(80_000), high.range.max)
        assertTrue(quote(banded, marketUsd, "150", "fiat") is Quote.TooLow)
        assertTrue(quote(banded, marketUsd, "900", "fiat") is Quote.TooHigh)
    }

    @Test
    fun bands_onTheSameAmounts_theBestForTheTakerWhoseRuleTheyMeet() {
        val same = banded.copy(adjustBps = 0, tiers = listOf(QuoteTier(b(20_000), b(80_000), 100, null), QuoteTier(b(20_000), b(80_000), -100, 10)))
        fun rateWith(viewerTrades: Int?, side: String = "sell") = (quote(same.copy(side = side, viewerTrades = viewerTrades), marketUsd, "300", "fiat") as? Quote.Ok)?.rate
        assertEquals(at(-100), rateWith(12))
        assertEquals(at(100), rateWith(3))
        assertEquals(at(100), rateWith(null))
        assertEquals(at(100), rateWith(12, "buy"))
    }

    @Test
    fun card_keepsOnlyTheBandsOfferedWithTheMethod_andThatMethodsChange() {
        val card = OfferCardDto(
            id = "o1",
            poster = TraderSummaryDto(tradeTag = "satoshi_ghost", stage = "graduated"),
            currency = "USD",
            currencies = listOf("USD", "CAD"),
            pricing = OfferPricingDto("market", 0),
            amountUnit = "fiat",
            minFiatCents = "5000",
            maxFiatCents = "150000",
            tiers = listOf(OfferTierDto("5000", "150000", 0, null, null), OfferTierDto("5000", "150000", -200, null, listOf("ZELLE"))),
            methods = listOf(CardMethodDto("ZELLE", 0), CardMethodDto("PAYPAL", 300)),
            viewerTrades = 4,
        )
        val viaPaypal = quoteOfferOf(card, "sell", "USD", "PAYPAL")!!
        assertEquals("PAYPAL", viaPaypal.methodId)
        assertEquals(300, viaPaypal.adjustBps)
        assertEquals(4, viaPaypal.viewerTrades)
        assertEquals("satoshi_ghost", viaPaypal.posterTag)
        assertEquals(listOf(0), viaPaypal.tiers.map { it.marginBps })
        assertEquals(listOf(0, -200), quoteOfferOf(card, "sell", "USD", "ZELLE")!!.tiers.map { it.marginBps })
        // An XMR range with the feed down still reads (price-unavailable, never "no longer listed").
        val xmrCard = card.copy(amountUnit = "xmr", minAtomic = "100000000000", maxAtomic = "500000000000", minFiatCents = null, maxFiatCents = null, tiers = emptyList())
        val o = quoteOfferOf(xmrCard, "sell", "USD", "ZELLE")!!
        assertEquals(xmr / b(10), o.minAtomic)
        assertNull(o.minFiatCents)
        // Its own range missing in its unit: not quotable (refused as the web's parseAmounts).
        refused("no range") { quoteOfferOf(card.copy(minFiatCents = null), "sell", "USD", "ZELLE") }
    }

    private fun refused(what: String, block: () -> Unit) {
        try {
            block()
            fail("$what was read")
        } catch (_: IllegalArgumentException) {
        }
    }

    private val goodCard = OfferCardDto(
        id = "o1", poster = TraderSummaryDto(tradeTag = "satoshi_ghost", stage = "graduated"), currency = "USD",
        pricing = OfferPricingDto("market", 0), amountUnit = "fiat", minFiatCents = "5000", maxFiatCents = "150000",
        tiers = listOf(OfferTierDto("5000", "150000", 0, null, null)),
        methods = listOf(CardMethodDto("ZELLE", 0), CardMethodDto("PAYPAL", 300)),
    )

    @Test
    fun card_missingOrUnknownFields_refuseTheOffer_neverADefault() {
        quoteOfferOf(goodCard, "sell", "USD", "ZELLE")
        // parsePricing: pricing, its mode and its margin are required, and only `market` is read.
        refused("no pricing") { quoteOfferOf(goodCard.copy(pricing = null), "sell", "USD", "ZELLE") }
        refused("no mode") { quoteOfferOf(goodCard.copy(pricing = OfferPricingDto(null, 0)), "sell", "USD", "ZELLE") }
        refused("no margin") { quoteOfferOf(goodCard.copy(pricing = OfferPricingDto("market", null)), "sell", "USD", "ZELLE") }
        refused("fixed") { quoteOfferOf(goodCard.copy(pricing = OfferPricingDto("fixed", 0)), "sell", "USD", "ZELLE") }
        // parseOfferMethod: every method's price change is required (even another method's).
        refused("no adjust") { quoteOfferOf(goodCard.copy(methods = listOf(CardMethodDto("ZELLE", null))), "sell", "USD", "ZELLE") }
        refused("no adjust elsewhere") {
            quoteOfferOf(goodCard.copy(methods = listOf(CardMethodDto("ZELLE", 0), CardMethodDto("PAYPAL", null))), "sell", "USD", "ZELLE")
        }
        // parseTier: one malformed band fails the whole offer, even a band of another method.
        for (bad in listOf(OfferTierDto("0", "100", 0), OfferTierDto("abc", "100", 0), OfferTierDto("200", "100", 0), OfferTierDto("100", "x", 0))) {
            refused(bad.toString()) { quoteOfferOf(goodCard.copy(tiers = goodCard.tiers + bad), "sell", "USD", "ZELLE") }
            refused("$bad elsewhere") {
                quoteOfferOf(goodCard.copy(tiers = goodCard.tiers + bad.copy(methodIds = listOf("PAYPAL"))), "sell", "USD", "ZELLE")
            }
        }
        // opensAt: only a stage, else refused (never read as open).
        refused("opensAt") { quoteOfferOf(goodCard.copy(opensAt = "tomorrow"), "sell", "USD", "ZELLE") }
        val opens = quoteOfferOf(goodCard.copy(opensAt = "building"), "sell", "USD", "ZELLE")
        assertEquals(Quote.OpensAt("building"), quote(opens, marketUsd, "100", "fiat"))
    }

    // --- PR #37 review: vectors that pin each rounding and boundary --------------------------

    @Test
    fun rateFor_roundsHalfUp_onANonExactMargin() {
        assertEquals(b(6), rateFor(b(5), 1_000)) // 5.5 -> 6 (floor or half-down would give 5)
        assertEquals(b(33_383), rateFor(b(33_333), 15)) // 33382.99995 -> 33383 (floor: 33382)
        assertEquals(b(5), rateFor(b(5), 999)) // 5.4995 -> 5
    }

    @Test
    fun atomicForFiat_floors() {
        assertEquals(b(333_333_333_333), atomicForFiat(b(1), b(3)))
        assertEquals(b(666_666_666_666), atomicForFiat(b(2), b(3)))
    }

    @Test
    fun usdFigures_roundHalfUp() {
        val cad = sellAd.copy(currency = "CAD", minFiatCents = b(1), maxFiatCents = b(1_000))
        val q = ok(quote(cad, MarketNow(b(3), 2, b(1)), "0.02", "fiat"))
        assertEquals(b(2), q.fiatCents)
        assertEquals(b(1), q.usdCents) // (2 * 1 + 1) / 3 = 1; without the half: 0
    }

    @Test
    fun minimumTradeSize_exactlyTheMinimumIsAllowed_oneUnderIsBelowMin() {
        val min = b(200_000_000_000)
        assertEquals(min, ok(quote(sellAd, marketUsd, "0.2", "xmr", min)).amountAtomic)
        assertEquals(Quote.BelowMin(b(33_000), min + BigInteger.ONE), quote(sellAd, marketUsd, "0.2", "xmr", min + BigInteger.ONE))
    }

    @Test
    fun bands_anAmountBetweenTwoBands_isTooHigh_neverTheBaseRate() {
        val gapped = sellAd.copy(tiers = listOf(QuoteTier(b(5_000), b(10_000), 0, null), QuoteTier(b(20_000), b(150_000), 0, null)))
        assertEquals(Quote.TooHigh(b(33_000)), quote(gapped, marketUsd, "150.00", "fiat"))
        assertEquals(b(10_000), ok(quote(gapped, marketUsd, "100.00", "fiat")).fiatCents)
    }

    @Test
    fun maxAmountText_isNeverAboveTheOffersMaximum() {
        val text = amountText(b(150_000), "xmr", b(33_000))
        val q = ok(quote(sellAd, marketUsd, text, "xmr"))
        assertTrue(q.fiatCents <= b(150_000))
    }
}
