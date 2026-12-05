package com.x2f.demo

import com.x2f.demo.core.escrow.SignalType
import com.x2f.demo.core.network.TradeConfirmationsDto
import com.x2f.demo.core.network.X2fApiError
import com.x2f.demo.core.network.X2fApiException
import com.x2f.demo.core.state.EscrowRunAction
import com.x2f.demo.core.state.EscrowRunHandle
import com.x2f.demo.core.state.EscrowRunPhase
import com.x2f.demo.core.state.EscrowRunRefused
import com.x2f.demo.core.state.EscrowRunStatus
import com.x2f.demo.core.state.EscrowRunView
import com.x2f.demo.core.state.LiveActionResult
import com.x2f.demo.core.state.RefundBusy
import com.x2f.demo.core.state.RefundEvent
import com.x2f.demo.core.state.RefundPending
import com.x2f.demo.core.state.RefundTimerRefusal
import com.x2f.demo.core.state.SellerRefundApi
import com.x2f.demo.core.state.SellerRefundController
import com.x2f.demo.core.state.SellerRefundCopy
import com.x2f.demo.core.state.SellerRefundRuns
import com.x2f.demo.core.state.SellerRefundState
import com.x2f.demo.ui.screens.RefundHandOffKind
import com.x2f.demo.ui.screens.SellerRefundUi
import com.x2f.demo.ui.screens.refundStillNeeded
import com.x2f.demo.ui.screens.sellerRefundUiOf
import kotlinx.coroutines.CompletableDeferred
import com.x2f.demo.ui.screens.SellerRefundText
import kotlinx.coroutines.launch
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.async
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.emptyFlow
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.Timeout
import java.math.BigInteger
import java.util.Collections

class SellerRefundControllerTest {
    @get:Rule
    val timeout: Timeout = Timeout.seconds(30)

    private val posts: MutableList<String> = Collections.synchronizedList(mutableListOf())
    private fun snapshot(): List<String> = synchronized(posts) { posts.toList() }
    private fun count(p: String): Int = synchronized(posts) { posts.count { it == p } }

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
    private val min = RefundFixtures.MIN
    private val payBy = RefundFixtures.PAY_BY

    /** The device clock; moves only through [advance]. */
    @Volatile private var device = payBy + min
    private fun advance(ms: Long) { device += ms }

    private fun apiError(status: Int, code: String) = X2fApiException(status, X2fApiError.Other(code), null, "POST", "/v1/x")

    private inner class FakeApi : SellerRefundApi {
        val postFailures = ArrayDeque<Exception>()
        var nudgeFailure: Exception? = null
        val confirmations = ArrayDeque<Any>()
        var gate: CompletableDeferred<Unit>? = null
        var refreshes = 0

        override suspend fun postEvent(code: String, event: RefundEvent) {
            gate?.await()
            synchronized(postFailures) { postFailures.removeFirstOrNull() }?.let { throw it }
            posts += "post ${event.wire}"
        }

        override suspend fun nudge(to: String, context: String) {
            nudgeFailure?.let { throw it }
            posts += "nudge $to $context"
        }

        override suspend fun confirmations(code: String): TradeConfirmationsDto {
            posts += "confirmations"
            val next = synchronized(confirmations) { confirmations.removeFirstOrNull() } ?: TradeConfirmationsDto(null, 10)
            if (next is Exception) throw next
            return next as TradeConfirmationsDto
        }
    }

    private inner class FakeRun(window: Int? = RefundFixtures.WINDOW) : EscrowRunHandle {
        override val status = MutableStateFlow(EscrowRunStatus(phase = EscrowRunPhase.READY, role = "seller", attestedPayWindowMin = window))
        var failSignal = 0
        var failBuild = 0

        override suspend fun act(action: EscrowRunAction) {
            when (action) {
                is EscrowRunAction.Signal -> {
                    if (failSignal-- > 0) throw EscrowRunRefused("signal-not-sent")
                    posts += "signal ${action.type.wire}"
                }
                EscrowRunAction.BuildRefund -> {
                    if (failBuild-- > 0) throw EscrowRunRefused("wrong-state")
                    posts += "build"
                }
                else -> posts += "other $action"
            }
        }
    }

    private val api = FakeApi()
    private var run: EscrowRunHandle? = FakeRun()

