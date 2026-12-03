package com.x2f.demo

import com.x2f.demo.core.network.AddWalletRequest
import com.x2f.demo.core.network.NewOfferRequest
import com.x2f.demo.core.network.OfferBandRequest
import com.x2f.demo.core.network.OfferCurrencyRequest
import com.x2f.demo.core.network.OfferMethodRequest
import com.x2f.demo.core.network.OffersSwitchRequest
import com.x2f.demo.core.network.OpenDisputeRequest
import com.x2f.demo.core.network.StaffLienCollectRequest
import com.x2f.demo.core.network.TakeOfferRequest
import com.x2f.demo.core.network.TradeEventRequest
import com.x2f.demo.core.network.WalletAddResult
import com.x2f.demo.core.network.X2fApiEndpoints
import com.x2f.demo.core.network.X2fApiError
import com.x2f.demo.core.network.X2fApiException
import com.x2f.demo.core.network.X2fCookieJar
import com.x2f.demo.core.network.X2fSite
import com.x2f.demo.core.network.retryAfterSeconds
import com.x2f.demo.core.network.webOriginOf
import io.ktor.client.engine.mock.MockEngine
import io.ktor.client.engine.mock.MockRequestHandleScope
import io.ktor.client.engine.mock.respond
import io.ktor.client.request.HttpRequestData
import io.ktor.client.request.HttpResponseData
import io.ktor.http.Cookie
import io.ktor.http.HttpHeaders
import io.ktor.http.HttpMethod
import io.ktor.http.HttpStatusCode
import io.ktor.http.Url
import io.ktor.http.content.OutgoingContent
import io.ktor.http.content.TextContent
import kotlinx.coroutines.Job
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test

class X2fApiEndpointsTest {

    private val requests = mutableListOf<HttpRequestData>()
    private var serverUrl = "https://x2f.example"

    private fun api(
        status: HttpStatusCode = HttpStatusCode.OK,
        body: String = "{}",
        headers: Map<String, String> = emptyMap(),
    ): X2fApiEndpoints {
        val engine = MockEngine { request ->
            requests += request
            reply(status, body, headers)
        }
        val jar = X2fCookieJar()
        runBlocking {
            jar.addCookie(Url("https://x2f.example/"), Cookie("__Host-x2f_session", "tok", maxAge = 3600, path = "/", secure = true, httpOnly = true))
            jar.addCookie(Url("https://staff.x2f.example/"), Cookie("__Host-x2f_staff", "stok", maxAge = 3600, path = "/", secure = true, httpOnly = true))
        }
        return X2fApiEndpoints(
            trader = X2fSite(baseUrlProvider = { serverUrl }),
            staff = X2fSite(baseUrlProvider = { "https://staff.x2f.example/" }),
            engine = engine,
            cookies = jar,
        )
    }

    private fun MockRequestHandleScope.reply(status: HttpStatusCode, body: String, headers: Map<String, String>): HttpResponseData {
        val all = headers.mapValues { listOf(it.value) } + mapOf(HttpHeaders.ContentType to listOf("application/json"))
        return respond(body, status, io.ktor.http.Headers.build { all.forEach { (k, v) -> appendAll(k, v) } })
    }

    private val last get() = requests.last()

    private fun bodyOf(r: HttpRequestData): JsonObject? = when (val c = r.body) {
        is TextContent -> Json.parseToJsonElement(c.text).jsonObject
        is OutgoingContent.NoContent -> null
        else -> fail("unexpected body ${c::class}") as Nothing
    }

    private fun str(o: JsonObject, k: String): String? = (o[k] as? JsonPrimitive)?.content

    // ----- paths, methods, query -------------------------------------------------------------

    @Test
    fun tradesListBuildsQueryAndSendsNoOriginOnGet() = runBlocking {
        val page = api(body = """{"trades":[{"code":"AB12-CD34","role":"buyer","state":"paid","amountAtomic":"1000000000000","fiatCents":"25000","currency":"CAD","counterparty":{"displayName":"bob"},"takenAt":"2026-11-01T00:00:00.000Z","closedAt":null}],"next":"abc"}""")
            .trades.list(status = "open", limit = 20)
        assertEquals(HttpMethod.Get, last.method)
        assertEquals("/v1/trades", last.url.encodedPath)
        assertEquals("open", last.url.parameters["status"])
        assertEquals("20", last.url.parameters["limit"])
        assertNull(last.url.parameters["cursor"])
        assertNull(last.headers[HttpHeaders.Origin])
        assertEquals("__Host-x2f_session=tok", last.headers[HttpHeaders.Cookie])
        assertEquals("AB12-CD34", page.trades.single().code)
        assertEquals("abc", page.next)
        assertNull(page.trades.single().lastActedBy)
    }

