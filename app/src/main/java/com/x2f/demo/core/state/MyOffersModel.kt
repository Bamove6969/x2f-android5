package com.x2f.demo.core.state

import com.x2f.demo.core.network.X2fApiEndpoints
import kotlinx.coroutines.cancel
import kotlinx.coroutines.launch
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.doubleOrNull
import java.math.BigInteger

/*
 * My offers (web screens/MyOffers.tsx, myoffers/api.ts, myoffers/model.ts and the My offers parts of
 * ui/cantDoCodes.ts): every live and paused offer of mine, each with a tick box and a switch; Turn on / Turn off
 * for the ticked ones; a trading hold, a refusal and a hidden offer each said in the row. The words are the web's
 * (COPY-UNSIGNED there).
 *
 * TODO(after #72 lands): link the live profile's own "My offers (N)" count line (ProfileCopy.myOffers) to this
 * screen, as the web's Profile.tsx own-links do.
 */

// ── the API (myoffers/api.ts) ───────────────────────────────────

/** api.ts `OfferState`. */
const val OFFER_LIVE = "live"
const val OFFER_PAUSED = "paused"

/** api.ts `MyOffer`. */
data class MyOffer(
    val id: String,
    /** `sell` | `buy`. */
    val side: String,
    val methodId: String,
    val methodName: String,
    val currency: String,
    val rate: BigInteger?,
    /** Always market pricing (owner Q1: no fixed price): the margin in basis points. */
    val marginBps: Int,
    /** `xmr` | `fiat`: the unit the range was set in; that pair is exact. */
    val amountUnit: String,
    val minAtomic: BigInteger?,
    val maxAtomic: BigInteger?,
    val minFiatCents: BigInteger?,
    val maxFiatCents: BigInteger?,
    val minTrades: Int,
    val currencies: List<String>,
    val methodNames: List<String>,
    /** [OFFER_LIVE] | [OFFER_PAUSED]. */
    val status: String,
    val country: String? = null,
    val payWindowMin: Int? = null,
    /** A live offer nobody can see right now, and why (a [MY_OFFERS_HIDDEN] key). */
    val hidden: String? = null,
    /** With `hidden: below-min-trade`: the minimum trade size now, XMR atomic units. */
    val minTradeAtomic: BigInteger? = null,
)

/** api.ts `SwitchResult`: the offer's status now, or why it stayed as it was (at least one of them). */
data class SwitchResult(val id: String, val status: String? = null, val refused: String? = null)

class MyOffersParseException : IllegalArgumentException("unexpected my offers answer")

private fun shape(): Nothing = throw MyOffersParseException()

private val BIG = Regex("^\\d{1,30}$")

private fun big(v: JsonElement?): BigInteger {
    val p = v as? JsonPrimitive ?: shape()
    if (!p.isString || !BIG.matches(p.content)) shape()
    return BigInteger(p.content)
}

private fun bigOrNull(v: JsonElement?): BigInteger? = if (v is JsonNull) null else big(v)

private fun str(v: JsonElement?): String {
    val p = v as? JsonPrimitive ?: shape()
    if (!p.isString || p.content.isEmpty()) shape()
    return p.content
}

/** A JSON number that is a whole number (JS `Number.isInteger`), or null when [v] is not one. */
private fun whole(v: JsonElement?): Int? {
    val p = v as? JsonPrimitive ?: return null
    if (p.isString) return null
    val d = p.doubleOrNull ?: return null
    if (!d.isFinite() || d != Math.floor(d) || d < Int.MIN_VALUE || d > Int.MAX_VALUE) return null
    return d.toInt()
}

private fun state(v: JsonElement?): String {
    val s = (v as? JsonPrimitive)?.takeIf { it.isString }?.content
    if (s != OFFER_LIVE && s != OFFER_PAUSED) shape()
    return s
}

