package com.x2f.demo

import com.x2f.demo.core.escrow.SignalType
import com.x2f.demo.core.state.RefundEvent
import com.x2f.demo.core.state.RefundFlowDeps
import com.x2f.demo.core.state.RefundRunInterrupted
import com.x2f.demo.core.state.RefundSteps
import com.x2f.demo.core.state.SellerRefundFlow
import com.x2f.demo.core.state.SellerRefundRuns
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import kotlinx.coroutines.yield
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotSame
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Rule
import org.junit.Test
import org.junit.rules.Timeout
import java.util.Collections

class SellerRefundFlowTest {
    @get:Rule
    val timeout: Timeout = Timeout.seconds(30)

    private val posts: MutableList<String> = Collections.synchronizedList(mutableListOf())

    private fun snapshot(): List<String> = synchronized(posts) { posts.toList() }

    /** Records every call in [posts]; each `fail*` counter makes that many calls throw first. */
    private inner class Deps(val tag: String = "") : RefundFlowDeps {
        var failPost = 0
        var failSignal = 0
        var failBuild = 0
        var gate: CompletableDeferred<Unit>? = null

        override suspend fun post(event: RefundEvent) {
            gate?.await()
            if (failPost-- > 0) throw IllegalStateException("refused")
            posts += "${tag}post ${event.wire}"
        }

        override suspend fun signal(type: SignalType) {
            if (failSignal-- > 0) throw IllegalStateException("signal")
            posts += "${tag}signal ${type.wire}"
        }

        override suspend fun buildRefund() {
            if (failBuild-- > 0) throw IllegalStateException("build")
            posts += "${tag}build"
        }
    }

    @After
    fun tearDown() = SellerRefundRuns.forget()

    private suspend fun RefundSteps.tryRun(): Throwable? = try {
        invoke()
        null
    } catch (e: Exception) {
        e
    }

    @Test
    fun cancelPostsThenSignalsThenBuildsEachOnce() = runBlocking {
        val run = SellerRefundFlow.cancelAndRefundSteps(Deps())
        run()
        run() // done: a no-op
        assertEquals(listOf("post request-refund", "signal trade.refund-request", "build"), snapshot())
        assertTrue(run.done())
    }

    @Test
    fun aRefusedRequestSendsNoSignalAndBuildsNothing() = runBlocking {
        val d = Deps().apply { failPost = 1 }
        val run = SellerRefundFlow.cancelAndRefundSteps(d)
        assertTrue(run.tryRun() is IllegalStateException)
        assertEquals(emptyList<String>(), snapshot())
        assertTrue(run.started())
        assertFalse(run.done())
    }

    @Test
    fun aRetryAfterAFailedSignalResumesThereWithoutASecondPost() = runBlocking {
        val d = Deps().apply { failSignal = 1 }
        val run = SellerRefundFlow.cancelAndRefundSteps(d)
        assertTrue(run.tryRun() != null)
        assertEquals(listOf("post request-refund"), snapshot())
        run()
        assertEquals(listOf("post request-refund", "signal trade.refund-request", "build"), snapshot())
    }

    @Test
    fun aRetryAfterAFailedBuildSendsTheSignalOnlyOnce() = runBlocking {
        val d = Deps().apply { failBuild = 2 }
        val run = SellerRefundFlow.cancelAndRefundSteps(d)
        assertTrue(run.tryRun() != null)
        assertTrue(run.tryRun() != null)
        run()
        assertEquals(listOf("post request-refund", "signal trade.refund-request", "build"), snapshot())
    }

    @Test
    fun extendPostsThenSignalsAndBuildsNothing() = runBlocking {
        SellerRefundFlow.extendSteps(Deps())()
        assertEquals(listOf("post extend", "signal trade.extend"), snapshot())
        val refused = SellerRefundFlow.extendSteps(Deps().apply { failPost = 1 })
        assertTrue(refused.tryRun() != null)
        assertEquals(listOf("post extend", "signal trade.extend"), snapshot())
    }

