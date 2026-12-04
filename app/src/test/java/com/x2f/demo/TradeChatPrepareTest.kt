package com.x2f.demo

import com.x2f.demo.core.escrow.ConfirmedDealRecord
import com.x2f.demo.core.escrow.ConfirmedTradeRecord
import com.x2f.demo.core.escrow.LocalEscrowStore
import com.x2f.demo.core.escrow.LocalEscrowVault
import com.x2f.demo.core.escrow.MoneroNetwork
import com.x2f.demo.core.escrow.SignalsVault
import com.x2f.demo.core.network.ApiErrorBody
import com.x2f.demo.core.network.ChatAttestationDto
import com.x2f.demo.core.network.ChatIdentityRequest
import com.x2f.demo.core.network.RulingStatementEnvelopeDto
import com.x2f.demo.core.network.TradeViewDto
import com.x2f.demo.core.network.X2fApiEndpoints
import com.x2f.demo.core.network.X2fApiError
import com.x2f.demo.core.network.X2fApiException
import com.x2f.demo.core.network.X2fJson
import com.x2f.demo.core.network.X2fSite
import com.x2f.demo.core.security.PayoutPinStore
import com.x2f.demo.core.state.ChatPrepared
import com.x2f.demo.core.state.EscrowRunRecord
import com.x2f.demo.core.state.EscrowRunStore
import com.x2f.demo.core.state.EscrowRuntimeApi
import com.x2f.demo.core.state.EscrowRuntimeDeps
import com.x2f.demo.core.state.EscrowTransportFactory
import com.x2f.demo.core.state.FeeWallets
import com.x2f.demo.core.state.LiveChatVault
import com.x2f.demo.core.state.LiveEscrowRuntime
import com.x2f.demo.core.state.LiveTradeChatCodec
import com.x2f.demo.core.state.isFinalChatRefusal
import com.x2f.demo.core.state.prepareTradeChat
import com.x2f.demo.core.state.tradeChatPreparer
import io.ktor.client.engine.mock.MockEngine
import io.ktor.client.engine.mock.respond
import io.ktor.http.Headers
import io.ktor.http.HttpHeaders
import io.ktor.http.HttpMethod
import io.ktor.http.HttpStatusCode
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Rule
import org.junit.Test
import org.junit.rules.Timeout
import java.util.Base64
import java.util.Collections
import java.util.concurrent.atomic.AtomicInteger

/** Gap 9: web chat/prepare.ts, engine.ts `prepare` and escrow/runtime.ts `prepareChat`. */
class TradeChatPrepareTest {
    @get:Rule val timeout: Timeout = Timeout.seconds(30)

    private val trade = "WXYZ-2345-6789-ABCD"
    private val chat = "CHAT-2345-6789-ABCD"
    private val chatNorm = "CHAT-2345-6789-ABCD"

    private fun apiError(status: Int, code: String) = X2fApiException(status, X2fApiError.from(ApiErrorBody(error = code), null), null, "GET", "/x")

    private fun tradeView(state: String): TradeViewDto = X2fJson.decodeFromString(
        TradeViewDto.serializer(),
        """{"code":"$trade","role":"buyer","poster":"seller","state":"$state","counterparty":{"tradeTag":"sam"},
        "methodId":"zelle","amountAtomic":"1000000000000","fiatCents":"33000","lockedRate":{"currency":"USD","centsPerXmr":"33000"},
        "maxFiatCents":"33000","receivedAtomic":"0","takenAt":"2026-12-01T00:00:00.000Z","serverNow":"2026-12-01T00:00:00.000Z"}""",
    )

    // ── prepare.ts: what is final ────────────────────────────────────

    @Test fun onlyA4xxOtherThan401_408_429IsFinal() {
        for (s in listOf(400, 403, 404, 409, 410, 422)) assertTrue("$s", isFinalChatRefusal(apiError(s, "x")))
        for (s in listOf(401, 408, 429, 500, 502, 503)) assertFalse("$s", isFinalChatRefusal(apiError(s, "x")))
        assertFalse(isFinalChatRefusal(java.io.IOException("offline")))
        assertFalse(isFinalChatRefusal(IllegalStateException("engine")))
    }

