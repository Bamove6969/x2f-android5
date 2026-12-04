package com.x2f.demo

import com.x2f.demo.core.network.LockedRateDto
import com.x2f.demo.core.network.PaymentProofRequest
import com.x2f.demo.core.network.TradeDisputeMarkDto
import com.x2f.demo.core.network.TradeViewDto
import com.x2f.demo.core.network.TraderSummaryDto
import com.x2f.demo.core.network.X2fApiEndpoints
import com.x2f.demo.core.network.X2fSite
import com.x2f.demo.core.network.X2fStreamState
import com.x2f.demo.core.security.SENSITIVE_ROUTES
import com.x2f.demo.core.state.EscrowRunPhase
import com.x2f.demo.core.state.EscrowRunView
import com.x2f.demo.core.state.LiveTradeUiState
import com.x2f.demo.core.state.PaymentProofResult
import com.x2f.demo.core.state.PaymentProofRules
import com.x2f.demo.core.state.PaymentProofSender
import com.x2f.demo.core.state.PaymentProofs
import com.x2f.demo.core.state.Restitution
import com.x2f.demo.core.state.asPaymentProofSender
import com.x2f.demo.model.DemoRoute
import com.x2f.demo.ui.screens.REFUNDED_SAMPLE_TX_TEXT
import com.x2f.demo.ui.screens.tradeRoomUiOf
import io.ktor.client.engine.mock.MockEngine
import io.ktor.client.engine.mock.respond
import io.ktor.client.request.HttpRequestData
import io.ktor.http.HttpHeaders
import io.ktor.http.HttpStatusCode
import io.ktor.http.headersOf
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.math.BigInteger

/**
 * The seller's payment-proof form (web DisputeRuling.tsx TxProofForm, rules.ts isTxHex / isTxKeyHex, api.ts
 * sendPaymentProof / proofRefusalText): its rules 1:1, what it sends, that the tx key never shows in a log line,
 * and when the live room shows it.
 */
class PaymentProofTest {
    private val hash = "ab".repeat(32)
    private val key = "cd".repeat(32)
    private val payout = "4" + "B".repeat(94)
    private val amount = BigInteger("1500000000000")

    // ── the rules ──

    @Test
    fun isTxHexIsExactly64LowerCaseHex() {
        assertTrue(PaymentProofRules.isTxHex(hash))
        assertFalse(PaymentProofRules.isTxHex(hash.uppercase()))
        assertFalse(PaymentProofRules.isTxHex(hash.dropLast(1)))
        assertFalse(PaymentProofRules.isTxHex(hash + "a"))
        assertFalse(PaymentProofRules.isTxHex("g" + hash.drop(1)))
        assertFalse(PaymentProofRules.isTxHex(""))
        assertFalse(PaymentProofRules.isTxHex(" $hash"))
    }

    @Test
    fun isTxKeyHexIsOneTo17ChunksOf64LowerCaseHex() {
        assertTrue(PaymentProofRules.isTxKeyHex(key))
        assertTrue(PaymentProofRules.isTxKeyHex(key.repeat(2)))
        assertTrue(PaymentProofRules.isTxKeyHex(key.repeat(17)))
        assertFalse(PaymentProofRules.isTxKeyHex(key.repeat(18)))
        assertFalse(PaymentProofRules.isTxKeyHex(""))
        assertFalse(PaymentProofRules.isTxKeyHex(key + "a"))
        assertFalse(PaymentProofRules.isTxKeyHex(key.dropLast(2)))
        assertFalse(PaymentProofRules.isTxKeyHex(key.uppercase()))
        assertFalse(PaymentProofRules.isTxKeyHex(key.replaceFirst('c', 'x')))
    }

    @Test
    fun theFormTrimsAndLowerCasesBeforeItChecks() {
        assertTrue(PaymentProofRules.ready("  ${hash.uppercase()}\n", " ${key.uppercase()} "))
        assertFalse(PaymentProofRules.ready(hash, ""))
        assertFalse(PaymentProofRules.ready("", key))
        assertFalse(PaymentProofRules.ready(key.repeat(2), hash)) // a key is no tx ID
        assertFalse(PaymentProofRules.ready("$hash ab", key)) // inner space: not trimmed away
    }

    @Test
    fun sameAmountTakesDigitsOnly() {
        assertTrue(PaymentProofRules.sameAmount(amount, "1500000000000"))
        assertFalse(PaymentProofRules.sameAmount(amount, "1500000000001"))
        assertFalse(PaymentProofRules.sameAmount(amount, "-1500000000000"))
        assertFalse(PaymentProofRules.sameAmount(amount, "1.5e12"))
        assertFalse(PaymentProofRules.sameAmount(amount, ""))
        assertTrue(PaymentProofRules.sameAmount(amount, "01500000000000")) // BigInt("015…") as the web
    }

