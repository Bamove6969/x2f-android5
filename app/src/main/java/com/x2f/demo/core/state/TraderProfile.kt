package com.x2f.demo.core.state

import com.x2f.demo.core.network.TraderSummaryDto
import com.x2f.demo.core.network.X2fApiEndpoints
import com.x2f.demo.core.network.X2fApiException
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.doubleOrNull
import java.math.RoundingMode
import java.text.DecimalFormat
import java.text.DecimalFormatSymbols
import java.time.Instant
import java.util.Locale

/*
 * A trader's profile with its reviews (web screens/profile/{api,Profile,profileCopy}.ts(x), Plan 5 Task 12), disputing a
 * review of me (screens/review/DisputeReview.tsx, Task 19), and the offer card's poster line (browse/OfferCard.tsx
 * `posterLine`). Reviews show month and year only and never who left them (P5-A10).
 */

/** profile/api.ts `PublicReview`. [id] and [disputable] come only on my own profile. */
data class PublicReview(
    val neutral: Boolean,
    /** 1-5, or null (Neutral). */
    val stars: Int?,
    val phrases: List<String>,
    val tradeBadges: List<String>,
    val note: String?,
    val method: String,
    /** Month and year only, "Mar 2026". */
    val age: String,
    /** Disputed and not decided yet ("Under review"). */
    val underReview: Boolean,
    val id: String? = null,
    val disputable: Boolean? = null,
)

data class ProfileStats(
    val completedTrades: Double,
    val positivePct: Double?,
    val ratedReviews: Double,
    val reviewCount: Double,
    val typicalMinutes: Double?,
    val disputesWon: Double,
    val disputesLost: Double,
)

data class ImportedVolume(val site: String, val overUsd: Double)

/** profile/api.ts `TraderProfile`. */
data class TraderProfile(
    val tradeTag: String,
    val self: Boolean,
    /** "YYYY-MM". */
    val memberSince: String,
    val online: Boolean,
    val lastSeenAt: String?,
    val stats: ProfileStats,
    val featuredBadges: List<String>,
    val moreBadges: List<String>,
    val pgpProtected: Boolean,
    val recordPublic: Boolean,
    /** The trader turned on Away; false from an API without it. */
    val away: Boolean,
    val tradedOverXmr: Double?,
    val imported: List<ImportedVolume>,
    val reviews: List<PublicReview>,
    val offers: Double,
)

class ProfileParseException(what: String) : IllegalArgumentException("profile: bad $what")

private fun bad(what: String): Nothing = throw ProfileParseException(what)

private fun JsonObject.str(k: String): String? = (this[k] as? JsonPrimitive)?.takeIf { it.isString }?.content
private fun JsonObject.bool(k: String): Boolean? = (this[k] as? JsonPrimitive)?.takeIf { !it.isString }?.booleanOrNull
private fun JsonObject.num(k: String): Double? = (this[k] as? JsonPrimitive)?.takeIf { !it.isString }?.doubleOrNull?.takeIf { it.isFinite() }
private fun JsonObject.isNull(k: String): Boolean = this[k] is JsonNull

/** A number, or null when the field is JSON null; anything else (absent included) is bad. */
private fun JsonObject.numOrNull(k: String, what: String): Double? = if (isNull(k)) null else num(k) ?: bad(what)

private fun JsonObject.strOrNull(k: String, what: String): String? = if (isNull(k)) null else str(k) ?: bad(what)

private fun strs(e: JsonElement?, what: String): List<String> =
    (e as? JsonArray)?.map { (it as? JsonPrimitive)?.takeIf { p -> p.isString }?.content ?: bad(what) } ?: bad(what)

/**
 * profile/api.ts `parseReview`, strict. One rule stricter than the web (fail closed): stars are a whole 1-5 or null;
 * the web draws `'★'.repeat(stars)` from any number.
 */