    @Test
    fun tradeEventPostsTypeAndFiatCentsOnly() = runBlocking {
        val api = api(body = TRADE_VIEW)
        val view = api.trades.postEvent("AB12-CD34", TradeEventRequest(type = "mark-paid", fiatCents = "25000"))
        assertEquals(HttpMethod.Post, last.method)
        assertEquals("/v1/trades/AB12-CD34/events", last.url.encodedPath)
        assertEquals("https://x2f.example", last.headers[HttpHeaders.Origin])
        val body = bodyOf(last)!!
        assertEquals(setOf("type", "fiatCents"), body.keys)
        assertEquals("mark-paid", str(body, "type"))
        assertEquals("25000", str(body, "fiatCents"))
        assertEquals("paid", view.state)
        assertEquals("CAD", view.lockedRate.currency)
        assertEquals("12500000", view.fee?.atomic)
        assertNull(view.funding)
    }

    @Test
    fun pathSegmentsAreEncoded() = runBlocking {
        api(body = TRADE_VIEW).trades.get("A/B C")
        assertEquals("/v1/trades/A%2FB%20C", last.url.encodedPath)
    }

    @Test
    fun chatEndpoints() = runBlocking {
        val api = api(status = HttpStatusCode.Created, body = """{"chat":"QQ11-RR22","role":"buyer"}""")
        val opened = api.chat.open("0b7a1c1e-0000-4000-8000-000000000001")
        assertEquals("/v1/chats", last.url.encodedPath)
        assertEquals(HttpMethod.Post, last.method)
        assertEquals(mapOf("offerId" to "0b7a1c1e-0000-4000-8000-000000000001"), bodyOf(last)!!.mapValues { it.value.jsonPrimitive.content })
        assertEquals("QQ11-RR22", opened.chat)

        api.chat.forTrade("AB12-CD34")
        assertEquals("/v1/trades/AB12-CD34/chat", last.url.encodedPath)
        assertEquals(JsonObject(emptyMap()), bodyOf(last))

        val envelope = buildJsonObject { put("v", 2); put("seq", "7"); put("ct", "deadbeef") }
        val posted = api(status = HttpStatusCode.Created, body = """{"id":"9"}""").chat.postEnvelope("QQ11-RR22", envelope)
        assertEquals("/v1/chats/QQ11-RR22/envelopes", last.url.encodedPath)
        assertEquals(envelope, bodyOf(last))
        assertEquals("9", posted.id)
    }

    @Test
    fun chatEnvelopePageAndPendingAttestation() = runBlocking {
        val page = api(body = """{"envelopes":[{"id":"5","senderRole":"seller","to":null,"envelope":{"v":2},"at":"2026-11-01T00:00:00.000Z"}],"more":true}""")
            .chat.envelopes("QQ11-RR22", after = "4")
        assertEquals("/v1/chats/QQ11-RR22/envelopes", last.url.encodedPath)
        assertEquals("4", last.url.parameters["after"])
        assertTrue(page.more)
        assertNull(page.envelopes.single().to)

        val att = api(status = HttpStatusCode.Accepted, body = """{"status":"pending"}""").chat.attestation("QQ11-RR22")
        assertTrue(att.pending)
    }

    @Test
    fun openDisputeOmitsAbsentGrant() = runBlocking {
        api(body = DISPUTE_VIEW).disputes.open("AB12-CD34", OpenDisputeRequest(reason = "paid", note = ""))
        assertEquals("/v1/trades/AB12-CD34/dispute", last.url.encodedPath)
        val body = bodyOf(last)!!
        assertEquals(setOf("reason", "note"), body.keys)
    }