    @Test
    fun proofDueOnlyForTheSellerOfASellerSendsXmrRulingWithAnAttestedTargetOfTheViewsAmount() {
        val payTo = Restitution(payout, amount)
        assertTrue(PaymentProofRules.proofDue("seller-sends-xmr", "seller", payTo, amount.toString()))
        assertFalse(PaymentProofRules.proofDue("seller-returns-fiat", "seller", payTo, amount.toString()))
        assertFalse(PaymentProofRules.proofDue("no-action", "seller", payTo, amount.toString()))
        assertFalse(PaymentProofRules.proofDue(null, "seller", payTo, amount.toString()))
        assertFalse(PaymentProofRules.proofDue("seller-sends-xmr", "buyer", payTo, amount.toString()))
        assertFalse(PaymentProofRules.proofDue("seller-sends-xmr", "seller", null, amount.toString())) // no verified statement: no form
        assertFalse(PaymentProofRules.proofDue("seller-sends-xmr", "seller", payTo, (amount + BigInteger.ONE).toString())) // the server would refuse it
        assertFalse(PaymentProofRules.proofDue("seller-sends-xmr", "seller", payTo, null))
    }

    @Test
    fun theTextsAreTheWebs() {
        assertEquals("Payment proven. Thank you.", PaymentProofRules.sentText("accepted"))
        assertEquals("Proof sent. It counts once the payment has 10 confirmations; X2F checks it again by itself.", PaymentProofRules.sentText("pending-confirmations"))
        assertEquals("That transaction ID and key do not show this amount paid to this address. Check both and send them again.", PaymentProofRules.proofRefusalText("proof-invalid"))
        assertEquals("That transaction was used before, or was sent before this dispute opened. Send the proof of the payment you made for this ruling.", PaymentProofRules.proofRefusalText("proof-replayed"))
        assertEquals("Your earlier proof is still waiting for its confirmations.", PaymentProofRules.proofRefusalText("proof-pending"))
        assertEquals("The time to send the proof has passed. A senior moderator now reviews the case.", PaymentProofRules.proofRefusalText("too-late"))
        assertEquals("The payment could not be checked right now. Try again in a moment.", PaymentProofRules.proofRefusalText("node-unavailable"))
        assertEquals("This trade can't take that right now.", PaymentProofRules.proofRefusalText("wrong-state"))
        assertEquals("This trade can't take that right now.", PaymentProofRules.proofRefusalText("wrong-party"))
        assertEquals("Something went wrong. Try again in a moment.", PaymentProofRules.proofRefusalText("lien-recovery-in-flight"))
        assertEquals("Something went wrong. Try again in a moment.", PaymentProofRules.proofRefusalText(null))
    }

    // ── sending ──

    private class Recording(val answer: (String, String) -> String) : PaymentProofSender {
        val sent = mutableListOf<Triple<String, String, String>>()
        override suspend fun send(code: String, txHash: String, txKey: String): String {
            sent += Triple(code, txHash, txKey)
            return answer(txHash, txKey)
        }
    }

    @Test
    fun aProofThatIsNotATxIdAndKeyIsNeverSent() = runBlocking {
        val s = Recording { _, _ -> "accepted" }
        for ((h, k) in listOf(hash to "", "" to key, hash.dropLast(1) to key, hash to key.dropLast(1), key to key.repeat(18))) {
            val r = PaymentProofs.send(s, "CODE", h, k)
            assertTrue(r is PaymentProofResult.Refused)
            assertEquals("not-ready", (r as PaymentProofResult.Refused).code)
        }
        assertTrue(s.sent.isEmpty())
    }

    @Test
    fun theNormalisedProofIsSentAndOnlyTheTwoAnswersCount() = runBlocking {
        val s = Recording { _, _ -> "pending-confirmations" }
        val r = PaymentProofs.send(s, "CODE", " ${hash.uppercase()} ", "\t${key.uppercase()}")
        assertEquals(PaymentProofResult.Sent("pending-confirmations"), r)
        assertEquals(listOf(Triple("CODE", hash, key)), s.sent)
        assertEquals(PaymentProofResult.Sent("accepted"), PaymentProofs.send(Recording { _, _ -> "accepted" }, "CODE", hash, key))
        val odd = PaymentProofs.send(Recording { _, _ -> "ok" }, "CODE", hash, key)
        assertEquals("bad-answer", (odd as PaymentProofResult.Refused).code)
        val boom = PaymentProofs.send(PaymentProofSender { _, _, _ -> throw java.io.IOException("down") }, "CODE", hash, key)
        assertEquals(PaymentProofResult.Refused(null, "Something went wrong. Try again in a moment."), boom)
    }

    private fun api(status: HttpStatusCode, body: String, seen: MutableList<HttpRequestData>): X2fApiEndpoints {
        val engine = MockEngine { request ->
            seen += request
            respond(body, status, headersOf(HttpHeaders.ContentType, "application/json"))
        }
        return X2fApiEndpoints(trader = X2fSite(baseUrlProvider = { "https://x2f.example/" }), engine = engine)
    }

