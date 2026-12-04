package com.x2f.demo.core.state

import java.math.BigInteger
import java.time.OffsetDateTime
import java.time.ZoneOffset

/*
 * "This offer's bands" on the quote, 1:1 with apps/web/src/screens/quote/QuoteBands.tsx over
 * apps/web/src/screens/browse/bands.ts (offerBands, bandAt, bandRange, bandRate, bandOther, clipLines),
 * browse/offerAmounts.ts (xmrBound, xmrRangeText, APPROX), packages/trade offerRange.ts (rangeInBoth,
 * displayRate) and ui/margin.ts (marginParts). Pure; every figure a BigInteger.
 *
 * The bands are the offer's J-16 tiers (lowest first), each at the price the quote locks in it
 * (`tier.marginBps + adjustBps`, as LiveQuoteModel.kt `inTier`); an offer with no tiers shows one band, its
 * own range at its own price (`marginBps`, as `quoteInRange`). Review of #45 (M): the card had shown one band
 * at `marginBps` even for a banded offer, so it could show a rate the quote never locks. The web's
 * bands.ts `offerBands` has the same gap (filed separately).
 */

/** One band (bands.ts `Band`): [from] to [to] both included, in the band's unit's minor units. */
data class Band(val unit: String, val from: BigInteger, val to: BigInteger, val marginBps: Int, val minTrades: Int)

/**
 * The offer's bands, lowest first: its tiers at the price the quote locks in each (`tier.marginBps +
 * adjustBps`, the tier's own completed-trades rule), else its one range at `marginBps`.
 */
fun offerBands(o: QuoteOffer): List<Band> {
    if (o.tiers.isNotEmpty()) {
        return tierOrder(o).map { o.tiers[it] }
            .map { t -> Band(o.amountUnit, t.min, t.max, t.marginBps + o.adjustBps, t.minTrades ?: 0) }
    }
    val r = quoteRange(o)
    return listOf(Band(r.unit, r.min, r.max, o.marginBps, o.minTrades))
}

/** The indices of [QuoteOffer.tiers] in [offerBands]' order: lowest first, by min then max (stable). */
private fun tierOrder(o: QuoteOffer): List<Int> =
    o.tiers.indices.sortedWith(compareBy<Int> { o.tiers[it].min }.thenBy { o.tiers[it].max })

/** bands.ts `BandAt`. */
sealed interface BandAt {
    data class In(val index: Int) : BandAt
    data object Below : BandAt
    data object Above : BandAt
    data object Between : BandAt
}

/** bands.ts `bandAt`: [bands] lowest first and not empty; [amount] in their unit. */
fun bandAt(bands: List<Band>, amount: BigInteger): BandAt {
    val index = bands.indexOfFirst { amount >= it.from && amount <= it.to }
    if (index >= 0) return BandAt.In(index)
    if (amount < bands.first().from) return BandAt.Below
    if (amount > bands.last().to) return BandAt.Above
    return BandAt.Between
}

/**
 * QuoteBands.tsx `quoteBandAt`: where a good quote is on [offer]'s bands ([offerBands]); else nowhere. A banded
 * quote is in the band `inTier` locked it in ([Quote.Ok.tierIndex]): bands may overlap when their margin or
 * completed-trades rule differ (flexOffer.ts checkBands), and the quote takes the best band the viewer qualifies
 * for, not the first whose range holds the amount (post-merge review of #50). Unbanded: its fiat total in fiat
 * bands, its XMR in XMR bands.
 */
fun quoteBandAt(q: Quote?, offer: QuoteOffer, bands: List<Band> = offerBands(offer)): BandAt? {
    val ok = q as? Quote.Ok ?: return null
    ok.tierIndex?.let { i ->
        val at = tierOrder(offer).indexOf(i)
        if (at >= 0) return BandAt.In(at)
    }
    return bandAt(bands, if (bands.first().unit == UNIT_XMR) ok.amountAtomic else ok.fiatCents)
}

