package com.x2f.demo

import com.x2f.demo.core.network.TradeConfirmationsDto
import com.x2f.demo.core.network.TradeViewDto
import com.x2f.demo.core.network.X2fApiEndpoints
import com.x2f.demo.core.network.X2fApiException
import com.x2f.demo.core.network.X2fSite
import com.x2f.demo.core.state.EscrowRunHandle
import com.x2f.demo.core.state.EscrowRunPhase
import com.x2f.demo.core.state.EscrowRunView
import com.x2f.demo.core.state.LiveTradeCancelFlow
import com.x2f.demo.core.state.LiveTradeCancelState
import com.x2f.demo.core.state.LiveTradeUiState
import com.x2f.demo.core.state.TradeCancelRules
import com.x2f.demo.ui.screens.cancelUiOf
import com.x2f.demo.ui.screens.minutesText
import io.ktor.client.engine.mock.MockEngine
import io.ktor.client.engine.mock.respond
import io.ktor.http.Headers
import io.ktor.http.HttpHeaders
import io.ktor.http.HttpStatusCode
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import kotlinx.serialization.json.Json
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.Timeout
import java.time.ZoneOffset
import java.util.Collections

class TradeCancelRulesTest {
    @get:Rule val timeout: Timeout = Timeout.seconds(30)

    private val json = Json { ignoreUnknownKeys = true }
    private fun t(
        role: String = "buyer",
        state: String = "secured",
        settling: String? = null,
        paidAt: String? = null,
        proposedBy: String? = null,
        received: String = "1000000000000",
        fundBy: String? = null,
        txHash: String? = null,
        confirmableAt: String? = null,
        confirmedAt: String? = null,
        settleBy: String? = null,
        paused: Boolean = false,
        dispute: Boolean = false,
    ): TradeViewDto {
        var s = LiveTradeCancelTest.view(role, state, settling, paidAt, proposedBy, received, fundBy, txHash, confirmableAt, confirmedAt, settleBy)
        if (paused) s = s.replaceFirst("{", """{"pausedAt":"2025-12-01T00:00:00.000Z",""")
        if (dispute) s = s.replaceFirst("{", """{"dispute":{"by":"buyer","at":"t"},""")
        return json.decodeFromString(TradeViewDto.serializer(), s)
    }

    private val t0 = 1_764_547_200_000L // 2025-12-01T00:00:00Z

    private fun run(phase: EscrowRunPhase = EscrowRunPhase.READY, intent: String? = null, error: String? = null, refusal: String? = null) =
        EscrowRunView(phase, error, false, refusal, null, null, null, null, null, false, intent, false, null)

    private fun ui(trade: TradeViewDto, run: EscrowRunView? = run(), cancel: LiveTradeCancelState = LiveTradeCancelState(), now: Long = t0) =
        cancelUiOf(LiveTradeUiState(tradeCode = trade.code, loading = false, trade = trade, escrowRun = run, cancel = cancel), now, ZoneOffset.UTC)

    // ── who may cancel, and when ───────────────────────────────────

    @Test
    fun theBuyerCancelsBeforeIvePaidAndNeverAfter() {
        for (s in listOf("setup", "funding", "securing", "secured")) assertTrue(s, TradeCancelRules.buyerMayCancel(t(state = s), t0))
        for (s in listOf("paid", "settling", "refunded", "released", "cancelled", "disputed", "lapsed")) assertFalse(s, TradeCancelRules.buyerMayCancel(t(state = s), t0))
        assertFalse(TradeCancelRules.buyerMayCancel(t(state = "secured", paidAt = "x"), t0))
        assertFalse(TradeCancelRules.buyerMayCancel(t(state = "securing", paidAt = "x"), t0))
        assertFalse(TradeCancelRules.buyerMayCancel(t(role = "seller", state = "secured"), t0))
    }

