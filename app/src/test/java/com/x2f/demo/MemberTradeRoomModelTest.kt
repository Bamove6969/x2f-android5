package com.x2f.demo

import com.x2f.demo.core.state.GRANT_UNAVAILABLE
import com.x2f.demo.core.network.ApiErrorBody
import com.x2f.demo.core.network.DisputeViewDto
import com.x2f.demo.core.network.OpenDisputeRequest
import com.x2f.demo.core.network.TradeConfirmationsDto
import com.x2f.demo.core.network.TradeEventRequest
import com.x2f.demo.core.network.LockedRateDto
import com.x2f.demo.core.network.TradeViewDto
import com.x2f.demo.core.network.TraderSummaryDto
import com.x2f.demo.core.network.X2fApiError
import com.x2f.demo.core.network.X2fApiException
import com.x2f.demo.core.network.X2fLiveEvent
import com.x2f.demo.core.network.X2fStreamSignal
import com.x2f.demo.core.network.X2fStreamState
import com.x2f.demo.core.state.LiveTradeEventSource
import com.x2f.demo.core.state.MEMBER_KEYS_BOX
import com.x2f.demo.core.state.MemberRoomScreen
import com.x2f.demo.core.state.MemberStep
import com.x2f.demo.core.state.MemberTradeLoad
import com.x2f.demo.core.state.MemberTradeRoomApi
import com.x2f.demo.core.state.MemberTradeRoomModel
import com.x2f.demo.core.state.LiveTradeAction
import com.x2f.demo.core.state.DisputeOpenRules
import com.x2f.demo.core.state.TradeCancelRules
import com.x2f.demo.core.state.LiveActionResult
import com.x2f.demo.core.state.MemberSlot
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.runCurrent
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonElement
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

@OptIn(ExperimentalCoroutinesApi::class)
class MemberTradeRoomModelTest {
    private val scope = TestScope(StandardTestDispatcher())

    @After
    fun tearDown() = scope.cancel()

    private class FakeEvents : LiveTradeEventSource {
        override val state = MutableStateFlow<X2fStreamState>(X2fStreamState.Connected)
        override val signals = MutableSharedFlow<X2fStreamSignal>(extraBufferCapacity = 16)
        override val resync = MutableStateFlow<X2fStreamSignal.Resync?>(X2fStreamSignal.Resync(reconnect = false, connection = 1))
    }

    private fun view(code: String = CODE, state: String = "funding", role: String = "seller") = TradeViewDto(
        code = code, role = role, poster = "seller", state = state, counterparty = TraderSummaryDto(displayName = "bob"),
        methodId = "sepa", amountAtomic = "1", fiatCents = "1", lockedRate = LockedRateDto(currency = "EUR", centsPerXmr = "1"),
        maxFiatCents = "1", receivedAtomic = "0", takenAt = "2026-12-01T00:00:00Z", serverNow = "2026-12-01T00:00:00Z",
    )

    private fun apiError(status: Int, code: String) =
        X2fApiException(status, X2fApiError.from(ApiErrorBody(error = code), null), ApiErrorBody(error = code), "GET", "/v1/trades/x")

    /** Every call refused unless a test sets it. */
    private open class BaseApi : MemberTradeRoomApi {
        override suspend fun trade(code: String): TradeViewDto = throw IllegalStateException("trade")
        override suspend fun teamMe(): JsonElement = throw IllegalStateException("teamMe")
        override suspend fun postEvent(code: String, event: TradeEventRequest): TradeViewDto = throw IllegalStateException("postEvent")
        override suspend fun confirmations(code: String): TradeConfirmationsDto = throw IllegalStateException("confirmations")
        override suspend fun open(code: String, body: OpenDisputeRequest): DisputeViewDto = throw IllegalStateException("open")
    }

    private class FakeApi(var trade: () -> TradeViewDto, var team: () -> JsonElement) : BaseApi() {
        val tradeReads = mutableListOf<String>()
        var teamReads = 0
        val posts = mutableListOf<String>()
        var post: (String) -> TradeViewDto = { throw IllegalStateException("post") }
        var confirms: () -> TradeConfirmationsDto = { throw IllegalStateException("confirmations") }
        val confirmReads = mutableListOf<String>()
        val disputes = mutableListOf<OpenDisputeRequest>()
        var dispute: (OpenDisputeRequest) -> DisputeViewDto = { throw IllegalStateException("open") }
        override suspend fun trade(code: String): TradeViewDto {
            tradeReads += code
            return trade.invoke()
        }

