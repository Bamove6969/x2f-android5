package com.x2f.demo

import com.x2f.demo.core.state.Band
import com.x2f.demo.core.state.BandAt
import com.x2f.demo.core.state.Clip
import com.x2f.demo.core.state.MarketNow
import com.x2f.demo.core.state.QuoteBandsCopy
import com.x2f.demo.core.state.QuoteOffer
import com.x2f.demo.core.state.bandAt
import com.x2f.demo.core.state.clipLines
import com.x2f.demo.core.state.marginParts
import com.x2f.demo.core.state.quote
import com.x2f.demo.core.state.quoteBandsOf
import com.x2f.demo.core.state.utcTime
import com.x2f.demo.core.state.xmrBound
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.math.BigInteger

/** apps/web/src/screens/quote/QuoteBands.tsx over browse/bands.ts, offerAmounts.ts and ui/margin.ts. */
class QuoteBandsTest {
    private fun b(v: Long) = BigInteger.valueOf(v)

    private val offer = QuoteOffer(
        id = "offer-1", side = "sell", currency = "USD", posterTag = "satoshi_ghost", posterStage = "graduated",
        pricingMode = "market", marginBps = 40, amountUnit = "fiat", minAtomic = null, maxAtomic = null,
        minFiatCents = b(5_000), maxFiatCents = b(150_000), minTrades = 3, methodId = "ZELLE", adjustBps = 0,
        tiers = emptyList(), viewerTrades = null,
    )
    private val market = MarketNow(b(33_000), 2, b(33_000), "2026-12-01T14:05:09.000Z")

    @Test
    fun withMarkup_theBandAtItsOwnPrice_theMarkup_andTheXmrRangeConverted() {
        val q = quote(offer, market, "412.50", "fiat")
        val v = quoteBandsOf(offer, q, market, withMarkup = true)
        val r = v.rows.single()
        assertEquals("Band 1", r.label)
        assertTrue(r.here)
        assertEquals("$331.32", r.rate)
        assertEquals("$50 – $1,500", r.range)
        assertEquals("USD", r.rangeUnit)
        assertEquals("0.4%" to "above market", r.margin)
        assertEquals("≈ 0.150912 – 4.527345" to "XMR", r.other)
        assertEquals("3+ completed trades", r.minTrades)
        assertTrue(v.clips.isEmpty())
        assertNull("the freshness line is the Without view's", v.updated)
    }

    @Test
    fun tiers_eachBandAtThePriceTheQuoteLocks_withTheMethodsAdjust() {
        // Review of #45 (M): a banded offer shows its tiers, lowest first, at tier.marginBps + adjustBps.
        val banded = offer.copy(
            marginBps = 999, adjustBps = 25, minTrades = 0,
            tiers = listOf(
                com.x2f.demo.core.state.QuoteTier(b(50_001), b(150_000), 100, 5),
                com.x2f.demo.core.state.QuoteTier(b(5_000), b(50_000), 50, null),
            ),
        )
        assertEquals(
            listOf(Band("fiat", b(5_000), b(50_000), 75, 0), Band("fiat", b(50_001), b(150_000), 125, 5)),
            com.x2f.demo.core.state.offerBands(banded),
        )
        for ((text, index) in listOf("412.50" to 0, "900" to 1)) {
            val q = quote(banded, market, text, "fiat") as com.x2f.demo.core.state.Quote.Ok
            val v = quoteBandsOf(banded, q, market, withMarkup = true)
            assertEquals(2, v.rows.size)
            assertTrue(text, v.rows[index].here)
            assertFalse(text, v.rows[1 - index].here)
            // The card's rate for the band holding the amount is the rate the quote locks.
            assertEquals(text, com.x2f.demo.core.state.formatMinor(q.rate, "USD", 2), v.rows[index].rate)
        }
        assertEquals("5+ completed trades", quoteBandsOf(banded, null, market, true).rows[1].minTrades)
        // No tiers: the offer's own range at its own price, as the quote prices it (no adjust there).
        val plain = offer.copy(adjustBps = 25)
        assertEquals(listOf(Band("fiat", b(5_000), b(150_000), 40, 3)), com.x2f.demo.core.state.offerBands(plain))
        val q = quote(plain, market, "412.50", "fiat") as com.x2f.demo.core.state.Quote.Ok
        assertEquals(com.x2f.demo.core.state.formatMinor(q.rate, "USD", 2), quoteBandsOf(plain, q, market, true).rows.single().rate)
    }

