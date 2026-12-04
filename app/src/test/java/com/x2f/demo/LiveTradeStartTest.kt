package com.x2f.demo

import com.x2f.demo.core.escrow.ConfirmedDealRecord
import com.x2f.demo.core.escrow.ConfirmedTradeRecord
import com.x2f.demo.core.escrow.LocalEscrowException
import com.x2f.demo.core.escrow.LocalEscrowStore
import com.x2f.demo.core.escrow.LocalEscrowVault
import com.x2f.demo.core.network.TakeOfferDto
import com.x2f.demo.core.network.X2fApiEndpoints
import com.x2f.demo.core.network.X2fCookieJar
import com.x2f.demo.core.network.X2fSite
import com.x2f.demo.core.security.SENSITIVE_ROUTES
import com.x2f.demo.core.network.X2fStreamSignal
import com.x2f.demo.core.network.X2fStreamState
import com.x2f.demo.core.security.PayoutPinStore
import com.x2f.demo.core.state.DeviceLiveTradeEscrowSource
import com.x2f.demo.core.state.FeeWallets
import com.x2f.demo.core.state.LiveTradeConfig
import com.x2f.demo.core.state.LiveTradeEventSource
import com.x2f.demo.core.state.LiveTradeGraph
import com.x2f.demo.core.state.LiveSessionBinding
import com.x2f.demo.core.state.LiveSessionKey
import com.x2f.demo.core.state.LiveAccount
import com.x2f.demo.core.state.LiveAuthPhase
import com.x2f.demo.core.state.liveAccountOf
import com.x2f.demo.core.network.AccountMeDto
import com.x2f.demo.core.state.sameLiveSession
import com.x2f.demo.core.state.LiveTradeStartState
import com.x2f.demo.core.state.UnavailableLiveChatCodec
import com.x2f.demo.core.state.LiveTradeStartViewModel
import com.x2f.demo.core.state.OfferRange
import com.x2f.demo.core.state.TakeLock
import com.x2f.demo.core.state.TakeQuote
import com.x2f.demo.core.state.TradeEscrowStarter
import com.x2f.demo.core.state.asTradeStartApi
import com.x2f.demo.core.state.fiatCentsOf
import com.x2f.demo.core.state.liveSecureRoute
import com.x2f.demo.core.state.lockTaken
import com.x2f.demo.core.state.lockedWithinQuote
import com.x2f.demo.core.state.takeRequestOf
import com.x2f.demo.core.state.tradeMaxFiatCents
import com.x2f.demo.model.DemoRoute
import io.ktor.client.engine.mock.MockEngine
import io.ktor.client.engine.mock.respond
import io.ktor.client.request.HttpRequestData
import io.ktor.http.HttpHeaders
import io.ktor.http.HttpMethod
import io.ktor.http.HttpStatusCode
import io.ktor.http.content.TextContent
import io.ktor.http.headersOf
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.math.BigInteger
import java.util.Collections
import java.util.concurrent.CountDownLatch

class LiveTradeStartTest {

    private companion object {
        const val CODE = "AB12-CD34-EF56-GH78"
        const val OFFER = "8c1f2a3b-4d5e-4f60-8a7b-9c0d1e2f3a4b"
        const val WALLET = "0f8b1c2d-3e4f-4a5b-8c6d-7e8f9a0b1c2d"
        val ADDRESS = "4" + "A".repeat(94)
        const val FUNDING_ADDRESS = "8FundingAddressFromTheApiThatTheDeviceNeverDerived"
        val XMR: BigInteger = BigInteger.TEN.pow(12)
        val RATE: BigInteger = BigInteger.valueOf(2_500_000) // 25,000.00 CAD per XMR
    }

    // -----------------------------------------------------------------------------------------
    // Fixtures
    // -----------------------------------------------------------------------------------------

    private class MemoryVault : LocalEscrowVault {
        val map = linkedMapOf<String, String>()
        @Volatile var failWrites = false
        val failKeys: MutableSet<String> = Collections.synchronizedSet(mutableSetOf())
        override fun read(key: String): String? = map[key]
        override fun contains(key: String): Boolean = map.containsKey(key)
        val failedWrites = java.util.concurrent.atomic.AtomicInteger()
        override fun write(key: String, value: String) {
            if (failWrites || key in failKeys) {
                failedWrites.incrementAndGet()
                error("disk")
            }
            map[key] = value
        }
    }

    private fun quote(
        adSide: String = "sell",
        amount: BigInteger = XMR,
        rate: BigInteger = RATE,
        range: OfferRange = OfferRange("fiat", BigInteger.valueOf(5_000), BigInteger.valueOf(200_000)),
        giftCard: Boolean = false,
        lien: BigInteger = BigInteger.ZERO,
        fee: BigInteger = BigInteger.ZERO,
        walletId: String = WALLET,
    ) = TakeQuote(
        offerId = OFFER, adSide = adSide, amountAtomic = amount, centsPerXmr = rate, fiatCents = fiatCentsOf(amount, rate),
        methodId = "interac", currency = "CAD", range = range, giftCard = giftCard, lienAccepted = lien, feeOwedAccepted = fee,
        walletId = walletId, walletAddress = ADDRESS,
    )

    private fun takeAnswer(
        rate: String = RATE.toString(),
        max: String = "200000",
        extra: String = "",
        code: String = CODE,
    ) = """{"code":"$code","centsPerXmr":"$rate","fiatCents":"2500000","maxFiatCents":"$max"$extra}"""

    private fun tradeView(
        role: String = "buyer",
        poster: String = "seller",
        amount: String = XMR.toString(),
        rate: String = RATE.toString(),
        max: String = "200000",
        currency: String = "CAD",
    ) = """{"code":"$CODE","role":"$role","poster":"$poster","state":"setup","counterparty":{"displayName":"bob","completedTrades":1,"online":false,"lastSeenAt":null,"typicalMinutes":4.5,"positivePct":100,"badges":[],"featuredBadges":1,"stage":"starter","tradedOverXmr":null,"imported":[],"disputes":{"won":0,"lost":0}},"methodId":"interac","amountAtomic":"$amount","fiatCents":"2500000","lockedRate":{"currency":"$currency","centsPerXmr":"$rate"},"maxFiatCents":"$max","receivedAtomic":"0","funding":{"sellerFundsAtomic":"$amount","escrowAddress":"$FUNDING_ADDRESS","uri":"monero:$FUNDING_ADDRESS"},"takenAt":"2026-12-01T00:00:00.000Z","serverNow":"2026-12-01T00:00:05.000Z"}"""