    @Test
    fun appealReturnsNullOn204() = runBlocking {
        val view = api(status = HttpStatusCode.NoContent, body = "").disputes.appeal("AB12-CD34", "The ruling ignored my proof.")
        assertEquals("/v1/trades/AB12-CD34/appeal", last.url.encodedPath)
        assertEquals("The ruling ignored my proof.", str(bodyOf(last)!!, "why"))
        assertNull(view)

        val full = api(body = DISPUTE_VIEW).disputes.appeal("AB12-CD34", "The ruling ignored my proof.")
        assertEquals("release-to-buyer", full!!.ruling!!.outcome)
        assertEquals("ruled", full.status)
    }

    @Test
    fun walletsAddSingleBatchAndStaged() = runBlocking {
        val wallet = """{"id":"w1","app":"cake","label":"Main","address":"4abc","addressEnd":"abc123","usableFrom":"2026-11-01T00:00:00.000Z","usable":true,"oneTime":false,"isDefault":false,"inUseByTrade":null}"""
        val added = api(status = HttpStatusCode.Created, body = wallet)
            .wallets.add(AddWalletRequest(app = "cake", label = "Main", address = "4abc", confirmToken = "ct"))
        assertEquals("/v1/wallets", last.url.encodedPath)
        assertEquals(setOf("app", "label", "address", "confirmToken"), bodyOf(last)!!.keys)
        assertEquals("w1", (added as WalletAddResult.Added).wallets.single().id)

        val staged = api(status = HttpStatusCode.Accepted, body = """{"status":"staged","changeId":"c9"}""")
            .wallets.add(AddWalletRequest(app = "cake", label = "Main", address = "4abc"))
        assertEquals("c9", (staged as WalletAddResult.Staged).change.changeId)
    }

    @Test
    fun walletsRemoveRenameDefaultAndMemberList() = runBlocking {
        val api = api(status = HttpStatusCode.NoContent, body = "")
        assertNull(api.wallets.remove("w1"))
        assertEquals(HttpMethod.Delete, last.method)
        assertEquals("/v1/wallets/w1", last.url.encodedPath)
        assertEquals("https://x2f.example", last.headers[HttpHeaders.Origin])
        assertNull(bodyOf(last))

        api.wallets.rename("w1", "Savings")
        assertEquals(HttpMethod.Put, last.method)
        assertEquals("/v1/wallets/w1/label", last.url.encodedPath)
        assertEquals("Savings", str(bodyOf(last)!!, "label"))

        api.wallets.setDefault("w1")
        assertEquals("/v1/wallets/w1/default", last.url.encodedPath)
        assertEquals(JsonObject(emptyMap()), bodyOf(last))

        // A team member's list has no whole address.
        val list = api(body = """[{"id":"w1","app":"edge","label":"x","addressEnd":"abc123","usableFrom":"2026-11-01T00:00:00.000Z","usable":true,"oneTime":false,"isDefault":true,"inUseByTrade":null}]""")
            .wallets.list()
        assertNull(list.single().address)
        assertTrue(list.single().isDefault)
    }

    @Test
    fun liensListPreviewAndPaid() = runBlocking {
        val liens = api(body = """{"owes":[{"id":"l1","status":"active","amountAtomic":"10","recoveredAtomic":"2","remainingAtomic":"8","rateBps":10000,"defaultRateBps":10000,"fromCode":"AB12","grace":{"mode":"grace","method":"bank","graceUntil":"2026-12-01T00:00:00.000Z","lapsed":false,"paidOffPlatform":false}}],"owedTo":[]}""")
            .liens.list()
        assertEquals("/v1/account/liens", last.url.encodedPath)
        assertEquals("grace", liens.owes.single().grace!!.mode)

        api(body = """{"lienRecoveryAtomic":"0","sellerLienRecoveryAtomic":"5"}""").liens.preview("o1", "100", "w1")
        assertEquals("/v1/account/liens/preview", last.url.encodedPath)
        assertEquals("o1", last.url.parameters["offerId"])
        assertEquals("100", last.url.parameters["amountAtomic"])
        assertEquals("w1", last.url.parameters["walletId"])

        val paid = api(body = """{"status":"repaid","repaidOffPlatformAt":"2026-12-01T00:00:00.000Z"}""").liens.markPaid("l1")
        assertEquals("/v1/account/liens/l1/paid", last.url.encodedPath)
        assertEquals(JsonObject(emptyMap()), bodyOf(last))
        assertEquals("repaid", paid.status)
    }

