package com.x2f.demo

import com.x2f.demo.core.network.SessionProofApi
import com.x2f.demo.core.network.SessionProofResult
import com.x2f.demo.core.network.X2fApiEndpoints
import com.x2f.demo.core.network.X2fCookieJar
import com.x2f.demo.core.network.X2fSite
import com.x2f.demo.core.security.DeviceKeyProvider
import com.x2f.demo.core.security.DeviceSessionProofSigner
import com.x2f.demo.core.security.SessionProofCodec
import com.x2f.demo.core.security.withStrongBoxFallback
import io.ktor.client.engine.mock.MockEngine
import io.ktor.client.engine.mock.respond
import io.ktor.client.request.HttpRequestData
import io.ktor.http.Cookie
import io.ktor.http.Headers
import io.ktor.http.HttpHeaders
import io.ktor.http.HttpMethod
import io.ktor.http.HttpStatusCode
import io.ktor.http.Url
import io.ktor.http.content.TextContent
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.boolean
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.BeforeClass
import org.junit.Test
import java.math.BigInteger
import java.security.AlgorithmParameters
import java.security.KeyFactory
import java.security.KeyPair
import java.security.KeyPairGenerator
import java.security.ProviderException
import java.security.Signature
import java.security.spec.ECGenParameterSpec
import java.security.spec.ECParameterSpec
import java.security.spec.ECPrivateKeySpec
import java.security.spec.X509EncodedKeySpec

class DeviceSessionProofSignerTest {

    companion object {
        private lateinit var v: JsonObject

        @JvmStatic
        @BeforeClass
        fun load() {
            val text = DeviceSessionProofSignerTest::class.java.classLoader!!
                .getResourceAsStream("android-crypto-vectors.json")!!.bufferedReader().use { it.readText() }
            v = Json.parseToJsonElement(text).jsonObject.getValue("sessionProof").jsonObject
        }

        private fun hex(s: String) = ByteArray(s.length / 2) { s.substring(it * 2, it * 2 + 2).toInt(16).toByte() }
        private fun ByteArray.hex() = joinToString("") { "%02x".format(it) }
    }

    private fun str(o: JsonObject, k: String) = o.getValue(k).jsonPrimitive.content
    private val key get() = v.getValue("key").jsonObject

    /** The vector's software key pair (private scalar + SPKI public key). */
    private fun vectorKeyPair(): KeyPair {
        val params = AlgorithmParameters.getInstance("EC").apply { init(ECGenParameterSpec("secp256r1")) }
            .getParameterSpec(ECParameterSpec::class.java)
        val kf = KeyFactory.getInstance("EC")
        val priv = kf.generatePrivate(ECPrivateKeySpec(BigInteger(1, hex(str(key, "privateScalarHex"))), params))
        val pub = kf.generatePublic(X509EncodedKeySpec(hex(str(key, "spkiDerHex"))))
        return KeyPair(pub, priv)
    }

    private class SoftwareKeys(private var pair: KeyPair?) : DeviceKeyProvider {
        var deleted = 0
        override fun keyPair(): KeyPair = pair ?: KeyPairGenerator.getInstance("EC")
            .apply { initialize(ECGenParameterSpec("secp256r1")) }.generateKeyPair().also { pair = it }
        override fun delete() { deleted++; pair = null }
    }

    // ----- vectors -----------------------------------------------------------------------

    @Test
    fun messageBytesMatchVector() {
        val m = SessionProofCodec.message(str(v, "origin"), str(v, "session"), str(v, "challenge"))
        assertEquals(str(v, "messageHex"), m.hex())
        assertEquals(str(v, "message"), String(m, Charsets.UTF_8))
    }

    @Test
    fun spkiAndHeaderMatchVector() {
        val signer = DeviceSessionProofSigner(SoftwareKeys(vectorKeyPair()))
        assertEquals(str(key, "spkiDerHex"), signer.publicKeySpki().hex())
        assertEquals(str(key, "sessionKeyHeader"), signer.sessionKeyHeader())
        assertTrue(SessionProofCodec.isP256Spki(hex(str(key, "spkiDerHex"))))
    }