    @Test
    fun onceTheTimeToFundIsOverTheBuyerIsToldXIsCancellingAndHasNoCancel() {
        val f = t(state = "funding", fundBy = "2025-12-01T00:00:00.000Z")
        assertTrue(TradeCancelRules.buyerMayCancel(f, t0 - 1))
        assertFalse(TradeCancelRules.buyerMayCancel(f, t0))
        val u = ui(f, now = t0)
        assertFalse(u.showBuyerCancel)
        assertTrue(u.fundOverText!!.startsWith("The time to fund ran out."))
        // Paused for maintenance: never over; unreadable or missing: never over.
        assertFalse(TradeCancelRules.fundTimeOver(t(state = "funding", fundBy = "2025-12-01T00:00:00.000Z", paused = true), t0 + 1))
        assertFalse(TradeCancelRules.fundTimeOver(t(state = "funding", fundBy = "soon"), t0))
        assertFalse(TradeCancelRules.fundTimeOver(t(state = "setup", fundBy = "2025-12-01T00:00:00.000Z"), t0 + 1))
    }

    @Test
    fun theSellerWithdrawsOnlyItsOwnProposalWhileSecuredAndTheBuyerSeesOnlyTheSellersProposal() {
        assertEquals("propose", TradeCancelRules.sellerCancelMode("secured", null))
        assertEquals("proposed", TradeCancelRules.sellerCancelMode("funding", "seller"))
        assertEquals("none", TradeCancelRules.sellerCancelMode("secured", "buyer"))
        assertEquals("none", TradeCancelRules.sellerCancelMode("paid", "seller"))
        assertTrue(TradeCancelRules.sellerMayWithdraw(t(role = "seller", state = "secured", proposedBy = "seller")))
        assertFalse(TradeCancelRules.sellerMayWithdraw(t(role = "seller", state = "funding", proposedBy = "seller")))
        assertFalse(TradeCancelRules.sellerMayWithdraw(t(role = "buyer", state = "secured", proposedBy = "seller")))
        for (s in listOf("funding", "securing", "secured")) assertTrue(TradeCancelRules.showProposal(t(state = s, proposedBy = "seller")))
        assertFalse(TradeCancelRules.showProposal(t(state = "paid", proposedBy = "seller")))
        assertFalse(TradeCancelRules.showProposal(t(state = "secured", proposedBy = "buyer")))
        assertFalse(TradeCancelRules.showProposal(t(role = "seller", state = "secured", proposedBy = "seller")))
    }

    @Test
    fun acceptIsReadyOnlyWhileTheRunIsReadyOrSigningTheMutualCancel() {
        assertTrue(TradeCancelRules.acceptReady(run()))
        assertTrue(TradeCancelRules.acceptReady(run(EscrowRunPhase.SIGNING, "mutual-cancel")))
        assertFalse(TradeCancelRules.acceptReady(run(EscrowRunPhase.SIGNING, "release")))
        assertFalse(TradeCancelRules.acceptReady(run(EscrowRunPhase.SETTING_UP)))
        assertFalse(TradeCancelRules.acceptReady(run(EscrowRunPhase.ERROR)))
        assertFalse(TradeCancelRules.acceptReady(null))
    }

    // ── "Cancelling is likely final" ───────────────────────────────

    @Test
    fun theSheetNamesWhatComesBackOrThatNothingIsHeldYet() {
        assertEquals(
            "The 1.000000 XMR in escrow is returned and this trade closes. Be sure before you cancel. Don't send any money after you cancel. Already paid? Don't cancel: tap I've paid instead.",
            ui(t(state = "secured")).sheet!!.text,
        )
        assertTrue(ui(t(state = "funding", received = "0")).sheet!!.text.startsWith("Nothing is in escrow yet, so nothing needs refunding. Be sure"))
        assertTrue(ui(t(state = "setup", received = "0")).sheet!!.text.startsWith("Nothing is in escrow yet"))
        // Coins seen while funding: the held figure, truncated, never rounded up.
        assertEquals("0.123456", TradeCancelRules.heldXmr(t(state = "funding", received = "123456789999")))
        assertFalse(TradeCancelRules.nothingHeld(t(state = "funding", received = "1")))
        // Securing with nothing read: the trade amount, not "nothing".
        assertFalse(TradeCancelRules.nothingHeld(t(state = "securing", received = "0")))
        assertEquals("1.000000", TradeCancelRules.heldXmr(t(state = "securing", received = "0")))
        assertEquals("1.000000", TradeCancelRules.heldXmr(t(state = "securing", received = "01")))
    }

    // ── the buyer's room while the refund is built ─────────────────