    /** The room's action lock as the controller sees it: held means every refund tap is refused `busy`. */
    @Volatile private var roomLockHeld = false
    private var exclusiveCalls = 0

    private fun controller(pollMs: Long = 50): SellerRefundController = SellerRefundController(
        code = RefundFixtures.CODE,
        api = api,
        scope = scope,
        trades = emptyFlow(),
        escrow = { run },
        refresh = { api.refreshes++ },
        deviceNowMs = { device },
        confirmationsPollMs = pollMs,
        confirmationsMaxPollMs = pollMs * 4,
        exclusive = { block ->
            synchronized(this) { exclusiveCalls++ }
            if (roomLockHeld) LiveActionResult.Refused("busy") else block()
        },
    )

    @After
    fun tearDown() {
        scope.cancel()
        SellerRefundRuns.forget()
    }

    private suspend fun until(what: String, ok: () -> Boolean) {
        try {
            withTimeout(10_000) { while (!ok()) delay(5) }
        } catch (e: Exception) {
            throw AssertionError("timed out waiting for: $what (${snapshot()})", e)
        }
    }

    @Test
    fun cancelPostsSignalsAndBuildsThenReReads() = runBlocking {
        val c = controller()
        c.onTrade(RefundFixtures.view(serverNow = payBy + 1))
        assertEquals(LiveActionResult.Done, c.cancelAndRefund())
        assertEquals(listOf("post request-refund", "signal trade.refund-request", "build"), snapshot())
        assertEquals(1, api.refreshes)
        assertNull(c.state.value.busy)
        assertFalse(c.state.value.error)
    }

    @Test
    fun beforePayByByTheServerClockNothingIsPostedWhateverTheDeviceClockSays() = runBlocking {
        advance(10 * min) // the device clock 10 min ahead
        val c = controller()
        c.onTrade(RefundFixtures.view(serverNow = payBy))
        assertTrue(c.cancelAndRefund() is LiveActionResult.Refused)
        assertEquals(emptyList<String>(), snapshot())
        val ui = sellerRefundUiOf(RefundFixtures.view(serverNow = payBy), null, SellerRefundState(), c.serverNowMs(), device)
        assertNull(ui) // the window-ended view is not even open
    }

    @Test
    fun theServerClockRunsOnFromTheLastView() = runBlocking {
        val c = controller()
        c.onTrade(RefundFixtures.view(serverNow = payBy))
        assertEquals(payBy, c.serverNowMs())
        advance(1)
        assertEquals(payBy + 1, c.serverNowMs())
        assertEquals(LiveActionResult.Done, c.cancelAndRefund())
    }

    @Test
    fun noAttestedTimeToPayOnThisDeviceKeepsCancelLocked() = runBlocking {
        run = FakeRun(window = null)
        val c = controller()
        c.onTrade(RefundFixtures.view(serverNow = payBy + 1))
        assertEquals(LiveActionResult.Refused(RefundTimerRefusal.UNATTESTED), c.cancelAndRefund())
        run = null
        assertEquals(LiveActionResult.Refused(RefundTimerRefusal.UNATTESTED), c.cancelAndRefund())
        run = FakeRun(window = 90) // another window than the view's
        assertEquals(LiveActionResult.Refused(RefundTimerRefusal.MISMATCH), c.cancelAndRefund())
        assertEquals(emptyList<String>(), snapshot())
        val ui = sellerRefundUiOf(RefundFixtures.view(serverNow = payBy + 1), null, SellerRefundState(), c.serverNowMs(), device) as SellerRefundUi.WindowEnded
        assertFalse(ui.cancelEnabled)
        assertTrue(ui.cancelLockedText != null)
    }

    @Test
    fun aDeviceClockFarBehindKeepsCancelLocked() = runBlocking {
        advance(-12 * min) // the device clock at payBy - 11 min
        val c = controller()
        c.onTrade(RefundFixtures.view(serverNow = payBy + 1))
        assertEquals(LiveActionResult.Refused(RefundTimerRefusal.CLOCK), c.cancelAndRefund())
        assertEquals(emptyList<String>(), snapshot())
    }

