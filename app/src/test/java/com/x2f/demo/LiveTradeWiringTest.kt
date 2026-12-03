package com.x2f.demo

import com.x2f.demo.core.escrow.LocalEscrowException
import com.x2f.demo.core.escrow.LocalEscrowRecord
import com.x2f.demo.core.escrow.LocalEscrowStore
import com.x2f.demo.core.escrow.LocalEscrowVault
import com.x2f.demo.core.escrow.SignTxResult
import com.x2f.demo.core.escrow.WalletEngineMode
import com.x2f.demo.core.escrow.selectEscrowWalletEngine
import com.x2f.demo.core.network.ChatEnvelopeDto
import com.x2f.demo.core.network.X2fApiEndpoints
import com.x2f.demo.core.network.X2fSite
import com.x2f.demo.core.network.X2fStreamSignal
import com.x2f.demo.core.network.X2fStreamState
import com.x2f.demo.core.security.EscrowOutcome
import com.x2f.demo.core.security.PayoutPinStore
import com.x2f.demo.core.state.DeviceLiveTradeEscrowSource
import com.x2f.demo.core.state.FeeWallets
import com.x2f.demo.core.state.LiveActionResult
import com.x2f.demo.core.state.LiveChatUnavailableException
import com.x2f.demo.core.state.LiveTradeConfig
import com.x2f.demo.core.state.LiveTradeEventSource
import com.x2f.demo.core.state.LiveTradeGraph
import com.x2f.demo.core.state.LiveTradeViewModel
import com.x2f.demo.core.state.ReleaseGate
import com.x2f.demo.core.state.UnavailableLiveChatCodec
import com.x2f.demo.core.state.isLiveTradeCode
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
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import kotlinx.serialization.json.JsonPrimitive
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test
import java.util.Collections

/** LocalEscrowStore, DeviceLiveTradeEscrowSource, UnavailableLiveChatCodec and the LiveTradeGraph factory. */
class LiveTradeWiringTest {

    private class FakeVault : LocalEscrowVault {
        val map = HashMap<String, String>()
        var failReads = false
        var failWrites = false
        override fun read(key: String): String? = if (failReads) throw IllegalStateException("keystore busy") else map[key]
        override fun write(key: String, value: String) {
            if (failWrites) throw IllegalStateException("keystore busy")
            map[key] = value
        }
    }

