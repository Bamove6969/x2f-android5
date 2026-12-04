package com.x2f.demo

import com.x2f.demo.core.network.CardMethodDto
import com.x2f.demo.core.network.LienPreviewDto
import com.x2f.demo.core.network.MethodListsDto
import com.x2f.demo.core.network.MethodRowDto
import com.x2f.demo.core.network.OfferCardDto
import com.x2f.demo.core.network.OfferPricingDto
import com.x2f.demo.core.network.PriceDto
import com.x2f.demo.core.network.SiteDto
import com.x2f.demo.core.network.TraderSummaryDto
import com.x2f.demo.core.network.WalletDto
import com.x2f.demo.core.network.X2fApiEndpoints
import com.x2f.demo.core.network.X2fApiException
import com.x2f.demo.core.network.X2fCookieJar
import com.x2f.demo.core.network.X2fSite
import com.x2f.demo.core.state.GiftCardTerms
import com.x2f.demo.core.state.LiveQuoteApi
import com.x2f.demo.core.state.LiveQuoteViewModel
import com.x2f.demo.core.state.PickWallet
import com.x2f.demo.core.state.QuoteLoad
import com.x2f.demo.core.state.QuoteOffer
import com.x2f.demo.core.state.asLiveQuoteApi
import com.x2f.demo.core.state.headlineAtomic
import com.x2f.demo.core.state.isPriceUnavailable
import com.x2f.demo.core.state.marketOf
import com.x2f.demo.core.state.pickWalletsOf
import com.x2f.demo.core.state.pickedWalletOf
import com.x2f.demo.core.state.quoteCopyOf
import com.x2f.demo.core.state.quoteMethodOf
import com.x2f.demo.core.state.quoteSiteOf
import com.x2f.demo.core.state.takePreviewOf
import com.x2f.demo.core.state.takeQuoteProblem
import com.x2f.demo.core.state.takeRefusalText
import com.x2f.demo.core.state.takeRequestOf
import com.x2f.demo.core.state.walletName
import io.ktor.client.engine.mock.MockEngine
import io.ktor.client.engine.mock.respond
import io.ktor.http.HttpHeaders
import io.ktor.http.HttpStatusCode
import io.ktor.http.headersOf
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test
import java.math.BigInteger
import java.util.Collections

/** The live quote screen's rules and its ViewModel (apps/web/src/screens/quote/Quote.tsx and api.ts). */
class LiveQuoteFlowTest {

    private companion object {
        const val OFFER = "8c1f2a3b-4d5e-4f60-8a7b-9c0d1e2f3a4b"
        const val W1 = "0f8b1c2d-3e4f-4a5b-8c6d-7e8f9a0b1c2d"
        const val W2 = "1f8b1c2d-3e4f-4a5b-8c6d-7e8f9a0b1c2d"
        const val W3 = "2f8b1c2d-3e4f-4a5b-8c6d-7e8f9a0b1c2d"
        val ADDRESS = "4" + "A".repeat(94)
    }

