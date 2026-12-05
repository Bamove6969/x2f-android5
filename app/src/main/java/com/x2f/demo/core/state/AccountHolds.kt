package com.x2f.demo.core.state

import com.x2f.demo.core.network.X2fApiEndpoints
import com.x2f.demo.core.network.X2fApiException
import com.x2f.demo.model.DemoRoute
import kotlinx.coroutines.CancellationException
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import java.math.BigInteger
import java.time.OffsetDateTime

/*
 * The account's holds, as the web's notices show them (gaps row 5):
 *
 * - AccountFrozen.tsx (D-013..D-016): a moderator froze trading on the account (GET /v1/account/freeze). Opened
 *   once per freeze after a login ([FrozenWatch]), never over a trade page.
 * - AccountBanned.tsx and api/ban.ts (Plan 4 Task 27, D-020; owner 28 Nov 2026 tiers): the bans in force
 *   (GET /v1/account/ban). Any 403 `banned` sends the person there (web api/client.ts), as X2fApiEndpoints'
 *   [X2fApiEndpoints.bannedSignals] does here. Three tiers: a Trade ban (L1), a Suspension with its reason, when
 *   it was implemented and when it lifts automatically (L2), a Lifetime ban (L3).
 *
 * Both read only what the server says about the person's own account; neither changes anything.
 */

// ------------------------------------------------------------------------------------------------- freeze

/** AccountFrozen.tsx `FrozenState`: when the freeze started and the dispute it came from (this account's side). */
data class FrozenState(val since: String, val dispute: FrozenDispute)

data class FrozenDispute(
    val code: String,
    /** The dispute's own incident ID as the API stores it; null when the API gives none (no ID shown). */
    val incidentId: String?,
    val selling: Boolean,
    val amountAtomic: String,
    val counterparty: String,
)

private val AMOUNT = Regex("^[1-9][0-9]{0,30}$")

private fun JsonObject.text(k: String): String? = (this[k] as? JsonPrimitive)?.takeIf { it.isString && it.content.isNotEmpty() }?.content
private fun moment(s: String?): Boolean = s != null && runCatching { OffsetDateTime.parse(s) }.isSuccess

/**
 * AccountFrozen.tsx `parseFreeze`: the oldest active freeze that still names its dispute (a freeze whose trade
 * record is gone, `dispute: null`, is skipped). Null when the account is not frozen, and for anything malformed.
 */
fun parseFreeze(raw: JsonElement?): FrozenState? {
    val list = (raw as? JsonObject)?.get("freezes") as? JsonArray ?: return null
    for (f in list) {
        val o = f as? JsonObject ?: return null
        val since = (o["since"] as? JsonPrimitive)?.takeIf { it.isString }?.content
        if (!moment(since)) return null
        val d = o["dispute"]
        if (d is JsonNull) continue
        val dispute = d as? JsonObject ?: return null
        val code = dispute.text("code") ?: return null
        val counterparty = dispute.text("counterparty") ?: return null
        val amount = (dispute["amountAtomic"] as? JsonPrimitive)?.takeIf { it.isString && AMOUNT.matches(it.content) }?.content ?: return null
        val side = (dispute["side"] as? JsonPrimitive)?.takeIf { it.isString }?.content
        if (side != "buyer" && side != "seller") return null
        val incident = dispute["incidentId"]
        val incidentId = when {
            incident is JsonNull -> null
            else -> dispute.text("incidentId") ?: return null
        }
        return FrozenState(since!!, FrozenDispute(code, incidentId, side == "seller", amount, counterparty))
    }
    return null
}

/** AccountFrozen.tsx's words. COPY-UNSIGNED */
object FrozenCopy {
    const val PAGE = "Account frozen"
    const val CHIP = "Trading frozen"
    const val TITLE = "A moderator froze trading on your account"
    const val LEAD = "Open your dispute to see what you need to do to get it back."
    const val SINCE = "Frozen since"
    const val ENDS = "Ends"
    const val ENDS_VALUE = "When a moderator lifts it"
    const val DISPUTE = "Dispute"
    const val WORKS_TITLE = "What still works"
    val WORKS = listOf(
        "You can log in and use your wallets.",
        "You can chat in your dispute. When you've done what the moderator asks, tell them there and they'll check and lift the freeze.",
        "Trades you already started carry on.",
        "Your XMR isn't affected. Your wallet keys are on your device, so no one can freeze your coins.",
    )
    const val PAUSED_TITLE = "Paused until it's lifted"
    val PAUSED = listOf("Starting or joining new trades.", "Posting offers. Your offers are hidden for now.")
    const val GO = "Go to your dispute"
    const val NOT_NOW = "Not now"
    const val CLOSE = "Close"

