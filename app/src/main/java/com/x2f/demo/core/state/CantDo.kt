package com.x2f.demo.core.state

import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.JsonNull
import java.math.BigInteger
import java.time.Instant

/*
 * The "can't do that" refusals (web ui/cantDoCodes.ts and ui/CantDoThat.tsx, Plan 5 Task 21): which error
 * codes are X2F's own rule stopping this person (shown in [CantDoThat][com.x2f.demo.ui.components.CantDoThat]
 * with the owner's feedback line), the popup's titles, and the words a take refusal carries (a trade ban's
 * reason and end, the minimum trade size). Faults, a moved price and the trade's own state are not refusals.
 */

/** cantDoCodes.ts `CANT_DO_CODES`, in its order (a test checks it against the web's list). */
val CANT_DO_CODES: List<String> = listOf(
    "starter-limit", "account-limit", "not-enough-trades", "own-offer", "already-waiting", "offer-busy",
    "launch-cap", "below-min-trade", "trading-hold", "too-many-offers", "security-key-limit", "login-name-set",
    "last-login-method", "methods-minimum", "second-method-required", "method-not-allowed", "account-disabled",
    "approval-unavailable", "too-many-notes", "too-soon", "no-extensions-left", "cannot-block", "too-many-devices",
    "too-many-approvals", "owner-only", "forbidden", "too-many-members", "member-cannot-sign",
    "release-needs-trade-keys", "fund-needs-trade-keys", "trade-access-ended", "outside-trade-band",
    "past-working-hours", "not-vendor", "vendor-needs-key", "review-pending", "lien", "trade-ban",
    "outside-login-hours", "not-live", "site-claimed", "fingerprint-claimed", "too-many-tickets",
    "too-many-proofs", "trade-open", "dispute-open", "appeal-window", "refund-dispute-window", "team-not-empty",
)

private val CANT_DO_SET = CANT_DO_CODES.toHashSet()

/** cantDoCodes.ts `isCantDoCode`. */
fun isCantDoCode(code: String?): Boolean = code != null && code in CANT_DO_SET

private val FEEDBACK_FROM = Regex("^[a-z0-9-]{1,40}$")

/** cantDoCodes.ts `feedbackHref`: the form's address for a refusal code (an unusable code is left off). */
fun feedbackHref(from: String?): String = if (from != null && FEEDBACK_FROM.matches(from)) "/feedback?from=$from" else "/feedback"

/** CantDoThat's titles on the screens Android shows refusals on (cantDoCodes.ts `CANT_DO_TITLE`). COPY-UNSIGNED */
object CantDoTitle {
    const val TAKE = "This trade can't start"
    const val BLOCK = "You can't block this trader"
    const val TRADE_BAN = "You can't trade right now"
    const val COMPROMISED = "This report can't be sent yet"
}

/** takeErrors.ts `TAKE_CANT_TITLE`. */
const val TAKE_CANT_TITLE = CantDoTitle.TAKE

/** CantDoThat.tsx `CANT_DO_DEFAULT_TITLE`: the board's title when a refusal gives none. */
const val CANT_DO_DEFAULT_TITLE = "You can't do that yet"

/** A sentence split around its one linked word. */
data class LinkedLine(val before: String, val link: String, val after: String)

/** CantDoThat.tsx `FEEDBACK_LINE`: the owner's sentence, "feedback" linking to the form. */
val FEEDBACK_LINE = LinkedLine("If you feel this feature can be improved please leave ", "feedback", "")

/** cantDoCodes.ts `TRADE_BAN_CODE`. */
const val TRADE_BAN_CODE = "trade-ban"

/** cantDoCodes.ts `TRADE_BAN_NOTICE_LINE`: a trade ban's line in place of the feedback line. COPY-UNSIGNED */
val TRADE_BAN_NOTICE_LINE = LinkedLine("Think this is a mistake? See your ", "ban notice", " to reach a moderator.")

