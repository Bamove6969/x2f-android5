package com.x2f.demo

import com.x2f.demo.core.state.MarketNow
import com.x2f.demo.core.state.Quote
import com.x2f.demo.core.state.QuoteOffer
import com.x2f.demo.core.state.QuoteTier
import com.x2f.demo.core.state.UNIT_FIAT
import com.x2f.demo.core.state.UNIT_XMR
import com.x2f.demo.core.state.amountText
import com.x2f.demo.core.state.currencyExponent
import com.x2f.demo.core.state.currencySign
import com.x2f.demo.core.state.dealMaxFiat
import com.x2f.demo.core.state.feeFor
import com.x2f.demo.core.state.fiatWhole
import com.x2f.demo.core.state.formatMinor
import com.x2f.demo.core.state.formatXmr
import com.x2f.demo.core.state.formatXmrExact
import com.x2f.demo.core.state.maxText
import com.x2f.demo.core.state.minTradeXmr
import com.x2f.demo.core.state.parseAmount
import com.x2f.demo.core.state.quote
import com.x2f.demo.core.state.rangeText
import com.x2f.demo.core.state.rateOf
import com.x2f.demo.core.state.xmrText
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.boolean
import kotlinx.serialization.json.int
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import java.math.BigInteger

/**
 * Golden vectors from the web's own quoteModel.ts (`quote-golden.json`): a committed subset (110 of each
 * quote kind, every XMR-format vector, a third of the money vectors, the currency signs) of the 20,000 the
 * PR #37 review generated with `quote-golden.gen.ts.txt` (seed 1234567) against apps/web/src/screens/quote/
 * quoteModel.ts and packages/trade. Every figure and text must match the web's exactly.
 */
class LiveQuoteGoldenTest {

    private val golden: JsonObject = Json.parseToJsonElement(
        javaClass.classLoader!!.getResourceAsStream("quote-golden.json")!!.bufferedReader().readText(),
    ).jsonObject

    private fun JsonElement?.str(): String? = if (this == null || this is JsonNull) null else jsonPrimitive.content
    private fun JsonElement?.big(): BigInteger? = str()?.let(::BigInteger)
    private fun JsonElement?.intOrNull(): Int? = if (this == null || this is JsonNull) null else jsonPrimitive.int

    private fun offerOf(o: JsonObject): QuoteOffer = QuoteOffer(
        id = o["id"].str()!!,
        side = o["side"].str()!!,
        currency = o["currency"].str()!!,
        posterTag = "p",
        posterStage = "starter",
        pricingMode = "market",
        marginBps = o["marginBps"].intOrNull()!!,
        amountUnit = o["amountUnit"].str()!!,
        minAtomic = o["minAtomic"].big(),
        maxAtomic = o["maxAtomic"].big(),
        minFiatCents = o["minFiatCents"].big(),
        maxFiatCents = o["maxFiatCents"].big(),
        minTrades = o["minTrades"].intOrNull() ?: 0,
        methodId = o["methodId"].str()!!,
        adjustBps = o["adjustBps"].intOrNull()!!,
        tiers = o["tiers"]!!.jsonArray.map { t ->
            val tier = t.jsonObject
            QuoteTier(tier["min"].big()!!, tier["max"].big()!!, tier["marginBps"].intOrNull()!!, tier["minTrades"].intOrNull())
        },
        viewerTrades = o["viewerTrades"].intOrNull(),
    )

    private fun kindOf(q: Quote): String = when (q) {
        Quote.PriceUnavailable -> "price-unavailable"
        is Quote.OpensAt -> "opens-at"
        is Quote.Enter -> "enter"
        is Quote.TooLow -> "too-low"
        is Quote.BelowMin -> "below-min"
        is Quote.TooHigh -> "too-high"
        is Quote.Ok -> "ok"
    }

