package com.x2f.demo.core.state

import com.x2f.demo.core.network.OfferCardDto
import java.math.BigInteger
import java.util.Currency
import java.util.Locale

/*
 * The live quote's model, 1:1 with the web (read-only reference, X2F origin/main):
 *
 *  - packages/trade/src/money.ts: rateFor, offerRate, fiatCents ([fiatCentsOf]), atomicForFiat, escrowPlan
 *    (packages/core/src/fees.ts feeFor), formatXmr, formatXmrExact;
 *  - packages/trade/src/offerRange.ts: rangeAllows, tradeFiatLimits ([tradeMaxFiatCents]);
 *  - apps/web/src/screens/quote/quoteModel.ts: QuoteOffer, MarketNow, Quote, parseAmount, quote (with the
 *    J-16 bands, `inTier`), okQuote, currencyExponent, quoteExponent, formatMinor, fiatWhole, currencySign,
 *    amountText, quoteRange, rangeText, maxText, dealMaxFiat, minTradeXmr, STAGE_NAMES;
 *  - apps/web/src/screens/quote/api.ts `quoteOffer` (the card as the quote reads it).
 *
 * Every money figure is a [BigInteger]: XMR in atomic units (10^12 per XMR), fiat in the currency's
 * minor units. Never a Double, never a Long that could overflow. Nothing here does I/O.
 */

private val BPS = BigInteger.valueOf(10_000)
private val TWO = BigInteger.valueOf(2)

/** The largest margin either way: ±50% (money.ts MAX_MARGIN_BPS). */
const val MAX_MARGIN_BPS = 5_000

/** X2F's fee: 1% of the amount, floored (packages/core fees.ts `feeFor`). */
fun feeFor(amountAtomic: BigInteger): BigInteger {
    require(amountAtomic.signum() >= 0) { "amountAtomic must not be negative" }
    return amountAtomic * BigInteger.valueOf(100) / BPS
}

private fun divHalfUp(n: BigInteger, d: BigInteger): BigInteger = (n * TWO + d) / (d * TWO)

/** The market price moved by [marginBps] (money.ts `rateFor`), rounded half up. Throws on a bad margin or price. */
fun rateFor(marketCentsPerXmr: BigInteger, marginBps: Int): BigInteger {
    require(marketCentsPerXmr.signum() > 0) { "price must be positive" }
    require(kotlin.math.abs(marginBps) <= MAX_MARGIN_BPS) { "bad margin" }
    val rate = divHalfUp(marketCentsPerXmr * (BPS + BigInteger.valueOf(marginBps.toLong())), BPS)
    require(rate.signum() > 0) { "price must be positive" }
    return rate
}

/** XMR (atomic) that [cents] buys at [centsPerXmr], floored (money.ts `atomicForFiat`). */
fun atomicForFiat(cents: BigInteger, centsPerXmr: BigInteger): BigInteger {
    require(centsPerXmr.signum() > 0) { "price must be positive" }
    require(cents.signum() >= 0) { "amount must not be negative" }
    return cents * ATOMIC_PER_XMR / centsPerXmr
}

/**
 * The offer's rate (money.ts `offerRate`): the market moved by the margin; null without a market price
 * now (there is no fixed price, owner Q1). Any pricing mode other than `market` is refused.
 */
fun offerRate(pricingMode: String, marginBps: Int, market: MarketNow?): BigInteger? {
    require(pricingMode == "market") { "unknown pricing mode" }
    if (market == null) return null
    return rateFor(market.centsPerXmr, marginBps)
}

/** What the seller funds (money.ts `escrowPlan`, no lien or owed fee): a seller-poster also funds the 1% fee. */
fun sellerFundsAtomic(amountAtomic: BigInteger, poster: String): BigInteger {
    require(amountAtomic.signum() > 0) { "amount must be positive" }
    return when (poster) {
        "seller" -> amountAtomic + feeFor(amountAtomic)
        "buyer" -> amountAtomic
        else -> throw IllegalArgumentException("unknown poster")
    }
}