/** api.ts `parseMyOffers`: strict, so a renamed or missing field fails loudly. */
fun parseMyOffers(raw: JsonElement): List<MyOffer> {
    val list = raw as? JsonArray ?: shape()
    return list.map { e ->
        val o = e as? JsonObject ?: shape()
        val side = (o["side"] as? JsonPrimitive)?.takeIf { it.isString }?.content
        if (side != "sell" && side != "buy") shape()
        // Null is no minimum (owner, 8 Nov), read as 0.
        val minTrades = when (val m = o["minTrades"]) {
            is JsonNull -> 0
            else -> whole(m) ?: shape()
        }
        val pricing = o["pricing"] as? JsonObject ?: shape()
        if ((pricing["mode"] as? JsonPrimitive)?.takeIf { it.isString }?.content != "market") shape()
        val marginBps = whole(pricing["marginBps"]) ?: shape()
        // The range: an answer without `amountUnit` is in fiat (before 8 Nov); the own pair is required, in order.
        val unit: String
        var minA: BigInteger? = null
        var maxA: BigInteger? = null
        val minF: BigInteger?
        val maxF: BigInteger?
        if (!o.containsKey("amountUnit")) {
            unit = "fiat"
            minF = big(o["minFiatCents"])
            maxF = big(o["maxFiatCents"])
        } else {
            unit = (o["amountUnit"] as? JsonPrimitive)?.takeIf { it.isString }?.content ?: shape()
            if (unit != "xmr" && unit != "fiat") shape()
            for (k in listOf("minAtomic", "maxAtomic", "minFiatCents", "maxFiatCents")) if (!o.containsKey(k)) shape()
            minA = bigOrNull(o["minAtomic"])
            maxA = bigOrNull(o["maxAtomic"])
            minF = bigOrNull(o["minFiatCents"])
            maxF = bigOrNull(o["maxFiatCents"])
        }
        val (lo, hi) = if (unit == "xmr") minA to maxA else minF to maxF
        if (lo == null || hi == null || lo.signum() <= 0 || hi < lo) shape()
        val currency = str(o["currency"])
        val methodName = str(o["methodName"])
        // J-16: `currencies` `{ currency, rate, tiers }[]` and `methods` `{ methodId, methodName, … }[]`; absent: the one.
        val currencies = if (!o.containsKey("currencies")) listOf(currency) else {
            val a = o["currencies"] as? JsonArray ?: shape()
            if (a.isEmpty()) shape()
            a.map { c ->
                val r = c as? JsonObject ?: shape()
                if (!r.containsKey("rate") || r["tiers"] !is JsonArray) shape()
                str(r["currency"])
            }
        }
        val methodNames = if (!o.containsKey("methods")) listOf(methodName) else {
            val a = o["methods"] as? JsonArray ?: shape()
            if (a.isEmpty()) shape()
            a.map { m ->
                val r = m as? JsonObject ?: shape()
                str(r["methodId"])
                str(r["methodName"])
            }
        }
        val payWindow = if (!o.containsKey("payWindowMin")) null else (whole(o["payWindowMin"])?.takeIf { it > 0 } ?: shape())
        val hidden = if (!o.containsKey("hidden")) null else {
            val h = (o["hidden"] as? JsonPrimitive)?.takeIf { it.isString }?.content
            if (h == null || h !in MY_OFFERS_HIDDEN) shape()
            h
        }
        // Only beside `hidden: below-min-trade`.
        val minTrade = if (!o.containsKey("minTradeAtomic")) null else {
            if (hidden != "below-min-trade") shape()
            big(o["minTradeAtomic"]).also { if (it.signum() <= 0) shape() }
        }
        MyOffer(
            id = str(o["id"]),
            side = side,
            methodId = str(o["methodId"]),
            methodName = methodName,
            currency = currency,
            rate = if (o["rate"] is JsonNull) null else big(o["rate"]),
            marginBps = marginBps,
            amountUnit = unit,
            minAtomic = minA,
            maxAtomic = maxA,
            minFiatCents = minF,
            maxFiatCents = maxF,
            minTrades = minTrades,
            currencies = currencies,
            methodNames = methodNames,
            status = state(o["status"]),
            country = if (o.containsKey("country")) str(o["country"]) else null,
            payWindowMin = payWindow,
            hidden = hidden,
            minTradeAtomic = minTrade,
        )
    }
}