        override suspend fun teamMe(): JsonElement {
            teamReads++
            return team.invoke()
        }

        override suspend fun postEvent(code: String, event: TradeEventRequest): TradeViewDto {
            posts += event.type
            return post(event.type)
        }

        override suspend fun confirmations(code: String): TradeConfirmationsDto {
            confirmReads += code
            return confirms()
        }

        override suspend fun open(code: String, body: OpenDisputeRequest): DisputeViewDto {
            disputes += body
            return dispute(body)
        }
    }

    private fun team(vararg ids: String): JsonElement =
        Json.parseToJsonElement("""{"groups":[{"boxes":[${ids.joinToString(",") { """{"id":"$it"}""" }}]}]}""")

    private val events = FakeEvents()

    private fun model(api: FakeApi) = MemberTradeRoomModel(CODE, api, events, scope)

    @Test
    fun readsTheTradeAndTheBoxes_andWorksOutTheStep() {
        val api = FakeApi({ view() }, { team(MEMBER_KEYS_BOX, "trades-fund") })
        val m = model(api)
        assertEquals(MemberRoomScreen.Loading, m.screen)
        assertNull(m.state.value.boxes)
        scope.runCurrent()
        assertEquals(MemberRoomScreen.Ready(view()), m.screen)
        assertEquals(listOf(MEMBER_KEYS_BOX, "trades-fund"), m.state.value.boxes)
        assertEquals(MemberStep.FUND, m.state.value.step(CODE))
        assertEquals(listOf(CODE), api.tradeReads)
        assertEquals(1, api.teamReads)
    }

    @Test
    fun aFailedBoxesReadIsNoBox() {
        val m = model(FakeApi({ view() }, { throw apiError(403, "forbidden") }))
        scope.runCurrent()
        assertEquals(emptyList<String>(), m.state.value.boxes)
        assertNull(m.state.value.step(CODE))
    }

    @Test
    fun aViewOfAnotherTradeFailsClosed() {
        val m = model(FakeApi({ view(code = OTHER) }, { team(MEMBER_KEYS_BOX, "trades-fund") }))
        scope.runCurrent()
        assertEquals(MemberRoomScreen.Mismatch, m.screen)
        assertNull(m.state.value.step(CODE))
    }

    @Test
    fun a404IsMissing_andAnotherFailureKeepsTheLastGoodView() {
        val api = FakeApi({ throw apiError(500, "internal") }, { team() })
        val m = model(api)
        scope.runCurrent()
        assertEquals(MemberRoomScreen.Failed, m.screen)
        api.trade = { view() }
        m.refresh()
        scope.runCurrent()
        assertEquals(MemberRoomScreen.Ready(view()), m.screen)
        api.trade = { throw apiError(503, "unavailable") }
        m.refresh()
        scope.runCurrent()
        assertEquals(MemberRoomScreen.Ready(view()), m.screen)
        api.trade = { throw RuntimeException("network") }
        m.refresh()
        scope.runCurrent()
        assertEquals(MemberRoomScreen.Ready(view()), m.screen)
        api.trade = { throw apiError(404, "not-found") }
        m.refresh()
        scope.runCurrent()
        assertEquals(MemberRoomScreen.Missing, m.screen)
        // A 404 on the first read too.
        val n = MemberTradeRoomModel(CODE, FakeApi({ throw apiError(404, "not-found") }, { team() }), events, scope)
        scope.runCurrent()
        assertEquals(MemberRoomScreen.Missing, n.screen)
    }

    @Test
    fun pollsEveryFifteenSeconds() {
        val api = FakeApi({ view() }, { team() })
        model(api)
        scope.runCurrent()
        assertEquals(1, api.tradeReads.size)
        scope.advanceTimeBy(MemberTradeRoomModel.POLL_MS - 1)
        scope.runCurrent()
        assertEquals(1, api.tradeReads.size)
        scope.advanceTimeBy(1)
        scope.runCurrent()
        assertEquals(2, api.tradeReads.size)
        scope.advanceTimeBy(MemberTradeRoomModel.POLL_MS)
        scope.runCurrent()
        assertEquals(3, api.tradeReads.size)
        assertEquals(1, api.teamReads)
    }