    @Test
    fun aRefusedRequestSendsNoSignalNoTxSetSaysSoAndReReads() = runBlocking {
        synchronized(api.postFailures) { api.postFailures += apiError(409, "wrong-state") }
        val c = controller()
        c.onTrade(RefundFixtures.view(serverNow = payBy + 1))
        assertEquals(LiveActionResult.Failed("wrong-state"), c.cancelAndRefund())
        assertEquals(emptyList<String>(), snapshot())
        assertTrue(c.state.value.error)
        assertNull(c.state.value.extendRefused) // never CantDoThat for the cancel
        assertEquals(1, api.refreshes)
    }

    @Test
    fun aSecondTapWhileRunningIsRefusedAndPostsOnce() = runBlocking {
        api.gate = CompletableDeferred()
        val c = controller()
        c.onTrade(RefundFixtures.view(serverNow = payBy + 1))
        val first = async(Dispatchers.Default) { c.cancelAndRefund() }
        until("busy") { c.state.value.busy == RefundBusy.REFUND }
        assertEquals(LiveActionResult.Refused("busy"), c.cancelAndRefund())
        assertEquals(LiveActionResult.Refused("busy"), c.extend())
        val ui = sellerRefundUiOf(RefundFixtures.view(serverNow = payBy + 1), null, c.state.value, c.serverNowMs(), device) as SellerRefundUi.WindowEnded
        assertFalse(ui.cancelEnabled)
        assertFalse(ui.extendEnabled)
        api.gate!!.complete(Unit)
        assertEquals(LiveActionResult.Done, first.await())
        assertEquals(1, count("post request-refund"))
    }

    @Test
    fun extendPostsThenSignalsThenReReads() = runBlocking {
        val c = controller()
        c.onTrade(RefundFixtures.view(serverNow = payBy))
        assertEquals(LiveActionResult.Done, c.extend())
        assertEquals(listOf("post extend", "signal trade.extend"), snapshot())
        assertEquals(1, api.refreshes)
        c.onTrade(RefundFixtures.view(serverNow = payBy - 1))
        assertTrue(c.extend() is LiveActionResult.Refused)
        c.onTrade(RefundFixtures.view(extensions = 2, serverNow = payBy + 1))
        assertTrue(c.extend() is LiveActionResult.Refused)
        assertEquals(1, count("post extend"))
    }

    @Test
    fun aFailedExtendSignalIsRetriedWithoutASecondExtend() = runBlocking {
        (run as FakeRun).failSignal = 1
        val c = controller()
        c.onTrade(RefundFixtures.view(serverNow = payBy + 1))
        assertTrue(c.extend() is LiveActionResult.Failed)
        assertTrue(c.state.value.error)
        // The re-read view already counts the extension (and moved payBy): the retry still only signals.
        c.onTrade(RefundFixtures.view(extensions = 1, payBy = payBy + 30 * min, serverNow = payBy + 31 * min))
        assertEquals(LiveActionResult.Done, c.extend())
        assertFalse(c.state.value.error)
        assertEquals(listOf("post extend", "signal trade.extend"), snapshot())
        // A new extension, once the last one finished, posts again.
        assertEquals(LiveActionResult.Done, c.extend())
        assertEquals(2, count("post extend"))
    }

    @Test
    fun noExtensionsLeftOpensCantDoThatNotTryAgain() = runBlocking {
        synchronized(api.postFailures) { api.postFailures += apiError(409, "no-extensions-left") }
        val c = controller()
        c.onTrade(RefundFixtures.view(serverNow = payBy + 1))
        c.extend()
        val r = c.state.value.extendRefused
        assertEquals("no-extensions-left", r?.code)
        assertEquals(SellerRefundCopy.NO_EXTENSIONS_LEFT, r?.text)
        assertEquals(SellerRefundCopy.EXTEND_TITLE, r?.title)
        assertFalse(c.state.value.error)
        c.dismissExtendRefused()
        assertNull(c.state.value.extendRefused)
        // Another rule code with no words of its own is "try again".
        synchronized(api.postFailures) { api.postFailures += apiError(429, "too-soon") }
        c.extend()
        assertTrue(c.state.value.error)
        assertNull(c.state.value.extendRefused)
    }