    @Test
    fun aDoubleTapWhileRunningSharesTheRunInFlight() = runBlocking {
        val d = Deps().apply { gate = CompletableDeferred() }
        val run = SellerRefundFlow.cancelAndRefundSteps(d)
        val first = async(Dispatchers.Default, start = CoroutineStart.UNDISPATCHED) { run() }
        withTimeout(5_000) { while (!run.started()) yield() }
        // UNDISPATCHED: the second tap joins the run in flight before the gate opens (see the test below).
        val second = async(Dispatchers.Default, start = CoroutineStart.UNDISPATCHED) { run() }
        assertFalse(second.isCompleted)
        d.gate!!.complete(Unit)
        first.await()
        second.await()
        assertEquals(listOf("post request-refund", "signal trade.refund-request", "build"), snapshot())
    }

    @Test
    fun aSharedRunsFailureReachesEveryCallerAndTheNextCallStartsAgain() = runBlocking {
        val d = Deps().apply { gate = CompletableDeferred(); failSignal = 1 }
        val run = SellerRefundFlow.cancelAndRefundSteps(d)
        val first = async(Dispatchers.Default) { run.tryRun() }
        withTimeout(5_000) { while (!run.started()) yield() }
        // UNDISPATCHED: the second call runs here until it suspends, which is on the run in flight (the first is held
        // at the gate), so it has joined that run before the gate opens. Dispatched, it could start after the first
        // failed and begin a new run of its own (signal then succeeds: no failure to share).
        val second = async(Dispatchers.Default, start = CoroutineStart.UNDISPATCHED) { run.tryRun() }
        assertFalse(second.isCompleted)
        d.gate!!.complete(Unit)
        assertTrue(first.await() is IllegalStateException)
        assertTrue(second.await() is IllegalStateException)
        run()
        assertEquals(listOf("post request-refund", "signal trade.refund-request", "build"), snapshot())
    }

    @Test
    fun aCancelledFirstCallerLeavesTheCursorAndOthersSeeAnInterruption() = runBlocking {
        val d = Deps().apply { gate = CompletableDeferred() }
        val run = SellerRefundFlow.cancelAndRefundSteps(d)
        val first = launch(Dispatchers.Default) { run() }
        withTimeout(5_000) { while (!run.started()) yield() }
        // UNDISPATCHED: the second caller has joined the first's run (held at the gate) before the first is cancelled.
        val second = async(Dispatchers.Default, start = CoroutineStart.UNDISPATCHED) { run.tryRun() }
        assertFalse(second.isCompleted)
        first.cancelAndJoin()
        d.gate!!.complete(Unit)
        assertTrue(second.await() is RefundRunInterrupted)
        run()
        assertEquals(listOf("post request-refund", "signal trade.refund-request", "build"), snapshot())
    }

    @Test
    fun startedAndDoneReportTheCursor() = runBlocking {
        val run = RefundSteps(listOf({ posts += "a" }, { posts += "b" }))
        assertFalse(run.started())
        assertFalse(run.done())
        run()
        assertTrue(run.started())
        assertTrue(run.done())
        val empty = RefundSteps(emptyList())
        assertTrue(empty.done())
    }

    @Test
    fun oneRefundRunPerTradeDoneOrNot() = runBlocking {
        val a = SellerRefundRuns.refundRun("T1", Deps())
        assertSame(a, SellerRefundRuns.refundRun("T1", Deps()))
        a()
        assertSame(a, SellerRefundRuns.refundRun("T1", Deps()))
        SellerRefundRuns.refundRun("T1", Deps())() // a second tap after it finished posts nothing
        assertEquals(listOf("post request-refund", "signal trade.refund-request", "build"), snapshot())
        assertNotSame(a, SellerRefundRuns.refundRun("T2", Deps()))
    }

    @Test
    fun aRunCreatedButNeverCalledIsNotPendingNorStarted() {
        SellerRefundRuns.refundRun("T1", Deps())
        assertNull(SellerRefundRuns.pendingRefundRun("T1"))
        assertNull(SellerRefundRuns.startedRefundRun("T1"))
        assertNull(SellerRefundRuns.pendingRefundRun("nope"))
    }

