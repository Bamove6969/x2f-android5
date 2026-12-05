package com.x2f.demo

import com.x2f.demo.core.network.ApiErrorBody
import com.x2f.demo.core.network.DisputeViewDto
import com.x2f.demo.core.network.LockedRateDto
import com.x2f.demo.core.network.OpenDisputeRequest
import com.x2f.demo.core.network.TradeConfirmationsDto
import com.x2f.demo.core.network.TradeEventRequest
import com.x2f.demo.core.network.TradeViewDto
import com.x2f.demo.core.network.TraderSummaryDto
import com.x2f.demo.core.network.X2fApiError
import com.x2f.demo.core.network.X2fApiException
import com.x2f.demo.core.network.X2fJson
import com.x2f.demo.core.network.X2fStreamSignal
import com.x2f.demo.core.network.X2fStreamState
import com.x2f.demo.core.state.ConfirmActionMismatch
import com.x2f.demo.core.state.LiveTradeEventSource
import com.x2f.demo.core.state.MEMBER_KEYS_BOX
import com.x2f.demo.core.state.MemberHeld
import com.x2f.demo.core.state.MemberSlot
import com.x2f.demo.core.state.MemberStep
import com.x2f.demo.core.state.MemberTradeLoad
import com.x2f.demo.core.state.MemberTradeRoomApi
import com.x2f.demo.core.state.MemberTradeRoomModel
import com.x2f.demo.core.state.MemberTradeRoomState
import com.x2f.demo.core.state.TradeConfirmAction
import com.x2f.demo.core.state.TradeEventCall
import com.x2f.demo.core.state.confirmedEvent
import com.x2f.demo.core.state.describeTradeConfirm
import com.x2f.demo.ui.screens.MemberRoomBody
import com.x2f.demo.ui.screens.memberRoomBodyOf
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.runCurrent
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test
import java.time.Instant

/** Slice 4: the member's step room (web MemberKeys.tsx MemberStepRoom) and the confirmed trade events (memberActs.ts). */
@OptIn(ExperimentalCoroutinesApi::class)
class MemberStepRoomTest {
    private val scope = TestScope(StandardTestDispatcher())

    @After
    fun tearDown() = scope.cancel()

    private fun view(role: String = "seller", state: String = "funding", settling: String? = null) = TradeViewDto(
        code = CODE, role = role, poster = "seller", state = state, counterparty = TraderSummaryDto(displayName = "bob"),
        methodId = "sepa", amountAtomic = "1", fiatCents = "1", lockedRate = LockedRateDto(currency = "EUR", centsPerXmr = "1"),
        maxFiatCents = "1", receivedAtomic = "0", settling = settling, takenAt = "2026-12-01T00:00:00Z", serverNow = "2026-12-01T00:00:00Z",
    )

    private val t0 = Instant.parse("2026-12-01T00:00:00Z").toEpochMilli()

    private fun stateWith(vararg boxes: String, held: MemberHeld = MemberHeld.CHECKING) =
        MemberTradeRoomState(load = MemberTradeLoad.Ready(view()), boxes = boxes.toList(), held = held)

    // ── the room's pick (web MemberRoom) ──

    @Test
    fun aStepTheBoxesAllowIsTheStepRoom_withTheHoldsCheck() {
        for (held in MemberHeld.entries) {
            assertEquals(MemberRoomBody.Step(MemberStep.FUND, held), memberRoomBodyOf(view(), stateWith(MEMBER_KEYS_BOX, "trades-fund", held = held), t0))
        }
        assertEquals(
            MemberRoomBody.Step(MemberStep.RELEASE, MemberHeld.NO),
            memberRoomBodyOf(view(state = "settling", settling = "release"), stateWith(MEMBER_KEYS_BOX, "trades-release", held = MemberHeld.NO), t0),
        )
        assertEquals(
            MemberRoomBody.Step(MemberStep.PAY, MemberHeld.YES),
            memberRoomBodyOf(view(role = "buyer", state = "secured"), stateWith(MEMBER_KEYS_BOX, "trades-mark-paid", held = MemberHeld.YES), t0),
        )
    }