    @Test
    fun nudgeByPublicNameWithTheTradeAsContext() = runBlocking {
        val c = controller()
        c.onTrade(RefundFixtures.view(serverNow = payBy + 1))
        assertEquals(LiveActionResult.Done, c.nudge())
        assertEquals(listOf("nudge sam_b ${RefundFixtures.CODE}"), snapshot())
        assertEquals(SellerRefundCopy.NUDGE_SENT, c.state.value.nudgeLine)
        assertEquals(0, api.refreshes) // a nudge unlocks nothing
        api.nudgeFailure = apiError(429, "too-soon")
        c.nudge()
        assertNull(c.state.value.nudgeLine)
        assertEquals(SellerRefundCopy.NUDGE_TOO_SOON, c.state.value.nudgeLimit?.text)
        c.dismissNudgeLimit()
        api.nudgeFailure = apiError(409, "no-shared-context")
        c.nudge()
        assertEquals(SellerRefundCopy.TRY_AGAIN, c.state.value.nudgeLine)
        assertNull(c.state.value.nudgeLimit)
        api.nudgeFailure = IllegalStateException("offline")
        c.nudge()
        assertEquals(SellerRefundCopy.TRY_AGAIN, c.state.value.nudgeLine)
        c.onTrade(RefundFixtures.view(role = "buyer", serverNow = payBy + 1))
        assertTrue(c.nudge() is LiveActionResult.Refused)
    }

    @Test
    fun aFailedSignalIsFinishedByTheRefundViewWhichBuildsOnce() = runBlocking {
        (run as FakeRun).failSignal = 1
        val c = controller()
        c.onTrade(RefundFixtures.view(serverNow = payBy + 1))
        assertTrue(c.cancelAndRefund() is LiveActionResult.Failed)
        assertEquals(listOf("post request-refund"), snapshot())
        // The API took the cancel: the view flips to the refund in progress, which resumes the same run.
        c.onTrade(RefundFixtures.view(state = "settling", settling = "auto-refund", serverNow = payBy + 2))
        until("built") { count("build") == 1 && c.state.value.pending == RefundPending.NONE }
        assertEquals(listOf("post request-refund", "signal trade.refund-request", "build"), snapshot())
        // A later view of the same refund does not run it again.
        c.onTrade(RefundFixtures.view(state = "settling", settling = "auto-refund", serverNow = payBy + 3))
        delay(50)
        assertEquals(1, count("build"))
    }

    @Test
    fun aFailedBuildShowsRetryAndRetryBuildsOnceMoreWithoutAnotherEventOrSignal() = runBlocking {
        (run as FakeRun).failBuild = 2
        val c = controller()
        c.onTrade(RefundFixtures.view(serverNow = payBy + 1))
        c.cancelAndRefund()
        c.onTrade(RefundFixtures.view(state = "settling", settling = "auto-refund", serverNow = payBy + 2))
        until("failed") { c.state.value.pending == RefundPending.FAILED }
        val ui = sellerRefundUiOf(RefundFixtures.view(state = "settling", settling = "auto-refund"), null, c.state.value, c.serverNowMs(), device)
        assertTrue((ui as SellerRefundUi.Refunding).retry)
        assertEquals(LiveActionResult.Done, c.retryRefund())
        assertEquals(RefundPending.NONE, c.state.value.pending)
        assertEquals(listOf("post request-refund", "signal trade.refund-request", "build"), snapshot())
        // Retry is only for the refund in progress.
        c.onTrade(RefundFixtures.view(serverNow = payBy + 1))
        assertEquals(LiveActionResult.Refused("not-refunding"), c.retryRefund())
    }

    @Test
    fun everyRefundTapRespectsTheRoomsActionLock() = runBlocking {
        val c = controller()
        c.onTrade(RefundFixtures.view(serverNow = payBy + 1))
        roomLockHeld = true // a cancel (or I've paid, Release) is running in the room
        assertEquals(LiveActionResult.Refused("busy"), c.cancelAndRefund())
        assertEquals(LiveActionResult.Refused("busy"), c.extend())
        assertEquals(emptyList<String>(), snapshot())
        assertNull(c.state.value.busy)
        roomLockHeld = false
        assertEquals(LiveActionResult.Done, c.extend())
        assertEquals(LiveActionResult.Done, c.cancelAndRefund())
        c.onTrade(RefundFixtures.view(state = "settling", settling = "auto-refund", serverNow = payBy + 2))
        delay(100)
        roomLockHeld = true
        val before = snapshot()
        assertEquals(LiveActionResult.Refused("busy"), c.retryRefund())
        assertEquals(before, snapshot())
        assertEquals(5, synchronized(this) { exclusiveCalls })
        // The room's busy keeps the refund buttons off.
        val now = payBy + 1
        val ui = sellerRefundUiOf(RefundFixtures.view(serverNow = now), runView(), SellerRefundState(), now, now, roomBusy = true) as SellerRefundUi.WindowEnded
        assertFalse(ui.cancelEnabled)
        assertFalse(ui.extendEnabled)
    }

