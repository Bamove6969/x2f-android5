package com.x2f.demo.core.state

import com.x2f.demo.core.network.LienPreviewDto
import com.x2f.demo.core.network.MethodListsDto
import com.x2f.demo.core.network.PriceDto
import com.x2f.demo.core.network.WalletDto
import com.x2f.demo.core.network.X2fApiException
import com.x2f.demo.core.security.RecordCheck
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.intOrNull
import java.math.BigInteger
import java.time.OffsetDateTime

/*
 * The live quote screen's rules, pure, 1:1 with apps/web/src/screens/quote/Quote.tsx (and BuyQuote.tsx,
 * SellQuote.tsx, WalletPicker.tsx, api.ts fetchMarket / fetchMethod / fetchWallets / previewTake,
 * takeErrors.ts, packages/trade/src/giftCards.ts, api/site.ts parseSite).
 */

/** quoteModel.ts `QuoteCopy`, the two sides' words (BuyQuote.tsx: a sell ad's taker; SellQuote.tsx: a buy ad's). */
data class QuoteCopy(
    val adSide: String,
    val defaultUnit: String,
    val title: (String) -> String,
    val amountLabel: String,
    val range: (String, String, String) -> String,
    val walletLegend: String,
    val walletQuestion: String,
    val headline: String,
    /** True when the figure is what the person sends (exact), else the boards' 6 places. */
    val headlineExact: Boolean,
    val walletLine: (String, String) -> String,
    val noWalletLine: String,
    val networkFee: String,
    val total: (String) -> String,
    val footnote: (String) -> String,
)

/** TIMERS.fundMin (packages/trade/src/timers.ts). */
const val FUND_MINUTES = 30

val BUY_QUOTE_COPY = QuoteCopy(
    adSide = "sell",
    defaultUnit = UNIT_FIAT,
    title = { poster -> "Buying from $poster" },
    amountLabel = "You pay",
    range = { poster, min, max -> "$poster sells $min to $max per trade." },
    walletLegend = "Which wallet gets paid?",
    walletQuestion = "If you buy with X2F, which wallet address should the XMR be sent to?",
    headline = "You receive",
    headlineExact = false,
    walletLine = { name, end -> "In $name, address ending $end" },
    noWalletLine = "Pick the wallet that gets paid.",
    networkFee = "about 0.00005 XMR for your payout, taken from it",
    total = { method -> "You send via $method" },
    footnote = { poster ->
        "Nothing changes after you tap Trade. $poster then has $FUND_MINUTES minutes to lock the XMR in escrow. You only pay once it's locked."
    },
)

val SELL_QUOTE_COPY = QuoteCopy(
    adSide = "buy",
    defaultUnit = UNIT_XMR,
    title = { poster -> "Selling to $poster" },
    amountLabel = "You sell",
    range = { poster, min, max -> "$poster buys $min to $max per trade." },
    walletLegend = "Which wallet sends the XMR?",
    walletQuestion = "If this trade is cancelled, which wallet address should your XMR go back to?",
    headline = "You lock in escrow",
    headlineExact = true,
    walletLine = { name, end -> "From $name, address ending $end. Refunds go back to it." },
    noWalletLine = "Pick the wallet you send from. Refunds go back to it.",
    networkFee = "paid by your wallet when you send",
    total = { method -> "You get via $method" },
    footnote = { poster ->
        "Nothing changes after you tap Trade. You then have $FUND_MINUTES minutes to lock the XMR in escrow from your wallet. $poster pays once it's locked."
    },
)

fun quoteCopyOf(adSide: String): QuoteCopy = if (adSide == "sell") BUY_QUOTE_COPY else SELL_QUOTE_COPY