/** offerRange.ts `rangeAllows`. */
enum class RangeCheck { OK, TOO_LOW, TOO_HIGH }

fun rangeAllows(r: OfferRange, amountAtomic: BigInteger, centsPerXmr: BigInteger): RangeCheck {
    if (amountAtomic.signum() <= 0) return RangeCheck.TOO_LOW
    val total = fiatCentsOf(amountAtomic, centsPerXmr)
    if (total.signum() == 0) return RangeCheck.TOO_LOW
    val v = if (r.unit == OfferRange.UNIT_XMR) amountAtomic else total
    if (v < r.min) return RangeCheck.TOO_LOW
    if (v > r.max) return RangeCheck.TOO_HIGH
    return RangeCheck.OK
}

private const val XMR_DECIMALS = 12

/** XMR with [decimals] places, truncated, never rounded up (money.ts `formatXmr`). */
fun formatXmr(atomic: BigInteger, decimals: Int = 6): String {
    require(decimals in 0..XMR_DECIMALS) { "bad decimals" }
    val sign = if (atomic.signum() < 0) "-" else ""
    val abs = atomic.abs()
    val whole = abs / ATOMIC_PER_XMR
    val frac = (abs % ATOMIC_PER_XMR).toString().padStart(XMR_DECIMALS, '0').take(decimals)
    return if (decimals == 0) "$sign$whole" else "$sign$whole.$frac"
}

/** XMR exact to the atomic unit: at least 6 places, more only when they are not zero (money.ts `formatXmrExact`). */
fun formatXmrExact(atomic: BigInteger): String {
    val full = formatXmr(atomic, XMR_DECIMALS).trimEnd('0')
    val places = full.length - full.indexOf('.') - 1
    return if (places >= 6) full else formatXmr(atomic, 6)
}

/** quoteModel.ts `xmrText`: what is sent, exactly. */
fun xmrText(atomic: BigInteger): String = formatXmrExact(atomic)

/** quoteModel.ts `minTradeXmr` (money.ts `minTradeXmrText`): "0.004 XMR", no trailing zeros. */
fun minTradeXmr(atomic: BigInteger): String {
    val t = formatXmr(atomic, XMR_DECIMALS).trimEnd('0').trimEnd('.')
    return "$t XMR"
}

/** A viewer's starter-limits stage names (quoteModel.ts STAGE_NAMES). */
val STAGE_NAMES: Map<String, String> = mapOf("starter" to "Starter", "building" to "Building", "graduated" to "Graduated")

/** One band as the quote reads it (J-16): both ends included, in the offer unit's minor units. */
data class QuoteTier(val min: BigInteger, val max: BigInteger, val marginBps: Int, val minTrades: Int?)

/** quoteModel.ts `QuoteOffer`: the card's public fields plus the side, currency and method it was listed under. */
data class QuoteOffer(
    val id: String,
    /** `sell` | `buy`: the ad's side. */
    val side: String,
    val currency: String,
    val posterTag: String,
    val posterStage: String,
    val pricingMode: String,
    val marginBps: Int,
    /** `xmr` | `fiat`: the poster's unit; its pair below is exact. */
    val amountUnit: String,
    val minAtomic: BigInteger?,
    val maxAtomic: BigInteger?,
    val minFiatCents: BigInteger?,
    val maxFiatCents: BigInteger?,
    val minTrades: Int,
    /** `building` | `graduated` when the viewer's stage is below the offer's minimum; else null. */
    val opensAt: String? = null,
    val methodId: String,
    val adjustBps: Int,
    val tiers: List<QuoteTier>,
    val viewerTrades: Int?,
)

/** `GET /v1/price`: the market price in minor units, the currency's ISO 4217 exponent, and the same XMR in US cents. */
data class MarketNow(
    val centsPerXmr: BigInteger,
    val exponent: Int,
    val usdCentsPerXmr: BigInteger?,
    /** The feed's ISO time (the bands card's "updated HH:MM UTC"); null when not known. */
    val at: String? = null,
)