    @Test
    fun aBusyRefusalIsShownUntilTheNextTapGetsThrough() = runBlocking {
        val c = controller()
        val now = payBy + 1
        c.onTrade(RefundFixtures.view(serverNow = now))
        roomLockHeld = true
        assertEquals(LiveActionResult.Refused("busy"), c.extend())
        assertTrue(c.state.value.busyRefused)
        val ended = sellerRefundUiOf(RefundFixtures.view(serverNow = now), runView(), c.state.value, now, now) as SellerRefundUi.WindowEnded
        assertEquals(SellerRefundCopy.ROOM_BUSY, ended.busyLine)
        roomLockHeld = false
        assertEquals(LiveActionResult.Done, c.extend())
        assertFalse(c.state.value.busyRefused)
        val after = sellerRefundUiOf(RefundFixtures.view(serverNow = now), runView(), c.state.value, now, now) as SellerRefundUi.WindowEnded
        assertNull(after.busyLine)
        // A refusal by the card's own rules is not a busy room.
        roomLockHeld = true
        c.extend()
        roomLockHeld = false
        c.onTrade(RefundFixtures.view(extensions = 2, serverNow = now))
        assertEquals(LiveActionResult.Refused("not-allowed"), c.extend())
        assertFalse(c.state.value.busyRefused)
    }

    @Test
    fun retryIsOffWhileTheRoomIsBusyAndSaysWhyWhenRefused() {
        val v = RefundFixtures.view(state = "settling", settling = "auto-refund")
        val failed = SellerRefundState(pending = RefundPending.FAILED)
        val free = sellerRefundUiOf(v, null, failed, 0, 0) as SellerRefundUi.Refunding
        assertTrue(free.retry)
        assertTrue(free.retryEnabled)
        assertNull(free.busyLine)
        val busy = sellerRefundUiOf(v, null, failed, 0, 0, roomBusy = true) as SellerRefundUi.Refunding
        assertTrue(busy.retry)
        assertFalse(busy.retryEnabled)
        val blocked = sellerRefundUiOf(v, null, failed, 0, 0, sessionBlocked = true) as SellerRefundUi.Refunding
        assertFalse(blocked.retryEnabled)
        val running = sellerRefundUiOf(v, null, SellerRefundState(pending = RefundPending.RUNNING), 0, 0) as SellerRefundUi.Refunding
        assertFalse(running.retryEnabled)
        val refused = sellerRefundUiOf(v, null, failed.copy(busyRefused = true), 0, 0) as SellerRefundUi.Refunding
        assertEquals(SellerRefundCopy.ROOM_BUSY, refused.busyLine)
    }

    @Test
    fun noRunOnThisDeviceSaysToOpenTheTradeWhereTheEscrowIs() {
        val now = payBy + 1
        val here = sellerRefundUiOf(RefundFixtures.view(serverNow = now), null, SellerRefundState(), now, now) as SellerRefundUi.WindowEnded
        assertEquals("This device hasn’t verified this trade’s time to pay yet, so cancelling is locked for now.", here.cancelLockedText)
        val elsewhere = sellerRefundUiOf(RefundFixtures.view(serverNow = now), null, SellerRefundState(), now, now, escrowNotHere = true) as SellerRefundUi.WindowEnded
        assertEquals(
            "This device doesn’t hold this trade’s escrow, so it can’t cancel it. If you set the trade up on another device, open it there.",
            elsewhere.cancelLockedText,
        )
        assertFalse(elsewhere.cancelEnabled)
        // Only the unattested lock changes: a mismatch says the same wherever the escrow is.
        val mismatch = sellerRefundUiOf(RefundFixtures.view(serverNow = now), runView(window = 90), SellerRefundState(), now, now, escrowNotHere = true) as SellerRefundUi.WindowEnded
        assertEquals(SellerRefundText.LOCKED_MISMATCH, mismatch.cancelLockedText)
    }