    @Test
    fun buyerCancellingOffersTryAgainOnlyWhenNothingIsSavedAndSaysTheTimeLeft() {
        val settling = t(state = "settling", settling = "buyer-cancel", settleBy = "2025-12-01T01:52:00.000Z")
        val u = ui(settling).buyerCancelling!!
        assertEquals("Cancelling with sam", u.title)
        assertEquals("Returning the XMR to sam. Keep this page open.", u.headline)
        assertTrue(u.canRetry)
        assertEquals("Your device hasn't signed this cancel yet. Tap Try again to sign it in the next 1 h 52 min, or the cancel lapses.", u.unsignedText)
        assertEquals("Your device hasn't signed this cancel yet. Tap Try again to sign it now.", ui(settling, now = t0 + 7 * 3_600_000L).buyerCancelling!!.unsignedText)
        // Saved here: it only waits.
        assertFalse(ui(settling, run(intent = "buyer-cancel")).buyerCancelling!!.canRetry)
        // Another saved tap does not count (a release): Try again.
        assertTrue(ui(settling, run(intent = "release")).buyerCancelling!!.canRetry)
        // Signing, stopped, or no run: none.
        assertFalse(ui(settling, run(EscrowRunPhase.SIGNING)).buyerCancelling!!.canRetry)
        val stopped = ui(settling, run(EscrowRunPhase.ERROR, error = "escrow-failed")).buyerCancelling!!
        assertFalse(stopped.canRetry)
        assertTrue(stopped.stoppedText != null)
        assertNull(stopped.refusalText)
        assertFalse(ui(settling, null).buyerCancelling!!.canRetry)
        // Done: on its way, "Refund sent".
        val done = ui(settling, run(EscrowRunPhase.DONE)).buyerCancelling!!
        assertEquals("The XMR is on its way back to sam.", done.headline)
        assertEquals("Refund sent", done.waitLabel)
        assertFalse(done.canRetry)
        // A refusal is said with its next step.
        assertEquals("Your device couldn't settle this trade. Open a dispute.", ui(settling, run(EscrowRunPhase.SIGNING, refusal = "attempts-exhausted")).buyerCancelling!!.refusalText)
        // Not the seller, not a release.
        assertNull(ui(t(role = "seller", state = "settling", settling = "buyer-cancel")).buyerCancelling)
        assertNull(ui(t(state = "settling", settling = "release")).buyerCancelling)
    }

    // ── the seller's Confirm cancel ─────────────────────────────────

    @Test
    fun theSellersConfirmWaitsForAllTheConfirmationsAndNamesWhenItClosesByItself() {
        val settling = t(role = "seller", state = "settling", settling = "buyer-cancel")
        val s1 = ui(settling).sellerConfirm!!
        assertEquals("Waiting for the refund to be sent", s1.progress)
        assertFalse(s1.buttonEnabled)
        assertEquals("You can confirm once the returned XMR has all 10 confirmations.", s1.hint)
        val refunded = t(role = "seller", state = "refunded", settling = "buyer-cancel", txHash = "aa")
        assertEquals("Confirmations: checking…", ui(refunded).sellerConfirm!!.progress)
        val nine = ui(refunded, cancel = LiveTradeCancelState(confirmations = TradeConfirmationsDto(9, 10))).sellerConfirm!!
        assertEquals("Confirmations 9 of 10", nine.progress)
        assertFalse(nine.buttonEnabled)
        assertTrue(ui(refunded, cancel = LiveTradeCancelState(confirmations = TradeConfirmationsDto(10, 10))).sellerConfirm!!.buttonEnabled)
        val twelve = ui(refunded, cancel = LiveTradeCancelState(confirmations = TradeConfirmationsDto(12, 10))).sellerConfirm!!
        assertEquals("Confirmations 10 of 10", twelve.progress)
        assertTrue(twelve.buttonEnabled)
        assertEquals("Your input is needed to cancel this trade.", twelve.inputNeeded)
        val confirmable = t(role = "seller", state = "refunded", settling = "buyer-cancel", confirmableAt = "2025-12-01T00:00:00.000Z")
        val byServer = ui(confirmable).sellerConfirm!!
        assertTrue(byServer.buttonEnabled)
        assertEquals("Your input is needed to cancel this trade. If you don't confirm, it closes as cancelled by itself on 3 Dec 2025, 00:00.", byServer.inputNeeded)
        // In settling the server's mark is not enough.
        assertFalse(TradeCancelRules.sellerConfirmReady(t(role = "seller", state = "settling", settling = "buyer-cancel", confirmableAt = "x"), TradeConfirmationsDto(10, 10)))
        val done = ui(t(role = "seller", state = "refunded", settling = "buyer-cancel", confirmedAt = "x")).sellerConfirm!!
        assertTrue(done.confirmed)
        assertEquals("Trade cancelled", done.title)
        assertEquals("sam cancelled before paying. All the XMR is back at your refund address.", done.body)
        assertFalse(done.showButton)
        assertNull(done.inputNeeded)
        // After "I've paid", a mutual cancel, or the buyer: none.
        assertNull(ui(t(role = "seller", state = "refunded", settling = "buyer-cancel", paidAt = "x")).sellerConfirm)
        assertNull(ui(t(role = "seller", state = "refunded", settling = "mutual-cancel")).sellerConfirm)
        assertNull(ui(t(state = "refunded", settling = "buyer-cancel")).sellerConfirm)
    }