/** `GET /v1/price` as the quote reads it (api.ts `fetchMarket`); throws on a malformed answer. */
fun marketOf(dto: PriceDto, currency: String): MarketNow {
    require(dto.currency == currency) { "price.currency" }
    require(dto.exponent in 0..4) { "price.exponent" }
    val cents = dto.centsPerXmr.takeIf { FIGURE.matches(it) }?.let(::BigInteger) ?: throw IllegalArgumentException("price.centsPerXmr")
    require(cents.signum() > 0) { "price.centsPerXmr" }
    val usd = dto.usdCentsPerXmr?.let { u -> u.takeIf { FIGURE.matches(it) }?.let(::BigInteger) ?: throw IllegalArgumentException("price.usdCentsPerXmr") }
    // api.ts: `Date.parse(at)` must read a time (the route sends an ISO instant).
    require(runCatching { OffsetDateTime.parse(dto.at) }.isSuccess) { "price.at" }
    return MarketNow(cents, dto.exponent, usd, dto.at)
}

/** 503 `price-unavailable` is no price now (the feed is down), not a failure (api.ts `fetchMarket`). */
fun isPriceUnavailable(e: Throwable): Boolean = e is X2fApiException && e.status == 503 && e.error.code == "price-unavailable"

/** The payment method's name and gift-card flag (api.ts `fetchMethod`): the id and false when not listed. */
data class QuoteMethod(val name: String, val giftCard: Boolean)

fun quoteMethodOf(lists: MethodListsDto, methodId: String): QuoteMethod {
    for (row in lists.live + lists.all) {
        if (row.id != methodId) continue
        val gift = row.giftCard ?: throw IllegalArgumentException("methods.giftCard")
        return QuoteMethod(row.name, gift)
    }
    return QuoteMethod(methodId, false)
}

/** The site facts the quote reads (api/site.ts `parseSite`). */
data class QuoteSite(val tradingPaused: Boolean, val minTradeAtomic: BigInteger?)

private val MIN_TRADE = Regex("^[1-9]\\d{0,12}$")

/**
 * `GET /v1/site` field by field, as parseSite: only well-formed parts are kept, anything else reads as off,
 * and one bad field never hides another (a malformed minimum still leaves the trading stop read).
 */
fun quoteSiteOf(raw: JsonElement): QuoteSite {
    val o = raw as? JsonObject ?: return QuoteSite(tradingPaused = false, minTradeAtomic = null)
    val paused = (o["tradingPaused"] as? JsonPrimitive)?.takeIf { !it.isString }?.booleanOrNull == true
    val min = (o["minTradeAtomic"] as? JsonPrimitive)?.takeIf { it.isString }?.content
        ?.takeIf { MIN_TRADE.matches(it) }?.let(::BigInteger)?.takeIf { it <= ATOMIC_PER_XMR }
    return QuoteSite(tradingPaused = paused, minTradeAtomic = min)
}

/** A payout wallet as the quote may offer it (api.ts `PickWallet`): the full address, kept only for the take. */
data class PickWallet(
    val id: String,
    val app: String,
    val label: String,
    val address: String,
    val usable: Boolean,
    val oneTime: Boolean,
    val isDefault: Boolean,
) {
    override fun toString(): String = "PickWallet(id=$id, usable=$usable, isDefault=$isDefault)"
}

/**
 * `GET /v1/wallets` as the quote reads it (api.ts `fetchWallets`): a one-time wallet another trade is using
 * is not offered. A wallet without a whole address (a team member's view) fails the read, as the web's.
 */
fun pickWalletsOf(list: List<WalletDto>): List<PickWallet> = list.map { w ->
    PickWallet(w.id, w.app, w.label, w.address ?: throw IllegalArgumentException("wallets.address"), w.usable, w.oneTime, w.isDefault) to (w.inUseByTrade != null)
}.filterNot { it.second }.map { it.first }

/** The wallets the quote may offer, and whether any listed one was dropped as a swap (Quote.tsx `addressSwapped`). */
data class CheckedWallets(val listed: List<PickWallet>, val addressSwapped: Boolean)

/**
 * Quote.tsx: a listed wallet that is a swap of an address typed on this device (walletRecord.ts
 * `matchesRecord`: another address for a recorded id, or a look-alike ending) is not offered or picked,
 * even as the default. [records] is one read of the device's records (WalletRecords.check).
 */
fun checkedWalletsOf(wallets: List<PickWallet>, records: RecordCheck): CheckedWallets {
    val listed = wallets.filter { records.matchesRecord(it.id, it.address) }
    return CheckedWallets(listed, addressSwapped = listed.size != wallets.size)
}