    @Test
    fun derP1363ConversionsMatchAllSignatureShapes() {
        val sigs = v.getValue("signatures").jsonArray
        assertEquals(3, sigs.size)
        val spki = hex(str(key, "spkiDerHex"))
        val msg = hex(str(v, "messageHex"))
        for (e in sigs) {
            val s = e.jsonObject
            val name = str(s, "name")
            val p1363 = hex(str(s, "p1363Hex"))
            val der = hex(str(s, "derHex"))
            assertEquals(name, str(s, "p1363Hex"), SessionProofCodec.derToP1363(der).hex())
            assertEquals(name, str(s, "derHex"), SessionProofCodec.p1363ToDer(p1363).hex())
            assertEquals(name, str(s, "rHex") + str(s, "sHex"), p1363.hex())
            assertEquals(name, str(s, "p1363Base64url"), SessionProofCodec.base64Url(p1363))
            assertArrayEquals(name, der, SessionProofCodec.base64UrlDecode(str(s, "derBase64url")))
            assertTrue(name, SessionProofCodec.verify(spki, msg, str(s, "p1363Base64url")))
        }
    }

    @Test
    fun allServerCasesMatch() {
        val cases = v.getValue("cases").jsonArray
        assertEquals(8, cases.size)
        for (e in cases) {
            val c = e.jsonObject
            val got = SessionProofCodec.verify(
                hex(str(c, "boundKeySpkiHex")),
                str(c, "message").toByteArray(Charsets.UTF_8),
                str(c, "signature"),
            )
            assertEquals(str(c, "name"), c.getValue("valid").jsonPrimitive.boolean, got)
        }
    }

    // ----- signing -----------------------------------------------------------------------

    @Test
    fun signWithVectorKeyVerifiesAsServerWould() {
        val signer = DeviceSessionProofSigner(SoftwareKeys(vectorKeyPair()))
        val sig = signer.sign(str(v, "origin"), str(v, "session"), str(v, "challenge"))
        assertEquals(86, sig.length)
        assertEquals(64, SessionProofCodec.base64UrlDecode(sig).size)
        assertTrue(SessionProofCodec.verify(hex(str(key, "spkiDerHex")), hex(str(v, "messageHex")), sig))
        // Not valid for another origin (the server's wrong-origin case).
        val other = SessionProofCodec.message("https://evil.example", str(v, "session"), str(v, "challenge"))
        assertFalse(SessionProofCodec.verify(hex(str(key, "spkiDerHex")), other, sig))
    }

    @Test
    fun roundtripWithFreshKeyManyTimes() {
        val keys = SoftwareKeys(null)
        val signer = DeviceSessionProofSigner(keys)
        val spki = signer.publicKeySpki()
        assertEquals(SessionProofCodec.P256_SPKI_LENGTH, spki.size)
        val msg = SessionProofCodec.message(str(v, "origin"), str(v, "session"), str(v, "challenge"))
        // ~1/128 of signatures have a short r or s: enough runs exercise the left-pad path.
        repeat(300) {
            val sig = signer.sign(str(v, "origin"), str(v, "session"), str(v, "challenge"))
            assertTrue(SessionProofCodec.verify(spki, msg, sig))
            // JCA's own P1363 verifier (SunEC) agrees byte-for-byte on the format.
            val ok = Signature.getInstance("SHA256withECDSAinP1363Format").run {
                initVerify(keys.keyPair().public); update(msg); verify(SessionProofCodec.base64UrlDecode(sig))
            }
            assertTrue(ok)
        }
        signer.forgetKey()
        assertEquals(1, keys.deleted)
        assertFalse(spki.contentEquals(signer.publicKeySpki()))
    }