/** quoteModel.ts `Quote`. Every variant past [PriceUnavailable] and [OpensAt] carries the rate it priced at. */
sealed interface Quote {
    data object PriceUnavailable : Quote
    data class OpensAt(val stage: String) : Quote
    data class Enter(val rate: BigInteger) : Quote
    data class TooLow(val rate: BigInteger) : Quote
    data class BelowMin(val rate: BigInteger, val minAtomic: BigInteger) : Quote
    data class TooHigh(val rate: BigInteger) : Quote
    data class Ok(
        val rate: BigInteger,
        val amountAtomic: BigInteger,
        val fiatCents: BigInteger,
        val receiveAtomic: BigInteger,
        val sellerFundsAtomic: BigInteger,
        val usdCents: BigInteger?,
        val usdPerXmrCents: BigInteger?,
        val range: OfferRange,
        /**
         * The index in [QuoteOffer.tiers] of the band `inTier` locked this quote in, or null for an offer
         * without bands. Bands may overlap (flexOffer.ts checkBands), so the bands card marks this one rather
         * than the first band whose range holds the amount.
         */
        val tierIndex: Int? = null,
    ) : Quote
}

/** The rate a quote priced at, or null (quoteModel.ts `rateOf`). */
fun rateOf(q: Quote): BigInteger? = when (q) {
    is Quote.Enter -> q.rate
    is Quote.TooLow -> q.rate
    is Quote.BelowMin -> q.rate
    is Quote.TooHigh -> q.rate
    is Quote.Ok -> q.rate
    Quote.PriceUnavailable, is Quote.OpensAt -> null
}

/** The currency's minor-unit places (ISO 4217); 2 for a code the platform does not know or that has none. */
fun currencyExponent(currency: String): Int {
    val digits = runCatching { Currency.getInstance(currency).defaultFractionDigits }.getOrDefault(-1)
    return if (digits < 0) 2 else digits
}

/** The exponent every fiat figure of this quote uses: the feed's when it is up, else the currency's own. */
fun quoteExponent(offer: QuoteOffer, market: MarketNow?): Int = market?.exponent ?: currencyExponent(offer.currency)

private val AMOUNT = Regex("^(\\d{0,15})(?:\\.(\\d*))?$")

/**
 * What was typed, in the currency's minor units ([exponent] places) or atomic units (XMR); null unless a
 * plain non-negative decimal with at most that many places. Commas and whitespace are ignored.
 */
fun parseAmount(text: String, unit: String, exponent: Int = 2): BigInteger? {
    val t = text.replace(Regex("[,\\s]"), "")
    val m = AMOUNT.matchEntire(t) ?: return null
    val whole = m.groupValues[1]
    val frac = m.groups[2]?.value ?: ""
    if (whole.isEmpty() && frac.isEmpty()) return null
    val places = if (unit == UNIT_XMR) XMR_DECIMALS else exponent
    if (frac.length > places) return null
    val w = if (whole.isEmpty()) BigInteger.ZERO else BigInteger(whole)
    val f = frac.padEnd(places, '0').ifEmpty { "0" }
    return w * BigInteger.TEN.pow(places) + BigInteger(f)
}

const val UNIT_FIAT = "fiat"
const val UNIT_XMR = "xmr"

/** The poster's own range, exact (quoteModel.ts `quoteRange`). */
fun quoteRange(o: QuoteOffer): OfferRange =
    if (o.amountUnit == OfferRange.UNIT_XMR) OfferRange(OfferRange.UNIT_XMR, o.minAtomic!!, o.maxAtomic!!)
    else OfferRange(OfferRange.UNIT_FIAT, o.minFiatCents!!, o.maxFiatCents!!)

/**
 * The quote for what was typed (quoteModel.ts `quote`). [minTradeAtomic] is the site's minimum trade size
 * (`GET /v1/site`): an amount under it is [Quote.BelowMin] whatever the offer's own range says.
 */
