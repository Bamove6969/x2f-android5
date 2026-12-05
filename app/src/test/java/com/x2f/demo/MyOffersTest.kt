package com.x2f.demo

import com.x2f.demo.core.network.ApiErrorBody
import com.x2f.demo.core.network.X2fApiEndpoints
import com.x2f.demo.core.network.X2fApiError
import com.x2f.demo.core.network.X2fApiException
import com.x2f.demo.core.network.X2fCookieJar
import com.x2f.demo.core.network.X2fSite
import com.x2f.demo.core.state.LiveMyOffersFlow
import com.x2f.demo.core.state.MyOffer
import com.x2f.demo.core.state.MyOffersApi
import com.x2f.demo.core.state.MyOffersCantDo
import com.x2f.demo.core.state.MyOffersHold
import com.x2f.demo.core.state.MyOffersLoad
import com.x2f.demo.core.state.MyOffersTitle
import com.x2f.demo.core.state.OFFER_LIVE
import com.x2f.demo.core.state.OFFER_PAUSED
import com.x2f.demo.core.state.POST_HOLD_TEXT
import com.x2f.demo.core.state.StatusLine
import com.x2f.demo.core.state.StatusTone
import com.x2f.demo.core.state.SummaryTone
import com.x2f.demo.core.state.SwitchResult
import com.x2f.demo.core.state.TurnOnPopup
import com.x2f.demo.core.state.allHint
import com.x2f.demo.core.state.applyResults
import com.x2f.demo.core.state.asMyOffersApi
import com.x2f.demo.core.state.batches
import com.x2f.demo.core.state.cantDoFor
import com.x2f.demo.core.state.countLine
import com.x2f.demo.core.state.idsFor
import com.x2f.demo.core.state.isHeld
import com.x2f.demo.core.state.myOffersRowText
import com.x2f.demo.core.state.offerLimits
import com.x2f.demo.core.state.offerMethods
import com.x2f.demo.core.state.offerPrice
import com.x2f.demo.core.state.offerTitle
import com.x2f.demo.core.state.parseMyOffers
import com.x2f.demo.core.state.parseSwitch
import com.x2f.demo.core.state.statusLine
import com.x2f.demo.core.state.summaryLine
import com.x2f.demo.core.state.turnOnPopup
import com.x2f.demo.core.state.whoCanTrade
import io.ktor.client.engine.mock.MockEngine
import io.ktor.client.engine.mock.respond
import io.ktor.http.HttpHeaders
import io.ktor.http.HttpStatusCode
import io.ktor.http.headersOf
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.Json
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test
import java.math.BigInteger
import java.util.Collections