    @Test
    fun derToP1363RefusesMalformed() {
        val good = hex(str(v.getValue("signatures").jsonArray[0].jsonObject, "derHex"))
        val bad = listOf(
            good + byteArrayOf(0),                                            // trailing byte
            good.copyOf(good.size - 1),                                       // truncated
            byteArrayOf(0x31) + good.copyOfRange(1, good.size),               // not SEQUENCE
            hex("3006020100020101"),                                          // r = 0
            hex("30060201ff020101"),                                          // negative r
            hex("3007020200010201" + "01"),                                   // non-minimal r
            hex("302702220001" + "00".repeat(32) + "020101"),                  // oversize
            hex("3081"),                                                      // long form
            // Extra byte inside the SEQUENCE, its length covering it: only the trailing-byte check refuses it.
            hex("3045" + "0220" + "11".repeat(32) + "0220" + "22".repeat(32) + "00"),
        )
        for (b in bad) {
            try {
                SessionProofCodec.derToP1363(b)
                fail("accepted ${b.hex()}")
            } catch (_: IllegalArgumentException) {
            }
        }
    }

    @Test
    fun messageRefusesUnexpectedShapes() {
        val o = str(v, "origin"); val s = str(v, "session"); val c = str(v, "challenge")
        for ((origin, session, challenge) in listOf(
            Triple("https://x2f.example/", s, c),
            Triple("https://x2f.example\nx", s, c),
            Triple(o, s.uppercase(), c),
            Triple(o, s, c.dropLast(1)),
            Triple(o, s, c.dropLast(1) + "="),
        )) {
            try {
                SessionProofCodec.message(origin, session, challenge)
                fail("accepted $origin / $session / $challenge")
            } catch (_: IllegalArgumentException) {
            }
        }
    }

    @Test
    fun spkiRefusesNonP256() {
        val p384 = KeyPairGenerator.getInstance("EC").apply { initialize(ECGenParameterSpec("secp384r1")) }.generateKeyPair()
        try {
            SessionProofCodec.spkiDer(p384.public)
            fail("accepted P-384")
        } catch (_: IllegalArgumentException) {
        }
    }

    @Test
    fun strongBoxFallsBackWhenRefused() {
        val tried = mutableListOf<Boolean>()
        val r = withStrongBoxFallback(true) { sb -> tried += sb; if (sb) throw ProviderException("no StrongBox") else "tee" }
        assertEquals("tee", r)
        assertEquals(listOf(true, false), tried)
        tried.clear()
        assertEquals("sb", withStrongBoxFallback(true) { sb -> tried += sb; "sb" })
        assertEquals(listOf(true), tried)
        tried.clear()
        withStrongBoxFallback(false) { sb -> tried += sb }
        assertEquals(listOf(false), tried)
    }

    // ----- renewal over the typed endpoint -----------------------------------------------

    private val requests = mutableListOf<HttpRequestData>()

    private val jar = X2fCookieJar().apply {
        runBlocking {
            addCookie(Url("https://x2f.example/"), Cookie("__Host-x2f_session", "tok", maxAge = 3600, path = "/", secure = true, httpOnly = true))
        }
    }

    private fun api(vararg answers: Pair<HttpStatusCode, String>, setCookie: String? = null): X2fApiEndpoints {
        var n = 0
        val engine = MockEngine { req ->
            requests += req
            val (status, body) = answers[n++]
            val h = Headers.build {
                append(HttpHeaders.ContentType, "application/json")
                if (setCookie != null && n == 2) append(HttpHeaders.SetCookie, setCookie)
            }
            respond(body, status, h)
        }
        return X2fApiEndpoints(
            trader = X2fSite(baseUrlProvider = { "https://x2f.example/" }),
            engine = engine,
            cookies = jar,
        )
    }

    private fun bodyOf(r: HttpRequestData) = Json.parseToJsonElement((r.body as TextContent).text).jsonObject