fun parseReview(e: JsonElement): PublicReview {
    val r = e as? JsonObject ?: bad("review")
    val neutral = r.bool("neutral") ?: bad("review")
    val stars = r.numOrNull("stars", "review")?.let { d -> if (d == Math.floor(d) && d in 1.0..STAR_MAX.toDouble()) d.toInt() else bad("review") }
    val phrases = strs(r["phrases"], "review")
    val tradeBadges = strs(r["tradeBadges"], "review")
    val note = r.strOrNull("note", "review")
    val method = r.str("method") ?: bad("review")
    val age = r.str("age") ?: bad("review")
    val underReview = r.bool("underReview") ?: bad("review")
    val id = if ("id" in r) r.str("id") ?: bad("review") else null
    val disputable = if ("disputable" in r) r.bool("disputable") ?: bad("review") else null
    return PublicReview(neutral, stars, phrases, tradeBadges, note, method, age, underReview, id, disputable)
}

/** profile/api.ts `parseProfile`: a renamed field fails loudly instead of showing wrong numbers. */
fun parseProfile(raw: JsonElement): TraderProfile {
    val p = raw as? JsonObject ?: bad("profile")
    val tradeTag = p.str("tradeTag") ?: bad("profile")
    val self = p.bool("self") ?: bad("profile")
    val memberSince = p.str("memberSince") ?: bad("profile")
    val online = p.bool("online") ?: bad("presence")
    val lastSeenAt = p.strOrNull("lastSeenAt", "presence")
    val s = p["stats"] as? JsonObject ?: bad("stats")
    val d = s["disputes"] as? JsonObject ?: bad("disputes")
    val stats = ProfileStats(
        completedTrades = s.num("completedTrades") ?: bad("stats"),
        positivePct = s.numOrNull("positivePct", "stats"),
        ratedReviews = s.num("ratedReviews") ?: bad("stats"),
        reviewCount = s.num("reviewCount") ?: bad("stats"),
        typicalMinutes = s.numOrNull("typicalMinutes", "stats"),
        disputesWon = d.num("won") ?: bad("disputes"),
        disputesLost = d.num("lost") ?: bad("disputes"),
    )
    val b = p["badges"] as? JsonObject ?: bad("badges")
    val featured = strs(b["featured"], "badges")
    val more = strs(b["more"], "badges")
    val pgp = p.bool("pgpProtected") ?: bad("profile")
    val recordPublic = p.bool("recordPublic") ?: bad("profile")
    val traded = p.numOrNull("tradedOverXmr", "profile")
    val offers = p.num("offers") ?: bad("profile")
    val imported = (p["imported"] as? JsonArray ?: bad("imported")).map { l ->
        val o = l as? JsonObject ?: bad("imported")
        ImportedVolume(o.str("site") ?: bad("imported"), o.num("overUsd") ?: bad("imported"))
    }
    val reviews = (p["reviews"] as? JsonArray ?: bad("reviews")).map(::parseReview)
    return TraderProfile(
        tradeTag, self, memberSince, online, lastSeenAt, stats, featured, more, pgp, recordPublic,
        away = p.bool("away") == true,
        tradedOverXmr = traded,
        imported = imported,
        reviews = reviews,
        offers = offers,
    )
}

// ── numbers as the web writes them ───────────────────────────────

/** `x.toLocaleString('en-US')`: grouped, at most three decimals, half away from zero. */
fun enNumber(x: Double): String = DecimalFormat("#,##0.###", DecimalFormatSymbols(Locale.US)).apply { roundingMode = RoundingMode.HALF_UP }.format(x)

/** `${x}` of a JS number: a whole number without decimals ("99"), else its shortest decimals ("99.5"). */
fun jsNumber(x: Double): String = if (x == Math.floor(x) && Math.abs(x) < 1e15) x.toLong().toString() else x.toString()

// ── copy ─────────────────────────────────────────────────────────