    /**
     * One test's server: the take and trade-view answers, every request kept. With [takeGate], the take's
     * answer is held open until the gate completes (the request is recorded first).
     */
    private inner class Server(
        var take: Pair<HttpStatusCode, String> = HttpStatusCode.OK to takeAnswer(),
        var view: Pair<HttpStatusCode, String> = HttpStatusCode.OK to tradeView(),
        val takeGate: CompletableDeferred<Unit>? = null,
    ) {
        val requests: MutableList<HttpRequestData> = Collections.synchronizedList(mutableListOf())
        val api = X2fApiEndpoints(
            trader = X2fSite(baseUrlProvider = { "https://x2f.example" }),
            engine = MockEngine { req ->
                requests += req
                val (status, body) = when {
                    req.method == HttpMethod.Post && req.url.encodedPath == "/v1/offers/$OFFER/take" -> {
                        takeGate?.await()
                        take
                    }
                    req.method == HttpMethod.Get && req.url.encodedPath == "/v1/trades/$CODE" -> view
                    else -> HttpStatusCode.NotFound to """{"error":"not-found"}"""
                }
                respond(body, status, headersOf(HttpHeaders.ContentType, "application/json"))
            },
            cookies = X2fCookieJar(),
        )
        val takes get() = synchronized(requests) { requests.count { it.url.encodedPath.endsWith("/take") } }
    }

    private class Starter(val gate: CompletableDeferred<Unit>? = null) : TradeEscrowStarter {
        val started: MutableList<Pair<String, ConfirmedTradeRecord>> = Collections.synchronizedList(mutableListOf())
        var fail: String? = null
        var failWith: Exception? = null
        override suspend fun start(code: String, confirmed: ConfirmedTradeRecord) {
            gate?.await()
            failWith?.let { throw it }
            fail?.let { error(it) }
            started += code to confirmed
        }
    }

    private class Flow(val vm: LiveTradeStartViewModel, val vault: MemoryVault, val store: LocalEscrowStore, val starter: Starter)

    private fun flow(server: Server, starter: Starter? = Starter(), configComplete: Boolean = true): Flow {
        val vault = MemoryVault()
        val store = LocalEscrowStore(vault, Dispatchers.Unconfined)
        val s = starter ?: Starter()
        val vm = LiveTradeStartViewModel(
            api = server.api.asTradeStartApi(),
            store = store,
            escrowStarter = starter,
            configComplete = configComplete,
            scope = CoroutineScope(Dispatchers.Unconfined),
        )
        return Flow(vm, vault, store, s)
    }

    private val busyStates = setOf(
        LiveTradeStartState.Taking::class, LiveTradeStartState.Recording::class,
        LiveTradeStartState.CheckingTrade::class, LiveTradeStartState.HandingOff::class,
    )

    /**
     * Waits for the step an accepted tap started to end. The VM moves the state to a busy one with
     * compareAndSet before take()/retry() return, and the step's last write is its resting result, so
     * after an accepted tap the state is either busy (wait) or already the step's result: never the
     * resting state from before the tap. (Waiting for "not busy" without knowing the tap was accepted
     * could return that stale state.)
     */
    private suspend fun Flow.settled(accepted: Boolean): LiveTradeStartState {
        assertTrue("tap was not accepted: state is ${vm.state.value}", accepted)
        return withTimeout(5_000) { vm.state.first { it::class !in busyStates } }
    }

    /** Taps Trade on [q] and returns the state the take ends in. */
    private suspend fun Flow.taken(q: TakeQuote): LiveTradeStartState = settled(vm.take(q))

    /** Taps Retry and returns the state the repeated step ends in. */
    private suspend fun Flow.retried(): LiveTradeStartState = settled(vm.retry())

    private fun bodyText(r: HttpRequestData): String = (r.body as TextContent).text

    // -----------------------------------------------------------------------------------------
    // The take's body: byte-for-byte the web's
    // -----------------------------------------------------------------------------------------

    @Test
    fun buyingTakerSendsTheWebBodyExactly() = runBlocking {
        val server = Server()
        val f = flow(server)
        f.taken(quote())
        val take = server.requests.first()
        assertEquals(HttpMethod.Post, take.method)
        assertEquals("/v1/offers/$OFFER/take", take.url.encodedPath)
        assertEquals("https://x2f.example", take.headers[HttpHeaders.Origin])
        // Quote.tsx startTake `sent` (signed in, buyer: lien and owed fee "0" for none) + useTake `walletId` last.
        assertEquals(
            """{"amountAtomic":"1000000000000","centsPerXmr":"2500000","fiatCents":"2500000","methodId":"interac","currency":"CAD",""" +
                """"lienRecoveryAtomic":"0","buyerFeeOwedAtomic":"0","walletId":"$WALLET"}""",
            bodyText(take),
        )
    }

    @Test
    fun sellingTakerOnAGiftCardSendsItsOwnFiguresAndTheTermsVersion() {
        val req = takeRequestOf(quote(adSide = "buy", giftCard = true, lien = BigInteger.valueOf(5), fee = BigInteger.valueOf(7)))
        val json = com.x2f.demo.core.network.X2fJson.encodeToString(com.x2f.demo.core.network.TakeOfferRequest.serializer(), req)
        assertEquals(
            """{"amountAtomic":"1000000000000","centsPerXmr":"2500000","fiatCents":"2500000","methodId":"interac","currency":"CAD",""" +
                """"sellerLienRecoveryAtomic":"5","sellerFeeOwedAtomic":"7","giftCardTerms":"gift-card-terms-unsigned-1","walletId":"$WALLET"}""",
            json,
        )
    }

    // -----------------------------------------------------------------------------------------
    // The whole slice
    // -----------------------------------------------------------------------------------------

    @Test
    fun takeRecordsChecksAndHandsOffWithoutEverKeepingTheApiDepositAddress() = runBlocking {
        val server = Server(take = HttpStatusCode.OK to takeAnswer(rate = "2510000", max = "150000"), view = HttpStatusCode.OK to tradeView(rate = "2510000", max = "150000"))
        val f = flow(server)
        val end = f.taken(quote())
        assertTrue(end.toString(), end is LiveTradeStartState.Started)
        // Stored before the trade view was read (web: storeConfirmed before the room; the record before the API sees an identity).
        val stored = f.store.readConfirmed(CODE)!!
        assertEquals("buyer", stored.role)
        assertEquals(ADDRESS, stored.ownAddress)
        assertEquals(ConfirmedDealRecord("seller", XMR.toString(), "CAD", "2510000", "150000"), stored.deal)
        assertNull(stored.lienRecoveryAtomic)
        assertEquals(listOf(CODE to stored), f.starter.started)
        assertEquals(listOf("POST /v1/offers/$OFFER/take", "GET /v1/trades/$CODE"), server.requests.map { "${it.method.value} ${it.url.encodedPath}" })
        // Never a deposit address the device did not derive: not in the state, not on disk, and no escrow record.
        assertFalse(end.toString().contains(FUNDING_ADDRESS))
        assertFalse(f.vault.map.values.any { it.contains(FUNDING_ADDRESS) })
        assertNull(f.store.read(CODE))
        // The address is in the vault (encrypted at rest by KeystoreVault), never in the state beyond its end.
        assertFalse(end.toString().contains(ADDRESS))
    }

    @Test
    fun theStarterReceivesTheStoredRecord() = runBlocking {
        val server = Server()
        val starter = Starter()
        val f = flow(server, starter)
        f.taken(quote())
        assertEquals(listOf(CODE to f.store.readConfirmed(CODE)!!), starter.started)
    }