/** addressCopy.ts `NEW_ADDRESS.mismatch`, shown when a listed wallet was dropped as a swap. */
const val ADDRESS_SWAPPED =
    "X2F answered with a different address from the one you typed, so it was not picked for this trade. Check Your wallets in Settings before you trade."

/*
 * The device's wallet records can never be read again (WalletRecordsUnreadable). The web has no such
 * state (its records fall back to memory), so these words are this app's own, in the screens' plain style.
 */

/** Shown in place of the wallets while the records are unreadable: Trade stays off. */
const val WALLET_RECORDS_UNREADABLE =
    "This phone can no longer read its record of the wallet addresses you typed here, so it cannot check your wallets for a swapped address. Trade stays off until you reset that record."

/** The action that offers the reset (asks first: [WALLET_RECORDS_RESET_CONFIRM]). */
const val WALLET_RECORDS_RESET = "Reset this device's wallet records"

/** What the reset means, shown before it is done. */
const val WALLET_RECORDS_RESET_CONFIRM =
    "This forgets which wallet addresses were typed on this phone. Your listed wallets are then trusted the way wallets added on another device are: this phone can no longer warn you if one of them was swapped for an address that only looks like yours. Check the full address of the wallet you pick before you trade."

/** Confirms the reset. */
const val WALLET_RECORDS_RESET_YES = "Reset the records"

/** The reset was confirmed but could not be done. */
const val WALLET_RECORDS_RESET_FAILED = "The records could not be reset right now. Try again in a moment."


private val APP_LABELS = mapOf(
    "cake" to "Cake Wallet", "edge" to "Edge", "feather" to "Feather", "monerujo" to "Monerujo", "stack" to "Stack",
    "monero-gui-cli" to "Monero GUI", "ledger-trezor" to "Ledger or Trezor", "other" to "Other",
)

fun appLabel(app: String): String? = APP_LABELS[app]

/** WalletPicker.tsx `walletName`: its own label, else its app's name. */
fun walletName(w: PickWallet): String = w.label.ifBlank { appLabel(w.app) ?: "Wallet" }

/**
 * Quote.tsx: until the person picks, the default usable wallet is picked for them; a pick of a wallet that
 * is no longer usable picks nothing (never another one silently).
 */
fun pickedWalletOf(usable: List<PickWallet>, picked: String?): PickWallet? =
    usable.firstOrNull { it.id == picked } ?: if (picked == null) usable.firstOrNull { it.isDefault } else null

/** The preview's figures for the taker's side (api.ts `previewTake`); a missing or malformed figure throws (Trade waits). */
data class TakePreview(val lien: BigInteger, val feeOwed: BigInteger)

private val PREVIEW_FIGURE = Regex("^(0|[1-9]\\d{0,30})$")

fun takePreviewOf(adSide: String, dto: LienPreviewDto): TakePreview {
    fun figure(v: String?): BigInteger = v?.takeIf { PREVIEW_FIGURE.matches(it) }?.let(::BigInteger) ?: throw IllegalArgumentException("lien preview")
    return TakePreview(figure(if (adSide == "sell") dto.lienRecoveryAtomic else dto.sellerLienRecoveryAtomic), figure(dto.feeOwedAtomic))
}

/** packages/trade giftCards.ts: the terms each side ticks, in order, with giftCardCopy.ts's sentences. */
object GiftCardTerms {
    const val MAX_AGE_DAYS = 30
    const val CHECK_MIN = 45

    /** The XMR buyer sends the card (`sender`); the seller, who holds the escrow, checks it (`checker`). */
    fun roleOf(party: String): String = if (party == "buyer") "sender" else "checker"

    val TERMS: Map<String, List<Pair<String, String>>> = mapOf(
        "sender" to listOf(
            "bought-within-30-days" to "The card was bought in the last $MAX_AGE_DAYS days.",
            "full-written-value" to "The card holds the full value written on it. A range card, like a Visa 200 to 500, may hold part of its range, and then I send a video of me logging in to it.",
            "country-currency" to "The card is from this offer's country, in that country's currency.",
            "check-window" to "The other trader has $CHECK_MIN minutes to check the card once I hand over its details.",
        ),
        "checker" to listOf(
            "check-window" to "I check the card within $CHECK_MIN minutes of getting its details.",
            "check-before-release" to "I check the card's balance myself before I release.",
            "country-currency" to "The card is from this offer's country, in that country's currency.",
        ),
    )