    /** The Dispute row: "#ABC123456 · Selling 0.500000 XMR to bob" (no ID when the API gives none). */
    fun disputeLine(d: FrozenDispute): String {
        val id = d.incidentId?.let { "#$it · " } ?: ""
        val amount = formatXmr(BigInteger(d.amountAtomic))
        return if (d.selling) "${id}Selling $amount XMR to ${d.counterparty}" else "${id}Buying $amount XMR from ${d.counterparty}"
    }
}

/**
 * AccountFrozen.tsx `stayOn`: the pages the watch never leaves, the notice and every trade page (the room, its chat
 * and dispute, where the frozen person may still have to pay or release). My trades is one here too: on a wide
 * screen it shows the open room beside the list (AdaptiveTwoPane).
 */
fun frozenWatchStaysOn(route: DemoRoute): Boolean = route in FROZEN_STAY_ON

private val FROZEN_STAY_ON = setOf(
    DemoRoute.ACCOUNT_FROZEN,
    DemoRoute.MY_TRADES,
    DemoRoute.TRADE_ROOM,
    DemoRoute.TRADE_FUND,
    DemoRoute.BUYER_PAY,
    DemoRoute.BUYER_PAID_WAITING,
    DemoRoute.WARN_PAID,
    DemoRoute.SELLER_CONFIRM,
    DemoRoute.WARN_RELEASE,
    DemoRoute.CANCEL_REQUEST,
    DemoRoute.SELLER_REFUND,
    DemoRoute.DISPUTE_OPEN,
    DemoRoute.DISPUTE_ROOM,
    DemoRoute.DISPUTE_RULING,
    DemoRoute.APPEAL_NOTICE,
)

/**
 * AccountFrozen.tsx `FrozenWatch`: after a login (the account owner's signed-in session), reads the frozen state
 * once ([check]) and, when the account is frozen and this freeze's notice has not been opened in this process,
 * calls [open]. Never over a trade page: the notice then waits and opens on the first route that is not one
 * ([onRoute]). [shown] is the freezes (`since`) already opened, kept in memory only (the web's sessionStorage).
 */
class FrozenWatch(
    private val load: suspend () -> FrozenState?,
    private val shown: MutableSet<String>,
    private val open: () -> Unit,
) {
    /** The frozen state read, not yet shown because the person was on a trade page. */
    var waiting: FrozenState? = null
        private set

    suspend fun check(at: () -> DemoRoute) {
        val s = try {
            load()
        } catch (e: CancellationException) {
            throw e
        } catch (_: Exception) {
            null
        } ?: return
        if (s.since in shown) return
        if (frozenWatchStaysOn(at())) {
            waiting = s
            return
        }
        shown += s.since
        open()
    }

    fun onRoute(route: DemoRoute) {
        val w = waiting ?: return
        if (frozenWatchStaysOn(route)) return
        waiting = null
        if (w.since in shown) return
        shown += w.since
        open()
    }
}

/** The freezes whose notice this process has opened (the web's per-tab sessionStorage; never on disk). */
object FrozenShown {
    val since: MutableSet<String> = java.util.Collections.synchronizedSet(mutableSetOf())
}

// ------------------------------------------------------------------------------------------------- bans

/** banNotice.ts `BanTier`: read from the ban's kind and end (no field of its own). */
enum class BanTier { TRADE, SUSPENSION, LIFETIME }

/** api/ban.ts `BanInForce`. */
data class BanInForce(
    /** `trade` or `site` (an unknown kind reads as `site`: a notice is then shown). */
    val kind: String,
    /** The general reason; null when this app does not know the code (a generic line). */
    val reasonCode: String?,
    /** The end; null when there is none ([permanent]) or it could not be read (not [permanent]). */
    val until: String?,
    val permanent: Boolean,
    /** When the ban was placed; null from an older API or when it does not read. */
    val implementedAt: String? = null,
)

data class BanUnfinished(val code: String, val dispute: Boolean)

data class BanContacts(val moderatorUrl: String?, val matrixUrl: String?, val telegramUrl: String?)