private val MONTHS = listOf("Jan", "Feb", "Mar", "Apr", "May", "Jun", "Jul", "Aug", "Sep", "Oct", "Nov", "Dec")

/** profileCopy.ts `monthName`: "2025-03" → "Mar 2025"; anything else as it came. */
fun monthName(yyyyMm: String): String {
    val m = Regex("^(\\d{4})-(\\d{2})$").matchEntire(yyyyMm) ?: return yyyyMm
    val i = m.groupValues[2].toInt() - 1
    return if (i in 0..11) "${MONTHS[i]} ${m.groupValues[1]}" else yyyyMm
}

/** profileCopy.ts `PROFILE_COPY` (the lines the live profile shows). */
object ProfileCopy {
    const val TITLE = "Trader profile"
    const val AWAY = "Away"
    fun presence(online: Boolean, since: String) = "${if (online) "Online" else "Offline"} · member since ${monthName(since)}"
    const val COMPLETED = "completed trades"
    fun positive(rated: Double) = "positive (${enNumber(rated)} ${if (rated == 1.0) "review" else "reviews"})"
    const val TYPICAL = "typical payment time"
    fun typicalValue(min: Double) = "~${enNumber(min)} min"
    const val NO_PCT = "No ratings yet"
    fun disputes(won: Double, lost: Double) = if (won + lost == 0.0) "Disputes: none" else "Disputes: ${enNumber(won)} won, ${enNumber(lost)} lost"
    const val BADGES = "Badges"
    const val NO_BADGES = "No badges yet."
    const val RECENT_REVIEWS = "Recent reviews"
    const val NO_REVIEWS = "No reviews yet."
    const val NEUTRAL = "Neutral"
    fun starsLabel(s: Int) = "$s ${if (s == 1) "star" else "stars"}"
    const val PGP = "Account protected with PGP"
    fun offers(count: Double) = "Offers (${enNumber(count)})"
    fun myOffers(count: Double) = "My offers (${enNumber(count)})"
    fun traded(xmr: Double) = "${enNumber(xmr)}+ XMR traded to date"
    fun imported(l: ImportedVolume) = "$${enNumber(l.overUsd)}+ on ${l.site}, verified"
    const val NOT_FOUND = "No trader has that name."
    const val LOAD_FAILED = "The profile couldn't be loaded. Try again."
    const val RETRY = "Try again"
    const val LOADING = "Loading…"
}

/** @x2f/reputation `UNDER_REVIEW_LABEL`. */
const val UNDER_REVIEW_LABEL = "Under review"

/** review/copy.ts `DISPUTE_COPY`. */
object DisputeReviewCopy {
    const val DISPUTE = "Dispute"
    const val TITLE = "Dispute a review"
    const val INTRO =
        "A moderator reads your reason and decides whether the review stands, loses some of its comments, or is removed. Until then it shows \"Under review\" and does not count in your stats."
    const val REASON = "Why should this review be looked at?"
    const val REASON_HINT = "For example: it is revenge for a dispute, it is from a competitor, or it shares personal details."
    const val SEND = "Send to a moderator"
    const val CANCEL = "Back to my profile"
    const val SENT = "Sent. The review shows \"Under review\" until a moderator decides."
    const val ALREADY = "This review has already been disputed."
    const val MISSING = "There is no review to dispute here."
    const val FAILED = "That did not work. Try again."
    const val LOADING = "Loading…"
}

/**
 * @x2f/reputation `BADGES` labels by catalogue id, as web ui/Badges.tsx `KIT_KEY` takes them (the API's badge ids,
 * spec 5.4).
 */
private val BADGE_LABELS: Map<String, String> = linkedMapOf(
    "new" to "New",
    "trades-10" to "10 trades",
    "trades-50" to "50 trades",
    "trades-100" to "100 trades",
    "trades-500" to "500 trades",
    "trades-1000" to "1,000 trades",
    "veteran-1" to "Veteran",
    "veteran-3" to "Veteran · 3 years",
    "veteran-5" to "Veteran · 5 years",
    "trusted" to "Trusted",
    "fast" to "Fast",
    "clean-record" to "Clean record",
    "pgp" to "PGP verified",
    "security-key" to "Security key verified",
)