fun quote(offer: QuoteOffer, market: MarketNow?, text: String, unit: String, minTradeAtomic: BigInteger? = null): Quote {
    val q = quoteInRange(offer, market, text, unit)
    val min = minTradeAtomic ?: return q
    if (q is Quote.Ok && q.amountAtomic < min) return Quote.BelowMin(q.rate, min)
    if (q is Quote.TooLow) {
        val typed = parseAmount(text, unit, quoteExponent(offer, market))
        if (typed != null && (if (unit == UNIT_XMR) typed else atomicForFiat(typed, q.rate)) < min) return Quote.BelowMin(q.rate, min)
    }
    return q
}

private fun quoteInRange(offer: QuoteOffer, market: MarketNow?, text: String, unit: String): Quote {
    offer.opensAt?.let { return Quote.OpensAt(it) }
    val rate = offerRate(offer.pricingMode, offer.marginBps, market) ?: return Quote.PriceUnavailable
    val typed = parseAmount(text, unit, quoteExponent(offer, market))
    if (typed == null || typed.signum() == 0) return Quote.Enter(rate)
    if (offer.tiers.isNotEmpty() && market != null) {
        inTier(offer, market.centsPerXmr, typed, unit)?.let { return okQuote(offer, market, it.rate, it.amountAtomic, it.range, it.index) }
    }
    val range = quoteRange(offer)
    val amountAtomic = snapToBound(if (unit == UNIT_FIAT) atomicForFiat(typed, rate) else typed, typed, unit, range, rate)
    if (amountAtomic.signum() == 0) return Quote.TooLow(rate)
    when (rangeAllows(range, amountAtomic, rate)) {
        RangeCheck.TOO_LOW -> return Quote.TooLow(rate)
        RangeCheck.TOO_HIGH -> return Quote.TooHigh(rate)
        RangeCheck.OK -> Unit
    }
    // J-16: inside the bands' envelope but in no band at its own price: the take would refuse it.
    if (offer.tiers.isNotEmpty()) return Quote.TooHigh(rate)
    return okQuote(offer, market, rate, amountAtomic, range)
}

/** Fiat typed on an XMR range whose bound's own fiat total is the figure typed: the bound itself (review M1). */
private fun snapToBound(amount: BigInteger, typed: BigInteger, unit: String, range: OfferRange, rate: BigInteger): BigInteger {
    if (unit != UNIT_FIAT || range.unit != OfferRange.UNIT_XMR) return amount
    if (amount < range.min && fiatCentsOf(range.min, rate) == typed) return range.min
    if (amount > range.max && fiatCentsOf(range.max, rate) == typed) return range.max
    return amount
}

private class Banded(val index: Int, val tier: QuoteTier, val rate: BigInteger, val amountAtomic: BigInteger, val range: OfferRange)

/**
 * The band a typed amount trades in (quoteModel.ts `inTier`, as the take's pickTier): of the bands holding
 * it at their own price, those whose rule the viewer meets (all when none), the best for the taker: a sell
 * ad's lowest margin, a buy ad's highest, the first on a tie.
 */
private fun inTier(offer: QuoteOffer, marketCentsPerXmr: BigInteger, typed: BigInteger, unit: String): Banded? {
    val holding = mutableListOf<Banded>()
    for ((index, tier) in offer.tiers.withIndex()) {
        val rate = runCatching { rateFor(marketCentsPerXmr, tier.marginBps + offer.adjustBps) }.getOrNull() ?: continue
        val range = runCatching { OfferRange(offer.amountUnit, tier.min, tier.max) }.getOrNull() ?: continue
        val amountAtomic = snapToBound(if (unit == UNIT_FIAT) atomicForFiat(typed, rate) else typed, typed, unit, range, rate)
        if (amountAtomic.signum() > 0 && rangeAllows(range, amountAtomic, rate) == RangeCheck.OK) holding += Banded(index, tier, rate, amountAtomic, range)
    }
    if (holding.isEmpty()) return null
    val done = offer.viewerTrades ?: 0
    val open = holding.filter { (it.tier.minTrades ?: 0) <= done }
    val pool = open.ifEmpty { holding }
    var best = pool[0]
    for (h in pool) {
        if (if (offer.side == "buy") h.tier.marginBps > best.tier.marginBps else h.tier.marginBps < best.tier.marginBps) best = h
    }
    return best
}

