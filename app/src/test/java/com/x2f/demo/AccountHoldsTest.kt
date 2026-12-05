package com.x2f.demo

import com.x2f.demo.core.network.X2fApiEndpoints
import com.x2f.demo.core.network.X2fApiException
import com.x2f.demo.core.network.X2fCookieJar
import com.x2f.demo.core.network.X2fSite
import com.x2f.demo.core.state.BanContacts
import com.x2f.demo.core.state.BanCopy
import com.x2f.demo.core.state.BanInForce
import com.x2f.demo.core.state.BanNotice
import com.x2f.demo.core.state.BanTier
import com.x2f.demo.core.state.BanUnfinished
import com.x2f.demo.core.state.FrozenCopy
import com.x2f.demo.core.state.FrozenDispute
import com.x2f.demo.core.state.FrozenState
import com.x2f.demo.core.state.FrozenWatch
import com.x2f.demo.core.state.asAccountHoldsApi
import com.x2f.demo.core.state.banTier
import com.x2f.demo.core.state.banViewOf
import com.x2f.demo.core.state.frozenWatchStaysOn
import com.x2f.demo.core.state.parseBanNotice
import com.x2f.demo.core.state.parseFreeze
import com.x2f.demo.core.security.SENSITIVE_ROUTES
import com.x2f.demo.model.DemoRoute
import io.ktor.client.engine.mock.MockEngine
import io.ktor.client.engine.mock.respond
import io.ktor.http.HttpHeaders
import io.ktor.http.HttpStatusCode
import io.ktor.http.headersOf
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.jsonObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/** AccountFrozen.tsx, AccountBanned.tsx, api/ban.ts and banNotice.ts, ported (AccountHolds.kt). */
class AccountHoldsTest {
    @get:org.junit.Rule
    val timeout: org.junit.rules.Timeout = org.junit.rules.Timeout.seconds(30)

    private fun j(s: String) = Json.parseToJsonElement(s)

    private val dispute = """{"code":"X2F-7K9M-2Q","incidentId":"ABC123456","side":"seller","amountAtomic":"500000000000","counterparty":"bob"}"""

    // ------------------------------------------------------------------------------------------ freeze

    @Test
    fun parseFreeze_theOldestThatNamesItsDispute() {
        val s = parseFreeze(j("""{"freezes":[{"since":"2026-11-01T10:00:00.000Z","dispute":null},{"since":"2026-11-02T10:00:00.000Z","dispute":$dispute}]}"""))
        assertEquals(FrozenState("2026-11-02T10:00:00.000Z", FrozenDispute("X2F-7K9M-2Q", "ABC123456", true, "500000000000", "bob")), s)
        assertEquals("#ABC123456 · Selling 0.500000 XMR to bob", FrozenCopy.disputeLine(s!!.dispute))
        val buyer = parseFreeze(j("""{"freezes":[{"since":"2026-11-02T10:00:00.000Z","dispute":${dispute.replace("\"seller\"", "\"buyer\"").replace("\"ABC123456\"", "null")}}]}"""))
        assertEquals("Buying 0.500000 XMR from bob", FrozenCopy.disputeLine(buyer!!.dispute))
    }

    @Test
    fun parseFreeze_notFrozenOrMalformed_isNull() {
        assertNull(parseFreeze(j("""{"freezes":[]}""")))
        assertNull(parseFreeze(j("""{"freezes":[{"since":"2026-11-01T10:00:00.000Z","dispute":null}]}""")))
        assertNull(parseFreeze(j("""{}""")))
        assertNull(parseFreeze(j("""[]""")))
        assertNull(parseFreeze(null))
        fun with(k: String, v: String) = j("""{"freezes":[{"since":"2026-11-02T10:00:00.000Z","dispute":${JsonObject(j(dispute).jsonObject + (k to j(v)))}}]}""")
        listOf(
            "amountAtomic" to "\"0\"", "amountAtomic" to "\"01\"", "amountAtomic" to "500", "amountAtomic" to "\"1.5\"",
            "side" to "\"both\"", "code" to "\"\"", "counterparty" to "null", "incidentId" to "\"\"", "incidentId" to "5",
        ).forEach { (k, v) -> assertNull("$k=$v", parseFreeze(with(k, v))) }
        // A missing incident ID is malformed (the API always sends it, null when none).
        assertNull(parseFreeze(j("""{"freezes":[{"since":"2026-11-02T10:00:00.000Z","dispute":{"code":"X2F-7K9M-2Q","side":"seller","amountAtomic":"5","counterparty":"bob"}}]}""")))
        assertNull(parseFreeze(j("""{"freezes":[{"since":"yesterday","dispute":$dispute}]}""")))
        assertNull(parseFreeze(j("""{"freezes":[{"since":"2026-11-02T10:00:00.000Z"}]}""")))
        // A malformed entry before a good one: nothing (the web stops there too).
        assertNull(parseFreeze(j("""{"freezes":[5,{"since":"2026-11-02T10:00:00.000Z","dispute":$dispute}]}""")))
    }