/** api.ts `parseSwitch`. */
fun parseSwitch(raw: JsonElement): List<SwitchResult> {
    val results = (raw as? JsonObject)?.get("results") as? JsonArray ?: shape()
    return results.map { e ->
        val r = e as? JsonObject ?: shape()
        val status = if (r.containsKey("status")) state(r["status"]) else null
        val refused = if (r.containsKey("refused")) str(r["refused"]) else null
        if (status == null && refused == null) shape()
        SwitchResult(str(r["id"]), status, refused)
    }
}

interface MyOffersApi {
    suspend fun list(): List<MyOffer>

    /** One call: at most [SWITCH_BATCH] ids. Never `"all"` (review M1). */
    suspend fun switch(ids: List<String>, status: String): List<SwitchResult>
}

fun X2fApiEndpoints.asMyOffersApi(): MyOffersApi {
    val api = this
    return object : MyOffersApi {
        override suspend fun list() = parseMyOffers(api.offers.mineRaw())
        override suspend fun switch(ids: List<String>, status: String) = parseSwitch(api.offers.switchRaw(ids, status))
    }
}

// ── the words (cantDoCodes.ts, My offers parts) ─────────────────

/** cantDoCodes.ts `TRADING_HOLD_CODE`. */
const val TRADING_HOLD_CODE = "trading-hold"

/** cantDoCodes.ts `OFFER_CAP_LINE`. */
const val OFFER_CAP_LINE = "You can have 3 buying and 3 selling offers."

/** cantDoCodes.ts `MY_OFFERS_HIDDEN`: why a live offer is hidden, as its status line. */
val MY_OFFERS_HIDDEN: Map<String, String> = linkedMapOf(
    "trading-paused" to "On, hidden while trading is paused",
    "trading-hold" to "On, hidden while your account has a trading hold",
    "lien" to "On, hidden while your account has a lien",
    "trade-ban" to "On, hidden while your account is banned from trading",
    "review-pending" to "On, hidden until you rate your last trade",
    "method-unavailable" to "On, hidden: this payment method isn't available right now",
    "no-price" to "On, hidden: no market price for its currencies right now",
    "below-min-trade" to "On, hidden from others: below the smallest trade on X2F",
    "no-priced-method" to "On, hidden: none of your amounts use a payment method that's available in a currency with a market price right now",
    "over-account-limit" to "On, hidden from others: its amounts are above your account's limit per trade",
)

/** cantDoCodes.ts `myOffersBelowMinLine`: "… (0.004 XMR)". */
fun myOffersBelowMinLine(minAtomic: BigInteger): String = "${MY_OFFERS_HIDDEN.getValue("below-min-trade")} (${minTradeXmr(minAtomic)})"

/** cantDoCodes.ts `MY_OFFERS_HOLD`. */
object MyOffersHold {
    const val TITLE = "Your offers are paused during a trading hold"
    const val BODY = "Nobody can see or take them until the hold ends. Trades already started carry on."
    const val POPUP = "They stay paused until the hold ends. Trades already started carry on."
}

/** cantDoCodes.ts `CANT_DO_TITLE` for My offers and Post. */
object MyOffersTitle {
    const val POST = "This offer can't be posted"
    const val MY_OFFERS = "Some offers can't be turned on"
    const val MY_OFFERS_HOLD = "You can't turn offers on during a trading hold"
}

/** cantDoCodes.ts `postCantDoText('trading-hold')`: the one post refusal My offers shows (Post an offer during a hold). */
const val POST_HOLD_TEXT = "Your account has a trading hold while a dispute is open, so you can't post offers until it's resolved."

/** cantDoCodes.ts `offerLimitLine(null)`: the default 3 + 3. */
private const val OFFER_LIMIT_LINE = "Sorry, you're limited to 3 offers per side: 3 buying and 3 selling."