private fun okQuote(offer: QuoteOffer, market: MarketNow?, rate: BigInteger, amountAtomic: BigInteger, range: OfferRange, tierIndex: Int? = null): Quote.Ok {
    val total = fiatCentsOf(amountAtomic, rate)
    val usd = market?.usdCentsPerXmr
    val toUsd: ((BigInteger) -> BigInteger)? = if (offer.currency != "USD" && usd != null) {
        { cents -> (cents * usd + market.centsPerXmr / TWO) / market.centsPerXmr }
    } else {
        null
    }
    return Quote.Ok(
        rate = rate,
        amountAtomic = amountAtomic,
        fiatCents = total,
        receiveAtomic = amountAtomic,
        sellerFundsAtomic = sellerFundsAtomic(amountAtomic, posterRoleOf(offer.side) ?: throw IllegalArgumentException("unknown side")),
        usdCents = toUsd?.invoke(total),
        usdPerXmrCents = toUsd?.invoke(rate),
        range = range,
        tierIndex = tierIndex,
    )
}

/** The currency's sign as the web's en-US Intl writes it ("$", "CA$", "€", "¥"), or null for a bare code. */
private fun currencySymbolOf(currency: String): String? {
    val c = runCatching { Currency.getInstance(currency) }.getOrNull() ?: return null
    val s = c.getSymbol(Locale.US)
    return if (s == currency) null else s
}

private fun groupThousands(whole: BigInteger): String {
    val digits = whole.abs().toString()
    val sb = StringBuilder()
    digits.forEachIndexed { i, ch ->
        if (i > 0 && (digits.length - i) % 3 == 0) sb.append(',')
        sb.append(ch)
    }
    return (if (whole.signum() < 0) "-" else "") + sb
}

/**
 * Minor units as money with [exponent] decimals (quoteModel.ts `formatMinor`): 41250 USD → "$412.50", 41250
 * JPY (0) → "¥41,250", 1234 KWD (3) → "KWD 1.234" (a no-break space after a bare code, as Intl). Exact.
 */
fun formatMinor(minor: BigInteger, currency: String, exponent: Int): String {
    val unit = BigInteger.TEN.pow(exponent)
    val whole = minor / unit
    val frac = (minor % unit).abs().toString().padStart(exponent, '0')
    val number = groupThousands(whole) + if (exponent > 0) ".$frac" else ""
    val sym = currencySymbolOf(currency)
    return if (sym != null) "$sym$number" else "$currency $number"
}

/** Money with no fraction shown when it is zero (quoteModel.ts `fiatWhole`): "$50 to $1,500". */
fun fiatWhole(minor: BigInteger, currency: String, exponent: Int = 2): String {
    val s = formatMinor(minor, currency, exponent)
    if (exponent == 0 || minor.mod(BigInteger.TEN.pow(exponent)).signum() != 0) return s
    return s.removeSuffix("." + "0".repeat(exponent))
}

/** The currency's sign for the amount box (quoteModel.ts `currencySign`): "$", "¥", or the code. */
fun currencySign(currency: String): String = currencySymbolOf(currency) ?: currency

/** What Max puts in the box (quoteModel.ts `amountText`): minor units as a plain decimal, or the XMR they buy. */
fun amountText(fiatMinorMax: BigInteger, unit: String, rate: BigInteger, exponent: Int = 2): String {
    if (unit == UNIT_FIAT) {
        val u = BigInteger.TEN.pow(exponent)
        return if (exponent == 0) "$fiatMinorMax" else "${fiatMinorMax / u}.${(fiatMinorMax % u).toString().padStart(exponent, '0')}"
    }
    return formatXmr(atomicForFiat(fiatMinorMax, rate))
}

/** The range as the help line says it, in the poster's unit (quoteModel.ts `rangeText`). */
fun rangeText(o: QuoteOffer, exponent: Int): Pair<String, String> {
    val r = quoteRange(o)
    if (r.unit == OfferRange.UNIT_XMR) return "${xmrText(r.min)} XMR" to "${xmrText(r.max)} XMR"
    return fiatWhole(r.min, o.currency, exponent) to fiatWhole(r.max, o.currency, exponent)
}