    @Test fun thePreparerOpensTheTradesChatThenPreparesIt() = runBlocking {
        val calls = mutableListOf<String>()
        val p = tradeChatPreparer(openTradeChat = { calls += "open:$it"; chat }, prepare = { calls += "prepare:$it"; ChatPrepared.REGISTERED })
        p(trade)
        assertEquals(listOf("open:$trade", "prepare:$chat"), calls)
        // A final refusal resolves (nothing left to do); anything that may pass throws, so the run tries again.
        tradeChatPreparer({ throw apiError(403, "blocked") }, { fail("never prepared"); "" })(trade)
        tradeChatPreparer({ chat }, { throw apiError(410, "chat-purged") })(trade)
        for (e in listOf(apiError(401, "unauthorized"), apiError(429, "slow-down"), apiError(503, "busy"), java.io.IOException("offline"))) {
            val thrown = runCatching { tradeChatPreparer({ throw e }, { "" })(trade) }.exceptionOrNull()
            assertTrue("$e", thrown === e)
        }
    }

    // ── runtime.ts prepareChat: the loop ─────────────────────────────

    @Test fun theLoopAsksOnlyForAnOpenTrade() = runBlocking {
        for (s in listOf("released", "refunded", "cancelled", "lapsed")) {
            assertFalse(prepareTradeChat(trade, { tradeView(s) }, { fail("asked for a $s trade") }, 5) { false })
        }
        val asked = AtomicInteger()
        assertTrue(prepareTradeChat(trade, { tradeView("secured") }, { asked.incrementAndGet() }, 5) { false })
        assertEquals(1, asked.get())
    }

    @Test fun theLoopStopsOnA404Or410AndRetriesAnythingElse() = runBlocking {
        assertFalse(prepareTradeChat(trade, { throw apiError(404, "not-found") }, { fail("asked") }, 5) { false })
        assertFalse(prepareTradeChat(trade, { throw apiError(410, "chat-purged") }, { fail("asked") }, 5) { false })
        assertFalse(prepareTradeChat(trade, { tradeView("funding") }, { throw apiError(410, "chat-purged") }, 5) { false })
        val reads = AtomicInteger()
        val asks = AtomicInteger()
        val ok = prepareTradeChat(
            trade,
            { if (reads.incrementAndGet() < 3) throw java.io.IOException("offline") else tradeView("secured") },
            { if (asks.incrementAndGet() < 2) throw apiError(503, "busy") },
            5,
        ) { false }
        assertTrue(ok)
        assertEquals(4, reads.get())
        assertEquals(2, asks.get())
    }

    @Test fun aStoppedRunAsksNothingAndMarksNothing() = runBlocking {
        assertFalse(prepareTradeChat(trade, { fail("read"); tradeView("secured") }, { fail("asked") }, 5) { true })
        var stopped = false
        assertFalse(prepareTradeChat(trade, { tradeView("secured") }, { stopped = true }, 5) { stopped })
    }

    // ── engine.ts prepare over the real chat stack ───────────────────

    private class ChatVault : LiveChatVault {
        val entries = java.util.concurrent.ConcurrentHashMap<String, String>()
        override fun read(key: String): String? = entries[key]
        override fun contains(key: String): Boolean = entries.containsKey(key)
        override fun write(key: String, value: String) { entries[key] = value }
        override fun remove(key: String) { entries.remove(key) }
    }

    private val requests = Collections.synchronizedList(mutableListOf<String>())
    @Volatile private var mySignPublic: String? = null
    @Volatile private var purged = false
    @Volatile private var registered: String? = null