    @Test
    fun readsAgainOnThisTradesLiveEvent_andOnAReconnect_only() {
        var n = 0
        val api = FakeApi({ view(state = if (n++ == 0) "funding" else "securing") }, { team() })
        val m = model(api)
        scope.runCurrent()
        assertEquals(1, api.tradeReads.size)
        events.signals.tryEmit(X2fStreamSignal.Event(X2fLiveEvent.Trade("abcdefghjkmnpqrs", "securing")))
        scope.runCurrent()
        assertEquals(2, api.tradeReads.size)
        assertEquals("securing", (m.screen as MemberRoomScreen.Ready).view.state)
        events.signals.tryEmit(X2fStreamSignal.Event(X2fLiveEvent.Trade(OTHER, "paid")))
        events.signals.tryEmit(X2fStreamSignal.Event(X2fLiveEvent.Accepted(CODE, "buyer")))
        events.signals.tryEmit(X2fStreamSignal.Event(X2fLiveEvent.Chat("chat1")))
        events.signals.tryEmit(X2fStreamSignal.State(X2fStreamState.Connected))
        scope.runCurrent()
        assertEquals(2, api.tradeReads.size)
        // The resync held when the room opened is not read again; a new connection is.
        events.resync.value = X2fStreamSignal.Resync(reconnect = false, connection = 1)
        scope.runCurrent()
        assertEquals(2, api.tradeReads.size)
        events.resync.value = X2fStreamSignal.Resync(reconnect = true, connection = 2)
        scope.runCurrent()
        assertEquals(3, api.tradeReads.size)
    }

    @Test
    fun onlyTheLatestReadSetsTheLoad() {
        val first = CompletableDeferred<TradeViewDto>()
        var calls = 0
        val api = object : BaseApi() {
            override suspend fun trade(code: String): TradeViewDto = if (calls++ == 0) first.await() else view(state = "secured")
            override suspend fun teamMe(): JsonElement = team()
        }
        val m = MemberTradeRoomModel(CODE, api, events, scope)
        scope.runCurrent()
        m.refresh()
        scope.runCurrent()
        assertEquals("secured", (m.screen as MemberRoomScreen.Ready).view.state)
        // The older read answers last: it is dropped, and so is its failure.
        first.complete(view(state = "funding"))
        scope.runCurrent()
        assertEquals("secured", (m.screen as MemberRoomScreen.Ready).view.state)
        assertTrue(m.state.value.load is MemberTradeLoad.Ready)
    }

    @Test
    fun aStaleFailureIsDroppedToo() {
        val first = CompletableDeferred<TradeViewDto>()
        var calls = 0
        val api = object : BaseApi() {
            override suspend fun trade(code: String): TradeViewDto = if (calls++ == 0) first.await() else view()
            override suspend fun teamMe(): JsonElement = team()
        }
        val m = MemberTradeRoomModel(CODE, api, events, scope)
        scope.runCurrent()
        m.refresh()
        scope.runCurrent()
        first.completeExceptionally(apiError(404, "not-found"))
        scope.runCurrent()
        assertEquals(MemberRoomScreen.Ready(view()), m.screen)
    }

    // ── slice 2: the member screens and the dispute entry ──

    private val serverNow = "2026-12-01T00:00:00Z"
    private val clock = { java.time.Instant.parse(serverNow).toEpochMilli() }

    private fun waiting(proposed: String? = "seller") =
        view(state = "secured").copy(payBy = "2026-12-01T00:30:00Z", cancelProposedBy = proposed)

    private fun cancelled(confirmable: String? = "2026-12-01T00:00:00Z", tx: String? = null) =
        view(state = "refunded").copy(settling = "buyer-cancel", paidAt = null, cancelConfirmableAt = confirmable, txHash = tx)

    private fun roomOf(api: FakeApi) = MemberTradeRoomModel(CODE, api, events, scope, clockMs = clock)

