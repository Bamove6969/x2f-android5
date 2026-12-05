package com.x2f.demo

import com.x2f.demo.core.escrow.EscrowWalletEngine
import com.x2f.demo.core.escrow.MultisigAddressResult
import com.x2f.demo.core.escrow.MultisigPrepareResult
import com.x2f.demo.core.escrow.SignTxResult
import com.x2f.demo.core.escrow.WalletEngineMode
import com.x2f.demo.core.network.ChatEnvelopeDto
import com.x2f.demo.core.network.X2fApiEndpoints
import com.x2f.demo.core.network.X2fLiveEvent
import com.x2f.demo.core.network.X2fSite
import com.x2f.demo.core.network.X2fStreamSignal
import com.x2f.demo.core.network.X2fStreamState
import com.x2f.demo.core.security.CosignDecision
import com.x2f.demo.core.security.EscrowOutcome
import com.x2f.demo.core.security.PayoutFacts
import com.x2f.demo.core.security.PayoutOutput
import com.x2f.demo.core.security.PayoutPinStore
import com.x2f.demo.core.security.RulingStatementCheck
import com.x2f.demo.core.security.SettlementKind
import com.x2f.demo.core.security.SettlementPayout
import com.x2f.demo.core.security.SignedRecovery
import com.x2f.demo.core.security.VerifiedRuling
import com.x2f.demo.core.security.canonicalJson
import com.x2f.demo.core.security.evaluateCosign
import com.x2f.demo.core.security.payoutsFor
import com.x2f.demo.core.security.verifyRulingStatement
import com.x2f.demo.core.state.EscrowRunAction
import com.x2f.demo.core.state.EscrowRunHandle
import com.x2f.demo.core.state.EscrowRunPhase
import com.x2f.demo.core.state.EscrowRunSource
import com.x2f.demo.core.state.EscrowRunStatus
import com.x2f.demo.core.state.FeeWallets
import com.x2f.demo.core.state.LiveActionResult
import com.x2f.demo.core.state.LiveChatCodec
import com.x2f.demo.core.state.LiveSessionProblem
import com.x2f.demo.core.state.LiveTradeEscrowSource
import com.x2f.demo.core.state.LiveTradeEventSource
import com.x2f.demo.core.state.LiveTradeUiState
import com.x2f.demo.core.state.LiveTradeViewModel
import com.x2f.demo.core.state.LocalEscrowFacts
import com.x2f.demo.core.state.ReleaseGate
import com.x2f.demo.core.state.RulingCheck
import com.x2f.demo.core.state.RulingSummary
import com.x2f.demo.core.state.SettlementFacts
import com.x2f.demo.core.state.UnsignedSettlement
import io.ktor.client.engine.mock.MockEngine
import io.ktor.client.engine.mock.respond
import io.ktor.client.request.HttpRequestData
import io.ktor.http.Headers
import io.ktor.http.HttpHeaders
import io.ktor.http.HttpMethod
import io.ktor.http.HttpStatusCode
import io.ktor.http.content.TextContent
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.async
import kotlinx.coroutines.asCoroutineDispatcher
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.withTimeout
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test
import java.security.KeyPairGenerator
import java.security.Signature
import java.util.Collections

class LiveTradeViewModelTest {

    // ----- fakes ------------------------------------------------------------------------------

    private class FakeEvents : LiveTradeEventSource {
        override val state = MutableStateFlow<X2fStreamState>(X2fStreamState.Connected)
        override val signals = MutableSharedFlow<X2fStreamSignal>(extraBufferCapacity = 16)
        override val resync = MutableStateFlow<X2fStreamSignal.Resync?>(X2fStreamSignal.Resync(reconnect = false, connection = 1))
    }

    private class FakeWallet : EscrowWalletEngine {
        override val mode = WalletEngineMode.STAGING_TEST
        val cosignCalls = Collections.synchronizedList(mutableListOf<EscrowOutcome>())

        override suspend fun prepareMultisig(tradeCode: String) = MultisigPrepareResult(tradeCode, "info", "pk")
        override suspend fun makeMultisig(tradeCode: String, peerMultisigInfos: List<String>) = MultisigAddressResult(tradeCode, ESCROW)

        override suspend fun cosignTransaction(
            tradeCode: String,
            escrowAddress: String,
            outcome: EscrowOutcome,
            ownRole: String,
            ownPayoutAddress: String,
            payoutPinned: Boolean,
            outputs: List<PayoutOutput>,
            ruling: VerifiedRuling?,
            firstRecordedWinner: String?,
            unsignedTxHex: String,
        ): SignTxResult {
            cosignCalls += outcome
            // The real engines enforce the same gate; the fake does too, so a bypass would show.
            val d = evaluateCosign(outcome, ownRole, ownPayoutAddress, payoutPinned, outputs, ruling, tradeCode, escrowAddress, firstRecordedWinner)
            return if (d is CosignDecision.Reject) SignTxResult.Refused(d.reason) else SignTxResult.Signed(unsignedTxHex + "ff", "txhash1")
        }
    }

    private class FakeEscrow(var facts: LocalEscrowFacts?, var offered: List<SettlementPayout>) : LiveTradeEscrowSource {
        val handedOff = Collections.synchronizedList(mutableListOf<EscrowOutcome>())
        val paidRecorded = Collections.synchronizedList(mutableListOf<String>())
        val winners = Collections.synchronizedList(mutableListOf<String>())
        override suspend fun localFacts(tradeCode: String, role: String) = facts
        override suspend fun pendingSettlement(tradeCode: String, outcome: EscrowOutcome) = UnsignedSettlement(offered, "abcd")
        override suspend fun handOff(tradeCode: String, outcome: EscrowOutcome, signed: SignTxResult.Signed) {
            handedOff += outcome
        }
        override suspend fun recordPaid(tradeCode: String, fiatCents: String) {
            paidRecorded += fiatCents
        }
        override suspend fun recordRulingWinner(tradeCode: String, winner: String) {
            winners += winner
        }
    }

    private class FakeCodec : LiveChatCodec {
        override suspend fun seal(chat: String, text: String): JsonObject = buildJsonObject { put("box", "sealed:$text") }
        override suspend fun open(chat: String, envelope: ChatEnvelopeDto): String? =
            (envelope.envelope as? JsonObject)?.get("box")?.jsonPrimitive?.content?.removePrefix("sealed:")
    }

    // ----- server -----------------------------------------------------------------------------

