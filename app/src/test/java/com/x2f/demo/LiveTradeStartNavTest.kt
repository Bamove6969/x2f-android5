package com.x2f.demo

import com.x2f.demo.core.escrow.ConfirmedTradeRecord
import com.x2f.demo.core.escrow.LocalEscrowStore
import com.x2f.demo.core.escrow.LocalEscrowVault
import com.x2f.demo.core.network.X2fApiEndpoints
import com.x2f.demo.core.network.X2fCookieJar
import com.x2f.demo.core.network.X2fSite
import com.x2f.demo.core.security.SENSITIVE_ROUTES
import com.x2f.demo.core.state.DEMO_ESCROW_ROUTES
import com.x2f.demo.core.state.EscrowRouteGate
import com.x2f.demo.core.state.FeeWallets
import com.x2f.demo.core.state.LiveTradeConfig
import com.x2f.demo.core.state.LiveTradeGraph
import com.x2f.demo.core.state.LiveTradeStartBack
import com.x2f.demo.core.state.LiveTradeStartEntry
import com.x2f.demo.core.state.LiveTradeStartPane
import com.x2f.demo.core.state.LiveTradeStartRedirect
import com.x2f.demo.core.state.LiveTradeStartState
import com.x2f.demo.core.state.LiveTradeStartViewModel
import com.x2f.demo.core.state.OfferRange
import com.x2f.demo.core.state.TakeQuote
import com.x2f.demo.core.state.TradeEscrowStarter
import com.x2f.demo.core.state.TradeStartSummary
import com.x2f.demo.core.state.UnavailableLiveChatCodec
import com.x2f.demo.core.state.asTradeStartApi
import com.x2f.demo.core.state.backStackAfterHandoff
import com.x2f.demo.core.state.backStackAfterRedirect
import com.x2f.demo.core.state.escrowRouteGateOf
import com.x2f.demo.core.state.fiatCentsOf
import com.x2f.demo.core.state.liveRouteOf
import com.x2f.demo.core.state.liveSecureRoute
import com.x2f.demo.core.state.liveTradeStartBackOf
import com.x2f.demo.core.state.liveTradeStartEntryOf
import com.x2f.demo.core.state.liveTradeStartHandoffOf
import com.x2f.demo.core.state.liveTradeStartPaneOf
import com.x2f.demo.core.state.liveTradeStartRedirectOf
import com.x2f.demo.core.security.PayoutPinStore
import com.x2f.demo.model.DemoRoute
import com.x2f.demo.model.DemoSection
import io.ktor.client.engine.mock.MockEngine
import io.ktor.client.engine.mock.respond
import io.ktor.http.HttpHeaders
import io.ktor.http.HttpMethod
import io.ktor.http.HttpStatusCode
import io.ktor.http.headersOf
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNotSame
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test
import java.math.BigInteger
import java.util.Collections

/**
 * The live trade start's navigation (LiveTradeStartNav.kt): Trade on a quote, the web's guards (signed in,
 * the server's ban and Terms gates), back, the hand-off to the room, FLAG_SECURE, and the graph's flow.
 */
class LiveTradeStartNavTest {