    @Test
    fun withdrawPostsOnTheWaitingScreenOnly_thenReadsAgain() {
        val api = FakeApi({ waiting() }, { team() })
        val m = roomOf(api)
        scope.runCurrent()
        assertEquals(MemberSlot.SELLER_WAITING, m.slot())
        api.post = { waiting(proposed = null) }
        api.trade = { waiting(proposed = null) }
        m.onWithdraw()
        scope.runCurrent()
        assertEquals(listOf("withdraw-cancel"), api.posts)
        assertEquals(2, api.tradeReads.size)
        assertNull(m.state.value.busy)
        assertNull(m.state.value.cancel.error)
        // No standing proposal of the seller's: nothing to withdraw, nothing posted.
        assertEquals(LiveActionResult.Refused("no-proposal"), kotlinx.coroutines.runBlocking { m.withdrawCancel() })
        // Past the time to pay the slot is SellerRefund's (no member screen): nothing posted either.
        api.trade = { waiting().copy(payBy = "2026-11-30T23:00:00Z") }
        m.refresh()
        scope.runCurrent()
        assertNull(m.slot())
        assertEquals(LiveActionResult.Refused("wrong-state"), kotlinx.coroutines.runBlocking { m.withdrawCancel() })
        assertEquals(listOf("withdraw-cancel"), api.posts)
    }

    @Test
    fun aRefusedWithdrawSaysWhyInWords() {
        val api = FakeApi({ waiting() }, { team() })
        val m = roomOf(api)
        scope.runCurrent()
        api.post = { throw apiError(409, "wrong-state") }
        m.onWithdraw()
        scope.runCurrent()
        assertEquals(TradeCancelRules.WRONG_STATE_TEXT, m.state.value.cancel.error)
        api.post = { throw apiError(403, "owner-only") }
        m.onWithdraw()
        scope.runCurrent()
        assertEquals("That didn't go through. Try again.", m.state.value.cancel.error)
    }

    @Test
    fun nothingIsSentOnAViewOfAnotherTrade() {
        val api = FakeApi({ waiting().copy(code = OTHER) }, { team() })
        val m = roomOf(api)
        scope.runCurrent()
        assertNull(m.slot())
        assertEquals(LiveActionResult.Refused("wrong-state"), kotlinx.coroutines.runBlocking { m.withdrawCancel() })
        assertEquals(LiveActionResult.Refused("wrong-state"), kotlinx.coroutines.runBlocking { m.confirmCancel() })
        assertEquals(LiveActionResult.Refused("not-loaded"), kotlinx.coroutines.runBlocking { m.openDispute("paid", "") })
        assertTrue(api.posts.isEmpty() && api.disputes.isEmpty())
    }

    @Test
    fun confirmCancel_onlyOnceReady_andTooEarlyInWords() {
        val api = FakeApi({ cancelled(confirmable = null) }, { team() })
        val m = roomOf(api)
        scope.runCurrent()
        assertEquals(MemberSlot.SELLER_CANCEL_CONFIRM, m.slot())
        assertEquals(LiveActionResult.Refused("not-ready"), kotlinx.coroutines.runBlocking { m.confirmCancel() })
        api.trade = { cancelled() }
        m.refresh()
        scope.runCurrent()
        api.post = { throw apiError(409, "too-early") }
        m.onConfirmCancel()
        scope.runCurrent()
        assertEquals(TradeCancelRules.CONFIRM_TOO_EARLY_TEXT, m.state.value.cancel.error)
        api.post = { cancelled().copy(cancelConfirmedAt = "2026-12-01T00:01:00Z") }
        m.onConfirmCancel()
        scope.runCurrent()
        assertEquals(listOf("confirm-cancel", "confirm-cancel"), api.posts)
        assertNull(m.state.value.cancel.error)
    }

    @Test
    fun theReturnsConfirmationsAreReadForTheConfirmScreen() {
        val api = FakeApi({ cancelled(confirmable = null, tx = "ab") }, { team() })
        api.confirms = { TradeConfirmationsDto(confirmations = 10, target = 10) }
        val m = roomOf(api)
        scope.runCurrent()
        assertEquals(listOf(CODE), api.confirmReads)
        assertEquals(10, m.state.value.cancel.confirmations?.confirmations)
        api.post = { cancelled(confirmable = null, tx = "ab").copy(cancelConfirmedAt = "x") }
        assertEquals(LiveActionResult.Done, kotlinx.coroutines.runBlocking { m.confirmCancel() })
    }