    @Test
    fun theBuyersRefundReadsCancellingUntilTheSellerConfirms() {
        assertEquals("Cancelling: returning the XMR to the seller", ui(t(state = "refunded", settling = "buyer-cancel")).buyerRefundCancelling!!.second)
        assertNull(ui(t(state = "refunded", settling = "buyer-cancel", confirmedAt = "x")).buyerRefundCancelling)
        assertNull(ui(t(state = "refunded", settling = "buyer-cancel", paidAt = "x")).buyerRefundCancelling)
        assertNull(ui(t(state = "refunded", settling = "buyer-cancel", dispute = true)).buyerRefundCancelling)
        assertNull(ui(t(state = "refunded", settling = "mutual-cancel")).buyerRefundCancelling)
    }

    // ── words ───────────────────────────────────────────────────────

    @Test
    fun refusalsAreSentencesNeverCodes() {
        assertEquals("Your device is still starting the escrow. Wait a moment, then try again.", TradeCancelRules.escrowStepText("escrow-not-running", "cancel"))
        assertEquals(TradeCancelRules.WRONG_STATE_TEXT, TradeCancelRules.escrowStepText("wrong-state", "refund"))
        assertEquals(TradeCancelRules.WRONG_STATE_TEXT, TradeCancelRules.escrowStepText("not-loaded", "cancel"))
        assertEquals("Your device couldn't sign the cancel, so nothing was sent. Try again.", TradeCancelRules.escrowStepText("not-saved", "cancel"))
        assertEquals("Couldn't start the refund. Try again.", TradeCancelRules.escrowStepText("not-saved", "refund"))
        assertEquals("It's too late for that now.", TradeCancelRules.apiRefusalText("too-late"))
        assertEquals("The escrow is not unlocked yet. Try again in a few minutes.", TradeCancelRules.apiRefusalText("not-releasable"))
        assertEquals("That didn't go through. Check your connection and try again.", TradeCancelRules.apiRefusalText(null))
    }

    @Test
    fun minutesReadAsTheWebsCountdown() {
        assertEquals("1 min", minutesText(1))
        assertEquals("0 min", minutesText(0))
        assertEquals("52 min", minutesText(52 * 60_000L))
        assertEquals("1 h", minutesText(60 * 60_000L))
        assertEquals("1 h 1 min", minutesText(60 * 60_000L + 1))
        assertEquals("48 h", minutesText(48 * 60 * 60_000L))
        assertEquals("2 d", minutesText(48 * 60 * 60_000L + 60_000L))
        assertEquals("3 d 23 h", minutesText((3 * 24 + 23) * 60 * 60_000L))
        assertEquals("3 d", minutesText(72 * 60 * 60_000L))
    }

    // ── the confirmations poll (web useConfirmations) ──────────────