    @Test
    fun alertsTraderAndStaff() = runBlocking {
        val api = api(body = """[{"id":"a1","kind":"new-login","detail":{"device":"Pixel"},"createdAt":"2026-11-01T00:00:00.000Z","seenAt":null}]""")
        val alerts = api.alerts.list()
        assertEquals("/v1/account/alerts", last.url.encodedPath)
        assertEquals("new-login", alerts.single().kind)
        api.alerts.markSeen("a1")
        assertEquals(HttpMethod.Post, last.method)
        assertEquals("/v1/account/alerts/a1/seen", last.url.encodedPath)

        api.staff.alerts.markSeen("a2")
        assertEquals("https://staff.x2f.example/staff/v1/account/alerts/a2/seen", last.url.toString())
        assertEquals("https://staff.x2f.example", last.headers[HttpHeaders.Origin])
        assertEquals("__Host-x2f_staff=stok", last.headers[HttpHeaders.Cookie])
    }

    @Test
    fun offersCreateSendsNullMinTradesAndOmitsAbsentOptionals() = runBlocking {
        api(status = HttpStatusCode.Created, body = """{"id":"o1"}""").offers.create(
            NewOfferRequest(
                side = "sell",
                currencies = listOf(OfferCurrencyRequest("CAD", listOf(OfferBandRequest(min = "50", max = "2000", marginBps = 150, minTrades = null)))),
                methods = listOf(OfferMethodRequest(methodId = "interac", adjustBps = 0, instructions = "Email me")),
                terms = "Be quick",
            ),
        )
        assertEquals("/v1/offers", last.url.encodedPath)
        val body = bodyOf(last)!!
        assertEquals(setOf("side", "currencies", "methods", "terms"), body.keys)
        val band = body["currencies"]!!.jsonArray[0].jsonObject["bands"]!!.jsonArray[0].jsonObject
        assertEquals(setOf("min", "max", "marginBps", "minTrades"), band.keys)
        assertEquals(JsonNull, band["minTrades"])
        assertEquals(setOf("methodId", "adjustBps", "instructions"), body["methods"]!!.jsonArray[0].jsonObject.keys)
    }

    @Test
    fun offersListPatchTakeAndSwitch() = runBlocking {
        val cards = api(body = """[{"id":"o1","poster":{"displayName":"alice","completedTrades":3,"online":true,"lastSeenAt":null,"typicalMinutes":null,"positivePct":98,"badges":[],"featuredBadges":0,"stage":"building","tradedOverXmr":null,"imported":[],"disputes":{"won":0,"lost":0}},"currency":"CAD","currencies":["CAD"],"rate":"25000","pricing":{"mode":"market","marginBps":150},"amountUnit":"fiat","minAtomic":null,"maxAtomic":null,"minFiatCents":"5000","maxFiatCents":"200000","minTrades":null,"tiers":[{"min":"5000","max":"200000","marginBps":150,"minTrades":null,"methodIds":null}],"methods":[{"methodId":"interac","adjustBps":0}]}]""")
            .offers.list(side = "sell", method = "interac", currency = "CAD", sort = "best")
        assertEquals("/v1/offers", last.url.encodedPath)
        assertEquals("sell", last.url.parameters["side"])
        assertEquals("interac", last.url.parameters["method"])
        assertEquals("CAD", last.url.parameters["currency"])
        assertNull(last.url.parameters["amount"])
        assertEquals("alice", cards.single().poster.displayName)

        api(body = """{"id":"o1","status":"paused"}""").offers.setStatus("o1", "paused")
        assertEquals(HttpMethod.Patch, last.method)
        assertEquals("/v1/offers/o1", last.url.encodedPath)
        assertEquals(mapOf("status" to "paused"), bodyOf(last)!!.mapValues { it.value.jsonPrimitive.content })

        val take = api(body = """{"code":"AB12-CD34","centsPerXmr":"2500000","fiatCents":"25000","maxFiatCents":"200000"}""")
            .offers.take("o1", TakeOfferRequest(amountAtomic = "1000000000000", walletId = "w1", centsPerXmr = "2500000", fiatCents = "25000", methodId = "interac", currency = "CAD"))
        assertEquals("/v1/offers/o1/take", last.url.encodedPath)
        assertEquals(setOf("amountAtomic", "walletId", "centsPerXmr", "fiatCents", "methodId", "currency"), bodyOf(last)!!.keys)
        assertEquals("AB12-CD34", take.code)

        api(body = """{"status":"paused","results":[{"id":"o1","status":"paused"}]}""").offers.switchStatus(OffersSwitchRequest.all("paused"))
        assertEquals("/v1/account/offers/status", last.url.encodedPath)
        assertEquals(JsonPrimitive("all"), bodyOf(last)!!["ids"])
        api(body = """{"status":"live","results":[]}""").offers.switchStatus(OffersSwitchRequest.of(listOf("o1", "o2"), "live"))
        assertEquals(2, bodyOf(last)!!["ids"]!!.jsonArray.size)
    }