    fun complete(role: String, ticked: Set<String>): Boolean = TERMS.getValue(role).all { it.first in ticked }
}

/** What Trade may do now (Quote.tsx `canTrade`), every input as the screen holds it. */
data class TradeGate(
    val tradingPaused: Boolean,
    val ok: Quote.Ok?,
    val giftCard: Boolean,
    val giftTermsOk: Boolean,
    /** null while the session is not known. */
    val signedIn: Boolean?,
    val pickedWallet: PickWallet?,
    /** The figure accepted with the tap: 0 none, null while unknown (Trade waits, fails closed). */
    val lienAccepted: BigInteger?,
    val feeOwedAccepted: BigInteger?,
    /** The person blocked the poster from this quote (Task 37): the offer is gone for them. */
    val blockedPoster: Boolean = false,
)

fun canTrade(g: TradeGate): Boolean =
    !g.tradingPaused && g.ok != null && !g.blockedPoster && (!g.giftCard || g.giftTermsOk) &&
        (g.signedIn == false || (g.signedIn == true && g.pickedWallet != null && g.lienAccepted != null && g.feeOwedAccepted != null))

/**
 * The take the person taps Trade on (Quote.tsx `startTake` + `confirmed`): the quote shown now, the picked
 * wallet, and the lien / owed-fee figures shown and accepted. Null unless Trade may take ([canTrade]) for a
 * signed-in person.
 */
fun takeQuoteOf(offer: QuoteOffer, g: TradeGate): TakeQuote? {
    if (!canTrade(g) || g.signedIn != true) return null
    val ok = g.ok ?: return null
    val wallet = g.pickedWallet ?: return null
    return TakeQuote(
        offerId = offer.id,
        adSide = offer.side,
        amountAtomic = ok.amountAtomic,
        centsPerXmr = ok.rate,
        fiatCents = ok.fiatCents,
        methodId = offer.methodId,
        currency = offer.currency,
        range = ok.range,
        giftCard = g.giftCard,
        lienAccepted = g.lienAccepted ?: return null,
        feeOwedAccepted = g.feeOwedAccepted ?: return null,
        walletId = wallet.id,
        walletAddress = wallet.address,
    )
}

/**
 * The big figure (Quote.tsx `headlineAtomic`): what the buyer receives, or what the seller locks, which for
 * a seller who owes also holds the lien extra and the owed fee it funds on top.
 */
fun headlineAtomic(copy: QuoteCopy, ok: Quote.Ok, preview: TakePreview?): BigInteger =
    if (copy.adSide == "sell") ok.receiveAtomic
    else ok.sellerFundsAtomic + (preview?.lien ?: BigInteger.ZERO) + (preview?.feeOwed ?: BigInteger.ZERO)

/** The help line under the amount (Quote.tsx `help` / `helpBad`). */
fun quoteHelp(copy: QuoteCopy, offer: QuoteOffer, q: Quote?, text: String, exponent: Int): Pair<String, Boolean> {
    val (min, max) = rangeText(offer, exponent)
    return when {
        q is Quote.TooLow -> "Too low: the smallest trade is $min." to true
        q is Quote.TooHigh -> "Too high: the largest trade is $max." to true
        q is Quote.BelowMin -> "Too low: the smallest trade on X2F is ${minTradeXmr(q.minAtomic)}." to true
        q is Quote.Enter && text.isNotBlank() -> "Enter an amount between $min and $max." to true
        q is Quote.PriceUnavailable -> "Price unavailable right now" to true
        q is Quote.OpensAt -> {
            val stage = STAGE_NAMES[q.stage] ?: q.stage
            "Opens at $stage. Your account can take this offer once it reaches $stage." to true
        }
        else -> copy.range(offer.posterTag, min, max) to false
    }
}

const val PRICE_MOVED = "The price moved. Check the new total and tap Trade again."