/** What Max puts in the box in [unit] (quoteModel.ts `maxText`): the offer's maximum or just under it. */
fun maxText(o: QuoteOffer, unit: String, rate: BigInteger, exponent: Int): String {
    val r = quoteRange(o)
    if (r.unit == OfferRange.UNIT_FIAT) return amountText(r.max, unit, rate, exponent)
    return if (unit == UNIT_XMR) xmrText(r.max) else amountText(fiatCentsOf(r.max, rate), UNIT_FIAT, rate, exponent)
}

/** The fiat maximum the trade records at [rate] (quoteModel.ts `dealMaxFiat`, offerRange.ts tradeFiatLimits). */
fun dealMaxFiat(o: QuoteOffer, rate: BigInteger, range: OfferRange = quoteRange(o)): BigInteger = tradeMaxFiatCents(range, rate)

/**
 * The browse card as the quote reads it (web quote/api.ts `quoteOffer` over browse/api.ts `parseOffers`):
 * the side, currency and method it was listed under, that method's price change, and only the bands
 * offered with that method. A card the web's parsers refuse is refused here too, never read with a
 * default: its own range missing in its unit, pricing missing or not `market` (parsePricing), the
 * method's price change missing (parseOfferMethod), any malformed band (parseTier: the whole offer
 * fails, not the band), or an `opensAt` that is not a stage. Throws IllegalArgumentException (the
 * quote then reads as not loaded, as the web's ApiShapeError).
 */
fun quoteOfferOf(card: OfferCardDto, side: String, currency: String, methodId: String): QuoteOffer {
    fun big(s: String?): BigInteger? = s?.takeIf { FIGURE.matches(it) }?.let(::BigInteger)
    fun refuse(at: String): Nothing = throw IllegalArgumentException("offer.$at")
    val unit = card.amountUnit
    if (unit != OfferRange.UNIT_XMR && unit != OfferRange.UNIT_FIAT) refuse("amountUnit")
    val minA = big(card.minAtomic)
    val maxA = big(card.maxAtomic)
    val minF = big(card.minFiatCents)
    val maxF = big(card.maxFiatCents)
    val (lo, hi) = if (unit == OfferRange.UNIT_XMR) minA to maxA else minF to maxF
    if (lo == null || hi == null || lo.signum() <= 0 || hi < lo) refuse("amountUnit")
    val pricing = card.pricing ?: refuse("pricing")
    if (pricing.mode != "market") refuse("pricing.mode")
    val marginBps = pricing.marginBps ?: refuse("pricing.marginBps")
    val methods = card.methods.map { m -> m.methodId to (m.adjustBps ?: refuse("methods.adjustBps")) }
    val tiers = card.tiers.map { t ->
        val min = big(t.min) ?: refuse("tiers.min")
        val max = big(t.max) ?: refuse("tiers.max")
        if (min.signum() <= 0 || max < min) refuse("tiers.max")
        t to QuoteTier(min, max, t.marginBps, t.minTrades)
    }
    val opensAt = card.opensAt?.let { if (it == "building" || it == "graduated") it else refuse("opensAt") }
    return QuoteOffer(
        id = card.id,
        side = side,
        currency = currency,
        posterTag = card.poster.tradeTag,
        posterStage = card.poster.stage,
        pricingMode = "market",
        marginBps = marginBps,
        amountUnit = unit,
        minAtomic = minA,
        maxAtomic = maxA,
        minFiatCents = minF,
        maxFiatCents = maxF,
        minTrades = card.minTrades ?: 0,
        opensAt = opensAt,
        methodId = methodId,
        adjustBps = methods.firstOrNull { it.first == methodId }?.second ?: 0,
        tiers = tiers.filter { (t, _) -> t.methodIds == null || methodId in t.methodIds }.map { it.second },
        viewerTrades = card.viewerTrades,
    )
}

private val FIGURE = Regex("^\\d{1,30}$")