    // -----------------------------------------------------------------------------------------
    // The gate: no escrow runtime, no take
    // -----------------------------------------------------------------------------------------

    @Test
    fun withoutAnEscrowRuntimeNoTakeIsEverSent() = runBlocking {
        val server = Server()
        val f = flow(server, starter = null)
        assertEquals(LiveTradeStartState.Unavailable(LiveTradeStartViewModel.ESCROW_RUNTIME_MISSING), f.vm.state.value)
        assertFalse(f.vm.take(quote()))
        assertFalse(f.vm.retry())
        assertEquals(0, server.requests.size)
        assertTrue(f.vault.map.isEmpty())
        assertEquals(LiveTradeStartState.Unavailable(LiveTradeStartViewModel.ESCROW_RUNTIME_MISSING), f.vm.state.value)
    }

    @Test
    fun anUnconfiguredBuildSendsNoTake() = runBlocking {
        val server = Server()
        val f = flow(server, configComplete = false)
        assertFalse(f.vm.take(quote()))
        assertEquals(0, server.requests.size)
        assertEquals(LiveTradeStartState.Unavailable(LiveTradeStartViewModel.BUILD_UNCONFIGURED), f.vm.state.value)
    }

    // -----------------------------------------------------------------------------------------
    // The take's answer: checked before anything is recorded
    // -----------------------------------------------------------------------------------------

    @Test
    fun aLockedRateBeyondHalfAPercentIsNotRecorded() = runBlocking {
        // 0.5% of the locked rate is the bound: 2,500,000 quoted vs 2,512,563 locked is 12,563 * 1000 > 2,512,563 * 5.
        val server = Server(take = HttpStatusCode.OK to takeAnswer(rate = "2512563"))
        val f = flow(server)
        assertEquals(LiveTradeStartState.NotRecorded("locked-rate"), f.taken(quote()))
        assertTrue(f.vault.map.isEmpty())
        assertTrue(f.starter.started.isEmpty())
        assertEquals(1, server.requests.size) // no trade view read either
    }

    @Test
    fun lockedWithinQuoteIsTheServersBound() {
        assertTrue(lockedWithinQuote(BigInteger.valueOf(1_005), BigInteger.valueOf(1_000)))
        assertFalse(lockedWithinQuote(BigInteger.valueOf(1_006), BigInteger.valueOf(1_000)))
        assertTrue(lockedWithinQuote(BigInteger.valueOf(995), BigInteger.valueOf(1_000)))
        assertFalse(lockedWithinQuote(BigInteger.valueOf(994), BigInteger.valueOf(1_000)))
    }

    @Test
    fun aReservationTheTakerDidNotAcceptIsNotRecorded() {
        // Buyer accepted none: a lien recovery or an owed fee on the answer is refused.
        assertEquals(TakeLock.Refused("figures-changed"), lockTaken(quote(), dto(lien = "100")))
        assertEquals(TakeLock.Refused("figures-changed"), lockTaken(quote(), dto(buyerFee = "100")))
        // Buyer accepted 100: the answer must carry exactly 100 (absent is none, so refused too).
        assertEquals(TakeLock.Refused("figures-changed"), lockTaken(quote(lien = BigInteger.valueOf(100)), dto()))
        assertTrue(lockTaken(quote(lien = BigInteger.valueOf(100)), dto(lien = "100")) is TakeLock.Locked)
        // Seller side: its own figures only.
        assertEquals(TakeLock.Refused("figures-changed"), lockTaken(quote(adSide = "buy"), dto(sellerLien = "1")))
        assertEquals(TakeLock.Refused("figures-changed"), lockTaken(quote(adSide = "buy"), dto(sellerFee = "1")))
        val seller = lockTaken(quote(adSide = "buy", fee = BigInteger.valueOf(9)), dto(sellerFee = "9")) as TakeLock.Locked
        assertEquals("seller", seller.record.role)
        assertEquals("buyer", seller.record.deal.poster)
        assertEquals("9", seller.record.sellerFeeOwedAtomic)
        assertNull(seller.record.buyerFeeOwedAtomic)
    }