/** offerAmounts.ts `xmrBound`: XMR with [decimals] places, rounded up or down at the last place, grouped. */
fun xmrBound(atomic: BigInteger, up: Boolean, decimals: Int = 6): String {
    val step = BigInteger.TEN.pow(12 - decimals)
    val units = if (up) (atomic + step - BigInteger.ONE) / step else atomic / step
    val scale = BigInteger.TEN.pow(decimals)
    val whole = groupDigits((units / scale).toString())
    return if (decimals == 0) whole else "$whole.${(units % scale).toString().padStart(decimals, '0')}"
}

private fun groupDigits(d: String): String {
    val sb = StringBuilder()
    d.forEachIndexed { i, ch ->
        if (i > 0 && (d.length - i) % 3 == 0) sb.append(',')
        sb.append(ch)
    }
    return sb.toString()
}

/** offerAmounts.ts `xmrRangeText`: the minimum rounded up, the maximum down, so the range is never wider. */
fun xmrRangeText(minAtomic: BigInteger, maxAtomic: BigInteger): String = "${xmrBound(minAtomic, up = true)} – ${xmrBound(maxAtomic, up = false)}"

/** bands.ts `rangeText`: "$50 – $1,500", cents kept only when there are some. */
fun bandFiatRangeText(from: BigInteger, to: BigInteger, currency: String, exponent: Int): String =
    "${fiatWhole(from, currency, exponent)} – ${fiatWhole(to, currency, exponent)}"

/** bands.ts `bandRange`: the band's own range, as the poster set it (figures only; the view adds the unit). */
fun bandRange(b: Band, currency: String, exponent: Int): String =
    if (b.unit == UNIT_XMR) xmrRangeText(b.from, b.to) else bandFiatRangeText(b.from, b.to, currency, exponent)

/** bands.ts `bandRate` (offerRange.ts `displayRate`): the band's own price with the markup, else the market; null without a price. */
fun bandRate(b: Band, market: BigInteger?, withMarkup: Boolean): BigInteger? {
    if (market == null) return null
    return if (withMarkup) rateFor(market, b.marginBps) else market
}

/** offerAmounts.ts APPROX: a converted figure starts with it. */
const val APPROX = "≈ "

/** bands.ts `bandOther`: the band in the other unit at [rate], marked as converted; the text and its unit. */
fun bandOther(b: Band, rate: BigInteger, currency: String, exponent: Int): Pair<String, String> =
    if (b.unit == UNIT_FIAT) {
        "$APPROX${xmrRangeText(atomicForFiat(b.from, rate), atomicForFiat(b.to, rate))}" to "XMR"
    } else {
        "$APPROX${bandFiatRangeText(fiatCentsOf(b.from, rate), fiatCentsOf(b.to, rate), currency, exponent)}" to currency
    }

/** ui/margin.ts `marginParts`: "0.4%" and "above market"; no figure at market. */
fun marginParts(bps: Int): Pair<String?, String> {
    if (bps == 0) return null to "at market"
    val abs = kotlin.math.abs(bps)
    val frac = (abs % 100).toString().padStart(2, '0').trimEnd('0')
    val figure = if (frac.isEmpty()) "${abs / 100}%" else "${abs / 100}.$frac%"
    return figure to if (bps > 0) "above market" else "below market"
}

/** bands.ts `Clip`: "Above $500 the rate changes to $331.88." (up) or "Below …" (down). */
data class Clip(val up: Boolean, val at: String, val rate: String)

private fun edgeText(b: Band, edge: BigInteger, currency: String, exponent: Int): String =
    if (b.unit == UNIT_XMR) "${formatXmrExact(edge)} XMR" else fiatWhole(edge, currency, exponent)

