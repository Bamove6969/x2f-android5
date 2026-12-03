package com.x2f.demo

import com.x2f.demo.core.network.TradeViewDto
import com.x2f.demo.core.network.X2fJson
import com.x2f.demo.core.network.X2fStreamState
import com.x2f.demo.core.security.SENSITIVE_ROUTES
import com.x2f.demo.core.state.EscrowRunPhase
import com.x2f.demo.core.state.EscrowRunStatus
import com.x2f.demo.core.state.EscrowRunView
import com.x2f.demo.core.state.InstructionsCheck
import com.x2f.demo.core.state.LiveTradeUiState
import com.x2f.demo.model.DemoRoute
import com.x2f.demo.ui.screens.INSTRUCTIONS_MISMATCH_TEXT
import com.x2f.demo.ui.screens.tradeRoomUiOf
import kotlinx.serialization.json.JsonPrimitive
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * The trade view's payment instructions as web adapters.ts parseTradeView reads them (`paymentInstructions`,
 * `instructionsMalformed`, `securedSeen`), and the trade room showing them only from the escrow run's check.
 */
class TradeViewInstructionsTest {
    private fun view(instructions: String?, securedAt: String? = null): TradeViewDto {
        val extra = buildString {
            if (instructions != null) append("\"paymentInstructions\":$instructions,")
            if (securedAt != null) append("\"securedAt\":\"$securedAt\",")
        }
        val json = """{"code":"AB12-CD34","role":"buyer","poster":"seller","state":"secured","counterparty":{"displayName":"bob"},
            "methodId":"sepa",$extra"amountAtomic":"1000000000000","fiatCents":"25000","lockedRate":{"currency":"CAD","centsPerXmr":"2500000"},
            "maxFiatCents":"200000","receivedAtomic":"0","takenAt":"2026-11-01T00:00:00.000Z","serverNow":"2026-11-01T00:30:00.000Z"}"""
        return X2fJson.decodeFromString(TradeViewDto.serializer(), json)
    }

    @Test
    fun textIsReadAsText() {
        val v = view("\"Pay by SEPA\"")
        assertEquals("Pay by SEPA", v.paymentInstructions)
        assertFalse(v.instructionsMalformed)
        assertEquals("", view("\"\"").paymentInstructions) // the offer gave none
    }

    @Test
    fun absentOrNullIsNoneNeverMalformed() {
        for (v in listOf(view(null), view("null"))) {
            assertNull(v.paymentInstructions)
            assertFalse(v.instructionsMalformed)
        }
    }

    @Test
    fun aValueThatIsNotTextIsMalformedAndTheViewStillParses() {
        for (raw in listOf("42", "true", "{}", "{\"text\":\"x\"}", "[\"x\"]", "1.5")) {
            val v = view(raw)
            assertNull(raw, v.paymentInstructions)
            assertTrue(raw, v.instructionsMalformed)
        }
    }

    @Test
    fun textLongerThanAnyTradeCanLockIsMalformedCountedInCodePoints() {
        assertEquals(1000, TradeViewDto.MAX_INSTRUCTIONS_CHARS)
        assertFalse(view(JsonPrimitive("x".repeat(1000)).toString()).instructionsMalformed)
        assertTrue(view(JsonPrimitive("x".repeat(1001)).toString()).instructionsMalformed)
        // 1000 astral code points are 2000 UTF-16 units: still lockable. One more is not.
        val emoji = "😀"
        assertFalse(view(JsonPrimitive(emoji.repeat(1000)).toString()).instructionsMalformed)
        assertTrue(view(JsonPrimitive(emoji.repeat(1000) + "x").toString()).instructionsMalformed)
        assertTrue(view(JsonPrimitive("x".repeat(2001)).toString()).instructionsMalformed)
    }

    @Test
    fun securedSeenIsSecuredAtSet() {
        assertFalse(view(null).securedSeen)
        assertTrue(view(null, securedAt = "2026-11-01T00:10:00.000Z").securedSeen)
    }

    // ── the room ─────────────────────────────────────────────────────

    private fun room(check: InstructionsCheck?): LiveTradeUiState {
        val st = EscrowRunStatus(phase = EscrowRunPhase.READY, role = "buyer", escrowAddress = "4" + "E".repeat(94), instructions = check)
        return LiveTradeUiState(
            tradeCode = "AB12-CD34",
            loading = false,
            trade = view("\"Pay the server's text\""),
            stream = X2fStreamState.Connected,
            escrowRun = EscrowRunView.of(st),
        )
    }

    @Test
    fun theRoomShowsTheTextOnlyWhenTheRunFoundItAttested() {
        val ok = tradeRoomUiOf(room(InstructionsCheck("Pay by SEPA", ok = true)))
        assertEquals("Pay by SEPA", ok.paymentInstructions)
        assertNull(ok.instructionsWarning)

        val bad = tradeRoomUiOf(room(InstructionsCheck(null, ok = false)))
        assertNull(bad.paymentInstructions)
        assertEquals(INSTRUCTIONS_MISMATCH_TEXT, bad.instructionsWarning)

        // Never the trade view's own text: nothing checked, nothing shown.
        val none = tradeRoomUiOf(room(null))
        assertNull(none.paymentInstructions)
        assertNull(none.instructionsWarning)
        val noRun = tradeRoomUiOf(room(null).copy(escrowRun = null))
        assertNull(noRun.paymentInstructions)
    }

    @Test
    fun theStatusPassesTheTextOnlyWhenOk() {
        val bad = EscrowRunStatus(instructions = InstructionsCheck("leaked", ok = false))
        assertNull(bad.paymentInstructions)
        assertTrue(bad.instructionsMismatch)
        val ok = EscrowRunStatus(instructions = InstructionsCheck("Pay by SEPA", ok = true))
        assertEquals("Pay by SEPA", ok.paymentInstructions)
        assertFalse(ok.instructionsMismatch)
        assertFalse(InstructionsCheck("Pay by SEPA", ok = true).toString().contains("SEPA"))
    }

    @Test
    fun theTradeRoomThatShowsThemIsSensitive() {
        assertTrue(DemoRoute.TRADE_ROOM in SENSITIVE_ROUTES)
    }
}