    private fun chatApi(): X2fApiEndpoints {
        val engine = MockEngine { req ->
            val path = req.url.encodedPath
            requests += "${req.method.value} $path"
            val json = Headers.build { append(HttpHeaders.ContentType, "application/json") }
            when {
                purged && path.startsWith("/v1/chats/") -> respond("""{"error":"chat-purged"}""", HttpStatusCode.Gone, json)
                path == "/v1/trades/$trade/chat" && req.method == HttpMethod.Post -> respond("""{"chat":"$chat","role":"buyer"}""", HttpStatusCode.OK, json)
                path == "/v1/chats/$chat" -> respond(
                    """{"chat":"$chat","role":"buyer","offerId":"o1","createdAt":"2026-12-01T00:00:00.000Z",
                    "mySignPublic":${(mySignPublic ?: registered)?.let { "\"$it\"" } ?: "null"}}""",
                    HttpStatusCode.OK, json,
                )
                path == "/v1/chats/$chat/identity" -> {
                    val body = (req.body as io.ktor.http.content.TextContent).text
                    registered = kotlinx.serialization.json.Json.parseToJsonElement(body).let { (it as kotlinx.serialization.json.JsonObject)["signPublic"].toString().trim('"') }
                    respond("""{"ok":true,"role":"buyer"}""", HttpStatusCode.Created, json)
                }
                else -> respond("""{"error":"not-found"}""", HttpStatusCode.NotFound, json)
            }
        }
        return X2fApiEndpoints(trader = X2fSite(baseUrlProvider = { "https://x2f.example" }), engine = engine)
    }

    private val modKeyHex = "11".repeat(32)

    private fun codec(api: X2fApiEndpoints, vault: ChatVault) =
        LiveTradeChatCodec.over(api.chat, vault, modKeyHex, now = { 1_000L }, newSeed = { ByteArray(32) { 3 } }) as LiveTradeChatCodec

    @Test fun prepareRegistersTheChatIdentityAndReadsNothingElse() = runBlocking {
        val api = chatApi()
        val vault = ChatVault()
        api.tradeChatPreparer(codec(api, vault))(trade)
        assertEquals(listOf("POST /v1/trades/$trade/chat", "GET /v1/chats/$chat", "POST /v1/chats/$chat/identity"), requests.toList())
        assertTrue(vault.entries.containsKey("x2f.chat.identity.v1.$chatNorm"))
        assertTrue(vault.entries.getValue("x2f.chat.record.v1.$chatNorm").contains("\"registered\":true"))
        // Again: the identity is already registered, so nothing is made or posted.
        requests.clear()
        assertEquals(ChatPrepared.REGISTERED, codec(api, vault).prepare(chat))
        assertEquals(listOf("GET /v1/chats/$chat"), requests.toList())
        api.close()
    }

    @Test fun anotherDeviceHoldingTheRoleMakesNothing() = runBlocking {
        val api = chatApi()
        val vault = ChatVault()
        mySignPublic = "ab".repeat(32)
        assertEquals(ChatPrepared.OTHER_DEVICE, codec(api, vault).prepare(chat))
        assertTrue(vault.entries.isEmpty())
        assertFalse(requests.any { it.endsWith("/identity") })
        api.close()
    }

    @Test fun aPurgedChatIsErasedFromThisDeviceAndRethrown() = runBlocking {
        val api = chatApi()
        val vault = ChatVault()
        codec(api, vault).prepare(chat)
        vault.entries["x2f.chat.state.v1.$chatNorm"] = "state"
        assertTrue(vault.entries.keys.any { it.contains(chatNorm) })
        purged = true
        val e = runCatching { codec(api, vault).prepare(chat) }.exceptionOrNull()
        assertTrue(e is X2fApiException && e.status == 410)
        assertFalse(vault.entries.containsKey("x2f.chat.identity.v1.$chatNorm"))
        assertFalse(vault.entries.containsKey("x2f.chat.record.v1.$chatNorm"))
        // The preparer counts the purge as final: nothing left to do.
        api.tradeChatPreparer(codec(api, vault))(trade)
        api.close()
    }

    // ── the escrow run asks once its trade identity is registered ────

    private class RunVault : SignalsVault, LocalEscrowVault {
        val values = java.util.concurrent.ConcurrentHashMap<String, String>()
        override fun read(key: String): String? = values[key]
        override fun contains(key: String): Boolean = values.containsKey(key)
        override fun write(key: String, value: String) { values[key] = value }
        override fun erase(key: String): Boolean = values.remove(key).let { true }
    }

