package com.x2f.demo

import com.x2f.demo.core.network.ApiErrorBody
import com.x2f.demo.core.network.TradeDisputeMarkDto
import com.x2f.demo.core.network.TradeViewDto
import com.x2f.demo.core.network.TraderSummaryDto
import com.x2f.demo.core.network.X2fApiEndpoints
import com.x2f.demo.core.network.X2fApiError
import com.x2f.demo.core.network.X2fApiException
import com.x2f.demo.core.network.X2fCookieJar
import com.x2f.demo.core.network.X2fSite
import com.x2f.demo.core.state.FeedbackCopy
import com.x2f.demo.core.state.FeedbackFlow
import com.x2f.demo.core.state.FeedbackPhase
import com.x2f.demo.core.state.FEEDBACK_NOTE_MAX
import com.x2f.demo.core.state.Mood
import com.x2f.demo.core.state.ReviewCopy
import com.x2f.demo.core.state.ReviewInput
import com.x2f.demo.core.state.ReviewOutcome
import com.x2f.demo.core.state.TradeReviewApi
import com.x2f.demo.core.state.TradeReviewFlow
import com.x2f.demo.core.state.TradeReviewMount
import com.x2f.demo.core.state.TradeReviewView
import com.x2f.demo.core.state.asTradeReviewApi
import com.x2f.demo.core.state.completedTradesOf
import com.x2f.demo.core.state.shouldAskFeedback
import com.x2f.demo.core.state.tradeReviewMountOf
import com.x2f.demo.core.state.DisputeWatch
import com.x2f.demo.core.state.tradeReviewViewOf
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
import kotlinx.serialization.json.JsonPrimitive
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.util.Collections