    @Test
    fun theWaitBacksOffAfterThreeAnswersWithNoCountUpToFourMinutes() {
        assertEquals(listOf(15_000L, 15_000L, 15_000L, 15_000L, 30_000L, 60_000L, 120_000L, 240_000L, 240_000L), (0..8).map(TradeCancelRules::confirmationsWaitMs))
        assertEquals(240_000L, TradeCancelRules.confirmationsWaitMs(70))
    }

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Unconfined)

    @After
    fun tearDown() = scope.cancel()

    private class Poll(val answers: List<Pair<HttpStatusCode, String>>) {
        val asked = Collections.synchronizedList(mutableListOf<Int>())
        val waits = Collections.synchronizedList(mutableListOf<Long>())
        val gate = Channel<Unit>(Channel.UNLIMITED)
        @Volatile var state = LiveTradeCancelState()

        fun api(): X2fApiEndpoints {
            val engine = MockEngine { _ ->
                val i = synchronized(asked) { asked.size.also { asked += it } }
                val (status, body) = answers[minOf(i, answers.size - 1)]
                respond(body, status, Headers.build { append(HttpHeaders.ContentType, "application/json") })
            }
            return X2fApiEndpoints(trader = X2fSite(baseUrlProvider = { "https://x2f.example" }), engine = engine)
        }
    }

    private fun flow(p: Poll) = LiveTradeCancelFlow(
        LiveTradeCancelTest.CODE,
        p.api(),
        object : LiveTradeCancelFlow.Host {
            override fun trade(): TradeViewDto? = null
            override fun run(): EscrowRunHandle? = null
            override fun runView(): EscrowRunView? = null
            override suspend fun applyTrade(trade: TradeViewDto) {}
            override suspend fun reload() {}
            override fun update(f: (LiveTradeCancelState) -> LiveTradeCancelState) = synchronized(p) { p.state = f(p.state) }
            override fun cancelState() = p.state
            override fun apiFailed(e: X2fApiException) {}
        },
        scope,
        { t0 },
        sleep = { ms -> p.waits += ms; p.gate.receive() },
    )

    private suspend fun until(what: String, ok: () -> Boolean) {
        try {
            withTimeout(5_000) { while (!ok()) delay(5) }
        } catch (e: Exception) {
            throw AssertionError("timed out waiting for $what", e)
        }
    }

    private val refunded get() = t(role = "seller", state = "refunded", settling = "buyer-cancel", txHash = "aa")

    @Test
    fun thePollAsksUntilTheTargetBacksOffWithNoCountAndTreats409AsNotYet() = runBlocking {
        val none = HttpStatusCode.OK to """{"confirmations":null,"target":10}"""
        val p = Poll(listOf(none, none, none, none, HttpStatusCode.Conflict to """{"error":"not-yet"}""", HttpStatusCode.OK to """{"confirmations":4,"target":10}""", HttpStatusCode.OK to """{"confirmations":10,"target":10}"""))
        val f = flow(p)
        f.onTrade(refunded)
        for (i in 1..6) {
            until("ask $i") { p.asked.size == i && p.waits.size == i }
            p.gate.send(Unit)
        }
        until("the target") { p.asked.size == 7 }
        delay(50)
        assertEquals(listOf(15_000L, 15_000L, 15_000L, 30_000L, 15_000L, 15_000L), p.waits.toList())
        assertEquals(TradeConfirmationsDto(10, 10), p.state.confirmations)
        assertEquals(7, p.asked.size) // stopped at the target
    }

    @Test
    fun aClientErrorStopsThePollAndOnlyASellersConfirmableTradeIsAsked() = runBlocking {
        val p = Poll(listOf(HttpStatusCode.Forbidden to """{"error":"not-participant"}"""))
        val f = flow(p)
        // Not the seller's confirm, or no tx yet: nothing is asked.
        f.onTrade(t(state = "refunded", settling = "buyer-cancel", txHash = "aa"))
        f.onTrade(t(role = "seller", state = "settling", settling = "buyer-cancel"))
        f.onTrade(t(role = "seller", state = "refunded", settling = "buyer-cancel"))
        delay(50)
        assertTrue(p.asked.isEmpty())
        f.onTrade(refunded)
        until("asked") { p.asked.size == 1 }
        delay(50)
        assertTrue(p.waits.isEmpty())
        // The same trade again does not start a second poll; a new tx does.
        f.onTrade(refunded)
        delay(50)
        assertEquals(1, p.asked.size)
        f.onTrade(t(role = "seller", state = "refunded", settling = "buyer-cancel", txHash = "bb"))
        until("asked again") { p.asked.size == 2 }
        f.stop()
    }

    @Test
    fun aNewRefundStartsFromNoCountSoAnEarlierTxsCountNeverMakesConfirmReady() = runBlocking {
        // The first tx reaches its target; the second refund's poll is refused (4xx: it stops, nothing is set).
        val p = Poll(listOf(HttpStatusCode.OK to """{"confirmations":10,"target":10}""", HttpStatusCode.Forbidden to """{"error":"not-participant"}"""))
        val f = flow(p)
        f.onTrade(refunded)
        until("the first tx's count") { p.state.confirmations == TradeConfirmationsDto(10, 10) }
        val next = t(role = "seller", state = "refunded", settling = "buyer-cancel", txHash = "bb")
        f.onTrade(next)
        // Reset as the key changes, before any answer for the new tx.
        assertNull(p.state.confirmations)
        until("asked for the new tx") { p.asked.size == 2 }
        delay(50)
        assertNull(p.state.confirmations)
        assertFalse(TradeCancelRules.sellerConfirmReady(next.copy(cancelConfirmableAt = null), p.state.confirmations))
        // The same key again keeps what it has (no reset without a new poll).
        p.state = p.state.copy(confirmations = TradeConfirmationsDto(3, 10))
        f.onTrade(next)
        assertEquals(TradeConfirmationsDto(3, 10), p.state.confirmations)
        f.stop()
    }

    @Test
    fun aTradeAppliedWhileAnotherStartsThePollWaitsAndStartsNoSecondPoll() = runBlocking {
        // Each poll asks once and stops (4xx), so the number of asks is the number of polls started.
        val p = Poll(listOf(HttpStatusCode.Forbidden to """{"error":"not-participant"}"""))
        val f = flow(p)
        // The first caller is held between its key check and setting the key; a second caller for the same trade
        // comes in meanwhile.
        val held = java.util.concurrent.CountDownLatch(1)
        val go = java.util.concurrent.CountDownLatch(1)
        val first = java.util.concurrent.atomic.AtomicBoolean(true)
        f.pollStartGate = { if (first.getAndSet(false)) { held.countDown(); go.await(20, java.util.concurrent.TimeUnit.SECONDS) } }
        val a = Thread { f.onTrade(refunded) }.apply { start() }
        assertTrue(held.await(20, java.util.concurrent.TimeUnit.SECONDS))
        val b = Thread { f.onTrade(refunded) }.apply { start() }
        // The second caller waits for the first (blocked on the lock), never passing the key check on its own.
        until("the second caller waits or is through") { b.state == Thread.State.BLOCKED || b.state == Thread.State.TERMINATED }
        assertEquals(Thread.State.BLOCKED, b.state)
        go.countDown()
        a.join(20_000)
        b.join(20_000)
        until("asked") { p.asked.size == 1 }
        delay(100)
        assertEquals(1, p.asked.size)
        f.stop()
    }

    @Test
    fun aCancelledPollsLateAnswerIsDropped() = runBlocking {
        // The first tx's answer is held once it arrived; meanwhile a new refund starts its own poll (refused: nothing set).
        val p = Poll(listOf(HttpStatusCode.OK to """{"confirmations":4,"target":10}""", HttpStatusCode.Forbidden to """{"error":"not-participant"}"""))
        val f = flow(p)
        val held = java.util.concurrent.CountDownLatch(1)
        val go = java.util.concurrent.CountDownLatch(1)
        val first = java.util.concurrent.atomic.AtomicBoolean(true)
        f.pollAnswerGate = { if (first.getAndSet(false)) { held.countDown(); go.await(20, java.util.concurrent.TimeUnit.SECONDS) } }
        f.onTrade(refunded)
        assertTrue(held.await(20, java.util.concurrent.TimeUnit.SECONDS))
        f.onTrade(t(role = "seller", state = "refunded", settling = "buyer-cancel", txHash = "bb"))
        until("asked for the new tx") { p.asked.size == 2 }
        go.countDown()
        delay(200)
        // The old tx's count never lands on the new refund.
        assertNull(p.state.confirmations)
        f.stop()
    }

}