    @Test
    fun withoutAStep_theRoomIsTheSlotOrThePlainStatus() {
        // Boxes still loading: no step yet, even where the step would be.
        assertEquals(MemberRoomBody.Status, memberRoomBodyOf(view(), MemberTradeRoomState(boxes = null), t0))
        // The act's box without "Hold trade keys": no act at all.
        assertEquals(MemberRoomBody.Status, memberRoomBodyOf(view(), stateWith("trades-fund"), t0))
        // Keys but not this step's box.
        assertEquals(MemberRoomBody.Status, memberRoomBodyOf(view(), stateWith(MEMBER_KEYS_BOX, "trades-release"), t0))
        // The forMembers screens stay where there is no step.
        assertEquals(
            MemberRoomBody.Slot(MemberSlot.SELLER_WAITING),
            memberRoomBodyOf(view(state = "secured").copy(payBy = "2026-12-01T00:30:00Z"), stateWith(MEMBER_KEYS_BOX, "trades-fund"), t0),
        )
        assertEquals(
            MemberRoomBody.Slot(MemberSlot.SELLER_CANCEL_CONFIRM),
            memberRoomBodyOf(view(state = "settling", settling = "buyer-cancel"), stateWith(MEMBER_KEYS_BOX, "trades-release"), t0),
        )
    }

    // ── the holds check (web useDeviceHolds / memberKey.ts deviceHolds) ──

    private class FakeEvents : LiveTradeEventSource {
        override val state = MutableStateFlow<X2fStreamState>(X2fStreamState.Connected)
        override val signals = MutableSharedFlow<X2fStreamSignal>(extraBufferCapacity = 16)
        override val resync = MutableStateFlow<X2fStreamSignal.Resync?>(X2fStreamSignal.Resync(reconnect = false, connection = 1))
    }

    private class Api : MemberTradeRoomApi {
        override suspend fun trade(code: String): TradeViewDto = TradeViewDto(
            code = code, role = "seller", poster = "seller", state = "funding", counterparty = TraderSummaryDto(displayName = "bob"),
            methodId = "sepa", amountAtomic = "1", fiatCents = "1", lockedRate = LockedRateDto(currency = "EUR", centsPerXmr = "1"),
            maxFiatCents = "1", receivedAtomic = "0", takenAt = "2026-12-01T00:00:00Z", serverNow = "2026-12-01T00:00:00Z",
        )
        override suspend fun teamMe(): JsonElement = Json.parseToJsonElement("""{"groups":[{"boxes":[{"id":"$MEMBER_KEYS_BOX"},{"id":"trades-fund"}]}]}""")
        override suspend fun postEvent(code: String, event: TradeEventRequest): TradeViewDto = throw IllegalStateException("postEvent")
        override suspend fun confirmations(code: String): TradeConfirmationsDto = throw IllegalStateException("confirmations")
        override suspend fun open(code: String, body: OpenDisputeRequest): DisputeViewDto = throw IllegalStateException("open")
    }

    private fun room(holds: suspend (String) -> Boolean) = MemberTradeRoomModel(CODE, Api(), FakeEvents(), scope, holds = holds)

    @Test
    fun theHoldsCheckReadsThisDevicesStoreForThisTrade() {
        val asked = mutableListOf<String>()
        val yes = room { asked += it; true }
        assertEquals(MemberHeld.CHECKING, yes.state.value.held)
        scope.runCurrent()
        assertEquals(MemberHeld.YES, yes.state.value.held)
        assertEquals(listOf(CODE), asked)
        assertEquals(MemberStep.FUND, yes.state.value.step(CODE))

        val no = room { false }
        scope.runCurrent()
        assertEquals(MemberHeld.NO, no.state.value.held)
    }

    @Test
    fun aFailedStoreReadIsNo_andARecheckReadsAgain() {
        var answer: () -> Boolean = { throw IllegalStateException("store") }
        var reads = 0
        val m = room { reads++; answer() }
        scope.runCurrent()
        assertEquals(MemberHeld.NO, m.state.value.held)
        answer = { true }
        m.recheckHeld()
        assertEquals(MemberHeld.CHECKING, m.state.value.held)
        scope.runCurrent()
        assertEquals(MemberHeld.YES, m.state.value.held)
        assertEquals(2, reads)
    }

    // ── confirmed events (web memberActs.ts confirmedEvent) ──

    private fun confirmRequired(kind: String?): X2fApiException {
        val raw = JsonObject(buildMap {
            put("error", JsonPrimitive("confirm-required"))
            if (kind != null) put("action", JsonPrimitive(kind))
        })
        val body = ApiErrorBody(error = "confirm-required", raw = raw)
        return X2fApiException(403, X2fApiError.from(body, null), body, "POST", "/v1/trades/$CODE/events")
    }

    private class Call(val answers: MutableList<() -> TradeViewDto>) : TradeEventCall {
        val sent = mutableListOf<Pair<String, TradeEventRequest>>()
        override suspend fun post(code: String, event: TradeEventRequest): TradeViewDto {
            sent += code to event
            return answers.removeAt(0)()
        }
    }