/** TradeReview.tsx, ReviewCard.tsx, FeedbackCard.tsx and review/api.ts, ported (TradeReviews.kt). */
class TradeReviewTest {
    /** A hang (a mutant that loops) fails the test instead of holding the build. */
    @get:org.junit.Rule
    val timeout: org.junit.rules.Timeout = org.junit.rules.Timeout.seconds(30)

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Unconfined)

    private class Fake : TradeReviewApi {
        /** The review state each read answers (the last one repeats); null fails the read. */
        val views = ArrayDeque<TradeReviewView?>()
        var reviewFails: Throwable? = null
        var skipFails: Throwable? = null
        var completed: Int? = 1
        var completedFails = false
        var gate: CompletableDeferred<Unit>? = null
        var viewGate: CompletableDeferred<Unit>? = null
        var feedbackFails: Throwable? = null
        val calls: MutableList<String> = Collections.synchronizedList(mutableListOf())
        val inputs: MutableList<ReviewInput> = Collections.synchronizedList(mutableListOf())

        override suspend fun view(code: String): TradeReviewView {
            calls += "view $code"
            viewGate?.await()
            val v = if (views.size > 1) views.removeFirst() else views.firstOrNull()
            return v ?: error("500")
        }
        override suspend fun review(code: String, input: ReviewInput) {
            calls += "review $code"
            inputs += input
            gate?.await()
            reviewFails?.let { throw it }
        }
        override suspend fun skip(code: String) {
            calls += "skip $code"
            gate?.await()
            skipFails?.let { throw it }
        }
        override suspend fun completedTrades(): Int? {
            calls += "completed"
            if (completedFails) error("500")
            return completed
        }
        override suspend fun feedback(mood: String, note: String) {
            calls += "feedback $mood $note"
            feedbackFails?.let { throw it }
        }
        fun count(prefix: String) = synchronized(calls) { calls.count { it.startsWith(prefix) } }
    }

    private fun refusal(status: Int, code: String) =
        X2fApiException(status, X2fApiError.from(ApiErrorBody(error = code), null), ApiErrorBody(error = code), "POST", "/v1/trades/T1/review")

    private val yes = TradeReviewView(reviewable = true)
    private val no = TradeReviewView(reviewable = false)
    private fun mount(watch: String = "released", rated: String = "seller", who: String = "sam") = TradeReviewMount(who, rated, watch)

    private fun flow(api: Fake) = TradeReviewFlow("T1", api, scope)

    // ── who, when ────────────────────────────────────────────────

    @Test
    fun nothingIsReadOrShownUntilMounted_andTheApiAloneDecidesReviewable() {
        val api = Fake().apply { views += no }
        val f = flow(api)
        assertEquals(0, api.count("view"))
        assertNull(f.state.value.shownCard)
        f.mount(mount())
        assertEquals(1, api.count("view"))
        assertNull("not reviewable: no card", f.state.value.shownCard)
        // The same watch never reads again; a new one does, and now the API says it may be rated.
        f.mount(mount())
        assertEquals(1, api.count("view"))
        api.views.clear()
        api.views += yes
        f.mount(mount("released|closed"))
        assertEquals(2, api.count("view"))
        val c = f.state.value.shownCard!!
        assertEquals("T1", c.code)
        assertEquals("sam", c.counterparty)
        assertEquals("Fast release", c.phrases.first())
        // Unmounted: hidden at once, and the card's actions do nothing.
        f.mount(null)
        assertNull(f.state.value.shownCard)
        f.setStars(5)
        f.neutral()
        f.skipCard()
        assertEquals(0, api.count("review") + api.count("skip"))
    }

    @Test
    fun aShownCardHides_onceAReReadSaysThisSideCanNoLongerRate() {
        val api = Fake().apply { views += yes }
        val f = flow(api)
        f.mount(mount())
        f.setStars(2)
        assertNotNull(f.state.value.shownCard)
        // Appealed meanwhile (web review 18 Nov m5): the read says not reviewable, so the card goes and sends nothing.
        api.views.clear()
        api.views += no
        f.mount(mount("appealed"))
        assertNull(f.state.value.shownCard)
        f.neutral()
        f.skipCard()
        assertEquals(0, api.count("review") + api.count("skip"))
        // Reviewable again: the same card, with what was picked.
        api.views.clear()
        api.views += yes
        f.mount(mount("closed"))
        assertEquals(2, f.state.value.shownCard!!.stars)
    }

    @Test
    fun aFailedReadShowsNothing_andAFailedReReadKeepsTheCardShown() {
        val api = Fake().apply { views += null }
        val f = flow(api)
        f.mount(mount())
        assertNull(f.state.value.shownCard)
        api.views.clear()
        api.views += yes
        f.mount(mount("b"))
        f.setStars(3)
        api.views.clear()
        api.views += null
        f.mount(mount("c"))
        assertEquals("kept, with what was picked", 3, f.state.value.shownCard!!.stars)
    }

    @Test
    fun theTradeMountsUnderReleasedOrOnceItHasADispute_ratingTheOtherSide() {
        fun trade(state: String, role: String = "buyer", dispute: TradeDisputeMarkDto? = null, closedAt: String? = null) = TradeViewDto(
            code = "T1", role = role, poster = "seller", state = state,
            counterparty = TraderSummaryDto(displayName = "old", tradeTag = "sam"), methodId = "m",
            amountAtomic = "1", fiatCents = "1", lockedRate = com.x2f.demo.core.network.LockedRateDto("USD", "1"),
            maxFiatCents = "1", receivedAtomic = "0", takenAt = "2026-12-01T00:00:00.000Z", serverNow = "2026-12-04T00:00:00.000Z", dispute = dispute, closedAt = closedAt,
        )
        val m = tradeReviewMountOf(trade("released"))!!
        assertEquals("seller", m.rated)
        assertEquals("sam", m.counterparty)
        assertEquals("buyer", tradeReviewMountOf(trade("released", role = "seller"))!!.rated)
        listOf("secured", "paid", "refunded", "cancelled", "lapsed", "disputed").forEach { assertNull(it, tradeReviewMountOf(trade(it))) }
        assertNull("no usable role", tradeReviewMountOf(trade("released", role = "staff")))
        val mark = TradeDisputeMarkDto("buyer", "2026-12-02T00:00:00.000Z")
        val open = tradeReviewMountOf(trade("disputed", dispute = mark))!!
        val closed = tradeReviewMountOf(trade("refunded", dispute = mark, closedAt = "2026-12-03T00:00:00.000Z"))!!
        val ruled = tradeReviewMountOf(trade("disputed", dispute = mark), DisputeWatch("ruled", 1, "refund"))!!
        // Web DisputeRuling's watch: an appeal (status), a later round, or another outcome each read the state again.
        val appealed = tradeReviewMountOf(trade("disputed", dispute = mark), DisputeWatch("appealed", 1, "refund"))!!
        val round2 = tradeReviewMountOf(trade("disputed", dispute = mark), DisputeWatch("ruled", 2, "refund"))!!
        val other = tradeReviewMountOf(trade("disputed", dispute = mark), DisputeWatch("ruled", 2, "release"))!!
        // What decides `reviewable` changed: each is a new watch, so the review state is read again.
        assertEquals(6, setOf(open.watch, closed.watch, ruled.watch, appealed.watch, round2.watch, other.watch).size)
        assertEquals(m.watch, tradeReviewMountOf(trade("released"))!!.watch)
        assertEquals(ruled.watch, tradeReviewMountOf(trade("disputed", dispute = mark), DisputeWatch("ruled", 1, "refund"))!!.watch)
        // web publicName: the public Trade Tag only, never the display name.
        val noTag = trade("released").let { it.copy(counterparty = it.counterparty.copy(tradeTag = "")) }
        assertEquals("", tradeReviewMountOf(noTag)!!.counterparty)
    }

    // ── only once ────────────────────────────────────────────────

    @Test
    fun aRatingIsSentOnce_withTheBoardsOrder_andTheCardNeverComesBack() {
        val api = Fake().apply { views += yes; completed = 2 }
        val f = flow(api)
        f.mount(mount())
        f.submit()
        assertEquals("never sent without a star", 0, api.count("review"))
        f.setStars(4)
        f.togglePhrase("Slow")
        f.togglePhrase("Fast payment") // the buyer's phrase: not this card's side
        f.togglePhrase("Friendly")
        f.setNote("  smooth\ntrade ")
        f.submit()
        assertEquals(listOf<ReviewInput>(ReviewInput.Rated(4, listOf("Friendly", "Slow"), "smooth trade")), api.inputs.toList())
        assertEquals(ReviewOutcome.Rated, f.state.value.outcome)
        assertTrue(f.state.value.saved)
        assertNull(f.state.value.shownCard)
        // A later read still says reviewable (a stale answer): rated here, the card stays gone.
        f.mount(mount("again"))
        assertEquals(2, api.count("view"))
        assertNull(f.state.value.shownCard)
        f.submit()
        f.neutral()
        f.skipCard()
        assertEquals(1, api.count("review"))
        assertEquals(0, api.count("skip"))
        assertFalse("2 completed trades: no feedback ask", f.state.value.ask)
    }

    @Test
    fun oneCallAtATime_aSecondTapWhileBusySendsNothing() {
        val api = Fake().apply { views += yes }
        val gate = CompletableDeferred<Unit>()
        api.gate = gate
        val f = flow(api)
        f.mount(mount())
        f.neutral()
        assertTrue(f.state.value.shownCard!!.busy)
        f.neutral()
        f.skipCard()
        f.setStars(5)
        f.submit()
        assertEquals(1, api.count("review"))
        assertEquals(0, api.count("skip"))
        assertEquals("not counted before the rating is saved", 0, api.count("completed"))
        gate.complete(Unit)
        assertEquals(ReviewOutcome.Neutral, f.state.value.outcome)
        assertEquals(1, api.count("completed"))
        assertTrue("1 completed trade: ask", f.state.value.ask)
    }

    @Test
    fun skipReview_showsNothing_andAsksForNoFeedback() {
        val api = Fake().apply { views += yes }
        val f = flow(api)
        f.mount(mount())
        f.skipCard()
        assertEquals(ReviewOutcome.Skipped, f.state.value.outcome)
        assertFalse(f.state.value.saved)
        assertNull(f.state.value.shownCard)
        assertEquals(0, api.count("completed"))
        f.mount(mount("later"))
        assertNull(f.state.value.shownCard)
    }

    @Test
    fun nothingToRate_isGoneNotSaved_readsAgain_andAReviewableReReadShowsAFreshCard() {
        val api = Fake().apply { views += yes; views += no; reviewFails = refusal(409, "review-exists") }
        val f = flow(api)
        f.mount(mount())
        f.setStars(5)
        f.submit()
        assertEquals(ReviewOutcome.Gone, f.state.value.outcome)
        assertFalse("never shown as saved", f.state.value.saved)
        assertEquals("read again after gone", 2, api.count("view"))
        assertNull(f.state.value.shownCard)
        assertEquals(0, api.count("completed"))
        // Not reviewable then; a later read says it is (another tab's skip undone, say): a fresh card.
        api.views.clear()
        api.views += yes
        api.reviewFails = refusal(409, "not-reviewable")
        f.mount(mount("next"))
        assertNull(f.state.value.outcome)
        assertNull("fresh: no star carried over", f.state.value.shownCard!!.stars)
        val reads = api.count("view")
        f.neutral()
        // Gone again; its re-read still answers reviewable, so the card comes back (nothing was saved by either tap).
        assertEquals(reads + 1, api.count("view"))
        assertNull(f.state.value.outcome)
        assertFalse(f.state.value.shownCard!!.busy)
        assertEquals(2, api.count("review"))
        assertEquals(0, api.count("completed"))
    }

    @Test
    fun aRefusedRating_keepsTheCard_withTheRightWords_andCanGoAgain() {
        val api = Fake().apply { views += yes; reviewFails = refusal(400, "note-personal-details") }
        val f = flow(api)
        f.mount(mount())
        f.setStars(5)
        f.submit()
        assertEquals(ReviewCopy.PERSONAL_DETAILS, f.state.value.shownCard!!.error)
        assertFalse(f.state.value.shownCard!!.busy)
        api.reviewFails = refusal(500, "server-error")
        f.submit()
        assertEquals(ReviewCopy.FAILED, f.state.value.shownCard!!.error)
        api.reviewFails = null
        f.submit()
        assertEquals(ReviewOutcome.Rated, f.state.value.outcome)
        assertEquals(3, api.count("review"))
    }

    @Test
    fun feedbackIsAskedOnlyAfterTheFirstAndEveryTenthCompletedTrade() {
        fun asks(n: Int?, fails: Boolean = false): Boolean {
            val api = Fake().apply { views += yes; completed = n; completedFails = fails }
            val f = flow(api)
            f.mount(mount())
            f.neutral()
            return f.state.value.ask
        }
        assertTrue(asks(1))
        assertTrue(asks(10))
        assertTrue(asks(30))
        assertFalse(asks(0))
        assertFalse(asks(2))
        assertFalse(asks(11))
        assertFalse("unknown", asks(null))
        assertFalse("read failed", asks(1, fails = true))
        assertTrue(shouldAskFeedback(1) && shouldAskFeedback(20) && !shouldAskFeedback(0) && !shouldAskFeedback(9) && !shouldAskFeedback(-10))
    }

    // ── "How's X2F doing?" ───────────────────────────────────────

    @Test
    fun feedback_needsAMood_sendsMoodAndTrimmedNoteOnce_thenThanks() {
        val sent = Collections.synchronizedList(mutableListOf<String>())
        val gate = CompletableDeferred<Unit>()
        val f = FeedbackFlow({ m, n -> sent += "$m|$n"; gate.await() }, scope)
        f.submit()
        assertTrue(sent.isEmpty())
        f.setMood(Mood.NEEDS_WORK)
        f.setNote("  more methods  " + "x".repeat(FEEDBACK_NOTE_MAX))
        assertEquals(FEEDBACK_NOTE_MAX, f.state.value.note.length)
        f.setNote("  more methods  ")
        f.submit()
        f.submit()
        assertEquals(listOf("needs-work|more methods"), sent.toList())
        assertEquals(FeedbackPhase.Sending, f.state.value.phase)
        gate.complete(Unit)
        assertEquals(FeedbackPhase.Sent, f.state.value.phase)
    }

    @Test
    fun feedback_aFailedSendKeepsTheCard_andAHiddenCharacterSaysWhatToFix() {
        var fail: Throwable? = refusal(400, "bad-request")
        val f = FeedbackFlow({ _, _ -> fail?.let { throw it } }, scope)
        f.setMood(Mood.GREAT)
        f.setNote("ok​")
        f.submit()
        assertEquals(FeedbackCopy.HIDDEN, f.state.value.error)
        assertEquals(FeedbackPhase.Open, f.state.value.phase)
        assertEquals(Mood.GREAT, f.state.value.mood)
        assertEquals(FeedbackCopy.RETRY, f.state.value.sendLabel)
        f.setNote("ok")
        f.submit()
        assertEquals("a 400 without a hidden character", FeedbackCopy.FAILED, f.state.value.error)
        fail = null
        f.submit()
        assertEquals(FeedbackPhase.Sent, f.state.value.phase)
        val g = FeedbackFlow({ _, _ -> }, scope)
        g.later()
        assertEquals(FeedbackPhase.Closed, g.state.value.phase)
        g.setMood(Mood.OK)
        g.submit()
        assertEquals(FeedbackPhase.Closed, g.state.value.phase)
    }

    // ── the answers and the wire ─────────────────────────────────

    @Test
    fun theReviewStateIsParsedFailClosed_andTheCompletedCountOnlyWhenWhole() {
        assertTrue(tradeReviewViewOf(Json.parseToJsonElement("""{"reviewable":true,"mine":null,"theirs":null,"skipped":false,"held":false}""")).reviewable)
        assertTrue(tradeReviewViewOf(Json.parseToJsonElement("""{"reviewable":false,"skipped":true,"held":true}""")).held)
        listOf("""{}""", """{"reviewable":"true"}""", """{"reviewable":1}""", """[]""", "null").forEach { raw ->
            assertTrue(raw, runCatching { tradeReviewViewOf(Json.parseToJsonElement(raw)) }.isFailure)
        }
        assertEquals(12, completedTradesOf(Json.parseToJsonElement("""{"completedTrades":12}""")))
        listOf("""{"completedTrades":-1}""", """{"completedTrades":1.5}""", """{"completedTrades":"3"}""", """{}""").forEach {
            assertNull(it, completedTradesOf(Json.parseToJsonElement(it)))
        }
    }

    @Test
    fun theEndpointsSendWhatTheWebSends() = runBlocking {
        val posts = Collections.synchronizedList(mutableListOf<String>())
        val api = X2fApiEndpoints(
            trader = X2fSite(baseUrlProvider = { "https://x2f.example" }),
            engine = MockEngine { req ->
                val body = (req.body as? io.ktor.http.content.TextContent)?.text ?: ""
                posts += "${req.method.value} ${req.url.encodedPath} $body"
                val (status, text) = when (req.url.encodedPath) {
                    "/v1/trades/T1/review" -> if (req.method.value == "GET") HttpStatusCode.OK to """{"reviewable":true,"mine":null,"theirs":null,"skipped":false,"held":false}""" else HttpStatusCode.Created to "{}"
                    "/v1/account/me" -> HttpStatusCode.OK to """{"tradeTag":"me","completedTrades":10}"""
                    "/v1/feedback" -> HttpStatusCode.Accepted to ""
                    else -> HttpStatusCode.NotFound to """{"error":"not-found"}"""
                }
                respond(text, status, headersOf(HttpHeaders.ContentType, "application/json"))
            },
            cookies = X2fCookieJar(),
        ).asTradeReviewApi()
        assertTrue(api.view("T1").reviewable)
        assertEquals(10, api.completedTrades())
        api.feedback("ok", "fine")
        api.review("T1", ReviewInput.Neutral)
        val lines = synchronized(posts) { posts.toList() }
        assertEquals("GET /v1/trades/T1/review ", lines[0])
        assertEquals("GET /v1/account/me ", lines[1])
        assertEquals(
            "exactly { mood, note }",
            Json.parseToJsonElement("""{"mood":"ok","note":"fine"}"""),
            Json.parseToJsonElement(lines[2].removePrefix("POST /v1/feedback ")),
        )
        assertEquals(JsonPrimitive(true), Json.parseToJsonElement(lines[3].removePrefix("POST /v1/trades/T1/review ")).let { (it as kotlinx.serialization.json.JsonObject)["neutral"] })
        assertNotNull(lines)
    }
}