/** takeErrors.ts `takeRefusal` (with cantDoCodes.ts `takeCantDoText`) for a refused take. */
fun takeRefusalText(e: Throwable?, offer: QuoteOffer): String {
    val ex = e as? X2fApiException ?: return TAKE_GENERIC
    return takeRefusalText(ex.error.code, ex.body?.raw ?: JsonObject(emptyMap()), offer)
}

/** takeErrors.ts `GENERIC`. */
const val TAKE_GENERIC = "The trade could not start. Try again."

/**
 * The same words for a refusal [code] and the fields its body carried beside it ([raw]: stage, cap, open-trade
 * count, a trade ban's reason and end, the minimum trade): a rule refusal from the text map (CantDoThat's),
 * else the inline words.
 */
fun takeRefusalText(code: String, raw: JsonObject, offer: QuoteOffer): String {
    if (isCantDoCode(code)) {
        fun str(k: String): String? = (raw[k] as? JsonPrimitive)?.takeIf { it.isString }?.content
        val cap = str("capUsdCents")?.takeIf { Regex("^\\d{1,15}$").matches(it) }?.let { fiatWhole(BigInteger(it), "USD") }
        val stage = str("stage")?.takeIf { it == "starter" || it == "building" }?.let { STAGE_NAMES.getValue(it) }
        val maxOpen = (raw["maxOpen"] as? JsonPrimitive)?.takeIf { !it.isString }?.intOrNull?.takeIf { it in 1..1000 }
        return takeCantDoText(code, TakeCantDoFacts(stage, cap, maxOpen, offer.minTrades, tradeBanOf(raw), minTradeOf(raw)))
    }
    return when (code) {
        "out-of-range" -> "That amount is outside this offer's range."
        "trading-paused" -> "Trading is paused for maintenance. Try again soon."
        "price-unavailable" -> "Price unavailable right now"
        "price-changed" -> PRICE_MOVED
        "method-unavailable" -> "This payment method is not available."
        "wallet-not-ready" -> "That wallet is still waiting before it can be used. Pick another."
        "lien-recovery-changed" -> "What this purchase pays to the person you owe changed. Check it and tap Trade again."
        "fee-owed-changed" -> "What this trade collects of the fee you owe from an earlier trade changed. Check it and tap Trade again."
        "ad-busy" -> "Someone is already taking this offer for that amount. Try again in a few minutes."
        else -> TAKE_GENERIC
    }
}

/**
 * The fields of a take refusal's body that its words read ([takeRefusalText]); nothing else of the body is
 * kept (the start hands only these back to the quote).
 */
val TAKE_REFUSAL_FIELDS = setOf("stage", "capUsdCents", "maxOpen", "reasonCode", "until", "minAtomic")

/** [raw] cut to [TAKE_REFUSAL_FIELDS]. */
fun takeRefusalExtra(raw: JsonObject?): JsonObject = JsonObject(raw.orEmpty().filterKeys { it in TAKE_REFUSAL_FIELDS })

/**
 * The last take's error on the quote (useTake.tsx `state.error`): an API refusal [code] (or `network`) with its
 * [extra] fields, or [moved] (takeErrors.ts `QuoteMovedError`: the quote moved while the rate-first sheet was
 * open). [n] is the error's identity: a second refusal with the same code is a new error (its popup opens again).
 */
data class TakeError(val n: Int, val code: String?, val extra: JsonObject = JsonObject(emptyMap()), val moved: Boolean = false)

/** takeErrors.ts `takeCantDo`: the refusal code when a rule refused the take (CantDoThat's), else null (inline). */
fun takeCantDo(e: TakeError?): String? = e?.code?.takeIf { !e.moved && isCantDoCode(it) }

/** takeErrors.ts `takeRefusal` for a [TakeError]. */
fun takeRefusalOf(e: TakeError, offer: QuoteOffer?): String = when {
    e.moved -> PRICE_MOVED
    e.code == null -> TAKE_GENERIC
    offer != null -> takeRefusalText(e.code, e.extra, offer)
    e.code == "price-changed" -> PRICE_MOVED
    else -> TAKE_GENERIC
}

private val FIGURE = Regex("^\\d{1,30}$")