/** bands.ts `clipLines`: the next band up and down around the one holding the amount, each at its own price. */
fun clipLines(bands: List<Band>, at: BandAt?, currency: String, market: BigInteger?, exponent: Int): List<Clip> {
    if (at !is BandAt.In) return emptyList()
    val band = bands[at.index]
    val out = mutableListOf<Clip>()
    bands.getOrNull(at.index + 1)?.let { bandRate(it, market, true) }?.let {
        out += Clip(true, edgeText(band, band.to, currency, exponent), formatMinor(it, currency, exponent))
    }
    bands.getOrNull(at.index - 1)?.let { bandRate(it, market, true) }?.let {
        out += Clip(false, edgeText(band, band.from, currency, exponent), formatMinor(it, currency, exponent))
    }
    return out
}

/** QuoteBands.tsx `utcTime`: "14:05" from the feed's ISO time, in UTC; null when unknown. */
fun utcTime(iso: String?): String? {
    val t = iso?.let { runCatching { OffsetDateTime.parse(it) }.getOrNull() } ?: return null
    val u = t.withOffsetSameInstant(ZoneOffset.UTC)
    return "%02d:%02d".format(u.hour, u.minute)
}

/** One band's row on the card. */
data class BandRow(
    val label: String,
    /** The band holds the quote's amount ("Your amount"). */
    val here: Boolean,
    /** "$330.00" per XMR, or null without a price. */
    val rate: String?,
    val range: String,
    val rangeUnit: String,
    /** The figure ("0.4%", null at market) and words; null in the Without view ("market rate"). */
    val margin: Pair<String?, String>?,
    /** The range in the other unit and that unit, or null without a price. */
    val other: Pair<String, String>?,
    /** "N+ completed trades" when the band asks for them. */
    val minTrades: String?,
)

data class QuoteBandsView(val rows: List<BandRow>, val clips: List<Clip>, val updated: String?)

/** QuoteBands.tsx's render, pure. [withMarkup]: the "With markup" view (else "Without"). */
fun quoteBandsOf(offer: QuoteOffer, q: Quote?, market: MarketNow?, withMarkup: Boolean): QuoteBandsView {
    val bands = offerBands(offer)
    val marketCents = market?.centsPerXmr
    val at = quoteBandAt(q, offer, bands)
    val exponent = quoteExponent(offer, market)
    val rows = bands.mapIndexed { i, b ->
        val rate = runCatching { bandRate(b, marketCents, withMarkup) }.getOrNull()
        BandRow(
            label = "Band ${i + 1}",
            here = at is BandAt.In && at.index == i,
            rate = rate?.let { formatMinor(it, offer.currency, exponent) },
            range = bandRange(b, offer.currency, exponent),
            rangeUnit = if (b.unit == UNIT_XMR) "XMR" else offer.currency,
            margin = if (withMarkup) marginParts(b.marginBps) else null,
            other = rate?.let { bandOther(b, it, offer.currency, exponent) },
            minTrades = if (b.minTrades > 0) "${b.minTrades}+ completed trades" else null,
        )
    }
    val clips = runCatching { clipLines(bands, at, offer.currency, marketCents, exponent) }.getOrDefault(emptyList())
    return QuoteBandsView(rows, clips, if (withMarkup) null else utcTime(market?.at))
}

/** QuoteBands.tsx's words. COPY-UNSIGNED on the web (board, 8 Nov). */
/** QuoteBands.tsx `VIEWS`: With markup (true, the default) / Without, in that order. */
val QUOTE_BANDS_VIEWS: List<Pair<Boolean, String>> = listOf(true to QuoteBandsCopy.WITH, false to QuoteBandsCopy.WITHOUT)

object QuoteBandsCopy {
    const val TITLE = "This offer's bands"
    const val SUB = "The price changes with the amount"
    const val WITH = "With markup"
    const val WITHOUT = "Without"

    /** QuoteBands.tsx: the chips' radio group name. */
    const val VIEWS_LABEL = "Amounts in XMR"
    const val HERE = "Your amount"
    const val MARKET_RATE = "market rate"
    fun clip(c: Clip): String = "${if (c.up) "Above " else "Below "}${c.at} the rate changes to ${c.rate}."
    fun updated(time: String): String = "Market rate · updated $time UTC"
}