/** Web ui/Badges.tsx `badgesFromApi`: each API badge id's label, in order; ids the catalogue does not have are left off. */
fun badgesFromApi(ids: List<String>): List<String> = ids.mapNotNull { BADGE_LABELS[it] }

/** Profile.tsx `Review`: the stars or Neutral, then "age · method". */
fun reviewRating(r: PublicReview): String = if (r.neutral || r.stars == null) ProfileCopy.NEUTRAL else ProfileCopy.starsLabel(r.stars)

/** Profile.tsx `Review`'s words: the phrases, then the trade badges, joined; null when there are none. */
fun reviewWords(r: PublicReview): String? = (r.phrases + r.tradeBadges).takeIf { it.isNotEmpty() }?.joinToString(" · ")

/** The "Dispute" link: only on my own profile (the API sends an id only there), once per review. */
fun canDisputeReview(r: PublicReview): Boolean = r.id != null && r.disputable == true

// ── the profile's load (Profile.tsx useProfile) ──────────────────

sealed interface ProfileLoad {
    data object Loading : ProfileLoad
    data class Ok(val profile: TraderProfile) : ProfileLoad
    /** 404: no trader has that name. */
    data object Missing : ProfileLoad
    data object Failed : ProfileLoad
}

/** What the profile screens call (a fake in tests; [asProfileApi] in production). */
interface ProfileApi {
    suspend fun profile(name: String): TraderProfile
    suspend fun disputeReview(id: String, reason: String)
}

fun X2fApiEndpoints.asProfileApi(): ProfileApi {
    val api = this
    return object : ProfileApi {
        override suspend fun profile(name: String) = parseProfile(api.traders.profile(name))
        override suspend fun disputeReview(id: String, reason: String) = api.reviews.dispute(id, reason)
    }
}

/** Profile.tsx `useProfile` for one name: read at [start], again on [retry]; a 404 is [ProfileLoad.Missing]. */
class LiveProfileFlow(private val name: String, private val api: ProfileApi, parent: CoroutineScope) {
    private val scope = CoroutineScope(parent.coroutineContext + Job(parent.coroutineContext[Job]))
    private val _state = MutableStateFlow<ProfileLoad>(ProfileLoad.Loading)
    val state: StateFlow<ProfileLoad> = _state.asStateFlow()
    private var job: Job? = null

    fun start() = retry()

    fun retry() {
        if (name.isEmpty()) return
        job?.cancel()
        _state.value = ProfileLoad.Loading
        job = scope.launch {
            _state.value = try {
                ProfileLoad.Ok(api.profile(name))
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                if (e is X2fApiException && e.status == 404) ProfileLoad.Missing else ProfileLoad.Failed
            }
        }
    }

    fun close() {
        scope.cancel()
    }
}

// ── disputing a review of me (DisputeReview.tsx) ─────────────────

/** DisputeReview.tsx `DISPUTE_REASON_MAX` (the API's apps/api/src/reviews/disputes.ts). */
const val DISPUTE_REASON_MAX = 1000

sealed interface DisputeReviewPhase {
    data object Loading : DisputeReviewPhase
    data object Missing : DisputeReviewPhase
    data class Ready(val review: PublicReview) : DisputeReviewPhase
    data object Sent : DisputeReviewPhase
    data class Failed(val message: String, val review: PublicReview) : DisputeReviewPhase
}

data class DisputeReviewState(
    val phase: DisputeReviewPhase = DisputeReviewPhase.Loading,
    val reason: String = "",
    val busy: Boolean = false,
) {
    val review: PublicReview?
        get() = when (val p = phase) {
            is DisputeReviewPhase.Ready -> p.review
            is DisputeReviewPhase.Failed -> p.review
            else -> null
        }
    val canSend: Boolean get() = review != null && reason.trim().isNotEmpty() && !busy
}