/** cantDoCodes.ts `myOffersCantDoText`: why ticked offers stayed off; [n] how many the refusal kept off. */
fun myOffersCantDoText(code: String, n: Int): String = when (code) {
    "below-min-trade" -> if (n == 1) {
        "This offer has a band that starts below X2F's smallest trade size, so it stays off. Remove it and post it again with a larger start."
    } else {
        "These offers have a band that starts below X2F's smallest trade size, so they stay off. Remove them and post them again with a larger start."
    }
    "not-vendor" -> "Only vendor accounts can turn offers on. Switch to a vendor account in Settings, Account type."
    "trading-hold" -> "Your account has a trading hold while a dispute is open, so your offers stay off until it's resolved."
    "lien" -> "Your account has a lien from a dispute, so your offers stay off until you pay back what the ruling says you owe."
    "too-many-offers" -> if (n == 1) {
        "$OFFER_LIMIT_LINE Remove one you no longer need, then turn this one on."
    } else {
        "$OFFER_LIMIT_LINE Remove ones you no longer need, then turn these on."
    }
    "outside-trade-band" -> if (n == 1) {
        "This offer is outside the trade sizes the account owner set for you, so it stays off. Ask the account owner to turn it on."
    } else {
        "These offers are outside the trade sizes the account owner set for you, so they stay off. Ask the account owner to turn them on."
    }
    else -> "Your account can't turn these offers on right now."
}

/** cantDoCodes.ts `myOffersCantDoRow`. */
fun myOffersCantDoRow(code: String): String = when (code) {
    "below-min-trade" -> "Stayed off: starts below X2F's smallest trade size."
    "not-vendor" -> "Stayed off: only vendor accounts can turn offers on."
    "trading-hold" -> "Stayed off: your account has a trading hold."
    "lien" -> "Stayed off: your account has a lien."
    "too-many-offers" -> "Stayed off: over the offer limit."
    "outside-trade-band" -> "Stayed off: outside the trade sizes set for you."
    else -> "Stayed off."
}

/** cantDoCodes.ts `myOffersRowText`: a refusal's short line, or a non-refusal said in the row only. */
fun myOffersRowText(code: String): String {
    if (isCantDoCode(code)) return myOffersCantDoRow(code)
    return when (code) {
        "trading-paused" -> "Trading is paused for maintenance, so this offer stays off for now. Try again soon."
        "no-wallet" -> "Add a payout wallet before turning offers on."
        "method-unavailable" -> "This payment method isn't available right now, so this offer stays off."
        "not-found" -> "This offer was removed."
        else -> "Something went wrong and this offer wasn't changed. Try again."
    }
}

// ── the rules (myoffers/model.ts) ───────────────────────────────

/** model.ts `SWITCH_BATCH`: the API's SWITCH_MAX_IDS. */
const val SWITCH_BATCH = 100

/** model.ts `refusalLine`. */
fun refusalLine(code: String): String = myOffersRowText(code)

data class CantDoCount(val code: String, val count: Int)

/** model.ts `cantDoFor`: the refusal that kept the most offers off (CANT_DO_CODES order breaks a tie). */
fun cantDoFor(results: List<SwitchResult>): CantDoCount? {
    val counts = HashMap<String, Int>()
    for (r in results) if (isCantDoCode(r.refused)) counts[r.refused!!] = (counts[r.refused] ?: 0) + 1
    var best: CantDoCount? = null
    for (code in CANT_DO_CODES) {
        val n = counts[code] ?: 0
        if (n > 0 && (best == null || n > best.count)) best = CantDoCount(code, n)
    }
    return best
}

sealed interface TurnOnPopup {
    data object Hold : TurnOnPopup
    data class Some(val code: String, val count: Int, val ids: List<String>) : TurnOnPopup
}

