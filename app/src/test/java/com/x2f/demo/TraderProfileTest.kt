package com.x2f.demo

import com.x2f.demo.core.network.ApiErrorBody
import com.x2f.demo.core.network.TraderSummaryDto
import com.x2f.demo.core.network.X2fApiEndpoints
import com.x2f.demo.core.network.X2fApiError
import com.x2f.demo.core.network.X2fApiException
import com.x2f.demo.core.network.X2fCookieJar
import com.x2f.demo.core.network.X2fSite
import com.x2f.demo.core.state.DISPUTE_REASON_MAX
import com.x2f.demo.core.state.DisputeReviewCopy
import com.x2f.demo.core.state.DisputeReviewFlow
import com.x2f.demo.core.state.DisputeReviewPhase
import com.x2f.demo.core.state.LiveProfileFlow
import com.x2f.demo.core.state.ProfileApi
import com.x2f.demo.core.state.ProfileCopy
import com.x2f.demo.core.state.ProfileLoad
import com.x2f.demo.core.state.PublicReview
import com.x2f.demo.core.state.TraderProfile
import com.x2f.demo.core.state.asProfileApi
import com.x2f.demo.core.state.canDisputeReview
import com.x2f.demo.core.state.enNumber
import com.x2f.demo.core.state.jsNumber
import com.x2f.demo.core.state.monthName
import com.x2f.demo.core.state.offerPosterLine
import com.x2f.demo.core.state.parseProfile
import com.x2f.demo.core.state.reviewRating
import com.x2f.demo.core.state.reviewWords
import com.x2f.demo.core.state.seenLine
import com.x2f.demo.core.state.badgesFromApi
import io.ktor.client.engine.mock.MockEngine
import io.ktor.client.engine.mock.respond
import io.ktor.http.HttpHeaders
import io.ktor.http.HttpStatusCode
import io.ktor.http.headersOf
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.jsonObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.time.Instant
import java.util.Collections

