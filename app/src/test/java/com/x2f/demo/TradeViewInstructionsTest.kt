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
import com.x2f.demo.ui.screens.INSTRUCTIONS_MISMATCH_SELLER_TEXT
import com.x2f.demo.ui.screens.INSTRUCTIONS_MISMATCH_TEXT
import com.x2f.demo.ui.screens.markPaidBlockText
import com.x2f.demo.core.state.runPayBlock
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
    private fun view(instructions: String?, securedAt: String? = null, state: String = "secured", role: String = "buyer"): TradeViewDto {
        val extra = buildString {
            if (instructions != null) append("\"paymentInstructions\":$instructions,")
            if (securedAt != null) append("\"securedAt\":\"$securedAt\",")
        }
        val json = """{"code":"AB12-CD34","role":"$role","poster":"seller","state":"$state","counterparty":{"displayName":"bob"},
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

    private fun room(check: InstructionsCheck?, state: String = "secured", role: String = "buyer"): LiveTradeUiState {
        val st = EscrowRunStatus(phase = EscrowRunPhase.READY, role = "buyer", escrowAddress = "4" + "E".repeat(94), instructions = check)
        return LiveTradeUiState(
            tradeCode = "AB12-CD34",
            loading = false,
            trade = view("\"Pay the server's text\"", state = state, role = role),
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

    @Test
    fun theTextIsShownOnlyOnceTheEscrowIsSecuredOrPaidAsTheServerSays() {
        val ok = InstructionsCheck("Pay by SEPA", ok = true)
        assertEquals("Pay by SEPA", tradeRoomUiOf(room(ok, state = "secured")).paymentInstructions)
        assertEquals("Pay by SEPA", tradeRoomUiOf(room(ok, state = "paid")).paymentInstructions)
        for (early in listOf("setup", "funding", "securing", "settling", "disputed", "released", "lapsed")) {
            assertNull(early, tradeRoomUiOf(room(ok, state = early)).paymentInstructions)
        }
        // A mismatch is warned whatever the state: it shows no details.
        assertEquals(INSTRUCTIONS_MISMATCH_TEXT, tradeRoomUiOf(room(InstructionsCheck(null, false), state = "funding")).instructionsWarning)
    }

    @Test
    fun theSellerGetsTheSellersWordsForAMismatch() {
        val ui = tradeRoomUiOf(room(InstructionsCheck(null, false), role = "seller"))
        assertEquals(INSTRUCTIONS_MISMATCH_SELLER_TEXT, ui.instructionsWarning)
        assertTrue(INSTRUCTIONS_MISMATCH_SELLER_TEXT.startsWith("The trade details from X2F don\u2019t match"))
    }

    @Test
    fun theViewsTextFormLeavesOutTheInstructions() {
        val v = view("\"IBAN XX00 SECRET\"")
        assertFalse(v.toString().contains("SECRET"))
        assertTrue(v.toString().contains("instructions=present"))
        assertTrue(view("42").toString().contains("instructions=malformed"))
    }

    // ── "I've paid" over the run (web payModel.ts payBlock, in its order) ──

    private val address = "4" + "E".repeat(94)

    private fun ready(block: (EscrowRunStatus) -> EscrowRunStatus = { it }) = block(
        EscrowRunStatus(
            phase = EscrowRunPhase.READY, role = "buyer", escrowAddress = address,
            amountAtomic = java.math.BigInteger("1000000000000"), fiatCents = java.math.BigInteger("25000"),
        ),
    )

    @Test
    fun payBlockFollowsTheWebsOrder() {
        val t = view(null)
        assertNull(runPayBlock(t, ready()))
        assertEquals("not-buyer", runPayBlock(view(null, role = "seller"), ready()))
        // A stopped escrow first, before any refusal.
        assertEquals("escrow-stopped", runPayBlock(t, ready { it.copy(phase = EscrowRunPhase.ERROR, error = "escrow-failed", refusal = "view-mismatch") }))
        // Any refusal but amount-out-of-range locks it, ahead of the payout prompt and the state.
        for (r in listOf("view-mismatch", "amount-changed", "amount-unknown", "paid-amount-refused", "attempts-exhausted", "release-unbuildable", "payout-not-confirmed")) {
            assertEquals(r, "escrow-refused", runPayBlock(view(null, state = "funding"), ready { it.copy(refusal = r, payoutToConfirm = address) }))
        }
        assertNull(runPayBlock(t, ready { it.copy(refusal = "amount-out-of-range") }))
        // An instructions mismatch the tick has not reported yet locks it too.
        assertEquals("escrow-refused", runPayBlock(t, ready { it.copy(instructions = InstructionsCheck(null, false)) }))
        assertEquals("payout-not-confirmed", runPayBlock(view(null, state = "funding"), ready { it.copy(payoutToConfirm = address) }))
        assertEquals("not-secured", runPayBlock(view(null, state = "funding"), ready()))
        // not-secured comes before escrow-not-ready (web payBlock): a run still signing on an unsecured trade.
        assertEquals("not-secured", runPayBlock(view(null, state = "funding"), ready { it.copy(phase = EscrowRunPhase.SIGNING) }))
        assertNull(runPayBlock(view(null, state = "paid"), ready()))
        assertEquals("escrow-not-ready", runPayBlock(t, ready { it.copy(phase = EscrowRunPhase.SIGNING) }))
        assertEquals("escrow-not-ready", runPayBlock(t, ready { it.copy(escrowAddress = null) }))
        assertEquals("no-amount", runPayBlock(t, ready { it.copy(fiatCents = null) }))
        assertEquals("total-wrong", runPayBlock(t, ready { it.copy(fiatCents = java.math.BigInteger("25001")) }))
        assertEquals("amount-differs", runPayBlock(t, ready { it.copy(fiatCents = java.math.BigInteger("25001"), amountAtomic = java.math.BigInteger("2")) }))
    }

    @Test
    fun aLockedPaidSaysWhyInTheWebsWords() {
        fun run(st: EscrowRunStatus) = EscrowRunView.of(st)
        assertEquals(INSTRUCTIONS_MISMATCH_TEXT, markPaidBlockText("escrow-refused", run(ready { it.copy(refusal = "view-mismatch") })))
        assertEquals(INSTRUCTIONS_MISMATCH_TEXT, markPaidBlockText("escrow-refused", run(ready { it.copy(instructions = InstructionsCheck(null, false)) })))
        assertEquals(
            "Confirm your payout wallet on this device first. Don't send any money until you have.",
            markPaidBlockText("escrow-refused", run(ready { it.copy(refusal = "payout-not-confirmed") })),
        )
        assertEquals("Your device couldn't settle this trade. Open a dispute.", markPaidBlockText("escrow-refused", run(ready { it.copy(refusal = "attempts-exhausted") })))
        assertEquals(
            "Your device can't settle this trade as the server shows it. Don't send any money.",
            markPaidBlockText("escrow-refused", run(ready { it.copy(refusal = "amount-unknown") })),
        )
        assertEquals(
            "Escrow setup stopped. Check your connection and try again. Don't send any money until it runs again.",
            markPaidBlockText("escrow-stopped", run(ready { it.copy(phase = EscrowRunPhase.ERROR, error = "escrow-failed", retryable = true) })),
        )
        assertEquals("Opens once the escrow is secured.", markPaidBlockText("not-secured"))
    }
}