/** model.ts `turnOnPopup`. */
fun turnOnPopup(results: List<SwitchResult>, before: List<MyOffer>): TurnOnPopup? {
    val top = cantDoFor(results) ?: return null
    val was = before.associate { it.id to it.status }
    val changed = results.any { it.refused == null && was[it.id] != OFFER_LIVE }
    val refused = results.filter { it.refused != null && it.refused != "not-found" }
    if (!changed && refused.all { it.refused == TRADING_HOLD_CODE }) return TurnOnPopup.Hold
    return TurnOnPopup.Some(top.code, top.count, refused.map { it.id })
}

/** model.ts `offerTitle`: "Selling XMR · USD, CAD". */
fun offerTitle(o: MyOffer): String = "${if (o.side == "sell") "Selling XMR" else "Buying XMR"} · ${o.currencies.joinToString(", ")}"

/** model.ts `offerMethods`: "Zelle, PayPal", "Amazon gift card (US)". */
fun offerMethods(o: MyOffer): String = o.methodNames.joinToString(", ") + (o.country?.let { " ($it)" } ?: "")

/** ui/margin.ts `marginWords`: "0.4% above market", "at market". */
fun marginWords(bps: Int): String {
    val (figure, words) = marginParts(bps)
    return if (figure == null) words else "$figure $words"
}

/** model.ts `offerPriceParts`. */
fun offerPriceParts(o: MyOffer): Pair<String, String> = marginWords(o.marginBps) to "follows the market"

/** model.ts `offerPrice`. */
fun offerPrice(o: MyOffer): String = offerPriceParts(o).let { "${it.first} · ${it.second}" }

/** offerForm.ts `formatAmount`: "$50", "$2,000", "$12.50". */
fun formatOfferAmount(cents: BigInteger, currency: String): String = fiatWhole(cents, currency, 2)

/** model.ts `offerLimitsRange`: in the unit the poster set. */
fun offerLimitsRange(o: MyOffer): String =
    if (o.amountUnit == "xmr") {
        "${xmrRangeText(o.minAtomic!!, o.maxAtomic!!)} XMR"
    } else {
        "${formatOfferAmount(o.minFiatCents!!, o.currency)} – ${formatOfferAmount(o.maxFiatCents!!, o.currency)}"
    }

/** model.ts `offerLimits`. */
fun offerLimits(o: MyOffer): String = "${offerLimitsRange(o)} per trade"

/** model.ts `whoCanTrade`. */
fun whoCanTrade(o: MyOffer): String = if (o.minTrades > 0) "${o.minTrades}+ completed trades" else "Anyone"

/** model.ts `isHeld`: a hold, as far as the screen can tell. */
fun isHeld(offers: List<MyOffer>, refusedHold: Boolean): Boolean =
    refusedHold || offers.any { it.status == OFFER_LIVE && it.hidden == TRADING_HOLD_CODE }

enum class StatusTone { ON, OFF, CAUTION }

data class StatusLine(val text: String, val tone: StatusTone)

/** model.ts `statusLine`. */
fun statusLine(o: MyOffer, held: Boolean = false): StatusLine {
    if (held) return StatusLine("Paused · trading hold", StatusTone.CAUTION)
    if (o.status == OFFER_PAUSED) return StatusLine("Off · hidden from everyone", StatusTone.OFF)
    if (o.hidden == "below-min-trade" && o.minTradeAtomic != null) return StatusLine(myOffersBelowMinLine(o.minTradeAtomic), StatusTone.CAUTION)
    val h = o.hidden?.let { MY_OFFERS_HIDDEN[it] }
    return if (h != null) StatusLine(h, StatusTone.CAUTION) else StatusLine("On · people can see and take it", StatusTone.ON)
}

/** model.ts `countLine`. */
fun countLine(offers: List<MyOffer>, held: Boolean = false): String {
    if (held) return "Trading hold · all offers paused"
    val on = offers.count { it.status == OFFER_LIVE }
    return "$on of ${offers.size} ${if (offers.size == 1) "offer" else "offers"} on"
}