/** api/ban.ts `BanNotice`. */
data class BanNotice(val bans: List<BanInForce>, val unfinished: List<BanUnfinished>?, val contacts: BanContacts)

private val ISO_START = Regex("^\\d{4}-\\d{2}-\\d{2}T")
private fun isoTime(v: JsonElement?): String? =
    (v as? JsonPrimitive)?.takeIf { it.isString && ISO_START.containsMatchIn(it.content) && moment(it.content) }?.content
private fun link(v: JsonElement?): String? = (v as? JsonPrimitive)?.takeIf { it.isString && it.content.isNotEmpty() }?.content

/** A `bans` entry with nothing readable: a generic site ban, no reason, its end not known here. */
private val UNREADABLE_BAN = BanInForce(kind = "site", reasonCode = null, until = null, permanent = false)

/**
 * api/ban.ts `parseBan`: never drops a ban for a field it cannot read (an empty notice would send the person home,
 * where the next 403 `banned` sends them back). An unknown kind is a site ban; an unknown reason is null; only an
 * explicit null `until` is "no end" (permanent), anything else unreadable is an end not known here.
 */
private fun parseBan(raw: JsonElement): BanInForce {
    val b = raw as? JsonObject ?: return UNREADABLE_BAN
    val kind = if ((b["kind"] as? JsonPrimitive)?.takeIf { it.isString }?.content == "trade") "trade" else "site"
    val reason = (b["reasonCode"] as? JsonPrimitive)?.takeIf { it.isString }?.content?.takeIf { it in BAN_REASON_TEXT }
    val permanent = b["until"] is JsonNull
    val until = if (permanent) null else isoTime(b["until"])
    return BanInForce(kind, reason, until, permanent, isoTime(b["implementedAt"]))
}

/** api/ban.ts `parseBanNotice`: every `bans` entry kept, read as above. */
fun parseBanNotice(raw: JsonElement?): BanNotice {
    val r = raw as? JsonObject ?: JsonObject(emptyMap())
    val bans = (r["bans"] as? JsonArray)?.map(::parseBan).orEmpty()
    val c = r["contacts"] as? JsonObject
    val unfinished = (r["unfinished"] as? JsonArray)?.mapNotNull { u ->
        val x = u as? JsonObject ?: return@mapNotNull null
        val code = (x["code"] as? JsonPrimitive)?.takeIf { it.isString }?.content ?: return@mapNotNull null
        BanUnfinished(code, (x["dispute"] as? JsonPrimitive)?.takeIf { !it.isString }?.content == "true")
    }
    return BanNotice(bans, unfinished, BanContacts(link(c?.get("moderatorUrl")), link(c?.get("matrixUrl")), link(c?.get("telegramUrl"))))
}

/** banNotice.ts `banTier`: a site ban with an end not known here (not permanent) is a suspension. */
fun banTier(b: BanInForce): BanTier = when {
    b.kind == "trade" -> BanTier.TRADE
    b.until == null && b.permanent -> BanTier.LIFETIME
    else -> BanTier.SUSPENSION
}

/** banNotice.ts's words (and AccountBanned.tsx's). COPY-UNSIGNED */
object BanCopy {
    data class Tier(val page: String, val chip: String, val title: String, val lead: String, val means: String)

    const val NOTICE_LEAD =
        "We're sorry, but your account has been banned. If you feel this has been done in error, please reach out to a moderator and ask to speak to a moderator for further details."
    const val SUSPENSION_LEAD =
        "We're sorry, but your account has been suspended. If you feel this has been done in error, please reach out to a moderator and ask to speak to a moderator for further details."

    fun tier(t: BanTier): Tier = when (t) {
        BanTier.TRADE -> Tier(
            "Trade ban", "Trade ban", "Your account has been banned from trading", NOTICE_LEAD,
            "You can't start or accept new trades. Trades you already started carry on, and you can still log in, look at offers and use your wallets.",
        )
        BanTier.SUSPENSION -> Tier(
            "Account suspended", "Suspension", "Your account has been suspended", SUSPENSION_LEAD,
            "You can't use X2F until the suspension is lifted. You can still finish trades and disputes that are already under way.",
        )
        BanTier.LIFETIME -> Tier(
            "Account banned", "Lifetime ban", "Your account has been permanently banned", NOTICE_LEAD,
            "This ban is permanent: you can't use X2F again. You can still finish trades and disputes that are already under way.",
        )
    }