    @Test
    fun aConfirmRequiredForThisKindIsProvedOnce_andTheEventGoesAgainWithTheToken() {
        val after = view(state = "funding")
        val call = Call(mutableListOf({ throw confirmRequired("fund-trade") }, { after }))
        val proved = mutableListOf<TradeConfirmAction>()
        val v = runBlocking {
            confirmedEvent(call, CODE, TradeConfirmAction.FundTrade(CODE), "fund-started") { proved += it; "tok-1" }
        }
        assertEquals(after, v)
        assertEquals(listOf<TradeConfirmAction>(TradeConfirmAction.FundTrade(CODE)), proved)
        assertEquals(
            listOf(CODE to TradeEventRequest(type = "fund-started"), CODE to TradeEventRequest(type = "fund-started", confirmToken = "tok-1")),
            call.sent,
        )
    }

    @Test
    fun noConfirmAsked_noProof() {
        val call = Call(mutableListOf({ view(state = "settling", settling = "release") }))
        runBlocking { confirmedEvent(call, CODE, TradeConfirmAction.ReleaseTrade(CODE), "release-started") { fail("no proof"); "" } }
        assertEquals(listOf(CODE to TradeEventRequest(type = "release-started")), call.sent)
    }

    @Test
    fun anotherActionsConfirm_orAnotherRefusal_isNeverProved() {
        for (asked in listOf("release-trade", null)) {
            val call = Call(mutableListOf({ throw confirmRequired(asked) }))
            try {
                runBlocking { confirmedEvent(call, CODE, TradeConfirmAction.FundTrade(CODE), "fund-started") { fail("no proof"); "" } }
                fail("mismatch")
            } catch (_: ConfirmActionMismatch) {
            }
            assertEquals(1, call.sent.size)
        }
        val forbidden = ApiErrorBody(error = "trade-access-ended")
        val call = Call(mutableListOf({ throw X2fApiException(403, X2fApiError.from(forbidden, null), forbidden, "POST", "/v1/trades/x/events") }))
        try {
            runBlocking { confirmedEvent(call, CODE, TradeConfirmAction.FundTrade(CODE), "fund-started") { fail("no proof"); "" } }
            fail("refused")
        } catch (e: X2fApiException) {
            assertEquals("trade-access-ended", e.error.code)
        }
        // A second confirm-required after the proof propagates: never a loop.
        val twice = Call(mutableListOf({ throw confirmRequired("fund-trade") }, { throw confirmRequired("fund-trade") }))
        var proofs = 0
        try {
            runBlocking { confirmedEvent(twice, CODE, TradeConfirmAction.FundTrade(CODE), "fund-started") { proofs++; "t" } }
            fail("second refusal")
        } catch (e: X2fApiException) {
            assertEquals("confirm-required", e.error.code)
        }
        assertEquals(1, proofs)
        assertEquals(2, twice.sent.size)
    }

    @Test
    fun onlyTheTwoConfirmedEventsGoThisWay() {
        try {
            runBlocking { confirmedEvent(Call(mutableListOf()), CODE, TradeConfirmAction.FundTrade(CODE), "mark-paid") { "" } }
            fail("not a confirmed event")
        } catch (_: IllegalArgumentException) {
        }
    }

    @Test
    fun theTradeConfirmActionsAreTheWebs() {
        assertEquals("""{"kind":"fund-trade","tradeCode":"$CODE"}""", TradeConfirmAction.FundTrade(CODE).json().toString())
        assertEquals("""{"kind":"release-trade","tradeCode":"$CODE"}""", TradeConfirmAction.ReleaseTrade(CODE).json().toString())
        assertEquals("fund the escrow on trade $CODE", describeTradeConfirm(TradeConfirmAction.FundTrade(CODE)))
        assertEquals("release the coins on trade $CODE", describeTradeConfirm(TradeConfirmAction.ReleaseTrade(CODE)))
    }

    @Test
    fun theEventBodyCarriesTheTokenOnlyWhenThereIsOne_andNeverPrintsIt() {
        assertEquals("""{"type":"fund-started"}""", X2fJson.encodeToString(TradeEventRequest.serializer(), TradeEventRequest(type = "fund-started")))
        assertEquals(
            """{"type":"fund-started","confirmToken":"tok-9"}""",
            X2fJson.encodeToString(TradeEventRequest.serializer(), TradeEventRequest(type = "fund-started", confirmToken = "tok-9")),
        )
        val shown = TradeEventRequest(type = "release-started", confirmToken = "tok-9").toString()
        assertFalse(shown.contains("tok-9"))
        assertTrue(shown.contains("<redacted>"))
    }

    private companion object {
        const val CODE = "ABCD-EFGH-JKMN-PQRS"
    }
}