    @Test
    fun aMembersDisputeSendsNoGrant_andTheApisRefusalComesBack() {
        val api = FakeApi({ view(state = "secured") }, { team() })
        api.dispute = { throw apiError(403, "owner-only") }
        val m = roomOf(api)
        scope.runCurrent()
        assertEquals(LiveActionResult.Failed("owner-only"), kotlinx.coroutines.runBlocking { m.openDispute("paid", "note") })
        assertEquals(listOf(OpenDisputeRequest("paid", "note")), api.disputes)
        // A chat key the member's device cannot grant: refused once, never sent again with a grant.
        api.dispute = { throw X2fApiException(400, X2fApiError.from(ApiErrorBody(error = "grant-required"), null), ApiErrorBody(error = "grant-required"), "POST", "/d") }
        assertEquals(LiveActionResult.Failed(GRANT_UNAVAILABLE), kotlinx.coroutines.runBlocking { m.openDispute("paid", "") })
        assertEquals(2, api.disputes.size)
        assertTrue(api.disputes.all { it.grant == null })
        // Checked before anything is sent.
        assertEquals(LiveActionResult.Refused("bad-reason"), kotlinx.coroutines.runBlocking { m.openDispute("nope", "") })
        assertEquals(LiveActionResult.Refused("note-too-long"), kotlinx.coroutines.runBlocking { m.openDispute("paid", "x".repeat(DisputeOpenRules.NOTE_MAX + 1)) })
        assertEquals(2, api.disputes.size)
    }

    @Test
    fun aDisputeOnlyWhileTheTradeAllowsOne_thenTheTradeIsReadAgain() {
        val api = FakeApi({ view(role = "buyer", state = "secured") }, { team() })
        val m = roomOf(api)
        scope.runCurrent()
        assertEquals(LiveActionResult.Refused("dispute-not-open"), kotlinx.coroutines.runBlocking { m.openDispute("paid", "") })
        assertTrue(api.disputes.isEmpty())
        api.trade = { view(state = "secured") }
        m.refresh()
        scope.runCurrent()
        val reads = api.tradeReads.size
        api.dispute = { throw IllegalStateException("network") }
        assertEquals(LiveActionResult.Failed("network"), kotlinx.coroutines.runBlocking { m.openDispute("paid", "") })
        api.dispute = { throw apiError(409, "wrong-state") }
        assertEquals(LiveActionResult.Failed("wrong-state"), kotlinx.coroutines.runBlocking { m.openDispute("paid", "") })
        assertEquals(reads + 1, api.tradeReads.size)
    }

    @Test
    fun anOpenedDisputeReadsTheTradeAgain() {
        val api = FakeApi({ view(state = "secured") }, { team() })
        val m = roomOf(api)
        scope.runCurrent()
        val reads = api.tradeReads.size
        api.dispute = { DisputeViewDto(incidentId = "i", openedBy = "seller", reason = "paid", openedAt = serverNow, goalAt = serverNow, replyDueAt = serverNow, round = 1, status = "open", serverNow = serverNow) }
        assertEquals(LiveActionResult.Done, kotlinx.coroutines.runBlocking { m.openDispute("silent", "hi") })
        assertEquals(listOf(OpenDisputeRequest("silent", "hi")), api.disputes)
        assertEquals(reads + 1, api.tradeReads.size)
    }

    @Test
    fun oneStepAtATime() {
        val gate = CompletableDeferred<TradeViewDto>()
        val held = CompletableDeferred<Unit>()
        val api = object : BaseApi() {
            override suspend fun trade(code: String): TradeViewDto = waiting()
            override suspend fun teamMe(): JsonElement = team()
            override suspend fun postEvent(code: String, event: TradeEventRequest): TradeViewDto {
                held.complete(Unit)
                return gate.await()
            }
        }
        val m = MemberTradeRoomModel(CODE, api, events, scope, clockMs = clock)
        scope.runCurrent()
        m.onWithdraw()
        scope.runCurrent()
        assertTrue(held.isCompleted)
        assertEquals(LiveTradeAction.CANCEL, m.state.value.busy)
        assertEquals(LiveActionResult.Refused("busy"), kotlinx.coroutines.runBlocking { m.openDispute("paid", "") })
        assertEquals(LiveActionResult.Refused("busy"), kotlinx.coroutines.runBlocking { m.confirmCancel() })
        gate.complete(waiting(proposed = null))
        scope.runCurrent()
        assertNull(m.state.value.busy)
    }

    companion object {
        const val CODE = "ABCD-EFGH-JKMN-PQRS"
        const val OTHER = "WXYZ-2345-6789-ABCD"
    }
}