    private val requests = Collections.synchronizedList(mutableListOf<HttpRequestData>())
    @Volatile private var tradeJson = tradeView(role = "buyer", state = "secured")
    @Volatile private var envelopesJson = """{"envelopes":[],"more":false}"""
    @Volatile private var rulingJson: String? = null
    @Volatile private var disputeJson: String? = null
    /** When set, POST /dispute answers this refusal (status to error code) instead of [disputeJson]. */
    @Volatile private var disputePostRefusal: Pair<HttpStatusCode, String>? = null
    /** When set, POST /dispute waits for it before answering. */
    @Volatile private var disputePostGate: kotlinx.coroutines.CompletableDeferred<Unit>? = null
    @Volatile private var tradeStatus = HttpStatusCode.OK
    @Volatile private var tradeError = ""

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Unconfined)
    private val events = FakeEvents()
    private val wallet = FakeWallet()

    @After
    fun tearDown() = scope.cancel()

    private fun api(): X2fApiEndpoints {
        val engine = MockEngine { req ->
            requests += req
            val path = req.url.encodedPath
            val json = Headers.build { append(HttpHeaders.ContentType, "application/json") }
            when {
                path == "/v1/trades/$CODE" && tradeStatus != HttpStatusCode.OK -> respond(tradeError, tradeStatus, json)
                path == "/v1/trades/$CODE" -> respond(tradeJson, HttpStatusCode.OK, json)
                path == "/v1/trades/$CODE/events" -> {
                    val type = Json.parseToJsonElement((req.body as TextContent).text).jsonObject["type"]!!.jsonPrimitive.content
                    val next = if (type == "mark-paid") "paid" else "settling"
                    respond(tradeView(role = roleOf(tradeJson), state = next), HttpStatusCode.OK, json)
                }
                path == "/v1/trades/$CODE/chat" -> respond("""{"chat":"chat1","role":"buyer"}""", HttpStatusCode.OK, json)
                path == "/v1/chats/chat1/envelopes" && req.method == HttpMethod.Post -> respond("""{"id":"e9"}""", HttpStatusCode.Created, json)
                path == "/v1/chats/chat1/envelopes" -> respond(envelopesJson, HttpStatusCode.OK, json)
                path == "/v1/trades/$CODE/dispute" && req.method == HttpMethod.Post && (disputePostRefusal != null || disputePostGate != null) -> {
                    disputePostGate?.await()
                    disputePostRefusal?.let { (status, code) -> respond("""{"error":"$code"}""", status, json) }
                        ?: respond(disputeJson!!, HttpStatusCode.OK, json)
                }
                path == "/v1/trades/$CODE/dispute" -> disputeJson?.let { respond(it, HttpStatusCode.OK, json) } ?: respond("""{"error":"not-found"}""", HttpStatusCode.NotFound, json)
                path == "/v1/trades/$CODE/ruling-statement" ->
                    rulingJson?.let { respond(it, HttpStatusCode.OK, json) } ?: respond("", HttpStatusCode.NoContent)
                else -> respond("""{"error":"not-found"}""", HttpStatusCode.NotFound, json)
            }
        }
        return X2fApiEndpoints(trader = X2fSite(baseUrlProvider = { "https://x2f.example" }), engine = engine)
    }

    private fun vm(
        escrow: FakeEscrow = FakeEscrow(buyerFacts(pinned = true), releaseSet()),
        modKey: String = MOD_PUBLIC_HEX,
        pins: PayoutPinStore? = null,
        clock: () -> Long = System::currentTimeMillis,
    ) = LiveTradeViewModel(CODE, api(), events, wallet, escrow, FakeCodec(), modKey, FeeWallets(FEE_WALLET, PAYROLL), payoutPins = pins, scope = scope, clockMs = clock)

    /** Taps "Yes, it's my wallet" on the prompt the UI state shows now (a placeholder when none shows). */
    private fun tapConfirm(vm: LiveTradeViewModel) = runBlocking { vm.confirmPayout(vm.state.value.payoutPromptToken ?: "no-prompt-shown") }

    private val pinVault = PayoutPinStoreTest.FakePinVault()
    private val pins = PayoutPinStore(pinVault, Dispatchers.Unconfined) { 42L }

    private fun count(path: String, method: HttpMethod = HttpMethod.Get) =
        synchronized(requests) { requests.count { it.url.encodedPath == path && it.method == method } }

    private fun awaitState(vm: LiveTradeViewModel, what: String, ok: (LiveTradeUiState) -> Boolean) = runBlocking {
        try {
            withTimeout(5_000) { while (!ok(vm.state.value)) delay(10) }
        } catch (e: Exception) {
            throw AssertionError("timed out waiting for $what; state=${vm.state.value}", e)
        }
    }

    private fun awaitTrue(what: String, ok: () -> Boolean) = runBlocking {
        try {
            withTimeout(5_000) { while (!ok()) delay(10) }
        } catch (e: Exception) {
            throw AssertionError("timed out waiting for $what", e)
        }
    }

    /**
     * The start-up load has finished issuing requests: the trade, the chat id and the first envelope
     * page. `chatId` is published before that page is requested (LiveTradeViewModel.loadChat), and
     * MockEngine serves calls on Dispatchers.IO, so waiting on `chatId` alone can return while the
     * envelope GET is still on its way and land in a request count taken afterwards. The initial load
     * makes no request after that page (`more` is false), so counts taken once this returns are stable.
     */
    private fun loaded(vm: LiveTradeViewModel) {
        awaitState(vm, "load") { !it.loading && it.trade != null && it.chatId != null }
        awaitTrue("first envelope page") { count("/v1/chats/chat1/envelopes") >= 1 }
    }

    // ----- loading and stream -----------------------------------------------------------------

    @Test
    fun loadsTradeAndChatOnStartWithoutDoubleLoadForCurrentResync() {
        envelopesJson = """{"envelopes":[{"id":"e1","senderRole":"seller","to":null,"envelope":{"box":"sealed:hi"},"at":"t1"}],"more":false}"""
        val vm = vm()
        loaded(vm)
        awaitState(vm, "messages") { it.messages.size == 1 }
        val m = vm.state.value.messages.single()
        assertEquals("hi", m.text)
        assertFalse(m.mine)
        assertEquals(1, count("/v1/trades/$CODE"))
    }

    @Test
    fun everyResyncRefetchesRestState() {
        val vm = vm()
        loaded(vm)
        val before = count("/v1/trades/$CODE")
        val chatBefore = count("/v1/chats/chat1/envelopes")
        tradeJson = tradeView(role = "buyer", state = "paid")
        events.resync.value = X2fStreamSignal.Resync(reconnect = true, connection = 2)
        awaitState(vm, "refetched trade") { it.trade?.state == "paid" }
        assertEquals(before + 1, count("/v1/trades/$CODE"))
        awaitTrue("chat refetch") { count("/v1/chats/chat1/envelopes") > chatBefore }
        events.resync.value = X2fStreamSignal.Resync(reconnect = true, connection = 3)
        awaitTrue("second refetch") { count("/v1/trades/$CODE") == before + 2 }
    }

    @Test
    fun liveEventsForThisTradeAndChatRefetchOnlyThose() {
        val vm = vm()
        loaded(vm)
        val trades = count("/v1/trades/$CODE")
        runBlocking { events.signals.emit(X2fStreamSignal.Event(X2fLiveEvent.Trade("WXYZ-WXYZ-WXYZ-WXYZ", "paid"))) }
        runBlocking { events.signals.emit(X2fStreamSignal.Event(X2fLiveEvent.Trade("abcd efgh jkmn pqrs", "paid"))) }
        awaitTrue("trade refetch") { count("/v1/trades/$CODE") == trades + 1 }
        envelopesJson = """{"envelopes":[{"id":"e2","senderRole":"buyer","to":null,"envelope":{"box":"sealed:yo"},"at":"t2"}],"more":false}"""
        runBlocking { events.signals.emit(X2fStreamSignal.Event(X2fLiveEvent.Chat("chat1"))) }
        awaitState(vm, "new message") { s -> s.messages.any { it.id == "e2" && it.mine && it.text == "yo" } }
        assertEquals(trades + 1, count("/v1/trades/$CODE"))
    }

    @Test
    fun streamLoggedOutAndBlockedSurfaceToUiState() {
        val vm = vm()
        loaded(vm)
        events.state.value = X2fStreamState.LoggedOut(X2fStreamState.SESSION_PROOF_REQUIRED)
        awaitState(vm, "logged out") { it.sessionProblem is LiveSessionProblem.LoggedOut }
        val lo = vm.state.value.sessionProblem as LiveSessionProblem.LoggedOut
        assertTrue(lo.needsSessionProof)
        assertEquals(X2fStreamState.SESSION_PROOF_REQUIRED, lo.errorCode)
        assertFalse(vm.state.value.canMarkPaid)

        events.state.value = X2fStreamState.Blocked(403, "terms-required")
        awaitState(vm, "blocked") { it.sessionProblem == LiveSessionProblem.Blocked(403, "terms-required") }
        assertTrue(vm.state.value.stream is X2fStreamState.Blocked)
        assertEquals(LiveActionResult.Refused("session"), runBlocking { vm.release() })

        events.state.value = X2fStreamState.Connected
        awaitState(vm, "cleared") { it.sessionProblem == null }
    }

    @Test
    fun restUnauthorizedSurfacesAsLoggedOut() {
        tradeStatus = HttpStatusCode.Unauthorized
        tradeError = """{"error":"not-authenticated"}"""
        val vm = vm()
        awaitState(vm, "logged out") { it.sessionProblem is LiveSessionProblem.LoggedOut && !it.loading }
        assertFalse((vm.state.value.sessionProblem as LiveSessionProblem.LoggedOut).needsSessionProof)
        assertEquals("not-authenticated", vm.state.value.lastError)
        assertNull(vm.state.value.trade)
    }

    @Test
    fun sendChatSealsAndPostsEnvelope() {
        val vm = vm()
        loaded(vm)
        assertEquals(LiveActionResult.Done, runBlocking { vm.sendChat("  hello  ") })
        val post = synchronized(requests) { requests.single { it.url.encodedPath == "/v1/chats/chat1/envelopes" && it.method == HttpMethod.Post } }
        // Sent as typed, as the web's composer does (only a blank draft is not sent).
        assertEquals("""{"box":"sealed:  hello  "}""", (post.body as TextContent).text)
        assertEquals(LiveActionResult.Refused("empty"), runBlocking { vm.sendChat("   ") })
    }

    // ----- Mark Paid (review item 2) -----------------------------------------------------------

    @Test
    fun markPaidSendsDeviceTotalAndRecordsItOnDevice() {
        val escrow = FakeEscrow(buyerFacts(pinned = true), releaseSet())
        val vm = vm(escrow)
        loaded(vm)
        assertTrue(vm.state.value.canMarkPaid)
        assertEquals("25000", vm.state.value.deviceFiatCents)
        assertEquals(LiveActionResult.Done, runBlocking { vm.markPaid() })
        val post = synchronized(requests) { requests.single { it.url.encodedPath == "/v1/trades/$CODE/events" } }
        assertEquals(HttpMethod.Post, post.method)
        assertEquals("https://x2f.example", post.headers[HttpHeaders.Origin])
        val body = Json.parseToJsonElement((post.body as TextContent).text).jsonObject
        assertEquals(setOf("type", "fiatCents"), body.keys)
        assertEquals("mark-paid", body["type"]!!.jsonPrimitive.content)
        assertTrue(body["fiatCents"]!!.jsonPrimitive.isString)
        assertEquals("25000", body["fiatCents"]!!.jsonPrimitive.content)
        assertEquals(listOf("25000"), escrow.paidRecorded.toList())
        assertEquals("paid", vm.state.value.trade?.state)
    }

    @Test
    fun markPaidNeverSendsTheApiTotalWhenDeviceDisagreesOrHasNone() {
        val escrow = FakeEscrow(buyerFacts(pinned = true, fiatCents = "24999"), releaseSet())
        val vm = vm(escrow)
        loaded(vm)
        assertEquals("total-wrong", vm.state.value.markPaidBlock)
        assertFalse(vm.state.value.canMarkPaid)
        assertEquals(LiveActionResult.Refused("total-wrong"), runBlocking { vm.markPaid() })
        escrow.facts = buyerFacts(pinned = true, fiatCents = null)
        assertEquals(LiveActionResult.Refused("no-amount"), runBlocking { vm.markPaid() })
        assertEquals(0, count("/v1/trades/$CODE/events", HttpMethod.Post))
        assertTrue(escrow.paidRecorded.isEmpty())
    }

    @Test
    fun markPaidBlockedWhilePayoutNotPinned() {
        val escrow = FakeEscrow(buyerFacts(pinned = false), releaseSet())
        val vm = vm(escrow)
        loaded(vm)
        assertEquals("payout-not-confirmed", vm.state.value.markPaidBlock)
        assertTrue(vm.state.value.promptPayoutConfirmation)
        assertFalse(vm.state.value.canMarkPaid)
        assertEquals(LiveActionResult.Refused("payout-not-confirmed"), runBlocking { vm.markPaid() })
        assertEquals(0, count("/v1/trades/$CODE/events", HttpMethod.Post))
    }

    // ----- Release (review items 1 and 5) -----------------------------------------------------

    @Test
    fun releaseBlockedWhenPolicySaysNoSendsAndSignsNothing() {
        tradeJson = tradeView(role = "buyer", state = "settling", settling = "release")
        val vm = vm(FakeEscrow(buyerFacts(pinned = false), releaseSet()))
        loaded(vm)
        awaitState(vm, "gate") { it.releaseGate == ReleaseGate.Blocked("payout-not-confirmed") }
        assertTrue(vm.state.value.promptPayoutConfirmation)
        assertEquals(LiveActionResult.Refused("payout-not-confirmed"), runBlocking { vm.release() })
        assertTrue(wallet.cosignCalls.isEmpty())
        assertEquals(0, count("/v1/trades/$CODE/events", HttpMethod.Post))
        assertEquals("payout-not-confirmed", vm.state.value.lastError)
    }

    @Test
    fun buyerCosignsSellerReleaseOnlyForTheExactDeviceComputedSet() {
        tradeJson = tradeView(role = "buyer", state = "settling", settling = "release")
        val escrow = FakeEscrow(buyerFacts(pinned = true), releaseSet())
        val vm = vm(escrow)
        loaded(vm)
        awaitState(vm, "gate") { it.releaseGate == ReleaseGate.Ready(EscrowOutcome.RELEASE) }
        assertEquals(LiveActionResult.Done, runBlocking { vm.release() })
        assertEquals(listOf(EscrowOutcome.RELEASE), wallet.cosignCalls.toList())
        assertEquals(0, count("/v1/trades/$CODE/events", HttpMethod.Post))
    }

    @Test
    fun releaseRefusedWhenOfferedSetDiffersFromDeviceSet() {
        tradeJson = tradeView(role = "buyer", state = "settling", settling = "release")
        // Pays the buyer and both fee outputs but moves 1 piconero of the buyer's share to the seller.
        val skimmed = releaseSet().toMutableList().also {
            it[0] = it[0].copy(amountAtomic = it[0].amountAtomic - 1)
            it += SettlementPayout(SELLER_REFUND, 1)
        }
        val vm = vm(FakeEscrow(buyerFacts(pinned = true), skimmed))
        loaded(vm)
        assertEquals(LiveActionResult.Refused("settlement-mismatch"), runBlocking { vm.release() })
        // Same addresses and amounts, but the network fee moved off the fee wallet: still not the same set.
        val feeMoved = releaseSet().map { if (it.address == FEE_WALLET) it.copy(bearsNetworkFee = false) else it }
        val vm2 = vm(FakeEscrow(buyerFacts(pinned = true), feeMoved))
        loaded(vm2)
        assertEquals(LiveActionResult.Refused("settlement-mismatch"), runBlocking { vm2.release() })
        assertTrue(wallet.cosignCalls.isEmpty())
    }

    @Test
    fun releaseFailsClosedWithoutSettlementFactsOrWhenDealDisagrees() {
        tradeJson = tradeView(role = "buyer", state = "settling", settling = "release")
        val escrow = FakeEscrow(buyerFacts(pinned = true).copy(settlement = null), releaseSet())
        val vm = vm(escrow)
        loaded(vm)
        assertEquals(ReleaseGate.Blocked("no-settlement-facts"), vm.state.value.releaseGate)
        assertEquals(LiveActionResult.Refused("no-settlement-facts"), runBlocking { vm.release() })
        escrow.facts = buyerFacts(pinned = true).copy(settlement = settlementFacts().copy(amountAtomic = 999_000_000_000L))
        assertEquals(LiveActionResult.Refused("deal-mismatch"), runBlocking { vm.release() })
        escrow.facts = buyerFacts(pinned = true).copy(settlement = settlementFacts().copy(signedLienRecovery = SignedRecovery(OTHER, 20_000_000_000L)))
        assertEquals(LiveActionResult.Refused("terms-not-accepted"), runBlocking { vm.release() })
        assertTrue(wallet.cosignCalls.isEmpty())
    }

    @Test
    fun sellerReleasePostsReleaseStartedThenSigns() {
        tradeJson = tradeView(role = "seller", state = "paid")
        val escrow = FakeEscrow(sellerFacts(), releaseSet())
        val vm = vm(escrow)
        loaded(vm)
        awaitState(vm, "gate") { it.releaseGate == ReleaseGate.Ready(EscrowOutcome.RELEASE) }
        assertEquals(LiveActionResult.Done, runBlocking { vm.release() })
        val post = synchronized(requests) { requests.single { it.url.encodedPath == "/v1/trades/$CODE/events" } }
        assertEquals("""{"type":"release-started"}""", (post.body as TextContent).text)
        assertEquals(listOf(EscrowOutcome.RELEASE), wallet.cosignCalls.toList())
        assertEquals(listOf(EscrowOutcome.RELEASE), escrow.handedOff.toList())
        assertEquals("txhash1", vm.state.value.lastTxHash)
    }

    @Test
    fun sellerReleaseThisDeviceDidNotStartNeedsExplicitConfirmation() {
        tradeJson = tradeView(role = "seller", state = "settling", settling = "release")
        val vm = vm(FakeEscrow(sellerFacts(), releaseSet()))
        loaded(vm)
        assertEquals(ReleaseGate.Ready(EscrowOutcome.RELEASE, needsConfirmation = true), vm.state.value.releaseGate)
        assertEquals(LiveActionResult.Refused("confirm-required"), runBlocking { vm.release() })
        assertTrue(wallet.cosignCalls.isEmpty())
        assertEquals(LiveActionResult.Done, runBlocking { vm.release(confirmFinish = true) })
        assertEquals(listOf(EscrowOutcome.RELEASE), wallet.cosignCalls.toList())
        assertEquals(0, count("/v1/trades/$CODE/events", HttpMethod.Post))
    }

    @Test
    fun nonReleaseSettlingIsNeverReleasedAndDoesNotPrompt() {
        tradeJson = tradeView(role = "buyer", state = "settling", settling = "mutual-cancel")
        val vm = vm(FakeEscrow(buyerFacts(pinned = false), releaseSet()))
        loaded(vm)
        assertEquals(ReleaseGate.Blocked("not-a-release"), vm.state.value.releaseGate)
        assertFalse(vm.state.value.promptPayoutConfirmation)
        assertEquals(LiveActionResult.Refused("not-a-release"), runBlocking { vm.release() })
        assertTrue(wallet.cosignCalls.isEmpty())
    }

    @Test
    fun payoutPromptSuppressedOnClosedAndLapsedTrades() {
        for (state in listOf("released", "refunded", "cancelled", "lapsed")) {
            tradeJson = tradeView(role = "buyer", state = state)
            val vm = vm(FakeEscrow(buyerFacts(pinned = false), releaseSet()))
            loaded(vm)
            assertFalse("prompt on $state", vm.state.value.promptPayoutConfirmation)
        }
    }

    // ----- Rulings (review items 1, 3, 4) -----------------------------------------------------

    @Test
    fun disputedTradeWithoutVerifiedRulingNeverReleases() {
        tradeJson = tradeView(role = "buyer", state = "disputed")
        rulingJson = signedStatement(winner = "seller", payouts = sellerRulingSet(), tamper = true)
        val vm = vm()
        loaded(vm)
        awaitState(vm, "ruling refused") { it.ruling == RulingCheck.Refused("bad-signature") }
        assertEquals(LiveActionResult.Refused("missing-ruling"), runBlocking { vm.release() })
        assertTrue(wallet.cosignCalls.isEmpty())
    }

    @Test
    fun verifiedRoundOneSellerRulingNotPayingBuyerDoesNotPromptAndCosignsExactSet() {
        tradeJson = tradeView(role = "buyer", state = "disputed")
        rulingJson = signedStatement(winner = "seller", payouts = sellerRulingSet())
        val escrow = FakeEscrow(buyerFacts(pinned = false), sellerRulingSet())
        val vm = vm(escrow)
        loaded(vm)
        awaitState(vm, "ruling verified") { it.ruling is RulingCheck.Verified }
        assertEquals(RulingCheck.Verified(RulingSummary(winner = "seller", round = 1, paysThisDevice = false)), vm.state.value.ruling)
        assertEquals(listOf("seller"), escrow.winners.toList())
        assertFalse(vm.state.value.promptPayoutConfirmation)
        assertEquals(ReleaseGate.Ready(EscrowOutcome.DISPUTE_SELLER), vm.state.value.releaseGate)
        // Item 4: no payout or escrow address anywhere in the UI state.
        val shown = vm.state.value.toString()
        for (a in listOf(ESCROW, BUYER_PAYOUT, SELLER_REFUND, FEE_WALLET, PAYROLL)) assertFalse(a in shown)
        assertEquals(LiveActionResult.Done, runBlocking { vm.release() })
        assertEquals(listOf(EscrowOutcome.DISPUTE_SELLER), wallet.cosignCalls.toList())
        assertEquals(0, count("/v1/trades/$CODE/events", HttpMethod.Post))
    }

    @Test
    fun rulingPayingOtherThanDeviceComputedSetIsNotSigned() {
        tradeJson = tradeView(role = "buyer", state = "disputed")
        // Signed by the pinned key for this trade and escrow, but paying the seller less than the whole balance.
        val short = listOf(SettlementPayout(SELLER_REFUND, BALANCE - 1))
        rulingJson = signedStatement(winner = "seller", payouts = short)
        val vm = vm(FakeEscrow(buyerFacts(pinned = true), short))
        loaded(vm)
        awaitState(vm, "verified") { it.ruling is RulingCheck.Verified }
        assertEquals(LiveActionResult.Refused("settlement-mismatch"), runBlocking { vm.release() })
        val vm2 = vm(FakeEscrow(buyerFacts(pinned = true), sellerRulingSet()))
        loaded(vm2)
        assertEquals(LiveActionResult.Refused("wrong-payouts"), runBlocking { vm2.release() })
        assertTrue(wallet.cosignCalls.isEmpty())
    }

    @Test
    fun laterRulingNamingAnotherWinnerIsRefused() {
        tradeJson = tradeView(role = "buyer", state = "disputed")
        rulingJson = signedStatement(winner = "seller", payouts = sellerRulingSet())
        val escrow = FakeEscrow(buyerFacts(pinned = true).copy(firstRecordedWinner = "buyer"), sellerRulingSet())
        val vm = vm(escrow)
        loaded(vm)
        awaitState(vm, "flip refused") { it.ruling == RulingCheck.Refused("ruling-winner-flip") }
        assertTrue(escrow.winners.isEmpty())
        assertEquals(LiveActionResult.Refused("missing-ruling"), runBlocking { vm.release() })
        assertTrue(wallet.cosignCalls.isEmpty())
    }

    @Test
    fun rulingSignedByAnotherKeyIsRefused() {
        tradeJson = tradeView(role = "buyer", state = "disputed")
        rulingJson = signedStatement(winner = "seller", payouts = sellerRulingSet())
        val other = KeyPairGenerator.getInstance("Ed25519").generateKeyPair()
        val otherHex = other.public.encoded.takeLast(32).toByteArray().toHex()
        val vm = vm(FakeEscrow(buyerFacts(pinned = false), sellerRulingSet()), modKey = otherHex)
        loaded(vm)
        awaitState(vm, "ruling refused") { it.ruling == RulingCheck.Refused("bad-signature") }
        assertTrue(vm.state.value.promptPayoutConfirmation)
    }

    @Test
    fun factsAndSettlementToStringRedactAddresses() {
        val text = listOf(buyerFacts(pinned = true), settlementFacts(), UnsignedSettlement(releaseSet(), "abcd"), FeeWallets(FEE_WALLET, PAYROLL)).joinToString()
        for (a in listOf(ESCROW, BUYER_PAYOUT, SELLER_REFUND, FEE_WALLET, PAYROLL)) assertFalse(a in text)
    }

    // ----- payout sets and vectors -----------------------------------------------------------

    @Test
    fun payoutsForMatchesWebShapes() {
        val base = PayoutFacts(SettlementKind.RELEASE, AMOUNT, "buyer", AMOUNT + 7, BUYER_PAYOUT, SELLER_REFUND, FEE_WALLET, PAYROLL)
        // Buyer's ad: the 1% comes out of the buyer's payout; the surplus goes back to the seller.
        assertEquals(
            listOf(
                SettlementPayout(BUYER_PAYOUT, AMOUNT - 10_000_000_000L, true),
                SettlementPayout(FEE_WALLET, 5_000_000_000L, true),
                SettlementPayout(PAYROLL, 5_000_000_000L, true),
                SettlementPayout(SELLER_REFUND, 7),
            ),
            payoutsFor(base),
        )
        assertEquals(listOf(SettlementPayout(SELLER_REFUND, AMOUNT + 7)), payoutsFor(base.copy(kind = SettlementKind.DISPUTE_SELLER)))
        // A recovery comes out of the buyer's proceeds and is its own fee-bearing output.
        val rec = payoutsFor(base.copy(lienRecovery = SignedRecovery(OTHER, 20_000_000_000L)))
        assertEquals(AMOUNT - 30_000_000_000L, rec[0].amountAtomic)
        assertEquals(SettlementPayout(OTHER, 20_000_000_000L, true), rec[3])
        // Underfunded, duplicate addresses, a too-small recovery: refused.
        for (bad in listOf(
            base.copy(balanceAtomic = AMOUNT - 1),
            base.copy(payrollWallet = FEE_WALLET),
            base.copy(lienRecovery = SignedRecovery(OTHER, 1)),
        )) {
            assertTrue(runCatching { payoutsFor(bad) }.isFailure)
        }
    }

    @Test
    fun canonicalJsonMatchesGeneralVectorsAndEscapesControls() {
        val vectors = vectorRoot().getValue("canonicalJson").jsonObject.getValue("vectors").jsonArray
        assertEquals(6, vectors.size)
        for (v in vectors.map { it.jsonObject }) {
            val name = v.getValue("name").jsonPrimitive.content
            val expected = v.getValue("canonical").jsonPrimitive.content
            val actual = canonicalJson(v.getValue("input"))
            assertEquals("canonicalJson[$name]", expected, actual)
            assertEquals(
                "canonicalJson[$name] utf8",
                v.getValue("canonicalUtf8Hex").jsonPrimitive.content,
                actual.toByteArray(Charsets.UTF_8).toHex(),
            )
        }
        // ESC (U+001B) as JSON.stringify writes it.
        assertEquals("""{"s":"a\u001bb"}""", canonicalJson(buildJsonObject { put("s", "a\u001Bb") }))
        assertEquals("[1,0.5,-2]", canonicalJson(Json.parseToJsonElement("[1.0, 5e-1, -2.0]")))
    }

    @Test
    fun rulingStatementVerifierMatchesGoldenVectors() {
        val section = vectorRoot().getValue("rulingStatement").jsonObject
        assertEquals(section.getValue("canonicalJson").jsonPrimitive.content, canonicalJson(section.getValue("statement")))
        val cases = section.getValue("cases").jsonArray
        assertTrue(cases.isNotEmpty())
        for (c in cases.map { it.jsonObject }) {
            val want = c.getValue("want").jsonObject
            val result = verifyRulingStatement(
                statement = c["statement"],
                sig = c["sig"],
                modSigningPublicHex = c.getValue("modSigningPublic").jsonPrimitive.content,
                expectTrade = want.getValue("trade").jsonPrimitive.content,
                expectEscrowAddress = want.getValue("escrowAddress").jsonPrimitive.content,
                expectWinner = want["winner"]?.jsonPrimitive?.content,
                expectPayouts = want["payouts"]?.jsonArray?.map {
                    val p = it.jsonObject
                    PayoutOutput(p.getValue("address").jsonPrimitive.content, p.getValue("amountAtomic").jsonPrimitive.content.toLong())
                },
            )
            val verdict = c.getValue("verdict").jsonObject
            val name = c.getValue("name").jsonPrimitive.content
            if (verdict.getValue("ok").jsonPrimitive.content == "true") {
                assertTrue("case $name: $result", result is RulingStatementCheck.Ok)
            } else {
                assertEquals("case $name", RulingStatementCheck.Refused(verdict.getValue("reason").jsonPrimitive.content), result)
            }
        }
    }

    // ----- Payout confirmation (web runtime.ts `confirm-payout`) ---------------------------------

    @Test
    fun confirmPayoutPinsThePromptedAddressLocallyAndUnlocksMarkPaid() {
        // The escrow source's own flag is ignored once a pin store is given: the store is the authority.
        val vm = vm(FakeEscrow(buyerFacts(pinned = true), releaseSet()), pins = pins)
        loaded(vm)
        assertTrue(vm.state.value.promptPayoutConfirmation)
        assertEquals(PayoutPinStore.glance(BUYER_PAYOUT), vm.state.value.payoutToConfirmGlance)
        assertEquals("payout-not-confirmed", vm.state.value.markPaidBlock)
        assertFalse(BUYER_PAYOUT in vm.state.value.toString())
        val requestsBefore = synchronized(requests) { requests.size }

        assertEquals(LiveActionResult.Done, tapConfirm(vm))

        assertTrue(runBlocking { pins.isPinned(BUYER_PAYOUT) })
        assertFalse(vm.state.value.promptPayoutConfirmation)
        assertNull(vm.state.value.payoutToConfirmGlance)
        assertNull(vm.state.value.markPaidBlock)
        assertTrue(vm.state.value.canMarkPaid)
        // Local only, as the web: nothing is sent to the API (no trade event, no request of any kind).
        assertEquals(0, count("/v1/trades/$CODE/events", HttpMethod.Post))
        assertEquals(requestsBefore, synchronized(requests) { requests.size })
    }

    @Test
    fun confirmPayoutIsIdempotent() {
        val vm = vm(FakeEscrow(buyerFacts(pinned = false), releaseSet()), pins = pins)
        loaded(vm)
        assertEquals(LiveActionResult.Done, tapConfirm(vm))
        assertEquals(LiveActionResult.Done, tapConfirm(vm))
        assertEquals(1, pinVault.writes)
        assertFalse(vm.state.value.promptPayoutConfirmation)
    }

    @Test
    fun anAddressConfirmedOnOneTradeCountsOnAnotherThatPaysIt() {
        // Confirmed in another trade's room (or typed on this device): pins are per address, as on the web.
        runBlocking { pins.pin(BUYER_PAYOUT) }
        val vm = vm(FakeEscrow(buyerFacts(pinned = false), releaseSet()), pins = pins)
        loaded(vm)
        assertFalse(vm.state.value.promptPayoutConfirmation)
        assertNull(vm.state.value.markPaidBlock)
        assertEquals(LiveActionResult.Done, tapConfirm(vm))
        assertEquals(1, pinVault.writes)
    }

    @Test
    fun aDifferentPinnedAddressDoesNotCount() {
        runBlocking { pins.pin(OTHER) }
        tradeJson = tradeView(role = "buyer", state = "settling", settling = "release")
        val vm = vm(FakeEscrow(buyerFacts(pinned = true), releaseSet()), pins = pins)
        loaded(vm)
        // Another address is pinned, not this trade's: not pinned (fail closed), still prompted, nothing signed.
        assertTrue(vm.state.value.promptPayoutConfirmation)
        assertEquals(LiveActionResult.Refused("payout-not-confirmed"), runBlocking { vm.release() })
        assertTrue(wallet.cosignCalls.isEmpty())
        assertEquals(LiveActionResult.Done, tapConfirm(vm))
        assertTrue(runBlocking { pins.isPinned(BUYER_PAYOUT) })
        assertTrue(runBlocking { pins.isPinned(OTHER) })
    }

    @Test
    fun pinnedOwnAddressMissingFromThePayoutSetIsNotSigned() {
        tradeJson = tradeView(role = "buyer", state = "settling", settling = "release")
        // The device's own address is pinned, but the payout set (from the signed terms) pays another one.
        runBlocking { pins.pin(OTHER) }
        val facts = LocalEscrowFacts(ESCROW, OTHER, payoutPinned = true, deviceFiatCents = "25000", settlement = settlementFacts())
        val vm = vm(FakeEscrow(facts, releaseSet()), pins = pins)
        loaded(vm)
        assertEquals(LiveActionResult.Refused("missing-buyer-payout"), runBlocking { vm.release() })
        assertTrue(wallet.cosignCalls.isEmpty())
    }

    @Test
    fun pinnedOwnAddressThatIsNotTheSignedPayoutCountsAsUnpinned() {
        tradeJson = tradeView(role = "buyer", state = "settling", settling = "release")
        // The device's own address is pinned and is in the payout set (as the fee output), but it is not
        // the buyer payout both sides signed: plan() must treat it as unpinned (own == signedBuyerPayout).
        runBlocking { pins.pin(FEE_WALLET) }
        val facts = LocalEscrowFacts(ESCROW, FEE_WALLET, payoutPinned = true, deviceFiatCents = "25000", settlement = settlementFacts())
        val vm = vm(FakeEscrow(facts, releaseSet()), pins = pins)
        loaded(vm)
        assertEquals(LiveActionResult.Refused("payout-not-confirmed"), runBlocking { vm.release() })
        assertTrue(wallet.cosignCalls.isEmpty())
    }

    @Test
    fun aTapOnAPromptForAnAddressSinceReplacedIsRefused() {
        val escrow = FakeEscrow(buyerFacts(pinned = false), releaseSet())
        val vm = vm(escrow, pins = pins)
        loaded(vm)
        val rendered = vm.state.value.payoutPromptToken!!
        // A reload re-renders the same address: the token on screen stays valid.
        runBlocking { vm.reload() }
        assertEquals(rendered, vm.state.value.payoutPromptToken)
        // The address changes and the view refreshes between render and tap.
        escrow.facts = LocalEscrowFacts(ESCROW, OTHER, payoutPinned = false, deviceFiatCents = "25000", settlement = settlementFacts())
        runBlocking { vm.reload() }
        assertEquals(PayoutPinStore.glance(OTHER), vm.state.value.payoutToConfirmGlance)
        assertNotEquals(rendered, vm.state.value.payoutPromptToken)
        assertEquals(LiveActionResult.Refused("payout-changed"), runBlocking { vm.confirmPayout(rendered) })
        assertEquals(0, pinVault.writes)
        assertTrue(vm.state.value.promptPayoutConfirmation)
        // A tap on the prompt now shown pins the new address.
        assertEquals(LiveActionResult.Done, tapConfirm(vm))
        assertTrue(runBlocking { pins.isPinned(OTHER) })
        assertFalse(runBlocking { pins.isPinned(BUYER_PAYOUT) })
    }

    @Test
    fun confirmPayoutFailsWhenThePinDoesNotReadBack() {
        pinVault.dropWrites = true
        val vm = vm(FakeEscrow(buyerFacts(pinned = false), releaseSet()), pins = pins)
        loaded(vm)
        assertEquals(LiveActionResult.Failed("payout-not-saved"), tapConfirm(vm))
        assertEquals(1, pinVault.writes)
        assertTrue(vm.state.value.promptPayoutConfirmation)
        assertEquals("payout-not-saved", vm.state.value.lastError)
        assertEquals("payout-not-confirmed", vm.state.value.markPaidBlock)
    }

    @Test
    fun confirmPayoutPinsOnlyTheAddressThePromptShowed() {
        val escrow = FakeEscrow(buyerFacts(pinned = false), releaseSet())
        val vm = vm(escrow, pins = pins)
        loaded(vm)
        assertTrue(vm.state.value.promptPayoutConfirmation)
        escrow.facts = LocalEscrowFacts(ESCROW, OTHER, payoutPinned = false, deviceFiatCents = "25000", settlement = settlementFacts())
        assertEquals(LiveActionResult.Refused("payout-changed"), tapConfirm(vm))
        assertEquals(0, pinVault.writes)
        // The prompt now shows the new address; confirming that pins it.
        assertEquals(PayoutPinStore.glance(OTHER), vm.state.value.payoutToConfirmGlance)
    }

    @Test
    fun verifiedSellerRulingNotPayingBuyerNeitherPromptsNorPins() {
        tradeJson = tradeView(role = "buyer", state = "disputed")
        rulingJson = signedStatement(winner = "seller", payouts = sellerRulingSet())
        val vm = vm(FakeEscrow(buyerFacts(pinned = false), sellerRulingSet()), pins = pins)
        loaded(vm)
        awaitState(vm, "ruling verified") { it.ruling is RulingCheck.Verified }
        assertFalse(vm.state.value.promptPayoutConfirmation)
        assertNull(vm.state.value.payoutToConfirmGlance)
        assertEquals(LiveActionResult.Refused("no-payout-prompt"), tapConfirm(vm))
        assertEquals(0, pinVault.writes)
        // The seller ruling is still co-signed: it does not pay the buyer, so no pin is needed.
        assertEquals(LiveActionResult.Done, runBlocking { vm.release() })
        assertEquals(listOf(EscrowOutcome.DISPUTE_SELLER), wallet.cosignCalls.toList())
    }

    @Test
    fun confirmPayoutFailsWhenThePinIsNotSaved() {
        pinVault.failWrites = true
        val vm = vm(FakeEscrow(buyerFacts(pinned = false), releaseSet()), pins = pins)
        loaded(vm)
        assertEquals(LiveActionResult.Failed("payout-not-saved"), tapConfirm(vm))
        assertTrue(vm.state.value.promptPayoutConfirmation)
        assertEquals("payout-not-saved", vm.state.value.lastError)
    }

    @Test
    fun confirmPayoutRefusedForSellerAndWithoutAStore() {
        tradeJson = tradeView(role = "seller", state = "secured")
        val seller = vm(FakeEscrow(sellerFacts(), releaseSet()), pins = pins)
        loaded(seller)
        assertEquals(LiveActionResult.Refused("not-buyer"), tapConfirm(seller))
        tradeJson = tradeView(role = "buyer", state = "secured")
        val noStore = vm(FakeEscrow(buyerFacts(pinned = false), releaseSet()))
        loaded(noStore)
        assertEquals(LiveActionResult.Refused("no-pin-store"), tapConfirm(noStore))
        assertEquals(0, pinVault.writes)
    }

    // ----- fixtures ---------------------------------------------------------------------------

    private fun vectorRoot(): JsonObject {
        val stream = javaClass.classLoader!!.getResourceAsStream("android-crypto-vectors.json")!!
        return Json.parseToJsonElement(stream.bufferedReader().readText()).jsonObject
    }

    private fun settlementFacts() = SettlementFacts(
        balanceAtomic = BALANCE,
        poster = "seller",
        amountAtomic = AMOUNT,
        signedBuyerPayout = BUYER_PAYOUT,
        signedSellerRefund = SELLER_REFUND,
    )

    private fun buyerFacts(pinned: Boolean, fiatCents: String? = "25000") =
        LocalEscrowFacts(ESCROW, BUYER_PAYOUT, pinned, deviceFiatCents = fiatCents, settlement = settlementFacts())

    private fun sellerFacts() = LocalEscrowFacts(ESCROW, SELLER_REFUND, payoutPinned = false, settlement = settlementFacts())

    /** The release this device works out: seller's ad, balance exactly amount + 1%. */
    private fun releaseSet() = listOf(
        SettlementPayout(BUYER_PAYOUT, AMOUNT, true),
        SettlementPayout(FEE_WALLET, 5_000_000_000L, true),
        SettlementPayout(PAYROLL, 5_000_000_000L, true),
    )

    /** A ruling for the seller: the whole balance back to the seller's signed refund address. */
    private fun sellerRulingSet() = listOf(SettlementPayout(SELLER_REFUND, BALANCE))

    private fun signedStatement(winner: String, payouts: List<SettlementPayout>, tamper: Boolean = false): String {
        val statement: JsonElement = buildJsonObject {
            put("v", 1)
            put("trade", CODE)
            put("escrowAddress", ESCROW)
            put("round", 1)
            put("rulingId", "r-1")
            put("outcome", if (winner == "buyer") "release-to-buyer" else "refund-to-seller")
            put("winner", winner)
            put("payouts", buildJsonArray {
                payouts.forEach { p -> add(buildJsonObject { put("address", p.address); put("amountAtomic", p.amountAtomic.toString()) }) }
            })
            put("issuedAt", "2026-12-01T12:00:00.000Z")
        }
        val signer = Signature.getInstance("Ed25519")
        signer.initSign(MOD_KEYS.private)
        signer.update(("x2f/ruling-statement/v1\u0000" + canonicalJson(statement)).toByteArray(Charsets.UTF_8))
        val sig = signer.sign()
        if (tamper) sig[0] = (sig[0].toInt() xor 1).toByte()
        return buildJsonObject {
            put("statement", statement)
            put("sig", JsonPrimitive(sig.toHex()))
        }.toString()
    }

    // ----- the device's escrow run (Track 14) ------------------------------------------------

    private class FakeRun(status: EscrowRunStatus) : EscrowRunHandle {
        override val status = MutableStateFlow(status)
        val acts = java.util.Collections.synchronizedList(mutableListOf<EscrowRunAction>())
        override suspend fun act(action: EscrowRunAction) {
            acts += action
            if (action is EscrowRunAction.ConfirmPayout) status.value = status.value.copy(payoutToConfirm = null)
        }
    }

    private class FakeRuns(val run: FakeRun?, val gate: kotlinx.coroutines.CompletableDeferred<Unit>? = null) : EscrowRunSource {
        val opened = java.util.Collections.synchronizedList(mutableListOf<String>())
        val closed = java.util.Collections.synchronizedList(mutableListOf<String>())
        override suspend fun open(code: String): EscrowRunHandle? { opened += code; gate?.await(); return run }
        override fun close(code: String) { closed += code }
    }

    private fun vmWithRuns(runs: FakeRuns) = LiveTradeViewModel(
        CODE, api(), events, wallet, FakeEscrow(buyerFacts(pinned = true), releaseSet()), FakeCodec(), MOD_PUBLIC_HEX,
        FeeWallets(FEE_WALLET, PAYROLL), payoutPins = pins, scope = scope, escrowRuns = runs,
    )

    // ----- opening a dispute (web DisputeScreen onOpen, rules.ts disputeEntry) ------------------------

    private fun disputePosts() = synchronized(requests) {
        requests.filter { it.url.encodedPath == "/v1/trades/$CODE/dispute" && it.method == HttpMethod.Post }.map { (it.body as TextContent).text }
    }

    /** A paid trade whose seller's confirm window ends [confirmBy] (the view's serverNow is 00:30). */
    private fun paidView(role: String, confirmBy: String) =
        tradeView(role = role, state = "paid").replace("\"takenAt\"", "\"paidAt\":\"2026-11-01T00:10:00.000Z\",\"confirmBy\":\"$confirmBy\",\"confirmWindowMin\":90,\"takenAt\"")

    @Test
    fun aDisputeIsOpenedOnlyWhenTheTradeAllowsOneAndWithThisSidesReasonAndANoteThatFits() {
        tradeJson = tradeView(role = "buyer", state = "secured")
        disputeJson = disputeWith("no-action")
        val vm = vm()
        loaded(vm)
        // The buyer before "I've paid": the machine refuses it, so nothing is sent.
        assertEquals(LiveActionResult.Refused("dispute-not-open"), runBlocking { vm.openDispute("paid", "") })
        tradeJson = tradeView(role = "seller", state = "secured")
        vm.refresh()
        awaitState(vm, "seller view") { it.trade?.role == "seller" }
        assertEquals(LiveActionResult.Refused("bad-reason"), runBlocking { vm.openDispute("escalated", "") })
        assertEquals(LiveActionResult.Refused("note-too-long"), runBlocking { vm.openDispute("paid", "x".repeat(1001)) })
        assertEquals(emptyList<String>(), disputePosts())
        val reads = count("/v1/trades/$CODE")
        assertEquals(LiveActionResult.Done, runBlocking { vm.openDispute("silent", "x".repeat(1000)) })
        val body = Json.parseToJsonElement(disputePosts().single()).jsonObject
        assertEquals("silent", body.getValue("reason").jsonPrimitive.content)
        assertEquals(1000, body.getValue("note").jsonPrimitive.content.length)
        assertEquals("i1", vm.state.value.openedDispute?.incidentId)
        assertTrue("the trade is read again", count("/v1/trades/$CODE") > reads)
    }

    @Test
    fun whetherADisputeMayOpenIsReadOnTheServersClockNotTheDevices() {
        // The device's clock runs a day ahead; the server says the seller's window ends in ten minutes.
        var device = java.time.Instant.parse("2026-11-02T00:30:00.000Z").toEpochMilli()
        tradeJson = paidView("buyer", confirmBy = "2026-11-01T00:40:00.000Z")
        disputeJson = disputeWith("no-action")
        val vm = vm(clock = { device })
        loaded(vm)
        assertEquals(LiveActionResult.Refused("dispute-not-open"), runBlocking { vm.openDispute("paid", "") })
        assertEquals(emptyList<String>(), disputePosts())
        // Ten minutes later on the device (so on the server too): it opens.
        device += 10 * 60_000L
        assertEquals(LiveActionResult.Done, runBlocking { vm.openDispute("paid", "") })
        assertEquals(1, disputePosts().size)
    }

    @Test
    fun aRefusedOpenIsReportedAndTheTradeReadAgainOnAConflict() {
        tradeJson = tradeView(role = "seller", state = "secured")
        disputeJson = null // the mock answers 404 not-found
        val vm = vm()
        loaded(vm)
        assertEquals(LiveActionResult.Failed("not-found"), runBlocking { vm.openDispute("paid", "") })
        assertNull(vm.state.value.openedDispute)
        assertEquals("not-found", vm.state.value.lastError)
    }

    // ----- the dispute room (web DisputeSlot: the dispute read again with each trade view) -------------

    @Test
    fun theDisputeRoomReadsTheDisputeWithEachTradeViewAndNeverWithoutOne() {
        tradeJson = tradeView(role = "buyer", state = "secured")
        disputeJson = disputeWith("release-to-buyer")
        val vm = vm()
        loaded(vm)
        assertTrue(vm.disputeRoom.state.value.read)
        assertNull(vm.disputeRoom.state.value.dispute)
        assertEquals(0, count("/v1/trades/$CODE/dispute"))
        tradeJson = tradeView(role = "buyer", state = "disputed")
        vm.refresh()
        awaitTrue("the dispute read") { vm.disputeRoom.state.value.dispute?.incidentId == "i1" }
        // The buyer's room has it; the seller's pay-form outcome is never set for a buyer.
        assertNull(vm.state.value.disputeOutcome)
        assertEquals(1, count("/v1/trades/$CODE/dispute"))
    }

    @Test
    fun aConflictOnOpeningIsReportedAndTheTradeReadAgain() {
        tradeJson = tradeView(role = "seller", state = "secured")
        disputePostRefusal = HttpStatusCode.Conflict to "dispute-exists"
        val vm = vm()
        loaded(vm)
        val reads = count("/v1/trades/$CODE")
        assertEquals(LiveActionResult.Failed("dispute-exists"), runBlocking { vm.openDispute("paid", "") })
        assertEquals(1, disputePosts().size)
        assertNull(vm.state.value.openedDispute)
        assertEquals("dispute-exists", vm.state.value.lastError)
        assertEquals("the trade is read again on a 409", reads + 1, count("/v1/trades/$CODE"))
    }

    @Test
    fun aRefusalOtherThanAConflictDoesNotReadTheTradeAgain() {
        tradeJson = tradeView(role = "seller", state = "secured")
        disputePostRefusal = HttpStatusCode.BadRequest to "bad-request"
        val vm = vm()
        loaded(vm)
        val reads = count("/v1/trades/$CODE")
        assertEquals(LiveActionResult.Failed("bad-request"), runBlocking { vm.openDispute("paid", "") })
        assertEquals(reads, count("/v1/trades/$CODE"))
    }

    @Test
    fun aSecondOpenWhileTheFirstIsInFlightIsRefusedBusyAndSendsNothing_andTheFirstFinishesInTheViewModel() {
        tradeJson = tradeView(role = "seller", state = "secured")
        disputeJson = disputeWith("no-action")
        val gate = kotlinx.coroutines.CompletableDeferred<Unit>()
        disputePostGate = gate
        val vm = vm()
        loaded(vm)
        val first = kotlinx.coroutines.CompletableDeferred<LiveActionResult>()
        // The UI's path: the open runs in the view model's scope, not the screen's.
        vm.onOpenDispute("paid", "") { first.complete(it) }
        runBlocking { withTimeout(5_000) { while (disputePosts().isEmpty()) delay(10) } }
        assertEquals(LiveActionResult.Refused("busy"), runBlocking { vm.openDispute("silent", "") })
        assertEquals(1, disputePosts().size)
        assertFalse(first.isCompleted)
        gate.complete(Unit)
        assertEquals(LiveActionResult.Done, runBlocking { withTimeout(5_000) { first.await() } })
        assertEquals(1, disputePosts().size)
        assertEquals("i1", vm.state.value.openedDispute?.incidentId)
    }

    private fun disputeWith(outcome: String) = """{"incidentId":"i1","openedBy":"buyer","reason":"paid","openedAt":"t","afterRefund":true,"goalAt":"t","replyDueAt":"t","round":1,"status":"ruled","ruling":{"round":1,"outcome":"$outcome","reason":"r","moderatorName":"m","ruledAt":"t"},"serverNow":"t"}"""

    @Test
    fun theSellersPaymentProofIsSentOnlyWhileTheFormIsDue() {
        tradeJson = tradeView(role = "seller", state = "disputed")
        disputeJson = disputeWith("seller-sends-xmr")
        val sent = java.util.Collections.synchronizedList(mutableListOf<Triple<String, String, String>>())
        val sender = com.x2f.demo.core.state.PaymentProofSender { code, h, k -> sent += Triple(code, h, k); "accepted" }
        val restitution = com.x2f.demo.core.state.Restitution(BUYER_PAYOUT, java.math.BigInteger(AMOUNT.toString()))
        val run = FakeRun(EscrowRunStatus(phase = EscrowRunPhase.DONE, role = "seller", restitution = restitution))
        val vm = LiveTradeViewModel(
            CODE, api(), events, wallet, FakeEscrow(buyerFacts(pinned = true), releaseSet()), FakeCodec(), MOD_PUBLIC_HEX,
            FeeWallets(FEE_WALLET, PAYROLL), payoutPins = pins, scope = scope, escrowRuns = FakeRuns(run), proofSender = sender,
            clockMs = { disputeClock },
        )
        loaded(vm)
        awaitState(vm, "the form is due") { it.paymentProofDue }
        val hash = "ab".repeat(32)
        val key = "cd".repeat(32)
        assertEquals(com.x2f.demo.core.state.PaymentProofResult.Sent("accepted"), runBlocking { vm.sendPaymentProof(hash.uppercase(), key) })
        assertEquals(listOf(Triple(CODE, hash, key)), sent.toList())
        // Not due (no verified target; another outcome): nothing is sent.
        run.status.value = run.status.value.copy(restitution = null)
        awaitState(vm, "no target") { !it.paymentProofDue }
        assertTrue(runBlocking { vm.sendPaymentProof(hash, key) } is com.x2f.demo.core.state.PaymentProofResult.Refused)
        run.status.value = run.status.value.copy(restitution = restitution)
        disputeJson = disputeWith("no-action")
        disputeClock += com.x2f.demo.core.state.DISPUTE_READ_MS
        vm.refresh()
        awaitState(vm, "another outcome") { it.disputeOutcome == "no-action" && !it.paymentProofDue }
        assertTrue(runBlocking { vm.sendPaymentProof(hash, key) } is com.x2f.demo.core.state.PaymentProofResult.Refused)
        assertEquals(1, sent.size)
        assertFalse(vm.state.value.toString().contains(key))
    }

    @Volatile private var disputeClock = 1_000_000L

    private fun proofVm(run: FakeRun, sender: com.x2f.demo.core.state.PaymentProofSender) = LiveTradeViewModel(
        CODE, api(), events, wallet, FakeEscrow(buyerFacts(pinned = true), releaseSet()), FakeCodec(), MOD_PUBLIC_HEX,
        FeeWallets(FEE_WALLET, PAYROLL), payoutPins = pins, scope = scope, escrowRuns = FakeRuns(run), proofSender = sender,
        clockMs = { disputeClock },
    )

    @Test
    fun aTradeViewThatLeavesTheDisputeNeverShowsBesideTheSellersOldOutcome() {
        tradeJson = tradeView(role = "seller", state = "disputed")
        disputeJson = disputeWith("seller-sends-xmr")
        val restitution = com.x2f.demo.core.state.Restitution(BUYER_PAYOUT, java.math.BigInteger(AMOUNT.toString()))
        // The room's own scope on one thread (as Main): its collectors run only when that thread is free.
        val executor = java.util.concurrent.Executors.newSingleThreadExecutor()
        val roomScope = CoroutineScope(SupervisorJob() + executor.asCoroutineDispatcher())
        try {
            val vm = LiveTradeViewModel(
                CODE, api(), events, wallet, FakeEscrow(buyerFacts(pinned = true), releaseSet()), FakeCodec(), MOD_PUBLIC_HEX,
                FeeWallets(FEE_WALLET, PAYROLL), payoutPins = pins, scope = roomScope,
                escrowRuns = FakeRuns(FakeRun(EscrowRunStatus(phase = EscrowRunPhase.DONE, role = "seller", restitution = restitution))),
                proofSender = { _, _, _ -> "accepted" }, clockMs = { disputeClock },
            )
            runBlocking { vm.reload() }
            awaitState(vm, "the form is due") { it.paymentProofDue && it.disputeOutcome == "seller-sends-xmr" && it.disputeWatch != null }
            // The room's thread is busy: whatever the trade view's own update wrote is what the room shows now.
            val busy = java.util.concurrent.CountDownLatch(1)
            val free = java.util.concurrent.CountDownLatch(1)
            executor.execute { busy.countDown(); free.await() }
            busy.await()
            tradeJson = tradeView(role = "seller", state = "refunded") // the dispute left the view
            val reload = CoroutineScope(Dispatchers.Default).async { vm.reload() }
            try {
                // Off the room's thread: the new view is applied (what follows may wait for that thread).
                awaitState(vm, "the new view applied") { it.trade?.state == "refunded" }
                val st = vm.state.value
                assertEquals("refunded", st.trade?.state)
                assertNull("no outcome beside a trade without a dispute", st.disputeOutcome)
                assertNull(st.disputeWatch)
                assertFalse("no payment proof due", st.paymentProofDue)
            } finally {
                free.countDown()
            }
            runBlocking { withTimeout(5_000) { reload.await() } }
            awaitState(vm, "settled") { it.trade?.state == "refunded" && it.disputeOutcome == null && !it.paymentProofDue }
        } finally {
            roomScope.cancel()
            executor.shutdownNow()
        }
    }

    @Test
    fun aSecondProofWhileOneIsSendingIsRefusedAndTheFormShowsItBusy() {
        tradeJson = tradeView(role = "seller", state = "disputed")
        disputeJson = disputeWith("seller-sends-xmr")
        val gate = kotlinx.coroutines.CompletableDeferred<Unit>()
        val sent = java.util.concurrent.atomic.AtomicInteger()
        val sender = com.x2f.demo.core.state.PaymentProofSender { _, _, _ -> sent.incrementAndGet(); gate.await(); "accepted" }
        val restitution = com.x2f.demo.core.state.Restitution(BUYER_PAYOUT, java.math.BigInteger(AMOUNT.toString()))
        val vm = proofVm(FakeRun(EscrowRunStatus(phase = EscrowRunPhase.DONE, role = "seller", restitution = restitution)), sender)
        loaded(vm)
        awaitState(vm, "the form is due") { it.paymentProofDue }
        val hash = "ab".repeat(32)
        val key = "cd".repeat(32)
        val first = CoroutineScope(Dispatchers.Default).async { vm.sendPaymentProof(hash, key) }
        awaitState(vm, "sending") { it.paymentProofSending }
        // The form left the screen and came back (its own busy flag is gone): the view model refuses a second send.
        val second = runBlocking { withTimeout(5_000) { vm.sendPaymentProof(hash, key) } }
        assertEquals("in-flight", (second as com.x2f.demo.core.state.PaymentProofResult.Refused).code)
        // The busy flag is set before the first send reaches the sender (on another thread): wait for it, then once.
        awaitTrue("the first send reached the sender") { sent.get() == 1 }
        gate.complete(Unit)
        assertEquals(com.x2f.demo.core.state.PaymentProofResult.Sent("accepted"), runBlocking { first.await() })
        awaitState(vm, "sent") { !it.paymentProofSending }
        assertEquals(1, sent.get())
    }

    /** Gap 12: the finished trade's rating calls (only the review state is read here). */
    private class FakeReviews : com.x2f.demo.core.state.TradeReviewApi {
        val views = java.util.concurrent.atomic.AtomicInteger(0)
        override suspend fun view(code: String): com.x2f.demo.core.state.TradeReviewView {
            views.incrementAndGet()
            return com.x2f.demo.core.state.TradeReviewView(reviewable = true)
        }
        override suspend fun review(code: String, input: com.x2f.demo.core.state.ReviewInput) = Unit
        override suspend fun skip(code: String) = Unit
        override suspend fun completedTrades(): Int? = null
        override suspend fun feedback(mood: String, note: String) = Unit
    }

    private fun disputeAt(status: String, round: Int, outcome: String) =
        """{"incidentId":"i1","openedBy":"buyer","reason":"paid","openedAt":"t","afterRefund":false,"goalAt":"t","replyDueAt":"t","round":$round,"status":"$status","ruling":{"round":$round,"outcome":"$outcome","reason":"r","moderatorName":"m","ruledAt":"t"},"serverNow":"t"}"""

    @Test
    fun theBuyersRatingRoomReadsTheDisputeOncePerInterval_reReadsTheRatingOnAnAppeal_andNeverHoldsTheOutcome() {
        tradeJson = tradeView(role = "buyer", state = "disputed")
        disputeJson = disputeAt("ruled", 1, "buyer-wins")
        val reviews = FakeReviews()
        val vm = LiveTradeViewModel(
            CODE, api(), events, wallet, FakeEscrow(buyerFacts(pinned = true), releaseSet()), FakeCodec(), MOD_PUBLIC_HEX,
            FeeWallets(FEE_WALLET, PAYROLL), payoutPins = pins, scope = scope, clockMs = { disputeClock }, reviewApi = reviews,
        )
        loaded(vm)
        awaitState(vm, "the dispute read") { it.disputeWatch?.status == "ruled" }
        // The ruling's outcome is the seller's pay form alone: never held for the buyer.
        assertNull(vm.state.value.disputeOutcome)
        assertEquals(com.x2f.demo.core.state.DisputeWatch("ruled", 1, "buyer-wins"), vm.state.value.disputeWatch)
        awaitTrue("the rating state read for the ruling") { reviews.views.get() >= 1 }
        val path = "/v1/trades/$CODE/dispute"
        val reads = count(path)
        val views = reviews.views.get()

        // Appealed meanwhile, but inside the interval: the rate limit holds, nothing is read again.
        disputeJson = disputeAt("appealed", 1, "buyer-wins")
        repeat(3) { runBlocking { vm.reload() } }
        assertEquals("not on every poll", reads, count(path))
        assertEquals(views, reviews.views.get())

        // Once the interval passed: the dispute is read again, the appeal changes the watch, the rating is read again.
        disputeClock += com.x2f.demo.core.state.DISPUTE_READ_MS
        runBlocking { vm.reload() }
        assertEquals(reads + 1, count(path))
        awaitState(vm, "the appeal") { it.disputeWatch?.status == "appealed" }
        awaitTrue("the rating state read again on the appeal") { reviews.views.get() == views + 1 }
        assertNull(vm.state.value.disputeOutcome)

        // The same dispute read again: the same watch, so the rating is not read again.
        disputeClock += com.x2f.demo.core.state.DISPUTE_READ_MS
        runBlocking { vm.reload() }
        assertEquals(reads + 2, count(path))
        Thread.sleep(100)
        assertEquals(views + 1, reviews.views.get())

        // A second round with a new outcome: read again.
        disputeJson = disputeAt("ruled", 2, "seller-wins")
        disputeClock += com.x2f.demo.core.state.DISPUTE_READ_MS
        runBlocking { vm.reload() }
        awaitState(vm, "round 2") { it.disputeWatch?.round == 2 }
        awaitTrue("the rating state read for round 2") { reviews.views.get() == views + 2 }
        assertNull(vm.state.value.disputeOutcome)
    }

    // ----- the dispute facts derive from the dispute room's state and the trade (its own re-reads too) -----

    /** The dispute room's calls, answering [current]; [readGate] holds the next read (once). */
    private class RoomCalls(@Volatile var current: com.x2f.demo.core.network.DisputeViewDto?) : com.x2f.demo.core.state.DisputeRoomCalls {
        val reads = java.util.concurrent.atomic.AtomicInteger()
        @Volatile var onAppeal: () -> com.x2f.demo.core.network.DisputeViewDto? = { null }
        @Volatile var readGate: kotlinx.coroutines.CompletableDeferred<Unit>? = null
        override suspend fun read(code: String): com.x2f.demo.core.network.DisputeViewDto? {
            reads.incrementAndGet()
            readGate?.let { g ->
                readGate = null
                g.await()
            }
            return current
        }
        override suspend fun appeal(code: String, why: String): com.x2f.demo.core.network.DisputeViewDto? = onAppeal()
    }

    /** A round's ruling whose appeal window is open by the trade view's server clock (2026-11-01T00:30Z). */
    private fun roomDispute(status: String, outcome: String, round: Int = 1, appealedBy: String? = null) =
        Json { ignoreUnknownKeys = true }.decodeFromString(
            com.x2f.demo.core.network.DisputeViewDto.serializer(),
            """{"incidentId":"i1","openedBy":"buyer","reason":"paid","openedAt":"t","afterRefund":false,"goalAt":"t","replyDueAt":"t","round":$round,"status":"$status","ruling":{"round":$round,"outcome":"$outcome","reason":"r","moderatorName":"m","ruledAt":"t","appealUntil":"2026-11-03T00:00:00.000Z"},"appeal":${appealedBy?.let { """{"by":"$it","at":"t"}""" } ?: "null"},"serverNow":"t"}""",
        )

    private fun roomVm(calls: RoomCalls) = LiveTradeViewModel(
        CODE, api(), events, wallet, FakeEscrow(buyerFacts(pinned = true), releaseSet()), FakeCodec(), MOD_PUBLIC_HEX,
        FeeWallets(FEE_WALLET, PAYROLL), payoutPins = pins, scope = scope, clockMs = { disputeClock }, disputeCalls = calls,
    )

    /** Every disputeOutcome the buyer's state ever held (it must hold none). */
    private fun outcomesSeen(vm: LiveTradeViewModel): MutableList<String> {
        val seen = Collections.synchronizedList(mutableListOf<String>())
        scope.launch { vm.state.collect { s -> s.disputeOutcome?.let { seen += it } } }
        return seen
    }

    @Test
    fun a204AppealsOwnReReadReachesTheWatchAndTheBuyerNeverHoldsTheOutcome() {
        tradeJson = tradeView(role = "buyer", state = "disputed")
        val calls = RoomCalls(roomDispute("ruled", "release-to-buyer"))
        val vm = roomVm(calls)
        val seen = outcomesSeen(vm)
        loaded(vm)
        awaitState(vm, "the ruling") { it.disputeWatch == com.x2f.demo.core.state.DisputeWatch("ruled", 1, "release-to-buyer") }
        val reads = calls.reads.get()
        // A 204 (no view): the room reads the dispute again itself; the trade's own re-read keeps to the interval.
        calls.onAppeal = {
            calls.current = roomDispute("appealed", "release-to-buyer", appealedBy = "buyer")
            null
        }
        assertEquals(LiveActionResult.Done, runBlocking { vm.disputeRoom.appeal("a good long reason") })
        assertEquals("only the room's forced read", reads + 1, calls.reads.get())
        awaitState(vm, "the appeal reached the watch") { it.disputeWatch?.status == "appealed" }
        assertNull(vm.state.value.disputeOutcome)
        assertEquals(emptyList<String>(), seen.toList())
    }

    @Test
    fun a409AppealsReReadReachesTheSellersWatchAndOutcome() {
        tradeJson = tradeView(role = "seller", state = "disputed")
        val calls = RoomCalls(roomDispute("ruled", "no-action"))
        val vm = roomVm(calls)
        loaded(vm)
        awaitState(vm, "the ruling") { it.disputeWatch?.status == "ruled" && it.disputeOutcome == "no-action" }
        calls.onAppeal = {
            calls.current = roomDispute("ruled", "seller-sends-xmr", round = 2)
            throw com.x2f.demo.core.network.X2fApiException(
                409,
                com.x2f.demo.core.network.X2fApiError.from(com.x2f.demo.core.network.ApiErrorBody(error = "wrong-state"), null),
                com.x2f.demo.core.network.ApiErrorBody(error = "wrong-state"),
                "POST",
                "/v1/trades/$CODE/appeal",
            )
        }
        assertEquals(LiveActionResult.Failed("wrong-state"), runBlocking { vm.disputeRoom.appeal("a good long reason") })
        awaitState(vm, "the 409's re-read reached the watch") { it.disputeWatch == com.x2f.demo.core.state.DisputeWatch("ruled", 2, "seller-sends-xmr") }
        assertEquals("seller-sends-xmr", vm.state.value.disputeOutcome)
    }

    @Test
    fun anAppealWhoseTradeRefreshFailsStillReachesTheWatch() {
        tradeJson = tradeView(role = "buyer", state = "disputed")
        val calls = RoomCalls(roomDispute("ruled", "release-to-buyer"))
        val vm = roomVm(calls)
        val seen = outcomesSeen(vm)
        loaded(vm)
        awaitState(vm, "the ruling") { it.disputeWatch?.status == "ruled" }
        val answered = roomDispute("appealed", "release-to-buyer", appealedBy = "buyer")
        calls.onAppeal = { answered }
        tradeStatus = HttpStatusCode.ServiceUnavailable
        tradeError = """{"error":"down"}"""
        assertEquals(LiveActionResult.Done, runBlocking { vm.disputeRoom.appeal("a good long reason") })
        tradeStatus = HttpStatusCode.OK
        awaitState(vm, "the appeal's answer reached the watch") { it.disputeWatch?.status == "appealed" }
        assertEquals(emptyList<String>(), seen.toList())
    }

    @Test
    fun aSlowDisputeReadCompletingAfterANewerViewNeverLeavesTheWatchNullOrStale() {
        tradeJson = tradeView(role = "seller", state = "disputed")
        val calls = RoomCalls(roomDispute("ruled", "no-action"))
        val vm = roomVm(calls)
        loaded(vm)
        awaitState(vm, "the ruling") { it.disputeWatch?.status == "ruled" }
        // Every state this room shows: never a watch or an outcome beside a trade with no dispute.
        val strays = Collections.synchronizedList(mutableListOf<String>())
        scope.launch {
            vm.state.collect { st ->
                val t = st.trade
                if (t != null && t.state != "disputed" && t.dispute == null && (st.disputeWatch != null || st.disputeOutcome != null)) strays += "${t.state}: ${st.disputeWatch} ${st.disputeOutcome}"
            }
        }
        // A forced read is held on its way; a newer trade view (same dispute) queues behind it.
        val gate = kotlinx.coroutines.CompletableDeferred<Unit>()
        calls.readGate = gate
        val slow = scope.async { vm.reload(forceDispute = true) }
        awaitTrue("the slow read started") { gate.isActive && calls.readGate == null }
        val newer = scope.async { vm.reload() }
        calls.current = roomDispute("ruled", "seller-sends-xmr", round = 2)
        gate.complete(Unit)
        runBlocking { slow.await(); newer.await() }
        awaitState(vm, "the latest read") { it.disputeWatch == com.x2f.demo.core.state.DisputeWatch("ruled", 2, "seller-sends-xmr") }
        assertEquals("seller-sends-xmr", vm.state.value.disputeOutcome)
        // The trade leaves its dispute: no watch, no outcome, whatever completes later.
        tradeJson = tradeView(role = "seller", state = "released")
        runBlocking { vm.reload() }
        awaitState(vm, "no dispute") { it.disputeWatch == null && it.disputeOutcome == null }
        assertEquals(emptyList<String>(), strays.toList())
    }

    @Test
    fun aBuyersRoomWithoutARatingCardReadsTheDisputeThroughTheDisputeRoomButNeverHoldsTheOutcome() {
        tradeJson = tradeView(role = "buyer", state = "disputed")
        disputeJson = disputeAt("ruled", 1, "buyer-wins")
        val vm = proofVm(FakeRun(EscrowRunStatus(phase = EscrowRunPhase.DONE, role = "buyer")), { _, _, _ -> "accepted" })
        loaded(vm)
        // Both roles see the dispute room, so the buyer reads the dispute (one read path) even without a rating card.
        awaitState(vm, "the dispute read") { it.disputeWatch?.status == "ruled" }
        val path = "/v1/trades/$CODE/dispute"
        val reads = count(path)
        assertTrue(reads >= 1)
        disputeClock += com.x2f.demo.core.state.DISPUTE_READ_MS
        runBlocking { vm.reload() }
        assertEquals(reads + 1, count(path))
        assertEquals(com.x2f.demo.core.state.DisputeWatch("ruled", 1, "buyer-wins"), vm.state.value.disputeWatch)
        assertEquals("buyer-wins", vm.disputeRoom.state.value.dispute?.ruling?.outcome)
        // The outcome is the seller's pay form alone: never held for the buyer.
        assertNull(vm.state.value.disputeOutcome)
    }

    @Test
    fun theSellersDisputeIsReadOncePerIntervalWhileTheTradeStaysTheSameAndAtOnceWhenItChanges() {
        tradeJson = tradeView(role = "seller", state = "disputed")
        disputeJson = disputeWith("seller-sends-xmr")
        val vm = proofVm(FakeRun(EscrowRunStatus(phase = EscrowRunPhase.DONE, role = "seller")), { _, _, _ -> "accepted" })
        loaded(vm)
        awaitState(vm, "outcome read") { it.disputeOutcome == "seller-sends-xmr" }
        val path = "/v1/trades/$CODE/dispute"
        val reads = count(path)
        repeat(3) { runBlocking { vm.reload() } }
        assertEquals("not on every poll", reads, count(path))
        disputeClock += com.x2f.demo.core.state.DISPUTE_READ_MS
        runBlocking { vm.reload() }
        assertEquals(reads + 1, count(path))
        // The trade's state changed: read at once.
        tradeJson = tradeView(role = "seller", state = "refunded")
        runBlocking { vm.reload() }
        assertEquals(reads + 1, count(path)) // not disputed and no mark: nothing to read, the outcome is dropped
        assertNull(vm.state.value.disputeOutcome)
        tradeJson = tradeView(role = "seller", state = "disputed")
        runBlocking { vm.reload() }
        assertEquals(reads + 2, count(path))
    }

    @Test
    fun aModeratorJoiningAProofRequestAndTheUsersRefreshReadTheDisputeWithinTheInterval() {
        tradeJson = tradeView(role = "seller", state = "disputed")
        disputeJson = disputeWith("seller-sends-xmr")
        val vm = proofVm(FakeRun(EscrowRunStatus(phase = EscrowRunPhase.DONE, role = "seller")), { _, _, _ -> "accepted" })
        loaded(vm)
        awaitState(vm, "outcome read") { it.disputeOutcome == "seller-sends-xmr" }
        val path = "/v1/trades/$CODE/dispute"
        val reads = count(path)
        // The trade's state and dispute mark stay the same, and the clock stands still: these read it anyway.
        disputeJson = disputeWith("no-action")
        runBlocking { events.signals.emit(X2fStreamSignal.Event(X2fLiveEvent.ModeratorJoined(CODE, "mod"))) }
        awaitTrue("read on the moderator's join") { count(path) == reads + 1 }
        awaitState(vm, "the new ruling") { it.disputeOutcome == "no-action" }
        runBlocking { events.signals.emit(X2fStreamSignal.Event(X2fLiveEvent.ProofRequested(CODE, "mod"))) }
        awaitTrue("read on the proof request") { count(path) == reads + 2 }
        vm.refresh()
        awaitTrue("read on the user's refresh") { count(path) == reads + 3 }
        // Another trade's event reads nothing; a background reload still keeps to the interval.
        runBlocking { events.signals.emit(X2fStreamSignal.Event(X2fLiveEvent.ModeratorJoined("WXYZ-WXYZ-WXYZ-WXYZ", "mod"))) }
        runBlocking { vm.reload() }
        assertEquals(reads + 3, count(path))
    }

    @Test
    fun theOpenDisputeRoomPollsTheDisputeUntilItLeaves() {
        tradeJson = tradeView(role = "seller", state = "disputed")
        disputeJson = disputeWith("seller-sends-xmr")
        val vm = LiveTradeViewModel(
            CODE, api(), events, wallet, FakeEscrow(buyerFacts(pinned = true), releaseSet()), FakeCodec(), MOD_PUBLIC_HEX,
            FeeWallets(FEE_WALLET, PAYROLL), payoutPins = pins, scope = scope,
            escrowRuns = FakeRuns(FakeRun(EscrowRunStatus(phase = EscrowRunPhase.DONE, role = "seller"))),
            clockMs = { disputeClock }, disputePollMs = 50,
        )
        loaded(vm)
        awaitState(vm, "outcome read") { it.disputeOutcome == "seller-sends-xmr" }
        val path = "/v1/trades/$CODE/dispute"
        val reads = count(path)
        disputeJson = disputeWith("no-action")
        val poll = scope.launch { vm.pollDisputeWhileShown() }
        awaitTrue("polled twice") { count(path) >= reads + 2 }
        awaitState(vm, "the polled ruling") { it.disputeOutcome == "no-action" }
        runBlocking { poll.cancelAndJoin() }
        val after = count(path)
        runBlocking { delay(200) }
        assertEquals(after, count(path))
    }

    @Test
    fun aRoomWithARunShowsItTakesThePromptThroughItAndStopsItOnTeardown() {
        val run = FakeRun(
            EscrowRunStatus(phase = EscrowRunPhase.READY, role = "buyer", escrowAddress = ESCROW, payoutToConfirm = BUYER_PAYOUT),
        )
        val runs = FakeRuns(run)
        val vm = vmWithRuns(runs)
        loaded(vm)
        awaitState(vm, "the run's status") { it.escrowRun?.phase == EscrowRunPhase.READY }
        assertEquals(listOf(CODE), runs.opened.toList())
        // The run's prompt is the one shown (the room's earlier escrow source is pinned here and would show none).
        awaitState(vm, "the run's prompt") { it.payoutPromptToken != null }
        tapConfirm(vm)
        assertEquals(listOf<EscrowRunAction>(EscrowRunAction.ConfirmPayout(BUYER_PAYOUT)), run.acts.toList())
        vm.closeEscrow()
        vm.closeEscrow()
        assertEquals(listOf(CODE), runs.closed.toList())
    }

    @Test
    fun inLiveModeNothingActsOnTheEscrowUntilTheRunIsOpen() {
        val gate = kotlinx.coroutines.CompletableDeferred<Unit>()
        val run = FakeRun(EscrowRunStatus(phase = EscrowRunPhase.READY, role = "buyer", escrowAddress = ESCROW, payoutToConfirm = BUYER_PAYOUT))
        val runs = FakeRuns(run, gate)
        // The room's earlier source would allow "I've paid" (pinned, secured): it must not be used meanwhile.
        val vm = vmWithRuns(runs)
        loaded(vm)
        awaitTrue("asked for a run") { runs.opened.isNotEmpty() }
        assertEquals(LiveActionResult.Refused("escrow-not-ready"), runBlocking { vm.markPaid() })
        assertEquals(LiveActionResult.Refused("no-payout-prompt"), runBlocking { vm.confirmPayout("any") })
        assertFalse(vm.state.value.promptPayoutConfirmation)
        assertEquals(0, count("/v1/trades/$CODE/events", HttpMethod.Post))
        assertTrue(run.acts.isEmpty())
        gate.complete(Unit)
        awaitState(vm, "the run's prompt") { it.payoutPromptToken != null }
    }

    @Test
    fun aSellerRulingThisRoomVerifiedHidesTheRunsPayoutPrompt() {
        tradeJson = tradeView(role = "buyer", state = "disputed")
        rulingJson = signedStatement(winner = "seller", payouts = sellerRulingSet())
        // A run that (wrongly, e.g. restarted with no statement served) still asks for the buyer's payout.
        val run = FakeRun(EscrowRunStatus(phase = EscrowRunPhase.READY, role = "buyer", escrowAddress = ESCROW, payoutToConfirm = BUYER_PAYOUT))
        val vm = LiveTradeViewModel(
            CODE, api(), events, wallet, FakeEscrow(buyerFacts(pinned = false), sellerRulingSet()), FakeCodec(), MOD_PUBLIC_HEX,
            FeeWallets(FEE_WALLET, PAYROLL), payoutPins = pins, scope = scope, escrowRuns = FakeRuns(run),
        )
        loaded(vm)
        awaitState(vm, "the run's status") { it.escrowRun != null }
        awaitState(vm, "ruling verified") { it.ruling is RulingCheck.Verified }
        vm.refresh()
        awaitTrue("refreshed") { count("/v1/trades/$CODE") >= 2 }
        Thread.sleep(200)
        assertFalse(vm.state.value.promptPayoutConfirmation)
        assertNull(vm.state.value.payoutPromptToken)
        assertEquals(LiveActionResult.Refused("no-payout-prompt"), tapConfirm(vm))
        assertTrue(run.acts.isEmpty())
    }

    @Test
    fun iVePaidIsLockedWhileTheRunFindsTheInstructionsAreNotTheAttestedOnes() {
        val run = FakeRun(
            EscrowRunStatus(
                phase = EscrowRunPhase.READY, role = "buyer", escrowAddress = ESCROW,
                instructions = com.x2f.demo.core.state.InstructionsCheck(null, ok = false), refusal = "view-mismatch",
            ),
        )
        val vm = vmWithRuns(FakeRuns(run))
        loaded(vm)
        awaitState(vm, "the run's status") { it.escrowRun != null }
        run.status.value = run.status.value.copy(fiatCents = java.math.BigInteger(vm.state.value.trade!!.fiatCents))
        awaitState(vm, "locked") { it.markPaidBlock == "escrow-refused" }
        assertTrue(vm.state.value.escrowRun!!.instructionsMismatch)
        assertNull(vm.state.value.escrowRun!!.paymentInstructions)
        assertEquals(LiveActionResult.Refused("escrow-refused"), runBlocking { vm.markPaid() })
        assertTrue(run.acts.isEmpty())
        assertEquals(0, count("/v1/trades/$CODE/events", HttpMethod.Post))
        // The attested ones: the lock lifts and the text reaches the room.
        run.status.value = run.status.value.copy(instructions = com.x2f.demo.core.state.InstructionsCheck("Pay by SEPA", ok = true), refusal = null)
        awaitState(vm, "unlocked") { it.markPaidBlock == null }
        assertEquals("Pay by SEPA", vm.state.value.escrowRun!!.paymentInstructions)
    }

    @Test
    fun aFailedRunPromptsForNothing() {
        val run = FakeRun(EscrowRunStatus(phase = EscrowRunPhase.READY, role = "buyer", escrowAddress = ESCROW, payoutToConfirm = BUYER_PAYOUT))
        val vm = vmWithRuns(FakeRuns(run))
        loaded(vm)
        awaitState(vm, "the run's prompt") { it.payoutPromptToken != null }
        run.status.value = run.status.value.copy(phase = EscrowRunPhase.ERROR, error = "escrow-failed")
        awaitState(vm, "no prompt") { !it.promptPayoutConfirmation && it.payoutPromptToken == null }
    }

    @Test
    fun inLiveModeARoomWithoutARunNeverTakesTheWalletDirectPathAndStillClosesTheSource() {
        val runs = FakeRuns(null)
        val vm = vmWithRuns(runs)
        loaded(vm)
        awaitTrue("asked for a run") { runs.opened.isNotEmpty() }
        assertNull(vm.state.value.escrowRun)
        assertEquals(LiveActionResult.Refused("escrow-not-ready"), runBlocking { vm.markPaid() })
        assertEquals("escrow-not-ready", vm.state.value.markPaidBlock)
        assertEquals(ReleaseGate.Blocked("escrow-not-ready"), vm.state.value.releaseGate)
        assertEquals(0, count("/v1/trades/$CODE/events", HttpMethod.Post))
        vm.closeEscrow()
        assertEquals(listOf(CODE), runs.closed.toList())
    }

    @Test
    fun aBuildWhoseEscrowConfigWasRefusedShowsRuntimeFailedAndRefusesEveryEscrowAction() {
        // The facts the room's earlier (wallet-direct) path reads would allow "I've paid" and the seller's release:
        // with FailedEscrowRuns (no runtime: a refused or missing relay / daemon config) neither path runs, and the
        // room shows the web's RUNTIME_FAILED for the trade this device confirmed.
        fun failedRuns(role: String) = com.x2f.demo.core.state.FailedEscrowRuns(
            com.x2f.demo.core.escrow.LocalEscrowStore(object : com.x2f.demo.core.escrow.LocalEscrowVault {
                val values = mutableMapOf<String, String>()
                override fun read(key: String): String? = values[key]
                override fun contains(key: String): Boolean = values.containsKey(key)
                override fun write(key: String, value: String) {
                    values[key] = value
                }
            }).also { store ->
                runBlocking {
                    store.putConfirmed(
                        com.x2f.demo.core.escrow.ConfirmedTradeRecord(
                            code = CODE, role = role, ownAddress = if (role == "buyer") BUYER_PAYOUT else SELLER_REFUND,
                            deal = com.x2f.demo.core.escrow.ConfirmedDealRecord("seller", AMOUNT.toString(), "CAD", "25000", "200000"),
                        ),
                    )
                }
            },
        )
        val buyer = LiveTradeViewModel(
            CODE, api(), events, wallet, FakeEscrow(buyerFacts(pinned = false), releaseSet()), FakeCodec(), MOD_PUBLIC_HEX,
            FeeWallets(FEE_WALLET, PAYROLL), payoutPins = pins, scope = scope, escrowRuns = failedRuns("buyer"),
        )
        loaded(buyer)
        awaitState(buyer, "the stopped escrow") { it.escrowRun != null && it.markPaidBlock == "escrow-stopped" }
        val run = buyer.state.value.escrowRun!!
        assertEquals(EscrowRunPhase.ERROR, run.phase)
        assertEquals("escrow-failed", run.error)
        assertFalse(run.retryable)
        assertEquals(com.x2f.demo.core.state.FailedEscrowRuns.runtimeFailed(null), EscrowRunStatus(phase = run.phase, error = run.error, retryable = run.retryable))
        assertEquals(LiveActionResult.Refused("escrow-stopped"), runBlocking { buyer.markPaid() })
        assertEquals(LiveActionResult.Refused("no-payout-prompt"), tapConfirm(buyer))
        assertFalse(buyer.state.value.promptPayoutConfirmation)
        // What the room shows: a failed escrow card with the web's sentence, "I've paid" locked with the stopped text.
        val ui = com.x2f.demo.ui.screens.tradeRoomUiOf(buyer.state.value)
        assertEquals("Escrow stopped", ui.escrowParty!!.headline)
        assertEquals(com.x2f.demo.ui.screens.ESCROW_CANNOT_RUN_TEXT, ui.escrowParty!!.detail)
        assertTrue(ui.escrowParty!!.failed)
        assertFalse(ui.markPaidEnabled)
        assertTrue(ui.markPaidBlockedText!!.startsWith(com.x2f.demo.ui.screens.ESCROW_CANNOT_RUN_TEXT))
        buyer.closeEscrow()

        tradeJson = tradeView(role = "seller", state = "paid")
        val seller = LiveTradeViewModel(
            CODE, api(), events, wallet, FakeEscrow(sellerFacts(), releaseSet()), FakeCodec(), MOD_PUBLIC_HEX,
            FeeWallets(FEE_WALLET, PAYROLL), payoutPins = pins, scope = scope, escrowRuns = failedRuns("seller"),
        )
        loaded(seller)
        awaitState(seller, "the stopped escrow") { it.releaseGate == ReleaseGate.Blocked("escrow-failed") }
        assertEquals(LiveActionResult.Refused("escrow-failed"), runBlocking { seller.release() })
        assertFalse(com.x2f.demo.ui.screens.tradeRoomUiOf(seller.state.value).releaseEnabled)
        assertEquals(0, count("/v1/trades/$CODE/events", HttpMethod.Post))
        assertTrue(wallet.cosignCalls.isEmpty())
        // The handle itself refuses every action.
        runBlocking {
            val h = failedRuns("seller").open(CODE)!!
            for (a in listOf(EscrowRunAction.Release, EscrowRunAction.ConfirmPayout(BUYER_PAYOUT))) {
                try {
                    h.act(a)
                    fail("$a must be refused")
                } catch (e: com.x2f.demo.core.state.EscrowRunRefused) {
                    assertEquals("escrow-failed", e.reason)
                }
            }
        }
    }

    private companion object {
        const val CODE = "ABCD-EFGH-JKMN-PQRS"
        const val AMOUNT = 1_000_000_000_000L
        const val BALANCE = 1_010_000_000_000L
        val ESCROW = "5" + "A".repeat(94)
        val BUYER_PAYOUT = "8" + "B".repeat(94)
        val SELLER_REFUND = "8" + "C".repeat(94)
        val FEE_WALLET = "4" + "D".repeat(94)
        val PAYROLL = "4" + "F".repeat(94)
        val OTHER = "8" + "E".repeat(94)
        val MOD_KEYS = KeyPairGenerator.getInstance("Ed25519").generateKeyPair()
        val MOD_PUBLIC_HEX = MOD_KEYS.public.encoded.takeLast(32).toByteArray().toHex()

        fun ByteArray.toHex() = joinToString("") { "%02x".format(it) }

        fun roleOf(json: String) = Json.parseToJsonElement(json).jsonObject.getValue("role").jsonPrimitive.content

        fun tradeView(role: String, state: String, settling: String? = null) = """{"code":"$CODE","role":"$role","poster":"seller","state":"$state","counterparty":{"displayName":"bob","completedTrades":1,"online":false,"lastSeenAt":null,"typicalMinutes":4.5,"positivePct":100,"badges":[],"featuredBadges":1,"stage":"starter","tradedOverXmr":null,"imported":[],"disputes":{"won":0,"lost":0}},"methodId":"interac","amountAtomic":"$AMOUNT","fiatCents":"25000","lockedRate":{"currency":"CAD","centsPerXmr":"2500000"},"maxFiatCents":"200000","receivedAtomic":"$AMOUNT","confirmations":10,"releasable":true,"settling":${settling?.let { "\"$it\"" } ?: "null"},"dispute":${if (state == "disputed") """{"by":"buyer","at":"t"}""" else "null"},"takenAt":"2026-11-01T00:00:00.000Z","serverNow":"2026-11-01T00:30:00.000Z"}"""
    }
}