/** cantDoCodes.ts `BAN_NOTICE_PATH`. */
const val BAN_NOTICE_PATH = "/account/banned"

/** cantDoCodes.ts `REVIEW_PENDING_CODE`: the rate-first gate's code. */
const val REVIEW_PENDING_CODE = "review-pending"

/** cantDoCodes.ts `CANNOT_BLOCK_CODE`. */
const val CANNOT_BLOCK_CODE = "cannot-block"

/** cantDoCodes.ts `RATE_FIRST`: the rate-first sheet and the line left on the quote once it is closed. COPY-UNSIGNED */
object RateFirstCopy {
    const val TITLE = "Rate your last trade to continue"
    const val BODY = "Each completed trade needs a rating, or a tap on Skip review, before your next trade starts."
    const val INLINE = "Rate your last trade, or skip rating it, before you start a new one."
    fun count(n: Int): String = "$n trades to rate"
}

/**
 * What a CantDoThat popup shows (CantDoThat.tsx's props). [banNotice] is take and post only: a [TRADE_BAN_CODE]
 * refusal then gets the ban's title and the ban-notice line whatever title the screen passed.
 */
data class CantDoSheet(val title: String?, val body: String, val from: String, val banNotice: Boolean = false) {
    val tradeBan: Boolean get() = banNotice && from == TRADE_BAN_CODE
    val shownTitle: String get() = if (tradeBan) CantDoTitle.TRADE_BAN else title ?: CANT_DO_DEFAULT_TITLE

    /** The line under the message: the ban-notice line for a trade ban, else the feedback line. */
    val line: LinkedLine get() = if (tradeBan) TRADE_BAN_NOTICE_LINE else FEEDBACK_LINE

    /** Where [line]'s link goes. */
    val lineHref: String get() = if (tradeBan) BAN_NOTICE_PATH else feedbackHref(from)
}

// ----------------------------------------------------------------------------------------- trade ban

/** @x2f/trade banNotice.ts `BAN_REASON_TEXT`: the general reasons a ban shows. COPY-UNSIGNED */
val BAN_REASON_TEXT: Map<String, String> = linkedMapOf(
    "terms" to "Breaking the Terms of Service",
    "trade-problems" to "Problems in trades",
    "abuse" to "Abuse of other traders",
    "account-security" to "Account security",
)

/** cantDoCodes.ts `TRADE_BAN_TEXT`: a trade ban whose refusal carries no reason or end. COPY-UNSIGNED */
const val TRADE_BAN_TEXT = "Your account is banned from trading for now. Trades you already started carry on."

/** What a 409 `trade-ban` carries: the general reason and the end (null: lifetime). */
data class TradeBan(val reasonCode: String, val until: String?)

private val ISO_MS = Regex("^\\d{4}-\\d{2}-\\d{2}T\\d{2}:\\d{2}:\\d{2}\\.\\d{3}Z$")

/** cantDoCodes.ts `tradeBanOf`: the ban in a refusal's extra fields, or null when the API sent none (or nonsense). */
fun tradeBanOf(extra: JsonObject): TradeBan? {
    val reason = (extra["reasonCode"] as? JsonPrimitive)?.takeIf { it.isString }?.content ?: return null
    if (reason !in BAN_REASON_TEXT) return null
    val until = extra["until"]
    if (until == null) return null
    if (until is JsonNull) return TradeBan(reason, null)
    val s = (until as? JsonPrimitive)?.takeIf { it.isString }?.content ?: return null
    if (!ISO_MS.matches(s) || runCatching { Instant.parse(s) }.isFailure) return null
    return TradeBan(reason, s)
}

/** cantDoCodes.ts `tradeBanText`: the trade-ban popup with the reason and the end, else the general words. */
fun tradeBanText(ban: TradeBan?): String {
    if (ban == null) return TRADE_BAN_TEXT
    val reason = "Reason: ${BAN_REASON_TEXT.getValue(ban.reasonCode)}. Trades you already started carry on."
    return if (ban.until == null) {
        "Your account is permanently banned from trading. $reason"
    } else {
        "Your account is banned from trading until ${formatDateTimeUtc(ban.until)}. $reason"
    }
}