    private companion object {
        const val CODE = "AB12-CD34-EF56-GH78"
        const val OFFER = "8c1f2a3b-4d5e-4f60-8a7b-9c0d1e2f3a4b"
        const val WALLET = "0f8b1c2d-3e4f-4a5b-8c6d-7e8f9a0b1c2d"
        val ADDRESS = "4" + "A".repeat(94)
        val XMR: BigInteger = BigInteger.TEN.pow(12)
        val RATE: BigInteger = BigInteger.valueOf(2_500_000)
        val MOD = "ab".repeat(32)
        val CONFIG = LiveTradeConfig(MOD, FeeWallets("feeWalletPlaceholder", "payrollWalletPlaceholder"))
        val SUMMARY = TradeStartSummary(CODE, "buyer", "seller", XMR.toString(), "CAD", RATE.toString(), "200000", "AAAAAA")
    }

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Unconfined)

    @After
    fun tearDown() {
        scope.cancel()
    }

    private fun quote() = TakeQuote(
        offerId = OFFER, adSide = "sell", amountAtomic = XMR, centsPerXmr = RATE, fiatCents = fiatCentsOf(XMR, RATE),
        methodId = "interac", currency = "CAD", range = OfferRange("fiat", BigInteger.valueOf(5_000), BigInteger.valueOf(200_000)),
        giftCard = false, lienAccepted = BigInteger.ZERO, feeOwedAccepted = BigInteger.ZERO, walletId = WALLET, walletAddress = ADDRESS,
    )

    private class MemoryVault : LocalEscrowVault {
        val map = Collections.synchronizedMap(linkedMapOf<String, String>())
        override fun read(key: String): String? = map[key]
        override fun contains(key: String): Boolean = map.containsKey(key)
        override fun write(key: String, value: String) {
            map[key] = value
        }
    }

    private val tradeViewJson =
        """{"code":"$CODE","role":"buyer","poster":"seller","state":"setup","counterparty":{"displayName":"bob","completedTrades":1,"online":false,"lastSeenAt":null,"typicalMinutes":4.5,"positivePct":100,"badges":[],"featuredBadges":1,"stage":"starter","tradedOverXmr":null,"imported":[],"disputes":{"won":0,"lost":0}},"methodId":"interac","amountAtomic":"$XMR","fiatCents":"2500000","lockedRate":{"currency":"CAD","centsPerXmr":"$RATE"},"maxFiatCents":"200000","receivedAtomic":"0","funding":{"sellerFundsAtomic":"$XMR","escrowAddress":"8Funding","uri":"monero:8Funding"},"takenAt":"2026-12-01T00:00:00.000Z","serverNow":"2026-12-01T00:00:05.000Z"}"""

    /** A server whose take answers [take] (status, body); the trade view always matches the take. */
    private fun api(take: Pair<HttpStatusCode, String>): Pair<X2fApiEndpoints, MutableList<String>> {
        val requests = Collections.synchronizedList(mutableListOf<String>())
        val api = X2fApiEndpoints(
            trader = X2fSite(baseUrlProvider = { "https://x2f.example" }),
            engine = MockEngine { req ->
                requests += "${req.method.value} ${req.url.encodedPath}"
                val (status, body) = when {
                    req.method == HttpMethod.Post && req.url.encodedPath == "/v1/offers/$OFFER/take" -> take
                    req.method == HttpMethod.Get && req.url.encodedPath == "/v1/trades/$CODE" -> HttpStatusCode.OK to tradeViewJson
                    else -> HttpStatusCode.NotFound to """{"error":"not-found"}"""
                }
                respond(body, status, headersOf(HttpHeaders.ContentType, "application/json"))
            },
            cookies = X2fCookieJar(),
        )
        return api to requests
    }

    private val okTake = HttpStatusCode.OK to """{"code":"$CODE","centsPerXmr":"$RATE","fiatCents":"2500000","maxFiatCents":"200000"}"""

    private class Starter : TradeEscrowStarter {
        val started = Collections.synchronizedList(mutableListOf<String>())
        override suspend fun start(code: String, confirmed: ConfirmedTradeRecord) {
            started += code
        }
    }

    private fun vm(take: Pair<HttpStatusCode, String>, starter: TradeEscrowStarter? = Starter()) =
        LiveTradeStartViewModel(api(take).first.asTradeStartApi(), LocalEscrowStore(MemoryVault(), Dispatchers.Unconfined), starter, true, scope)

    private fun awaitResting(vm: LiveTradeStartViewModel): LiveTradeStartState = runBlocking {
        withTimeout(5_000) {
            while (liveTradeStartBackOf(vm.state.value) == LiveTradeStartBack.Hold ||
                vm.state.value is LiveTradeStartState.Recording || vm.state.value is LiveTradeStartState.CheckingTrade ||
                vm.state.value is LiveTradeStartState.HandingOff
            ) delay(5)
        }
        vm.state.value
    }

    // -----------------------------------------------------------------------------------------
    // Entry: Trade on a quote (useTake.tsx `take`)
    // -----------------------------------------------------------------------------------------

    @Test
    fun entry_demoMode_keepsTheDemoTrade_whateverTheSession() {
        assertEquals(LiveTradeStartEntry.DemoEscrow, liveTradeStartEntryOf(liveMode = false, signedIn = false, quote = null))
        assertEquals(LiveTradeStartEntry.DemoEscrow, liveTradeStartEntryOf(liveMode = false, signedIn = true, quote = quote()))
    }

    @Test
    fun entry_signedOut_logsInFirst_onATakeableQuote() {
        // The web checks the session before the wallet: signed out, nothing is taken.
        assertEquals(LiveTradeStartEntry.LogIn, liveTradeStartEntryOf(liveMode = true, signedIn = false, quote = quote()))
    }

    @Test
    fun entry_noTakeQuote_keepsTheUnavailableBanner_signedInOrOut() {
        // Signing in cannot make a quote that names no take takeable: no Trade, the banner stays.
        assertEquals(LiveTradeStartEntry.NoLiveQuote, liveTradeStartEntryOf(liveMode = true, signedIn = false, quote = null))
        assertEquals(LiveTradeStartEntry.NoLiveQuote, liveTradeStartEntryOf(liveMode = true, signedIn = true, quote = null))
    }

    @Test
    fun entry_signedIn_opensTheStartOnlyWithATakeQuote() {
        val q = quote()
        assertEquals(LiveTradeStartEntry.Open(q), liveTradeStartEntryOf(liveMode = true, signedIn = true, quote = q))
        assertEquals(LiveTradeStartEntry.NoLiveQuote, liveTradeStartEntryOf(liveMode = true, signedIn = true, quote = null))
    }

    // -----------------------------------------------------------------------------------------
    // Guards: the take's refusals for who the person is (client.ts, useTake.tsx, siteBanAllows)
    // -----------------------------------------------------------------------------------------

    @Test
    fun redirect_followsTheWebsTable() {
        assertEquals(LiveTradeStartRedirect.LogIn, liveTradeStartRedirectOf(LiveTradeStartState.SignedOut))
        assertEquals(LiveTradeStartRedirect.Terms, liveTradeStartRedirectOf(LiveTradeStartState.Refused("terms-required")))
        assertEquals(LiveTradeStartRedirect.Banned, liveTradeStartRedirectOf(LiveTradeStartState.Refused("banned")))
        assertEquals(LiveTradeStartRedirect.AddWallet, liveTradeStartRedirectOf(LiveTradeStartState.Refused("no-wallet")))
        // A moved quote re-quotes in place; any other refusal is shown in place.
        assertNull(liveTradeStartRedirectOf(LiveTradeStartState.QuoteMoved("price-changed")))
        assertNull(liveTradeStartRedirectOf(LiveTradeStartState.Refused("trading-paused")))
        assertNull(liveTradeStartRedirectOf(LiveTradeStartState.Refused("network")))
        assertNull(liveTradeStartRedirectOf(LiveTradeStartState.Ready))
        assertNull(liveTradeStartRedirectOf(LiveTradeStartState.Started(SUMMARY)))
    }

    @Test
    fun redirect_logInAndAddWalletHaveALiveAndroidScreen() {
        assertEquals(DemoRoute.LOGIN, liveRouteOf(LiveTradeStartRedirect.LogIn))
        // 409 no-wallet: Your wallets in add mode (web `/wallets?add=1`).
        assertEquals(DemoRoute.WALLETS, liveRouteOf(LiveTradeStartRedirect.AddWallet))
        // Terms and the ban notice are demo-fixture screens: never sent to from a live refusal.
        assertNull(liveRouteOf(LiveTradeStartRedirect.Terms))
        assertNull(liveRouteOf(LiveTradeStartRedirect.Banned))
        // The start screen is replaced: back (and done) from Your wallets is the quote.
        assertEquals(
            listOf(DemoRoute.LIVE_QUOTE, DemoRoute.WALLETS),
            backStackAfterRedirect(listOf(DemoRoute.LIVE_QUOTE, DemoRoute.LIVE_TRADE_START), DemoRoute.WALLETS),
        )
    }

    @Test
    fun guards_401_403_409_fromTheTake_endWhereTheWebSendsThem() {
        fun refused(status: HttpStatusCode, error: String): LiveTradeStartState {
            val vm = vm(status to """{"error":"$error"}""")
            assertTrue(vm.take(quote()))
            return awaitResting(vm)
        }
        assertEquals(LiveTradeStartRedirect.LogIn, liveTradeStartRedirectOf(refused(HttpStatusCode.Unauthorized, "not-authenticated")))
        assertEquals(LiveTradeStartRedirect.Terms, liveTradeStartRedirectOf(refused(HttpStatusCode.Forbidden, "terms-required")))
        // siteBanAllows refuses a take (it starts something new) with 403 banned.
        assertEquals(LiveTradeStartRedirect.Banned, liveTradeStartRedirectOf(refused(HttpStatusCode.Forbidden, "banned")))
        assertEquals(LiveTradeStartRedirect.AddWallet, liveTradeStartRedirectOf(refused(HttpStatusCode.Conflict, "no-wallet")))
        assertNull(liveTradeStartRedirectOf(refused(HttpStatusCode.Conflict, "price-changed")))
    }

    @Test
    fun backStack_afterRedirect_replacesTheStartScreen_soBackIsTheQuote() {
        val stack = listOf(DemoRoute.BROWSE, DemoRoute.OFFER_QUOTE, DemoRoute.LIVE_TRADE_START)
        assertEquals(listOf(DemoRoute.BROWSE, DemoRoute.OFFER_QUOTE, DemoRoute.LOGIN), backStackAfterRedirect(stack, DemoRoute.LOGIN))
        // Already there: not pushed twice.
        assertEquals(listOf(DemoRoute.BROWSE, DemoRoute.LOGIN), backStackAfterRedirect(listOf(DemoRoute.BROWSE, DemoRoute.LOGIN), DemoRoute.LOGIN))
    }

    // -----------------------------------------------------------------------------------------
    // Back / cancel
    // -----------------------------------------------------------------------------------------

    @Test
    fun back_beforeAnyTrade_isTheQuote() {
        listOf(
            LiveTradeStartState.Ready,
            LiveTradeStartState.Unavailable(LiveTradeStartViewModel.ESCROW_RUNTIME_MISSING),
            LiveTradeStartState.Invalid("bad-total"),
            LiveTradeStartState.SignedOut,
            LiveTradeStartState.QuoteMoved("price-changed"),
            LiveTradeStartState.Refused("network"),
            LiveTradeStartState.NotRecorded("locked-rate"),
        ).forEach { assertEquals(it.toString(), LiveTradeStartBack.ToQuote, liveTradeStartBackOf(it)) }
    }

    @Test
    fun back_whileTheTakeIsInFlight_isHeld() {
        assertEquals(LiveTradeStartBack.Hold, liveTradeStartBackOf(LiveTradeStartState.Taking))
    }

    @Test
    fun back_onceATradeExists_neverReturnsToAQuoteThatCouldTakeAgain() {
        listOf(
            LiveTradeStartState.Recording(SUMMARY),
            LiveTradeStartState.StoreFailed(SUMMARY, "unavailable"),
            LiveTradeStartState.CheckingTrade(SUMMARY),
            LiveTradeStartState.TradeUnreadable(SUMMARY, "network"),
            LiveTradeStartState.DealMismatch(SUMMARY),
            LiveTradeStartState.HandingOff(SUMMARY),
            LiveTradeStartState.EscrowFailed(SUMMARY, LiveTradeStartViewModel.ESCROW_FAILED),
            LiveTradeStartState.Started(SUMMARY),
        ).forEach { assertEquals(it.toString(), LiveTradeStartBack.ToMyTrades, liveTradeStartBackOf(it)) }
    }

    // -----------------------------------------------------------------------------------------
    // Hand-off to the room
    // -----------------------------------------------------------------------------------------

    @Test
    fun handoff_onlyOnceStarted() {
        assertEquals(CODE, liveTradeStartHandoffOf(LiveTradeStartState.Started(SUMMARY)))
        assertNull(liveTradeStartHandoffOf(LiveTradeStartState.HandingOff(SUMMARY)))
        assertNull(liveTradeStartHandoffOf(LiveTradeStartState.EscrowFailed(SUMMARY, "escrow-failed")))
        assertNull(liveTradeStartHandoffOf(LiveTradeStartState.DealMismatch(SUMMARY)))
        assertNull(liveTradeStartHandoffOf(LiveTradeStartState.Ready))
    }

    @Test
    fun backStack_afterHandoff_isQuoteThenRoom_asTheWebsPush() {
        assertEquals(
            listOf(DemoRoute.BROWSE, DemoRoute.OFFER_QUOTE, DemoRoute.TRADE_ROOM),
            backStackAfterHandoff(listOf(DemoRoute.BROWSE, DemoRoute.OFFER_QUOTE, DemoRoute.LIVE_TRADE_START)),
        )
        // Left for elsewhere while the hand-off ran: the stack stays as it is (the trade is only selected).
        assertNull(backStackAfterHandoff(listOf(DemoRoute.MY_TRADES)))
        assertNull(backStackAfterHandoff(listOf(DemoRoute.BROWSE, DemoRoute.OFFER_QUOTE)))
    }

    @Test
    fun handoff_endToEnd_aTakeThatLocksAndChecks_handsTheCodeToTheRoom() {
        val starter = Starter()
        val vm = vm(okTake, starter)
        assertTrue(vm.take(quote()))
        val s = awaitResting(vm)
        assertTrue(s.toString(), s is LiveTradeStartState.Started)
        assertEquals(CODE, liveTradeStartHandoffOf(s))
        assertEquals(listOf(CODE), starter.started)
    }

    // -----------------------------------------------------------------------------------------
    // The route: FLAG_SECURE, live only, never blocked as a demo escrow screen
    // -----------------------------------------------------------------------------------------

    @Test
    fun route_isSensitive_inEveryMode() {
        assertTrue(DemoRoute.LIVE_TRADE_START in SENSITIVE_ROUTES)
        assertTrue(liveSecureRoute(DemoRoute.LIVE_TRADE_START, liveMode = true) in SENSITIVE_ROUTES)
        assertTrue(liveSecureRoute(DemoRoute.LIVE_TRADE_START, liveMode = false) in SENSITIVE_ROUTES)
    }

    @Test
    fun route_isAMarketplaceRoute_notADemoEscrowOne() {
        assertEquals(DemoSection.MARKETPLACE, DemoRoute.LIVE_TRADE_START.section)
        assertFalse(DemoRoute.LIVE_TRADE_START in DEMO_ESCROW_ROUTES)
        assertEquals(EscrowRouteGate.Show, escrowRouteGateOf(DemoRoute.LIVE_TRADE_START, liveMode = true))
    }

    @Test
    fun pane_showsTheFlowOnlyLiveWithAnOpenStart() {
        assertEquals(LiveTradeStartPane.Flow, liveTradeStartPaneOf(liveMode = true, hasFlow = true))
        assertEquals(LiveTradeStartPane.NoFlow, liveTradeStartPaneOf(liveMode = true, hasFlow = false))
        assertEquals(LiveTradeStartPane.NoFlow, liveTradeStartPaneOf(liveMode = false, hasFlow = true))
        assertEquals(LiveTradeStartPane.NoFlow, liveTradeStartPaneOf(liveMode = false, hasFlow = false))
    }

    // -----------------------------------------------------------------------------------------
    // The graph holds one start flow
    // -----------------------------------------------------------------------------------------

    private fun createdGraph(api: X2fApiEndpoints, config: LiveTradeConfig = CONFIG) = LiveTradeGraph.create(
        pinVault = PayoutPinStoreTest.FakePinVault(),
        escrowVault = MemoryVault(),
        api = api,
        cookies = X2fCookieJar(),
        baseUrlProvider = { "https://x2f.example" },
        scope = scope,
        config = config,
        connector = { _, _ -> awaitCancellation() },
    )

    @Test
    fun graph_withoutAnEscrowParty_opensAStartThatNeverTakes() {
        val (api, requests) = api(okTake)
        val g = createdGraph(api)
        assertNull(g.tradeStart)
        val vm = g.openTradeStart()
        assertNotNull(vm)
        assertSame(vm, g.tradeStart)
        // No relay or party vault here: no escrow runtime, so the flow is Unavailable and sends no take.
        assertEquals(LiveTradeStartState.Unavailable(LiveTradeStartViewModel.ESCROW_RUNTIME_MISSING), vm!!.state.value)
        assertFalse(vm.take(quote()))
        assertTrue(requests.none { it.endsWith("/take") })
        g.close()
    }

    @Test
    fun graph_aNewStart_replacesThePrevious_andReleaseClearsIt() {
        val g = createdGraph(api(okTake).first)
        val first = g.openTradeStart()
        val second = g.openTradeStart()
        assertNotSame(first, second)
        assertSame(second, g.tradeStart)
        g.releaseTradeStart()
        assertNull(g.tradeStart)
        g.close()
    }

    @Test
    fun graph_closed_opensNoStart() {
        val g = createdGraph(api(okTake).first)
        g.openTradeStart()
        g.close()
        assertNull(g.tradeStart)
        try {
            g.openTradeStart()
            fail("closed graph")
        } catch (_: IllegalStateException) {
        }
    }

    @Test
    fun graph_withoutAnEscrowStore_hasNoStart() {
        val g = LiveTradeGraph(
            api = api(okTake).first,
            events = object : com.x2f.demo.core.state.LiveTradeEventSource {
                override val state = kotlinx.coroutines.flow.MutableStateFlow<com.x2f.demo.core.network.X2fStreamState>(com.x2f.demo.core.network.X2fStreamState.Idle)
                override val signals = kotlinx.coroutines.flow.MutableSharedFlow<com.x2f.demo.core.network.X2fStreamSignal>()
                override val resync = kotlinx.coroutines.flow.MutableStateFlow<com.x2f.demo.core.network.X2fStreamSignal.Resync?>(null)
            },
            escrow = com.x2f.demo.core.state.DeviceLiveTradeEscrowSource(LocalEscrowStore(MemoryVault(), Dispatchers.Unconfined)),
            chatCodec = UnavailableLiveChatCodec,
            config = CONFIG,
            payoutPins = PayoutPinStore(PayoutPinStoreTest.FakePinVault(), Dispatchers.Unconfined) { 1L },
        )
        assertNull(g.openTradeStart())
        assertNull(g.tradeStart)
    }
}