/** model.ts `allHint`. */
fun allHint(selected: Int, total: Int): String = when (selected) {
    0 -> "Pick offers to turn them on or off together."
    total -> "All $total offers selected."
    else -> "Some selected: $selected of $total."
}

/** model.ts `FOOTNOTE`. */
const val MY_OFFERS_FOOTNOTE =
    "Turning an offer off hides it right away. Turned-off offers stay hidden until you turn them back on. Trades already started carry on as normal. $OFFER_CAP_LINE Each offer can cover several currencies."

/** model.ts `applyResults`: each result's status applied; `not-found` ids dropped. */
fun applyResults(offers: List<MyOffer>, results: List<SwitchResult>): List<MyOffer> {
    val by = results.associateBy { it.id }
    return offers.mapNotNull { o ->
        val r = by[o.id] ?: return@mapNotNull o
        if (r.refused == "not-found") return@mapNotNull null
        if (r.status != null && r.status != o.status) o.copy(status = r.status) else o
    }
}

enum class SummaryTone { PLAIN, CAUTION, DANGER }

data class Summary(val text: String, val tone: SummaryTone, val hold: Boolean = false)

/** model.ts `summaryLine`: counted against the statuses [before] the switch. */
fun summaryLine(status: String, results: List<SwitchResult>, before: List<MyOffer> = emptyList()): Summary {
    val was = before.associate { it.id to it.status }
    val ok = results.filter { it.refused == null }
    val changed = ok.count { was[it.id] != status }
    val already = ok.size - changed
    val refused = results.size - ok.size
    val verb = if (status == OFFER_LIVE) "on" else "off"
    fun offers(n: Int) = "$n ${if (n == 1) "offer" else "offers"}"
    if (status == OFFER_LIVE && changed == 0 && results.any { it.refused == TRADING_HOLD_CODE }) {
        return Summary("Trading hold: no offers were turned on. They stay paused until the hold ends.", SummaryTone.CAUTION, hold = true)
    }
    val parts = mutableListOf(if (changed > 0) "${offers(changed)} turned $verb." else "No offers turned $verb.")
    if (already > 0) parts += "${offers(already)} ${if (already == 1) "was" else "were"} already $verb."
    if (refused > 0) parts += "${offers(refused)} stayed as ${if (refused == 1) "it was" else "they were"}; each one says why below."
    return Summary(parts.joinToString(" "), if (refused > 0) SummaryTone.CAUTION else SummaryTone.PLAIN)
}

/** model.ts `idsFor`: the listed offers that are ticked, in list order; never "all". */
fun idsFor(offers: List<MyOffer>, selected: Set<String>): List<String> = offers.filter { it.id in selected }.map { it.id }

/** model.ts `batches`. */
fun batches(ids: List<String>, size: Int = SWITCH_BATCH): List<List<String>> = ids.chunked(size)

// ── the screen's state (MyOffers.tsx) ───────────────────────────

sealed interface MyOffersLoad {
    data object Loading : MyOffersLoad
    data object SignedOut : MyOffersLoad
    data object Failed : MyOffersLoad
    data class Ready(val offers: List<MyOffer>) : MyOffersLoad
}

/** The CantDoThat popup a Turn on (or Post an offer during a hold) opens; [items] one line per offer kept off. */
data class MyOffersCantDo(val title: String, val body: String, val from: String, val items: List<String> = emptyList())