    @Test
    fun itPostsTheHashAndKeyToPaymentProofAndMapsTheApisRefusals() = runBlocking {
        val seen = mutableListOf<HttpRequestData>()
        val ok = PaymentProofs.send(api(HttpStatusCode.OK, """{"status":"accepted"}""", seen).asPaymentProofSender(), "ABCD-EFGH-JKMN-PQRS", hash, key)
        assertEquals(PaymentProofResult.Sent("accepted"), ok)
        val req = seen.single()
        assertEquals("/v1/trades/ABCD-EFGH-JKMN-PQRS/payment-proof", req.url.encodedPath)
        assertEquals("POST", req.method.value)
        val body = Json.parseToJsonElement((req.body as io.ktor.http.content.TextContent).text).jsonObject
        assertEquals(setOf("txHash", "txKey"), body.keys)
        assertEquals(hash, body.getValue("txHash").jsonPrimitive.content)
        assertEquals(key, body.getValue("txKey").jsonPrimitive.content)
        for (code in listOf("proof-invalid", "proof-replayed", "proof-pending", "too-late", "wrong-state", "lien-recovery-in-flight")) {
            val r = PaymentProofs.send(api(HttpStatusCode.Conflict, """{"error":"$code"}""", mutableListOf()).asPaymentProofSender(), "ABCD-EFGH-JKMN-PQRS", hash, key)
            assertEquals(code, PaymentProofResult.Refused(code, PaymentProofRules.proofRefusalText(code)), r)
        }
        val down = PaymentProofs.send(api(HttpStatusCode.ServiceUnavailable, """{"error":"node-unavailable"}""", mutableListOf()).asPaymentProofSender(), "ABCD-EFGH-JKMN-PQRS", hash, key)
        assertEquals("node-unavailable", (down as PaymentProofResult.Refused).code)
    }

    @Test
    fun theTxKeyAndTheTargetNeverShowInALogLine() {
        assertFalse(PaymentProofRequest(hash, key).toString().contains(key))
        assertFalse(Restitution(payout, amount).toString().contains(payout))
        assertFalse(Restitution(payout, amount).toString().contains(amount.toString()))
        val ui = com.x2f.demo.ui.screens.TradeRoomPaymentProofUi(payout, "1.5")
        assertFalse(ui.toString().contains(payout))
    }

    // ── where it shows ──

    private fun trade(role: String = "seller", state: String = "refunded") = TradeViewDto(
        code = "ABCD-EFGH-JKMN-PQRS",
        role = role,
        poster = "seller",
        state = state,
        counterparty = TraderSummaryDto(displayName = "bob"),
        methodId = "sepa",
        amountAtomic = amount.toString(),
        fiatCents = "25000",
        lockedRate = LockedRateDto(currency = "EUR", centsPerXmr = "16666"),
        maxFiatCents = "25000",
        receivedAtomic = "0",
        dispute = TradeDisputeMarkDto(by = "buyer", at = "2026-01-01T00:00:00Z"),
        takenAt = "2026-01-01T00:00:00Z",
        serverNow = "2026-01-01T00:00:00Z",
    )

    private fun run(restitution: Restitution?) = EscrowRunView(
        EscrowRunPhase.DONE, null, false, null, null, null, null, null, null, false, null, false, null, restitution = restitution,
    )

    @Test
    fun theLiveRoomShowsTheFormOnlyWhenDueAndOnlyWithTheVerifiedTarget() {
        val due = LiveTradeUiState(
            tradeCode = "ABCD-EFGH-JKMN-PQRS", loading = false, trade = trade(), stream = X2fStreamState.Connected,
            escrowRun = run(Restitution(payout, amount)), disputeOutcome = "seller-sends-xmr",
        )
        assertTrue(due.paymentProofDue)
        val form = tradeRoomUiOf(due).paymentProof
        assertNotNull(form)
        assertEquals(payout, form!!.address)
        assertEquals("1.5", form.amountXmr.trimEnd('0').trimEnd('.'))
        assertNull(tradeRoomUiOf(due.copy(escrowRun = run(null))).paymentProof)
        assertNull(tradeRoomUiOf(due.copy(disputeOutcome = "no-action")).paymentProof)
        assertNull(tradeRoomUiOf(due.copy(trade = trade(role = "buyer"))).paymentProof)
        assertNull(tradeRoomUiOf(due.copy(escrowRun = run(Restitution(payout, amount + BigInteger.ONE)))).paymentProof)
        // The form lives in the live room, whose route is FLAG_SECURE.
        assertTrue(DemoRoute.TRADE_ROOM in SENSITIVE_ROUTES)
        assertTrue(DemoRoute.REFUNDED in SENSITIVE_ROUTES)
    }

    @Test
    fun theSampleRefundedScreenShowsNoMadeUpTransaction() {
        assertFalse(Regex("[0-9a-f]{64}").containsMatchIn(REFUNDED_SAMPLE_TX_TEXT))
        val source = java.io.File("src/main/java/com/x2f/demo/ui/screens/EscrowDisputeScreens.kt").readText()
        assertFalse("no hard-coded tx hash or key", Regex("\"[0-9a-f]{64,}\"").containsMatchIn(source))
    }
}