    @Test
    fun aHalfDoneRunIsPendingAFinishedOneIsStartedOnly() = runBlocking {
        val d = Deps().apply { failSignal = 1 }
        val r = SellerRefundRuns.refundRun("T1", d)
        assertTrue(r.tryRun() != null)
        assertSame(r, SellerRefundRuns.pendingRefundRun("T1"))
        assertSame(r, SellerRefundRuns.startedRefundRun("T1"))
        r()
        assertNull(SellerRefundRuns.pendingRefundRun("T1"))
        assertSame(r, SellerRefundRuns.startedRefundRun("T1"))
    }

    @Test
    fun aResumedRunCallsTheDepsItWasLastGiven() = runBlocking {
        val old = Deps("old:").apply { failSignal = 1 }
        val r = SellerRefundRuns.refundRun("T1", old)
        assertTrue(r.tryRun() != null)
        SellerRefundRuns.pendingRefundRun("T1", Deps("new:"))!!()
        assertEquals(listOf("old:post request-refund", "new:signal trade.refund-request", "new:build"), snapshot())
    }

    @Test
    fun aRetriedTapRunsOnTheDepsOfTheLatestTap() = runBlocking {
        val r = SellerRefundRuns.refundRun("T1", Deps("old:").apply { failSignal = 1 })
        assertTrue(r.tryRun() != null)
        SellerRefundRuns.refundRun("T1", Deps("new:"))()
        assertEquals(listOf("old:post request-refund", "new:signal trade.refund-request", "new:build"), snapshot())
    }

    @Test
    fun theResumeRunNeverPostsAndRunsOncePerTrade() = runBlocking {
        val r = SellerRefundRuns.refundResume("T1", Deps())
        r()
        SellerRefundRuns.refundResume("T1", Deps())()
        assertEquals(listOf("signal trade.refund-request", "build"), snapshot())
        // runFor: no Cancel run started here, so the resume run.
        assertSame(r, SellerRefundRuns.runFor("T1", Deps()))
    }

    @Test
    fun runForPrefersThisProcesssOwnCancelRun() = runBlocking {
        val d = Deps().apply { failBuild = 1 }
        val own = SellerRefundRuns.refundRun("T1", d)
        assertTrue(own.tryRun() != null)
        val r = SellerRefundRuns.runFor("T1", Deps("now:"))
        assertSame(own, r)
        r()
        assertEquals(listOf("post request-refund", "signal trade.refund-request", "now:build"), snapshot())
        synchronized(posts) { for (p in posts) if (p.startsWith("now:signal")) fail("signal twice") }
    }

    @Test
    fun anOwnRunLeftWhileItsPostRanIsResumedWithoutPostingAgain() = runBlocking {
        val gate = CompletableDeferred<Unit>()
        val d = Deps("left:").apply { this.gate = gate }
        val own = SellerRefundRuns.refundRun("T1", d)
        val job = launch { own.tryRun() }
        while (!own.started()) delay(5)
        // The seller leaves the room mid-post: the run is cancelled at step 0 (the API took the cancel meanwhile).
        job.cancelAndJoin()
        assertTrue(own.stalledAtStart())
        val r = SellerRefundRuns.runFor("T1", Deps("now:"))
        assertNotSame(own, r)
        assertSame(SellerRefundRuns.refundResume("T1", Deps("now:")), r)
        r()
        assertEquals(listOf("now:signal trade.refund-request", "now:build"), snapshot())
        // A retry runs nothing again.
        SellerRefundRuns.runFor("T1", Deps("again:"))()
        assertEquals(2, snapshot().size)
    }

    @Test
    fun anOwnRunStillPostingOrPastItsPostStaysTheRun() = runBlocking {
        val gate = CompletableDeferred<Unit>()
        val own = SellerRefundRuns.refundRun("T1", Deps().apply { this.gate = gate })
        val job = launch { own.tryRun() }
        while (!own.started()) delay(5)
        assertFalse(own.stalledAtStart()) // in flight
        assertSame(own, SellerRefundRuns.runFor("T1", Deps("now:")))
        gate.complete(Unit)
        job.join()
        assertSame(own, SellerRefundRuns.runFor("T1", Deps("now:")))
        assertEquals(listOf("post request-refund", "now:signal trade.refund-request", "now:build"), snapshot())
    }
}