    private val frozen = FrozenState("2026-11-02T10:00:00.000Z", FrozenDispute("X2F-7K9M-2Q", null, false, "1", "bob"))

    @Test
    fun frozenWatch_opensOncePerFreeze() = runBlocking {
        val shown = mutableSetOf<String>()
        var opened = 0
        val w = FrozenWatch({ frozen }, shown) { opened++ }
        w.check { DemoRoute.BROWSE }
        assertEquals(1, opened)
        w.check { DemoRoute.BROWSE }
        FrozenWatch({ frozen }, shown) { opened++ }.check { DemoRoute.SETTINGS }
        assertEquals(1, opened)
        // A new freeze (another start) opens again.
        FrozenWatch({ frozen.copy(since = "2026-11-03T10:00:00.000Z") }, shown) { opened++ }.check { DemoRoute.BROWSE }
        assertEquals(2, opened)
    }

    @Test
    fun frozenWatch_neverOverATradePage_waitsForTheNextRoute() = runBlocking {
        var opened = 0
        val w = FrozenWatch({ frozen }, mutableSetOf()) { opened++ }
        w.check { DemoRoute.TRADE_ROOM }
        assertEquals(0, opened)
        assertNotNull(w.waiting)
        w.onRoute(DemoRoute.DISPUTE_ROOM)
        w.onRoute(DemoRoute.ACCOUNT_FROZEN)
        assertEquals(0, opened)
        w.onRoute(DemoRoute.BROWSE)
        assertEquals(1, opened)
        assertNull(w.waiting)
        w.onRoute(DemoRoute.SETTINGS)
        assertEquals(1, opened)
        assertTrue(frozenWatchStaysOn(DemoRoute.MY_TRADES))
        assertFalse(frozenWatchStaysOn(DemoRoute.BROWSE))
    }

    @Test
    fun frozenWatch_notFrozenOrAFailedRead_opensNothing() = runBlocking {
        var opened = 0
        FrozenWatch({ null }, mutableSetOf()) { opened++ }.check { DemoRoute.BROWSE }
        FrozenWatch({ throw java.io.IOException("down") }, mutableSetOf()) { opened++ }.check { DemoRoute.BROWSE }
        assertEquals(0, opened)
    }

    // ------------------------------------------------------------------------------------------ bans

    @Test
    fun parseBanNotice_neverDropsABan() {
        val n = parseBanNotice(
            j(
                """{"bans":[
                {"kind":"site","reasonCode":"terms","until":"2026-12-20T12:00:00.000Z","implementedAt":"2026-12-01T09:30:00.000Z"},
                {"kind":"trade","reasonCode":"fraud","until":null},
                {"kind":"mystery","reasonCode":"abuse","until":"soon"},
                null, "x"],
                "unfinished":[{"code":"X2F-7K9M-2Q","dispute":true},{"code":"X2F-AAAA-BB"},{"nope":1}],
                "contacts":{"matrixUrl":"https://matrix.to/#/x2f","telegramUrl":"","moderatorUrl":"https://x2f.example/mod"}}""",
            ),
        )
        assertEquals(
            listOf(
                BanInForce("site", "terms", "2026-12-20T12:00:00.000Z", false, "2026-12-01T09:30:00.000Z"),
                BanInForce("trade", null, null, true),
                BanInForce("site", "abuse", null, false),
                BanInForce("site", null, null, false),
                BanInForce("site", null, null, false),
            ),
            n.bans,
        )
        assertEquals(listOf(BanUnfinished("X2F-7K9M-2Q", true), BanUnfinished("X2F-AAAA-BB", false)), n.unfinished)
        assertEquals(BanContacts("https://x2f.example/mod", "https://matrix.to/#/x2f", null), n.contacts)
        assertNull(parseBanNotice(j("""{"bans":[]}""")).unfinished)
        assertTrue(parseBanNotice(j("[]")).bans.isEmpty())
    }