    const val REASON_UNKNOWN = "Ask a moderator for the details"
    const val END_UNKNOWN = "Ask a moderator for the end date"
    const val REASON_LABEL = "Reason"
    const val IMPLEMENTED = "Implemented"
    const val UNFINISHED_LEAD = "You can still finish these:"

    fun endLabel(t: BanTier): String = if (t == BanTier.SUSPENSION) "Lifted automatically" else "Ends"

    fun reasonText(code: String?): String = code?.let { BAN_REASON_TEXT[it] } ?: REASON_UNKNOWN

    /** "Permanent", the end not known here, or the exact end. */
    fun endText(b: BanInForce): String {
        val until = b.until ?: return if (b.permanent) "Permanent" else END_UNKNOWN
        return if (banTier(b) == BanTier.SUSPENSION) {
            "Your suspension will be lifted automatically on ${formatDateTimeUtc(until)}."
        } else {
            "Your trade ban ends on ${formatDateTimeUtc(until)}."
        }
    }

    /** AccountBanned.tsx `tradeBanAfterText`: a trade ban that outlasts the suspension shown. */
    fun tradeBanAfter(until: String?): String = if (until == null) {
        "After the suspension is lifted, your trade ban continues for good, so new trades stay off."
    } else {
        "After the suspension is lifted, your trade ban continues until ${formatDateTimeUtc(until)}, so new trades stay off until then."
    }

    fun unfinishedLabel(u: BanUnfinished): String = if (u.dispute) "Dispute on trade ${u.code}" else "Trade ${u.code}"
}

/** What AccountBanned.tsx shows from a [BanNotice] with at least one ban. */
data class BanView(
    val ban: BanInForce,
    val tier: BanTier,
    /** A trade ban standing with the suspension shown and ending later (or never): it outlasts it. */
    val tradeAfter: BanInForce?,
    /** Under a site ban, the trades still to finish. */
    val unfinished: List<BanUnfinished>,
    /** The moderator contacts, as (label, https URL). */
    val links: List<Pair<String, String>>,
)

private fun instant(s: String): Long? = runCatching { OffsetDateTime.parse(s).toInstant().toEpochMilli() }.getOrNull()

/** Only a web address is opened from the notice (the owner's Settings hold them; anything else is left out). */
private fun webLink(u: String?): String? = u?.takeIf { it.startsWith("https://") || it.startsWith("http://") }

/** AccountBanned.tsx's reading of [notice]; null when there is no ban (the route then goes home). */
fun banViewOf(notice: BanNotice): BanView? {
    val ban = notice.bans.firstOrNull { it.kind == "site" } ?: notice.bans.firstOrNull() ?: return null
    val site = ban.kind == "site"
    val tier = banTier(ban)
    val trade = if (site) notice.bans.firstOrNull { it.kind == "trade" } else null
    val banEnd = ban.until?.let(::instant)
    val tradeAfter = trade?.takeIf {
        tier == BanTier.SUSPENSION && banEnd != null &&
            (it.permanent || (it.until?.let(::instant)?.let { t -> t > banEnd } == true))
    }
    val c = notice.contacts
    val links = buildList {
        webLink(c.matrixUrl)?.let { add("Matrix" to it) }
        webLink(c.telegramUrl)?.let { add("Telegram" to it) }
        if (c.matrixUrl == null && c.telegramUrl == null) webLink(c.moderatorUrl)?.let { add("Contact a moderator" to it) }
    }
    return BanView(ban, tier, tradeAfter, if (site) notice.unfinished.orEmpty() else emptyList(), links)
}

// ------------------------------------------------------------------------------------------------- api

/** What the notices read (a fake in tests; [asAccountHoldsApi] in production). */
interface AccountHoldsApi {
    /** The frozen state; null when not frozen. Throws on a failed call. */
    suspend fun freeze(): FrozenState?

    /** The bans in force. Throws on a failed call. */
    suspend fun ban(): BanNotice
}

fun X2fApiEndpoints.asAccountHoldsApi(): AccountHoldsApi {
    val api = this
    return object : AccountHoldsApi {
        override suspend fun freeze() = parseFreeze(api.disputes.freezes())
        override suspend fun ban() = parseBanNotice(api.account.ban())
    }
}

/** web api/client.ts: a 403 `banned` from any trader route shows the ban notice. */
fun isBannedRefusal(e: X2fApiException): Boolean = e.status == 403 && e.error.code == "banned"
