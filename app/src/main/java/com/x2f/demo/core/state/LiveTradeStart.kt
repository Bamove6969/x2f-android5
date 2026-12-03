package com.x2f.demo.core.state

import com.x2f.demo.core.escrow.ConfirmedDealRecord
import com.x2f.demo.core.escrow.ConfirmedTradeRecord
import com.x2f.demo.core.escrow.LocalEscrowStore
import com.x2f.demo.core.network.TakeOfferDto
import com.x2f.demo.core.network.TakeOfferRequest
import com.x2f.demo.core.network.TradeViewDto
import com.x2f.demo.core.security.normalizeTradeCode
import java.math.BigInteger

/*
 * The pure half of the live trade start (Track 6, slice 1): what the take sends, what the device checks
 * in the take's answer before it records anything, and the trade-view check the web escrow runtime runs
 * before it makes a trade identity. Ports, 1:1:
 *
 *  - apps/web/src/screens/quote/Quote.tsx `startTake` / `confirmed` (the body and the confirmed record),
 *  - apps/web/src/screens/quote/useTake.tsx (`lockedWithinQuote`, the lien / owed-fee mismatch refusal,
 *    the deal's maximum re-worked at the locked rate),
 *  - apps/web/src/screens/quote/api.ts `takeOffer` (strict parse of the answer),
 *  - packages/trade/src/money.ts `fiatCents` and offerRange.ts `tradeFiatLimits`,
 *  - apps/web/src/escrow/runtime.ts `validConfirmed` (LocalEscrowStore.validConfirmed) and `viewMatches`
 *    plus the take-amount check in `run()`.
 *
 * Every figure is a [BigInteger] (the web's bigint): never a Double, never a Long that could overflow.
 */

/** Atomic units per XMR (money.ts ATOMIC_PER_XMR). */
val ATOMIC_PER_XMR: BigInteger = BigInteger.TEN.pow(12)

/** The largest move between the quoted rate and the one that locked: 0.5% (5 per mille), as the server allows. */
private val TOLERANCE_PER_MILLE: BigInteger = BigInteger.valueOf(5)
private val THOUSAND: BigInteger = BigInteger.valueOf(1000)
private val TWO: BigInteger = BigInteger.valueOf(2)

/** The gift-card terms version a taker ticks (packages/trade/src/giftCards.ts GIFT_CARD_TERMS_VERSION). */
const val GIFT_CARD_TERMS_VERSION = "gift-card-terms-unsigned-1"

/** n / d rounded half up, for n >= 0 and d > 0 (money.ts divHalfUp). */
private fun divHalfUp(n: BigInteger, d: BigInteger): BigInteger = (n * TWO + d) / (d * TWO)

/** Fiat value of [atomic] at [centsPerXmr], in minor units, rounded half up (money.ts `fiatCents`). */
fun fiatCentsOf(atomic: BigInteger, centsPerXmr: BigInteger): BigInteger {
    require(centsPerXmr.signum() > 0) { "price must be positive" }
    require(atomic.signum() >= 0) { "amount must not be negative" }
    return divHalfUp(atomic * centsPerXmr, ATOMIC_PER_XMR)
}

/** An offer's range in the poster's unit (offerRange.ts `OfferRange`): atomic units for `xmr`, minor units for `fiat`. */
data class OfferRange(val unit: String, val min: BigInteger, val max: BigInteger) {
    init {
        require(unit == UNIT_XMR || unit == UNIT_FIAT) { "unknown unit" }
        require(min.signum() > 0 && max >= min) { "bad range" }
    }

    companion object {
        const val UNIT_XMR = "xmr"
        const val UNIT_FIAT = "fiat"
    }
}

/**
 * offerRange.ts `tradeFiatLimits(r, rate).maxFiatCents`: a fiat range's own maximum; an XMR range's
 * converted at [centsPerXmr], never below the (at least one minor unit) minimum.
 */
fun tradeMaxFiatCents(range: OfferRange, centsPerXmr: BigInteger): BigInteger {
    if (range.unit == OfferRange.UNIT_FIAT) return range.max
    val lo = fiatCentsOf(range.min, centsPerXmr)
    val min = if (lo.signum() > 0) lo else BigInteger.ONE
    val hi = fiatCentsOf(range.max, centsPerXmr)
    return if (hi > min) hi else min
}

/** useTake.tsx `lockedWithinQuote`: the rate that locked is within 0.5% of the quoted one (the server's own bound). */
fun lockedWithinQuote(quoted: BigInteger, locked: BigInteger): Boolean {
    val diff = (quoted - locked).abs()
    return diff * THOUSAND <= locked * TOLERANCE_PER_MILLE
}

/** The taker's side on an ad of [adSide]: the taker of a sell ad buys, of a buy ad sells. Null for anything else. */
fun takerRoleOf(adSide: String): String? = when (adSide) {
    "sell" -> "buyer"
    "buy" -> "seller"
    else -> null
}

/** Who posted an ad of [adSide] (money.ts `posterRole`). Null for anything else. */
fun posterRoleOf(adSide: String): String? = when (adSide) {
    "sell" -> "seller"
    "buy" -> "buyer"
    else -> null
}

