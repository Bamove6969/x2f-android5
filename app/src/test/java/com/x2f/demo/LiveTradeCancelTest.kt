package com.x2f.demo

import com.x2f.demo.core.escrow.EscrowWalletEngine
import com.x2f.demo.core.escrow.MultisigAddressResult
import com.x2f.demo.core.escrow.MultisigPrepareResult
import com.x2f.demo.core.escrow.SignTxResult
import com.x2f.demo.core.escrow.WalletEngineMode
import com.x2f.demo.core.network.ChatEnvelopeDto
import com.x2f.demo.core.network.X2fApiEndpoints
import com.x2f.demo.core.network.X2fSite
import com.x2f.demo.core.network.X2fStreamSignal
import com.x2f.demo.core.network.X2fStreamState
import com.x2f.demo.core.security.EscrowOutcome
import com.x2f.demo.core.security.PayoutOutput
import com.x2f.demo.core.security.VerifiedRuling
import com.x2f.demo.core.state.EscrowRunAction
import com.x2f.demo.core.state.EscrowRunHandle
import com.x2f.demo.core.state.EscrowRunPhase
import com.x2f.demo.core.state.EscrowRunRefused
import com.x2f.demo.core.state.EscrowRunSource
import com.x2f.demo.core.state.EscrowRunStatus
import com.x2f.demo.core.state.FeeWallets
import com.x2f.demo.core.state.LiveActionResult
import com.x2f.demo.core.state.LiveChatCodec
import com.x2f.demo.core.state.LiveTradeEscrowSource
import com.x2f.demo.core.state.LiveTradeEventSource
import com.x2f.demo.core.state.LiveTradeUiState
import com.x2f.demo.core.state.LiveTradeViewModel
import com.x2f.demo.core.state.LocalEscrowFacts
import com.x2f.demo.core.state.TradeCancelRules
import com.x2f.demo.core.state.UnsignedSettlement
import com.x2f.demo.ui.screens.cancelUiOf
import io.ktor.client.engine.mock.MockEngine
import io.ktor.client.engine.mock.respond
import io.ktor.http.Headers
import io.ktor.http.HttpHeaders
import io.ktor.http.HttpMethod
import io.ktor.http.HttpStatusCode
import io.ktor.http.content.TextContent
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.Timeout
import java.security.KeyPairGenerator
import java.util.Collections

/** The room's buyer cancel, mutual cancel, Withdraw and the seller's Confirm cancel (web BuyerPay, TradeFund, SellerCancelConfirm). */
class LiveTradeCancelTest {
    @get:Rule val timeout: Timeout = Timeout.seconds(30)

    private class FakeEvents : LiveTradeEventSource {
        override val state = MutableStateFlow<X2fStreamState>(X2fStreamState.Connected)
        override val signals = MutableSharedFlow<X2fStreamSignal>(extraBufferCapacity = 16)
        override val resync = MutableStateFlow<X2fStreamSignal.Resync?>(X2fStreamSignal.Resync(reconnect = false, connection = 1))
    }

    private class NoWallet : EscrowWalletEngine {
        override val mode = WalletEngineMode.STAGING_TEST
        override suspend fun prepareMultisig(tradeCode: String) = MultisigPrepareResult(tradeCode, "info", "pk")
        override suspend fun makeMultisig(tradeCode: String, peerMultisigInfos: List<String>) = MultisigAddressResult(tradeCode, "5" + "A".repeat(94))
        override suspend fun cosignTransaction(
            tradeCode: String, escrowAddress: String, outcome: EscrowOutcome, ownRole: String, ownPayoutAddress: String, payoutPinned: Boolean,
            outputs: List<PayoutOutput>, ruling: VerifiedRuling?, firstRecordedWinner: String?, unsignedTxHex: String,
        ): SignTxResult = SignTxResult.Refused("test")
    }

    private class NoEscrow : LiveTradeEscrowSource {
        override suspend fun localFacts(tradeCode: String, role: String): LocalEscrowFacts? = null
        override suspend fun pendingSettlement(tradeCode: String, outcome: EscrowOutcome): UnsignedSettlement? = null
        override suspend fun handOff(tradeCode: String, outcome: EscrowOutcome, signed: SignTxResult.Signed) {}
        override suspend fun recordPaid(tradeCode: String, fiatCents: String) {}
        override suspend fun recordRulingWinner(tradeCode: String, winner: String) {}
    }