    @Test
    fun aSellerWhoLeftWhileTheCancelPostedIsResumedOnReopenWithoutPostingAgain() = runBlocking {
        val gate = CompletableDeferred<Unit>()
        api.gate = gate
        val c = controller()
        c.onTrade(RefundFixtures.view(serverNow = payBy + 1))
        val tap = scope.launch { c.cancelAndRefund() }
        until("posting") { SellerRefundRuns.startedRefundRun(RefundFixtures.CODE) != null }
        tap.cancelAndJoin() // the room closed mid-post; the API took the cancel
        api.gate = null
        api.postFailures += apiError(409, "wrong-state") // a second post would be refused
        val reopened = controller()
        reopened.onTrade(RefundFixtures.view(state = "settling", settling = "auto-refund", serverNow = payBy + 2))
        until("resumed") { reopened.state.value.pending == RefundPending.NONE && count("build") == 1 }
        assertEquals(listOf("signal trade.refund-request", "build"), snapshot())
        assertEquals(LiveActionResult.Done, reopened.retryRefund())
        assertEquals(1, count("build"))
    }

    @Test
    fun aFailedRefundWaitsForRetryAndIsNotRetriedByEveryNewView() = runBlocking {
        (run as FakeRun).failBuild = 1
        val c = controller()
        c.onTrade(RefundFixtures.view(state = "settling", settling = "auto-refund", serverNow = payBy + 2))
        until("failed") { c.state.value.pending == RefundPending.FAILED }
        c.onTrade(RefundFixtures.view(state = "settling", settling = "auto-refund", serverNow = payBy + 3))
        delay(100)
        assertEquals(RefundPending.FAILED, c.state.value.pending)
        assertEquals(0, count("build"))
        assertEquals(LiveActionResult.Done, c.retryRefund())
        assertEquals(1, count("build"))
    }

    @Test
    fun aCancelFromAnotherDeviceNeverPostsHereItSignalsAndBuildsOnce() = runBlocking {
        val c = controller()
        // The window-ended view was shown here but never tapped.
        c.onTrade(RefundFixtures.view(serverNow = payBy + 1))
        c.onTrade(RefundFixtures.view(state = "settling", settling = "auto-refund", serverNow = payBy + 2))
        until("built") { count("build") == 1 && c.state.value.pending == RefundPending.NONE }
        assertEquals(listOf("signal trade.refund-request", "build"), snapshot())
        // A second room on the same process (a reload of the screen) does not ask again.
        val again = controller()
        again.onTrade(RefundFixtures.view(state = "settling", settling = "auto-refund", serverNow = payBy + 2))
        delay(50)
        assertEquals(listOf("signal trade.refund-request", "build"), snapshot())
    }

    @Test
    fun aCancelRunFinishedBeforeTheFlipIsNotSentAgain() = runBlocking {
        val c = controller()
        c.onTrade(RefundFixtures.view(serverNow = payBy + 1))
        c.cancelAndRefund()
        c.onTrade(RefundFixtures.view(state = "settling", settling = "auto-refund", serverNow = payBy + 2))
        delay(50)
        assertEquals(listOf("post request-refund", "signal trade.refund-request", "build"), snapshot())
    }

    @Test
    fun withNoRunOnThisDeviceTheRefundViewFailsAndSaysNotHere() = runBlocking {
        run = null
        val c = controller()
        c.onTrade(RefundFixtures.view(state = "settling", settling = "auto-refund", serverNow = payBy + 2))
        until("failed") { c.state.value.pending == RefundPending.FAILED }
        val ui = sellerRefundUiOf(RefundFixtures.view(state = "settling", settling = "auto-refund"), null, c.state.value, c.serverNowMs(), device) as SellerRefundUi.Refunding
        assertEquals(RefundHandOffKind.NOT_HERE, ui.handOff.kind)
        assertEquals(emptyList<String>(), snapshot())
    }