    private inner class RunApi(val state: String) : EscrowRuntimeApi {
        val events = Collections.synchronizedList(mutableListOf<String>())
        override suspend fun trade(code: String): TradeViewDto = tradeView(state)
        override suspend fun registerIdentity(code: String, body: ChatIdentityRequest) {
            events += "register"
        }
        override suspend fun attestation(code: String) = ChatAttestationDto(status = "pending")
        override suspend fun rulingStatement(code: String): RulingStatementEnvelopeDto? = null
        override suspend fun afterRefundStatement(code: String): RulingStatementEnvelopeDto? = null
        override suspend fun settledStatement(code: String): RulingStatementEnvelopeDto? = null
    }

    private val confirmed = ConfirmedTradeRecord(
        code = "WXYZ-2345-6789-ABCD", role = "buyer", ownAddress = "4".repeat(95),
        deal = ConfirmedDealRecord("seller", "1000000000000", "USD", "33000", "33000"),
    )

    private fun runtime(api: RunApi, vault: RunVault, scope: CoroutineScope, ask: suspend (String) -> Unit) = LiveEscrowRuntime(
        EscrowRuntimeDeps(
            api = api,
            vault = vault,
            localStore = LocalEscrowStore(vault),
            pins = PayoutPinStore(PayoutPinStoreTest.FakePinVault(), Dispatchers.Unconfined),
            engine = { error("no wallet before the attestation") },
            transports = EscrowTransportFactory { _, _, _, _ -> error("no transport before the attestation") },
            modSigningPublicHex = modKeyHex,
            feeWallets = FeeWallets("fee", "payroll"),
            network = MoneroNetwork.MAINNET,
            pollMs = 10,
            prepareChat = ask,
        ),
        scope,
    )

    @Test fun theRunAsksAfterRegisteringAndNotForAClosedTradeOrOnePreparedBefore() = runBlocking {
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
        try {
            val api = RunApi("funding")
            val asked = Collections.synchronizedList(mutableListOf<String>())
            val rt = runtime(api, RunVault(), scope) { code -> api.events += "ask"; asked += code }
            rt.open(confirmed.code, confirmed)
            withTimeout(10_000) { while (asked.isEmpty()) delay(5) }
            assertEquals(listOf("register", "ask"), api.events.toList())
            assertEquals(listOf(confirmed.code), asked.toList())
            delay(100)
            assertEquals(1, asked.size) // done: never asked again in this run
            rt.closeAll()

            // A closed trade: never asked.
            val closedApi = RunApi("released")
            val never = AtomicInteger()
            val rt2 = runtime(closedApi, RunVault(), scope) { never.incrementAndGet() }
            rt2.open(confirmed.code, confirmed)
            withTimeout(10_000) { while (closedApi.events.isEmpty()) delay(5) }
            delay(100)
            assertEquals(0, never.get())
            rt2.closeAll()

            // A record that kept `chatPrepared`: a resume does not ask again.
            val vault = RunVault()
            EscrowRunStore(vault).save(
                EscrowRunRecord(
                    code = confirmed.code, role = "buyer", identitySeed = Base64.getEncoder().encodeToString(ByteArray(32) { 5 }),
                    identityCreatedAt = 1, registered = true, sizeAtomic = "1000000000000", fundedSeen = false, chatPrepared = true,
                ),
            )
            val again = AtomicInteger()
            val rt3 = runtime(RunApi("funding"), vault, scope) { again.incrementAndGet() }
            rt3.open(confirmed.code, confirmed)
            delay(150)
            assertEquals(0, again.get())
            rt3.closeAll()
        } finally {
            scope.cancel()
        }
    }

    @Test fun chatPreparedRoundTripsAndOldRecordsReadAsNotPrepared() {
        val vault = RunVault()
        val r = EscrowRunRecord(
            code = confirmed.code, role = "buyer", identitySeed = "seed", identityCreatedAt = 1, sizeAtomic = "1",
        )
        EscrowRunStore(vault).save(r)
        assertFalse(vault.values.values.single().contains("chatPrepared")) // a record without it is byte-for-byte the old one
        assertFalse(EscrowRunStore(vault).load(confirmed.code, "buyer")!!.chatPrepared)
        EscrowRunStore(vault).save(r.copy(chatPrepared = true))
        assertTrue(EscrowRunStore(vault).load(confirmed.code, "buyer")!!.chatPrepared)
    }
}