/**
 * What the quote showed and the person tapped Trade on (web Quote.tsx `ok`, the picked wallet, and the
 * accepted lien / owed-fee previews). [toString] never shows the wallet address.
 */
data class TakeQuote(
    val offerId: String,
    /** The ad's side, `sell` | `buy` (the offer card's `side`). */
    val adSide: String,
    val amountAtomic: BigInteger,
    /** The quoted rate; it only detects a move: the server locks its own. */
    val centsPerXmr: BigInteger,
    /** fiatCents(amountAtomic, centsPerXmr), as shown. */
    val fiatCents: BigInteger,
    val methodId: String,
    val currency: String,
    /** The range the quote priced (the band's, else the offer's own). */
    val range: OfferRange,
    /** The offer's method is a gift card (`GET /v1/methods` `giftCard`) and the terms were ticked. */
    val giftCard: Boolean,
    /** The lien figure the quote showed and the taker accepted: the buyer's recovery or the seller's extra; 0 none. */
    val lienAccepted: BigInteger,
    /** The fee owed from an earlier trade that the quote showed and the taker accepted; 0 none. */
    val feeOwedAccepted: BigInteger,
    /** The picked wallet's id (`GET /v1/wallets`). */
    val walletId: String,
    /** The picked wallet's full address: the buyer's payout or the seller's refund. */
    val walletAddress: String,
) {
    override fun toString(): String =
        "TakeQuote(offerId=$offerId, adSide=$adSide, amountAtomic=$amountAtomic, centsPerXmr=$centsPerXmr, currency=$currency)"
}

private val UUID = Regex("^[0-9a-f]{8}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{12}$")
private val CURRENCY = Regex("^[A-Z]{3}$")
private const val MAX_FIGURE_DIGITS = 30
private val DIGITS = Regex("^[0-9]{1,$MAX_FIGURE_DIGITS}$")
private const val MAX_ADDRESS = 256

/**
 * Why [q] cannot be taken as it stands, or null when it can. The server refuses the same shapes with
 * 400 (trades/take.ts `parseTake`); the device refuses them first so a bad quote never reaches it, and
 * so the confirmed record it would write is well formed (LocalEscrowStore.validConfirmed).
 */
fun takeQuoteProblem(q: TakeQuote): String? = when {
    takerRoleOf(q.adSide) == null -> "bad-side"
    q.offerId.isEmpty() || q.offerId.length > 128 -> "bad-offer"
    q.amountAtomic.signum() <= 0 || q.centsPerXmr.signum() <= 0 || q.fiatCents.signum() <= 0 -> "bad-amount"
    q.amountAtomic.toString().length > 30 || q.centsPerXmr.toString().length > 20 || q.fiatCents.toString().length > 18 -> "bad-amount"
    // The total sent is the one the quote showed at the quoted rate (OD-5).
    fiatCentsOf(q.amountAtomic, q.centsPerXmr) != q.fiatCents -> "bad-total"
    q.methodId.isEmpty() || q.methodId.length > 64 -> "bad-method"
    !CURRENCY.matches(q.currency) -> "bad-currency"
    q.lienAccepted.signum() < 0 || q.feeOwedAccepted.signum() < 0 -> "bad-figure"
    // The answer's figures parse to at most 30 digits ([DIGITS], LocalEscrowStore POSITIVE); the server
    // accepts 31, so a longer figure would create a trade this device then refuses to record.
    q.lienAccepted.toString().length > MAX_FIGURE_DIGITS || q.feeOwedAccepted.toString().length > MAX_FIGURE_DIGITS -> "bad-figure"
    !UUID.matches(q.walletId) -> "bad-wallet"
    q.walletAddress.isEmpty() || q.walletAddress.length > MAX_ADDRESS || q.walletAddress.trim() != q.walletAddress -> "bad-wallet"
    else -> null
}

/**
 * The take's body, exactly as the web sends it for a signed-in taker (Quote.tsx `startTake` + useTake.tsx
 * `{ ...a.quote, walletId }`): a buying taker sends its lien recovery and owed fee, a selling taker the
 * seller's extra and owed fee, each `"0"` for none; `giftCardTerms` only on a gift-card offer.
 */
fun takeRequestOf(q: TakeQuote): TakeOfferRequest {
    val buying = takerRoleOf(q.adSide) == "buyer"
    return TakeOfferRequest(
        amountAtomic = q.amountAtomic.toString(),
        centsPerXmr = q.centsPerXmr.toString(),
        fiatCents = q.fiatCents.toString(),
        methodId = q.methodId,
        currency = q.currency,
        lienRecoveryAtomic = if (buying) q.lienAccepted.toString() else null,
        sellerLienRecoveryAtomic = if (buying) null else q.lienAccepted.toString(),
        buyerFeeOwedAtomic = if (buying) q.feeOwedAccepted.toString() else null,
        sellerFeeOwedAtomic = if (buying) null else q.feeOwedAccepted.toString(),
        giftCardTerms = if (q.giftCard) GIFT_CARD_TERMS_VERSION else null,
        walletId = q.walletId,
    )
}