    @Test
    fun refundedCountsConfirmationsUntilComplete() = runBlocking {
        synchronized(api.confirmations) {
            api.confirmations += TradeConfirmationsDto(3, 10)
            api.confirmations += TradeConfirmationsDto(10, 10)
            api.confirmations += TradeConfirmationsDto(11, 10)
        }
        val c = controller()
        val refunded = RefundFixtures.view(state = "refunded", settling = "auto-refund", txHash = "ab".repeat(32), serverNow = payBy + 100 * min)
        c.onTrade(refunded)
        until("complete") { c.state.value.confirmations?.confirmations == 10 }
        delay(200)
        assertEquals(2, count("confirmations")) // stops once complete
        val ui = sellerRefundUiOf(refunded, null, c.state.value, c.serverNowMs(), device) as SellerRefundUi.Refunded
        assertTrue(ui.done)
        assertEquals("10 of 10 confirmations. The trade is complete.", ui.confirmationsLine)
    }

    @Test
    fun confirmationsStopOnAClientErrorAndWaitForATxHash() = runBlocking {
        synchronized(api.confirmations) { api.confirmations += apiError(403, "forbidden") }
        val c = controller()
        c.onTrade(RefundFixtures.view(state = "refunded", settling = "auto-refund", txHash = null, serverNow = payBy + 100 * min))
        delay(150)
        assertEquals(0, count("confirmations"))
        c.onTrade(RefundFixtures.view(state = "refunded", settling = "auto-refund", txHash = "cd".repeat(32), serverNow = payBy + 100 * min))
        until("asked") { count("confirmations") == 1 }
        delay(200)
        assertEquals(1, count("confirmations"))
        assertNull(c.state.value.confirmations)
    }

    @Test
    fun confirmationsKeepAskingThroughA409AndAServerError() = runBlocking {
        synchronized(api.confirmations) {
            api.confirmations += apiError(409, "wrong-state")
            api.confirmations += apiError(500, "internal")
            api.confirmations += TradeConfirmationsDto(10, 10)
        }
        val c = controller()
        c.onTrade(RefundFixtures.view(state = "refunded", settling = "auto-refund", txHash = "ef".repeat(32), serverNow = payBy + 100 * min))
        until("complete") { c.state.value.confirmations?.confirmations == 10 }
        assertEquals(3, count("confirmations"))
    }

    // ----- the screen model ------------------------------------------------------------------

    private fun runView(
        phase: EscrowRunPhase = EscrowRunPhase.SIGNING,
        error: String? = null,
        retryable: Boolean = false,
        handedOff: Boolean = false,
        amount: BigInteger? = null,
        window: Int? = RefundFixtures.WINDOW,
    ) = EscrowRunView.of(
        EscrowRunStatus(phase = phase, error = error, retryable = retryable, handedOff = handedOff, amountAtomic = amount, attestedPayWindowMin = window),
    )

    @Test
    fun theWindowEndedViewOffersCancelFirstAndExtendOnlyWhileAllowed() {
        val now = payBy + 1
        val ui = sellerRefundUiOf(RefundFixtures.view(serverNow = now), runView(), SellerRefundState(), now, now) as SellerRefundUi.WindowEnded
        assertTrue(ui.cancelEnabled)
        assertNull(ui.cancelLockedText)
        assertTrue(ui.offerExtend)
        assertTrue(ui.extendEnabled)
        assertEquals("sam_b", ui.name)
        assertEquals("1.010000", ui.heldXmr)
        assertEquals("sepa", ui.methodName)
        val after2 = sellerRefundUiOf(RefundFixtures.view(extensions = 2), runView(), SellerRefundState(), now, now) as SellerRefundUi.WindowEnded
        assertFalse(after2.offerExtend)
        assertTrue(after2.cancelEnabled)
        val blocked = sellerRefundUiOf(RefundFixtures.view(), runView(), SellerRefundState(), now, now, sessionBlocked = true) as SellerRefundUi.WindowEnded
        assertFalse(blocked.cancelEnabled)
        assertFalse(blocked.extendEnabled)
        assertNull(sellerRefundUiOf(RefundFixtures.view(), runView(), SellerRefundState(), null, now))
        assertNull(sellerRefundUiOf(null, runView(), SellerRefundState(), now, now))
    }