    @Test
    fun without_theMarketRate_andTheFreshnessLine() {
        val v = quoteBandsOf(offer.copy(minTrades = 0), null, market, withMarkup = false)
        val r = v.rows.single()
        assertFalse(r.here)
        assertEquals("$330.00", r.rate)
        assertNull(r.margin)
        assertEquals("≈ 0.151516 – 4.545454" to "XMR", r.other)
        assertNull(r.minTrades)
        assertEquals("14:05", v.updated)
        assertEquals("Market rate · updated 14:05 UTC", QuoteBandsCopy.updated(v.updated!!))
    }

    @Test
    fun anXmrBand_showsItsXmr_andTheFiatConverted_andNoPriceWithoutAFeed() {
        val x = offer.copy(amountUnit = "xmr", minAtomic = b(1_000_000_000_000), maxAtomic = b(5_000_000_000_000), minFiatCents = null, maxFiatCents = null)
        val r = quoteBandsOf(x, null, market, withMarkup = false).rows.single()
        assertEquals("1.000000 – 5.000000", r.range)
        assertEquals("XMR", r.rangeUnit)
        assertEquals("≈ $330 – $1,650" to "USD", r.other)
        val down = quoteBandsOf(x, null, null, withMarkup = true).rows.single()
        assertNull(down.rate)
        assertNull(down.other)
        // An XMR band holds the quote's XMR amount, never its fiat total.
        assertTrue(quoteBandsOf(x, quote(x, market, "2", "xmr"), market, true).rows.single().here)
        assertFalse(quoteBandsOf(x, quote(x, market, "9", "xmr"), market, true).rows.single().here)
    }

    @Test
    fun margin_wordsAsUiMarginTs() {
        assertEquals(null to "at market", marginParts(0))
        assertEquals("0.03%" to "above market", marginParts(3))
        assertEquals("12.25%" to "above market", marginParts(1225))
        assertEquals("0.5%" to "below market", marginParts(-50))
        assertEquals("50%" to "above market", marginParts(5000))
    }

    @Test
    fun xmrBound_roundsTheMinimumUpAndTheMaximumDown_grouped() {
        assertEquals("0.000001", xmrBound(b(1), up = true))
        assertEquals("0.000000", xmrBound(b(999_999), up = false))
        assertEquals("1,000.000000", xmrBound(BigInteger.TEN.pow(15), up = false))
    }

    @Test
    fun bandAt_andClipLines_aroundTheBandHoldingTheAmount() {
        val bands = listOf(Band("fiat", b(10), b(20), 0, 0), Band("fiat", b(30), b(40), 0, 0))
        assertEquals(BandAt.Below, bandAt(bands, b(5)))
        assertEquals(BandAt.Between, bandAt(bands, b(25)))
        assertEquals(BandAt.Above, bandAt(bands, b(50)))
        assertEquals(BandAt.In(0), bandAt(bands, b(20)))
        assertEquals(BandAt.In(1), bandAt(bands, b(30)))
        val three = listOf(
            Band("fiat", b(5_000), b(50_000), 0, 0),
            Band("fiat", b(50_001), b(100_000), -100, 0),
            Band("fiat", b(100_001), b(150_000), -200, 0),
        )
        val clips = clipLines(three, BandAt.In(1), "USD", b(33_000), 2)
        assertEquals(listOf(Clip(true, "$1,000", "$323.40"), Clip(false, "$500.01", "$330.00")), clips)
        assertEquals("Above $1,000 the rate changes to $323.40.", QuoteBandsCopy.clip(clips[0]))
        assertTrue(clipLines(three, BandAt.Between, "USD", b(33_000), 2).isEmpty())
        assertTrue("no rate, no clip", clipLines(three, BandAt.In(1), "USD", null, 2).isEmpty())
    }

    @Test
    fun utcTime_readsAnIsoInstantInUtc() {
        assertEquals("12:05", utcTime("2026-12-01T14:05:00+02:00"))
        assertNull(utcTime("yesterday"))
        assertNull(utcTime(null))
    }
}