    @Test
    fun staffQueueCaseAndLiens() = runBlocking {
        val queue = api(body = """{"settings":{"firstResponseH":2,"largeTradeLimitUsd":5000,"autoAssign":{"on":true,"minutes":15}},"rows":[{"code":"AB12","incidentId":"I-1","status":"open","round":1,"xmr":"1","usd":"125.00","method":"interac","methodName":"Interac","openedBy":"buyer","waitingMs":1000,"replyDueAt":"x","rulingDueAt":"y","deadlineTone":"due","approval":{"waitingFor":"second-approval","proposedBy":"mod1"},"assignee":null,"mine":false,"noReviewer":false,"complyLapsed":false,"graceLapsed":false,"autoAssignAt":null,"autoAssigned":false}],"counts":{"open":1,"overdue":0,"unassigned":1,"needApproval":0}}""")
            .staff.disputes(filter = "free")
        assertEquals("https://staff.x2f.example/staff/v1/disputes?filter=free", last.url.toString())
        assertTrue(queue.rows.single().approval is JsonObject)

        val next = api(body = """{"code":null}""").staff.nextDispute()
        assertEquals("/staff/v1/disputes/next", last.url.encodedPath)
        assertEquals(JsonObject(emptyMap()), bodyOf(last))
        assertNull(next.code)

        api(body = """{"mode":"collect","collectStartedAt":"t","rateRequest":null}""")
            .staff.collectLien("l1", StaffLienCollectRequest(tapId = "tap1"))
        assertEquals("/staff/v1/liens/l1/collect", last.url.encodedPath)
        assertEquals(setOf("tapId"), bodyOf(last)!!.keys)

        api(status = HttpStatusCode.Created, body = """{"id":"r1","status":"pending"}""").staff.proposeLienRate("l1", 5000, "Hardship")
        assertEquals("/staff/v1/liens/l1/rate", last.url.encodedPath)
        assertEquals("5000", str(bodyOf(last)!!, "rateBps"))

        api(body = """{"id":"r1","status":"approved","rateBps":5000}""").staff.approveLienRate("l1", "r1")
        assertEquals("/staff/v1/liens/l1/rate/r1/approve", last.url.encodedPath)
    }

    // ----- engine ownership ------------------------------------------------------------------

    @Test
    fun closeClosesTheDefaultOkHttpEngine() {
        val api = X2fApiEndpoints(trader = X2fSite(baseUrlProvider = { serverUrl }))
        val job = api.engine.coroutineContext[Job]!!
        assertTrue(job.isActive)
        api.close()
        assertFalse(job.isActive)
    }

    @Test
    fun closeLeavesACallerEngineOpen() {
        val engine = MockEngine { respond("", HttpStatusCode.NoContent) }
        val api = X2fApiEndpoints(trader = X2fSite(baseUrlProvider = { serverUrl }), engine = engine)
        api.close()
        assertTrue(engine.coroutineContext[Job]!!.isActive)
        engine.close()
        assertFalse(engine.coroutineContext[Job]!!.isActive)
    }

    // ----- Origin ----------------------------------------------------------------------------

    @Test
    fun everyWriteCarriesOriginDerivedFromServerUrl() = runBlocking {
        serverUrl = "https://X2F.example:8443/base/"
        val api = api(status = HttpStatusCode.NoContent, body = "")
        api.alerts.markSeen("a1")
        assertEquals("https://x2f.example:8443", last.headers[HttpHeaders.Origin])
        assertEquals("/base/v1/account/alerts/a1/seen", last.url.encodedPath)

        // The setting is read on every request.
        serverUrl = "http://10.0.2.2:3001"
        api.wallets.setDefault("w1")
        assertEquals("http://10.0.2.2:3001", last.headers[HttpHeaders.Origin])
        api.wallets.remove("w1")
        assertEquals("http://10.0.2.2:3001", last.headers[HttpHeaders.Origin])

        requests.clear()
        runCatching { api.alerts.list() }
        assertFalse(requests.single().headers.contains(HttpHeaders.Origin))
    }