    @Test
    fun renewSignsChallengeAndReturnsBoundCookie() = runBlocking {
        val token = "A".repeat(43)
        val api = api(
            HttpStatusCode.OK to """{"challenge":"${str(v, "challenge")}","session":"${str(v, "session")}"}""",
            HttpStatusCode.OK to """{"boundUntil":"2026-12-03T00:10:00.000Z"}""",
            setCookie = "__Host-x2f_bound=$token; Path=/; Secure; HttpOnly; SameSite=Strict; Max-Age=600",
        )
        val signer = DeviceSessionProofSigner(SoftwareKeys(vectorKeyPair()))
        val r = api.sessionProof.renew(signer::sign)
        assertEquals(SessionProofResult.Renewed("2026-12-03T00:10:00.000Z", "__Host-x2f_bound=$token"), r)

        assertEquals("/v1/account/session/proof/challenge", requests[0].url.encodedPath)
        assertEquals(HttpMethod.Post, requests[0].method)
        assertEquals(0, bodyOf(requests[0]).size)
        assertEquals("/v1/account/session/proof", requests[1].url.encodedPath)
        assertEquals("https://x2f.example", requests[1].headers[HttpHeaders.Origin])
        val body = bodyOf(requests[1])
        assertEquals(setOf("challenge", "signature"), body.keys)
        assertEquals(str(v, "challenge"), body.getValue("challenge").jsonPrimitive.content)
        // What the server checks: the signature over the message with the Origin it saw.
        val msg = SessionProofCodec.message(requests[1].headers[HttpHeaders.Origin]!!, str(v, "session"), str(v, "challenge"))
        assertTrue(SessionProofCodec.verify(hex(str(key, "spkiDerHex")), msg, body.getValue("signature").jsonPrimitive.content))
        // The proof routes run with the session cookie only (no bound cookie yet).
        assertEquals("__Host-x2f_session=tok", requests[0].headers[HttpHeaders.Cookie])
        assertEquals("__Host-x2f_session=tok", requests[1].headers[HttpHeaders.Cookie])
        // The jar stored the bound cookie from Set-Cookie: the next request sends it, once, with the session.
        assertEquals(listOf("__Host-x2f_session", "__Host-x2f_bound"), jar.cookieNames(Url("https://x2f.example/v1/trades")))
        api.close()
    }

    @Test
    fun boundCookieFromJarIsSentOnceAndRotates() = runBlocking {
        val t1 = "A".repeat(43)
        val t2 = "B".repeat(43)
        val ch = HttpStatusCode.OK to """{"challenge":"${str(v, "challenge")}","session":"${str(v, "session")}"}"""
        val ok = HttpStatusCode.OK to """{"boundUntil":"2026-12-03T00:10:00.000Z"}"""
        val signer = DeviceSessionProofSigner(SoftwareKeys(vectorKeyPair()))
        val bound = { tok: String -> "__Host-x2f_bound=$tok; Max-Age=600; Path=/; HttpOnly; Secure; SameSite=Strict" }
        api(ch, ok, setCookie = bound(t1)).sessionProof.renew(signer::sign)
        val api = api(ch, ok, ok, setCookie = bound(t2))
        api.sessionProof.renew(signer::sign)
        // The next request after the second renewal: one Cookie header, each cookie once, the new bound value.
        runCatching { api.alerts.markSeen("a1") }
        val sent = requests.last().headers.getAll(HttpHeaders.Cookie).orEmpty()
        assertEquals(1, sent.size)
        assertEquals("__Host-x2f_session=tok; __Host-x2f_bound=$t2", sent.single())
        // During the second renewal the old bound cookie still rode along; the server ignores it there.
        assertTrue(requests[requests.size - 2].headers[HttpHeaders.Cookie]!!.contains("__Host-x2f_bound=$t1"))
    }