    private val vault = FakeVault()
    private val store = LocalEscrowStore(vault, Dispatchers.Unconfined)
    private val source = DeviceLiveTradeEscrowSource(store)
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Unconfined)

    @After
    fun tearDown() = scope.cancel()

    private fun record(role: String = "buyer", cents: String? = "12345", winner: String? = null) =
        LocalEscrowRecord(code = CODE, role = role, escrowAddress = ESCROW, ownAddress = OWN, deviceFiatCents = cents, rulingWinner = winner)

    private fun <T> run(block: suspend () -> T): T = runBlocking { block() }

    private fun assertRefused(code: String, block: suspend () -> Unit) {
        try {
            run(block)
            fail("expected $code")
        } catch (e: LocalEscrowException) {
            assertEquals(code, e.code)
        }
    }

    // ----- LocalEscrowStore ---------------------------------------------------------------------

    @Test
    fun store_roundTrips_underNormalisedCode_andNeverNamesAddressesInToString() = run {
        store.put(record())
        assertEquals(setOf(LocalEscrowStore.KEY_PREFIX + CODE), vault.map.keys)
        assertEquals(record(), store.read("abcd efgh jkmn pqrs"))
        assertFalse(record().toString().contains(OWN))
        assertFalse(record().toString().contains(ESCROW))
    }

    @Test
    fun store_missingOrForeignOrMalformed_isNull() = run {
        assertNull(store.read(CODE))
        assertNull(store.read("X2F-1001-NW"))
        // A record copied under another trade's key is no record for that trade.
        store.put(record())
        vault.map[LocalEscrowStore.KEY_PREFIX + OTHER] = vault.map.getValue(LocalEscrowStore.KEY_PREFIX + CODE)
        assertNull(store.read(OTHER))
        vault.map[LocalEscrowStore.KEY_PREFIX + OTHER] = "not json"
        assertNull(store.read(OTHER))
        vault.map[LocalEscrowStore.KEY_PREFIX + OTHER] = """{"v":1,"code":"$OTHER","role":"mod","escrowAddress":"e","ownAddress":"o"}"""
        assertNull(store.read(OTHER))
    }

    @Test
    fun store_put_refusesMalformedRecords() {
        assertRefused(LocalEscrowException.BAD_RECORD) { store.put(record().copy(code = "abcd-efgh-jkmn-pqrs")) }
        assertRefused(LocalEscrowException.BAD_RECORD) { store.put(record(role = "mod")) }
        assertRefused(LocalEscrowException.BAD_RECORD) { store.put(record().copy(ownAddress = " $OWN")) }
        assertRefused(LocalEscrowException.BAD_RECORD) { store.put(record(cents = "01")) }
        assertTrue(vault.map.isEmpty())
    }

    @Test
    fun store_vaultFailures_areUnavailable_notMissing() {
        run { store.put(record()) }
        vault.failReads = true
        assertRefused(LocalEscrowException.UNAVAILABLE) { store.read(CODE) }
        vault.failReads = false
        vault.failWrites = true
        assertRefused(LocalEscrowException.UNAVAILABLE) { store.recordRulingWinner(CODE, "buyer") }
    }

    @Test
    fun recordRulingWinner_firstWins_sameIsNoop_flipRefused() = run {
        store.put(record())
        store.recordRulingWinner(CODE, "seller")
        store.recordRulingWinner(CODE, "seller")
        assertEquals("seller", store.read(CODE)!!.rulingWinner)
        assertRefused(LocalEscrowException.WINNER_FLIP) { store.recordRulingWinner(CODE, "buyer") }
        assertRefused(LocalEscrowException.BAD_RECORD) { store.recordRulingWinner(CODE, "mod") }
        assertEquals("seller", store.read(CODE)!!.rulingWinner)
        assertRefused(LocalEscrowException.NO_RECORD) { store.recordRulingWinner(OTHER, "buyer") }
    }

    @Test
    fun recordPaid_onlyWithTheDevicesOwnTotal() = run {
        store.put(record())
        assertRefused(LocalEscrowException.AMOUNT_DIFFERS) { store.recordPaid(CODE, "99999") }
        assertFalse(store.read(CODE)!!.paidSeen)
        store.recordPaid(CODE, "12345")
        assertTrue(store.read(CODE)!!.paidSeen)
        assertRefused(LocalEscrowException.NO_RECORD) { store.recordPaid(OTHER, "1") }
    }

    // ----- DeviceLiveTradeEscrowSource ----------------------------------------------------------

    @Test
    fun source_localFacts_fromRecord_neverClaimsAPin_orASettlement() = run {
        assertNull(source.localFacts(CODE, "buyer"))
        store.put(record(winner = "buyer"))
        val f = source.localFacts(CODE, "buyer")!!
        assertEquals(ESCROW, f.escrowAddress)
        assertEquals(OWN, f.ownPayoutAddress)
        assertEquals("12345", f.deviceFiatCents)
        assertEquals("buyer", f.firstRecordedWinner)
        assertFalse(f.payoutPinned)
        assertNull(f.settlement)
        // The record is the buyer's: the seller's view of this trade holds no escrow here.
        assertNull(source.localFacts(CODE, "seller"))
    }

    @Test
    fun source_hasNoSettlementSession() = run {
        store.put(record())
        assertNull(source.pendingSettlement(CODE, EscrowOutcome.RELEASE))
        try {
            source.handOff(CODE, EscrowOutcome.RELEASE, SignTxResult.Signed("ab", "tx"))
            fail("handOff must refuse")
        } catch (_: UnsupportedOperationException) {
        }
    }

    @Test
    fun source_recordsGoThroughTheStore() = run {
        store.put(record())
        source.recordPaid(CODE, "12345")
        source.recordRulingWinner(CODE, "buyer")
        val r = store.read(CODE)!!
        assertTrue(r.paidSeen)
        assertEquals("buyer", r.rulingWinner)
    }

    // ----- UnavailableLiveChatCodec -------------------------------------------------------------

    @Test
    fun chatCodec_opensNothing_andRefusesToSeal() = run {
        val env = ChatEnvelopeDto(id = "e1", senderRole = "seller", envelope = JsonPrimitive("x"), at = "2026-12-01T00:00:00.000Z")
        assertNull(UnavailableLiveChatCodec.open("chat1", env))
        try {
            UnavailableLiveChatCodec.seal("chat1", "hi")
            fail("seal must refuse")
        } catch (e: LiveChatUnavailableException) {
            assertEquals("chat-unavailable", e.reason)
        }
    }

    // ----- LiveTradeGraph -----------------------------------------------------------------------

    private class FakeEvents : LiveTradeEventSource {
        override val state = MutableStateFlow<X2fStreamState>(X2fStreamState.Connected)
        override val signals = MutableSharedFlow<X2fStreamSignal>(extraBufferCapacity = 16)
        override val resync = MutableStateFlow<X2fStreamSignal.Resync?>(null)
    }

    private val requests = Collections.synchronizedList(mutableListOf<Pair<HttpMethod, String>>())

    private fun api(): X2fApiEndpoints {
        val engine = MockEngine { req ->
            val path = req.url.encodedPath
            requests += req.method to (path + (req.url.parameters["cursor"]?.let { "?cursor=$it" } ?: ""))
            val json = Headers.build { append(HttpHeaders.ContentType, "application/json") }
            when {
                path == "/v1/trades/$CODE" -> respond(tradeView(), HttpStatusCode.OK, json)
                path == "/v1/trades/$CODE/chat" -> respond("""{"chat":"chat1","role":"buyer"}""", HttpStatusCode.OK, json)
                path == "/v1/chats/chat1/envelopes" && req.method == HttpMethod.Get ->
                    respond("""{"envelopes":[{"id":"e1","senderRole":"seller","envelope":{"v":2},"at":"2026-12-01T00:00:00.000Z"}],"more":false}""", HttpStatusCode.OK, json)
                path == "/v1/trades" && req.url.parameters["cursor"] == null -> respond("""{"trades":[${row(CODE)}],"next":"c2"}""", HttpStatusCode.OK, json)
                path == "/v1/trades" -> respond("""{"trades":[${row(OTHER)}],"next":null}""", HttpStatusCode.OK, json)
                else -> respond("""{"error":"not-found"}""", HttpStatusCode.NotFound, json)
            }
        }
        return X2fApiEndpoints(trader = X2fSite(baseUrlProvider = { "https://x2f.example" }), engine = engine)
    }

    private val pins = PayoutPinStore(PayoutPinStoreTest.FakePinVault(), Dispatchers.Unconfined) { 1L }
    private var streamStarts = 0

    private fun graph(config: LiveTradeConfig = CONFIG) = LiveTradeGraph(
        api = api(),
        events = FakeEvents(),
        escrow = source,
        chatCodec = UnavailableLiveChatCodec,
        config = config,
        payoutPins = pins,
        walletFactory = { selectEscrowWalletEngine(WalletEngineMode.NATIVE_MONERO_JNI) },
        startStream = { streamStarts++ },
        roomScope = scope,
    )

    private fun await(vm: LiveTradeViewModel, what: String, ok: () -> Boolean) = runBlocking {
        try {
            withTimeout(5_000) { while (!ok()) delay(10) }
        } catch (e: Exception) {
            throw AssertionError("timed out waiting for $what; state=${vm.state.value}", e)
        }
    }

    @Test
    fun factory_buildsARoomOnTheRealDeps_andStartsTheStream() {
        val g = graph()
        val vm = g.factory(CODE).create(LiveTradeViewModel::class.java)
        assertEquals(1, streamStarts)
        assertEquals(WalletEngineMode.NATIVE_MONERO_JNI, g.wallet.mode)
        await(vm, "trade and chat") { vm.state.value.trade != null && vm.state.value.messages.isNotEmpty() }
        val s = vm.state.value
        assertEquals(CODE, s.trade!!.code)
        // The chat line could not be opened on this device, and is shown as such.
        assertNull(s.messages.single().text)
        // No escrow record on this device: nothing can be paid or signed (fail closed).
        assertEquals("no-local-escrow", s.markPaidBlock)
        assertEquals(ReleaseGate.Blocked("no-local-escrow"), s.releaseGate)
    }

    @Test
    fun room_sendChat_isRefused_andPostsNothing() {
        val vm = graph().newRoom(CODE)
        await(vm, "chat id") { vm.state.value.chatId != null }
        assertEquals(LiveActionResult.Refused("chat-unavailable"), runBlocking { vm.sendChat("hello") })
        assertTrue(requests.none { it.first == HttpMethod.Post && it.second.endsWith("/envelopes") })
    }

    @Test
    fun room_withALocalRecord_promptsForPayoutFromTheSharedPinStore() {
        run { store.put(record()) }
        val g = graph()
        val vm = g.newRoom(CODE)
        await(vm, "payout prompt") { vm.state.value.promptPayoutConfirmation }
        assertEquals(PayoutPinStore.glance(OWN), vm.state.value.payoutToConfirmGlance)
        assertEquals(LiveActionResult.Done, runBlocking { vm.confirmPayout(vm.state.value.payoutPromptToken!!) })
        // The pin went to the graph's one store, so every other room sees it.
        assertSame(pins, g.payoutPins)
        assertTrue(runBlocking { pins.isPinned(OWN) })
        await(vm, "prompt gone") { !vm.state.value.promptPayoutConfirmation }
        // Still no signed terms on this device: release stays blocked.
        assertEquals(ReleaseGate.Blocked("no-settlement-facts"), vm.state.value.releaseGate)
    }

    @Test
    fun factory_refusesDemoCodesAndOtherViewModels() {
        val g = graph()
        try {
            g.newRoom("X2F-1001-NW")
            fail("demo code")
        } catch (_: IllegalArgumentException) {
        }
        try {
            g.factory(CODE).create(DummyVm::class.java)
            fail("other ViewModel")
        } catch (_: IllegalArgumentException) {
        }
        assertEquals(0, streamStarts)
    }

    class DummyVm : androidx.lifecycle.ViewModel()

    @Test
    fun listTrades_followsTheCursor() = run {
        val trades = graph().listTrades()
        assertEquals(listOf(CODE, OTHER), trades.map { it.code })
        assertEquals(listOf("/v1/trades", "/v1/trades?cursor=c2"), requests.map { it.second })
    }

    @Test
    fun liveTradeCode_andConfig() {
        assertTrue(isLiveTradeCode(CODE))
        assertTrue(isLiveTradeCode("abcdefghjkmnpqrs"))
        assertFalse(isLiveTradeCode("X2F-1001-NW"))
        assertTrue(CONFIG.complete)
        assertFalse(CONFIG.copy(modSigningPublicHex = "").complete)
        assertFalse(CONFIG.copy(modSigningPublicHex = MOD.uppercase()).complete)
        assertFalse(CONFIG.copy(feeWallets = FeeWallets("", "p")).complete)
        assertFalse(CONFIG.toString().contains(MOD))
    }

    private companion object {
        const val CODE = "ABCD-EFGH-JKMN-PQRS"
        const val OTHER = "WXYZ-2345-6789-ABCD"
        const val ESCROW = "escrowAddressPlaceholder"
        const val OWN = "4AdUndBuyerPayoutPlaceholderAddressk3Fzq9Xs"
        const val MOD = "755ae026a531b7a8f62745fd306c0cc4f0505339cc1690578e1e27ca4cf11517"
        val CONFIG = LiveTradeConfig(MOD, FeeWallets("feeWalletPlaceholder", "payrollWalletPlaceholder"))

        fun row(code: String) =
            """{"code":"$code","role":"buyer","state":"secured","amountAtomic":"1000","fiatCents":"12345","currency":"CAD","counterparty":{"displayName":"Sam"},"takenAt":"2026-12-01T00:00:00.000Z"}"""

        fun tradeView() = """{"code":"$CODE","role":"buyer","poster":"seller","state":"secured",
            "counterparty":{"tradeTag":"sam","displayName":"Sam"},"methodId":"interac","amountAtomic":"1000",
            "fiatCents":"12345","lockedRate":{"currency":"CAD","centsPerXmr":"20000"},"maxFiatCents":"12345",
            "receivedAtomic":"1000","takenAt":"2026-12-01T00:00:00.000Z","serverNow":"2026-12-01T00:00:00.000Z"}"""
    }
}