    @Test
    fun originOverrideWins() = runBlocking {
        val engine = MockEngine { request -> requests += request; respond("", HttpStatusCode.NoContent) }
        val api = X2fApiEndpoints(
            trader = X2fSite(baseUrlProvider = { "http://10.0.2.2:3001" }, webOriginOverride = { "https://x2f.example/" }),
            engine = engine,
        )
        api.alerts.markSeen("a1")
        assertEquals("https://x2f.example", last.headers[HttpHeaders.Origin])
        assertNull(last.headers[HttpHeaders.Cookie])
    }

    @Test
    fun webOriginOfDropsPathDefaultPortAndCase() {
        assertEquals("https://x2f.example", webOriginOf("https://X2F.example:443/v1/"))
        assertEquals("http://localhost:3001", webOriginOf("http://localhost:3001"))
    }

    @Test
    fun jsonBodiesHaveJsonContentType() = runBlocking {
        api(body = TRADE_VIEW).trades.postEvent("AB12", TradeEventRequest(type = "extend"))
        val c = last.body as TextContent
        assertEquals("application/json", c.contentType.withoutParameters().toString())
        assertEquals(setOf("type"), bodyOf(last)!!.keys)
    }

    // ----- errors ----------------------------------------------------------------------------

    @Test
    fun decodesSlowDownWithRetryAfter() = runBlocking {
        val e = expectError { api(HttpStatusCode.TooManyRequests, """{"error":"slow-down","retryAfterSeconds":30}""").wallets.rename("w1", "x") }
        assertEquals(429, e.status)
        assertEquals(X2fApiError.SlowDown(30), e.error)
        assertEquals(30L, e.retryAfterSeconds)
        assertEquals("PUT", e.method)
        assertEquals("/v1/wallets/w1/label", e.path)
    }

    @Test
    fun retryAfterHeaderFillsInWhenBodyHasNone() = runBlocking {
        val e = expectError { api(HttpStatusCode.ServiceUnavailable, """{"error":"busy"}""", mapOf(HttpHeaders.RetryAfter to "12")).chat.open("o") }
        assertEquals(X2fApiError.Busy(12), e.error)
    }

    @Test
    fun decodesTermsRequiredBannedAndBelowMin() = runBlocking {
        val terms = expectError { api(HttpStatusCode.Forbidden, """{"error":"terms-required","version":"2026-11"}""").trades.get("AB12") }
        assertEquals(X2fApiError.TermsRequired(JsonPrimitive("2026-11")), terms.error)

        val banned = expectError { api(HttpStatusCode.Forbidden, """{"error":"banned","kind":"trade","reasonCode":"fraud","until":null}""").offers.mine() }
        assertEquals(X2fApiError.Banned("trade", "fraud", null), banned.error)

        val min = expectError { api(HttpStatusCode.Conflict, """{"error":"below-min-trade","minAtomic":"1000"}""").offers.take("o", TakeOfferRequest(amountAtomic = "1", walletId = "w", centsPerXmr = "1", fiatCents = "1", methodId = "m", currency = "CAD")) }
        assertEquals(X2fApiError.BelowMinTrade("1000"), min.error)
    }

    @Test
    fun unknownCodeKeepsExtras() = runBlocking {
        val e = expectError {
            api(HttpStatusCode.Conflict, """{"error":"too-many-devices","sessions":[{"id":"s1"}]}""").liens.markPaid("l1")
        }
        assertEquals(X2fApiError.Other("too-many-devices"), e.error)
        assertEquals("s1", e.body!!.raw["sessions"]!!.jsonArray[0].jsonObject["id"]!!.jsonPrimitive.content)
    }

    @Test
    fun originRefusedAndNotAuthenticated() = runBlocking {
        val o = expectError { api(HttpStatusCode.Forbidden, """{"error":"origin-refused"}""").wallets.setDefault("w1") }
        assertEquals(X2fApiError.OriginRefused, o.error)
        val n = expectError { api(HttpStatusCode.Unauthorized, """{"error":"not-authenticated"}""").staff.me() }
        assertEquals(X2fApiError.NotAuthenticated, n.error)
    }