    @Test
    fun renewMapsErrorsLikeTheWebClient() = runBlocking {
        val signer = DeviceSessionProofSigner(SoftwareKeys(vectorKeyPair()))
        val ch = HttpStatusCode.OK to """{"challenge":"${str(v, "challenge")}","session":"${str(v, "session")}"}"""
        assertEquals(SessionProofResult.NotBound, api(HttpStatusCode.Conflict to """{"error":"not-bound"}""").sessionProof.renew(signer::sign))
        assertEquals(SessionProofResult.NotBound, api(HttpStatusCode.NotFound to """{"error":"not-found"}""").sessionProof.renew(signer::sign))
        assertEquals(SessionProofResult.Gone, api(HttpStatusCode.Unauthorized to """{"error":"not-authenticated"}""").sessionProof.renew(signer::sign))
        assertEquals(SessionProofResult.RetryLater, api(HttpStatusCode.TooManyRequests to """{"error":"slow-down"}""").sessionProof.renew(signer::sign))
        assertEquals(SessionProofResult.RetryLater, api(HttpStatusCode.BadGateway to "<html/>").sessionProof.renew(signer::sign))
        assertEquals(
            SessionProofResult.Failed("session-proof-invalid"),
            api(ch, HttpStatusCode.Unauthorized to """{"error":"session-proof-invalid"}""").sessionProof.renew(signer::sign),
        )
        assertEquals(SessionProofResult.RetryLater, api(ch, HttpStatusCode.ServiceUnavailable to """{"error":"busy"}""").sessionProof.renew(signer::sign))
        // A challenge of the wrong shape is never signed.
        var signed = false
        val badShape = api(HttpStatusCode.OK to """{"challenge":"short","session":"${str(v, "session")}"}""")
        assertEquals(SessionProofResult.Failed(null), badShape.sessionProof.renew { _, _, _ -> signed = true; "x" })
        assertFalse(signed)
    }

    @Test
    fun renewedToStringRedactsCookie() {
        val token = "S3cr3tT0ken".padEnd(43, 'x')
        val r = SessionProofResult.Renewed("2026-12-03T00:10:00.000Z", "__Host-x2f_bound=$token")
        assertFalse(r.toString().contains(token))
        assertTrue(r.toString().contains("<redacted>"))
    }

    @Test
    fun renewKeepsCookieWhenBodyUndecodable() = runBlocking {
        val signer = DeviceSessionProofSigner(SoftwareKeys(vectorKeyPair()))
        val token = "C".repeat(43)
        val ch = HttpStatusCode.OK to """{"challenge":"${str(v, "challenge")}","session":"${str(v, "session")}"}"""
        val withCookie = api(ch, HttpStatusCode.OK to "not json", setCookie = "__Host-x2f_bound=$token; Path=/; Secure; HttpOnly; Max-Age=600")
        assertEquals(SessionProofResult.Renewed(null, "__Host-x2f_bound=$token"), withCookie.sessionProof.renew(signer::sign))
        assertEquals(SessionProofResult.RetryLater, api(ch, HttpStatusCode.OK to "not json").sessionProof.renew(signer::sign))
    }

    @Test
    fun renewMapsTransportFailuresButPropagatesCancellation() = runBlocking {
        val signer = DeviceSessionProofSigner(SoftwareKeys(vectorKeyPair()))
        fun failing(t: Throwable) = X2fApiEndpoints(
            trader = X2fSite(baseUrlProvider = { "https://x2f.example" }),
            engine = MockEngine { throw t },
        )
        assertEquals(SessionProofResult.RetryLater, failing(IllegalStateException("engine")).sessionProof.renew(signer::sign))
        assertEquals(SessionProofResult.RetryLater, failing(java.io.IOException("net")).sessionProof.renew(signer::sign))
        try {
            failing(kotlinx.coroutines.CancellationException("stop")).sessionProof.renew(signer::sign)
            fail("cancellation swallowed")
        } catch (_: kotlinx.coroutines.CancellationException) {
        }
    }

    @Test
    fun boundCookieParsing() {
        val t = "b".repeat(43)
        assertEquals("__Host-x2f_bound=$t", SessionProofApi.boundCookieOf(listOf("__Host-x2f_session=zz; Path=/", "__Host-x2f_bound=$t; Path=/")))
        assertNull(SessionProofApi.boundCookieOf(listOf("__Host-x2f_bound=short; Path=/")))
        assertNull(SessionProofApi.boundCookieOf(emptyList()))
    }
}