/** The take's answer, judged before anything is recorded. */
sealed interface TakeLock {
    /** The trade to record: what the person confirmed, at the rate that locked. */
    data class Locked(val record: ConfirmedTradeRecord) : TakeLock

    /**
     * Nothing is recorded. [reason]: `bad-answer` (a field missing or malformed, or not a trade code),
     * `locked-rate` (the locked rate is more than 0.5% from the quote: web LockedRateError),
     * `figures-changed` (a lien recovery or owed fee other than the one accepted: web LienRecoveryMismatchError).
     */
    data class Refused(val reason: String) : TakeLock
}

private fun figure(s: String?): BigInteger? = if (s != null && DIGITS.matches(s)) BigInteger(s) else null

/**
 * useTake.tsx's success branch over api.ts `takeOffer`'s strict parse: the locked rate within 0.5% of the
 * quote; each side's lien and owed-fee figure exactly the accepted one (none: none, so an unasked
 * reservation is refused); the deal's maximum the band's at the locked rate, clamped to the take's
 * growth ceiling and never above what the person saw at that rate. Pure: records nothing.
 */
fun lockTaken(q: TakeQuote, taken: TakeOfferDto): TakeLock {
    val bad = TakeLock.Refused("bad-answer")
    val role = takerRoleOf(q.adSide) ?: return bad
    val poster = posterRoleOf(q.adSide) ?: return bad
    val code = normalizeTradeCode(taken.code) ?: return bad
    val locked = figure(taken.centsPerXmr)?.takeIf { it.signum() > 0 } ?: return bad
    figure(taken.fiatCents) ?: return bad
    val ceiling = figure(taken.maxFiatCents) ?: return bad
    // An optional figure that is present must be well formed (api.ts `big`): a garbled one is not "none".
    val optional = listOf(taken.lienRecoveryAtomic, taken.sellerLienRecoveryAtomic, taken.buyerFeeOwedAtomic, taken.sellerFeeOwedAtomic)
    if (optional.any { it != null && figure(it) == null }) return bad
    fun orZero(s: String?): BigInteger = figure(s) ?: BigInteger.ZERO

    if (!lockedWithinQuote(q.centsPerXmr, locked)) return TakeLock.Refused("locked-rate")
    val figuresMatch = if (role == "buyer") {
        orZero(taken.lienRecoveryAtomic) == q.lienAccepted && orZero(taken.buyerFeeOwedAtomic) == q.feeOwedAccepted
    } else {
        orZero(taken.sellerLienRecoveryAtomic) == q.lienAccepted && orZero(taken.sellerFeeOwedAtomic) == q.feeOwedAccepted
    }
    if (!figuresMatch) return TakeLock.Refused("figures-changed")

    val seenMax = tradeMaxFiatCents(q.range, locked)
    val maxFiat = if (ceiling < seenMax) ceiling else seenMax
    fun positive(v: BigInteger): String? = if (v.signum() > 0) v.toString() else null
    val record = ConfirmedTradeRecord(
        code = code,
        role = role,
        ownAddress = q.walletAddress,
        deal = ConfirmedDealRecord(
            poster = poster,
            takeAmountAtomic = q.amountAtomic.toString(),
            currency = q.currency,
            centsPerXmr = locked.toString(),
            maxFiatCents = maxFiat.toString(),
        ),
        lienRecoveryAtomic = if (role == "buyer") positive(q.lienAccepted) else null,
        sellerLienRecoveryAtomic = if (role == "seller") positive(q.lienAccepted) else null,
        buyerFeeOwedAtomic = if (role == "buyer") positive(q.feeOwedAccepted) else null,
        sellerFeeOwedAtomic = if (role == "seller") positive(q.feeOwedAccepted) else null,
    )
    return if (LocalEscrowStore.validConfirmed(record)) TakeLock.Locked(record) else bad
}

/**
 * runtime.ts `viewMatches` plus `view.amountAtomic === c.deal.takeAmountAtomic`: the API's new trade
 * agrees with what this device confirmed (role, poster, currency, locked rate, maximum, and the amount at
 * take), or nothing is made, registered or signed (`deal-mismatch`). Figures compare as numbers.
 */
fun tradeViewMatches(view: TradeViewDto, c: ConfirmedTradeRecord): Boolean {
    fun same(a: String, b: String): Boolean {
        val x = figure(a) ?: return false
        val y = figure(b) ?: return false
        return x == y
    }
    return normalizeTradeCode(view.code) == c.code &&
        view.role == c.role &&
        view.poster == c.deal.poster &&
        view.lockedRate.currency == c.deal.currency &&
        same(view.lockedRate.centsPerXmr, c.deal.centsPerXmr) &&
        same(view.maxFiatCents, c.deal.maxFiatCents) &&
        same(view.amountAtomic, c.deal.takeAmountAtomic)
}

/** The last 6 characters of an address, as the web shows a wallet (ui/addressEnd.ts). */
fun addressEnd(address: String): String = if (address.length <= 6) address else address.takeLast(6)