    @Test
    fun tiers_L1trade_L2suspension_L3lifetime() {
        assertEquals(BanTier.TRADE, banTier(BanInForce("trade", null, null, true)))
        assertEquals(BanTier.SUSPENSION, banTier(BanInForce("site", "terms", "2026-12-20T12:00:00.000Z", false)))
        assertEquals(BanTier.LIFETIME, banTier(BanInForce("site", "terms", null, true)))
        // An end not known here is never read as lifetime.
        assertEquals(BanTier.SUSPENSION, banTier(BanInForce("site", null, null, false)))

        val susp = BanInForce("site", "trade-problems", "2026-12-20T12:00:00.000Z", false, "2026-12-01T09:30:00.000Z")
        assertEquals("Your suspension will be lifted automatically on 20 Dec 2026, 12:00 UTC.", BanCopy.endText(susp))
        assertEquals("Lifted automatically", BanCopy.endLabel(BanTier.SUSPENSION))
        assertEquals("Problems in trades", BanCopy.reasonText(susp.reasonCode))
        assertEquals("Your account has been suspended", BanCopy.tier(BanTier.SUSPENSION).title)
        assertEquals("Your trade ban ends on 20 Dec 2026, 12:00 UTC.", BanCopy.endText(BanInForce("trade", null, "2026-12-20T12:00:00.000Z", false)))
        assertEquals("Permanent", BanCopy.endText(BanInForce("site", null, null, true)))
        assertEquals(BanCopy.END_UNKNOWN, BanCopy.endText(BanInForce("site", null, null, false)))
        assertEquals("Ends", BanCopy.endLabel(BanTier.LIFETIME))
        assertEquals(BanCopy.REASON_UNKNOWN, BanCopy.reasonText(null))
        assertEquals("Your account has been permanently banned", BanCopy.tier(BanTier.LIFETIME).title)
        assertEquals("Your account has been banned from trading", BanCopy.tier(BanTier.TRADE).title)
    }

    private val noContacts = BanContacts(null, null, null)

    @Test
    fun banView_siteFirst_tradeAfter_unfinishedOnlyUnderASiteBan() {
        val susp = BanInForce("site", "terms", "2026-12-20T12:00:00.000Z", false)
        val later = BanInForce("trade", null, "2027-01-20T12:00:00.000Z", false)
        val earlier = BanInForce("trade", null, "2026-12-10T12:00:00.000Z", false)
        val forGood = BanInForce("trade", null, null, true)
        val u = listOf(BanUnfinished("X2F-7K9M-2Q", false))
        val v = banViewOf(BanNotice(listOf(later, susp), u, noContacts))!!
        assertEquals(susp, v.ban)
        assertEquals(later, v.tradeAfter)
        assertEquals(u, v.unfinished)
        assertEquals("After the suspension is lifted, your trade ban continues until 20 Jan 2027, 12:00 UTC, so new trades stay off until then.", BanCopy.tradeBanAfter(later.until))
        assertNull(banViewOf(BanNotice(listOf(susp, earlier), u, noContacts))!!.tradeAfter)
        assertEquals(forGood, banViewOf(BanNotice(listOf(susp, forGood), u, noContacts))!!.tradeAfter)
        // A lifetime ban, or a suspension whose end is not known, names no trade ban after it.
        assertNull(banViewOf(BanNotice(listOf(BanInForce("site", null, null, true), forGood), u, noContacts))!!.tradeAfter)
        assertNull(banViewOf(BanNotice(listOf(BanInForce("site", null, null, false), forGood), u, noContacts))!!.tradeAfter)
        val tradeOnly = banViewOf(BanNotice(listOf(forGood), u, noContacts))!!
        assertEquals(BanTier.TRADE, tradeOnly.tier)
        assertTrue(tradeOnly.unfinished.isEmpty())
        assertNull(banViewOf(BanNotice(emptyList(), u, noContacts)))
    }