/**
 * DisputeReview.tsx for the review [id], from my own profile ([myName], my public Trade Tag): the review shows only
 * when my profile lists it as mine (`self`) and disputable; anything else (a failed read included) is Missing. One
 * send at a time; a sent dispute is final here.
 */
class DisputeReviewFlow(
    private val id: String,
    private val myName: String?,
    private val api: ProfileApi,
    parent: CoroutineScope,
) {
    private val scope = CoroutineScope(parent.coroutineContext + Job(parent.coroutineContext[Job]))
    private val _state = MutableStateFlow(DisputeReviewState())
    val state: StateFlow<DisputeReviewState> = _state.asStateFlow()

    fun start() {
        if (myName.isNullOrEmpty()) return
        scope.launch {
            val phase = try {
                val p = api.profile(myName)
                val r = if (p.self) p.reviews.firstOrNull { it.id == id && it.disputable == true } else null
                if (r != null) DisputeReviewPhase.Ready(r) else DisputeReviewPhase.Missing
            } catch (e: CancellationException) {
                throw e
            } catch (_: Exception) {
                DisputeReviewPhase.Missing
            }
            _state.update { it.copy(phase = phase) }
        }
    }

    fun setReason(text: String) = _state.update { it.copy(reason = text.take(DISPUTE_REASON_MAX)) }

    fun submit() {
        var claimed: DisputeReviewState? = null
        _state.update { s ->
            claimed = null
            if (!s.canSend) return@update s
            claimed = s
            s.copy(busy = true)
        }
        val s = claimed ?: return
        val review = s.review ?: return
        val text = s.reason.trim()
        scope.launch {
            val phase = try {
                api.disputeReview(id, text)
                DisputeReviewPhase.Sent
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                when ((e as? X2fApiException)?.error?.code) {
                    "review-disputed" -> DisputeReviewPhase.Failed(DisputeReviewCopy.ALREADY, review)
                    "not-disputable", "not-found" -> DisputeReviewPhase.Missing
                    else -> DisputeReviewPhase.Failed(DisputeReviewCopy.FAILED, review)
                }
            }
            _state.update { it.copy(phase = phase, busy = false) }
        }
    }

    fun close() {
        scope.cancel()
    }
}

// ── the offer card's poster line (OfferCard.tsx) ─────────────────

/** posterCopy.ts `tradesWord`: "1 trade", "0 trades", "212 trades". */
fun tradesWord(n: Int): String = if (n == 1) "trade" else "trades"

/** OfferCard.tsx `seen`: Offline without a time (or an unreadable one), else how long ago. */
fun seenLine(lastSeenAt: String?, nowMs: Long): String {
    if (lastSeenAt == null) return "Offline"
    val at = try {
        Instant.parse(lastSeenAt).toEpochMilli()
    } catch (_: Exception) {
        return "Offline"
    }
    val min = maxOf(0L, Math.floorDiv(nowMs - at, 60_000L))
    return when {
        min < 1 -> "Seen just now"
        min < 60 -> "Seen $min min ago"
        min < 48 * 60 -> "Seen ${min / 60} h ago"
        else -> "Seen ${min / (24 * 60)} d ago"
    }
}

/**
 * OfferCard.tsx `posterLine`: "Online · 212 trades · 99% positive". The figures are the API's own; no % positive until
 * a rated review exists (the API sends null).
 */
fun offerPosterLine(p: TraderSummaryDto, nowMs: Long): String {
    val parts = mutableListOf(
        if (p.online) "Online" else seenLine(p.lastSeenAt, nowMs),
        "${enNumber(p.completedTrades.toDouble())} ${tradesWord(p.completedTrades)}",
    )
    p.positivePct?.let { parts += "${jsNumber(it)}% positive" }
    return parts.joinToString(" · ")
}