    @Test
    fun theOwedFeeOnTheAnswerIsDecodedNotDropped() = runBlocking {
        // The DTO used to have no buyerFeeOwedAtomic: an unknown key was ignored and the reservation went unchecked.
        val server = Server(take = HttpStatusCode.OK to takeAnswer(extra = ""","buyerFeeOwedAtomic":"4200""""))
        val f = flow(server)
        assertEquals(LiveTradeStartState.NotRecorded("figures-changed"), f.taken(quote()))
        assertTrue(f.vault.map.isEmpty())
    }

    @Test
    fun aMalformedAnswerIsNotRecorded() {
        assertEquals(TakeLock.Refused("bad-answer"), lockTaken(quote(), dto(code = "X2F-1001-NW")))
        assertEquals(TakeLock.Refused("bad-answer"), lockTaken(quote(), dto(rate = "2.5e6")))
        assertEquals(TakeLock.Refused("bad-answer"), lockTaken(quote(), dto(rate = "0")))
        assertEquals(TakeLock.Refused("bad-answer"), lockTaken(quote(), dto(lien = "-1")))
        assertEquals(TakeLock.Refused("bad-answer"), lockTaken(quote(), dto(sellerFee = "x")))
    }

    @Test
    fun theDealMaximumIsTheBandsAtTheLockedRateClampedToTheCeiling() {
        val xmrRange = OfferRange("xmr", XMR / BigInteger.TEN, XMR * BigInteger.valueOf(4)) // 0.1 - 4 XMR
        // At 2,500,000 the band's maximum is 4 XMR = 10,000,000 minor units.
        assertEquals(BigInteger.valueOf(10_000_000), tradeMaxFiatCents(xmrRange, RATE))
        val above = lockTaken(quote(range = xmrRange), dto(max = "99999999")) as TakeLock.Locked
        assertEquals("10000000", above.record.deal.maxFiatCents)
        val below = lockTaken(quote(range = xmrRange), dto(max = "500000")) as TakeLock.Locked
        assertEquals("500000", below.record.deal.maxFiatCents)
        // A fiat band keeps its own maximum whatever the rate.
        assertEquals(BigInteger.valueOf(200_000), tradeMaxFiatCents(OfferRange("fiat", BigInteger.ONE, BigInteger.valueOf(200_000)), RATE))
    }

    @Test
    fun fiatCentsRoundsHalfUpAsMoneyTs() {
        assertEquals(RATE, fiatCentsOf(XMR, RATE))
        assertEquals(BigInteger.ONE, fiatCentsOf(BigInteger.ONE, BigInteger.valueOf(500_000_000_000)))
        assertEquals(BigInteger.ZERO, fiatCentsOf(BigInteger.ONE, BigInteger.valueOf(499_999_999_999)))
    }

    // -----------------------------------------------------------------------------------------
    // The trade view: checked against what was confirmed
    // -----------------------------------------------------------------------------------------

    @Test
    fun aTradeViewThatDisagreesStopsBeforeTheEscrowAndRetryReadsItAgain() = runBlocking {
        for (bad in listOf(
            tradeView(amount = "1000000000001"), tradeView(max = "200001"), tradeView(rate = "2500001"),
            tradeView(role = "seller"), tradeView(poster = "buyer"), tradeView(currency = "USD"),
        )) {
            val server = Server(view = HttpStatusCode.OK to bad)
            val f = flow(server)
            assertTrue(bad, f.taken(quote()) is LiveTradeStartState.DealMismatch)
            assertTrue(f.starter.started.isEmpty())
            // The view is fixed: Retry reads it again (never a second take) and goes on.
            server.view = HttpStatusCode.OK to tradeView()
            assertTrue(f.retried() is LiveTradeStartState.Started)
            assertEquals(1, server.takes)
            assertEquals(1, f.starter.started.size)
        }
    }

    @Test
    fun anUnreadableViewIsRetriedWithoutASecondTake() = runBlocking {
        val server = Server(view = HttpStatusCode.ServiceUnavailable to """{"error":"busy"}""")
        val f = flow(server)
        val s = f.taken(quote())
        assertTrue(s.toString(), s is LiveTradeStartState.TradeUnreadable && s.errorCode == "busy")
        assertFalse(f.vm.take(quote())) // a trade exists: no new take
        assertEquals(s, f.vm.state.value)
        assertEquals(1, server.takes)
        server.view = HttpStatusCode.OK to tradeView()
        assertTrue(f.retried() is LiveTradeStartState.Started)
        assertEquals(1, server.takes)
    }

    @Test
    fun aStoreFailureStopsBeforeTheViewAndRetryStoresAgain() = runBlocking {
        val server = Server()
        val f = flow(server)
        f.vault.failWrites = true
        val s = f.taken(quote())
        assertTrue(s.toString(), s is LiveTradeStartState.StoreFailed && s.errorCode == LocalEscrowException.UNAVAILABLE)
        assertEquals(1, server.requests.size)
        f.vault.failWrites = false
        assertTrue(f.retried() is LiveTradeStartState.Started)
        assertEquals(1, server.takes)
        assertTrue(f.store.readConfirmed(CODE) != null)
    }

    @Test
    fun anEscrowStartFailureIsShownAndRetried() = runBlocking {
        val server = Server()
        val starter = Starter().apply { fail = "no-identity" }
        val f = flow(server, starter)
        assertEquals(LiveTradeStartViewModel.ESCROW_FAILED, (f.taken(quote()) as LiveTradeStartState.EscrowFailed).errorCode)
        starter.fail = null
        assertTrue(f.retried() is LiveTradeStartState.Started)
        assertEquals(1, server.takes)
    }

    @Test
    fun anEscrowStartFailureNeverShowsTheRuntimesMessage() = runBlocking {
        val secret = "wallet $ADDRESS spend key 0123456789abcdef"
        val thrown = listOf(IllegalStateException(secret), RuntimeException(), IllegalArgumentException(""), Exception("escrow-runtime-missing"))
        for (e in thrown) {
            val server = Server()
            val f = flow(server, Starter().apply { failWith = e })
            val end = f.taken(quote())
            assertTrue(end.toString(), end is LiveTradeStartState.EscrowFailed)
            // Whatever the runtime threw, the screen gets the one fixed code and nothing of its message.
            assertEquals(LiveTradeStartViewModel.ESCROW_FAILED, (end as LiveTradeStartState.EscrowFailed).errorCode)
            assertFalse(end.toString().contains(ADDRESS))
            assertFalse(end.toString().contains("spend key"))
        }
    }

    @Test
    fun noSecondTakeOnceATradeIsStarted() = runBlocking {
        val server = Server()
        val f = flow(server)
        val started = f.taken(quote())
        assertTrue(started is LiveTradeStartState.Started)
        assertFalse(f.vm.take(quote()))
        assertFalse(f.vm.retry())
        assertEquals(started, f.vm.state.value) // both ignored synchronously: nothing was launched
        assertEquals(1, server.takes)
    }

    // -----------------------------------------------------------------------------------------
    // Refusals (useTake.tsx error branch) and quotes the device refuses to send
    // -----------------------------------------------------------------------------------------

    @Test
    fun refusalsMapAsTheWebAndATakeMayBeSentAgain() = runBlocking {
        val server = Server(take = HttpStatusCode.Conflict to """{"error":"price-changed"}""")
        val f = flow(server)
        assertEquals(LiveTradeStartState.QuoteMoved("price-changed"), f.taken(quote()))
        server.take = HttpStatusCode.Conflict to """{"error":"fee-owed-changed"}"""
        assertEquals(LiveTradeStartState.QuoteMoved("fee-owed-changed"), f.taken(quote()))
        server.take = HttpStatusCode.Unauthorized to """{"error":"not-authenticated"}"""
        assertEquals(LiveTradeStartState.SignedOut, f.taken(quote()))
        server.take = HttpStatusCode.Conflict to """{"error":"offer-busy"}"""
        assertEquals(LiveTradeStartState.Refused("offer-busy"), f.taken(quote()))
        assertTrue(f.vault.map.isEmpty())
        server.take = HttpStatusCode.OK to takeAnswer()
        assertTrue(f.taken(quote()) is LiveTradeStartState.Started)
        assertEquals(5, server.takes)
    }

    @Test
    fun aQuoteTheServerWouldRefuseIsNeverSent() = runBlocking {
        val server = Server()
        val f = flow(server)
        assertTrue(f.vm.take(quote(walletId = "w1")))
        assertEquals(LiveTradeStartState.Invalid("bad-wallet"), f.vm.state.value)
        assertTrue(f.vm.take(quote(adSide = "both")))
        assertEquals(LiveTradeStartState.Invalid("bad-side"), f.vm.state.value)
        assertTrue(f.vm.take(quote().copy(fiatCents = BigInteger.valueOf(2_500_001))))
        assertEquals(LiveTradeStartState.Invalid("bad-total"), f.vm.state.value)
        assertTrue(f.vm.take(quote(lien = BigInteger.valueOf(-1))))
        assertEquals(LiveTradeStartState.Invalid("bad-figure"), f.vm.state.value)
        assertEquals(0, server.requests.size)
    }

    @Test
    fun aLienOrOwedFeeLongerThanTheAnswerParserTakesIsNeverSent() = runBlocking {
        val max = BigInteger("9".repeat(30))
        val over = BigInteger.TEN.pow(30) // 31 digits: the server would take it, the answer parser would not
        // 30 digits is the most the answer can carry back, so it is sent and the matching answer locks.
        assertTrue(lockTaken(quote(lien = max, fee = max), dto(lien = max.toString(), buyerFee = max.toString())) is TakeLock.Locked)
        assertTrue(lockTaken(quote(adSide = "buy", lien = max, fee = max), dto(sellerLien = max.toString(), sellerFee = max.toString())) is TakeLock.Locked)
        val server = Server(take = HttpStatusCode.OK to takeAnswer(extra = ""","lienRecoveryAtomic":"$max","buyerFeeOwedAtomic":"$max""""))
        assertTrue(flow(server).taken(quote(lien = max, fee = max)) is LiveTradeStartState.Started)
        assertEquals(1, server.takes)
        // 31 digits, on either figure and either side, is refused before anything is sent.
        val idle = Server()
        val f = flow(idle)
        for (q in listOf(quote(lien = over), quote(fee = over), quote(adSide = "buy", lien = over), quote(adSide = "buy", fee = over))) {
            assertTrue(f.vm.take(q))
            assertEquals(LiveTradeStartState.Invalid("bad-figure"), f.vm.state.value)
        }
        assertEquals(0, idle.requests.size)
    }

    /**
     * Eight taps at once on Dispatchers.Default while the take's answer is held open: the state's
     * compareAndSet lets exactly one through, and exactly one POST /take is sent. Repeated to give the
     * race a chance (with a plain set in take() this fails within a few rounds).
     */
    @Test
    fun concurrentTapsSendExactlyOneTake() = runBlocking {
        repeat(100) { round ->
            val gate = CompletableDeferred<Unit>()
            val server = Server(takeGate = gate)
            val f = flow(server)
            val go = CountDownLatch(1)
            val accepted = withContext(Dispatchers.Default) {
                val taps = List(8) { async { go.await(); f.vm.take(quote()) } }
                go.countDown()
                taps.awaitAll()
            }
            // All taps are in and the take is still held open.
            assertEquals("round $round: $accepted", 1, accepted.count { it })
            assertEquals("round $round", LiveTradeStartState.Taking, f.vm.state.value)
            gate.complete(Unit)
            val end = withTimeout(5_000) { f.vm.state.first { it::class !in busyStates } }
            assertTrue("round $round: $end", end is LiveTradeStartState.Started)
            assertEquals("round $round", 1, server.takes)
            assertEquals("round $round", 1, f.starter.started.size)
        }
    }

    // -----------------------------------------------------------------------------------------
    // The confirmed record in LocalEscrowStore
    // -----------------------------------------------------------------------------------------

    private fun record(role: String = "buyer", lien: String? = null, sellerLien: String? = null, max: String = "200000") = ConfirmedTradeRecord(
        code = CODE, role = role, ownAddress = ADDRESS,
        deal = ConfirmedDealRecord("seller", XMR.toString(), "CAD", RATE.toString(), max),
        lienRecoveryAtomic = lien, sellerLienRecoveryAtomic = sellerLien,
    )

    @Test
    fun theConfirmedRecordIsWriteOnce() = runBlocking {
        val vault = MemoryVault()
        val store = LocalEscrowStore(vault, Dispatchers.Unconfined)
        store.putConfirmed(record())
        store.putConfirmed(record()) // the same again: a no-op
        val e = runCatching { store.putConfirmed(record(max = "300000")) }.exceptionOrNull() as LocalEscrowException
        assertEquals(LocalEscrowException.CONFIRMED_DIFFERS, e.code)
        assertEquals("200000", store.readConfirmed(CODE)!!.deal.maxFiatCents)
        // Its own key: never an escrow record (no escrow address), so the room still holds none.
        assertEquals(setOf(LocalEscrowStore.confirmedKeyOf(CODE)), vault.map.keys)
        assertNull(store.read(CODE))
    }

    @Test
    fun aConfirmedRecordOutOfShapeIsRefusedOrIgnored() = runBlocking {
        val vault = MemoryVault()
        val store = LocalEscrowStore(vault, Dispatchers.Unconfined)
        for (bad in listOf(record(lien = "0"), record(role = "seller", lien = "5"), record(sellerLien = "5"), record(role = "mod"), record(max = "0"))) {
            val e = runCatching { store.putConfirmed(bad) }.exceptionOrNull() as LocalEscrowException
            assertEquals(LocalEscrowException.BAD_RECORD, e.code)
        }
        assertTrue(vault.map.isEmpty())
        // A record copied under another trade's key is none.
        store.putConfirmed(record())
        val other = "ZZ12-CD34-EF56-GH78"
        vault.map[LocalEscrowStore.confirmedKeyOf(other)] = vault.map.getValue(LocalEscrowStore.confirmedKeyOf(CODE))
        assertNull(store.readConfirmed(other))
    }

    @Test
    fun theLiveQuoteIsBehindFlagSecure() {
        assertTrue(liveSecureRoute(DemoRoute.OFFER_QUOTE, liveMode = true) in SENSITIVE_ROUTES)
        assertEquals(DemoRoute.OFFER_QUOTE, liveSecureRoute(DemoRoute.OFFER_QUOTE, liveMode = false))
        assertTrue(liveSecureRoute(DemoRoute.FLEX_OFFER_QUOTE, liveMode = true) in SENSITIVE_ROUTES)
        assertEquals(DemoRoute.FLEX_OFFER_QUOTE, liveSecureRoute(DemoRoute.FLEX_OFFER_QUOTE, liveMode = false))
    }

    // -----------------------------------------------------------------------------------------
    // The graph's one flow: never replaced or cut off mid-step (web quoteKept.ts / useTake `busy`)
    // -----------------------------------------------------------------------------------------

    private class GraphRig(val graph: LiveTradeGraph, val store: LocalEscrowStore, val vault: MemoryVault, val scopes: MutableList<CoroutineScope>)

    private fun graphRig(
        server: Server,
        starter: Starter = Starter(),
        storeRetryMs: Long = 20,
        onStoreLoopExit: suspend () -> Unit = {},
    ): GraphRig {
        val vault = MemoryVault()
        val store = LocalEscrowStore(vault, Dispatchers.Unconfined)
        val scopes = Collections.synchronizedList(mutableListOf<CoroutineScope>())
        val graph = LiveTradeGraph(
            api = server.api,
            events = object : LiveTradeEventSource {
                override val state = MutableStateFlow<X2fStreamState>(X2fStreamState.Connected)
                override val signals = MutableSharedFlow<X2fStreamSignal>(extraBufferCapacity = 16)
                override val resync = MutableStateFlow<X2fStreamSignal.Resync?>(null)
            },
            escrow = DeviceLiveTradeEscrowSource(store),
            chatCodec = UnavailableLiveChatCodec,
            config = LiveTradeConfig("0".repeat(64), FeeWallets("feeWalletPlaceholder", "payrollWalletPlaceholder")),
            payoutPins = PayoutPinStore(PayoutPinStoreTest.FakePinVault(), Dispatchers.Unconfined) { 1L },
            newRoomScope = { CoroutineScope(SupervisorJob() + Dispatchers.Default).also { scopes += it } },
            confirmedStore = store,
            starterOf = { starter },
            storeRetryMs = storeRetryMs,
            onStoreLoopExit = onStoreLoopExit,
        )
        return GraphRig(graph, store, vault, scopes)
    }

    private suspend fun awaitState(vm: LiveTradeStartViewModel, what: String, ok: (LiveTradeStartState) -> Boolean): LiveTradeStartState =
        try {
            withTimeout(5_000) { vm.state.first(ok) }
        } catch (e: Exception) {
            throw AssertionError("timed out waiting for $what; state=${vm.state.value}", e)
        }

    private suspend fun awaitTrue(what: String, ok: () -> Boolean) {
        try {
            withTimeout(5_000) { while (!ok()) kotlinx.coroutines.delay(5) }
        } catch (e: Exception) {
            throw AssertionError("timed out waiting for $what", e)
        }
    }

    @Test
    fun graph_aNewTradeWhileTaking_reShowsTheSameFlow_andSendsNoSecondTake() = runBlocking {
        val gate = CompletableDeferred<Unit>()
        val server = Server(takeGate = gate)
        val rig = graphRig(server)
        val first = rig.graph.openTradeStart()!!
        assertTrue(first.take(quote()))
        awaitTrue("the take sent") { server.takes == 1 }
        // Left through the bottom bar mid-take, back on the quote, Trade again.
        val again = rig.graph.openTradeStart()!!
        val tappedAgain = again.take(quote())
        gate.complete(Unit)
        awaitTrue("the record stored") { rig.vault.map.containsKey(LocalEscrowStore.confirmedKeyOf(CODE)) }
        awaitState(again, "the re-shown flow settles") { !LiveTradeStartViewModel.isBusy(it) }
        assertEquals("one POST /take, never a second", 1, server.takes)
        assertFalse(tappedAgain)
        assertTrue("a flow mid-take is re-shown, never replaced", again === first)
        assertTrue(awaitState(first, "started") { it is LiveTradeStartState.Started } is LiveTradeStartState.Started)
    }

    @Test
    fun graph_aNewTradeWhileHandingOff_reShowsTheSameFlow_aFastTapFromTheRoomsBackSendsNothing() = runBlocking {
        val handoff = CompletableDeferred<Unit>()
        val server = Server()
        val rig = graphRig(server, Starter(gate = handoff))
        val first = rig.graph.openTradeStart()!!
        assertTrue(first.take(quote()))
        awaitState(first, "handing off") { it is LiveTradeStartState.HandingOff }
        assertTrue(rig.graph.openTradeStart() === first)
        assertFalse(first.take(quote()))
        handoff.complete(Unit)
        awaitState(first, "started") { it is LiveTradeStartState.Started }
        assertEquals(1, server.takes)
        // Handed to the room (released): back from the room to the quote, Trade is a new flow, one new take.
        rig.graph.releaseTradeStart()
        val next = rig.graph.openTradeStart()!!
        assertFalse(next === first)
        assertTrue(next.take(quote()))
        awaitState(next, "the new take settles") { !LiveTradeStartViewModel.isBusy(it) }
        assertEquals(2, server.takes)
    }

    @Test
    fun graph_releaseMidTake_letsTheSentTakeFinishAndStoreItsRecord_thenStops() = runBlocking {
        val gate = CompletableDeferred<Unit>()
        val server = Server(takeGate = gate)
        val starter = Starter()
        val rig = graphRig(server, starter)
        val vm = rig.graph.openTradeStart()!!
        assertTrue(vm.take(quote()))
        awaitTrue("the take sent") { server.takes == 1 }
        // A mode switch / session change / back mid-take: the flow is hidden at once ...
        rig.graph.releaseTradeStart()
        assertNull(rig.graph.tradeStart)
        val scope = rig.scopes.single()
        assertTrue("the take in flight is not cancelled", scope.coroutineContext[Job]!!.isActive)
        // ... but the server's answer is still recorded: a trade made on the server always has the device's record.
        gate.complete(Unit)
        awaitTrue("the record stored") { rig.vault.map.containsKey(LocalEscrowStore.confirmedKeyOf(CODE)) }
        awaitTrue("the scope ends after the step") { !scope.coroutineContext[Job]!!.isActive }
        // Nothing new started after the release: no trade-view read, no hand-off, no retry, no take.
        assertEquals(listOf("POST /v1/offers/$OFFER/take"), server.requests.map { "${it.method.value} ${it.url.encodedPath}" })
        assertTrue(starter.started.isEmpty())
        assertFalse(vm.retry())
        assertFalse(vm.take(quote()))
    }

    @Test
    fun graph_releaseWhileResting_cancelsAtOnce() = runBlocking {
        val server = Server(take = HttpStatusCode.Conflict to """{"error":"ad-busy"}""")
        val rig = graphRig(server)
        val vm = rig.graph.openTradeStart()!!
        assertTrue(vm.take(quote()))
        awaitState(vm, "refused") { it is LiveTradeStartState.Refused }
        // A resting flow is replaced by the next Trade, and its scope is cancelled with it.
        val next = rig.graph.openTradeStart()!!
        assertFalse(next === vm)
        // (At once, or the moment the refused take's coroutine has returned: a resting flow sends nothing more.)
        awaitTrue("the resting flow's scope cancelled") { !rig.scopes.first().coroutineContext[Job]!!.isActive }
        assertFalse(vm.take(quote()))
    }

    /** A session key: [account] null is Unresolved (LiveAuthPhase.Unknown), [notSignedIn] is LoggedOut or a login stage. */
    private fun key(
        account: String? = "alice",
        liveMode: Boolean = true,
        server: String = "https://x2f.example",
        signedIn: Boolean = true,
        notSignedIn: Boolean = false,
        attempts: Int = 0,
    ) = LiveSessionKey(
        liveMode, server, signedIn,
        when {
            notSignedIn -> LiveAccount.NotSignedIn
            account == null -> LiveAccount.Unresolved
            else -> LiveAccount.Known(account)
        },
        attempts,
    )

    /** A flow whose take locked but whose record could not be stored (the only copy is in memory). */
    private suspend fun storeFailedFlow(rig: GraphRig): LiveTradeStartViewModel {
        rig.vault.failWrites = true
        val vm = rig.graph.openTradeStart()!!
        assertTrue(vm.take(quote()))
        awaitState(vm, "store failed") { it is LiveTradeStartState.StoreFailed }
        return vm
    }

    @Test
    fun session_unknownThenLoggedOutThenBob_releasesAtThe401_bobInheritsNothing() = runBlocking {
        val rig = graphRig(Server())
        // Cold start with a saved cookie: the account is unresolved. A's flow is open.
        assertFalse(rig.graph.bindSession(key(null)))
        val vm = storeFailedFlow(rig)
        // B opens Sign in: the refresh gets a 401 (LoggedOut), the cookie stays. That is a change at once.
        assertEquals(LiveSessionBinding(dropTradeCode = true, tradeStart = null), rig.graph.rebind(key(null, notSignedIn = true)))
        assertFalse(rig.graph.tradeStart === vm)
        // B signs in: another change, and nothing of A's is shown.
        rig.graph.openTradeStart()
        assertEquals(LiveSessionBinding(dropTradeCode = true, tradeStart = null), rig.graph.rebind(key("bob")))
        // A's unstored record is still kept (never dropped).
        awaitTrue("A's record kept or stored") { rig.graph.unstoredCodes + rig.graph.deadCodes + storedCodes(rig) == setOf(CODE) }
    }

    /**
     * Waits for a released StoreFailed flow's record to be kept by the graph (that runs when the flow's job
     * has completed) and for the graph's own first store of it to have failed (the take's write was one).
     */
    private suspend fun awaitKeptAndTried(rig: GraphRig) {
        awaitTrue("the record kept") { rig.graph.unstoredCodes == setOf(CODE) }
        awaitTrue("the graph's first store attempt failed") { rig.vault.failedWrites.get() >= 2 }
    }

    private fun storedCodes(rig: GraphRig): Set<String> =
        if (rig.vault.map.containsKey(LocalEscrowStore.confirmedKeyOf(CODE))) setOf(CODE) else emptySet()

    @Test
    fun session_aliceThenAnOnboardingStageThenBob_releases() = runBlocking {
        val rig = graphRig(Server())
        assertFalse(rig.graph.bindSession(key("alice")))
        storeFailedFlow(rig)
        // A login or onboarding stage (Terms, a second method, a recovery code, approval) is not signed in.
        for (phase in listOf(
            LiveAuthPhase.LoggedOut, LiveAuthPhase.TermsRequired("v1"), LiveAuthPhase.SecondMethodRequired,
            LiveAuthPhase.RecoveryCodeMissing, LiveAuthPhase.AwaitingApproval("a1", 7, null),
        )) assertEquals(phase.toString(), LiveAccount.NotSignedIn, liveAccountOf(phase))
        assertEquals(LiveAccount.Unresolved, liveAccountOf(LiveAuthPhase.Unknown))
        assertEquals(LiveAccount.Known("alice"), liveAccountOf(LiveAuthPhase.SignedIn(AccountMeDto(tradeTag = "alice"))))
        assertTrue(rig.graph.bindSession(key(notSignedIn = true)))
        assertNull(rig.graph.tradeStart)
        // A recreation on the same stage keeps whatever opened there.
        assertFalse(rig.graph.bindSession(key(notSignedIn = true)))
        rig.graph.openTradeStart()
        assertTrue(rig.graph.bindSession(key("bob")))
        assertNull(rig.graph.tradeStart)
    }

    @Test
    fun session_unknownThenASignInThenBob_releases_evenWhenItsLoggedOutWasNeverSeen() = runBlocking {
        val rig = graphRig(Server())
        // Cold start with A's cookie; the sign-in screen's session check failed (network, 5xx, 429, proof
        // retry), so the account stays unresolved. A's flow is open.
        assertFalse(rig.graph.bindSession(key(null)))
        val vm = storeFailedFlow(rig)
        // B taps sign in (attempt 1). Recomposition may never see the LoggedOut in between: B's account is
        // still a change, and nothing of A's is shown.
        assertEquals(LiveSessionBinding(dropTradeCode = true, tradeStart = null), rig.graph.rebind(key("bob", attempts = 1)))
        assertFalse(rig.graph.tradeStart === vm)
        // Seen through the LoggedOut it passes, it is a change there already, and bob after it another.
        assertFalse(sameLiveSession(key(null), key(null, notSignedIn = true, attempts = 1)))
        assertFalse(sameLiveSession(key(null), key(null, attempts = 1)))
        assertFalse(sameLiveSession(key(null, attempts = 1), key("bob", attempts = 2)))
        // A refresh with no sign-in begun still resolves into the same session (SF1).
        assertTrue(sameLiveSession(key(null, attempts = 1), key("bob", attempts = 1)))
        awaitTrue("A's record kept or stored") { rig.graph.unstoredCodes + rig.graph.deadCodes + storedCodes(rig) == setOf(CODE) }
    }

    @Test
    fun session_aKnownAccountIsRemembered_aliceThenUnknownThenBob_releases() = runBlocking {
        val rig = graphRig(Server())
        assertFalse(rig.graph.bindSession(key("alice")))
        val vm = storeFailedFlow(rig)
        // The phase goes back to Unknown (a refresh starting): still alice's session, the flow stays.
        assertFalse(rig.graph.bindSession(key(null)))
        assertTrue(rig.graph.tradeStart === vm)
        // Bob after that is a change: alice was remembered through the unresolved phase.
        assertTrue(rig.graph.bindSession(key("bob")))
        assertNull(rig.graph.tradeStart)
    }

    @Test
    fun keptRecord_aPermanentStoreRefusal_isHeldNotRetriedForever() = runBlocking {
        val rig = graphRig(Server())
        // Another record is already stored for this code: the take's record is refused CONFIRMED_DIFFERS.
        rig.store.putConfirmed(record(max = "300000"))
        val stored = rig.vault.map.getValue(LocalEscrowStore.confirmedKeyOf(CODE))
        val vm = rig.graph.openTradeStart()!!
        assertTrue(vm.take(quote()))
        val failed = awaitState(vm, "store failed") { it is LiveTradeStartState.StoreFailed } as LiveTradeStartState.StoreFailed
        assertEquals(LocalEscrowException.CONFIRMED_DIFFERS, failed.errorCode)
        rig.graph.releaseTradeStart()
        // Held in memory as refused for good; the loop ends instead of retrying it forever.
        awaitTrue("the record marked refused") { rig.graph.deadCodes == setOf(CODE) && rig.graph.unstoredCodes.isEmpty() }
        assertEquals(stored, rig.vault.map.getValue(LocalEscrowStore.confirmedKeyOf(CODE)))
    }

    @Test
    fun keptRecord_keptWhileTheStoreLoopIsEnding_startsANewLoop() = runBlocking {
        val code2 = "ZZ12-CD34-EF56-GH78"
        val ending = CompletableDeferred<Unit>()
        val proceed = CompletableDeferred<Unit>()
        val first = java.util.concurrent.atomic.AtomicBoolean(true)
        val server = Server()
        // The first loop is held right after it decided to end (everything stored).
        val rig = graphRig(server, onStoreLoopExit = { if (first.getAndSet(false)) { ending.complete(Unit); proceed.await() } })
        rig.vault.failKeys += LocalEscrowStore.confirmedKeyOf(CODE)
        val vm = rig.graph.openTradeStart()!!
        assertTrue(vm.take(quote()))
        awaitState(vm, "store failed") { it is LiveTradeStartState.StoreFailed }
        rig.graph.releaseTradeStart()
        rig.vault.failKeys.clear()
        withTimeout(5_000) { ending.await() }
        assertTrue(rig.vault.map.containsKey(LocalEscrowStore.confirmedKeyOf(CODE)))
        // While that loop ends, a second flow's record is kept: it must start a new loop, not wake the old one.
        server.take = HttpStatusCode.OK to takeAnswer(code = code2)
        rig.vault.failKeys += LocalEscrowStore.confirmedKeyOf(code2)
        val vm2 = rig.graph.openTradeStart()!!
        assertTrue(vm2.take(quote()))
        awaitState(vm2, "store failed") { it is LiveTradeStartState.StoreFailed }
        rig.vault.failKeys.clear()
        rig.graph.releaseTradeStart()
        awaitTrue("the second record stored while the first loop is still ending") {
            rig.vault.map.containsKey(LocalEscrowStore.confirmedKeyOf(code2))
        }
        proceed.complete(Unit)
        Unit
    }

    @Test
    fun keptRecord_openingTheRoom_storesItAgainAtOnce() = runBlocking {
        // A backoff far longer than the test: only the room's trigger can store it in time.
        val rig = graphRig(Server(), storeRetryMs = 600_000)
        storeFailedFlow(rig)
        rig.graph.releaseTradeStart()
        awaitKeptAndTried(rig)
        rig.vault.failWrites = false
        rig.graph.roomFor(CODE)
        awaitTrue("the kept record stored when the room opens") { rig.vault.map.containsKey(LocalEscrowStore.confirmedKeyOf(CODE)) }
        rig.graph.close()
    }

    @Test
    fun graph_sessionServerOrModeChange_leavesNoFlowVisible_aRecreationKeepsIt() = runBlocking {
        val gate = CompletableDeferred<Unit>()
        val server = Server(takeGate = gate)
        val rig = graphRig(server)
        assertEquals(LiveSessionBinding(false, null), rig.graph.rebind(key()))
        val vm = rig.graph.openTradeStart()!!
        assertTrue(vm.take(quote()))
        awaitTrue("the take sent") { server.takes == 1 }
        // An Activity recreation binds the same key: the flow mid-take stays, and the screen rebinds to it
        // (MainActivity applies exactly this binding: keep the trade code, show this flow).
        assertEquals(LiveSessionBinding(dropTradeCode = false, tradeStart = vm), rig.graph.rebind(key()))
        for (changed in listOf(
            key("bob"), // another account signed in here
            key("bob", server = "https://other.example"), // another server
            key(null, server = "https://other.example", signedIn = false), // the session ended
            key(null, liveMode = false, server = "https://other.example", signedIn = false), // demo mode
        )) {
            rig.graph.openTradeStart() // a flow, if one may open, before each change
            assertEquals(changed.toString(), LiveSessionBinding(dropTradeCode = true, tradeStart = null), rig.graph.rebind(changed))
            assertNull(changed.toString(), rig.graph.tradeStart)
        }
        // The first flow's take still finished and stored its record.
        gate.complete(Unit)
        awaitTrue("the record stored") { rig.vault.map.containsKey(LocalEscrowStore.confirmedKeyOf(CODE)) }
    }

    @Test
    fun session_aRefreshIntoTheSameAccount_isNoChange_nullThenAlice() = runBlocking {
        val server = Server()
        val rig = graphRig(server)
        rig.vault.failWrites = true
        // Signed in by cookie, no sign-in seen in this process yet: the account is unknown.
        assertFalse(rig.graph.bindSession(key(null)))
        val vm = rig.graph.openTradeStart()!!
        assertTrue(vm.take(quote()))
        awaitState(vm, "store failed") { it is LiveTradeStartState.StoreFailed }
        // The person opens Sign in and the refresh finds the same account: null -> alice is no change.
        assertFalse(rig.graph.bindSession(key("alice")))
        assertTrue(rig.graph.tradeStart === vm)
        // Back to unknown (the auth phase moved on) and then alice again: still the same session.
        assertFalse(rig.graph.bindSession(key(null)))
        assertFalse(rig.graph.bindSession(key("alice")))
        assertTrue(rig.graph.tradeStart === vm)
        // Only a known account changing to another one is a change.
        assertTrue(rig.graph.bindSession(key("bob")))
        assertNull(rig.graph.tradeStart)
        assertTrue(sameLiveSession(key(null), key("alice")))
        assertFalse(sameLiveSession(key("alice"), key("bob")))
        assertFalse(sameLiveSession(key(null), key(null, signedIn = false)))
    }

    @Test
    fun storeFailed_aNewTradeReShowsTheSameFlow_withItsRetry() = runBlocking {
        val server = Server()
        val rig = graphRig(server)
        rig.vault.failWrites = true
        val vm = rig.graph.openTradeStart()!!
        assertTrue(vm.take(quote()))
        awaitState(vm, "store failed") { it is LiveTradeStartState.StoreFailed }
        // The take locked but its record is only in memory: Trade again shows this flow and its Retry.
        val again = rig.graph.openTradeStart()!!
        assertFalse(again.take(quote()))
        assertEquals(1, server.takes)
        assertTrue("a StoreFailed flow is re-shown, never replaced", again === vm)
        rig.vault.failWrites = false
        assertTrue(vm.retry())
        awaitState(vm, "started") { it is LiveTradeStartState.Started }
        assertTrue(rig.vault.map.containsKey(LocalEscrowStore.confirmedKeyOf(CODE)))
    }

    @Test
    fun storeFailed_released_theGraphKeepsTheOnlyCopy_andStoresItOnceTheStoreTakesIt() = runBlocking {
        val server = Server()
        val rig = graphRig(server)
        rig.vault.failWrites = true
        rig.graph.bindSession(key())
        val vm = rig.graph.openTradeStart()!!
        assertTrue(vm.take(quote()))
        awaitState(vm, "store failed") { it is LiveTradeStartState.StoreFailed }
        // Another account signs in here: the flow is hidden, but the confirmed record is not dropped.
        assertTrue(rig.graph.bindSession(key("bob")))
        assertNull(rig.graph.tradeStart)
        awaitKeptAndTried(rig)
        assertFalse(rig.vault.map.containsKey(LocalEscrowStore.confirmedKeyOf(CODE)))
        // The store recovers: the kept record is stored (the room's escrow then resumes from it).
        rig.vault.failWrites = false
        rig.graph.retryUnstored()
        awaitTrue("the kept record stored") { rig.vault.map.containsKey(LocalEscrowStore.confirmedKeyOf(CODE)) }
        awaitTrue("nothing kept any more") { rig.graph.unstoredCodes.isEmpty() }
        assertEquals(1, server.takes)
    }

    @Test
    fun storeFailed_released_retriesWithBackoff_withoutBeingAsked() = runBlocking {
        val server = Server()
        val rig = graphRig(server)
        rig.vault.failWrites = true
        val vm = rig.graph.openTradeStart()!!
        assertTrue(vm.take(quote()))
        awaitState(vm, "store failed") { it is LiveTradeStartState.StoreFailed }
        rig.graph.releaseTradeStart()
        awaitKeptAndTried(rig)
        rig.vault.failWrites = false // nobody calls retryUnstored: the backoff loop stores it
        awaitTrue("the kept record stored") { rig.vault.map.containsKey(LocalEscrowStore.confirmedKeyOf(CODE)) }
        awaitTrue("nothing kept any more") { rig.graph.unstoredCodes.isEmpty() }
    }

    private fun dto(
        code: String = CODE,
        rate: String = RATE.toString(),
        max: String = "200000",
        lien: String? = null,
        sellerLien: String? = null,
        buyerFee: String? = null,
        sellerFee: String? = null,
    ) = TakeOfferDto(code, rate, "2500000", max, lien, sellerLien, buyerFee, sellerFee)
}