    @Test
    fun theXmrOwedIsThisDevicesExactAmountNotTheApis() {
        val now = payBy + 1
        val mine = BigInteger("1000000000001")
        val ui = sellerRefundUiOf(RefundFixtures.view(), runView(amount = mine), SellerRefundState(), now, now) as SellerRefundUi.WindowEnded
        assertEquals("1.000000000001", ui.owedXmr)
        val api = sellerRefundUiOf(RefundFixtures.view(), null, SellerRefundState(), now, now) as SellerRefundUi.WindowEnded
        assertEquals("1.000000", api.owedXmr)
    }

    @Test
    fun theRefundViewSaysWhatItNeedsFromThisDevice() {
        val v = RefundFixtures.view(state = "settling", settling = "auto-refund")
        fun kind(e: EscrowRunView?) = (sellerRefundUiOf(v, e, SellerRefundState(), 0, 0) as SellerRefundUi.Refunding).handOff.kind
        assertEquals(RefundHandOffKind.KEEP_OPEN, kind(runView()))
        assertEquals(RefundHandOffKind.KEEP_OPEN, kind(runView(phase = EscrowRunPhase.READY)))
        assertEquals(RefundHandOffKind.HANDED_OFF, kind(runView(handedOff = true)))
        assertEquals(RefundHandOffKind.DONE, kind(runView(phase = EscrowRunPhase.DONE, handedOff = true)))
        assertEquals(RefundHandOffKind.NOT_HERE, kind(runView(phase = EscrowRunPhase.IDLE)))
        assertEquals(RefundHandOffKind.NOT_HERE, kind(null))
        assertEquals(RefundHandOffKind.STOPPED_RETRYABLE, kind(runView(phase = EscrowRunPhase.ERROR, error = "escrow-failed", retryable = true)))
        assertEquals(RefundHandOffKind.STOPPED_FOR_GOOD, kind(runView(phase = EscrowRunPhase.ERROR, error = "escrow-failed")))
        assertTrue(refundStillNeeded(runView()))
        assertFalse(refundStillNeeded(runView(handedOff = true)))
        assertFalse(refundStillNeeded(runView(phase = EscrowRunPhase.DONE)))
        assertFalse(refundStillNeeded(runView(phase = EscrowRunPhase.IDLE)))
        assertFalse(refundStillNeeded(runView(phase = EscrowRunPhase.ERROR, error = "escrow-failed", retryable = true)))
        assertFalse(refundStillNeeded(null))
    }

    @Test
    fun theRefundedViewCountsToTenAndShowsOnlyAStoppedEscrow() {
        val v = RefundFixtures.view(state = "refunded", settling = "auto-refund")
        val waiting = sellerRefundUiOf(v, runView(phase = EscrowRunPhase.DONE), SellerRefundState(), 0, 0) as SellerRefundUi.Refunded
        assertFalse(waiting.done)
        assertNull(waiting.handOff)
        val some = sellerRefundUiOf(v, null, SellerRefundState(confirmations = TradeConfirmationsDto(4, 10)), 0, 0) as SellerRefundUi.Refunded
        assertEquals("4 of 10 confirmations. The trade is complete at 10.", some.confirmationsLine)
        assertFalse(some.done)
        val over = sellerRefundUiOf(v, null, SellerRefundState(confirmations = TradeConfirmationsDto(12, 10)), 0, 0) as SellerRefundUi.Refunded
        assertEquals("10 of 10 confirmations. The trade is complete.", over.confirmationsLine)
        val stopped = sellerRefundUiOf(v, runView(phase = EscrowRunPhase.ERROR, error = "escrow-failed"), SellerRefundState(), 0, 0) as SellerRefundUi.Refunded
        assertEquals(RefundHandOffKind.STOPPED_FOR_GOOD, stopped.handOff?.kind)
        assertTrue(sellerRefundUiOf(RefundFixtures.view(role = "buyer", state = "settling", settling = "auto-refund"), null, SellerRefundState(), 0, 0) is SellerRefundUi.SellerCancelled)
    }

    @Test
    fun theSignalActionIsTheRunsOwn() = runBlocking {
        val c = controller()
        c.deps.signal(SignalType.EXTEND)
        c.deps.buildRefund()
        assertEquals(listOf("signal trade.extend", "build"), snapshot())
        run = null
        val e = runCatching { c.deps.signal(SignalType.EXTEND) }.exceptionOrNull()
        assertEquals("escrow-not-running", (e as? EscrowRunRefused)?.reason)
    }
}