    private fun b(v: Long): BigInteger = BigInteger.valueOf(v)
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Unconfined)

    @After
    fun tearDown() = scope.cancel()

    private fun wallet(id: String, usable: Boolean = true, isDefault: Boolean = false, inUse: String? = null, label: String = "", app: String = "feather") =
        WalletDto(id = id, app = app, label = label, address = ADDRESS, addressEnd = "AAAAAA", usableFrom = "2026-12-01T00:00:00.000Z", usable = usable, isDefault = isDefault, inUseByTrade = inUse)

    // --- reads ---------------------------------------------------------------------------------

    @Test
    fun market_readsThePriceStrictly_and503IsNoPrice() {
        val m = marketOf(PriceDto("USD", "33000", 2, "2026-12-01T00:00:00.000Z", "33000"), "USD")
        assertEquals(b(33_000), m.centsPerXmr)
        assertEquals(2, m.exponent)
        for (bad in listOf(PriceDto("EUR", "33000", 2, "t"), PriceDto("USD", "33000", 5, "t"), PriceDto("USD", "3.3", 2, "t"), PriceDto("USD", "0", 2, "t"))) {
            try {
                marketOf(bad, "USD")
                fail(bad.toString())
            } catch (_: IllegalArgumentException) {
            }
        }
        val unavailable = runBlocking {
            runCatching { api(price = HttpStatusCode.ServiceUnavailable to """{"error":"price-unavailable"}""").market.price("USD") }.exceptionOrNull()
        }
        assertTrue(unavailable is X2fApiException && isPriceUnavailable(unavailable))
    }

    @Test
    fun method_nameAndGiftCardFlag_orTheIdWhenNotListed() {
        val lists = MethodListsDto(live = listOf(MethodRowDto("ZELLE", "Zelle", false)), all = listOf(MethodRowDto("AMAZON", "Amazon gift card", true)))
        assertEquals("Zelle", quoteMethodOf(lists, "ZELLE").name)
        assertTrue(quoteMethodOf(lists, "AMAZON").giftCard)
        assertEquals("NOPE", quoteMethodOf(lists, "NOPE").name)
        assertFalse(quoteMethodOf(lists, "NOPE").giftCard)
    }

    @Test
    fun site_emergencyStop_andMinimumTradeSize() {
        assertTrue(quoteSiteOf(SiteDto(tradingPaused = true)).tradingPaused)
        assertFalse(quoteSiteOf(SiteDto()).tradingPaused)
        assertEquals(b(4_000_000_000), quoteSiteOf(SiteDto(minTradeAtomic = "4000000000")).minTradeAtomic)
        // As parseSite: a malformed or above-1-XMR figure is no minimum (the take still checks).
        for (bad in listOf("0", "-1", "1.5", "1000000000001", "01")) assertNull(bad, quoteSiteOf(SiteDto(minTradeAtomic = bad)).minTradeAtomic)
    }

    @Test
    fun wallets_aOneTimeWalletInUseIsNotOffered_theDefaultIsPickedFirst() {
        val list = pickWalletsOf(listOf(wallet(W1), wallet(W2, isDefault = true), wallet(W3, inUse = "AB12-CD34-EF56-GH78")))
        assertEquals(listOf(W1, W2), list.map { it.id })
        assertEquals(W2, pickedWalletOf(list, null)?.id)
        assertEquals(W1, pickedWalletOf(list, W1)?.id)
        // A pick that is no longer offered picks nothing, never another wallet silently.
        assertNull(pickedWalletOf(list, W3))
        assertNull(pickedWalletOf(list.filterNot { it.isDefault }, null))
        // A team member's view (no whole address) fails the read, as the web's.
        try {
            pickWalletsOf(listOf(wallet(W1).copy(address = null)))
            fail("no address")
        } catch (_: IllegalArgumentException) {
        }
        assertEquals("Feather", walletName(list[0]))
        assertEquals("Savings", walletName(list[0].copy(label = "Savings")))
        // toString never names the address.
        assertFalse(list[0].toString().contains(ADDRESS))
    }

    @Test
    fun preview_readsTheTakersSide_andAMissingFigureIsNeverNone() {
        assertEquals(b(5), takePreviewOf("sell", LienPreviewDto(lienRecoveryAtomic = "5", feeOwedAtomic = "7")).lien)
        assertEquals(b(7), takePreviewOf("sell", LienPreviewDto(lienRecoveryAtomic = "5", feeOwedAtomic = "7")).feeOwed)
        assertEquals(b(9), takePreviewOf("buy", LienPreviewDto(lienRecoveryAtomic = "0", sellerLienRecoveryAtomic = "9", feeOwedAtomic = "0")).lien)
        for (bad in listOf(
            LienPreviewDto(lienRecoveryAtomic = "5"), // no owed fee: unknown
            LienPreviewDto(lienRecoveryAtomic = "0", feeOwedAtomic = "01"),
            LienPreviewDto(lienRecoveryAtomic = "-1", feeOwedAtomic = "0"),
        )) {
            try {
                takePreviewOf("sell", bad)
                fail(bad.toString())
            } catch (_: IllegalArgumentException) {
            }
        }
        try {
            takePreviewOf("buy", LienPreviewDto(lienRecoveryAtomic = "0", feeOwedAtomic = "0"))
            fail("a selling taker's preview needs sellerLienRecoveryAtomic")
        } catch (_: IllegalArgumentException) {
        }
    }

    @Test
    fun giftCardTerms_eachSideTicksItsOwn() {
        assertEquals("sender", GiftCardTerms.roleOf("buyer"))
        assertEquals("checker", GiftCardTerms.roleOf("seller"))
        assertFalse(GiftCardTerms.complete("sender", setOf("bought-within-30-days", "full-written-value", "country-currency")))
        assertTrue(GiftCardTerms.complete("sender", setOf("bought-within-30-days", "full-written-value", "country-currency", "check-window")))
        assertTrue(GiftCardTerms.complete("checker", setOf("check-window", "check-before-release", "country-currency")))
    }

    // --- refusals (apps/web/test/quote.test.ts "take refusals") ---------------------------------

    private val offer = QuoteOffer(
        id = OFFER, side = "sell", currency = "USD", posterTag = "satoshi_ghost", posterStage = "graduated", pricingMode = "market",
        marginBps = 0, amountUnit = "fiat", minAtomic = null, maxAtomic = null, minFiatCents = b(5_000), maxFiatCents = b(150_000),
        minTrades = 0, methodId = "ZELLE", adjustBps = 0, tiers = emptyList(), viewerTrades = null,
    )

    private fun refused(body: String): String {
        val e = runBlocking { runCatching { api(take = HttpStatusCode.Conflict to body).offers.take(OFFER, takeRequestOf(takeQuoteFor())) }.exceptionOrNull() }
        return takeRefusalText(e, offer)
    }

    private fun takeQuoteFor() = com.x2f.demo.core.state.TakeQuote(
        offerId = OFFER, adSide = "sell", amountAtomic = b(1_250_000_000_000), centsPerXmr = b(33_000), fiatCents = b(41_250),
        methodId = "ZELLE", currency = "USD", range = com.x2f.demo.core.state.OfferRange("fiat", b(5_000), b(150_000)), giftCard = false,
        lienAccepted = BigInteger.ZERO, feeOwedAccepted = BigInteger.ZERO, walletId = W1, walletAddress = ADDRESS,
    )

    @Test
    fun refusal_starterLimit_namesOnlyTheCallersOwnStage() {
        val msg = refused("""{"error":"starter-limit","stage":"starter","capUsdCents":"20000","otherStage":"building","poster":"graduated"}""")
        assertTrue(msg, msg.contains("Starter"))
        assertTrue(msg, msg.contains("$200"))
        assertFalse(msg, Regex("building|graduated", RegexOption.IGNORE_CASE).containsMatchIn(msg))
        assertFalse(msg.contains("satoshi_ghost"))
        assertTrue(refused("""{"error":"starter-limit","stage":"building"}""").contains("Building"))
        assertFalse(Regex("starter|building|graduated", RegexOption.IGNORE_CASE).containsMatchIn(refused("""{"error":"starter-limit","stage":"graduated"}""")))
        assertEquals(
            "Your account is on Starter limits: at most 3 open trades at once. Finish one first.",
            refused("""{"error":"starter-limit","stage":"starter","maxOpen":3}"""),
        )
        assertEquals("This trade is above a trading limit right now. Try a smaller amount or another offer.", refused("""{"error":"starter-limit"}"""))
    }

    @Test
    fun refusal_accountLimit_notEnoughTrades_andEveryKnownCodeHasItsOwnWords() {
        assertEquals("Your account has a limit of $300 per trade. Try a smaller amount.", refused("""{"error":"account-limit","capUsdCents":"30000","reason":"walked away"}"""))
        assertEquals("Your account has a limit per trade. Try a smaller amount.", refused("""{"error":"account-limit"}"""))
        assertEquals("This offer needs at least 1 completed trade.", takeRefusalText("not-enough-trades", kotlinx.serialization.json.JsonObject(emptyMap()), offer.copy(minTrades = 1)))
        assertEquals("This offer needs at least 5 completed trades.", takeRefusalText("not-enough-trades", kotlinx.serialization.json.JsonObject(emptyMap()), offer.copy(minTrades = 5)))
        val codes = listOf("own-offer", "out-of-range", "not-enough-trades", "trading-hold", "trading-paused", "price-unavailable", "price-changed", "method-unavailable", "wallet-not-ready", "already-waiting", "ad-busy", "offer-busy", "starter-limit")
        val seen = codes.map { refused("""{"error":"$it","stage":"starter"}""") }
        seen.forEach { assertFalse(it, it.contains("!")) }
        assertEquals(codes.size, seen.toSet().size)
        assertEquals("The trade could not start. Try again.", takeRefusalText(IllegalStateException("boom"), offer))
    }

    // --- the ViewModel ---------------------------------------------------------------------------

    private fun card(unit: String = "fiat") = OfferCardDto(
        id = OFFER, poster = TraderSummaryDto(tradeTag = "satoshi_ghost", stage = "graduated"), currency = "USD",
        pricing = OfferPricingDto("market", 0), amountUnit = unit, minFiatCents = "5000", maxFiatCents = "150000",
        minTrades = 0, methods = listOf(CardMethodDto("ZELLE", 0)),
    )

    private inner class FakeApi : LiveQuoteApi {
        var offers = listOf(card())
        var giftCard = false
        var price: () -> PriceDto = { PriceDto("USD", "33000", 2, "2026-12-01T00:00:00.000Z", "33000") }
        var site = SiteDto()
        var wallets = listOf(wallet(W1, isDefault = true), wallet(W2))
        var preview: (String) -> LienPreviewDto = { LienPreviewDto(lienRecoveryAtomic = "0", sellerLienRecoveryAtomic = "0", feeOwedAtomic = "0") }
        val calls: MutableList<String> = Collections.synchronizedList(mutableListOf())
        override suspend fun offers(adSide: String, methodId: String, currency: String): List<OfferCardDto> = offers.also { calls += "offers $adSide $methodId $currency" }
        override suspend fun methods(adSide: String, currency: String) = MethodListsDto(live = listOf(MethodRowDto("ZELLE", "Zelle", giftCard)))
        override suspend fun price(currency: String): PriceDto = price().also { calls += "price" }
        override suspend fun site() = site
        override suspend fun wallets() = wallets.also { calls += "wallets" }
        override suspend fun preview(offerId: String, amountAtomic: String, walletId: String): LienPreviewDto =
            preview(walletId).also { calls += "preview $amountAtomic $walletId" }
    }

    private fun vm(api: FakeApi, adSide: String = "sell", signedIn: Boolean = true) =
        LiveQuoteViewModel(api, adSide, "ZELLE", "USD", OFFER, signedIn, scope, refreshMs = 3_600_000)

    private fun awaitTrue(what: String, ok: () -> Boolean) = runBlocking {
        try {
            withTimeout(5_000) { while (!ok()) delay(5) }
        } catch (e: Exception) {
            throw AssertionError("timed out waiting for $what", e)
        }
    }

    @Test
    fun vm_buyQuoteBoard_aSignedInBuyerGetsAWebIdenticalTakeQuote() {
        val api = FakeApi()
        val vm = vm(api)
        vm.setText("412.50")
        awaitTrue("take quote") { vm.view().takeQuote != null }
        val v = vm.view()
        assertEquals("Zelle", v.methodName)
        assertEquals(W1, v.pickedWallet?.id)
        val q = v.takeQuote!!
        assertNull(takeQuoteProblem(q))
        assertEquals(b(1_250_000_000_000), q.amountAtomic)
        assertEquals(b(41_250), q.fiatCents)
        assertEquals(b(33_000), q.centsPerXmr)
        assertEquals(W1, q.walletId)
        assertEquals(ADDRESS, q.walletAddress)
        // The body is what Quote.tsx startTake + useTake send: the buyer's lien and owed fee, "0" for none.
        val body = takeRequestOf(q)
        assertEquals("0", body.lienRecoveryAtomic)
        assertEquals("0", body.buyerFeeOwedAtomic)
        assertNull(body.sellerLienRecoveryAtomic)
        assertNull(body.giftCardTerms)
        assertTrue(api.calls.contains("offers sell ZELLE USD"))
        assertTrue(api.calls.contains("preview 1250000000000 $W1"))
    }

    @Test
    fun vm_tradeWaitsForThePreview_andAFailedPreviewKeepsItOff() {
        val api = FakeApi()
        api.preview = { throw IllegalStateException("down") }
        val vm = vm(api)
        vm.setText("412.50")
        awaitTrue("preview read") { vm.view().previewFailed }
        assertFalse(vm.view().canTrade)
        assertNull(vm.view().takeQuote)
    }

    @Test
    fun vm_aLienAndOwedFeeShownAreTheFiguresAccepted() {
        val api = FakeApi()
        api.preview = { LienPreviewDto(lienRecoveryAtomic = "100000000000", feeOwedAtomic = "5000000000") }
        val vm = vm(api)
        vm.setText("412.50")
        awaitTrue("take quote") { vm.view().takeQuote != null }
        val q = vm.view().takeQuote!!
        assertEquals(b(100_000_000_000), q.lienAccepted)
        assertEquals(b(5_000_000_000), q.feeOwedAccepted)
        assertEquals("100000000000", takeRequestOf(q).lienRecoveryAtomic)
        assertEquals("5000000000", takeRequestOf(q).buyerFeeOwedAtomic)
    }

    @Test
    fun vm_aSellerWhoOwesLocksTheExtraAndTheOwedFeeOnTop() {
        val api = FakeApi()
        api.preview = { LienPreviewDto(lienRecoveryAtomic = "0", sellerLienRecoveryAtomic = "7", feeOwedAtomic = "3") }
        val vm = vm(api, adSide = "buy")
        vm.setText("1.25")
        awaitTrue("take quote") { vm.view().takeQuote != null }
        val v = vm.view()
        assertEquals(b(1_250_000_000_010), headlineAtomic(quoteCopyOf("buy"), v.ok!!, v.preview))
        val body = takeRequestOf(v.takeQuote!!)
        assertEquals("7", body.sellerLienRecoveryAtomic)
        assertEquals("3", body.sellerFeeOwedAtomic)
        assertNull(body.lienRecoveryAtomic)
    }

    @Test
    fun vm_emergencyStop_minimumTradeSize_andGiftCardTerms_gateTrade() {
        val paused = FakeApi().apply { site = SiteDto(tradingPaused = true) }
        val a = vm(paused)
        a.setText("412.50")
        awaitTrue("site") { a.state.value.site.tradingPaused && a.view().ok != null }
        assertFalse(a.view().canTrade)
        assertNull(a.view().takeQuote)

        val min = FakeApi().apply { site = SiteDto(minTradeAtomic = "1000000000000") }
        val m = vm(min)
        m.setText("100")
        awaitTrue("below min") { m.view().quote is com.x2f.demo.core.state.Quote.BelowMin }
        assertNull(m.view().takeQuote)

        val gift = FakeApi().apply { giftCard = true }
        val g = vm(gift)
        g.setText("412.50")
        awaitTrue("method") { g.view().giftCard && g.view().previewKey != null && g.view().preview != null }
        assertNull("terms not ticked", g.view().takeQuote)
        GiftCardTerms.TERMS.getValue("sender").forEach { g.setGiftTicked(it.first, true) }
        val q = g.view().takeQuote
        assertNotNull(q)
        assertEquals("gift-card-terms-unsigned-1", takeRequestOf(q!!).giftCardTerms)
    }

    @Test
    fun vm_signedOut_readsNoWallets_andNeverBuildsATake() {
        val api = FakeApi()
        val vm = vm(api, signedIn = false)
        vm.setText("412.50")
        awaitTrue("quote") { vm.view().ok != null }
        assertTrue(vm.view().canTrade) // Trade goes to log in first (LiveTradeStartNav LogIn)
        assertNull(vm.view().takeQuote)
        assertFalse(api.calls.contains("wallets"))
        assertTrue(api.calls.none { it.startsWith("preview") })
    }

    @Test
    fun vm_noUsableWallet_isAddAWallet_andTheOfferGoneIsSaid() {
        val none = FakeApi().apply { wallets = listOf(wallet(W1, usable = false)) }
        val a = vm(none)
        awaitTrue("wallets") { a.state.value.wallets is QuoteLoad.Ready }
        assertTrue(a.view().noWallet)
        assertEquals(1, a.view().waiting)

        val gone = FakeApi().apply { offers = emptyList() }
        val g = vm(gone)
        awaitTrue("offer") { g.state.value.offer is QuoteLoad.Ready }
        assertNull((g.state.value.offer as QuoteLoad.Ready).value)
    }

    @Test
    fun vm_aMovedPrice_readsThePriceAndThePreviewAgain_forAFreshTap() {
        val api = FakeApi()
        var cents = 33_000L
        api.price = { PriceDto("USD", cents.toString(), 2, "2026-12-01T00:00:00.000Z", null) }
        val vm = vm(api)
        vm.setText("412.50")
        awaitTrue("take quote") { vm.view().takeQuote != null }
        val before = api.calls.count { it.startsWith("preview") }
        cents = 34_000L
        vm.takeRefused("price-changed")
        awaitTrue("new price") { vm.view().takeQuote?.centsPerXmr == b(34_000) }
        assertEquals("The price moved. Check the new total and tap Trade again.", vm.state.value.refusal)
        assertTrue(api.calls.count { it.startsWith("preview") } > before)
        // The amount typed stays; the XMR it buys moves with the price.
        assertEquals(com.x2f.demo.core.state.atomicForFiat(b(41_250), b(34_000)), vm.view().takeQuote!!.amountAtomic)
    }

    @Test
    fun vm_switchUnit_carriesTheExactAmount_andMaxFillsTheLargestTrade() {
        val api = FakeApi()
        val vm = vm(api)
        vm.setText("412.50")
        awaitTrue("ok") { vm.view().ok != null }
        vm.switchUnit()
        assertEquals("xmr", vm.state.value.unit)
        assertEquals("1.250000", vm.state.value.text)
        vm.switchUnit()
        assertEquals("412.50", vm.state.value.text)
        vm.max()
        assertEquals("1500.00", vm.state.value.text)
        assertEquals(b(150_000), vm.view().ok!!.fiatCents)
    }

    @Test
    fun vm_feedDown_isPriceUnavailable_andTradeOff() {
        val api = FakeApi()
        api.price = { throw IllegalStateException("503") }
        val vm = vm(api)
        vm.setText("412.50")
        awaitTrue("market") { vm.state.value.market is QuoteLoad.Ready }
        assertEquals(com.x2f.demo.core.state.Quote.PriceUnavailable, vm.view().quote)
        assertFalse(vm.view().canTrade)
    }

    @Test
    fun endpoints_readThePriceMethodsSiteAndPreview_asTheContractNamesThem() = runBlocking {
        val api = api().asLiveQuoteApi()
        val price = api.price("USD")
        assertEquals("33000", price.centsPerXmr)
        assertTrue(api.methods("sell", "USD").live.first().giftCard == false)
        assertEquals("4000000000", api.site().minTradeAtomic)
        assertEquals("5", api.preview(OFFER, "1", W1).feeOwedAtomic)
        val cards = api.offers("sell", "ZELLE", "USD")
        assertEquals("satoshi_ghost", cards.single().poster.tradeTag)
    }

    @Test
    fun route_liveQuoteIsSensitive_andAMarketplaceRoute_neverBlockedAsDemoEscrow() {
        assertTrue(com.x2f.demo.model.DemoRoute.LIVE_QUOTE in com.x2f.demo.core.security.SENSITIVE_ROUTES)
        assertEquals(com.x2f.demo.model.DemoSection.MARKETPLACE, com.x2f.demo.model.DemoRoute.LIVE_QUOTE.section)
        assertEquals(
            com.x2f.demo.core.state.EscrowRouteGate.Show,
            com.x2f.demo.core.state.escrowRouteGateOf(com.x2f.demo.model.DemoRoute.LIVE_QUOTE, liveMode = true),
        )
    }

    @Test
    fun requote_aMovedQuoteOrRefusalGoesBackToTheQuoteWithItsCode() {
        assertEquals("price-changed", com.x2f.demo.core.state.requoteCodeOf(com.x2f.demo.core.state.LiveTradeStartState.QuoteMoved("price-changed")))
        assertEquals("ad-busy", com.x2f.demo.core.state.requoteCodeOf(com.x2f.demo.core.state.LiveTradeStartState.Refused("ad-busy")))
        assertNull(com.x2f.demo.core.state.requoteCodeOf(com.x2f.demo.core.state.LiveTradeStartState.Ready))
        // A refusal that is not a moved figure is shown on the quote but reads nothing again.
        val api = FakeApi()
        val vm = vm(api)
        vm.setText("412.50")
        awaitTrue("take quote") { vm.view().takeQuote != null }
        val prices = api.calls.count { it == "price" }
        vm.takeRefused("ad-busy")
        assertEquals("Someone is already taking this offer for that amount. Try again in a few minutes.", vm.state.value.refusal)
        assertEquals(prices, api.calls.count { it == "price" })
        vm.close()
    }

    private val requests: MutableList<String> = Collections.synchronizedList(mutableListOf())

    private fun api(
        price: Pair<HttpStatusCode, String> = HttpStatusCode.OK to """{"currency":"USD","centsPerXmr":"33000","exponent":2,"at":"2026-12-01T00:00:00.000Z","usdCentsPerXmr":"33000"}""",
        take: Pair<HttpStatusCode, String> = HttpStatusCode.Conflict to """{"error":"price-changed"}""",
    ) = X2fApiEndpoints(
        trader = X2fSite(baseUrlProvider = { "https://x2f.example" }),
        engine = MockEngine { req ->
            requests += "${req.method.value} ${req.url.encodedPath}?${req.url.encodedQuery}"
            val (status, body) = when (req.url.encodedPath) {
                "/v1/price" -> price
                "/v1/methods" -> HttpStatusCode.OK to """{"live":[{"id":"ZELLE","name":"Zelle","giftCard":false}],"all":[]}"""
                "/v1/site" -> HttpStatusCode.OK to """{"banner":null,"tradingPaused":false,"maintenance":null,"minTradeAtomic":"4000000000"}"""
                "/v1/account/liens/preview" -> HttpStatusCode.OK to """{"lienRecoveryAtomic":"0","feeOwedAtomic":"5"}"""
                "/v1/offers" -> HttpStatusCode.OK to """[{"id":"$OFFER","poster":{"tradeTag":"satoshi_ghost","completedTrades":3,"online":true,"lastSeenAt":null,"typicalMinutes":null,"positivePct":null,"badges":[],"stage":"graduated"},"currency":"USD","rate":"33000","pricing":{"mode":"market","marginBps":0},"amountUnit":"fiat","minAtomic":null,"maxAtomic":null,"minFiatCents":"5000","maxFiatCents":"150000","minTrades":null,"tiers":[],"methods":[{"methodId":"ZELLE","adjustBps":0}]}]"""
                "/v1/offers/$OFFER/take" -> take
                else -> HttpStatusCode.NotFound to """{"error":"not-found"}"""
            }
            respond(body, status, headersOf(HttpHeaders.ContentType, "application/json"))
        },
        cookies = X2fCookieJar(),
    )
}