data class MyOffersState(
    val load: MyOffersLoad = MyOffersLoad.Loading,
    val selected: Set<String> = emptySet(),
    /** Each offer a switch kept as it was, by its refusal code (its row line is [refusalLine]). */
    val refusals: Map<String, String> = emptyMap(),
    val refusedHold: Boolean = false,
    val summary: Summary? = null,
    val busy: Boolean = false,
    /** C-021: the list is being read again after a resume; the switches wait for it. */
    val syncing: Boolean = false,
    val cantDo: MyOffersCantDo? = null,
) {
    val offers: List<MyOffer> get() = (load as? MyOffersLoad.Ready)?.offers.orEmpty()
    val held: Boolean get() = isHeld(offers, refusedHold)
    val nSelected: Int get() = offers.count { it.id in selected }
    val allSelected: Boolean get() = offers.isNotEmpty() && nSelected == offers.size

    /** Whether a switch, Turn on or Turn off may run now (MyOffers.tsx: disabled while busy or held). */
    val canSwitch: Boolean get() = !busy && !syncing && !held && load is MyOffersLoad.Ready

    /** A refusal's row line, left out during a hold (every offer already says "Paused · trading hold"). */
    fun whyFor(id: String): String? {
        val code = refusals[id] ?: return null
        return if (held && code == TRADING_HOLD_CODE) null else refusalLine(code)
    }

    /** The summary notice, left out when it only says the hold again beside the hold notice. */
    val shownSummary: Summary? get() = summary?.takeIf { !(held && it.hold) }
}

private fun isSignedOut(e: Throwable): Boolean = e is com.x2f.demo.core.network.X2fApiException && e.status == 401

/**
 * MyOffers.tsx: the list, the ticks, and the switches. One switch run at a time, never during a trading hold or
 * while the list is being read again after a resume; ids always explicit (never "all"), in batches of
 * [SWITCH_BATCH]; an offer the server says is gone makes the list be read again.
 */
class LiveMyOffersFlow(private val api: MyOffersApi, parent: kotlinx.coroutines.CoroutineScope) {
    private val scope = kotlinx.coroutines.CoroutineScope(parent.coroutineContext + kotlinx.coroutines.Job(parent.coroutineContext[kotlinx.coroutines.Job]))
    private val _state = kotlinx.coroutines.flow.MutableStateFlow(MyOffersState())
    val state: kotlinx.coroutines.flow.StateFlow<MyOffersState> = _state

    private fun set(f: (MyOffersState) -> MyOffersState) {
        while (true) {
            val v = _state.value
            if (_state.compareAndSet(v, f(v))) return
        }
    }

    /** One read of the list; throws when it fails. */
    private suspend fun pull() {
        val offers = api.list()
        set { s ->
            s.copy(
                load = MyOffersLoad.Ready(offers),
                // A fresh list says by itself whether a hold hides the live offers (review M1).
                refusedHold = false,
                selected = s.selected.filterTo(mutableSetOf()) { id -> offers.any { it.id == id } },
            )
        }
    }

    private suspend fun readAgain() {
        try {
            pull()
        } catch (e: kotlinx.coroutines.CancellationException) {
            throw e
        } catch (e: Exception) {
            set { it.copy(load = if (isSignedOut(e)) MyOffersLoad.SignedOut else MyOffersLoad.Failed) }
        }
    }

    fun start() = reload()

    /** Retry, or the first read. */
    fun reload() {
        scope.launch { readAgain() }
    }

    /** C-021 (session/syncFirst.ts): on resume the list is read again before its switches work; a failed read keeps it. */
    fun resume() {
        var go = false
        set { s ->
            go = s.load is MyOffersLoad.Ready && !s.syncing
            if (go) s.copy(syncing = true) else s
        }
        if (!go) return
        scope.launch {
            try {
                pull()
            } catch (e: kotlinx.coroutines.CancellationException) {
                throw e
            } catch (_: Exception) {
                // The list stays shown.
            } finally {
                set { it.copy(syncing = false) }
            }
        }
    }

    fun toggle(id: String) = set { s ->
        if (s.busy || s.offers.none { it.id == id }) s else s.copy(selected = if (id in s.selected) s.selected - id else s.selected + id)
    }

    /** "Select all" only ticks every offer, or clears the ticks; it never turns anything on or off. */
    fun selectAll() = set { s -> if (s.busy) s else s.copy(selected = if (s.allSelected) emptySet() else s.offers.mapTo(mutableSetOf()) { it.id }) }

    fun clear() = set { s -> if (s.busy) s else s.copy(selected = emptySet()) }

    fun turnOn() = run(idsFor(_state.value.offers, _state.value.selected), OFFER_LIVE, clearSelection = true)