    @Test
    fun banView_links_webOnly_moderatorOnlyWithoutTheChannels() {
        val ban = listOf(BanInForce("site", null, null, true))
        assertEquals(
            listOf("Matrix" to "https://matrix.to/#/x2f", "Telegram" to "https://t.me/x2f"),
            banViewOf(BanNotice(ban, null, BanContacts("https://x2f.example/mod", "https://matrix.to/#/x2f", "https://t.me/x2f")))!!.links,
        )
        assertEquals(listOf("Contact a moderator" to "https://x2f.example/mod"), banViewOf(BanNotice(ban, null, BanContacts("https://x2f.example/mod", null, null)))!!.links)
        assertTrue(banViewOf(BanNotice(ban, null, BanContacts(null, "javascript:alert(1)", "intent://x")))!!.links.isEmpty())
        assertEquals(
            listOf("Contact a moderator" to "https://x2f.example/mod"),
            banViewOf(BanNotice(ban, null, BanContacts("https://x2f.example/mod", "javascript:alert(1)", "intent://x")))!!.links,
        )
    }

    @Test
    fun parseBanNotice_aMissingUntil_isNotPermanent() {
        val b = parseBanNotice(j("""{"bans":[{"kind":"site","reasonCode":"terms"}]}""")).bans.single()
        assertEquals(false, b.permanent)
        assertEquals(BanTier.SUSPENSION, banTier(b))
    }

    @Test
    fun bothNoticesAreSecure() {
        assertTrue(DemoRoute.ACCOUNT_FROZEN in SENSITIVE_ROUTES)
        assertTrue(DemoRoute.BAN_NOTICE in SENSITIVE_ROUTES)
    }

    // ------------------------------------------------------------------------------------------ routes

    @Test
    fun endpoints_readTheNotices_andCountEveryBanned() = runBlocking {
        val endpoints = X2fApiEndpoints(
            trader = X2fSite(baseUrlProvider = { "https://x2f.example" }),
            engine = MockEngine { req ->
                val (status, text) = when ("${req.method.value} ${req.url.encodedPath}") {
                    "GET /v1/account/freeze" -> HttpStatusCode.OK to """{"freezes":[{"since":"2026-11-02T10:00:00.000Z","dispute":$dispute}]}"""
                    "GET /v1/account/ban" -> HttpStatusCode.OK to """{"bans":[{"kind":"site","reasonCode":"terms","until":null}],"contacts":{}}"""
                    "GET /v1/trades" -> HttpStatusCode.Forbidden to """{"error":"banned","kind":"site","reasonCode":"terms","until":null}"""
                    "GET /v1/wallets" -> HttpStatusCode.Forbidden to """{"error":"owner-only"}"""
                    "GET /v1/account/offers" -> HttpStatusCode.Conflict to """{"error":"banned","kind":"site","reasonCode":"terms","until":null}"""
                    else -> HttpStatusCode.NotFound to """{"error":"not-found"}"""
                }
                respond(text, status, headersOf(HttpHeaders.ContentType, "application/json"))
            },
            cookies = X2fCookieJar(),
        )
        val api = endpoints.asAccountHoldsApi()
        assertEquals("X2F-7K9M-2Q", api.freeze()?.dispute?.code)
        assertEquals(BanTier.LIFETIME, banTier(api.ban().bans.single()))
        assertEquals(0L, endpoints.bannedSignals.value)
        val e = runCatching { endpoints.trades.list() }.exceptionOrNull()
        assertTrue(e is X2fApiException)
        assertEquals(1L, endpoints.bannedSignals.value)
        runCatching { endpoints.trades.list() }
        assertEquals(2L, endpoints.bannedSignals.value)
        runCatching { endpoints.wallets.list() }
        assertEquals(2L, endpoints.bannedSignals.value)
        runCatching { endpoints.offers.mine() }
        assertEquals(2L, endpoints.bannedSignals.value)
    }
}
