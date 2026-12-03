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
import com.x2f.demo.core.security.EscrowOutcome
import com.x2f.demo.core.security.PayoutOutput
import com.x2f.demo.core.security.RulingStatementCheck
import com.x2f.demo.core.security.VerifiedRuling
import com.x2f.demo.core.security.canonicalJson
import com.x2f.demo.core.security.evaluateCosign
import com.x2f.demo.core.security.verifyRulingStatement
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
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.runBlocking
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
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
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
            return if (d is com.x2f.demo.core.security.CosignDecision.Reject) SignTxResult.Refused(d.reason) else SignTxResult.Signed(unsignedTxHex + "ff", "txhash1")
        }
    }

    private class FakeEscrow(var facts: LocalEscrowFacts?, var outputs: List<PayoutOutput>) : LiveTradeEscrowSource {
        val handedOff = Collections.synchronizedList(mutableListOf<EscrowOutcome>())
        override suspend fun localFacts(tradeCode: String, role: String) = facts
        override suspend fun pendingSettlement(tradeCode: String, outcome: EscrowOutcome) = UnsignedSettlement(outputs, "abcd")
        override suspend fun handOff(tradeCode: String, outcome: EscrowOutcome, signed: SignTxResult.Signed) {
            handedOff += outcome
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
                path == "/v1/trades/$CODE/ruling-statement" ->
                    rulingJson?.let { respond(it, HttpStatusCode.OK, json) } ?: respond("", HttpStatusCode.NoContent)
                else -> respond("""{"error":"not-found"}""", HttpStatusCode.NotFound, json)
            }
        }
        return X2fApiEndpoints(trader = X2fSite(baseUrlProvider = { "https://x2f.example" }), engine = engine)
    }

    private fun vm(escrow: FakeEscrow = FakeEscrow(buyerFacts(pinned = true), releaseOutputs()), modKey: String = MOD_PUBLIC_HEX) =
        LiveTradeViewModel(CODE, api(), events, wallet, escrow, FakeCodec(), modKey, scope = scope)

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

    private fun loaded(vm: LiveTradeViewModel) = awaitState(vm, "load") { !it.loading && it.trade != null && it.chatId != null }

    // ----- tests ------------------------------------------------------------------------------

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
    fun markPaidPostsTypeAndFiatCentsOnly() {
        val vm = vm()
        loaded(vm)
        val result = runBlocking { vm.markPaid("25000") }
        assertEquals(LiveActionResult.Done, result)
        val post = synchronized(requests) { requests.single { it.url.encodedPath == "/v1/trades/$CODE/events" } }
        assertEquals(HttpMethod.Post, post.method)
        assertEquals("https://x2f.example", post.headers[HttpHeaders.Origin])
        val body = Json.parseToJsonElement((post.body as TextContent).text).jsonObject
        assertEquals(setOf("type", "fiatCents"), body.keys)
        assertEquals("mark-paid", body["type"]!!.jsonPrimitive.content)
        assertTrue(body["fiatCents"]!!.jsonPrimitive.isString)
        assertEquals("25000", body["fiatCents"]!!.jsonPrimitive.content)
        assertEquals("paid", vm.state.value.trade?.state)
    }

    @Test
    fun markPaidRefusesAnotherTotalOrSellerWithoutSending() {
        val vm = vm()
        loaded(vm)
        assertEquals(LiveActionResult.Refused("total-changed"), runBlocking { vm.markPaid("25001") })
        assertEquals(LiveActionResult.Refused("bad-total"), runBlocking { vm.markPaid("0250") })
        assertEquals(0, count("/v1/trades/$CODE/events", HttpMethod.Post))
    }

    @Test
    fun releaseBlockedWhenPolicySaysNoSendsAndSignsNothing() {
        tradeJson = tradeView(role = "buyer", state = "settling")
        val vm = vm(FakeEscrow(buyerFacts(pinned = false), releaseOutputs()))
        loaded(vm)
        awaitState(vm, "gate") { it.releaseGate == ReleaseGate.Blocked("payout-not-confirmed") }
        assertTrue(vm.state.value.promptPayoutConfirmation)
        val result = runBlocking { vm.release() }
        assertEquals(LiveActionResult.Refused("payout-not-confirmed"), result)
        assertTrue(wallet.cosignCalls.isEmpty())
        assertEquals(0, count("/v1/trades/$CODE/events", HttpMethod.Post))
        assertEquals("payout-not-confirmed", vm.state.value.lastError)
    }

    @Test
    fun releaseBlockedWhenOutputsDoNotPayBuyer() {
        tradeJson = tradeView(role = "buyer", state = "settling")
        val vm = vm(FakeEscrow(buyerFacts(pinned = true), listOf(PayoutOutput(OTHER, 1_000L))))
        loaded(vm)
        assertEquals(LiveActionResult.Refused("missing-buyer-payout"), runBlocking { vm.release() })
        assertTrue(wallet.cosignCalls.isEmpty())
    }

    @Test
    fun sellerReleasePostsReleaseStartedThenSigns() {
        tradeJson = tradeView(role = "seller", state = "paid")
        val escrow = FakeEscrow(LocalEscrowFacts(ESCROW, SELLER_REFUND, payoutPinned = false), releaseOutputs())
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
    fun disputedTradeWithoutVerifiedRulingNeverReleases() {
        tradeJson = tradeView(role = "buyer", state = "disputed")
        rulingJson = signedStatement(winner = "seller", payouts = listOf(SELLER_REFUND to 1_000_000L), tamper = true)
        val vm = vm()
        loaded(vm)
        awaitState(vm, "ruling refused") { it.ruling == RulingCheck.Refused("bad-signature") }
        assertEquals(LiveActionResult.Refused("missing-ruling"), runBlocking { vm.release() })
        assertTrue(wallet.cosignCalls.isEmpty())
    }

    @Test
    fun verifiedRoundOneSellerRulingNotPayingBuyerDoesNotPromptAndCosigns() {
        tradeJson = tradeView(role = "buyer", state = "disputed")
        val payouts = listOf(SELLER_REFUND to 1_000_000L)
        rulingJson = signedStatement(winner = "seller", payouts = payouts)
        val escrow = FakeEscrow(buyerFacts(pinned = false), payouts.map { PayoutOutput(it.first, it.second) })
        val vm = vm(escrow)
        loaded(vm)
        awaitState(vm, "ruling verified") { it.ruling is RulingCheck.Verified }
        val ruling = (vm.state.value.ruling as RulingCheck.Verified).ruling
        assertEquals("seller", ruling.winner)
        assertEquals(1, ruling.round)
        assertFalse(vm.state.value.promptPayoutConfirmation)
        assertEquals(ReleaseGate.Ready(EscrowOutcome.DISPUTE_SELLER), vm.state.value.releaseGate)
        assertEquals(LiveActionResult.Done, runBlocking { vm.release() })
        assertEquals(listOf(EscrowOutcome.DISPUTE_SELLER), wallet.cosignCalls.toList())
        assertEquals(0, count("/v1/trades/$CODE/events", HttpMethod.Post))
    }

    @Test
    fun rulingSignedByAnotherKeyIsRefused() {
        tradeJson = tradeView(role = "buyer", state = "disputed")
        rulingJson = signedStatement(winner = "seller", payouts = listOf(SELLER_REFUND to 1_000_000L))
        val other = KeyPairGenerator.getInstance("Ed25519").generateKeyPair()
        val otherHex = other.public.encoded.takeLast(32).toByteArray().toHex()
        val vm = vm(FakeEscrow(buyerFacts(pinned = false), listOf(PayoutOutput(SELLER_REFUND, 1_000_000L))), modKey = otherHex)
        loaded(vm)
        awaitState(vm, "ruling refused") { it.ruling == RulingCheck.Refused("bad-signature") }
        assertTrue(vm.state.value.promptPayoutConfirmation)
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
        assertEquals("""{"box":"sealed:hello"}""", (post.body as TextContent).text)
        assertEquals(LiveActionResult.Refused("empty"), runBlocking { vm.sendChat("   ") })
    }

    @Test
    fun rulingStatementVerifierMatchesGoldenVectors() {
        val stream = javaClass.classLoader!!.getResourceAsStream("android-crypto-vectors.json")!!
        val root = Json.parseToJsonElement(stream.bufferedReader().readText()).jsonObject
        val section = root.getValue("rulingStatement").jsonObject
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

    // ----- fixtures ---------------------------------------------------------------------------

    private fun buyerFacts(pinned: Boolean) = LocalEscrowFacts(ESCROW, BUYER_PAYOUT, pinned)

    private fun releaseOutputs() = listOf(PayoutOutput(BUYER_PAYOUT, 995_000_000_000L), PayoutOutput(FEE_WALLET, 5_000_000_000L))

    private fun signedStatement(winner: String, payouts: List<Pair<String, Long>>, tamper: Boolean = false): String {
        val statement: JsonElement = buildJsonObject {
            put("v", 1)
            put("trade", CODE)
            put("escrowAddress", ESCROW)
            put("round", 1)
            put("rulingId", "r-1")
            put("outcome", if (winner == "buyer") "release-to-buyer" else "refund-to-seller")
            put("winner", winner)
            put("payouts", buildJsonArray {
                payouts.forEach { (a, n) -> add(buildJsonObject { put("address", a); put("amountAtomic", n.toString()) }) }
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

    private companion object {
        const val CODE = "ABCD-EFGH-JKMN-PQRS"
        val ESCROW = "5" + "A".repeat(94)
        val BUYER_PAYOUT = "8" + "B".repeat(94)
        val SELLER_REFUND = "8" + "C".repeat(94)
        val FEE_WALLET = "4" + "D".repeat(94)
        val OTHER = "8" + "E".repeat(94)
        val MOD_KEYS = KeyPairGenerator.getInstance("Ed25519").generateKeyPair()
        val MOD_PUBLIC_HEX = MOD_KEYS.public.encoded.takeLast(32).toByteArray().toHex()

        fun ByteArray.toHex() = joinToString("") { "%02x".format(it) }

        fun roleOf(json: String) = Json.parseToJsonElement(json).jsonObject.getValue("role").jsonPrimitive.content

        fun tradeView(role: String, state: String) = """{"code":"$CODE","role":"$role","poster":"seller","state":"$state","counterparty":{"displayName":"bob","completedTrades":1,"online":false,"lastSeenAt":null,"typicalMinutes":4.5,"positivePct":100,"badges":[],"featuredBadges":1,"stage":"starter","tradedOverXmr":null,"imported":[],"disputes":{"won":0,"lost":0}},"methodId":"interac","amountAtomic":"1000000000000","fiatCents":"25000","lockedRate":{"currency":"CAD","centsPerXmr":"2500000"},"maxFiatCents":"200000","receivedAtomic":"1000000000000","confirmations":10,"releasable":true,"settling":${if (state == "settling") "\"release\"" else "null"},"dispute":${if (state == "disputed") """{"by":"buyer","at":"t"}""" else "null"},"takenAt":"2026-11-01T00:00:00.000Z","serverNow":"2026-11-01T00:30:00.000Z"}"""
    }
}