    @Test
    fun nonJsonErrorIsUnparsed() = runBlocking {
        val e = expectError { api(HttpStatusCode.BadGateway, "<html>bad gateway</html>").trades.list() }
        assertEquals(X2fApiError.Unparsed(502), e.error)
        assertNull(e.body)
    }

    /**
     * A hostile API nesting arrays 100k deep in a raw `JsonElement` field (a ruling statement, a chat
     * envelope, a key record): kotlinx's tree reader recurses on arrays, so this must be refused as a
     * SerializationException before parsing, never a StackOverflowError out of every fetch.
     */
    @Test
    fun hostileNestingIsASerializationErrorNotAStackOverflow() = runBlocking {
        val deep = "[".repeat(100_000) + "]".repeat(100_000)
        val bodies = listOf<suspend () -> Unit>(
            { api(body = """{"statement":$deep,"sig":"00"}""").trades.rulingStatement("AB12-CD34") },
            { api(body = """{"envelopes":[{"id":"e1","senderRole":"buyer","envelope":$deep,"at":"t"}],"more":false}""").chat.envelopes("C") },
            { api(body = """{"record":$deep}""").chat.key("C") },
        )
        for (call in bodies) {
            val thrown = try {
                call()
                null
            } catch (e: Throwable) {
                e
            }
            assertTrue("got $thrown", thrown is kotlinx.serialization.SerializationException)
        }
        // An error body nested as deep is just unparsed.
        val e = expectError { api(HttpStatusCode.BadGateway, """{"error":"x","detail":$deep}""").trades.list() }
        assertEquals(X2fApiError.Unparsed(502), e.error)
    }

    private suspend fun expectError(block: suspend () -> Unit): X2fApiException {
        try {
            block()
        } catch (e: X2fApiException) {
            return e
        }
        fail("expected X2fApiException")
        throw AssertionError()
    }

    private companion object {
        const val TRADE_VIEW = """{"code":"AB12-CD34","role":"seller","poster":"seller","state":"paid","counterparty":{"displayName":"bob","completedTrades":1,"online":false,"lastSeenAt":null,"typicalMinutes":4.5,"positivePct":100,"badges":["new"],"featuredBadges":1,"stage":"starter","tradedOverXmr":null,"imported":[],"disputes":{"won":0,"lost":0}},"methodId":"interac","paymentInstructions":"pay me","profile":null,"amountAtomic":"1000000000000","fiatCents":"25000","lockedRate":{"currency":"CAD","centsPerXmr":"2500000"},"maxFiatCents":"200000","grown":null,"receivedAtomic":"1000000000000","confirmations":10,"releasable":true,"releasableEtaMin":null,"funding":null,"fee":{"atomic":"12500000"},"extensions":0,"cancelProposedBy":null,"settling":null,"dispute":null,"appealUntil":null,"txHash":null,"takenAt":"2026-11-01T00:00:00.000Z","setupBy":null,"fundBy":null,"fundingSeenAt":null,"fundStartedAt":null,"securedAt":"2026-11-01T00:10:00.000Z","payBy":null,"payWindowMin":30,"paidAt":"2026-11-01T00:20:00.000Z","confirmBy":null,"confirmWindowMin":90,"settleBy":null,"releaseClaimedAt":null,"pausedAt":null,"closedAt":null,"deleteAt":null,"cancelConfirmedAt":null,"cancelConfirmableAt":null,"sellerNudgedAt":null,"nextDeadline":null,"serverNow":"2026-11-01T00:30:00.000Z","counterpartyProblem":false,"cancelWaiting":false}"""
        const val DISPUTE_VIEW = """{"incidentId":"I-1","openedBy":"buyer","reason":"paid","openedAt":"t","afterRefund":false,"dueAt":"t","goalAt":"t","replyDueAt":"t","firstReplyAt":null,"queuePosition":null,"round":1,"status":"ruled","complyBy":null,"moderator":{"name":"mod","joinedAt":"t"},"ruling":{"round":1,"outcome":"release-to-buyer","reason":"proof ok","evidence":["e1"],"moderatorName":"mod","ruledAt":"t","appealUntil":"t","destination":{"walletApp":"cake","addressEnd":"abc123"},"executedAt":null},"appeal":null,"appealWaiting":false,"proofRequest":null,"appealWindowH":48,"serverNow":"t"}"""
    }
}