/** profile/api.ts and Profile.tsx (the reviews), DisputeReview.tsx and OfferCard.tsx `posterLine`, ported (TraderProfile.kt). */
class TraderProfileTest {
    @get:org.junit.Rule
    val timeout: org.junit.rules.Timeout = org.junit.rules.Timeout.seconds(30)

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Unconfined)

    private fun refusal(status: Int, code: String) =
        X2fApiException(status, X2fApiError.from(ApiErrorBody(error = code), null), ApiErrorBody(error = code), "GET", "/v1/traders/sam")

    private val review = """{"neutral":false,"stars":4,"phrases":["Friendly","Slow"],"tradeBadges":["Smooth trade"],"note":"ok","method":"SEPA","age":"Mar 2026","underReview":false}"""
    private val mine = """{"neutral":true,"stars":null,"phrases":[],"tradeBadges":[],"note":null,"method":"Cash","age":"Nov 2026","underReview":true,"id":"r1","disputable":true}"""

    private fun profileJson(self: Boolean = false, reviews: String = "[$review]", extra: String = "") = """{"tradeTag":"sam","self":$self,
        "memberSince":"2025-03","online":false,"lastSeenAt":null,
        "stats":{"completedTrades":1234,"positivePct":99.5,"ratedReviews":1,"reviewCount":2,"typicalMinutes":6,"disputes":{"won":0,"lost":0}},
        "badges":{"featured":["trusted"],"more":[]},"pgpProtected":true,"recordPublic":false,"tradedOverXmr":null,
        "imported":[{"site":"LocalMonero","overUsd":10000}],"reviews":$reviews,"offers":3$extra}"""

    @Test
    fun aProfileParses_andReviewsCarryNoReviewer() {
        val p = parseProfile(Json.parseToJsonElement(profileJson(extra = ""","away":true""")))
        assertEquals("sam", p.tradeTag)
        assertTrue(p.away)
        assertEquals(99.5, p.stats.positivePct)
        val r = p.reviews.single()
        assertEquals(PublicReview(false, 4, listOf("Friendly", "Slow"), listOf("Smooth trade"), "ok", "SEPA", "Mar 2026", false), r)
        assertFalse("no id: not my profile", canDisputeReview(r))
        assertEquals("4 stars", reviewRating(r))
        assertEquals("Friendly · Slow · Smooth trade", reviewWords(r))
        assertFalse("away is false from an API without it", parseProfile(Json.parseToJsonElement(profileJson())).away)
        val m = parseProfile(Json.parseToJsonElement(profileJson(self = true, reviews = "[$mine]"))).reviews.single()
        assertTrue(canDisputeReview(m))
        assertEquals("Neutral", reviewRating(m))
        assertNull(reviewWords(m))
        assertFalse(canDisputeReview(m.copy(disputable = false)))
        assertFalse("disputable without an id: not mine to dispute", canDisputeReview(m.copy(id = null)))
    }

    @Test
    fun aRenamedOrMistypedFieldFailsLoudly() {
        val good = Json.parseToJsonElement(profileJson()).jsonObject
        listOf("tradeTag", "self", "memberSince", "online", "lastSeenAt", "stats", "badges", "pgpProtected", "recordPublic", "tradedOverXmr", "imported", "reviews", "offers").forEach { k ->
            assertTrue("without $k", runCatching { parseProfile(JsonObject(good - k)) }.isFailure)
        }
        assertTrue(runCatching { parseProfile(JsonObject(good + ("offers" to JsonPrimitive("3")))) }.isFailure)
        val r = Json.parseToJsonElement(review).jsonObject
        listOf("neutral", "stars", "phrases", "tradeBadges", "note", "method", "age", "underReview").forEach { k ->
            assertTrue("review without $k", runCatching { parseProfile(Json.parseToJsonElement(profileJson(reviews = "[${JsonObject(r - k)}]"))) }.isFailure)
        }
        // Stricter than the web (fail closed): stars are a whole 1-5.
        listOf("0", "6", "4.5", "\"4\"").forEach { s ->
            assertTrue("stars $s", runCatching { parseProfile(Json.parseToJsonElement(profileJson(reviews = "[${review.replace("\"stars\":4", "\"stars\":$s")}]"))) }.isFailure)
        }
        assertTrue(runCatching { parseProfile(Json.parseToJsonElement(profileJson(reviews = "[${review.replace("\"underReview\":false", "\"underReview\":false,\"id\":7")}]"))) }.isFailure)
    }

    @Test
    fun theProfilesNumbersAndWordsAreTheWebs() {
        assertEquals("Mar 2025", monthName("2025-03"))
        assertEquals("2025-13", monthName("2025-13"))
        // Web badgesFromApi: the catalogue's labels in the API's order; an id the catalogue does not have is left off.
        assertEquals(
            listOf("Trusted", "1,000 trades", "Veteran · 3 years", "Security key verified", "New"),
            badgesFromApi(listOf("trusted", "trades-1000", "made-up", "veteran-3", "security-key", "new")).map { it.name },
        )
        assertEquals(emptyList<String>(), badgesFromApi(listOf("trades-2", "Trusted")).map { it.name })
        assertEquals("Offline · member since Mar 2025", ProfileCopy.presence(false, "2025-03"))
        assertEquals("positive (1 review)", ProfileCopy.positive(1.0))
        assertEquals("positive (1,234 reviews)", ProfileCopy.positive(1234.0))
        assertEquals("Disputes: none", ProfileCopy.disputes(0.0, 0.0))
        assertEquals("Disputes: 3 won, 1 lost", ProfileCopy.disputes(3.0, 1.0))
        assertEquals("~6.5 min", ProfileCopy.typicalValue(6.5))
        assertEquals("$10,000+ on LocalMonero, verified", ProfileCopy.imported(com.x2f.demo.core.state.ImportedVolume("LocalMonero", 10000.0)))
        assertEquals("1,234.568", enNumber(1234.5678))
        assertEquals("99", jsNumber(99.0))
        assertEquals("99.5", jsNumber(99.5))
    }

    // ── loading a profile ────────────────────────────────────────

    private class Fake(var profile: () -> TraderProfile) : ProfileApi {
        val calls: MutableList<String> = Collections.synchronizedList(mutableListOf())
        var disputeFails: Throwable? = null
        var gate: CompletableDeferred<Unit>? = null
        override suspend fun profile(name: String): TraderProfile {
            calls += "profile $name"
            return profile()
        }
        override suspend fun disputeReview(id: String, reason: String) {
            calls += "dispute $id $reason"
            gate?.await()
            disputeFails?.let { throw it }
        }
        fun count(prefix: String) = synchronized(calls) { calls.count { it.startsWith(prefix) } }
    }

    private fun parsed(self: Boolean, reviews: String = "[$review,$mine]") = parseProfile(Json.parseToJsonElement(profileJson(self, reviews)))

    @Test
    fun aMissingTraderIsNotAFailure_andTryAgainReadsAgain() {
        var answer: () -> TraderProfile = { throw refusal(404, "not-found") }
        val api = Fake { answer() }
        val f = LiveProfileFlow("sam", api, scope)
        f.start()
        assertEquals(ProfileLoad.Missing, f.state.value)
        answer = { throw refusal(500, "server-error") }
        f.retry()
        assertEquals(ProfileLoad.Failed, f.state.value)
        answer = { throw IllegalArgumentException("profile: bad stats") }
        f.retry()
        assertEquals(ProfileLoad.Failed, f.state.value)
        answer = { parsed(false) }
        f.retry()
        assertEquals("sam", (f.state.value as ProfileLoad.Ok).profile.tradeTag)
        assertEquals(4, api.count("profile sam"))
        val none = LiveProfileFlow("", api, scope)
        none.start()
        assertEquals(ProfileLoad.Loading, none.state.value)
        assertEquals(4, api.count("profile"))
    }

    // ── disputing a review of me ─────────────────────────────────

    @Test
    fun onlyMyOwnDisputableReviewWithThatIdCanBeDisputed() {
        fun phase(api: Fake, id: String = "r1", me: String? = "sam"): DisputeReviewPhase =
            DisputeReviewFlow(id, me, api, scope).also { it.start() }.state.value.phase
        assertTrue(phase(Fake { parsed(true) }) is DisputeReviewPhase.Ready)
        assertEquals("not my own profile", DisputeReviewPhase.Missing, phase(Fake { parsed(false) }))
        assertEquals("another id", DisputeReviewPhase.Missing, phase(Fake { parsed(true) }, id = "r2"))
        assertEquals(
            "no longer disputable",
            DisputeReviewPhase.Missing,
            phase(Fake { parsed(true, "[${mine.replace("\"disputable\":true", "\"disputable\":false")}]") }),
        )
        assertEquals("a failed read", DisputeReviewPhase.Missing, phase(Fake { throw refusal(500, "x") }))
        val unread = Fake { parsed(true) }
        assertEquals("signed out: nothing read", DisputeReviewPhase.Loading, phase(unread, me = null))
        assertEquals(0, unread.count("profile"))
    }

    @Test
    fun aDisputeNeedsAReason_isSentOnceTrimmed_andTheRefusalsSayWhatHappened() {
        val api = Fake { parsed(true) }
        val gate = CompletableDeferred<Unit>()
        api.gate = gate
        val f = DisputeReviewFlow("r1", "sam", api, scope)
        f.start()
        f.setReason("   ")
        f.submit()
        assertEquals("a blank reason sends nothing", 0, api.count("dispute"))
        f.setReason("x".repeat(DISPUTE_REASON_MAX + 5))
        assertEquals(DISPUTE_REASON_MAX, f.state.value.reason.length)
        f.setReason("  revenge for a dispute  ")
        f.submit()
        f.submit()
        assertEquals(listOf("dispute r1 revenge for a dispute"), synchronized(api.calls) { api.calls.filter { it.startsWith("dispute") } })
        gate.complete(Unit)
        assertEquals(DisputeReviewPhase.Sent, f.state.value.phase)
        assertFalse("sent is final here", f.state.value.canSend)

        fun after(e: Throwable): DisputeReviewPhase {
            val a = Fake { parsed(true) }.apply { disputeFails = e }
            return DisputeReviewFlow("r1", "sam", a, scope).also { it.start(); it.setReason("why"); it.submit() }.state.value.phase
        }
        val already = after(refusal(409, "review-disputed")) as DisputeReviewPhase.Failed
        assertEquals(DisputeReviewCopy.ALREADY, already.message)
        assertEquals("r1", already.review.id)
        assertEquals(DisputeReviewPhase.Missing, after(refusal(409, "not-disputable")))
        assertEquals(DisputeReviewPhase.Missing, after(refusal(404, "not-found")))
        assertEquals(DisputeReviewCopy.FAILED, (after(refusal(500, "server-error")) as DisputeReviewPhase.Failed).message)
    }

    // ── the offer card ───────────────────────────────────────────

    @Test
    fun theOfferCardsPosterLine_showsPercentPositiveOnlyOnceTheApiHasOne() {
        val now = Instant.parse("2026-12-04T12:00:00Z").toEpochMilli()
        assertEquals("Online · 212 trades · 99% positive", offerPosterLine(TraderSummaryDto(tradeTag = "a", completedTrades = 212, online = true, positivePct = 99.0), now))
        assertEquals("Online · 1 trade · 97.5% positive", offerPosterLine(TraderSummaryDto(completedTrades = 1, online = true, positivePct = 97.5), now))
        assertEquals("Offline · 1,200 trades", offerPosterLine(TraderSummaryDto(completedTrades = 1200), now))
        assertEquals("Seen 5 min ago · 0 trades", offerPosterLine(TraderSummaryDto(lastSeenAt = "2026-12-04T11:55:00Z"), now))
        assertEquals("Seen just now", seenLine("2026-12-04T12:00:30Z", now))
        assertEquals("Seen 3 h ago", seenLine("2026-12-04T09:00:00Z", now))
        // Hours up to two days (web OfferCard `seen`: min < 48 * 60), days from there.
        assertEquals("Seen 30 h ago", seenLine("2026-12-03T06:00:00Z", now))
        assertEquals("Seen 47 h ago", seenLine("2026-12-02T13:00:00Z", now))
        assertEquals("Seen 2 d ago", seenLine("2026-12-02T11:00:00Z", now))
        assertEquals("Offline", seenLine("yesterday", now))
    }

    @Test
    fun theProfileAndDisputeRoutesAreTheWebs() = runBlocking {
        val posts = Collections.synchronizedList(mutableListOf<String>())
        val api = X2fApiEndpoints(
            trader = X2fSite(baseUrlProvider = { "https://x2f.example" }),
            engine = MockEngine { req ->
                val body = (req.body as? io.ktor.http.content.TextContent)?.text ?: ""
                posts += "${req.method.value} ${req.url.encodedPath} $body"
                val (status, text) = when (req.url.encodedPath) {
                    "/v1/traders/sam%20x" -> HttpStatusCode.OK to profileJson()
                    "/v1/reviews/r1/dispute" -> HttpStatusCode.Created to "{}"
                    else -> HttpStatusCode.NotFound to """{"error":"not-found"}"""
                }
                respond(text, status, headersOf(HttpHeaders.ContentType, "application/json"))
            },
            cookies = X2fCookieJar(),
        ).asProfileApi()
        assertEquals("sam", api.profile("sam x").tradeTag)
        api.disputeReview("r1", "why")
        val lines = synchronized(posts) { posts.toList() }
        assertEquals("GET /v1/traders/sam%20x ", lines[0])
        assertEquals("""POST /v1/reviews/r1/dispute {"reason":"why"}""", lines[1])
    }
}
