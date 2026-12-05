package com.x2f.demo

import com.x2f.demo.core.escrow.ConfirmedDealRecord
import com.x2f.demo.core.escrow.ConfirmedTradeRecord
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
import com.x2f.demo.core.state.EscrowRunAction
import com.x2f.demo.core.state.EscrowRunPhase
import com.x2f.demo.core.state.EscrowRunRefused
import com.x2f.demo.core.state.EscrowRunStatus
import com.x2f.demo.core.state.FailedEscrowRuns
import com.x2f.demo.core.state.FeeWallets
import com.x2f.demo.core.state.LiveActionResult
import com.x2f.demo.core.state.LiveChatUnavailableException
import com.x2f.demo.core.state.LiveTradeConfig
import com.x2f.demo.core.state.LiveTradeEventSource
import com.x2f.demo.core.state.LiveTradeGraph
import com.x2f.demo.core.network.AccountMeDto
import com.x2f.demo.core.state.LiveAccount
import com.x2f.demo.core.state.LiveSessionKey
import com.x2f.demo.core.state.LiveRoomKind
import com.x2f.demo.core.state.LiveAuthPhase
import com.x2f.demo.core.state.LiveRoomOpen
import kotlinx.serialization.json.Json
import com.x2f.demo.core.state.MemberActs
import com.x2f.demo.core.state.MemberHeld
import com.x2f.demo.core.state.MemberRoomScreen
import com.x2f.demo.core.state.LiveTradeViewModel
import com.x2f.demo.core.state.ReleaseGate
import com.x2f.demo.core.state.UnavailableLiveChatCodec
import com.x2f.demo.core.state.isLiveTradeCode
import com.x2f.demo.core.state.RulingCheck
import com.x2f.demo.core.state.TradeRoomPane
import com.x2f.demo.core.state.hasTraderSession
import com.x2f.demo.core.state.liveSecureRoute
import com.x2f.demo.core.state.liveTradeRows
import com.x2f.demo.core.state.tradeRoomPaneOf
import com.x2f.demo.core.network.X2fCookieJar
import com.x2f.demo.core.security.SENSITIVE_ROUTES
import com.x2f.demo.model.DemoRoute
import io.ktor.http.Cookie
import io.ktor.http.Url
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import io.ktor.client.engine.mock.MockEngine
import io.ktor.client.engine.mock.respond
import io.ktor.http.Headers
import io.ktor.http.HttpHeaders
import io.ktor.http.HttpMethod
import io.ktor.http.HttpStatusCode
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.test.resetMain
import kotlinx.coroutines.test.setMain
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
import org.junit.Assert.assertNotNull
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
        /** Entries present but undecryptable (a regenerated Keystore key): read gives null, contains true. */
        val lost = HashSet<String>()
        override fun read(key: String): String? = if (failReads) throw IllegalStateException("keystore busy") else if (key in lost) null else map[key]
        override fun contains(key: String): Boolean = if (failReads) throw IllegalStateException("keystore busy") else map.containsKey(key)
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
    fun tearDown() {
        scope.cancel()
        Dispatchers.resetMain()
    }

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

    /** Every way an entry can exist under [key] and still not read back: each is set, then [check] runs. */
    private fun forEachUnreadableEntry(key: String, wellFormed: String, foreign: String, check: (String) -> Unit) {
        val cases = mapOf(
            "undecryptable" to wellFormed,
            "not json" to "not json",
            "too deep" to "[".repeat(200) + "]".repeat(200),
            // `v` is a default, so not encoded: a stored v other than 1 is another version.
            "another version" to "{\"v\":2," + wellFormed.removePrefix("{"),
            "another trade's" to foreign,
            "malformed" to wellFormed.replace("\"role\":\"buyer\"", "\"role\":\"mod\""),
        )
        for ((what, text) in cases) {
            vault.map.clear()
            vault.lost.clear()
            vault.map[key] = text
            if (what == "undecryptable") vault.lost += key
            check(what)
            assertEquals("$what: the entry is never overwritten", text, vault.map[key])
            assertEquals(setOf(key), vault.map.keys)
        }
    }

    @Test
    fun store_putIfAbsent_anEntryThatDoesNotReadBack_isBadRecord_neverOverwritten() {
        val key = LocalEscrowStore.KEY_PREFIX + CODE
        run { store.put(record()) }
        val wellFormed = vault.map.getValue(key)
        run { store.put(record().copy(code = OTHER)) }
        val foreign = vault.map.getValue(LocalEscrowStore.KEY_PREFIX + OTHER)
        assertTrue(wellFormed.startsWith("{") && !wellFormed.contains("\"v\"") && wellFormed.contains("\"role\":\"buyer\""))
        forEachUnreadableEntry(key, wellFormed, foreign) { what ->
            try {
                run { store.putIfAbsent(record(cents = "777")) }
                fail("$what: expected bad-record")
            } catch (e: LocalEscrowException) {
                assertEquals(what, LocalEscrowException.BAD_RECORD, e.code)
            }
            // Readers still see none (the room fails closed on none).
            assertNull(what, run { store.read(CODE) })
        }
        // Absent: written; present and readable: returned unchanged.
        vault.map.clear()
        vault.lost.clear()
        assertNull(run { store.putIfAbsent(record()) })
        assertEquals(record(), run { store.putIfAbsent(record(cents = "777")) })
    }

    @Test
    fun store_updates_onAnEntryThatDoesNotReadBack_areBadRecord_neverWritten() {
        val key = LocalEscrowStore.KEY_PREFIX + CODE
        run { store.put(record()) }
        val wellFormed = vault.map.getValue(key)
        run { store.put(record().copy(code = OTHER)) }
        val foreign = vault.map.getValue(LocalEscrowStore.KEY_PREFIX + OTHER)
        forEachUnreadableEntry(key, wellFormed, foreign) { what ->
            for (op in listOf<suspend () -> Unit>({ store.recordPaid(CODE, "12345") }, { store.recordRulingWinner(CODE, "seller") })) {
                try {
                    run(op)
                    fail("$what: expected bad-record")
                } catch (e: LocalEscrowException) {
                    assertEquals(what, LocalEscrowException.BAD_RECORD, e.code)
                }
            }
        }
        // No entry at all is still NO_RECORD.
        vault.map.clear()
        vault.lost.clear()
        assertRefused(LocalEscrowException.NO_RECORD) { store.recordPaid(CODE, "12345") }
    }

    private fun confirmed(code: String = CODE, take: String = "1000000000000") = ConfirmedTradeRecord(
        code = code,
        role = "buyer",
        ownAddress = OWN,
        deal = ConfirmedDealRecord(poster = "seller", takeAmountAtomic = take, currency = "EUR", centsPerXmr = "15000", maxFiatCents = "20000"),
    )

    @Test
    fun store_putConfirmed_anEntryThatDoesNotReadBack_isBadRecord_neverOverwritten() {
        val key = LocalEscrowStore.confirmedKeyOf(CODE)
        run { store.putConfirmed(confirmed()) }
        val wellFormed = vault.map.getValue(key)
        run { store.putConfirmed(confirmed(code = OTHER)) }
        val foreign = vault.map.getValue(LocalEscrowStore.confirmedKeyOf(OTHER))
        forEachUnreadableEntry(key, wellFormed, foreign) { what ->
            try {
                run { store.putConfirmed(confirmed(take = "2000000000000")) }
                fail("$what: expected bad-record")
            } catch (e: LocalEscrowException) {
                assertEquals(what, LocalEscrowException.BAD_RECORD, e.code)
            }
            assertNull(what, run { store.readConfirmed(CODE) })
        }
        vault.map.clear()
        vault.lost.clear()
        run { store.putConfirmed(confirmed()) }
        run { store.putConfirmed(confirmed()) }
        assertRefused(LocalEscrowException.CONFIRMED_DIFFERS) { store.putConfirmed(confirmed(take = "2000000000000")) }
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

    @Volatile private var tradeJson = tradeView()
    @Volatile private var rulingJson: String? = null

    private val requests = Collections.synchronizedList(mutableListOf<Pair<HttpMethod, String>>())

    private fun api(): X2fApiEndpoints {
        val engine = MockEngine { req ->
            val path = req.url.encodedPath
            requests += req.method to (path + (req.url.parameters["cursor"]?.let { "?cursor=$it" } ?: ""))
            val json = Headers.build { append(HttpHeaders.ContentType, "application/json") }
            when {
                path == "/v1/trades/$CODE" -> respond(tradeJson, HttpStatusCode.OK, json)
                path == "/v1/trades/$OTHER" -> respond(tradeJson.replace(CODE, OTHER), HttpStatusCode.OK, json)
                path == "/v1/team/me" ->
                    respond("""{"name":"Sam","groups":[{"id":"trades","boxes":[{"id":"trades-escrow-keys","ready":true},{"id":"trades-release","ready":true}]}]}""", HttpStatusCode.OK, json)
                path == "/v1/trades/$CODE/ruling-statement" ->
                    rulingJson?.let { respond(it, HttpStatusCode.OK, json) } ?: respond("", HttpStatusCode.NoContent)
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

    private val fakeEvents = FakeEvents()

    private fun graph(config: LiveTradeConfig = CONFIG) = LiveTradeGraph(
        api = api(),
        events = fakeEvents,
        escrow = source,
        chatCodec = UnavailableLiveChatCodec,
        config = config,
        payoutPins = pins,
        walletFactory = { selectEscrowWalletEngine(WalletEngineMode.NATIVE_MONERO_JNI) },
        startStream = { streamStarts++ },
        newRoomScope = { CoroutineScope(SupervisorJob(scope.coroutineContext[Job]) + Dispatchers.Unconfined) },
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
        // The factory's room runs on its own viewModelScope (Dispatchers.Main).
        Dispatchers.setMain(Dispatchers.Unconfined)
        val g = graph()
        val vm = g.factory(CODE).create(LiveTradeViewModel::class.java)
        assertEquals(1, streamStarts)
        assertEquals(WalletEngineMode.NATIVE_MONERO_JNI, g.wallet.mode)
        await(vm, "trade and chat") { vm.state.value.trade != null && vm.state.value.chatProblem == UnavailableLiveChatCodec.REASON }
        val s = vm.state.value
        assertEquals(CODE, s.trade!!.code)
        // No chat session on this device: the chat is not read at all (web engine.ts syncLocked), so no
        // line is taken past while it could not be opened.
        assertTrue(s.messages.isEmpty())
        assertTrue(requests.none { it.second == "/v1/chats/chat1/envelopes" })
        // No escrow record on this device: nothing can be paid or signed (fail closed).
        assertEquals("no-local-escrow", s.markPaidBlock)
        assertEquals(ReleaseGate.Blocked("no-local-escrow"), s.releaseGate)
    }

    @Test
    fun room_sendChat_isRefused_andPostsNothing() {
        val vm = graph().roomFor(CODE)
        await(vm, "chat id") { vm.state.value.chatId != null }
        assertEquals(LiveActionResult.Refused("chat-unavailable"), runBlocking { vm.sendChat("hello") })
        assertTrue(requests.none { it.first == HttpMethod.Post && it.second.endsWith("/envelopes") })
    }

    @Test
    fun room_withALocalRecord_promptsForPayoutFromTheSharedPinStore() {
        run { store.put(record()) }
        val g = graph()
        val vm = g.roomFor(CODE)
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
    fun openRoom_withoutAFullOwnerSession_neverReachesTheOwnersRoomOrTheEscrow() {
        run { store.put(record()) } // this device's record for the trade: the owner's room would open its escrow
        for (phase in NO_SESSION_PHASES + LiveAuthPhase.Unknown) {
            synchronized(requests) { requests.clear() }
            streamStarts = 0
            var wallets = 0
            var scopes = 0
            val g = LiveTradeGraph(
                api = api(), events = fakeEvents, escrow = source, chatCodec = UnavailableLiveChatCodec, config = CONFIG, payoutPins = pins,
                walletFactory = { wallets++; selectEscrowWalletEngine(WalletEngineMode.NATIVE_MONERO_JNI) },
                startStream = { streamStarts++ },
                newRoomScope = { scopes++; CoroutineScope(SupervisorJob(scope.coroutineContext[Job]) + Dispatchers.Unconfined) },
            )
            val open = g.openRoom(CODE, phase)
            assertEquals("$phase", if (phase == LiveAuthPhase.Unknown) LiveRoomOpen.Wait else LiveRoomOpen.None, open)
            runBlocking { delay(50) }
            assertEquals("$phase: no request", emptyList<Pair<HttpMethod, String>>(), synchronized(requests) { requests.toList() })
            assertEquals("$phase: no wallet", 0, wallets)
            assertEquals("$phase: no room scope (no room, no stored-record retry)", 0, scopes)
            assertEquals("$phase: no stream", 0, streamStarts)
            g.close()
        }
        // The two full sessions: an owner's gets the owner's room, a member's the member room only (and,
        // being sticky, the member room even for the owner's phase after it: roomKind).
        val g = graph()
        assertTrue(g.openRoom(CODE, LiveAuthPhase.SignedIn(AccountMeDto(tradeTag = "acct"))) is LiveRoomOpen.Owner)
        val member = g.openRoom(CODE, LiveAuthPhase.SignedIn(AccountMeDto(tradeTag = "acct", member = Json.parseToJsonElement("""{"name":"Sam"}"""))))
        assertTrue(member is LiveRoomOpen.Member)
        assertTrue(g.openRoom(CODE, LiveAuthPhase.SignedIn(AccountMeDto(tradeTag = "acct"))) is LiveRoomOpen.Member)
        g.close()
    }

    @Test
    fun memberRoomFor_checksThisDevicesStoreForTheTrade_withoutRunningTheEscrow() {
        run { store.put(record()) } // this device holds CODE's record, not OTHER's
        var wallets = 0
        val g = LiveTradeGraph(
            api = api(), events = fakeEvents, escrow = source, chatCodec = UnavailableLiveChatCodec, config = CONFIG, payoutPins = pins,
            walletFactory = { wallets++; selectEscrowWalletEngine(WalletEngineMode.NATIVE_MONERO_JNI) },
            startStream = { streamStarts++ },
            newRoomScope = { CoroutineScope(SupervisorJob(scope.coroutineContext[Job]) + Dispatchers.Unconfined) },
            confirmedStore = store,
        )
        val m = g.memberRoomFor(CODE)
        runBlocking { withTimeout(5_000) { while (m.state.value.held == MemberHeld.CHECKING) delay(10) } }
        assertEquals(MemberHeld.YES, m.state.value.held)
        val other = g.memberRoomFor(OTHER)
        runBlocking { withTimeout(5_000) { while (other.state.value.held == MemberHeld.CHECKING) delay(10) } }
        assertEquals(MemberHeld.NO, other.state.value.held)
        runBlocking { delay(50) }
        assertEquals(0, wallets)
        assertEquals(setOf("/v1/trades/$CODE", "/v1/trades/$OTHER", "/v1/team/me"), synchronized(requests) { requests.map { it.second }.toSet() })
        // A graph without a store: the room says no.
        val bare = graph().memberRoomFor(CODE)
        runBlocking { withTimeout(5_000) { while (bare.state.value.held == MemberHeld.CHECKING) delay(10) } }
        assertEquals(MemberHeld.NO, bare.state.value.held)
        g.close()
    }

    @Test
    fun memberRoomFor_readsTheTradeAndTheBoxesOnly_andNeverTheEscrow() {
        run { store.put(record()) } // even with this device's record for the trade, the member room never looks
        var wallets = 0
        val g = LiveTradeGraph(
            api = api(), events = fakeEvents, escrow = source, chatCodec = UnavailableLiveChatCodec, config = CONFIG, payoutPins = pins,
            walletFactory = { wallets++; selectEscrowWalletEngine(WalletEngineMode.NATIVE_MONERO_JNI) },
            startStream = { streamStarts++ },
            newRoomScope = { CoroutineScope(SupervisorJob(scope.coroutineContext[Job]) + Dispatchers.Unconfined) },
        )
        val m = g.memberRoomFor("abcd-efgh-jkmn-pqrs")
        assertSame(m, g.memberRoomFor(CODE))
        assertEquals(CODE, m.tradeCode)
        runBlocking { withTimeout(5_000) { while (m.state.value.boxes == null || m.screen !is MemberRoomScreen.Ready) delay(10) } }
        assertEquals(1, streamStarts)
        assertEquals(MemberActs(release = true, keys = true), m.state.value.acts)
        assertEquals(setOf("/v1/trades/$CODE", "/v1/team/me"), synchronized(requests) { requests.map { it.second }.toSet() })
        assertEquals(0, wallets)
        // Another trade: a new member room; the first stops following the stream.
        val other = g.memberRoomFor(OTHER)
        assertTrue(other !== m)
        val before = synchronized(requests) { requests.count { it.second == "/v1/trades/$CODE" } }
        fakeEvents.resync.value = X2fStreamSignal.Resync(reconnect = true, connection = 77)
        runBlocking { delay(100) }
        assertEquals(before, synchronized(requests) { requests.count { it.second == "/v1/trades/$CODE" } })
        // The owner's room and the member's never run together: on this member's session the owner's is refused;
        // after a session change (not a member's) it opens, and a member room opened then stops it.
        try {
            g.roomFor(CODE)
            fail("a member's session")
        } catch (_: com.x2f.demo.core.state.OwnerRoomRefused) {
        }
        g.bindSession(LiveSessionKey(true, "https://x2f.example", true, LiveAccount.Known("acct")))
        assertTrue(g.bindSession(LiveSessionKey(true, "https://x2f.example", true, LiveAccount.Known("owner"))))
        val owner = g.roomFor(CODE)
        val otherReads = synchronized(requests) { requests.count { it.second == "/v1/trades/$OTHER" } }
        fakeEvents.resync.value = X2fStreamSignal.Resync(reconnect = true, connection = 78)
        runBlocking { delay(100) }
        assertEquals(otherReads, synchronized(requests) { requests.count { it.second == "/v1/trades/$OTHER" } })
        val back = g.memberRoomFor(CODE)
        assertTrue(back !== m)
        await(owner, "owner room loaded") { owner.state.value.trade != null }
        val ownerReads = synchronized(requests) { requests.count { it.second == "/v1/trades/$CODE" } }
        runBlocking { withTimeout(5_000) { while (back.screen !is MemberRoomScreen.Ready) delay(10) } }
        val afterBack = synchronized(requests) { requests.count { it.second == "/v1/trades/$CODE" } }
        fakeEvents.resync.value = X2fStreamSignal.Resync(reconnect = true, connection = 79)
        runBlocking { delay(100) }
        // Only the member room read again: the owner's stopped when the member's opened.
        assertEquals(afterBack + 1, synchronized(requests) { requests.count { it.second == "/v1/trades/$CODE" } })
        assertTrue(ownerReads <= afterBack)
        g.close()
        try {
            g.memberRoomFor(CODE)
            fail("closed graph")
        } catch (_: IllegalStateException) {
        }
        try {
            graph().memberRoomFor("X2F-1001-NW")
            fail("demo code")
        } catch (_: IllegalArgumentException) {
        }
    }

    @Test
    fun roomFor_refusesTheOwnersRoomOnAMembersSession_evenAskedDirectly() {
        run { store.put(record()) } // this device's record for the trade: the owner's room would open its escrow
        val member = LiveAuthPhase.SignedIn(AccountMeDto(tradeTag = "acct", member = Json.parseToJsonElement("""{"name":"Sam"}""")))
        val key = LiveSessionKey(true, "https://x2f.example", true, LiveAccount.Known("acct"))
        for (how in listOf("roomKind", "memberRoomFor")) {
            synchronized(requests) { requests.clear() }
            var wallets = 0
            val g = LiveTradeGraph(
                api = api(), events = fakeEvents, escrow = source, chatCodec = UnavailableLiveChatCodec, config = CONFIG, payoutPins = pins,
                walletFactory = { wallets++; selectEscrowWalletEngine(WalletEngineMode.NATIVE_MONERO_JNI) },
                startStream = { streamStarts++ },
                newRoomScope = { CoroutineScope(SupervisorJob(scope.coroutineContext[Job]) + Dispatchers.Unconfined) },
                confirmedStore = store,
            )
            assertFalse(g.bindSession(key))
            if (how == "roomKind") assertEquals(LiveRoomKind.MEMBER, g.roomKind(member)) else g.memberRoomFor(CODE)
            // Past roomKind/openRoom: roomFor and the ViewModel factory both refuse, for any code.
            for (c in listOf(CODE, OTHER)) {
                try {
                    g.roomFor(c)
                    fail("$how: owner's room for $c on a member's session")
                } catch (_: com.x2f.demo.core.state.OwnerRoomRefused) {
                }
            }
            try {
                g.factory(CODE).create(LiveTradeViewModel::class.java)
                fail("$how: the factory's owner room on a member's session")
            } catch (_: com.x2f.demo.core.state.OwnerRoomRefused) {
            }
            // openRoom never meets the refusal: the member room.
            assertTrue(g.openRoom(CODE, LiveAuthPhase.SignedIn(AccountMeDto(tradeTag = "acct"))) is LiveRoomOpen.Member)
            runBlocking { delay(50) }
            assertEquals("$how: no wallet", 0, wallets)
            assertTrue("$how: no escrow call", synchronized(requests) { requests.none { it.second.contains("/chat") || it.second.contains("/ruling") } })
            // A new session that is not a member's: the owner's room opens again.
            assertTrue(g.bindSession(key.copy(account = LiveAccount.Known("owner"))))
            assertTrue(g.openRoom(CODE, LiveAuthPhase.SignedIn(AccountMeDto(tradeTag = "owner"))) is LiveRoomOpen.Owner)
            g.close()
        }
    }

    @Test
    fun roomKind_keepsAMembersSessionAMembersUntilTheSessionChanges() {
        val g = graph()
        val member = LiveAuthPhase.SignedIn(AccountMeDto(tradeTag = "acct", member = kotlinx.serialization.json.Json.parseToJsonElement("""{"name":"Sam"}""")))
        val key = LiveSessionKey(true, "https://x2f.example", true, LiveAccount.Known("acct"))
        assertFalse(g.bindSession(key))
        assertEquals(LiveRoomKind.WAIT, g.roomKind(LiveAuthPhase.Unknown))
        // Before a member is seen: no room without a full session, the owner's only for a full non-member one.
        for (phase in NO_SESSION_PHASES) assertEquals("$phase", LiveRoomKind.NONE, g.roomKind(phase))
        assertEquals(LiveRoomKind.OWNER, g.roomKind(LiveAuthPhase.SignedIn(AccountMeDto(tradeTag = "acct"))))
        assertEquals(LiveRoomKind.MEMBER, g.roomKind(member))
        // On the way out (or a re-read): never the owner's room for this session.
        assertEquals(LiveRoomKind.MEMBER, g.roomKind(LiveAuthPhase.LoggedOut))
        assertEquals(LiveRoomKind.MEMBER, g.roomKind(LiveAuthPhase.Unknown))
        assertEquals(LiveRoomKind.MEMBER, g.roomKind(LiveAuthPhase.SignedIn(AccountMeDto(tradeTag = "acct"))))
        // The same session bound again keeps it; a new one clears it.
        assertFalse(g.bindSession(key))
        assertEquals(LiveRoomKind.MEMBER, g.roomKind(LiveAuthPhase.LoggedOut))
        // The sticky flag wins over every phase, and openRoom follows it: the member room, never the owner's.
        for (phase in NO_SESSION_PHASES) assertEquals("$phase", LiveRoomKind.MEMBER, g.roomKind(phase))
        assertTrue(g.openRoom(CODE, LiveAuthPhase.LoggedOut) is LiveRoomOpen.Member)
        assertTrue(g.openRoom(CODE, LiveAuthPhase.SignedIn(AccountMeDto(tradeTag = "acct"))) is LiveRoomOpen.Member)
        assertTrue(g.openRoom(CODE, LiveAuthPhase.Unknown) is LiveRoomOpen.Member)
        assertTrue(g.bindSession(key.copy(signedIn = false, account = LiveAccount.NotSignedIn)))
        assertEquals(LiveRoomKind.NONE, g.roomKind(LiveAuthPhase.LoggedOut))
        assertEquals(LiveRoomOpen.None, g.openRoom(CODE, LiveAuthPhase.LoggedOut))
        // A member room opened marks the session too.
        g.memberRoomFor(CODE)
        assertEquals(LiveRoomKind.MEMBER, g.roomKind(LiveAuthPhase.LoggedOut))
        g.close()
    }

    @Test
    fun factory_refusesDemoCodesAndOtherViewModels() {
        val g = graph()
        try {
            g.roomFor("X2F-1001-NW")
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

    // ----- review follow-ups ----------------------------------------------------------------------

    @Test
    fun recordPaid_isTheBuyersOnly() = run {
        store.put(record(role = "seller"))
        assertRefused(LocalEscrowException.NOT_BUYER) { store.recordPaid(CODE, "12345") }
        assertFalse(store.read(CODE)!!.paidSeen)
    }

    @Test
    fun tradeRoomPane_neverFallsBackToTheDemoRoomInLiveMode() {
        assertEquals(TradeRoomPane.Demo, tradeRoomPaneOf(false, null, CONFIG))
        assertEquals(TradeRoomPane.Demo, tradeRoomPaneOf(false, CODE, CONFIG))
        // Live mode, nothing picked yet (a two-pane layout before any tap) or a code that is not real.
        assertEquals(TradeRoomPane.PickATrade, tradeRoomPaneOf(true, null, CONFIG))
        assertEquals(TradeRoomPane.PickATrade, tradeRoomPaneOf(true, "X2F-1001-NW", CONFIG))
        assertEquals(TradeRoomPane.UnconfiguredBuild, tradeRoomPaneOf(true, CODE, CONFIG.copy(modSigningPublicHex = "")))
        assertEquals(TradeRoomPane.Live(CODE), tradeRoomPaneOf(true, CODE, CONFIG))
    }

    @Test
    fun liveRows_dropFakeCodesAndDuplicates() {
        val json = kotlinx.serialization.json.Json { ignoreUnknownKeys = true }
        val rows = listOf(CODE, "X2F-1001-NW", OTHER, "abcd-efgh-jkmn-pqrs", CODE)
            .map { json.decodeFromString(com.x2f.demo.core.network.TradeListItemDto.serializer(), row(it)) }
        assertEquals(listOf(CODE, OTHER), liveTradeRows(rows).map { it.code })
    }

    @Test
    fun liveMode_securesTheTradesList() {
        assertEquals(DemoRoute.TRADE_ROOM, liveSecureRoute(DemoRoute.MY_TRADES, liveMode = true))
        assertEquals(DemoRoute.MY_TRADES, liveSecureRoute(DemoRoute.MY_TRADES, liveMode = false))
        assertEquals(DemoRoute.BROWSE, liveSecureRoute(DemoRoute.BROWSE, liveMode = true))
        assertTrue(liveSecureRoute(DemoRoute.MY_TRADES, true) in SENSITIVE_ROUTES)
    }

    private fun disputedRoom(config: LiveTradeConfig): LiveTradeViewModel {
        val v = vectors.getValue("rulingStatement").jsonObject
        run { store.put(record().copy(escrowAddress = v.getValue("statement").jsonObject.getValue("escrowAddress").jsonPrimitive.content)) }
        tradeJson = tradeView(state = "disputed")
        rulingJson = """{"statement":${v.getValue("statement")},"sig":${v.getValue("signature")}}"""
        return graph(config).roomFor(CODE)
    }

    @Test
    fun unconfiguredBuild_refusesAGenuineRuling_throughTheRoom() {
        val vm = disputedRoom(CONFIG.copy(modSigningPublicHex = ""))
        await(vm, "ruling refused") { vm.state.value.ruling != RulingCheck.None }
        assertEquals(RulingCheck.Refused("bad-signature"), vm.state.value.ruling)
        assertNull(run { store.read(CODE) }!!.rulingWinner)
    }

    @Test
    fun configuredBuild_verifiesTheSameRuling_andRecordsTheWinner() {
        val vm = disputedRoom(CONFIG)
        await(vm, "ruling verified") { vm.state.value.ruling is RulingCheck.Verified }
        assertEquals("buyer", run { store.read(CODE) }!!.rulingWinner)
    }

    @Test
    fun roomFor_keepsOneRoom_andStopsThePreviousOneOnSwitch() {
        val g = graph()
        val a = g.roomFor(CODE)
        assertSame(a, g.roomFor("abcd-efgh-jkmn-pqrs"))
        await(a, "loaded") { a.state.value.trade != null }
        val b = g.roomFor(OTHER)
        assertTrue(a !== b)
        val before = synchronized(requests) { requests.count { it.second == "/v1/trades/$CODE" } }
        // A resync reloads only a running room: the first one stopped collecting.
        fakeEvents.resync.value = X2fStreamSignal.Resync(reconnect = true, connection = 99)
        runBlocking { delay(100) }
        assertEquals(before, synchronized(requests) { requests.count { it.second == "/v1/trades/$CODE" } })
        g.close()
        try {
            g.roomFor(CODE)
            fail("closed graph")
        } catch (_: IllegalStateException) {
        }
    }

    @Test
    fun create_runsTheEscrowPartyOnlyWithTheBuildsNodeProxyAndNetwork() {
        // web workerConfig: without VITE_NODE_PROXY_URL / VITE_MONERO_NETWORK the escrow runtime never starts.
        val party = object : com.x2f.demo.core.escrow.SignalsVault {
            val values = mutableMapOf<String, String>()
            override fun read(key: String): String? = values[key]
            override fun contains(key: String): Boolean = values.containsKey(key)
            override fun write(key: String, value: String) {
                values[key] = value
            }
        }
        val relay = CONFIG.copy(relayUrl = "wss://relay.x2f.example")
        val daemon = com.x2f.demo.core.escrow.EscrowDaemonConfig.parse("https://node.x2f.example", "mainnet")
        for ((config, runs) in listOf(relay to false, relay.copy(daemon = daemon) to true, CONFIG.copy(daemon = daemon) to false)) {
            val g = LiveTradeGraph.create(
                pinVault = PayoutPinStoreTest.FakePinVault(),
                escrowVault = vault,
                api = api(),
                cookies = X2fCookieJar(),
                baseUrlProvider = { "https://x2f.example" },
                scope = scope,
                config = config,
                connector = { _, _ -> awaitCancellation() },
                partyVault = party,
            )
            assertEquals(config.toString(), runs, g.escrowRuns != null)
            // Web RUNTIME_FAILED: without a runtime the rooms still get a run source, whose runs are all stopped.
            if (runs) assertSame(g.escrowRuns, g.runSource) else assertTrue(g.runSource is FailedEscrowRuns)
            g.close()
        }
    }

    @Test
    fun create_aBuildWhoseEscrowConfigWasRefusedOrIncompleteGivesRoomsRuntimeFailed() = runBlocking {
        // web worker.ts / checkedWorker.ts: a runtime that could not be made answers every trade with RUNTIME_FAILED.
        val party = object : com.x2f.demo.core.escrow.SignalsVault {
            val values = mutableMapOf<String, String>()
            override fun read(key: String): String? = values[key]
            override fun contains(key: String): Boolean = values.containsKey(key)
            override fun write(key: String, value: String) {
                values[key] = value
            }
        }
        val relay = CONFIG.copy(relayUrl = "wss://relay.x2f.example")
        val daemon = com.x2f.demo.core.escrow.EscrowDaemonConfig.parse("https://node.x2f.example", "stagenet")
        fun graph(config: LiveTradeConfig, partyVault: com.x2f.demo.core.escrow.SignalsVault?) = LiveTradeGraph.create(
            pinVault = PayoutPinStoreTest.FakePinVault(),
            escrowVault = vault,
            api = api(),
            cookies = X2fCookieJar(),
            baseUrlProvider = { "https://x2f.example" },
            scope = scope,
            config = config,
            connector = { _, _ -> awaitCancellation() },
            partyVault = partyVault,
        )
        // A trade this device confirmed (FailedEscrowRuns shows a stopped escrow for it).
        LocalEscrowStore(vault).putConfirmed(
            com.x2f.demo.core.escrow.ConfirmedTradeRecord(
                code = CODE, role = "buyer", ownAddress = "4" + "B".repeat(94),
                deal = com.x2f.demo.core.escrow.ConfirmedDealRecord("seller", "1000000000000", "USD", "15000", "100000"),
            ),
        )
        // Refused (no daemon, no relay, or neither) or incomplete (no mod key): no party, and the rooms open their runs
        // from FailedEscrowRuns, never the wallet-direct path.
        for (config in listOf(relay, CONFIG.copy(daemon = daemon), CONFIG, relay.copy(daemon = daemon, modSigningPublicHex = ""))) {
            val g = graph(config, party)
            assertNull(config.toString(), g.escrowRuns)
            assertTrue(config.toString(), g.runSource is FailedEscrowRuns)
            assertNull(g.tradeStarter)
            // The room the graph makes shows that state (web RUNTIME_FAILED), never the wallet-direct path.
            if (config.complete) {
                val vm = g.roomFor(CODE)
                await(vm, "the stopped escrow") { vm.state.value.escrowRun?.error == "escrow-failed" }
                assertEquals(false, vm.state.value.escrowRun?.retryable)
            }
            g.close()
        }
        // Runnable: the rooms act through the party, on the build's network.
        val ok = graph(relay.copy(daemon = daemon), party)
        assertNotNull(ok.escrowRuns)
        assertSame(ok.escrowRuns, ok.runSource)
        assertEquals(com.x2f.demo.core.escrow.MoneroNetwork.STAGENET, ok.escrowRuns!!.network)
        ok.close()
        // No durable vault (tests only; the app always has one): no run source.
        for (config in listOf(relay.copy(daemon = daemon), relay)) {
            val g = graph(config, null)
            assertNull(g.runSource)
            g.close()
        }
    }

    @Test
    fun aBuildThatCannotRunTheEscrowShowsEachConfirmedTradeStopped() = runBlocking {
        // web failed.ts RUNTIME_FAILED: escrow-failed, not retryable, every action refused; no run for an unknown trade.
        val store = LocalEscrowStore(vault)
        val runs = FailedEscrowRuns(store)
        assertNull(runs.open(CODE))
        store.putConfirmed(
            com.x2f.demo.core.escrow.ConfirmedTradeRecord(
                code = CODE, role = "buyer", ownAddress = "4" + "B".repeat(94),
                deal = com.x2f.demo.core.escrow.ConfirmedDealRecord("seller", "1000000000000", "USD", "15000", "100000"),
            ),
        )
        val run = runs.open(CODE)!!
        assertEquals(EscrowRunStatus(phase = EscrowRunPhase.ERROR, error = "escrow-failed", retryable = false, role = "buyer"), run.status.value)
        try {
            run.act(EscrowRunAction.Release)
            fail("refused")
        } catch (e: EscrowRunRefused) {
            assertEquals("escrow-failed", e.reason)
        }
        assertNull(runs.open("not a code"))
    }

    @Test
    fun create_wiresOneStreamAndOnePinStore_andCloseStopsThem() {
        val connects = Collections.synchronizedList(mutableListOf<String?>())
        val pinVault = PayoutPinStoreTest.FakePinVault()
        val g = LiveTradeGraph.create(
            pinVault = pinVault,
            escrowVault = vault,
            api = api(),
            cookies = X2fCookieJar(),
            baseUrlProvider = { "https://x2f.example" },
            scope = scope,
            config = CONFIG,
            connector = { last, _ ->
                connects += last
                awaitCancellation()
            },
        )
        assertEquals(X2fStreamState.Idle, g.events.state.value)
        assertTrue(connects.isEmpty())
        val vm = g.roomFor(CODE)
        await(vm, "stream connecting") { connects.isNotEmpty() }
        assertSame(g.payoutPins, g.payoutPins)
        assertEquals(WalletEngineMode.NATIVE_MONERO_JNI, g.wallet.mode)
        g.roomFor(OTHER)
        assertEquals("one stream for every room", 1, connects.size)
        g.close()
        assertEquals(X2fStreamState.Idle, g.events.state.value)
        g.close()
    }

    @Test
    fun traderSession_followsTheSessionCookie_andBumpsTheRevision() = run {
        val jar = X2fCookieJar()
        assertFalse(hasTraderSession(jar, "https://x2f.example"))
        val r0 = jar.revision.value
        jar.addCookie(Url("https://x2f.example/v1/login"), Cookie("__Host-x2f_session", "s", path = "/", secure = true))
        assertTrue(jar.revision.value > r0)
        assertTrue(hasTraderSession(jar, "https://x2f.example/"))
        assertFalse(hasTraderSession(jar, "https://other.example"))
        assertFalse(hasTraderSession(jar, "not a url"))
        jar.remove(Url("https://x2f.example/"), "__Host-x2f_session")
        assertFalse(hasTraderSession(jar, "https://x2f.example"))
    }

    private val vectors by lazy {
        val text = javaClass.classLoader!!.getResourceAsStream("android-crypto-vectors.json")!!.bufferedReader().use { it.readText() }
        kotlinx.serialization.json.Json.parseToJsonElement(text).jsonObject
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

        fun tradeView(state: String = "secured") = """{"code":"$CODE","role":"buyer","poster":"seller","state":"$state",
            "counterparty":{"tradeTag":"sam","displayName":"Sam"},"methodId":"interac","amountAtomic":"1000",
            "fiatCents":"12345","lockedRate":{"currency":"CAD","centsPerXmr":"20000"},"maxFiatCents":"12345",
            "receivedAtomic":"1000","takenAt":"2026-12-01T00:00:00.000Z","serverNow":"2026-12-01T00:00:00.000Z"}"""
    }
}
