package com.x2f.demo

import com.x2f.demo.core.network.ApiErrorBody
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

    private class FakeApi(var trade: () -> TradeViewDto, var team: () -> JsonElement) : MemberTradeRoomApi {
        val tradeReads = mutableListOf<String>()
        var teamReads = 0
        override suspend fun trade(code: String): TradeViewDto {
            tradeReads += code
            return trade.invoke()
        }

        override suspend fun teamMe(): JsonElement {
            teamReads++
            return team.invoke()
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
        val api = object : MemberTradeRoomApi {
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
        val api = object : MemberTradeRoomApi {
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

    companion object {
        const val CODE = "ABCD-EFGH-JKMN-PQRS"
        const val OTHER = "WXYZ-2345-6789-ABCD"
    }
}
