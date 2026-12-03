package com.x2f.demo

import com.x2f.demo.core.network.WebAuthnAddKeyFinishRequest
import com.x2f.demo.core.network.WebAuthnFinishRequest
import com.x2f.demo.core.network.WebAuthnLoginFinishRequest
import com.x2f.demo.core.network.WebAuthnLoginResultDto
import com.x2f.demo.core.network.WebAuthnRegisterFinishRequest
import com.x2f.demo.core.network.X2fApiEndpoints
import com.x2f.demo.core.network.X2fApiException
import com.x2f.demo.core.network.X2fCookieJar
import com.x2f.demo.core.network.X2fCookiePersistence
import com.x2f.demo.core.network.X2fJson
import com.x2f.demo.core.network.StoredCookie
import com.x2f.demo.core.network.X2fSite
import io.ktor.client.engine.mock.MockEngine
import io.ktor.client.engine.mock.respond
import io.ktor.client.request.HttpRequestData
import io.ktor.http.Cookie
import io.ktor.http.HttpHeaders
import io.ktor.http.HttpStatusCode
import io.ktor.http.Url
import io.ktor.http.headersOf
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class X2fCookieJarTest {

    private var now = 1_800_000_000_000L // 2027-01-15
    private val persistence = X2fCookiePersistence.InMemory()
    private val jar = X2fCookieJar(persistence) { now }
    private val requests = mutableListOf<HttpRequestData>()

    /** A scripted server: path -> (status, body, Set-Cookie lines). */
    private val routes = HashMap<String, Triple<HttpStatusCode, String, List<String>>>()

    private fun api(cookies: X2fCookieJar = jar) = X2fApiEndpoints(
        trader = X2fSite(baseUrlProvider = { "https://x2f.example" }),
        staff = X2fSite(baseUrlProvider = { "https://staff.x2f.example" }),
        engine = MockEngine { request ->
            requests += request
            val (status, body, setCookies) = routes[request.url.encodedPath] ?: Triple(HttpStatusCode.OK, "{}", emptyList())
            val headers = if (setCookies.isEmpty()) {
                headersOf(HttpHeaders.ContentType, "application/json")
            } else {
                headersOf(HttpHeaders.ContentType to listOf("application/json"), HttpHeaders.SetCookie to setCookies)
            }
            respond(body, status, headers)
        },
        cookies = cookies,
    )

    private fun hostCookie(name: String, value: String, maxAge: Int) =
        "$name=$value; Max-Age=$maxAge; Path=/; HttpOnly; Secure; SameSite=Strict"

    /** What fastify's `reply.clearCookie(name, COOKIE_ATTRS)` sends. */
    private fun cleared(name: String) =
        "$name=; Expires=Thu, 01 Jan 1970 00:00:00 GMT; Path=/; HttpOnly; Secure; SameSite=Strict"

    private val tradesPage = """{"trades":[],"next":null}"""
    private val trader = Url("https://x2f.example/v1/trades")

    private fun cookieHeader(r: HttpRequestData): Map<String, String> =
        r.headers[HttpHeaders.Cookie].orEmpty().split("; ").filter { it.isNotEmpty() }
            .associate { it.substringBefore('=') to it.substringAfter('=') }

    // ----- start -> finish -> authenticated GET ----------------------------------------------------

    @Test
    fun loginStartFinishThenAuthenticatedGetCarriesCookies() = runBlocking {
        routes["/v1/login/webauthn/start"] = Triple(
            HttpStatusCode.OK,
            """{"challengeId":"c1","options":{"challenge":"abc"}}""",
            listOf(hostCookie("__Host-x2f_dev", "dev123", 400 * 86_400)),
        )
        routes["/v1/login/webauthn/finish"] = Triple(
            HttpStatusCode.OK,
            """{"status":"ok"}""",
            listOf(hostCookie("__Host-x2f_session", "sess1", 30 * 86_400)),
        )
        routes["/v1/trades"] = Triple(HttpStatusCode.OK, tradesPage, emptyList())
        val api = api()

        val start = api.webauthn.loginStart()
        assertNull(requests.last().headers[HttpHeaders.Cookie])
        val result = api.webauthn.loginFinish(start.challengeId, buildJsonObject { put("id", "cred") }, "X2F app on Android")
        assertEquals("ok", result.status)
        assertEquals(mapOf("__Host-x2f_dev" to "dev123"), cookieHeader(requests.last()))

        api.trades.list()
        assertEquals(mapOf("__Host-x2f_dev" to "dev123", "__Host-x2f_session" to "sess1"), cookieHeader(requests.last()))

        // The staff host never sees the trader cookies.
        runCatching { api.staff.alerts.markSeen("a1") }
        assertNull(requests.last().headers[HttpHeaders.Cookie])

        // An app restart: a new jar over the same (encrypted) persistence still has the session.
        val restarted = X2fCookieJar(persistence) { now }
        assertEquals("__Host-x2f_dev=dev123; __Host-x2f_session=sess1", restarted.cookieHeader(trader))
        assertEquals(1, persistence.keys.size)
        assertTrue(persistence.keys.single().startsWith("x2f_cookies_v1:"))
        assertFalse(persistence.keys.single().contains("x2f.example"))
    }

    @Test
    fun approvalCookieRidesThePoll() = runBlocking {
        routes["/v1/login/webauthn/finish"] = Triple(
            HttpStatusCode.OK,
            """{"status":"approve-on-device","approvalId":"ap1","number":47,"expiresAt":"2027-01-15T08:05:00.000Z"}""",
            listOf(hostCookie("__Host-x2f_dev", "dev1", 400 * 86_400), hostCookie("__Host-x2f_approval", "appr", 600)),
        )
        val result = api().webauthn.loginFinish("c1", buildJsonObject { }, "X2F app")
        assertEquals("approve-on-device", result.status)
        assertEquals(47, result.number)
        assertEquals("2027-01-15T08:05:00.000Z", result.expiresAt)
        assertEquals(
            "__Host-x2f_dev=dev1; __Host-x2f_approval=appr",
            jar.cookieHeader(Url("https://x2f.example/v1/login/approval/ap1/poll")),
        )
    }

    // ----- rotation, deletion, expiry ------------------------------------------------------------

    @Test
    fun rotationReplacesTheOldValue() = runBlocking {
        jar.addCookie(trader, Cookie("__Host-x2f_session", "old", maxAge = 3600, path = "/", secure = true))
        routes["/v1/trades"] = Triple(HttpStatusCode.OK, tradesPage, emptyList())
        val api = api()
        api.trades.list()
        assertEquals(mapOf("__Host-x2f_session" to "old"), cookieHeader(requests.last()))

        // Any answer may carry the rotated cookie; the transport stores it.
        routes["/v1/trades"] = Triple(HttpStatusCode.OK, tradesPage, listOf(hostCookie("__Host-x2f_session", "new", 30 * 86_400)))
        api.trades.list()
        api.trades.list()
        assertEquals(mapOf("__Host-x2f_session" to "new"), cookieHeader(requests.last()))
        assertEquals("__Host-x2f_session=new", X2fCookieJar(persistence) { now }.cookieHeader(trader))
    }

    @Test
    fun clearedCookieIsRemovedFromMemoryAndDisk() = runBlocking {
        jar.addCookie(trader, Cookie("__Host-x2f_session", "s", maxAge = 3600, path = "/", secure = true))
        routes["/v1/trades"] = Triple(HttpStatusCode.OK, tradesPage, listOf(cleared("__Host-x2f_session")))
        val api = api()
        api.trades.list()
        assertEquals(mapOf("__Host-x2f_session" to "s"), cookieHeader(requests.last()))
        routes["/v1/trades"] = Triple(HttpStatusCode.OK, tradesPage, emptyList())
        api.trades.list()
        assertNull(requests.last().headers[HttpHeaders.Cookie])
        assertTrue(persistence.keys.isEmpty())
    }

    @Test
    fun maxAgeZeroDeletes() = runBlocking {
        jar.addCookie(trader, Cookie("__Host-x2f_approval", "a", maxAge = 600, path = "/", secure = true))
        jar.addCookie(trader, Cookie("__Host-x2f_dev", "d", maxAge = 600, path = "/", secure = true))
        routes["/v1/trades"] = Triple(HttpStatusCode.OK, tradesPage, listOf("__Host-x2f_approval=a; Max-Age=0; Path=/; Secure"))
        api().trades.list()
        assertEquals(listOf("__Host-x2f_dev"), jar.cookieNames(trader))
        assertEquals(listOf("__Host-x2f_dev"), X2fCookieJar(persistence) { now }.cookieNames(trader))
    }

    @Test
    fun expiredCookieIsDroppedOnRead() = runBlocking {
        jar.addCookie(trader, Cookie("__Host-x2f_approval", "a", maxAge = 600, path = "/", secure = true))
        jar.addCookie(trader, Cookie("__Host-x2f_session", "s", maxAge = 3600, path = "/", secure = true))
        now += 601_000
        assertEquals("__Host-x2f_session=s", jar.cookieHeader(trader))
        now += 3_600_000
        assertNull(jar.cookieHeader(trader))
        assertTrue(persistence.keys.isEmpty())
    }

    @Test
    fun sessionCookieWithoutExpiryStaysInMemoryOnly() = runBlocking {
        jar.addCookie(trader, Cookie("__Host-x2f_tmp", "t", path = "/", secure = true))
        assertEquals("__Host-x2f_tmp=t", jar.cookieHeader(trader))
        assertTrue(persistence.keys.isEmpty())
        assertNull(X2fCookieJar(persistence) { now }.cookieHeader(trader))
    }

    // ----- browser rules -------------------------------------------------------------------------

    @Test
    fun prefixAndSecureRulesAreEnforced() = runBlocking {
        // __Host- without Secure, with a Domain, or with another path: ignored.
        jar.addCookie(trader, Cookie("__Host-x2f_session", "a", maxAge = 60, path = "/"))
        jar.addCookie(trader, Cookie("__Host-x2f_session", "b", maxAge = 60, path = "/", secure = true, domain = "x2f.example"))
        jar.addCookie(trader, Cookie("__Host-x2f_session", "c", maxAge = 60, path = "/v1", secure = true))
        // Secure from plain http: ignored. Domain of another site: ignored.
        jar.addCookie(Url("http://x2f.example/"), Cookie("s", "d", maxAge = 60, path = "/", secure = true))
        jar.addCookie(trader, Cookie("s", "e", maxAge = 60, path = "/", domain = "evil.example"))
        assertNull(jar.cookieHeader(trader))

        // A Secure cookie is never sent over http.
        jar.addCookie(trader, Cookie("__Host-x2f_session", "ok", maxAge = 60, path = "/", secure = true))
        assertNull(jar.cookieHeader(Url("http://x2f.example/v1/trades")))
        assertEquals("__Host-x2f_session=ok", jar.cookieHeader(trader))
        // Host-only: not sent to a subdomain.
        assertNull(jar.cookieHeader(Url("https://staff.x2f.example/staff/v1/session")))
    }

    @Test
    fun eventStreamProviderReadsTheSameJar() = runBlocking {
        var base = "https://x2f.example/ "
        val provider = { jar.cookieHeaderFor("${base.trim().trimEnd('/')}/v1/events") }
        assertNull(provider())
        jar.addCookie(trader, Cookie("__Host-x2f_session", "s1", maxAge = 60, path = "/", secure = true))
        assertEquals("__Host-x2f_session=s1", provider())
        jar.addCookie(trader, Cookie("__Host-x2f_session", "s2", maxAge = 60, path = "/", secure = true))
        assertEquals("__Host-x2f_session=s2", provider())
        base = "https://other.example"
        assertNull(provider())
        base = "not a url ::"
        assertNull(provider())
    }

    // ----- secrets never printed -----------------------------------------------------------------

    @Test
    fun cookieValuesNeverInToStringOrErrors() = runBlocking {
        routes["/v1/trades"] = Triple(
            HttpStatusCode.Unauthorized,
            """{"error":"not-logged-in"}""",
            listOf(hostCookie("__Host-x2f_session", "SECRET-SESSION-VALUE", 60)),
        )
        val api = api()
        val e = runCatching { api.trades.list() }.exceptionOrNull() as X2fApiException
        jar.addCookie(trader, Cookie("__Host-x2f_dev", "SECRET-DEV-VALUE", maxAge = 60, path = "/", secure = true))
        val texts = listOf(jar.toString(), e.toString(), e.message.orEmpty(), persistence.toString(), api.cookies.toString())
        for (t in texts) {
            assertFalse(t, t.contains("SECRET-"))
        }
        assertTrue(jar.toString().contains("__Host-x2f_session"))
    }

    @Test
    fun storedCookieToStringRedactsTheValue() {
        val c = StoredCookie(
            name = "__Host-x2f_session", value = "SECRET-STORED-VALUE", domain = "x2f.example",
            hostOnly = true, path = "/", secure = true, httpOnly = true, expiresAt = now + 60_000,
        )
        assertFalse(c.toString().contains("SECRET-"))
        assertTrue(c.toString().contains("__Host-x2f_session"))
        assertTrue(c.toString().contains("<redacted>"))
    }

    // ----- follow-ups: legacy key, server change, vault failure -----------------------------------

    @Test
    fun legacySessionCookieEntryIsDeletedOnInit() {
        val disk = X2fCookiePersistence.InMemory()
        disk.write("session_cookie", "__Host-x2f_session=OLD")
        disk.write("server_url", "https://x2f.example")
        X2fCookieJar(disk) { now }
        assertNull(disk.read("session_cookie"))
        assertEquals("https://x2f.example", disk.read("server_url"))
    }

    @Test
    fun hostChangeClearsTheOldHostsCookies() = runBlocking {
        val old = Url("https://old.example/v1/trades")
        val other = Url("https://other.example/v1/trades")
        jar.addCookie(old, Cookie("__Host-x2f_session", "s", maxAge = 60, path = "/", secure = true))
        jar.addCookie(other, Cookie("__Host-x2f_session", "o", maxAge = 60, path = "/", secure = true))
        assertEquals(2, persistence.keys.size)

        // Same host, different port/path/trailing slash: cookies stay.
        jar.onBaseUrlChanged("https://old.example", "https://old.example:8443/")
        assertEquals("__Host-x2f_session=s", jar.cookieHeader(old))

        jar.onBaseUrlChanged("https://old.example", "https://new.example")
        assertNull(jar.cookieHeader(old))
        assertNull(X2fCookieJar(persistence) { now }.cookieHeader(old))
        assertEquals(setOf(X2fCookieJar.keyOf("other.example")), persistence.keys)
        assertEquals("__Host-x2f_session=o", jar.cookieHeader(other))
    }

    @Test
    fun hostChangeFromSubdomainToParentDropsOnlyTheSubdomainsCookies() = runBlocking {
        val parent = Url("https://x2f.example/v1/trades")
        jar.addCookie(parent, Cookie("__Host-x2f_session", "p", maxAge = 60, path = "/", secure = true))
        jar.addCookie(Url("https://api.x2f.example/"), Cookie("__Host-x2f_session", "a", maxAge = 60, path = "/", secure = true))
        jar.onBaseUrlChanged("https://api.x2f.example", "https://x2f.example")
        assertNull(jar.cookieHeader(Url("https://api.x2f.example/")))
        assertEquals("__Host-x2f_session=p", jar.cookieHeader(parent))
    }

    @Test
    fun hostChangeFromParentToSubdomainKeepsOnlySharedDomainCookies() = runBlocking {
        val parent = Url("https://x2f.example/v1/trades")
        val sub = Url("https://api.x2f.example/v1/trades")
        jar.addCookie(parent, Cookie("__Host-x2f_session", "old", maxAge = 60, path = "/", secure = true))
        jar.addCookie(parent, Cookie("shared", "d", maxAge = 60, path = "/", secure = true, domain = "x2f.example"))
        assertEquals("__Host-x2f_session=old; shared=d", jar.cookieHeader(parent))
        assertEquals("shared=d", jar.cookieHeader(sub))

        jar.onBaseUrlChanged("https://x2f.example", "https://api.x2f.example")
        assertEquals("shared=d", jar.cookieHeader(sub))
        assertEquals("shared=d", jar.cookieHeader(parent))
        // The old host's own __Host- session is gone from disk too.
        assertEquals(listOf("shared"), X2fCookieJar(persistence) { now }.cookieNames(parent))
    }

    @Test
    fun domainCookieOnAPublicSuffixOrIpIsRefused() = runBlocking {
        jar.addCookie(Url("https://evil.com/"), Cookie("track", "x", maxAge = 60, path = "/", secure = true, domain = "com"))
        jar.addCookie(Url("https://evil.com/"), Cookie("track2", "x", maxAge = 60, path = "/", secure = true, domain = ".com"))
        jar.onBaseUrlChanged("https://evil.com", "https://x2f.com")
        assertNull(jar.cookieHeader(Url("https://x2f.com/")))
        assertNull(jar.cookieHeader(Url("https://evil.com/")))

        jar.addCookie(Url("https://10.0.2.2/"), Cookie("ip", "x", maxAge = 60, path = "/", secure = true, domain = "0.2.2"))
        jar.addCookie(Url("https://10.0.2.2/"), Cookie("ip2", "x", maxAge = 60, path = "/", secure = true, domain = "10.0.2.2"))
        assertNull(jar.cookieHeader(Url("https://10.0.2.2/")))
        // Host-only on an IP still works.
        jar.addCookie(Url("https://10.0.2.2/"), Cookie("ip3", "y", maxAge = 60, path = "/", secure = true))
        assertEquals("ip3=y", jar.cookieHeader(Url("https://10.0.2.2/")))
        assertTrue(persistence.keys.all { it == X2fCookieJar.keyOf("10.0.2.2") })
    }

    @Test
    fun failedVaultReadNeverWipesTheStoredEntry() = runBlocking {
        val disk = FailingPersistence()
        X2fCookieJar(disk) { now }.addCookie(trader, Cookie("__Host-x2f_dev", "dev", maxAge = 60, path = "/", secure = true))
        val stored = disk.backing.read(X2fCookieJar.keyOf("x2f.example"))!!

        val jar2 = X2fCookieJar(disk) { now }
        disk.failReads = true
        assertNull(jar2.cookieHeader(trader))
        jar2.addCookie(trader, Cookie("__Host-x2f_session", "s", maxAge = 60, path = "/", secure = true))
        assertEquals("__Host-x2f_session=s", jar2.cookieHeader(trader))
        // The device cookie on disk survives the write that followed the failed read.
        assertEquals(stored, disk.backing.read(X2fCookieJar.keyOf("x2f.example")))

        // The failed read was not cached: once reads work, the disk copy is merged in and the merged
        // list (device cookie kept, session set meanwhile added) is saved.
        disk.failReads = false
        assertEquals(setOf("__Host-x2f_dev", "__Host-x2f_session"), jar2.cookieNames(trader).toSet())
        assertEquals(setOf("__Host-x2f_dev", "__Host-x2f_session"), X2fCookieJar(disk) { now }.cookieNames(trader).toSet())
    }

    @Test
    fun failedVaultWriteKeepsTheCookieInMemoryAndDoesNotCrash() = runBlocking {
        val disk = FailingPersistence()
        disk.backing.write(X2fCookieJar.keyOf("x2f.example"), "stale")
        val failing = X2fCookieJar(disk) { now }
        disk.failWrites = true
        failing.addCookie(trader, Cookie("__Host-x2f_session", "fresh", maxAge = 60, path = "/", secure = true))
        assertEquals("__Host-x2f_session=fresh", failing.cookieHeader(trader))
        // Nothing (stale or plaintext) is left behind for the failed write.
        assertTrue(disk.backing.keys.isEmpty())

        disk.failRemoves = true
        failing.addCookie(trader, Cookie("__Host-x2f_dev", "d", maxAge = 60, path = "/", secure = true))
        failing.clearHost(trader)
        failing.onBaseUrlChanged("https://x2f.example", "https://new.example")
        X2fCookieJar(disk) { now } // legacy cleanup failing does not throw either
        assertNull(failing.cookieHeader(trader))
    }

    @Test
    fun rotationAndLogoutAfterARecoveredReadArePersisted() = runBlocking {
        val disk = FailingPersistence()
        X2fCookieJar(disk) { now }.addCookie(trader, Cookie("__Host-x2f_session", "v1", maxAge = 60, path = "/", secure = true))

        val app = X2fCookieJar(disk) { now }
        disk.failReads = true
        assertNull(app.cookieHeader(trader))
        disk.failReads = false
        assertEquals("__Host-x2f_session=v1", app.cookieHeader(trader)) // read recovered
        app.addCookie(trader, Cookie("__Host-x2f_session", "v2", maxAge = 60, path = "/", secure = true))
        assertEquals("__Host-x2f_session=v2", X2fCookieJar(disk) { now }.cookieHeader(trader))
        app.addCookie(trader, Cookie("__Host-x2f_session", "", path = "/", secure = true)) // logout
        assertNull(X2fCookieJar(disk) { now }.cookieHeader(trader))
    }

    @Test
    fun rotationAndLogoutDuringAReadFailureWinOverTheDiskCopy() = runBlocking {
        val disk = FailingPersistence()
        val seed = X2fCookieJar(disk) { now }
        seed.addCookie(trader, Cookie("__Host-x2f_session", "v1", maxAge = 60, path = "/", secure = true))
        seed.addCookie(trader, Cookie("__Host-x2f_dev", "dev", maxAge = 60, path = "/", secure = true))

        val app = X2fCookieJar(disk) { now }
        disk.failReads = true
        app.addCookie(trader, Cookie("__Host-x2f_session", "v2", maxAge = 60, path = "/", secure = true))
        app.remove(trader, "__Host-x2f_session") // logout while the vault is unreadable
        disk.failReads = false
        assertEquals("__Host-x2f_dev=dev", app.cookieHeader(trader))
        assertEquals("__Host-x2f_dev=dev", X2fCookieJar(disk) { now }.cookieHeader(trader))
    }

    @Test
    fun hostSwitchDuringAReadFailureDeletesTheOldHostsEntry() = runBlocking {
        val disk = FailingPersistence()
        X2fCookieJar(disk) { now }.addCookie(trader, Cookie("__Host-x2f_session", "old", maxAge = 60, path = "/", secure = true))

        val app = X2fCookieJar(disk) { now }
        disk.failReads = true
        app.onBaseUrlChanged("https://x2f.example", "https://new.example")
        disk.failReads = false
        assertNull(app.cookieHeader(trader))
        assertNull(X2fCookieJar(disk) { now }.cookieHeader(trader))
        assertTrue(disk.backing.keys.isEmpty())
    }

    /** Encrypted storage that can be made to fail, as a Keystore error would. */
    private class FailingPersistence : X2fCookiePersistence {
        val backing = X2fCookiePersistence.InMemory()
        var failWrites = false
        var failRemoves = false
        var failReads = false
        override fun read(key: String): String? {
            if (failReads) throw IllegalStateException("keystore unavailable")
            return backing.read(key)
        }
        override fun write(key: String, value: String?) {
            if (value != null && failWrites) throw IllegalStateException("keystore unavailable")
            if (value == null && failRemoves) throw IllegalStateException("keystore unavailable")
            backing.write(key, value)
        }
    }

    @Test
    fun signedResponsesAreRedactedInToString() {
        val response = buildJsonObject { put("signature", "SIGNED-ASSERTION"); put("clientDataJSON", "CDJ") }
        val texts = listOf(
            WebAuthnLoginFinishRequest("c1", response, "X2F app").toString(),
            WebAuthnRegisterFinishRequest("c2", response, "X2F app", "2026-11", termsSignature = JsonPrimitive("TERMS-SIG")).toString(),
            WebAuthnFinishRequest("c3", response).toString(),
            WebAuthnAddKeyFinishRequest("c4", response, "laptop").toString(),
        )
        for (t in texts) {
            assertFalse(t, t.contains("SIGNED-ASSERTION"))
            assertFalse(t, t.contains("CDJ"))
            assertFalse(t, t.contains("TERMS-SIG"))
            assertTrue(t, t.contains("<redacted>"))
        }
        // The wire form still carries the response unchanged.
        val wire = X2fJson.encodeToString(WebAuthnFinishRequest.serializer(), WebAuthnFinishRequest("c3", response))
        assertTrue(wire.contains("SIGNED-ASSERTION"))
    }

    @Test
    fun loginResultDecodesApprovalWait() {
        val r = X2fJson.decodeFromString(
            WebAuthnLoginResultDto.serializer(),
            """{"status":"approve-on-device","approvalId":"ap1","number":10,"expiresAt":"2027-01-15T08:05:00.000Z"}""",
        )
        assertEquals(10, r.number)
        assertEquals("2027-01-15T08:05:00.000Z", r.expiresAt)
        val ok = X2fJson.decodeFromString(WebAuthnLoginResultDto.serializer(), """{"status":"ok"}""")
        assertNull(ok.number)
        assertNull(ok.expiresAt)
    }
}
