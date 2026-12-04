package com.x2f.demo

import com.x2f.demo.core.network.ApiErrorBody
import com.x2f.demo.core.network.X2fApiEndpoints
import com.x2f.demo.core.network.X2fApiError
import com.x2f.demo.core.network.X2fApiException
import com.x2f.demo.core.network.X2fCookieJar
import com.x2f.demo.core.network.X2fSite
import com.x2f.demo.core.state.PendingLoad
import com.x2f.demo.core.state.PendingReview
import com.x2f.demo.core.state.RateFirstCleared
import com.x2f.demo.core.state.RateFirstFlow
import com.x2f.demo.core.state.ReviewApi
import com.x2f.demo.core.state.ReviewCopy
import com.x2f.demo.core.state.ReviewInput
import com.x2f.demo.core.state.asReviewApi
import com.x2f.demo.core.state.goodPhrases
import com.x2f.demo.core.state.nothingToRate
import com.x2f.demo.core.state.pendingReviewsOf
import com.x2f.demo.core.state.ratedSideOf
import com.x2f.demo.core.state.reviewBody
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
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.util.Collections

/** RateFirstSheet.tsx `RateFirst`, ReviewCard.tsx and review/api.ts, ported (RateFirst.kt). */
class RateFirstTest {
    /** A hang (a mutant that loops) fails the test instead of holding the build. */
    @get:org.junit.Rule
    val timeout: org.junit.rules.Timeout = org.junit.rules.Timeout.seconds(30)

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Unconfined)

    private fun pr(code: String, who: String = "alice") = PendingReview(code, who, "2026-11-30T00:00:00.000Z")

    private class Fake : ReviewApi {
        val lists = ArrayDeque<List<PendingReview>>()
        var pendingFails = false
        var side: (String) -> String? = { "buyer" }
        var reviewFails: Throwable? = null
        var skipFails: Throwable? = null
        var gate: CompletableDeferred<Unit>? = null
        val calls: MutableList<String> = Collections.synchronizedList(mutableListOf())
        val inputs = mutableListOf<ReviewInput>()
        override suspend fun pending(): List<PendingReview> {
            calls += "pending"
            if (pendingFails) error("500")
            return if (lists.size > 1) lists.removeFirst() else lists.firstOrNull().orEmpty()
        }
        override suspend fun ratedSide(code: String): String? {
            calls += "side $code"
            return side(code)
        }
        override suspend fun review(code: String, input: ReviewInput) {
            calls += "review $code"
            inputs += input
            gate?.await()
            reviewFails?.let { throw it }
        }
        override suspend fun skip(code: String) {
            calls += "skip $code"
            skipFails?.let { throw it }
        }
    }

    private fun refusal(status: Int, code: String) =
        X2fApiException(status, X2fApiError.from(ApiErrorBody(error = code), null), ApiErrorBody(error = code), "POST", "/v1/trades/T1/review")

    private fun flow(api: Fake, cleared: MutableList<RateFirstCleared>): RateFirstFlow = RateFirstFlow(api, scope) { cleared += it }.also { it.start() }

    @Test
    fun anEmptyListFromTheStart_clearsOnceAsEmpty_andNothingIsRead() {
        val api = Fake()
        val cleared = mutableListOf<RateFirstCleared>()
        val f = flow(api, cleared)
        assertEquals(listOf(RateFirstCleared.Empty), cleared)
        f.reload()
        assertEquals("onCleared fires once", listOf(RateFirstCleared.Empty), cleared)
        assertTrue(api.calls.none { it.startsWith("side") })
        assertNull(f.shownCard())
    }

    @Test
    fun aRating_sendsTheStarsPhrasesInBoardOrderAndTheTrimmedNote_thenClearsAsRated() {
        val api = Fake()
        api.lists += listOf(pr("T1"), pr("T2", "bob"))
        api.lists += listOf(pr("T2", "bob"))
        api.lists += emptyList<PendingReview>()
        api.side = { if (it == "T1") "buyer" else "seller" }
        val cleared = mutableListOf<RateFirstCleared>()
        val f = flow(api, cleared)
        assertEquals(2, f.state.value.count)
        val c = f.shownCard()!!
        assertEquals("T1", c.code)
        assertEquals("alice", c.counterparty)
        assertEquals("buyer", c.rated)
        assertEquals("Fast payment", c.phrases.first())
        assertFalse("no star yet", c.canSubmit)
        f.submit()
        assertTrue("never sent without a star", api.calls.none { it.startsWith("review") })
        f.setStars(9)
        assertEquals(5, f.shownCard()!!.stars)
        f.setStars(4)
        // Tapped in an order that is neither the board's nor its reverse.
        f.togglePhrase("Would trade again")
        f.togglePhrase("Slow")
        f.togglePhrase("Not a phrase")
        f.togglePhrase("Clear instructions")
        f.togglePhrase("Clear instructions")
        f.togglePhrase("Friendly")
        f.setNote("  quick\r\nand clear  ")
        f.submit()
        assertEquals(ReviewInput.Rated(4, listOf("Friendly", "Would trade again", "Slow"), "quick and clear"), api.inputs.single())
        // T2 next: a fresh card for the other trade, rating a seller.
        val c2 = f.shownCard()!!
        assertEquals("T2", c2.code)
        assertNull(c2.stars)
        assertEquals("Fast release", c2.phrases.first())
        assertTrue(cleared.isEmpty())
        f.neutral()
        assertEquals(ReviewInput.Neutral, api.inputs.last())
        assertEquals(listOf(RateFirstCleared.Rated), cleared)
    }

    @Test
    fun skipReviewAlone_clearsAsSkipped_andARatingAfterASkipIsRated() {
        val api = Fake()
        api.lists += listOf(pr("T1"))
        api.lists += emptyList<PendingReview>()
        val cleared = mutableListOf<RateFirstCleared>()
        val f = flow(api, cleared)
        f.skipCard()
        assertTrue(api.calls.contains("skip T1"))
        assertEquals(listOf(RateFirstCleared.Skipped), cleared)

        val api2 = Fake()
        api2.lists += listOf(pr("T1"), pr("T2"))
        api2.lists += listOf(pr("T2"))
        api2.lists += emptyList<PendingReview>()
        val cleared2 = mutableListOf<RateFirstCleared>()
        val f2 = flow(api2, cleared2)
        f2.skipCard()
        f2.setStars(5)
        f2.submit()
        assertEquals(listOf(RateFirstCleared.Rated), cleared2)
    }

    @Test
    fun aNothingToRateAnswer_finishesAsGone_neverAsSaved() {
        val api = Fake()
        api.lists += listOf(pr("T1"))
        api.lists += emptyList<PendingReview>()
        api.reviewFails = refusal(409, "review-exists")
        val cleared = mutableListOf<RateFirstCleared>()
        val f = flow(api, cleared)
        f.setStars(3)
        f.submit()
        assertEquals(listOf(RateFirstCleared.Skipped), cleared)
    }

    @Test
    fun aFailedSend_saysWhy_andTheCardCanSendAgain() {
        val api = Fake()
        api.lists += listOf(pr("T1"))
        api.reviewFails = refusal(400, "note-personal-details")
        val cleared = mutableListOf<RateFirstCleared>()
        val f = flow(api, cleared)
        f.setStars(3)
        f.submit()
        assertEquals(ReviewCopy.PERSONAL_DETAILS, f.shownCard()!!.error)
        assertFalse(f.shownCard()!!.busy)
        api.reviewFails = refusal(500, "internal")
        f.neutral()
        assertEquals(ReviewCopy.FAILED, f.shownCard()!!.error)
        api.reviewFails = refusal(409, "wrong-state")
        f.skipCard()
        assertTrue("skip is a separate call", api.calls.contains("skip T1"))
        assertTrue(cleared.isEmpty())
    }

    @Test
    fun oneSendAtATime() = runBlocking {
        val api = Fake()
        api.lists += listOf(pr("T1"))
        api.gate = CompletableDeferred()
        val f = flow(api, mutableListOf())
        f.setStars(2)
        f.submit()
        assertTrue(f.shownCard()!!.busy)
        f.neutral()
        f.skipCard()
        assertEquals(1, api.calls.count { it.startsWith("review") || it.startsWith("skip") })
        api.gate!!.complete(Unit)
        Unit
    }

    @Test
    fun aSideThatCannotBeRead_offersTryAgainAndSkip_andAFailedListOffersTryAgainOnly() {
        val api = Fake()
        api.lists += listOf(pr("T1"))
        api.lists += listOf(pr("T1"))
        api.lists += emptyList<PendingReview>()
        api.side = { null }
        val cleared = mutableListOf<RateFirstCleared>()
        val f = flow(api, cleared)
        assertTrue(f.state.value.failed)
        assertNull(f.shownCard())
        api.side = { error("boom") }
        f.reload()
        assertTrue(f.state.value.failed)
        api.skipFails = refusal(500, "internal")
        f.skipFailed()
        assertFalse(f.state.value.skipping)
        assertTrue(cleared.isEmpty())
        api.skipFails = null
        f.skipFailed()
        assertEquals(listOf(RateFirstCleared.Skipped), cleared)

        val bad = Fake()
        bad.pendingFails = true
        val f2 = flow(bad, mutableListOf())
        assertEquals(PendingLoad.Error, f2.state.value.pending)
        assertTrue(f2.state.value.failed)
        assertNull(f2.state.value.current)
        f2.skipFailed()
        assertTrue(bad.calls.none { it.startsWith("skip") })
    }

    @Test
    fun aGoneSkip_readsTheListAgain() {
        val api = Fake()
        api.lists += listOf(pr("T1"))
        api.lists += emptyList<PendingReview>()
        api.side = { null }
        api.skipFails = refusal(409, "not-reviewable")
        val cleared = mutableListOf<RateFirstCleared>()
        flow(api, cleared).skipFailed()
        assertEquals(listOf(RateFirstCleared.Skipped), cleared)
    }

    @Test
    fun closed_nothingLandsAfter() = runBlocking {
        val api = Fake()
        api.lists += listOf(pr("T1"))
        api.lists += emptyList<PendingReview>()
        api.gate = CompletableDeferred()
        val cleared = mutableListOf<RateFirstCleared>()
        val f = flow(api, cleared)
        f.setStars(5)
        f.submit()
        f.close()
        api.gate!!.complete(Unit)
        assertTrue(cleared.isEmpty())
    }

    @Test
    fun parsing_keepsOnlyWellFormedTrades_andTheSideIsTheOtherRole() {
        val raw = Json.parseToJsonElement(
            """{"trades":[{"code":"T1","counterparty":"a","reviewableSince":"x"},{"code":5,"counterparty":"b"},{"code":"T3"},"junk",{"code":"T4","counterparty":"d"}]}""",
        )
        assertEquals(listOf(PendingReview("T1", "a", "x"), PendingReview("T4", "d", null)), pendingReviewsOf(raw))
        assertEquals(emptyList<PendingReview>(), pendingReviewsOf(Json.parseToJsonElement("""{"trades":{}}""")))
        assertEquals(emptyList<PendingReview>(), pendingReviewsOf(Json.parseToJsonElement("[]")))
        assertEquals("seller", ratedSideOf(Json.parseToJsonElement("""{"role":"buyer"}""")))
        assertEquals("buyer", ratedSideOf(Json.parseToJsonElement("""{"role":"seller"}""")))
        assertNull(ratedSideOf(Json.parseToJsonElement("""{"role":"poster"}""")))
        assertNull(ratedSideOf(Json.parseToJsonElement("""{}""")))
        assertTrue(nothingToRate(refusal(409, "review-exists")))
        assertTrue(nothingToRate(refusal(409, "not-reviewable")))
        assertFalse(nothingToRate(refusal(400, "review-exists")))
        assertFalse(nothingToRate(refusal(409, "wrong-state")))
        assertFalse(nothingToRate(IllegalStateException()))
        assertEquals(listOf("Fast release", "Friendly", "Clear instructions", "Would trade again"), goodPhrases("seller"))
    }

    @Test
    fun body_isTheWebsReviewInput() {
        assertEquals("""{"neutral":true}""", reviewBody(ReviewInput.Neutral).toString())
        assertEquals(
            """{"neutral":false,"stars":4,"phrases":["Friendly"],"tradeBadges":[]}""",
            reviewBody(ReviewInput.Rated(4, listOf("Friendly"), null)).toString(),
        )
        assertEquals(
            """{"neutral":false,"stars":1,"phrases":[],"tradeBadges":[],"note":"meh"}""",
            reviewBody(ReviewInput.Rated(1, emptyList(), "meh")).toString(),
        )
    }

    @Test
    fun theNote_isOneLineOfAtMost120() {
        val api = Fake()
        api.lists += listOf(pr("T1"))
        val f = flow(api, mutableListOf())
        f.setNote("a\n\nb" + "x".repeat(200))
        val n = f.shownCard()!!.note
        assertEquals(120, n.length)
        assertTrue(n.startsWith("a b"))
    }

    @Test
    fun endpoints_callTheWebsRoutes() = runBlocking {
        val requests = Collections.synchronizedList(mutableListOf<String>())
        val api = X2fApiEndpoints(
            trader = X2fSite(baseUrlProvider = { "https://x2f.example" }),
            engine = MockEngine { req ->
                val body = (req.body as? io.ktor.http.content.TextContent)?.text ?: ""
                requests += "${req.method.value} ${req.url.encodedPath} $body"
                val (status, text) = when (req.url.encodedPath) {
                    "/v1/reviews/pending" -> HttpStatusCode.OK to """{"trades":[{"code":"T1","counterparty":"a","reviewableSince":"x"}]}"""
                    "/v1/trades/T1" -> HttpStatusCode.OK to """{"role":"seller","code":"T1"}"""
                    "/v1/trades/T1/review" -> HttpStatusCode.Created to "{}"
                    "/v1/trades/T1/review/skip" -> HttpStatusCode.NoContent to ""
                    else -> HttpStatusCode.NotFound to """{"error":"not-found"}"""
                }
                respond(text, status, headersOf(HttpHeaders.ContentType, "application/json"))
            },
            cookies = X2fCookieJar(),
        ).asReviewApi()
        assertEquals(listOf(PendingReview("T1", "a", "x")), api.pending())
        assertEquals("buyer", api.ratedSide("T1"))
        api.review("T1", ReviewInput.Neutral)
        api.skip("T1")
        assertTrue(requests.toString(), requests.contains("GET /v1/reviews/pending "))
        assertTrue(requests.toString(), requests.contains("POST /v1/trades/T1/review {\"neutral\":true}"))
        assertTrue(requests.toString(), requests.contains("POST /v1/trades/T1/review/skip {}"))
        val e = runCatching { api.ratedSide("T9") }.exceptionOrNull()
        assertTrue(e is X2fApiException)
    }
}