    @Test
    fun quotes_matchTheWebExactly() {
        val vectors = golden["quotes"]!!.jsonArray
        assertTrue(vectors.size >= 600)
        for (v in vectors) {
            val g = v.jsonObject
            val n = "vector ${g["n"].str()}"
            val offer = offerOf(g["offer"]!!.jsonObject)
            val m = g["market"]?.takeIf { it !is JsonNull }?.jsonObject
            val market = m?.let { MarketNow(it["centsPerXmr"].big()!!, it["exponent"].intOrNull()!!, it["usdCentsPerXmr"].big()) }
            val expo = g["expo"].intOrNull()!!
            val unit = g["unit"].str()!!
            val text = g["text"].str()!!
            assertEquals("$n parsed", g["parsed"].big(), parseAmount(text, unit, expo))
            val q = quote(offer, market, text, unit, g["minTradeAtomic"].big())
            val res = g["res"]!!.jsonObject
            assertEquals("$n kind", res["kind"].str(), kindOf(q))
            val rate = rateOf(q)
            assertEquals("$n rate", res["rate"].big(), rate)
            if (q is Quote.Ok) {
                assertEquals("$n amountAtomic", res["amountAtomic"].big(), q.amountAtomic)
                assertEquals("$n fiatCents", res["fiatCents"].big(), q.fiatCents)
                assertEquals("$n receiveAtomic", res["receiveAtomic"].big(), q.receiveAtomic)
                assertEquals("$n sellerFundsAtomic", res["sellerFundsAtomic"].big(), q.sellerFundsAtomic)
                assertEquals("$n usdCents", res["usdCents"].big(), q.usdCents)
                assertEquals("$n usdPerXmrCents", res["usdPerXmrCents"].big(), q.usdPerXmrCents)
                assertEquals("$n range", res["range"].str(), "${q.range.unit}:${q.range.min}:${q.range.max}")
            }
            if (q is Quote.BelowMin) assertEquals("$n minAtomic", res["minAtomic"].big(), q.minAtomic)
            val ex = res["ex"]!!.jsonObject
            if (rate != null) {
                assertEquals("$n maxFiat", ex["maxFiat"].str(), maxText(offer, UNIT_FIAT, rate, expo))
                assertEquals("$n maxXmr", ex["maxXmr"].str(), maxText(offer, UNIT_XMR, rate, expo))
                assertEquals("$n dealMax", ex["dealMax"].big(), dealMaxFiat(offer, rate))
                if (q is Quote.Ok) assertEquals("$n dealMaxBand", ex["dealMaxBand"].big(), dealMaxFiat(offer, rate, q.range))
            }
            val (lo, hi) = rangeText(offer, expo)
            assertEquals("$n rangeMin", ex["rangeMin"].str(), lo)
            assertEquals("$n rangeMax", ex["rangeMax"].str(), hi)
        }
    }

    @Test
    fun xmrFormats_andTheFee_matchTheWebExactly() {
        for (v in golden["fmt"]!!.jsonArray) {
            val g = v.jsonObject
            val a = g["a"].big()!!
            assertEquals("$a x6", g["x6"].str(), formatXmr(a))
            assertEquals("$a x0", g["x0"].str(), formatXmr(a, 0))
            assertEquals("$a x12", g["x12"].str(), formatXmr(a, 12))
            assertEquals("$a x3", g["x3"].str(), formatXmr(a, 3))
            assertEquals("$a exact", g["exact"].str(), formatXmrExact(a))
            assertEquals("$a xt", g["xt"].str(), xmrText(a))
            g["fee"]?.let { assertEquals("$a fee", it.big(), feeFor(a)) }
            g["minTrade"]?.let { assertEquals("$a minTrade", it.str(), minTradeXmr(a)) }
        }
    }

    @Test
    fun moneyText_matchesTheWebExactly() {
        for (v in golden["money"]!!.jsonArray) {
            val g = v.jsonObject
            val m = g["m"].big()!!
            val c = g["c"].str()!!
            val e = g["e"].intOrNull()!!
            val at = "$m $c/$e"
            assertEquals("$at formatMinor", g["fm"].str(), runCatching { formatMinor(m, c, e) }.getOrDefault("throw"))
            assertEquals("$at fiatWhole", g["fw"].str(), runCatching { fiatWhole(m, c, e) }.getOrDefault("throw"))
            assertEquals("$at amountText fiat", g["at"].str(), amountText(m, UNIT_FIAT, BigInteger.valueOf(12_345), e))
            assertEquals("$at amountText xmr", g["ax"].str(), amountText(m, UNIT_XMR, BigInteger.valueOf(98_765), e))
        }
    }

    @Test
    fun currencySigns_andTheBoardsExponents_matchTheWeb() {
        for (v in golden["signs"]!!.jsonArray) {
            val g = v.jsonObject
            val c = g["c"].str()!!
            assertEquals("$c sign", g["sign"].str(), currencySign(c))
            // The exponent is checked for the board's currencies; a quote always uses the feed's own
            // exponent while the price is up (quoteExponent), so the fallback table matters only feed-down.
            if (g["checkExp"]!!.jsonPrimitive.boolean) assertEquals("$c exponent", g["exp"].intOrNull(), currencyExponent(c))
        }
    }
}