    private class Codec : LiveChatCodec {
        override suspend fun seal(chat: String, text: String): JsonObject = buildJsonObject { put("box", text) }
        override suspend fun open(chat: String, envelope: ChatEnvelopeDto): String? = null
    }

    /** Every API call and every escrow tap, in order. */
    private val log = Collections.synchronizedList(mutableListOf<String>())
    private fun logged(): List<String> = synchronized(log) { log.toList() }
    private fun posts(): List<String> = logged().filter { it.startsWith("POST ") }

    /** The trade GET answers this; events answer [eventReply]. */
    @Volatile private var trade = view("buyer", "secured")
    @Volatile private var tradeStatus = HttpStatusCode.OK
    @Volatile private var eventReply: (String) -> Pair<HttpStatusCode, String> = { HttpStatusCode.OK to view("buyer", "settling", settling = "buyer-cancel") }
    @Volatile private var confirmations = """{"confirmations":3,"target":10}"""

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Unconfined)

    @After
    fun tearDown() = scope.cancel()

    private fun api(): X2fApiEndpoints {
        val engine = MockEngine { req ->
            val path = req.url.encodedPath
            val json = Headers.build { append(HttpHeaders.ContentType, "application/json") }
            when {
                path == "/v1/trades/$CODE" -> {
                    log += "GET trade"
                    if (tradeStatus == HttpStatusCode.OK) respond(trade, HttpStatusCode.OK, json) else respond("""{"error":"boom"}""", tradeStatus, json)
                }
                path == "/v1/trades/$CODE/events" && req.method == HttpMethod.Post -> {
                    val type = Json.parseToJsonElement((req.body as TextContent).text).jsonObject["type"]!!.jsonPrimitive.content
                    log += "POST $type"
                    val (status, body) = eventReply(type)
                    respond(body, status, json)
                }
                path == "/v1/trades/$CODE/confirmations" -> {
                    log += "GET confirmations"
                    respond(confirmations, HttpStatusCode.OK, json)
                }
                path == "/v1/trades/$CODE/chat" -> respond("""{"chat":"chat1","role":"buyer"}""", HttpStatusCode.OK, json)
                path == "/v1/chats/chat1/envelopes" -> respond("""{"envelopes":[],"more":false}""", HttpStatusCode.OK, json)
                else -> respond("""{"error":"not-found"}""", HttpStatusCode.NotFound, json)
            }
        }
        return X2fApiEndpoints(trader = X2fSite(baseUrlProvider = { "https://x2f.example" }), engine = engine)
    }

    private inner class FakeRun(status: EscrowRunStatus) : EscrowRunHandle {
        override val status = MutableStateFlow(status)
        /** A refusal for the next tap of this kind, or null to take it. */
        @Volatile var refuse: String? = null
        override suspend fun act(action: EscrowRunAction) {
            log += "ACT ${action::class.simpleName}"
            refuse?.let { throw EscrowRunRefused(it) }
        }
    }

    private class Runs(val run: EscrowRunHandle?) : EscrowRunSource {
        override suspend fun open(code: String): EscrowRunHandle? = run
        override fun close(code: String) {}
    }

    private fun ready(role: String, phase: EscrowRunPhase = EscrowRunPhase.READY, intent: String? = null) =
        FakeRun(EscrowRunStatus(phase = phase, role = role, escrowAddress = "5" + "A".repeat(94), intentKind = intent))

    @Volatile private var clock = 1_764_547_200_000L

    private fun vm(run: EscrowRunHandle?) = LiveTradeViewModel(
        CODE, api(), FakeEvents(), NoWallet(), NoEscrow(), Codec(), MOD_PUBLIC_HEX, FeeWallets("4" + "D".repeat(94), "4" + "F".repeat(94)),
        scope = scope, escrowRuns = Runs(run), clockMs = { clock },
    )

    private fun await(vm: LiveTradeViewModel, what: String, ok: (LiveTradeUiState) -> Boolean) = runBlocking {
        try {
            withTimeout(5_000) { while (!ok(vm.state.value)) delay(10) }
        } catch (e: Exception) {
            throw AssertionError("timed out waiting for $what; state=${vm.state.value}", e)
        }
    }

    private fun loaded(vm: LiveTradeViewModel) {
        await(vm, "load") { !it.loading && it.trade != null && it.escrowRun != null }
        synchronized(log) { log.clear() }
    }

    // ── the buyer's cancel ──────────────────────────────────────────

    @Test
    fun theBuyersCancelReadsTheTradeAfreshPostsAndOnlyThenAsksTheEscrow() {
        val vm = vm(ready("buyer"))
        loaded(vm)
        assertEquals(LiveActionResult.Done, runBlocking { vm.buyerCancel() })
        val l = logged()
        assertEquals("GET trade", l.first())
        assertTrue(l.indexOf("POST buyer-cancel") < l.indexOf("ACT BuyerCancel"))
        assertEquals(listOf("POST buyer-cancel"), posts())
        assertNull(vm.state.value.cancel.error)
    }

    @Test
    fun aFreshReadShowingPaidCancelsNothing() {
        val vm = vm(ready("buyer"))
        loaded(vm)
        trade = view("buyer", "paid", paidAt = "2025-12-01T00:10:00.000Z")
        assertEquals(LiveActionResult.Refused("wrong-state"), runBlocking { vm.buyerCancel() })
        assertTrue(posts().isEmpty())
        assertFalse(logged().any { it.startsWith("ACT") })
        // Securing or secured with a paidAt (another tab's "I've paid") cancels nothing either.
        trade = view("buyer", "secured", paidAt = "2025-12-01T00:10:00.000Z")
        vm.refresh()
        assertEquals(LiveActionResult.Refused("wrong-state"), runBlocking { vm.buyerCancel() })
        assertTrue(posts().isEmpty())
    }

    @Test
    fun aFailedFreshReadSaysSoAndPostsNothing() {
        val vm = vm(ready("buyer"))
        loaded(vm)
        tradeStatus = HttpStatusCode.InternalServerError
        assertTrue(runBlocking { vm.buyerCancel() } is LiveActionResult.Failed)
        assertTrue(posts().isEmpty())
        assertEquals(TradeCancelRules.CHECK_FAILED_TEXT, vm.state.value.cancel.error)
    }

    @Test
    fun aRefusedCancelPostNeverReachesTheEscrowAndIsSaidInWords() {
        val vm = vm(ready("buyer"))
        loaded(vm)
        eventReply = { HttpStatusCode.Conflict to """{"error":"wrong-state"}""" }
        assertEquals(LiveActionResult.Failed("wrong-state"), runBlocking { vm.buyerCancel() })
        assertFalse(logged().any { it.startsWith("ACT") })
        assertEquals(TradeCancelRules.WRONG_STATE_TEXT, vm.state.value.cancel.error)
        eventReply = { HttpStatusCode.Conflict to """{"error":"trading-paused"}""" }
        runBlocking { vm.buyerCancel() }
        assertEquals("Trading is paused for maintenance. Try again soon.", vm.state.value.cancel.error)
        eventReply = { HttpStatusCode.Conflict to """{"error":"something-else"}""" }
        runBlocking { vm.buyerCancel() }
        assertEquals("That didn't go through. Try again.", vm.state.value.cancel.error)
    }

    @Test
    fun anEscrowThatRefusesAfterThePostSaysTheRefundDidNotStart() {
        val run = ready("buyer").also { it.refuse = "signal-not-sent" }
        val vm = vm(run)
        loaded(vm)
        assertEquals(LiveActionResult.Done, runBlocking { vm.buyerCancel() })
        assertEquals(TradeCancelRules.REFUND_START_FAILED_TEXT, vm.state.value.cancel.error)
        assertEquals(listOf("POST buyer-cancel"), posts())
    }

    @Test
    fun beforeFundingTheEscrowIsAskedOnlyWhenTheTradeWentToSettling() {
        trade = view("buyer", "funding")
        val vm = vm(ready("buyer"))
        loaded(vm)
        eventReply = { HttpStatusCode.OK to view("buyer", "cancelled") }
        assertEquals(LiveActionResult.Done, runBlocking { vm.buyerCancel() })
        assertEquals("POST buyer-cancel", logged().first()) // no fresh read before funding (BuyerWaitFund)
        assertFalse(logged().any { it.startsWith("ACT") })
        synchronized(log) { log.clear() }
        trade = view("buyer", "funding")
        vm.refresh()
        await(vm, "funding again") { it.trade?.state == "funding" }
        synchronized(log) { log.clear() }
        eventReply = { HttpStatusCode.OK to view("buyer", "settling", settling = "buyer-cancel") }
        runBlocking { vm.buyerCancel() }
        assertTrue(logged().contains("ACT BuyerCancel"))
        // A failed post before funding says the one sentence, whatever the code.
        trade = view("buyer", "funding")
        vm.refresh()
        await(vm, "funding again") { it.trade?.state == "funding" }
        eventReply = { HttpStatusCode.Conflict to """{"error":"wrong-state"}""" }
        runBlocking { vm.buyerCancel() }
        assertEquals(TradeCancelRules.FUND_CANCEL_FAILED_TEXT, vm.state.value.cancel.error)
    }

    // ── the mutual cancel: escrow first ─────────────────────────────

    @Test
    fun acceptSavesTheTapOnTheDeviceBeforeTheApiMovesTheTrade() {
        trade = view("buyer", "secured", proposedBy = "seller")
        val vm = vm(ready("buyer"))
        loaded(vm)
        eventReply = { HttpStatusCode.OK to view("buyer", "settling", settling = "mutual-cancel") }
        assertEquals(LiveActionResult.Done, runBlocking { vm.acceptCancel() })
        val l = logged()
        assertTrue("$l", l.indexOf("ACT ProposeCancelSign") in 0 until l.indexOf("POST accept-cancel"))
        assertEquals(listOf("POST accept-cancel"), posts())
    }

    @Test
    fun aDeviceThatCannotTakeTheAcceptPostsNothingAndSaysWhy() {
        trade = view("buyer", "secured", proposedBy = "seller")
        val run = ready("buyer").also { it.refuse = "wrong-state" }
        val vm = vm(run)
        loaded(vm)
        assertEquals(LiveActionResult.Refused("wrong-state"), runBlocking { vm.acceptCancel() })
        assertTrue(posts().isEmpty())
        assertEquals(TradeCancelRules.WRONG_STATE_TEXT, vm.state.value.cancel.error)
        run.refuse = "escrow-not-running"
        runBlocking { vm.acceptCancel() }
        assertEquals("Your device is still starting the escrow. Wait a moment, then try again.", vm.state.value.cancel.error)
        run.refuse = "not-saved"
        runBlocking { vm.acceptCancel() }
        assertEquals("Your device couldn't sign the cancel, so nothing was sent. Try again.", vm.state.value.cancel.error)
        assertTrue(posts().isEmpty())
    }

    @Test
    fun acceptWaitsForTheEscrowToBeReadyOrSigningThisVeryCancel() {
        trade = view("buyer", "secured", proposedBy = "seller")
        val run = ready("buyer", phase = EscrowRunPhase.SETTING_UP)
        val vm = vm(run)
        loaded(vm)
        assertFalse(cancelUiOf(vm.state.value, clock).acceptEnabled)
        assertEquals(LiveActionResult.Refused("escrow-not-ready"), runBlocking { vm.acceptCancel() })
        assertTrue(logged().none { it.startsWith("ACT") || it.startsWith("POST") })
        // Signing a release: still not.
        run.status.value = run.status.value.copy(phase = EscrowRunPhase.SIGNING, intentKind = "release")
        await(vm, "signing") { it.escrowRun?.phase == EscrowRunPhase.SIGNING }
        assertEquals(LiveActionResult.Refused("escrow-not-ready"), runBlocking { vm.acceptCancel() })
        // Signing this very cancel (an earlier Accept saved, its post failed): Accept again.
        run.status.value = run.status.value.copy(intentKind = "mutual-cancel")
        await(vm, "signing the cancel") { it.escrowRun?.intentKind == "mutual-cancel" }
        assertTrue(cancelUiOf(vm.state.value, clock).acceptEnabled)
        assertEquals(LiveActionResult.Done, runBlocking { vm.acceptCancel() })
    }

    @Test
    fun declineOnlyHidesTheCardAndAProposalTheSellerMadeIsTheOnlyOneShown() {
        trade = view("buyer", "secured", proposedBy = "seller")
        val vm = vm(ready("buyer"))
        loaded(vm)
        assertEquals("sam proposed cancelling this trade.", cancelUiOf(vm.state.value, clock).proposalText)
        vm.onDeclineCancel()
        assertNull(cancelUiOf(vm.state.value, clock).proposalText)
        assertEquals(LiveActionResult.Refused("no-proposal"), runBlocking { vm.acceptCancel() })
        assertTrue(logged().none { it.startsWith("ACT") || it.startsWith("POST") })
    }

    @Test
    fun theSellerWithdrawsOnlyItsOwnStandingProposal() {
        trade = view("seller", "secured", proposedBy = "seller")
        val vm = vm(ready("seller"))
        loaded(vm)
        eventReply = { HttpStatusCode.OK to view("seller", "secured") }
        assertEquals("You proposed cancelling. Waiting for sam.", cancelUiOf(vm.state.value, clock).withdrawText)
        assertEquals(LiveActionResult.Done, runBlocking { vm.withdrawCancel() })
        assertEquals(listOf("POST withdraw-cancel"), posts())
        synchronized(log) { log.clear() }
        trade = view("seller", "secured", proposedBy = "buyer")
        vm.refresh()
        await(vm, "buyer's proposal") { it.trade?.cancelProposedBy == "buyer" }
        assertEquals(LiveActionResult.Refused("no-proposal"), runBlocking { vm.withdrawCancel() })
        assertTrue(posts().isEmpty())
    }

    // ── the buyer's room while the refund is built ─────────────────

    @Test
    fun tryAgainCallsOnlyTheEscrowForTheKindBeingSettled() {
        trade = view("buyer", "settling", settling = "mutual-cancel")
        val run = ready("buyer")
        val vm = vm(run)
        loaded(vm)
        assertTrue(cancelUiOf(vm.state.value, clock).buyerCancelling!!.canRetry)
        assertEquals(LiveActionResult.Done, runBlocking { vm.retryCancel() })
        assertEquals(listOf("ACT ProposeCancelSign"), logged())
        synchronized(log) { log.clear() }
        trade = view("buyer", "settling", settling = "buyer-cancel")
        vm.refresh()
        await(vm, "buyer-cancel") { it.trade?.settling == "buyer-cancel" }
        synchronized(log) { log.clear() }
        run.refuse = "wrong-state"
        assertEquals(LiveActionResult.Refused("wrong-state"), runBlocking { vm.retryCancel() })
        assertEquals(listOf("ACT BuyerCancel"), logged())
        assertEquals(TradeCancelRules.WRONG_STATE_TEXT, vm.state.value.cancel.error)
        run.refuse = "signal-not-sent"
        runBlocking { vm.retryCancel() }
        assertEquals("Couldn't start the refund. Try again.", vm.state.value.cancel.error)
    }

    @Test
    fun aSavedTapOnlyWaitsSoThereIsNoTryAgain() {
        trade = view("buyer", "settling", settling = "buyer-cancel")
        val vm = vm(ready("buyer", intent = "buyer-cancel"))
        loaded(vm)
        val ui = cancelUiOf(vm.state.value, clock).buyerCancelling!!
        assertFalse(ui.canRetry)
        assertNull(ui.unsignedText)
        assertEquals("Returning the XMR…", ui.waitLabel)
        assertEquals(LiveActionResult.Refused("nothing-to-retry"), runBlocking { vm.retryCancel() })
        assertTrue(logged().isEmpty())
    }

    // ── the seller's Confirm cancel ─────────────────────────────────

    @Test
    fun confirmCancelIsTakenOnlyOnceTheReturnHasItsConfirmationsOrTheServerSaysSo() {
        trade = view("seller", "refunded", settling = "buyer-cancel", txHash = "ab".repeat(32))
        val vm = vm(ready("seller", phase = EscrowRunPhase.DONE))
        loaded(vm)
        await(vm, "count") { it.cancel.confirmations != null }
        assertEquals("Confirmations 3 of 10", cancelUiOf(vm.state.value, clock).sellerConfirm!!.progress)
        assertEquals(LiveActionResult.Refused("not-ready"), runBlocking { vm.confirmCancel() })
        assertTrue(posts().isEmpty())
        // The server recorded the moment: ready without this device's own count.
        trade = view("seller", "refunded", settling = "buyer-cancel", txHash = "ab".repeat(32), confirmableAt = "2025-12-01T00:00:00.000Z")
        vm.refresh()
        await(vm, "confirmable") { it.trade?.cancelConfirmableAt != null }
        eventReply = { HttpStatusCode.Conflict to """{"error":"too-early"}""" }
        assertEquals(LiveActionResult.Failed("too-early"), runBlocking { vm.confirmCancel() })
        assertEquals(TradeCancelRules.CONFIRM_TOO_EARLY_TEXT, vm.state.value.cancel.error)
        eventReply = { HttpStatusCode.Conflict to """{"error":"wrong-state"}""" }
        runBlocking { vm.confirmCancel() }
        assertEquals(TradeCancelRules.CONFIRM_FAILED_TEXT, vm.state.value.cancel.error)
        eventReply = { HttpStatusCode.OK to view("seller", "refunded", settling = "buyer-cancel", confirmedAt = "2025-12-01T01:00:00.000Z") }
        assertEquals(LiveActionResult.Done, runBlocking { vm.confirmCancel() })
        assertEquals(listOf("POST confirm-cancel", "POST confirm-cancel", "POST confirm-cancel"), posts())
    }

    @Test
    fun aCancelAfterIvePaidHasNothingForTheSellerToConfirm() {
        trade = view("seller", "refunded", settling = "buyer-cancel", paidAt = "t", confirmableAt = "2025-12-01T00:00:00.000Z")
        val vm = vm(ready("seller", phase = EscrowRunPhase.DONE))
        loaded(vm)
        assertNull(cancelUiOf(vm.state.value, clock).sellerConfirm)
        assertEquals(LiveActionResult.Refused("wrong-state"), runBlocking { vm.confirmCancel() })
        assertTrue(posts().isEmpty())
    }

    @Test
    fun noCancelStepRunsWhileTheSessionNeedsTheUser() {
        val events = FakeEvents()
        val vm = LiveTradeViewModel(
            CODE, api(), events, NoWallet(), NoEscrow(), Codec(), MOD_PUBLIC_HEX, FeeWallets("4" + "D".repeat(94), "4" + "F".repeat(94)),
            scope = scope, escrowRuns = Runs(ready("buyer")), clockMs = { clock },
        )
        loaded(vm)
        events.state.value = X2fStreamState.LoggedOut(null)
        await(vm, "logged out") { it.sessionProblem != null }
        assertEquals(LiveActionResult.Refused("session"), runBlocking { vm.buyerCancel() })
        assertFalse(cancelUiOf(vm.state.value, clock).buyerCancelEnabled)
        assertTrue(logged().isEmpty())
    }

    companion object {
        const val CODE = "ABCD-EFGH-JKMN-PQRS"
        private val MOD_KEYS = KeyPairGenerator.getInstance("Ed25519").generateKeyPair()
        val MOD_PUBLIC_HEX = MOD_KEYS.public.encoded.takeLast(32).joinToString("") { "%02x".format(it) }

        fun view(
            role: String,
            state: String,
            settling: String? = null,
            paidAt: String? = null,
            proposedBy: String? = null,
            received: String = "1000000000000",
            fundBy: String? = null,
            txHash: String? = null,
            confirmableAt: String? = null,
            confirmedAt: String? = null,
            settleBy: String? = null,
        ): String {
            fun q(v: String?) = v?.let { "\"$it\"" } ?: "null"
            return """{"code":"$CODE","role":"$role","poster":"seller","state":"$state","counterparty":{"tradeTag":"sam","displayName":"Sam"},
                "methodId":"sepa","amountAtomic":"1000000000000","fiatCents":"15000","lockedRate":{"currency":"USD","centsPerXmr":"15000"},
                "maxFiatCents":"15000","receivedAtomic":"$received","releasable":true,"settling":${q(settling)},"paidAt":${q(paidAt)},
                "cancelProposedBy":${q(proposedBy)},"fundBy":${q(fundBy)},"txHash":${q(txHash)},"cancelConfirmableAt":${q(confirmableAt)},
                "cancelConfirmedAt":${q(confirmedAt)},"settleBy":${q(settleBy)},"takenAt":"2025-12-01T00:00:00.000Z","serverNow":"2025-12-01T00:00:00.000Z"}"""
        }
    }
}