    fun turnOff() = run(idsFor(_state.value.offers, _state.value.selected), OFFER_PAUSED, clearSelection = true)

    /** One offer's own switch. */
    fun switchOne(id: String) {
        val o = _state.value.offers.firstOrNull { it.id == id } ?: return
        run(listOf(id), if (o.status == OFFER_LIVE) OFFER_PAUSED else OFFER_LIVE, clearSelection = false)
    }

    /** Post an offer: true to open the form; during a hold, the CantDoThat popup instead (batch 3). */
    fun postPressed(): Boolean {
        if (!_state.value.held) return true
        set { it.copy(cantDo = MyOffersCantDo(MyOffersTitle.POST, POST_HOLD_TEXT, TRADING_HOLD_CODE)) }
        return false
    }

    fun cantDoClosed() = set { it.copy(cantDo = null) }

    private fun run(target: List<String>, status: String, clearSelection: Boolean) {
        if (target.isEmpty()) return
        var before: List<MyOffer>? = null
        set { s ->
            before = null
            if (!s.canSwitch) return@set s
            before = s.offers
            s.copy(busy = true, summary = null, cantDo = null)
        }
        val was = before ?: return
        scope.launch {
            val results = mutableListOf<SwitchResult>()
            var failed: Throwable? = null
            for (batch in batches(target)) {
                try {
                    results += api.switch(batch, status)
                } catch (e: kotlinx.coroutines.CancellationException) {
                    set { it.copy(busy = false) }
                    throw e
                } catch (e: Exception) {
                    failed = e
                    break
                }
            }
            val f = failed
            if (f != null && isSignedOut(f)) {
                set { it.copy(busy = false, load = MyOffersLoad.SignedOut) }
                return@launch
            }
            val said = summaryLine(status, results, was)
            val pop = if (status == OFFER_LIVE) turnOnPopup(results, was) else null
            val cantDo = when (pop) {
                null -> null
                TurnOnPopup.Hold -> MyOffersCantDo(MyOffersTitle.MY_OFFERS_HOLD, MyOffersHold.POPUP, TRADING_HOLD_CODE)
                is TurnOnPopup.Some -> MyOffersCantDo(
                    MyOffersTitle.MY_OFFERS,
                    myOffersCantDoText(pop.code, pop.count),
                    pop.code,
                    pop.ids.mapNotNull { id ->
                        val o = was.firstOrNull { it.id == id }
                        val r = results.firstOrNull { it.id == id }?.refused
                        if (o != null && r != null) "${offerTitle(o)}, ${offerMethods(o)}: ${refusalLine(r)}" else null
                    },
                )
            }
            val summary = if (f != null) {
                Summary(
                    if (results.isEmpty()) "Something went wrong and your offers weren't changed. Try again." else "${said.text} The rest weren't changed. Try again.",
                    SummaryTone.DANGER,
                )
            } else {
                said
            }
            val gone = results.any { it.refused == "not-found" }
            set { s ->
                val refusals = s.refusals.toMutableMap()
                for (r in results) if (r.refused != null && r.refused != "not-found") refusals[r.id] = r.refused else refusals.remove(r.id)
                s.copy(
                    busy = false,
                    refusals = refusals,
                    // Each Turn on says afresh whether a hold refused it (review M1).
                    refusedHold = if (status == OFFER_LIVE) results.any { it.refused == TRADING_HOLD_CODE } else s.refusedHold,
                    cantDo = if (status == OFFER_LIVE) cantDo else s.cantDo,
                    summary = summary,
                    selected = if (f == null && clearSelection) emptySet() else s.selected,
                    load = if (!gone) (s.load as? MyOffersLoad.Ready)?.let { MyOffersLoad.Ready(applyResults(it.offers, results)) } ?: s.load else s.load,
                )
            }
            // An offer removed elsewhere since the list loaded: read the list again.
            if (gone) readAgain()
        }
    }

    fun close() {
        scope.cancel()
    }
}
