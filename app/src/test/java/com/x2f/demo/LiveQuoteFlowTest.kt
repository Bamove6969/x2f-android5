package com.x2f.demo

import com.x2f.demo.core.network.CardMethodDto
import com.x2f.demo.core.network.LienPreviewDto
import com.x2f.demo.core.network.MethodListsDto
import com.x2f.demo.core.network.MethodRowDto
import com.x2f.demo.core.network.OfferCardDto
import com.x2f.demo.core.network.OfferPricingDto
import com.x2f.demo.core.network.PriceDto
import com.x2f.demo.core.network.TraderSummaryDto
import com.x2f.demo.core.network.WalletDto
import com.x2f.demo.core.network.X2fApiEndpoints
import com.x2f.demo.core.network.X2fApiException
import com.x2f.demo.core.network.X2fCookieJar
import com.x2f.demo.core.network.X2fSite
import com.x2f.demo.core.state.GiftCardTerms
import com.x2f.demo.core.state.ADDRESS_SWAPPED
import com.x2f.demo.core.state.QuoteDraft
import com.x2f.demo.core.state.TradeGate
import com.x2f.demo.core.state.canTrade
import com.x2f.demo.core.state.checkedWalletsOf
import com.x2f.demo.core.state.WALLET_RECORDS_RESET_FAILED
import kotlinx.coroutines.asCoroutineDispatcher
import com.x2f.demo.core.state.WALLET_RECORDS_RESET_CONFIRM
import com.x2f.demo.core.state.WALLET_RECORDS_UNREADABLE
import com.x2f.demo.core.state.liveQuoteActive
import com.x2f.demo.core.state.liveQuoteTargetKept
import com.x2f.demo.core.security.WalletRecordStore
import com.x2f.demo.core.security.WalletRecordVault
import com.x2f.demo.core.security.RecordCheck
import com.x2f.demo.core.security.WalletRecords
import com.x2f.demo.core.security.WalletRecordsUnreadable
import com.x2f.demo.core.network.X2fJson
import com.x2f.demo.model.DemoRoute
import kotlinx.coroutines.CompletableDeferred
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.jsonObject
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
import org.junit.Assert.assertSame
import org.junit.Assert.assertThrows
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
        const val NOW = 1_764_547_200_000L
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
        val t = "2026-12-01T00:00:00.000Z"
        for (bad in listOf(
            PriceDto("EUR", "33000", 2, t), PriceDto("USD", "33000", 5, t), PriceDto("USD", "3.3", 2, t), PriceDto("USD", "0", 2, t),
            // api.ts: `at` must read as a time.
            PriceDto("USD", "33000", 2, "garbage"), PriceDto("USD", "33000", 2, ""),
        )) {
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
        fun site(json: String) = quoteSiteOf(Json.parseToJsonElement(json))
        assertTrue(site("""{"tradingPaused":true}""").tradingPaused)
        assertFalse(site("{}").tradingPaused)
        assertEquals(b(4_000_000_000), site("""{"minTradeAtomic":"4000000000"}""").minTradeAtomic)
        // As parseSite: a malformed or above-1-XMR figure is no minimum (the take still checks).
        for (bad in listOf("0", "-1", "1.5", "1000000000001", "01")) assertNull(bad, site("""{"minTradeAtomic":"$bad"}""").minTradeAtomic)
        // Field by field: one bad field never hides another (a number for the minimum, a bad banner).
        val mixed = site("""{"tradingPaused":true,"minTradeAtomic":4000000000,"banner":7,"maintenance":"x"}""")
        assertTrue(mixed.tradingPaused)
        assertNull(mixed.minTradeAtomic)
        assertTrue(site("""{"tradingPaused":true,"minTradeAtomic":null}""").tradingPaused)
        // Only a JSON true pauses (`r.tradingPaused === true`): a string is off.
        assertFalse(site("""{"tradingPaused":"true"}""").tradingPaused)
        assertFalse(site("[]").tradingPaused)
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
    fun preview_aBuyersLienAbsentOrNull_isUnknown_neverNone() {
        // Decoded as the API sends it (X2fJson coerces input values): absent or null must not read as "0".
        for (json in listOf("""{"feeOwedAtomic":"0"}""", """{"lienRecoveryAtomic":null,"feeOwedAtomic":"0"}""")) {
            val dto = X2fJson.decodeFromString(LienPreviewDto.serializer(), json)
            assertNull(json, dto.lienRecoveryAtomic)
            try {
                takePreviewOf("sell", dto)
                fail(json)
            } catch (_: IllegalArgumentException) {
            }
        }
        val zero = X2fJson.decodeFromString(LienPreviewDto.serializer(), """{"lienRecoveryAtomic":"0","feeOwedAtomic":"0"}""")
        assertEquals(BigInteger.ZERO, takePreviewOf("sell", zero).lien)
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
        var site: JsonElement = Json.parseToJsonElement("{}")
        var wallets = listOf(wallet(W1, isDefault = true), wallet(W2))
        var preview: suspend (String) -> LienPreviewDto = { LienPreviewDto(lienRecoveryAtomic = "0", sellerLienRecoveryAtomic = "0", feeOwedAtomic = "0") }
        val calls: MutableList<String> = Collections.synchronizedList(mutableListOf())
        override suspend fun offers(adSide: String, methodId: String, currency: String): List<OfferCardDto> = offers.also { calls += "offers $adSide $methodId $currency" }
        override suspend fun methods(adSide: String, currency: String) = MethodListsDto(live = listOf(MethodRowDto("ZELLE", "Zelle", giftCard)))
        override suspend fun price(currency: String): PriceDto = price().also { calls += "price" }
        override suspend fun site() = site.also { calls += "site" }
        override suspend fun wallets() = wallets.also { calls += "wallets" }
        override suspend fun preview(offerId: String, amountAtomic: String, walletId: String): LienPreviewDto =
            preview(walletId).also { calls += "preview $amountAtomic $walletId" }
        var onBlock: suspend (String) -> Unit = {}
        var onBlockNote: suspend (String, String) -> Unit = { _, _ -> }
        override suspend fun block(tradeTag: String) {
            calls += "block $tradeTag"
            onBlock(tradeTag)
        }
        override suspend fun blockNote(tradeTag: String, text: String) {
            calls += "note $tradeTag $text"
            onBlockNote(tradeTag, text)
        }
    }

    /** Records answering every check with [check] (a fake WalletRecords). */
    private fun recordsOf(check: RecordCheck) = object : WalletRecords {
        override suspend fun check(): RecordCheck = check
        override suspend fun resetUnreadable(): Boolean = false
    }

    private fun vm(
        api: FakeApi,
        adSide: String = "sell",
        signedIn: Boolean = true,
        records: WalletRecords = recordsOf(RecordCheck { _, _ -> true }),
        scope: CoroutineScope = this.scope,
        refreshMs: Long = 3_600_000,
        siteRefreshMs: Long = 3_600_000,
        draft: QuoteDraft? = null,
        pendingTakes: com.x2f.demo.core.state.PendingTakes = com.x2f.demo.core.state.NoPendingTakes,
        now: () -> Long = { NOW },
        reviews: com.x2f.demo.core.state.ReviewApi = com.x2f.demo.core.state.NoReviews,
    ) = LiveQuoteViewModel(api, adSide, "ZELLE", "USD", OFFER, signedIn, records, scope, refreshMs, siteRefreshMs, draft, pendingTakes, now, reviews)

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
        val paused = FakeApi().apply { site = Json.parseToJsonElement("""{"tradingPaused":true}""") }
        val a = vm(paused)
        a.setText("412.50")
        awaitTrue("site") { a.state.value.site.tradingPaused && a.view().ok != null }
        assertFalse(a.view().canTrade)
        assertNull(a.view().takeQuote)

        val min = FakeApi().apply { site = Json.parseToJsonElement("""{"minTradeAtomic":"1000000000000"}""") }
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

        // A card the web's parsers refuse is not quoted with a default: the offer reads as not loaded.
        val bad = FakeApi().apply { offers = listOf(card().copy(pricing = null)) }
        val x = vm(bad)
        awaitTrue("offer refused") { x.state.value.offer is QuoteLoad.Failed }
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
        assertEquals("The price moved. Check the new total and tap Trade again.", vm.view().refusal)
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
        assertEquals(b(4_000_000_000), quoteSiteOf(api.site()).minTradeAtomic)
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
        assertEquals("Someone is already taking this offer for that amount. Try again in a few minutes.", vm.view().refusal)
        assertEquals(prices, api.calls.count { it == "price" })
        vm.close()
    }

    // --- PR #37 review: device wallet records, the quote's lifetime, the preview key, the gate -----------

    private class MemVault : WalletRecordVault {
        val map = java.util.concurrent.ConcurrentHashMap<String, String>()
        @Volatile var failReads = false
        @Volatile var failWrites = false
        /** Throws [WalletRecordsUnreadable] on read while set (what the Keystore adapter does for an undecryptable entry). */
        @Volatile var undecryptable = false
        val reads = java.util.concurrent.atomic.AtomicInteger()
        /** The thread each read, write and remove ran on. */
        val threads: MutableList<String> = java.util.Collections.synchronizedList(mutableListOf())
        var fail: Boolean
            get() = failReads && failWrites
            set(v) { failReads = v; failWrites = v }
        override fun read(key: String): String? {
            threads += Thread.currentThread().name
            reads.incrementAndGet()
            if (failReads) error("keystore")
            if (undecryptable && map.containsKey(key)) throw WalletRecordsUnreadable("wallet records undecryptable")
            return map[key]
        }
        override fun write(key: String, value: String) {
            threads += Thread.currentThread().name
            if (failWrites) error("keystore")
            map[key] = value
        }
        override fun remove(key: String) {
            threads += Thread.currentThread().name
            if (failWrites) error("keystore")
            map.remove(key)
        }
    }

    private fun addr(body: Char, end: String) = "4" + body.toString().repeat(95 - 1 - end.length) + end

    /** A store whose vault work runs on [io] (Unconfined unless a test names one). */
    private fun storeOf(vault: MemVault, pins: com.x2f.demo.core.security.PayoutPinStore? = null, io: kotlinx.coroutines.CoroutineDispatcher = Dispatchers.Unconfined) =
        WalletRecordStore(vault, pins, io)

    @Test
    fun walletRecords_aRecordedIdWithAnotherAddress_orALookAlikeEnding_isASwap() = runBlocking {
        val vault = MemVault()
        val pins = com.x2f.demo.core.security.PayoutPinStore(PayoutPinStoreTest.FakePinVault(), Dispatchers.Unconfined) { 1L }
        val store = storeOf(vault, pins)
        val mine = addr('B', "XYZ123")
        store.recordTypedAddress(W1, mine)
        val c = store.check()
        assertTrue(c.matchesRecord(W1, mine))
        // The id was recorded here with another address: a swap.
        assertFalse(c.matchesRecord(W1, addr('C', "QWE789")))
        // Any id, the same last 6 as an address typed here, different in full: a look-alike.
        assertFalse(c.matchesRecord(W2, addr('C', "XYZ123")))
        // Another ending, under an id never recorded here: still trusted (added elsewhere), as on the web.
        assertTrue(c.matchesRecord(W2, addr('C', "QWE789")))
        // A staged add (no id yet) counts for the look-alike check too.
        store.recordStagedAddress(addr('D', "QQQ999"))
        assertFalse(store.check().matchesRecord(W3, addr('E', "QQQ999")))
        // Typing an address here pins it as the person's own payout (web pinTypedPayout).
        assertTrue(pins.isPinned(mine))
        // Kept in the vault (Keystore in production): a new store over it knows them, and never names them in toString.
        val again = storeOf(vault)
        assertFalse(again.check().matchesRecord(W1, addr('C', "QWE789")))
        assertFalse(again.toString().contains("XYZ123"))
        assertFalse(again.check().toString().contains("XYZ123"))
        // The vault failing: no answer at all, never "no records" (fails closed), and not "unreadable" for good.
        vault.fail = true
        val e = runCatching { store.check() }.exceptionOrNull()
        assertTrue(e != null && e !is WalletRecordsUnreadable)
    }

    @Test
    fun walletRecords_oneVaultReadPerCheck_andTheVaultWorkRunsOnTheIoDispatcher() = runBlocking {
        val io = java.util.concurrent.Executors.newSingleThreadExecutor { r -> Thread(r, "records-io") }
        try {
            val vault = MemVault()
            val store = storeOf(vault, io = io.asCoroutineDispatcher())
            store.recordTypedAddress(W1, addr('B', "XYZ123"))
            store.recordStagedAddress(addr('D', "QQQ999"))
            vault.reads.set(0)
            val check = store.check()
            val listed = pickWalletsOf(listOf(wallet(W1), wallet(W2), wallet(W3)))
            checkedWalletsOf(listed, check)
            assertEquals(1, vault.reads.get())
            assertTrue(vault.threads.toString(), vault.threads.isNotEmpty() && vault.threads.all { it.startsWith("records-io") })
        } finally {
            io.shutdown()
        }
    }

    @Test
    fun walletRecords_aNewStoreWhoseReadThrows_failsTheWallets_andTrustsNoLookAlike() = runBlocking {
        val vault = MemVault()
        storeOf(vault).recordTypedAddress(W3, addr('B', ADDRESS.takeLast(6)))
        // A new process: the vault read throws. The look-alike of the address typed here is not trusted...
        vault.failReads = true
        val fresh = storeOf(vault)
        assertTrue(runCatching { fresh.check() }.isFailure)
        // ...and the quote's wallets fail, so there is no take; no reset is offered for a read failing for now.
        val vm = vm(FakeApi(), records = fresh)
        vm.setText("412.50")
        awaitTrue("wallets failed") { vm.state.value.wallets == QuoteLoad.Failed }
        assertNull(vm.view().takeQuote)
        assertFalse(vm.view().addressSwapped)
        assertFalse(vm.state.value.walletRecordsUnreadable)
        // A reset is refused (it throws, nothing is removed): the records may be readable again later.
        assertTrue(runCatching { fresh.resetUnreadable() }.isFailure)
        vm.close()
        vault.failReads = false
        assertTrue(vault.map.containsKey(WalletRecordStore.KEY))
    }

    @Test
    fun walletRecords_unreadableForGood_ownMessage_tradeOffUntilAConfirmedReset_thenTrustedAsElsewhere() = runBlocking {
        val vault = MemVault()
        val lookAlike = addr('B', ADDRESS.takeLast(6))
        storeOf(vault).recordTypedAddress(W3, lookAlike)
        // The entry can never be decrypted again (a lost Keystore key): its own state, not "try again".
        vault.undecryptable = true
        val store = storeOf(vault)
        assertThrows(WalletRecordsUnreadable::class.java) { runBlocking { store.check() } }
        val vm = vm(FakeApi(), records = store)
        vm.setText("412.50")
        awaitTrue("wallets failed") { vm.state.value.wallets == QuoteLoad.Failed }
        assertTrue(vm.state.value.walletRecordsUnreadable)
        assertNull(vm.view().takeQuote)
        assertTrue(WALLET_RECORDS_UNREADABLE.contains("Trade stays off"))
        assertTrue(WALLET_RECORDS_RESET_CONFIRM.contains("added on another device"))
        // Still off with nothing confirmed; the person confirms the reset: the wallets are read again and
        // trusted as wallets added elsewhere are (the look-alike of the lost record is no longer caught).
        assertTrue(vault.map.containsKey(WalletRecordStore.KEY))
        vm.resetWalletRecords()
        awaitTrue("wallets ready") { vm.state.value.wallets is QuoteLoad.Ready }
        assertFalse(vm.state.value.walletRecordsUnreadable)
        assertFalse(vault.map.containsKey(WalletRecordStore.KEY))
        assertTrue(storeOf(vault).check().matchesRecord(W1, ADDRESS))
        awaitTrue("take quote") { vm.view().takeQuote != null }
        vm.close()
    }

    @Test
    fun walletRecords_aCorruptEntry_isUnreadable_andNoAddressReachesTheError() = runBlocking {
        val vault = MemVault()
        val secret = addr('Z', "SECRET")
        // Valid JSON text, wrong shape: the decoder's message would quote it, addresses and all.
        vault.map[WalletRecordStore.KEY] = """{"ids":["$secret"],"staged":"$secret"}"""
        val store = storeOf(vault)
        val e = runCatching { store.check() }.exceptionOrNull()
        assertTrue(e is WalletRecordsUnreadable)
        assertNull(e!!.cause)
        assertFalse(e.stackTraceToString().contains("SECRET"))
        assertFalse(e.stackTraceToString().contains(secret))
        vault.map[WalletRecordStore.KEY] = "not json $secret"
        val e2 = runCatching { storeOf(vault).check() }.exceptionOrNull()!!
        assertTrue(e2 is WalletRecordsUnreadable)
        assertFalse(e2.stackTraceToString().contains("SECRET"))
        // A corrupt entry is unreadable for good: the confirmed reset clears it.
        assertTrue(storeOf(vault).resetUnreadable())
        assertFalse(vault.map.containsKey(WalletRecordStore.KEY))
    }

    @Test
    fun walletRecords_anAddressTypedWhileTheReadFails_winsOverTheVaultsOldEntryForThatId() = runBlocking {
        val vault = MemVault()
        val old = addr('B', "XYZ123")
        storeOf(vault).recordTypedAddress(W1, old)
        // The person types another address for W1 while the vault cannot be read: kept in memory only.
        val store = storeOf(vault)
        vault.failReads = true
        val typedNow = addr('C', "QWE789")
        assertTrue(runCatching { store.recordTypedAddress(W1, typedNow) }.isFailure)
        // Reads work again: a list naming W1 with the vault's old address is a swap (memory first, as the web).
        vault.failReads = false
        val c = store.check()
        assertFalse(c.matchesRecord(W1, old))
        assertTrue(c.matchesRecord(W1, typedNow))
    }

    @Test
    fun walletRecords_aStagedAddressTypedWhileTheReadFails_stillCatchesItsLookAlike() = runBlocking {
        val vault = MemVault()
        storeOf(vault).recordTypedAddress(W1, addr('B', "XYZ123"))
        val store = storeOf(vault)
        vault.failReads = true
        val staged = addr('D', "QQQ999")
        assertTrue(runCatching { store.recordStagedAddress(staged) }.isFailure)
        vault.failReads = false
        val c = store.check()
        assertFalse(c.matchesRecord(W3, addr('E', "QQQ999")))
        assertTrue(c.matchesRecord(W3, staged))
    }

    /** Records whose check and reset answer as told, counting the resets asked of them. */
    private class ScriptedRecords : WalletRecords {
        @Volatile var unreadable = false
        @Volatile var resetFails = false
        val resets = java.util.concurrent.atomic.AtomicInteger()
        override suspend fun check(): RecordCheck {
            if (unreadable) throw WalletRecordsUnreadable("wallet records undecryptable")
            return RecordCheck { _, _ -> true }
        }
        override suspend fun resetUnreadable(): Boolean {
            resets.incrementAndGet()
            if (resetFails) error("keystore")
            unreadable = false
            return true
        }
    }

    @Test
    fun vm_theResetIsAskedOnlyWhileUnreadable_andAFailedResetSaysSoUntilAReloadWorks() = runBlocking {
        val records = ScriptedRecords()
        val vm = vm(FakeApi(), records = records, scope = CoroutineScope(SupervisorJob() + Dispatchers.Default))
        awaitTrue("wallets") { vm.state.value.wallets is QuoteLoad.Ready }
        // Readable: the quote never asks the store to reset (its own guard aside).
        vm.resetWalletRecords()
        delay(50)
        assertEquals(0, records.resets.get())
        vm.close()

        records.unreadable = true
        records.resetFails = true
        val vm2 = vm(FakeApi(), records = records, scope = CoroutineScope(SupervisorJob() + Dispatchers.Default))
        awaitTrue("unreadable") { vm2.state.value.walletRecordsUnreadable }
        vm2.resetWalletRecords()
        awaitTrue("reset failed") { vm2.state.value.walletRecordsResetFailed }
        assertEquals(1, records.resets.get())
        assertEquals(QuoteLoad.Failed, vm2.state.value.wallets)
        assertTrue(WALLET_RECORDS_RESET_FAILED.contains("could not be reset"))
        records.resetFails = false
        vm2.resetWalletRecords()
        awaitTrue("wallets ready") { vm2.state.value.wallets is QuoteLoad.Ready }
        assertFalse(vm2.state.value.walletRecordsResetFailed)
        assertFalse(vm2.state.value.walletRecordsUnreadable)
        vm2.close()
    }

    @Test
    fun walletRecords_aResetNeverClearsReadableRecords() = runBlocking {
        val vault = MemVault()
        val store = storeOf(vault)
        store.recordTypedAddress(W1, addr('B', "XYZ123"))
        val before = vault.map.toMap()
        assertFalse(store.resetUnreadable())
        assertEquals(before, vault.map)
        // The VM offers it only in the unreadable state: a readable store's quote never calls it.
        val vm = vm(FakeApi(), records = store)
        awaitTrue("wallets") { vm.state.value.wallets is QuoteLoad.Ready }
        vm.resetWalletRecords()
        assertEquals(before, vault.map)
        // Addresses typed in this process survive a reset of the unreadable entry, and are written back.
        vault.undecryptable = true
        val mem = storeOf(vault)
        runCatching { mem.recordTypedAddress(W2, addr('C', "QWE789")) }
        assertTrue(mem.resetUnreadable())
        vault.undecryptable = false
        assertFalse(mem.check().matchesRecord(W3, addr('D', "QWE789")))
        assertFalse(storeOf(vault).check().matchesRecord(W3, addr('D', "QWE789")))
        vm.close()
    }

    @Test
    fun walletRecords_aRecordDuringAFailingRead_leavesTheEarlierRecordsIntact() = runBlocking {
        val vault = MemVault()
        val first = addr('B', "XYZ123")
        storeOf(vault).recordTypedAddress(W1, first)
        val before = vault.map.toMap()
        // The read fails while another address is recorded: nothing is written, and the caller is told.
        vault.failReads = true
        val store = storeOf(vault)
        assertThrows(Exception::class.java) { runBlocking { store.recordTypedAddress(W2, addr('C', "QWE789")) } }
        assertThrows(Exception::class.java) { runBlocking { store.recordStagedAddress(addr('D', "QQQ999")) } }
        assertEquals(before, vault.map)
        // Read back later, the earlier record still guards W1 and its ending.
        vault.failReads = false
        val later = storeOf(vault).check()
        assertFalse(later.matchesRecord(W1, addr('C', "QWE789")))
        assertFalse(later.matchesRecord(W2, addr('C', "XYZ123")))
        // A failed write is surfaced too.
        vault.failWrites = true
        assertThrows(Exception::class.java) { runBlocking { storeOf(vault).recordTypedAddress(W3, addr('E', "RTY456")) } }
        assertEquals(before, vault.map)
    }

    @Test
    fun wallets_aSwappedWalletIsNeverOffered_orPickedAsTheDefault() {
        val records = RecordCheck { id, address -> !(id == W1 && address == ADDRESS) }
        val listed = pickWalletsOf(listOf(wallet(W1, isDefault = true), wallet(W2)))
        val checked = checkedWalletsOf(listed, records)
        assertEquals(listOf(W2), checked.listed.map { it.id })
        assertTrue(checked.addressSwapped)
        assertFalse(checkedWalletsOf(listed, RecordCheck { _, _ -> true }).addressSwapped)

        val api = FakeApi()
        val vm = vm(api, records = recordsOf(records))
        vm.setText("412.50")
        awaitTrue("wallets") { vm.state.value.wallets is QuoteLoad.Ready }
        val v = vm.view()
        assertEquals(listOf(W2), v.usable.map { it.id })
        assertTrue(v.addressSwapped)
        // The default was the swapped one: nothing is picked for the person, so no take.
        assertNull(v.pickedWallet)
        assertNull(v.takeQuote)
        vm.pickWallet(W1)
        assertNull(vm.view().pickedWallet)
        assertTrue(ADDRESS_SWAPPED.contains("different address"))
    }

    @Test
    fun vm_close_cancelsItsWholeScope_thePriceAndSiteLoopsStop() {
        val api = FakeApi()
        val own = CoroutineScope(SupervisorJob() + Dispatchers.Default)
        val vm = vm(api, scope = own, refreshMs = 10, siteRefreshMs = 10)
        awaitTrue("both loops running") { api.calls.count { it == "price" } >= 3 && api.calls.count { it == "site" } >= 3 }
        // The site is read again on its own (the shell's 60 s re-read): an emergency stop shows without a reload.
        api.site = Json.parseToJsonElement("""{"tradingPaused":true}""")
        awaitTrue("site re-read") { vm.state.value.site.tradingPaused }
        vm.close()
        assertFalse(own.coroutineContext[kotlinx.coroutines.Job]!!.isActive)
        val prices = api.calls.count { it == "price" }
        val sites = api.calls.count { it == "site" }
        Thread.sleep(150)
        assertEquals("no price read after close", prices, api.calls.count { it == "price" })
        assertEquals("no site read after close", sites, api.calls.count { it == "site" })
    }

    @Test
    fun vm_aNewAmount_readsItsOwnPreview_andAStalePreviewIsNeverAccepted() {
        val api = FakeApi()
        val second = CompletableDeferred<Unit>()
        var asked = 0
        api.preview = {
            asked++
            if (asked > 1) second.await()
            LienPreviewDto(lienRecoveryAtomic = "0", feeOwedAtomic = "0")
        }
        val vm = vm(api)
        vm.setText("412.50")
        awaitTrue("take quote") { vm.view().takeQuote != null }
        vm.setText("100.00")
        // The preview key holds the amount: the new amount asks its own preview ...
        awaitTrue("a second preview asked") { asked == 2 }
        // ... and until it answers, the previous amount's read is not accepted for this one.
        assertNull(vm.view().takeQuote)
        assertFalse(vm.view().canTrade)
        second.complete(Unit)
        awaitTrue("the new amount's take") { vm.view().takeQuote?.amountAtomic == b(303_030_303_030) }
        assertTrue(api.calls.contains("preview 303030303030 $W1"))
    }

    private fun gate(
        ok: com.x2f.demo.core.state.Quote.Ok?,
        wallet: PickWallet? = pickWalletsOf(listOf(wallet(W1))).single(),
        lien: BigInteger? = BigInteger.ZERO,
        fee: BigInteger? = BigInteger.ZERO,
    ) = TradeGate(
        tradingPaused = false, ok = ok, giftCard = false, giftTermsOk = true, signedIn = true,
        pickedWallet = wallet, lienAccepted = lien, feeOwedAccepted = fee,
    )

    @Test
    fun canTrade_eachUnknownFigureOrMissingWalletKeepsTradeOff_onItsOwn() {
        val ok = com.x2f.demo.core.state.quote(offer, com.x2f.demo.core.state.MarketNow(b(33_000), 2, null), "412.50", "fiat")
            as com.x2f.demo.core.state.Quote.Ok
        assertTrue(canTrade(gate(ok)))
        assertFalse("lien unknown", canTrade(gate(ok, lien = null)))
        assertFalse("owed fee unknown", canTrade(gate(ok, fee = null)))
        assertFalse("no wallet picked", canTrade(gate(ok, wallet = null)))
        assertFalse("no quote", canTrade(gate(null)))
        assertNull(com.x2f.demo.core.state.takeQuoteOf(offer, gate(ok, lien = null)))
        assertNull(com.x2f.demo.core.state.takeQuoteOf(offer, gate(ok, fee = null)))
        assertNull(com.x2f.demo.core.state.takeQuoteOf(offer, gate(ok, wallet = null)))
    }

    @Test
    fun lifetime_theTargetLivesWhileTheQuoteIsStacked_theLoopsOnlyWhileItOrItsStartIsOnTop() {
        val quoteOnTop = listOf(DemoRoute.BROWSE, DemoRoute.LIVE_QUOTE)
        val startOnTop = quoteOnTop + DemoRoute.LIVE_TRADE_START
        val roomOnTop = quoteOnTop + DemoRoute.TRADE_ROOM
        assertTrue(liveQuoteActive(quoteOnTop, liveMode = true))
        // The start needs the quote for takeRefused.
        assertTrue(liveQuoteActive(startOnTop, liveMode = true))
        // Behind the room (after a hand-off) the quote is kept but nothing polls.
        assertFalse(liveQuoteActive(roomOnTop, liveMode = true))
        assertTrue(liveQuoteTargetKept(roomOnTop))
        // Back from the quote (or a root): the target is cleared.
        assertFalse(liveQuoteTargetKept(listOf(DemoRoute.BROWSE)))
        assertFalse(liveQuoteActive(listOf(DemoRoute.BROWSE), liveMode = true))
        assertFalse(liveQuoteActive(quoteOnTop, liveMode = false))
    }

    @Test
    fun draft_theTypedAmountAndThePickSurviveARecreation_forThisOfferOnly() {
        val api = FakeApi()
        val vm = vm(api, draft = QuoteDraft(OFFER, "412.50", "fiat", W2))
        assertEquals("412.50", vm.state.value.text)
        assertEquals(W2, vm.state.value.picked)
        awaitTrue("take quote") { vm.view().takeQuote != null }
        assertEquals(W2, vm.view().takeQuote!!.walletId)
        assertEquals(QuoteDraft(OFFER, "412.50", "fiat", W2), vm.draft())
        val other = vm(FakeApi(), draft = QuoteDraft("another-offer", "9", "xmr", W2))
        assertEquals("", other.state.value.text)
        assertNull(other.state.value.picked)
        val badUnit = vm(FakeApi(), draft = QuoteDraft(OFFER, "1", "sats", null))
        assertEquals("fiat", badUnit.state.value.unit)
    }

    // --- the pending take (pendingTake.ts, Quote.tsx resumeHref / resume effect) -------------------

    /** An in-memory vault (the Keystore's place) shared by every quote that uses it, as across process death. */
    private class MemTakeVault : com.x2f.demo.core.state.PendingTakeVault {
        val map = java.util.concurrent.ConcurrentHashMap<String, String>()
        override fun read(key: String): String? = map[key]
        override fun write(key: String, value: String) { map[key] = value }
        override fun remove(key: String) { map.remove(key) }
    }

    private fun takes(v: MemTakeVault) = com.x2f.demo.core.state.VaultPendingTakes(v, Dispatchers.Unconfined)

    /** Sends a signed-out quote for [text] away (Trade signed out) and answers the draft it hands on. */
    private fun sentAway(vault: MemTakeVault, text: String = "412.50", api: FakeApi = FakeApi()): QuoteDraft {
        val out = CompletableDeferred<QuoteDraft>()
        val vm = vm(api, signedIn = false, pendingTakes = takes(vault))
        vm.setText(text)
        vm.sendAway { out.complete(it) }
        return runBlocking { withTimeout(5_000) { out.await() } }
    }

    @Test
    fun pending_tradeSignedOut_recordsTheOfferAndAmount_andTheDraftCarriesTheNonce_notTheSameQuote() {
        val vault = MemTakeVault()
        val d = sentAway(vault)
        assertEquals(OFFER, d.offerId)
        assertEquals("412.50", d.text)
        assertEquals(32, d.resume!!.length)
        val stored = vault.map[com.x2f.demo.core.state.PENDING_TAKE_KEY]!!
        assertTrue(stored.contains("\"offerId\":\"$OFFER\""))
        assertTrue(stored.contains("\"nonce\":\"${d.resume}\""))
        assertTrue(stored.contains("\"expiresAt\":${NOW + com.x2f.demo.core.state.PENDING_TAKE_MS}"))
        // No address, no wallet in the marker.
        assertFalse(stored.contains(ADDRESS))
        assertFalse(stored.contains(W1))
    }

    @Test
    fun pending_backSignedIn_withOneUsableWallet_reShowsTheQuote_picksIt_andNeverTakes() {
        val vault = MemTakeVault()
        val d = sentAway(vault)
        val api = FakeApi()
        api.wallets = listOf(wallet(W2), wallet(W1, usable = false))
        // A fresh view model from the saved draft, as after a log in (or process death on the way).
        val vm = vm(api, draft = d, pendingTakes = takes(vault))
        awaitTrue("back") { vm.state.value.back }
        assertEquals(W2, vm.state.value.picked)
        assertTrue(vm.view().backLine)
        assertNull(vm.state.value.resume)
        assertNull(vm.draft().resume)
        assertNull("the marker counts once", vault.map[com.x2f.demo.core.state.PENDING_TAKE_KEY])
        // Nothing is taken: the quote only offers Trade again, at the price now.
        assertTrue(api.calls.none { it.startsWith("take") })
        awaitTrue("take quote") { vm.view().takeQuote != null }
        assertEquals(W2, vm.view().takeQuote!!.walletId)
    }

    @Test
    fun pending_resume_reChecksTheWalletsAgainstThisDevicesRecords_aSwappedOneIsNeverPicked() {
        val vault = MemTakeVault()
        val d = sentAway(vault)
        val api = FakeApi()
        api.wallets = listOf(wallet(W1, isDefault = true), wallet(W2))
        // W1 names another address than the one typed here (a swap or a look-alike): dropped before the pick.
        val vm = vm(api, draft = d, pendingTakes = takes(vault), records = recordsOf(RecordCheck { id, _ -> id != W1 }))
        awaitTrue("back") { vm.state.value.back }
        assertEquals(W2, vm.state.value.picked)
        assertTrue(vm.view().addressSwapped)
        assertTrue(vm.view().usable.none { it.id == W1 })
    }

    @Test
    fun pending_resume_withTwoUsableWallets_picksNothingForThem() {
        val vault = MemTakeVault()
        val d = sentAway(vault)
        val vm = vm(FakeApi(), draft = d, pendingTakes = takes(vault))
        awaitTrue("back") { vm.state.value.back }
        assertNull(vm.state.value.picked)
    }

    @Test
    fun pending_aChangedAmount_orAnotherNonce_isAPlainQuote_andTheMarkerIsStillCleared() {
        val vault = MemTakeVault()
        val d = sentAway(vault)
        val vm = vm(FakeApi(), draft = d.copy(text = "412.51"), pendingTakes = takes(vault))
        awaitTrue("read") { vault.map.isEmpty() }
        awaitTrue("wallets") { vm.state.value.wallets is QuoteLoad.Ready }
        assertFalse(vm.state.value.back)
        val vault2 = MemTakeVault()
        val d2 = sentAway(vault2)
        val crafted = vm(FakeApi(), draft = d2.copy(resume = "0".repeat(32)), pendingTakes = takes(vault2))
        awaitTrue("read") { vault2.map.isEmpty() }
        assertFalse(crafted.state.value.back)
    }

    @Test
    fun pending_afterThirtyMinutes_isAPlainQuote() {
        val vault = MemTakeVault()
        val d = sentAway(vault)
        val vm = vm(FakeApi(), draft = d, pendingTakes = takes(vault), now = { NOW + com.x2f.demo.core.state.PENDING_TAKE_MS })
        awaitTrue("read") { vault.map.isEmpty() }
        assertFalse(vm.state.value.back)
    }

    @Test
    fun pending_isReadOnlySignedIn_andOnlyOnceTheWalletsAndTheQuoteStand() {
        val vault = MemTakeVault()
        val d = sentAway(vault)
        // Still signed out (back without logging in): the marker waits.
        val out = vm(FakeApi(), signedIn = false, draft = d, pendingTakes = takes(vault))
        awaitTrue("market") { out.state.value.market is QuoteLoad.Ready && out.state.value.offer is QuoteLoad.Ready }
        assertNotNull(vault.map[com.x2f.demo.core.state.PENDING_TAKE_KEY])
        assertEquals(d.resume, out.draft().resume)
        // The wallets cannot be read: nothing is read either.
        val api = FakeApi()
        api.wallets = listOf(wallet(W1).copy(address = null))
        val failed = vm(api, draft = d, pendingTakes = takes(vault))
        awaitTrue("wallets") { failed.state.value.wallets is QuoteLoad.Failed }
        assertNotNull(vault.map[com.x2f.demo.core.state.PENDING_TAKE_KEY])
        assertFalse(failed.state.value.back)
        // The price is down (no quote): nothing is read.
        val down = FakeApi()
        down.price = { throw IllegalStateException("503") }
        down.offers = emptyList()
        val gone = vm(down, draft = d, pendingTakes = takes(vault))
        awaitTrue("wallets") { gone.state.value.wallets is QuoteLoad.Ready && gone.state.value.offer is QuoteLoad.Ready }
        assertNotNull(vault.map[com.x2f.demo.core.state.PENDING_TAKE_KEY])
    }

    @Test
    fun pending_aRefusalHidesTheBackLine() {
        val vault = MemTakeVault()
        val vm = vm(FakeApi(), draft = sentAway(vault), pendingTakes = takes(vault))
        awaitTrue("back") { vm.state.value.back }
        vm.takeRefused("price-changed")
        assertFalse(vm.view().backLine)
    }

    // --- Block <poster> (BlockAction.tsx, Quote.tsx blockedPoster) ---------------------------------

    @Test
    fun block_asksFirst_thenBlocks_andTradeStaysOffForThisOffer_acrossARecreation() {
        val api = FakeApi()
        val vm = vm(api)
        vm.setText("412.50")
        awaitTrue("take quote") { vm.view().takeQuote != null }
        vm.block("")
        assertTrue("never without the question", api.calls.none { it.startsWith("block") })
        vm.askBlock()
        vm.block("  ")
        awaitTrue("done") { vm.state.value.block is com.x2f.demo.core.state.BlockUi.Done }
        assertEquals(com.x2f.demo.core.state.BlockUi.Done(noteFailed = false), vm.state.value.block)
        assertTrue(api.calls.contains("block satoshi_ghost"))
        assertTrue("a blank note is not sent", api.calls.none { it.startsWith("note") })
        assertTrue(vm.state.value.blockedPoster)
        assertFalse(vm.view().canTrade)
        assertNull(vm.view().takeQuote)
        val again = vm(FakeApi(), draft = vm.draft())
        again.setText("412.50")
        awaitTrue("quote") { again.view().ok != null && again.view().pickedWallet != null }
        assertFalse(again.view().canTrade)
    }

    @Test
    fun block_aFailedNote_stillBlocks_andSaysTheNoteWasNotSaved() {
        val api = FakeApi()
        api.onBlockNote = { _, _ -> throw IllegalStateException("500") }
        val vm = vm(api)
        awaitTrue("offer") { vm.view().offer != null }
        vm.askBlock()
        vm.block("scammer")
        awaitTrue("done") { vm.state.value.block is com.x2f.demo.core.state.BlockUi.Done }
        assertEquals(com.x2f.demo.core.state.BlockUi.Done(noteFailed = true), vm.state.value.block)
        assertTrue(api.calls.contains("note satoshi_ghost scammer"))
        assertTrue(vm.state.value.blockedPoster)
    }

    @Test
    fun block_aRefusal_orAFailure_leavesTheOfferTakeable() {
        for ((status, want) in listOf(404 to com.x2f.demo.core.state.BlockUi.Refused, 400 to com.x2f.demo.core.state.BlockUi.Refused, 500 to com.x2f.demo.core.state.BlockUi.Failed)) {
            val api = FakeApi()
            api.onBlock = { throw AddWalletTest.refusal(status, "x") }
            val vm = vm(api)
            awaitTrue("offer") { vm.view().offer != null }
            vm.askBlock()
            vm.block("")
            awaitTrue("answer") { vm.state.value.block == want }
            assertFalse(vm.state.value.blockedPoster)
        }
        assertFalse(com.x2f.demo.core.state.blockRefused(IllegalStateException("network")))
    }

    @Test
    fun block_isOfferedOnlyToASignedInTraderForSomeoneElsesOffer() {
        assertTrue(com.x2f.demo.core.state.blockOffered(true, "me", "satoshi_ghost"))
        assertFalse(com.x2f.demo.core.state.blockOffered(false, "me", "satoshi_ghost"))
        assertFalse(com.x2f.demo.core.state.blockOffered(true, null, "satoshi_ghost"))
        assertFalse(com.x2f.demo.core.state.blockOffered(true, "satoshi_ghost", "satoshi_ghost"))
    }

    @Test
    fun block_endpoints_postTheTradeTag_andPutTheNote() = runBlocking {
        val api = api().asLiveQuoteApi()
        api.block("satoshi_ghost")
        api.blockNote("satoshi_ghost", "why")
        api.blockNote("satoshi_ghost", " ")
        assertTrue(requests.contains("POST /v1/account/blocks?"))
        assertTrue(requests.contains("PUT /v1/account/blocks/satoshi_ghost/note?"))
        assertTrue(bodies.contains("""{"tradeTag":"satoshi_ghost"}"""))
        assertTrue(bodies.contains("""{"note":"why"}"""))
        assertTrue(bodies.contains("""{"note":null}"""))
    }

    @Test
    fun signIn_twoQuotesInTheStack_returnsToTheTopOne() {
        // Review of #45 (nit, mutant R12): lastIndexOf, not indexOf.
        val quote = com.x2f.demo.model.DemoRoute.LIVE_QUOTE
        val browse = com.x2f.demo.model.DemoRoute.BROWSE
        val start = com.x2f.demo.model.DemoRoute.LIVE_TRADE_START
        val login = com.x2f.demo.model.DemoRoute.LOGIN
        assertEquals(
            listOf(browse, quote, start, quote),
            com.x2f.demo.core.state.backStackAfterSignIn(listOf(browse, quote, start, quote, login)),
        )
    }

    @Test
    fun sendAway_inTheAppsScope_stillHandsOnWhenTheQuoteIsClosedFirst() = runBlocking {
        val gate = kotlinx.coroutines.CompletableDeferred<Unit>()
        val takes = object : com.x2f.demo.core.state.PendingTakes {
            override suspend fun remember(p: com.x2f.demo.core.state.PendingTake, now: Long): String? {
                gate.await()
                return "nonce-1"
            }
            override suspend fun claim(p: com.x2f.demo.core.state.PendingTake, resumeNonce: String, now: Long) = false
        }
        val quoteScope = CoroutineScope(kotlinx.coroutines.SupervisorJob() + Dispatchers.Unconfined)
        val appScope = CoroutineScope(kotlinx.coroutines.SupervisorJob() + Dispatchers.Unconfined)
        val vm = vm(FakeApi(), signedIn = false, scope = quoteScope, pendingTakes = takes)
        vm.setText("412.50")
        val sent = mutableListOf<QuoteDraft>()
        vm.sendAway(appScope) { sent += it }
        vm.close()
        gate.complete(Unit)
        assertEquals("nonce-1", sent.single().resume)
        assertEquals("412.50", sent.single().text)
        // In the quote's own scope (the default), a closed quote sends nothing on: why the app passes its own.
        val gate2 = kotlinx.coroutines.CompletableDeferred<Unit>()
        val takes2 = object : com.x2f.demo.core.state.PendingTakes {
            override suspend fun remember(p: com.x2f.demo.core.state.PendingTake, now: Long): String? = gate2.await().let { "n" }
            override suspend fun claim(p: com.x2f.demo.core.state.PendingTake, resumeNonce: String, now: Long) = false
        }
        val vm2 = vm(FakeApi(), signedIn = false, scope = CoroutineScope(kotlinx.coroutines.SupervisorJob() + Dispatchers.Unconfined), pendingTakes = takes2)
        val sent2 = mutableListOf<QuoteDraft>()
        vm2.sendAway { sent2 += it }
        vm2.close()
        gate2.complete(Unit)
        assertTrue(sent2.isEmpty())
    }

    @Test
    fun draft_keepsBackAcrossARecreation_asStringsOnly() {
        val d = QuoteDraft(OFFER, "412.50", "fiat", W1, "n1", blockedPoster = true, back = true)
        val fields = com.x2f.demo.core.state.quoteDraftFields(d)
        assertEquals(d, com.x2f.demo.core.state.quoteDraftOf(fields))
        assertEquals(d.copy(back = false), com.x2f.demo.core.state.quoteDraftOf(fields.take(6)))
        assertFalse(fields.any { it == ADDRESS })
        val vm = vm(FakeApi(), draft = d.copy(resume = null))
        assertTrue(vm.state.value.back)
        assertTrue(vm.draft().back)
        assertFalse(vm(FakeApi(), draft = d.copy(resume = null, back = false)).state.value.back)
    }

    @Test
    fun signIn_returnsToTheQuoteItLeft_elseBrowse() {
        val r = com.x2f.demo.model.DemoRoute.entries
        val quote = com.x2f.demo.model.DemoRoute.LIVE_QUOTE
        val browse = com.x2f.demo.model.DemoRoute.BROWSE
        val login = com.x2f.demo.model.DemoRoute.LOGIN
        assertEquals(listOf(browse, quote), com.x2f.demo.core.state.backStackAfterSignIn(listOf(browse, quote, login, com.x2f.demo.model.DemoRoute.RECOVERY_CODE)))
        assertEquals(listOf(browse), com.x2f.demo.core.state.backStackAfterSignIn(listOf(com.x2f.demo.model.DemoRoute.LANDING, login)))
        assertTrue(r.isNotEmpty())
    }

    // --- the take's refusals on the quote: CantDoThat and the rate-first sheet (Quote.tsx) -----------------

    /** A review API whose pending list is [lists] in turn (the last one repeats); every rating and skip works. */
    private class Reviews(vararg lists: List<com.x2f.demo.core.state.PendingReview>) : com.x2f.demo.core.state.ReviewApi {
        val left = ArrayDeque(lists.toList())
        val calls: MutableList<String> = Collections.synchronizedList(mutableListOf())
        override suspend fun pending() = (if (left.size > 1) left.removeFirst() else left.firstOrNull().orEmpty()).also { calls += "pending" }
        override suspend fun ratedSide(code: String): String? = "seller"
        override suspend fun review(code: String, input: com.x2f.demo.core.state.ReviewInput) {
            calls += "review $code"
        }
        override suspend fun skip(code: String) {
            calls += "skip $code"
        }
    }

    private val t1 = listOf(com.x2f.demo.core.state.PendingReview("T1", "alice", null))

    /** A quote ready to take, Trade tapped. */
    private fun tapped(api: FakeApi = FakeApi(), reviews: com.x2f.demo.core.state.ReviewApi = com.x2f.demo.core.state.NoReviews, draft: QuoteDraft? = null): LiveQuoteViewModel {
        val vm = vm(api, reviews = reviews, draft = draft)
        vm.setText("412.50")
        awaitTrue("quote") { vm.view().ok != null && (draft?.blockedPoster == true || vm.view().takeQuote != null) }
        vm.tapTrade()
        return vm
    }

    @Test
    fun refusal_aRuleOpensCantDoThat_untilClosed_thenItsLineStaysInline() {
        val vm = tapped()
        vm.takeRefused("lien")
        val v = vm.view()
        assertEquals("lien", v.cantDo)
        assertTrue(v.cantDoOpen)
        assertNull("inline only once the popup is closed", v.inlineRefusal)
        assertEquals(com.x2f.demo.core.state.CantDoSheet("This trade can't start", v.refusal!!, "lien", banNotice = true), v.cantDoSheet)
        assertFalse(v.rateFirstOpen)
        vm.closeCantDo()
        assertNull(vm.view().cantDoSheet)
        assertEquals(v.refusal, vm.view().inlineRefusal)
        // The same refusal again is a new error: its popup opens again.
        vm.takeRefused("lien")
        assertTrue(vm.view().cantDoOpen)
        assertNotNull(vm.view().cantDoSheet)
        // Quote.tsx `setText`: a new amount leaves it shown (its popup too) until the next take.
        vm.setText("400")
        assertEquals(v.refusal, vm.view().refusal)
        assertNotNull(vm.view().cantDoSheet)
        vm.closeCantDo()
        awaitTrue("the new amount's take") { vm.view().takeQuote?.fiatCents == b(40_000) }
        assertEquals(v.refusal, vm.view().inlineRefusal)
        // useTake.tsx `take`: the take clears it.
        assertNotNull(vm.tapTrade())
        assertNull(vm.view().refusal)
        assertNull(vm.view().inlineRefusal)
    }

    @Test
    fun refusal_aTapThatTakesNothing_leavesTheRefusal() {
        // Signed out, Trade hands back no take (log in first): the refusal stays, as useTake.tsx's signed-out branch.
        val vm = vm(FakeApi(), signedIn = false)
        vm.setText("412.50")
        awaitTrue("quote") { vm.view().ok != null }
        vm.takeRefused("ad-busy")
        assertNull(vm.tapTrade())
        assertNotNull(vm.view().inlineRefusal)
    }

    @Test
    fun rateFirst_aNewAmountLeavesTheSheetOpen_andItsRatingThenSaysThePriceMoved() {
        val reviews = Reviews(t1, emptyList())
        val vm = tapped(reviews = reviews)
        vm.takeRefused("review-pending")
        val sheet = vm.state.value.rateFirst!!
        vm.setText("400")
        assertSame("the same sheet, still open", sheet, vm.state.value.rateFirst)
        assertTrue(vm.view().rateFirstOpen)
        awaitTrue("the new amount's quote") { vm.view().ok?.fiatCents == b(40_000) }
        sheet.setStars(5)
        sheet.submit()
        assertTrue(reviews.calls.contains("review T1"))
        assertFalse(vm.state.value.retake)
        assertEquals(com.x2f.demo.core.state.PRICE_MOVED, vm.view().inlineRefusal)
        assertNull(vm.consumeRetake())
    }

    @Test
    fun refusal_aTradeBanCarriesItsReason_andTheSheetTakesTheBansTitle() {
        val vm = tapped()
        vm.takeRefused("trade-ban", Json.parseToJsonElement("""{"reasonCode":"abuse","until":null,"walletAddress":"4x"}""").jsonObject)
        val sheet = vm.view().cantDoSheet!!
        assertEquals("You can't trade right now", sheet.shownTitle)
        assertEquals("Your account is permanently banned from trading. Reason: Abuse of other traders. Trades you already started carry on.", sheet.body)
        assertFalse(vm.state.value.error!!.extra.containsKey("walletAddress"))
    }

    @Test
    fun refusal_aFaultOrAMovedPrice_isInlineAtOnce() {
        val vm = tapped()
        vm.takeRefused("ad-busy")
        assertNull(vm.view().cantDo)
        assertFalse(vm.view().cantDoOpen)
        assertNull(vm.view().cantDoSheet)
        assertEquals("Someone is already taking this offer for that amount. Try again in a few minutes.", vm.view().inlineRefusal)
        vm.takeRefused("network")
        assertEquals("The trade could not start. Try again.", vm.view().inlineRefusal)
        assertFalse("the back line waits while a refusal shows", vm.view().backLine)
    }

    @Test
    fun rateFirst_aReviewPendingRefusal_opensTheSheet_andClosingItLeavesTheInlineLine() {
        val reviews = Reviews(t1)
        val vm = tapped(reviews = reviews)
        vm.takeRefused("review-pending")
        val v = vm.view()
        assertTrue(v.rateFirstOpen)
        assertNull("no CantDoThat over the sheet", v.cantDoSheet)
        val sheet = vm.state.value.rateFirst!!
        assertEquals("T1", sheet.shownCard()!!.code)
        vm.closeCantDo()
        assertNull(vm.state.value.rateFirst)
        assertFalse(vm.view().rateFirstOpen)
        assertEquals(com.x2f.demo.core.state.RateFirstCopy.INLINE, vm.view().inlineRefusal)
        // The closed sheet's work never lands.
        sheet.skipCard()
        assertTrue(reviews.calls.none { it.startsWith("skip") })
    }

    @Test
    fun rateFirst_aListEmptyFromTheStart_takesNothing_andLeavesTheLine() {
        val vm = tapped(reviews = Reviews(emptyList()))
        vm.takeRefused("review-pending")
        assertFalse(vm.view().rateFirstOpen)
        assertNull(vm.state.value.rateFirst)
        assertFalse(vm.state.value.retake)
        assertEquals(com.x2f.demo.core.state.RateFirstCopy.INLINE, vm.view().inlineRefusal)
    }

    @Test
    fun rateFirst_skippedAlone_clearsTheLine_andTakesNothing() {
        val vm = tapped(reviews = Reviews(t1, emptyList()))
        vm.takeRefused("review-pending")
        vm.state.value.rateFirst!!.skipCard()
        assertNull(vm.state.value.error)
        assertNull(vm.view().inlineRefusal)
        assertFalse(vm.state.value.retake)
        assertNull(vm.consumeRetake())
    }

    @Test
    fun rateFirst_aRatingAtTheQuoteTapped_takesAgainOnce() {
        val reviews = Reviews(t1, emptyList())
        val vm = tapped(reviews = reviews)
        val first = vm.view().takeQuote!!
        vm.takeRefused("review-pending")
        val sheet = vm.state.value.rateFirst!!
        sheet.setStars(5)
        sheet.submit()
        assertTrue(reviews.calls.contains("review T1"))
        assertTrue(vm.state.value.retake)
        assertNull(vm.state.value.error)
        assertFalse(vm.view().rateFirstOpen)
        assertEquals(first, vm.consumeRetake())
        assertNull("once", vm.consumeRetake())
    }

    @Test
    fun rateFirst_aRatingAfterThePriceMoved_takesNothing_andSaysThePriceMoved() {
        val api = FakeApi()
        val vm = tapped(api, reviews = Reviews(t1, emptyList()))
        vm.takeRefused("review-pending")
        api.price = { PriceDto("USD", "34000", 2, "2026-12-01T00:01:00.000Z", "34000") }
        vm.refreshMarket()
        awaitTrue("new price") { vm.view().ok?.rate == b(34_000) }
        val sheet = vm.state.value.rateFirst!!
        sheet.setStars(4)
        sheet.submit()
        assertFalse(vm.state.value.retake)
        assertEquals(com.x2f.demo.core.state.PRICE_MOVED, vm.view().inlineRefusal)
        assertNull(vm.view().cantDoSheet)
        assertNull(vm.consumeRetake())
    }

    /** A rating at the quote tapped: the retake is set and waits for the screen ([LiveQuoteViewModel.consumeRetake]). */
    private fun retakePending(api: FakeApi): Pair<LiveQuoteViewModel, com.x2f.demo.core.state.Tapped> {
        val vm = tapped(api, reviews = Reviews(t1, emptyList()))
        val tap = vm.state.value.tapped!!
        vm.takeRefused("review-pending")
        vm.state.value.rateFirst!!.neutral()
        assertTrue(vm.state.value.retake)
        return vm to tap
    }

    @Test
    fun retake_thePriceMovedBetweenTheRatingAndTheScreensTake_takesNothing_andSaysThePriceMoved() {
        val api = FakeApi()
        val (vm, tap) = retakePending(api)
        api.price = { PriceDto("USD", "34000", 2, "2026-12-01T00:01:00.000Z", "34000") }
        vm.refreshMarket()
        awaitTrue("new price") { vm.view().ok?.rate == b(34_000) }
        assertNull(vm.consumeRetake())
        assertFalse(vm.state.value.retake)
        assertEquals(com.x2f.demo.core.state.PRICE_MOVED, vm.view().inlineRefusal)
        assertEquals("the tap is never re-recorded at the moved quote", tap, vm.state.value.tapped)
        assertNull("once", vm.consumeRetake())
    }

    @Test
    fun retake_theAmountChangedBetweenTheRatingAndTheScreensTake_takesNothing() {
        val api = FakeApi()
        val (vm, tap) = retakePending(api)
        vm.setText("400")
        awaitTrue("the new amount's take") { vm.view().takeQuote?.fiatCents == b(40_000) }
        assertNull(vm.consumeRetake())
        assertEquals(com.x2f.demo.core.state.PRICE_MOVED, vm.view().inlineRefusal)
        assertEquals(tap, vm.state.value.tapped)
    }

    @Test
    fun retake_theSameTotalAtAnotherRate_isMovedToo() {
        // The rate alone moved, the total typed (fiat) kept: the take would lock another rate, so nothing goes.
        val api = FakeApi()
        val (vm, tap) = retakePending(api)
        assertEquals(b(41_250), tap.fiatCents)
        api.price = { PriceDto("USD", "33100", 2, "2026-12-01T00:01:00.000Z", "33100") }
        vm.refreshMarket()
        awaitTrue("new price") { vm.view().ok?.rate != tap.centsPerXmr }
        assertEquals(tap.fiatCents, vm.view().ok!!.fiatCents)
        assertNull(vm.consumeRetake())
        assertEquals(com.x2f.demo.core.state.PRICE_MOVED, vm.view().inlineRefusal)
    }

    @Test
    fun retake_theQuoteUnmoved_takesAtTheTap() {
        val (vm, tap) = retakePending(FakeApi())
        val take = vm.consumeRetake()!!
        assertEquals(tap.centsPerXmr, take.centsPerXmr)
        assertEquals(tap.fiatCents, take.fiatCents)
        assertNull(vm.view().inlineRefusal)
    }

    @Test
    fun rateFirst_aRatingWithNoTapRecorded_isAMovedQuoteToo() {
        val vm = vm(FakeApi(), reviews = Reviews(t1, emptyList()))
        vm.setText("412.50")
        awaitTrue("take quote") { vm.view().takeQuote != null }
        vm.takeRefused("review-pending")
        vm.state.value.rateFirst!!.neutral()
        assertFalse(vm.state.value.retake)
        assertEquals(com.x2f.demo.core.state.PRICE_MOVED, vm.view().inlineRefusal)
    }

    @Test
    fun rateFirst_aRatingWhileTradeIsOff_takesNothing_andClearsTheLine() {
        val vm = tapped(reviews = Reviews(t1, emptyList()), draft = QuoteDraft(OFFER, "", "fiat", null, blockedPoster = true))
        assertFalse(vm.view().canTrade)
        assertNotNull(vm.state.value.tapped)
        vm.takeRefused("review-pending")
        vm.state.value.rateFirst!!.neutral()
        assertFalse(vm.state.value.retake)
        assertNull(vm.state.value.error)
    }

    @Test
    fun tapTrade_recordsTheRateAndTotalTapped() {
        val vm = vm(FakeApi())
        assertNull(vm.tapTrade())
        assertNull("no quote, nothing tapped", vm.state.value.tapped)
        vm.setText("412.50")
        awaitTrue("take quote") { vm.view().takeQuote != null }
        val q = vm.tapTrade()!!
        assertEquals(com.x2f.demo.core.state.Tapped(q.centsPerXmr, q.fiatCents), vm.state.value.tapped)
    }

    @Test
    fun blockRefused_closesBackToBlock() {
        val api = FakeApi()
        api.onBlock = { throw AddWalletTest.refusal(404, "not-found") }
        val vm = vm(api)
        awaitTrue("offer") { vm.view().offer != null }
        vm.closeBlockRefused()
        assertEquals(com.x2f.demo.core.state.BlockUi.Idle, vm.state.value.block)
        vm.askBlock()
        vm.block("")
        awaitTrue("refused") { vm.state.value.block == com.x2f.demo.core.state.BlockUi.Refused }
        vm.closeBlockRefused()
        assertEquals(com.x2f.demo.core.state.BlockUi.Idle, vm.state.value.block)
        vm.askBlock()
        vm.closeBlockRefused()
        assertEquals("only a refusal closes", com.x2f.demo.core.state.BlockUi.Asking, vm.state.value.block)
    }

    private val requests: MutableList<String> = Collections.synchronizedList(mutableListOf())
    private val bodies: MutableList<String> = Collections.synchronizedList(mutableListOf())

    private fun api(
        price: Pair<HttpStatusCode, String> = HttpStatusCode.OK to """{"currency":"USD","centsPerXmr":"33000","exponent":2,"at":"2026-12-01T00:00:00.000Z","usdCentsPerXmr":"33000"}""",
        take: Pair<HttpStatusCode, String> = HttpStatusCode.Conflict to """{"error":"price-changed"}""",
    ) = X2fApiEndpoints(
        trader = X2fSite(baseUrlProvider = { "https://x2f.example" }),
        engine = MockEngine { req ->
            requests += "${req.method.value} ${req.url.encodedPath}?${req.url.encodedQuery}"
            (req.body as? io.ktor.http.content.TextContent)?.let { bodies += it.text }
            val (status, body) = when (req.url.encodedPath) {
                "/v1/price" -> price
                "/v1/methods" -> HttpStatusCode.OK to """{"live":[{"id":"ZELLE","name":"Zelle","giftCard":false}],"all":[]}"""
                "/v1/site" -> HttpStatusCode.OK to """{"banner":null,"tradingPaused":false,"maintenance":null,"minTradeAtomic":"4000000000"}"""
                "/v1/account/liens/preview" -> HttpStatusCode.OK to """{"lienRecoveryAtomic":"0","feeOwedAtomic":"5"}"""
                "/v1/offers" -> HttpStatusCode.OK to """[{"id":"$OFFER","poster":{"tradeTag":"satoshi_ghost","completedTrades":3,"online":true,"lastSeenAt":null,"typicalMinutes":null,"positivePct":null,"badges":[],"stage":"graduated"},"currency":"USD","rate":"33000","pricing":{"mode":"market","marginBps":0},"amountUnit":"fiat","minAtomic":null,"maxAtomic":null,"minFiatCents":"5000","maxFiatCents":"150000","minTrades":null,"tiers":[],"methods":[{"methodId":"ZELLE","adjustBps":0}]}]"""
                "/v1/offers/$OFFER/take" -> take
                "/v1/account/blocks" -> HttpStatusCode.Created to """{"ok":true}"""
                "/v1/account/blocks/satoshi_ghost/note" -> HttpStatusCode.OK to """{"note":null}"""
                else -> HttpStatusCode.NotFound to """{"error":"not-found"}"""
            }
            respond(body, status, headersOf(HttpHeaders.ContentType, "application/json"))
        },
        cookies = X2fCookieJar(),
    )
}