/** My offers (MyOffers.tsx, myoffers/api.ts and model.ts), ported (MyOffersModel.kt). */
class MyOffersTest {
    @get:org.junit.Rule
    val timeout: org.junit.rules.Timeout = org.junit.rules.Timeout.seconds(30)

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Unconfined)

    private fun err(status: Int, code: String) =
        X2fApiException(status, X2fApiError.from(ApiErrorBody(error = code), null), ApiErrorBody(error = code), "POST", "/v1/account/offers/status")

    private fun offer(id: String, status: String = OFFER_PAUSED, side: String = "sell", hidden: String? = null) = MyOffer(
        id = id, side = side, methodId = "zelle", methodName = "Zelle", currency = "USD", rate = null, marginBps = 50,
        amountUnit = "fiat", minAtomic = null, maxAtomic = null, minFiatCents = BigInteger("5000"), maxFiatCents = BigInteger("200000"),
        minTrades = 0, currencies = listOf("USD"), methodNames = listOf("Zelle"), status = status, hidden = hidden,
    )

    private val json = """[{"id":"o1","side":"sell","methodId":"zelle","methodName":"Zelle","currency":"USD","rate":"33100",
        "pricing":{"mode":"market","marginBps":-25},"amountUnit":"xmr","minAtomic":"1000000000000","maxAtomic":"5000000000000",
        "minFiatCents":null,"maxFiatCents":null,"minTrades":null,"status":"live","payWindowMin":30,
        "currencies":[{"currency":"USD","rate":"33100","tiers":[]},{"currency":"CAD","rate":null,"tiers":[]}],
        "methods":[{"methodId":"zelle","methodName":"Zelle"},{"methodId":"paypal","methodName":"PayPal"}],
        "hidden":"below-min-trade","minTradeAtomic":"4000000000"},
        {"id":"o2","side":"buy","methodId":"amazon","methodName":"Amazon gift card","currency":"USD","rate":null,
        "pricing":{"mode":"market","marginBps":0},"minFiatCents":"1250","maxFiatCents":"2000","minTrades":10,"status":"paused","country":"US"}]"""

    private fun expectBad(j: String) {
        try {
            parseMyOffers(Json.parseToJsonElement(j))
        } catch (_: IllegalArgumentException) {
            return
        }
        fail("expected a parse failure: $j")
    }

    @Test
    fun theListParsesStrictly_andReadsAsTheWebSaysIt() {
        val (a, b) = parseMyOffers(Json.parseToJsonElement(json))
        assertEquals("Selling XMR · USD, CAD", offerTitle(a))
        assertEquals("Zelle, PayPal", offerMethods(a))
        assertEquals("0.25% below market · follows the market", offerPrice(a))
        assertEquals("1.000000 – 5.000000 XMR per trade", offerLimits(a))
        assertEquals("Anyone", whoCanTrade(a))
        assertEquals(30, a.payWindowMin)
        assertEquals(StatusLine("On, hidden from others: below the smallest trade on X2F (0.004 XMR)", StatusTone.CAUTION), statusLine(a))
        assertEquals("Buying XMR · USD", offerTitle(b))
        assertEquals("Amazon gift card (US)", offerMethods(b))
        assertEquals("at market · follows the market", offerPrice(b))
        assertEquals("fiat (no amountUnit: before 8 Nov)", "fiat", b.amountUnit)
        assertEquals("$12.50 – $20 per trade", offerLimits(b))
        assertEquals("10+ completed trades", whoCanTrade(b))
        assertEquals(StatusLine("Off · hidden from everyone", StatusTone.OFF), statusLine(b))
        assertEquals(StatusLine("Paused · trading hold", StatusTone.CAUTION), statusLine(b, held = true))
        val base = json.substringAfter("[").substringBefore(",\n        {\"id\":\"o2\"")
        listOf(
            base.replace("\"mode\":\"market\"", "\"mode\":\"fixed\""),
            base.replace("\"marginBps\":-25", "\"marginBps\":2.5"),
            base.replace("\"status\":\"live\"", "\"status\":\"removed\""),
            base.replace("\"side\":\"sell\"", "\"side\":\"both\""),
            base.replace("\"hidden\":\"below-min-trade\"", "\"hidden\":\"trading-hold\""),
            base.replace("\"hidden\":\"below-min-trade\"", "\"hidden\":\"mystery\""),
            base.replace("\"minAtomic\":\"1000000000000\"", "\"minAtomic\":\"0\""),
            base.replace("\"maxAtomic\":\"5000000000000\"", "\"maxAtomic\":\"1\""),
            base.replace("\"minFiatCents\":null,", ""),
            base.replace("\"payWindowMin\":30", "\"payWindowMin\":0"),
            base.replace("\"rate\":\"33100\",\n", "\"rate\":33100,\n"),
            base.replace("\"methods\":[{\"methodId\":\"zelle\",\"methodName\":\"Zelle\"},{\"methodId\":\"paypal\",\"methodName\":\"PayPal\"}]", "\"methods\":[]"),
            base.replace("\"id\":\"o1\"", "\"id\":\"\""),
        ).forEach { expectBad("[$it]") }
        expectBad("{}")
    }

    @Test
    fun switchResultsParseStrictly() {
        assertEquals(
            listOf(SwitchResult("a", OFFER_LIVE), SwitchResult("b", refused = "trading-hold")),
            parseSwitch(Json.parseToJsonElement("""{"status":"live","results":[{"id":"a","status":"live"},{"id":"b","refused":"trading-hold"}]}""")),
        )
        listOf("""{"results":[{"id":"a"}]}""", """{"results":[{"id":"a","status":"gone"}]}""", """{"status":"live"}""").forEach { j ->
            try {
                parseSwitch(Json.parseToJsonElement(j))
                fail(j)
            } catch (_: IllegalArgumentException) {
            }
        }
    }

    @Test
    fun theLinesCountAgainstTheStatusBefore() {
        val before = listOf(offer("a", OFFER_LIVE), offer("b"), offer("c"))
        val rs = listOf(SwitchResult("a", OFFER_LIVE), SwitchResult("b", OFFER_LIVE), SwitchResult("c", refused = "no-wallet"))
        val s = summaryLine(OFFER_LIVE, rs, before)
        assertEquals("1 offer turned on. 1 offer was already on. 1 offer stayed as it was; each one says why below.", s.text)
        assertEquals(SummaryTone.CAUTION, s.tone)
        assertEquals("No offers turned off.", summaryLine(OFFER_PAUSED, listOf(SwitchResult("b", OFFER_PAUSED)), before).text.substringBefore(" 1"))
        val hold = summaryLine(OFFER_LIVE, listOf(SwitchResult("b", refused = "trading-hold")), before)
        assertTrue(hold.hold)
        assertEquals("2 of 3 offers on", countLine(applyResults(before, rs)))
        assertEquals("Trading hold · all offers paused", countLine(before, held = true))
        assertEquals("1 of 1 offer on", countLine(listOf(offer("x", OFFER_LIVE))))
        assertEquals("Pick offers to turn them on or off together.", allHint(0, 3))
        assertEquals("Some selected: 1 of 3.", allHint(1, 3))
        assertEquals("All 3 offers selected.", allHint(3, 3))
        assertEquals(listOf("a", "c"), applyResults(before, listOf(SwitchResult("b", refused = "not-found"))).map { it.id })
        assertEquals("This offer was removed.", myOffersRowText("not-found"))
        assertEquals("Stayed off: over the offer limit.", myOffersRowText("too-many-offers"))
        assertEquals(listOf("c", "a"), idsFor(listOf(offer("c"), offer("b"), offer("a")), setOf("a", "c", "zz")))
        assertEquals(listOf(100, 100, 50), batches((1..250).map { "$it" }).map { it.size })
        assertTrue(isHeld(listOf(offer("a", OFFER_LIVE, hidden = "trading-hold")), false))
        assertFalse("a paused offer marked held is not a hold", isHeld(listOf(offer("a", OFFER_PAUSED, hidden = "trading-hold")), false))
    }

    @Test
    fun thePopupNamesTheRefusalThatKeptTheMostOff() {
        val before = listOf(offer("a"), offer("b"), offer("c"))
        val cap = listOf(SwitchResult("a", refused = "too-many-offers"), SwitchResult("b", refused = "too-many-offers"), SwitchResult("c", OFFER_LIVE))
        assertEquals(TurnOnPopup.Some("too-many-offers", 2, listOf("a", "b")), turnOnPopup(cap, before))
        // CANT_DO_CODES order breaks a tie: the hold comes before the cap.
        val tie = listOf(SwitchResult("a", refused = "too-many-offers"), SwitchResult("b", refused = "trading-hold"))
        assertEquals("trading-hold", cantDoFor(tie)!!.code)
        assertEquals(TurnOnPopup.Hold, turnOnPopup(listOf(SwitchResult("a", refused = "trading-hold"), SwitchResult("b", refused = "not-found")), before))
        assertNull(turnOnPopup(listOf(SwitchResult("a", refused = "no-wallet")), before))
        // A hold that kept one off while another turned on is not the hold's own popup.
        assertEquals(
            TurnOnPopup.Some("trading-hold", 1, listOf("b")),
            turnOnPopup(listOf(SwitchResult("a", OFFER_LIVE), SwitchResult("b", refused = "trading-hold")), before),
        )
    }

    private class FakeApi(var offers: List<MyOffer>) : MyOffersApi {
        val calls = Collections.synchronizedList(mutableListOf<String>())
        var gate: CompletableDeferred<Unit>? = null
        var listGate: CompletableDeferred<Unit>? = null
        var listFails: Throwable? = null
        var switchFails: Throwable? = null
        var answer: (List<String>, String) -> List<SwitchResult> = { ids, s -> ids.map { SwitchResult(it, s) } }
        override suspend fun list(): List<MyOffer> {
            synchronized(calls) { calls += "list" }
            listGate?.await()
            listFails?.let { throw it }
            return offers
        }
        override suspend fun switch(ids: List<String>, status: String): List<SwitchResult> {
            synchronized(calls) { calls += "switch ${ids.joinToString(",")} $status" }
            gate?.await()
            switchFails?.let { throw it }
            return answer(ids, status)
        }
    }

    private fun switches(api: FakeApi) = synchronized(api.calls) { api.calls.filter { it.startsWith("switch") } }

    @Test
    fun theTickedOffersSwitch_inListOrder_onceAtATime_andTheTicksClear() {
        val api = FakeApi(listOf(offer("a"), offer("b", OFFER_LIVE), offer("c")))
        val flow = LiveMyOffersFlow(api, scope)
        flow.turnOn()
        flow.start()
        flow.toggle("c")
        flow.toggle("a")
        flow.toggle("nope")
        assertEquals(setOf("a", "c"), flow.state.value.selected)
        val gate = CompletableDeferred<Unit>()
        api.gate = gate
        flow.turnOn()
        assertTrue(flow.state.value.busy)
        flow.turnOff()
        flow.switchOne("b")
        flow.toggle("b")
        flow.toggle("a")
        flow.clear()
        assertEquals("no tick changes while a switch runs", setOf("a", "c"), flow.state.value.selected)
        gate.complete(Unit)
        assertEquals(listOf("switch a,c live"), switches(api))
        val s = flow.state.value
        assertEquals(emptySet<String>(), s.selected)
        assertEquals("2 offers turned on.", s.shownSummary!!.text)
        assertEquals(listOf(OFFER_LIVE, OFFER_LIVE, OFFER_LIVE), s.offers.map { it.status })
        api.gate = null
        flow.switchOne("b")
        assertEquals("switch b paused", switches(api).last())
        assertEquals(OFFER_PAUSED, flow.state.value.offers[1].status)
        assertEquals("the own switch keeps no ticks to clear", emptySet<String>(), flow.state.value.selected)
        flow.selectAll()
        assertTrue(flow.state.value.allSelected)
        flow.selectAll()
        assertEquals(0, flow.state.value.nSelected)
    }

    @Test
    fun aHoldStopsEverySwitch_andPostOpensThePopupInstead() {
        val api = FakeApi(listOf(offer("a", OFFER_LIVE, hidden = "trading-hold"), offer("b")))
        val flow = LiveMyOffersFlow(api, scope)
        flow.start()
        assertTrue(flow.state.value.held)
        flow.selectAll()
        flow.turnOn()
        flow.turnOff()
        flow.switchOne("b")
        assertTrue(switches(api).isEmpty())
        assertFalse(flow.postPressed())
        assertEquals(MyOffersCantDo(MyOffersTitle.POST, POST_HOLD_TEXT, "trading-hold"), flow.state.value.cantDo)
        flow.cantDoClosed()
        assertNull(flow.state.value.cantDo)
        val free = LiveMyOffersFlow(FakeApi(listOf(offer("a"))), scope).apply { start() }
        assertTrue(free.postPressed())
        assertNull(free.state.value.cantDo)
    }

    @Test
    fun aTurnOnRefusedByAHold_heldUntilTheNextReadOrTurnOn() {
        val api = FakeApi(listOf(offer("a"), offer("b")))
        api.answer = { ids, _ -> ids.map { SwitchResult(it, refused = "trading-hold") } }
        val flow = LiveMyOffersFlow(api, scope)
        flow.start()
        flow.selectAll()
        flow.turnOn()
        val s = flow.state.value
        assertTrue(s.held)
        assertEquals(MyOffersCantDo(MyOffersTitle.MY_OFFERS_HOLD, MyOffersHold.POPUP, "trading-hold"), s.cantDo)
        assertNull("the summary only says the hold again", s.shownSummary)
        assertNull("every row already says the hold", s.whyFor("a"))
        assertEquals("trading-hold", s.refusals["a"])
        flow.reload()
        assertFalse("a fresh list says by itself", flow.state.value.held)
        assertEquals("Stayed off: your account has a trading hold.", flow.state.value.whyFor("a"))
    }

    @Test
    fun theCapPopupListsEachOfferKeptOff_andARowSaysWhy() {
        val api = FakeApi(listOf(offer("a"), offer("b", side = "buy")))
        api.answer = { ids, s -> ids.map { if (it == "b") SwitchResult(it, refused = "too-many-offers") else SwitchResult(it, s) } }
        val flow = LiveMyOffersFlow(api, scope)
        flow.start()
        flow.selectAll()
        flow.turnOn()
        val c = flow.state.value.cantDo!!
        assertEquals(MyOffersTitle.MY_OFFERS, c.title)
        assertTrue(c.body.startsWith("Sorry, you're limited to 3 offers per side"))
        assertEquals(listOf("Buying XMR · USD, Zelle: Stayed off: over the offer limit."), c.items)
        assertEquals("Stayed off: over the offer limit.", flow.state.value.whyFor("b"))
        assertNull(flow.state.value.whyFor("a"))
        // A later success clears the row's line.
        api.answer = { ids, s -> ids.map { SwitchResult(it, s) } }
        flow.cantDoClosed()
        flow.switchOne("b")
        assertNull(flow.state.value.whyFor("b"))
        assertNull("Turn off opens no popup", flow.state.value.cantDo)
    }

    @Test
    fun aGoneOfferReadsTheListAgain_aFailureKeepsTheTicks_and401SignsOut() {
        val api = FakeApi(listOf(offer("a"), offer("b")))
        api.answer = { ids, s -> ids.map { if (it == "a") SwitchResult(it, refused = "not-found") else SwitchResult(it, s) } }
        val flow = LiveMyOffersFlow(api, scope)
        flow.start()
        api.offers = listOf(offer("b", OFFER_LIVE))
        flow.selectAll()
        flow.turnOn()
        assertEquals(listOf("list", "switch a,b live", "list"), synchronized(api.calls) { api.calls.toList() })
        assertEquals(listOf("b"), flow.state.value.offers.map { it.id })
        api.switchFails = err(500, "server")
        flow.selectAll()
        flow.turnOff()
        assertEquals(SummaryTone.DANGER, flow.state.value.summary!!.tone)
        assertEquals("Something went wrong and your offers weren't changed. Try again.", flow.state.value.summary!!.text)
        assertEquals("the ticks stay for a retry", setOf("b"), flow.state.value.selected)
        assertFalse(flow.state.value.busy)
        api.switchFails = err(401, "not-authenticated")
        flow.turnOff()
        assertEquals(MyOffersLoad.SignedOut, flow.state.value.load)
    }

    @Test
    fun aFailedBatchStopsTheRest_andSaysWhatChanged() {
        val many = (1..250).map { offer("o$it") }
        val api = FakeApi(many)
        var n = 0
        api.answer = { ids, s -> if (++n == 2) throw err(503, "busy") else ids.map { SwitchResult(it, s) } }
        val flow = LiveMyOffersFlow(api, scope)
        flow.start()
        flow.selectAll()
        flow.turnOn()
        assertEquals("the third batch is never sent", 2, switches(api).size)
        assertEquals("100 offers turned on. The rest weren't changed. Try again.", flow.state.value.summary!!.text)
        assertEquals(100, flow.state.value.offers.count { it.status == OFFER_LIVE })
    }

    @Test
    fun aResumeReadsAgainBeforeTheSwitchesWork_andAFailedReadKeepsTheList() {
        val api = FakeApi(listOf(offer("a")))
        val flow = LiveMyOffersFlow(api, scope)
        flow.resume()
        assertTrue("no resume read before the first list", synchronized(api.calls) { api.calls.isEmpty() })
        flow.start()
        val gate = CompletableDeferred<Unit>()
        api.listGate = gate
        flow.resume()
        assertTrue(flow.state.value.syncing)
        flow.switchOne("a")
        assertTrue(switches(api).isEmpty())
        api.listFails = err(500, "server")
        gate.complete(Unit)
        assertFalse(flow.state.value.syncing)
        assertEquals(listOf("a"), flow.state.value.offers.map { it.id })
        api.listGate = null
        flow.switchOne("a")
        assertEquals(listOf("switch a live"), switches(api))
    }

    @Test
    fun aFailedFirstReadOffersRetry_and401IsSignedOut() {
        val api = FakeApi(listOf(offer("a")))
        api.listFails = err(500, "server")
        val flow = LiveMyOffersFlow(api, scope)
        flow.start()
        assertEquals(MyOffersLoad.Failed, flow.state.value.load)
        api.listFails = err(401, "not-authenticated")
        flow.reload()
        assertEquals(MyOffersLoad.SignedOut, flow.state.value.load)
        api.listFails = null
        flow.reload()
        assertTrue(flow.state.value.load is MyOffersLoad.Ready)
    }

    @Test
    fun aFreshReadDropsTicksOnOffersNoLongerListed() {
        val api = FakeApi(listOf(offer("a"), offer("b")))
        val flow = LiveMyOffersFlow(api, scope)
        flow.start()
        flow.selectAll()
        api.offers = listOf(offer("b"))
        flow.reload()
        assertEquals(setOf("b"), flow.state.value.selected)
        assertEquals(1, flow.state.value.nSelected)
    }

    @Test
    fun theEndpointsSendExplicitIds() = runBlocking {
        val posts = Collections.synchronizedList(mutableListOf<String>())
        val api = X2fApiEndpoints(
            trader = X2fSite(baseUrlProvider = { "https://x2f.example" }),
            engine = MockEngine { req ->
                val body = (req.body as? io.ktor.http.content.TextContent)?.text ?: ""
                posts += "${req.method.value} ${req.url.encodedPath} $body"
                val text = if (req.url.encodedPath.endsWith("/status")) """{"status":"paused","results":[{"id":"o1","status":"paused"}]}""" else json
                respond(text, HttpStatusCode.OK, headersOf(HttpHeaders.ContentType, "application/json"))
            },
            cookies = X2fCookieJar(),
        ).asMyOffersApi()
        assertEquals(2, api.list().size)
        assertEquals(listOf(SwitchResult("o1", OFFER_PAUSED)), api.switch(listOf("o1"), OFFER_PAUSED))
        val lines = synchronized(posts) { posts.toList() }
        assertEquals("GET /v1/account/offers ", lines[0])
        assertEquals(
            Json.parseToJsonElement("""{"ids":["o1"],"status":"paused"}"""),
            Json.parseToJsonElement(lines[1].removePrefix("POST /v1/account/offers/status ")),
        )
    }
}