// ----------------------------------------------------------------------------------------- the take's words

/** @x2f/trade limits.ts `LAUNCH_TRADE_CAP_USD_CENTS` (500_000) as cantDoCodes.ts `LAUNCH_CAP_TEXT` words. */
const val LAUNCH_CAP_TEXT = "$5,000"

private val MIN_ATOMIC = Regex("^[1-9]\\d{0,12}$")

/** cantDoCodes.ts `minTradeOf`: the minimum a 409 `below-min-trade` carries ("0.004 XMR"), or null. */
fun minTradeOf(extra: JsonObject): String? {
    val v = (extra["minAtomic"] as? JsonPrimitive)?.takeIf { it.isString }?.content ?: return null
    if (!MIN_ATOMIC.matches(v)) return null
    val n = BigInteger(v)
    if (n > BigInteger.TEN.pow(12)) return null
    return minTradeXmr(n)
}

/** cantDoCodes.ts `minTradeLine`. COPY-UNSIGNED */
private fun minTradeLine(min: String?): String =
    if (min == null) "This is below X2F's smallest trade size." else "The smallest trade on X2F is $min."

/** cantDoCodes.ts `teamCantDoText`, for the three codes a take can carry. */
private fun teamTakeText(code: String): String = when (code) {
    "owner-only" -> "Only the account owner can do this. Team members work on offers or trades, as their roles allow."
    "forbidden" -> "Your team role doesn't include this. The account owner can change your roles."
    else -> "Starting or accepting a trade stays on the account owner's device for now. Ask the account owner to do this step."
}

/** What [takeCantDoText] reads beside the code (cantDoCodes.ts's `o`). */
data class TakeCantDoFacts(
    val stageName: String?,
    val capText: String?,
    val maxOpen: Int?,
    val minTrades: Int,
    val ban: TradeBan? = null,
    val minTrade: String? = null,
)

/** cantDoCodes.ts `takeCantDoText`: what a take refused by a rule says (spec 2.3: only the caller's own stage and cap). */
fun takeCantDoText(code: String, o: TakeCantDoFacts): String = when (code) {
    "below-min-trade" -> "${minTradeLine(o.minTrade)} Enter a larger amount."
    "starter-limit" -> when {
        o.stageName == null -> "This trade is above a trading limit right now. Try a smaller amount or another offer."
        o.maxOpen != null -> "Your account is on ${o.stageName} limits: at most ${o.maxOpen} open ${if (o.maxOpen == 1) "trade" else "trades"} at once. Finish one first."
        else -> "Your account is on ${o.stageName} limits${o.capText?.let { " up to $it per trade" } ?: ""}. Try a smaller amount."
    }
    "account-limit" -> "Your account has a limit${o.capText?.let { " of $it" } ?: ""} per trade. Try a smaller amount."
    "launch-cap" -> "For now, one trade can be worth at most $LAUNCH_CAP_TEXT. Try a smaller amount."
    "own-offer" -> "This is your own offer."
    "not-enough-trades" -> "This offer needs at least ${o.minTrades} completed ${if (o.minTrades == 1) "trade" else "trades"}."
    "trading-hold" -> "Your account is on a trading hold while a dispute is open, so it cannot start trades."
    "lien" -> "Your account has a lien from a dispute, so it can't start trades until you pay back what the ruling says you owe."
    TRADE_BAN_CODE -> tradeBanText(o.ban)
    "already-waiting" -> "You already have a trade on this offer waiting to be funded."
    REVIEW_PENDING_CODE -> RateFirstCopy.INLINE
    "offer-busy" -> "This offer can't take more trades right now. Try again later or pick another offer."
    "member-cannot-sign", "forbidden", "owner-only" -> teamTakeText(code)
    else -> "Your account cannot start this trade right now."
}
