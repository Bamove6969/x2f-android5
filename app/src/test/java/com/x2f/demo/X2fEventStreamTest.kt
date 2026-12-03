package com.x2f.demo

import com.x2f.demo.core.network.KtorSseConnector
import com.x2f.demo.core.network.SseLineSource
import com.x2f.demo.core.network.SseConnector
import com.x2f.demo.core.network.SseParser
import com.x2f.demo.core.network.SseResponse
import com.x2f.demo.core.network.X2fEventStream
import com.x2f.demo.core.network.X2fEventStreamConfig
import com.x2f.demo.core.network.X2fLiveEvent
import com.x2f.demo.core.network.X2fStreamSignal
import com.x2f.demo.core.network.X2fStreamState
import io.ktor.client.HttpClient
import io.ktor.client.engine.mock.MockEngine
import io.ktor.client.engine.mock.respond
import io.ktor.http.HttpHeaders
import io.ktor.http.HttpStatusCode
import io.ktor.http.headersOf
import java.io.IOException
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.toList
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class X2fEventStreamTest {

    // ---- fakes ---------------------------------------------------------------------------------

    /** One timed line of a fake stream body: delivered [afterMs] after the previous one. */
    private data class Line(val text: String, val afterMs: Long = 0)

    private sealed interface Step {
        data class Status(val code: Int, val retryAfterSeconds: Long? = null) : Step
        /** A 200 stream; ends with EOF, or hangs silently when [hang]. */
        data class Stream(val lines: List<Line>, val hang: Boolean = false) : Step
        data object Fail : Step
    }

    private class FakeConnector(private val scope: TestScope, steps: List<Step>) : SseConnector {
        private val queue = ArrayDeque(steps)
        val connectTimes = mutableListOf<Long>()
        val lastEventIds = mutableListOf<String?>()

        override suspend fun connect(lastEventId: String?, handler: suspend (SseResponse) -> Unit) {
            connectTimes += scope.testScheduler.currentTime
            lastEventIds += lastEventId
            when (val step = queue.removeFirstOrNull() ?: Step.Fail) {
                Step.Fail -> throw IOException("connection refused")
                is Step.Status -> handler(SseResponse(step.code, step.retryAfterSeconds, SseLineSource { null }))
                is Step.Stream -> {
                    val it = step.lines.iterator()
                    handler(
                        SseResponse(200, null, SseLineSource {
                            if (it.hasNext()) {
                                val l = it.next()
                                delay(l.afterMs)
                                l.text
                            } else if (step.hang) {
                                awaitCancellation()
                            } else {
                                null
                            }
                        }),
                    )
                }
            }
        }
    }

    private val noJitter = X2fEventStreamConfig(jitter = 0.0)

    private fun TestScope.stream(connector: SseConnector, config: X2fEventStreamConfig = noJitter) =
        X2fEventStream(connector, config, nowMs = { testScheduler.currentTime })

    private fun TestScope.collect(stream: X2fEventStream, forMs: Long): List<X2fStreamSignal> {
        val out = mutableListOf<X2fStreamSignal>()
        val job = launch { stream.connect().toList(out) }
        advanceTimeBy(forMs)
        runCurrent()
        job.cancel()
        return out
    }

    private fun List<X2fStreamSignal>.states() = filterIsInstance<X2fStreamSignal.State>().map { it.state }
    private fun List<X2fStreamSignal>.events() = filterIsInstance<X2fStreamSignal.Event>().map { it.event }
    private fun List<X2fStreamSignal>.resyncs() = filterIsInstance<X2fStreamSignal.Resync>()

    // ---- parser --------------------------------------------------------------------------------

    @Test
    fun parserJoinsMultiLineDataAndSkipsComments() {
        val p = SseParser(3000)
        assertNull(p.feed(": heartbeat"))
        assertNull(p.feed("data: line one"))
        assertNull(p.feed(":"))
        assertNull(p.feed("data:line two"))
        assertNull(p.feed("data"))
        val f = p.feed("")!!
        assertEquals("line one\nline two\n", f.data)
        assertEquals("message", f.type)
        assertNull(f.id)
    }

    @Test
    fun parserHonoursRetryAndIgnoresBadRetry() {
        val p = SseParser(1000)
        assertNull(p.feed("retry: 3000"))
        assertNull(p.feed("")) // blank line with no data dispatches nothing
        assertEquals(3000L, p.retryMs)
        p.feed("retry: 12abc")
        p.feed("retry: -5")
        p.feed("retry:")
        assertEquals(3000L, p.retryMs)
    }

    @Test
    fun parserTracksEventTypeIdAndBom() {
        val p = SseParser(3000)
        p.feed("\uFEFFevent: ping")
        p.feed("id: 42")
        p.feed("data: {}")
        val f = p.feed("")!!
        assertEquals("ping", f.type)
        assertEquals("42", f.id)
        assertEquals("42", p.lastEventId)
        // The type resets after dispatch, the id persists.
        p.feed("data: x")
        val g = p.feed("")!!
        assertEquals("message", g.type)
        assertEquals("42", g.id)
    }

    @Test
    fun parserDropsHalfEventOnReset() {
        val p = SseParser(3000)
        p.feed("data: partial")
        p.resetEvent()
        assertNull(p.feed(""))
    }

    @Test
    fun decodesEveryLiveEventShape() {
        assertEquals(X2fLiveEvent.Trade("AB12", "funded"), X2fLiveEvent.decode("""{"type":"trade","code":"AB12","state":"funded"}"""))
        assertEquals(X2fLiveEvent.Accepted("AB12", "bob"), X2fLiveEvent.decode("""{"type":"accepted","code":"AB12","by":"bob"}"""))
        assertEquals(X2fLiveEvent.Chat("c1"), X2fLiveEvent.decode("""{"type":"chat","chat":"c1"}"""))
        assertEquals(X2fLiveEvent.Nudge("amy", "trade"), X2fLiveEvent.decode("""{"type":"nudge","from":"amy","context":"trade"}"""))
        assertEquals(X2fLiveEvent.LoginApproval("p1"), X2fLiveEvent.decode("""{"type":"login-approval","id":"p1"}"""))
        assertEquals(X2fLiveEvent.ModeratorJoined("AB12", "mod"), X2fLiveEvent.decode("""{"type":"moderator-joined","code":"AB12","username":"mod"}"""))
        assertEquals(X2fLiveEvent.ProofRequested("AB12", "mod"), X2fLiveEvent.decode("""{"type":"proof-requested","code":"AB12","username":"mod"}"""))
        assertEquals(X2fLiveEvent.Unknown("future", """{"type":"future"}"""), X2fLiveEvent.decode("""{"type":"future"}"""))
        assertEquals(X2fLiveEvent.Unknown(null, "not json"), X2fLiveEvent.decode("not json"))
        assertEquals("trade", (X2fLiveEvent.decode("""{"type":"trade"}""") as X2fLiveEvent.Unknown).type)
    }

    // ---- reconnect loop ------------------------------------------------------------------------

    @Test
    fun deliversEventsAndResyncsAfterEveryConnect() = runTest {
        val connector = FakeConnector(
            this,
            listOf(
                Step.Stream(listOf(Line("retry: 3000"), Line(""), Line("""data: {"type":"chat","chat":"c1"}"""), Line(""))),
                Step.Stream(listOf(Line("""data: {"type":"trade","code":"T1","state":"paid"}"""), Line("")), hang = true),
            ),
        )
        val out = collect(stream(connector), 10_000)
        assertEquals(listOf(X2fLiveEvent.Chat("c1"), X2fLiveEvent.Trade("T1", "paid")), out.events())
        assertEquals(listOf(false, true), out.resyncs().map { it.reconnect })
        // Resync comes right after Connected, before any event of that connection.
        val firstResync = out.indexOfFirst { it is X2fStreamSignal.Resync }
        val firstEvent = out.indexOfFirst { it is X2fStreamSignal.Event }
        assertTrue(firstResync < firstEvent)
        assertEquals(X2fStreamState.Connected, (out[firstResync - 1] as X2fStreamSignal.State).state)
    }

    @Test
    fun serverCutAfterHealthyStreamReconnectsAfterRetry() = runTest {
        // Server's 10-minute cut: heartbeats every 25 s, then EOF at 600 s.
        val beats = List(24) { Line(":", afterMs = 25_000) }
        val connector = FakeConnector(
            this,
            listOf(
                Step.Stream(listOf(Line("retry: 3000"), Line("")) + beats),
                Step.Stream(emptyList(), hang = true),
            ),
        )
        collect(stream(connector), 650_000) // the second stream goes silent; its 60 s watchdog fires at 663 s
        assertEquals(listOf(0L, 603_000L), connector.connectTimes)
    }

    @Test
    fun networkFailuresBackOffExponentiallyFromRetry() = runTest {
        val connector = FakeConnector(this, emptyList()) // every connect fails
        val out = collect(stream(connector, noJitter.copy(maxBackoffMs = 20_000)), 70_000)
        // 3 s, 6 s, 12 s, then capped at 20 s.
        assertEquals(listOf(0L, 3_000L, 9_000L, 21_000L, 41_000L, 61_000L), connector.connectTimes)
        val waits = out.states().filterIsInstance<X2fStreamState.Waiting>()
        assertEquals(listOf(3_000L, 6_000L, 12_000L, 20_000L, 20_000L, 20_000L), waits.map { it.delayMs })
        assertTrue(waits.all { it.reason == X2fStreamState.Reason.NETWORK })
    }

    @Test
    fun jitterStaysWithinBoundsAndNeverUnderRetry() = runTest {
        val connector = FakeConnector(this, emptyList())
        val s = X2fEventStream(
            connector,
            X2fEventStreamConfig(jitter = 0.5, maxBackoffMs = 60_000),
            random = kotlin.random.Random(7),
            nowMs = { testScheduler.currentTime },
        )
        val waits = collect(s, 400_000).states().filterIsInstance<X2fStreamState.Waiting>()
        assertTrue(waits.size >= 6)
        waits.forEach { w ->
            val full = minOf(60_000L, 3_000L shl (w.attempt - 1).coerceAtMost(20))
            assertTrue("attempt ${w.attempt}: ${w.delayMs}", w.delayMs in maxOf(3_000L, full / 2)..full)
        }
    }

    @Test
    fun heartbeatSilenceCountsAsDeadConnection() = runTest {
        val connector = FakeConnector(
            this,
            listOf(
                Step.Stream(listOf(Line("retry: 3000"), Line("")), hang = true),
                Step.Stream(emptyList(), hang = true),
            ),
        )
        val out = collect(stream(connector), 70_000)
        // Silent for 60 s → dropped; the stream was up > 30 s so attempt 1 → 3 s.
        assertEquals(listOf(0L, 63_000L), connector.connectTimes)
        val wait = out.states().filterIsInstance<X2fStreamState.Waiting>().single()
        assertEquals(X2fStreamState.Reason.HEARTBEAT_TIMEOUT, wait.reason)
        assertEquals(2, out.resyncs().size)
    }

    @Test
    fun heartbeatsKeepConnectionAlive() = runTest {
        val connector = FakeConnector(
            this,
            listOf(Step.Stream(List(10) { Line(":", afterMs = 25_000) }, hang = true)),
        )
        collect(stream(connector), 300_000)
        // 250 s of beats then 60 s of silence: still the single first connection at 300 s.
        assertEquals(listOf(0L), connector.connectTimes)
    }

    @Test
    fun unauthorizedStopsAndReportsLoggedOut() = runTest {
        val connector = FakeConnector(this, listOf(Step.Fail, Step.Status(401)))
        val s = stream(connector)
        val out = mutableListOf<X2fStreamSignal>()
        s.connect().toList(out) // completes on its own
        assertEquals(X2fStreamState.LoggedOut, out.states().last())
        assertEquals(2, connector.connectTimes.size)
        assertTrue(out.resyncs().isEmpty())
    }

    @Test
    fun busyBacksOffHarder() = runTest {
        val connector = FakeConnector(
            this,
            listOf(Step.Status(429), Step.Status(429), Step.Status(429), Step.Stream(emptyList(), hang = true)),
        )
        val out = collect(stream(connector), 260_000) // before the open stream's heartbeat watchdog (270 s)
        assertEquals(listOf(0L, 30_000L, 90_000L, 210_000L), connector.connectTimes)
        val waits = out.states().filterIsInstance<X2fStreamState.Waiting>()
        assertTrue(waits.all { it.reason == X2fStreamState.Reason.BUSY })
        assertEquals(1, out.resyncs().size)
    }

    @Test
    fun retryAfterHeaderIsAFloor() = runTest {
        val connector = FakeConnector(this, listOf(Step.Status(429, retryAfterSeconds = 120), Step.Stream(emptyList(), hang = true)))
        collect(stream(connector), 170_000)
        assertEquals(listOf(0L, 120_000L), connector.connectTimes)
    }

    @Test
    fun quickDropsDoNotResetBackoff() = runTest {
        // Opens fine, then EOF at once, three times: must not hammer every 3 s.
        val connector = FakeConnector(
            this,
            listOf(Step.Stream(emptyList()), Step.Stream(emptyList()), Step.Stream(emptyList()), Step.Stream(emptyList(), hang = true)),
        )
        collect(stream(connector), 60_000)
        assertEquals(listOf(0L, 3_000L, 9_000L, 21_000L), connector.connectTimes)
    }

    @Test
    fun lastEventIdSentOnlyOnceServerSendsIds() = runTest {
        val connector = FakeConnector(
            this,
            listOf(
                Step.Stream(listOf(Line("""data: {"type":"chat","chat":"c"}"""), Line(""))),
                Step.Stream(listOf(Line("id: 7"), Line("""data: {"type":"chat","chat":"c"}"""), Line(""))),
                Step.Stream(emptyList(), hang = true),
            ),
        )
        collect(stream(connector), 60_000)
        assertEquals(listOf(null, null, "7"), connector.lastEventIds)
    }

    @Test
    fun startIsSingleInstanceAndScopeCancellationStops() = runTest {
        val connector = FakeConnector(this, listOf(Step.Stream(listOf(Line("""data: {"type":"chat","chat":"c"}"""), Line("")), hang = true)))
        val s = stream(connector)
        val received = mutableListOf<X2fStreamSignal>()
        val collector = launch { s.signals.collect { received += it } }
        runCurrent()
        val owner = kotlinx.coroutines.CoroutineScope(coroutineContext + kotlinx.coroutines.Job(coroutineContext[kotlinx.coroutines.Job]))
        val first = s.start(owner)
        val second = s.start(owner)
        assertTrue(first === second)
        runCurrent()
        assertEquals(X2fStreamState.Connected, s.state.value)
        assertEquals(listOf(X2fLiveEvent.Chat("c")), received.events())
        assertEquals(1, received.resyncs().size)
        owner.coroutineContext[kotlinx.coroutines.Job]!!.cancel() // app went to background
        runCurrent()
        assertEquals(X2fStreamState.Idle, s.state.value)
        assertEquals(1, connector.connectTimes.size)
        collector.cancel()
    }

    // ---- Ktor transport over MockEngine ----------------------------------------------------------

    @Test
    fun ktorConnectorSendsCookieAndStreamsLines() = runBlocking {
        var seenAccept: String? = null
        var seenCookie: String? = null
        var seenLastId: String? = "unset"
        var seenUrl: String? = null
        val engine = MockEngine { request ->
            seenUrl = request.url.toString()
            seenAccept = request.headers[HttpHeaders.Accept]
            seenCookie = request.headers[HttpHeaders.Cookie]
            seenLastId = request.headers["Last-Event-ID"]
            respond(
                "retry: 3000\n\n:\n\ndata: {\"type\":\"chat\",\"chat\":\"c1\"}\n\n",
                HttpStatusCode.OK,
                headersOf(HttpHeaders.ContentType, "text/event-stream; charset=utf-8"),
            )
        }
        val connector = KtorSseConnector(HttpClient(engine), { "https://api.example/ " }, { "x2f_session=abc" })
        val lines = mutableListOf<String>()
        var status = 0
        connector.connect(null) { r ->
            status = r.status
            while (true) lines += r.body.readLine() ?: break
        }
        assertEquals(200, status)
        assertEquals("https://api.example/v1/events", seenUrl)
        assertEquals("text/event-stream", seenAccept)
        assertEquals("x2f_session=abc", seenCookie)
        assertNull(seenLastId)
        assertEquals(listOf("retry: 3000", "", ":", "", """data: {"type":"chat","chat":"c1"}""", ""), lines)
    }

    @Test
    fun ktorConnectorPassesStatusRetryAfterAndLastEventId() = runBlocking {
        var seenLastId: String? = null
        val engine = MockEngine { request ->
            seenLastId = request.headers["Last-Event-ID"]
            respond("""{"error":"busy"}""", HttpStatusCode.TooManyRequests, headersOf(HttpHeaders.RetryAfter, "45"))
        }
        val connector = KtorSseConnector(HttpClient(engine), { "https://api.example" }, { null })
        var response: Pair<Int, Long?>? = null
        connector.connect("9") { r -> response = r.status to r.retryAfterSeconds }
        assertEquals(429 to 45L, response)
        assertEquals("9", seenLastId)
    }
}
