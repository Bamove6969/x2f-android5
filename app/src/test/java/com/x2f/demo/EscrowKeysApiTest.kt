package com.x2f.demo

import com.x2f.demo.core.crypto.KeySyncException
import com.x2f.demo.core.crypto.SyncReader
import com.x2f.demo.core.crypto.TradeCopy
import com.x2f.demo.core.crypto.UnlockEnvelope
import com.x2f.demo.core.network.PutTradeResult
import com.x2f.demo.core.network.ReaderState
import com.x2f.demo.core.network.X2fApiEndpoints
import com.x2f.demo.core.network.X2fApiException
import com.x2f.demo.core.network.X2fSite
import io.ktor.client.engine.mock.MockEngine
import io.ktor.client.engine.mock.respond
import io.ktor.http.HttpHeaders
import io.ktor.http.HttpStatusCode
import io.ktor.http.content.TextContent
import io.ktor.http.headersOf
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test

/** The `/v1/escrow-keys` routes (contract; web keySync.ts httpKeySyncApi, tradeKeys.ts httpReaderState / httpUnlockMethods). */
class EscrowKeysApiTest {
    @get:org.junit.Rule
    val timeout: org.junit.rules.Timeout = org.junit.rules.Timeout.seconds(30)

    private class Call(val method: String, val path: String, val body: String?)

    private val calls = mutableListOf<Call>()

    /** Answers every request with [answer] (status to body). */
    private fun api(answer: (Call) -> Pair<Int, String>) = X2fApiEndpoints(
        trader = X2fSite(baseUrlProvider = { "https://x2f.example" }),
        engine = MockEngine { req ->
            val c = Call(req.method.value, req.url.encodedPath, (req.body as? TextContent)?.text)
            synchronized(calls) { calls += c }
            val (status, text) = answer(c)
            respond(text, HttpStatusCode.fromValue(status), headersOf(HttpHeaders.ContentType, "application/json"))
        },
    ).escrowKeys

    private fun last() = synchronized(calls) { calls.last() }

    private suspend fun apiRefused(block: suspend () -> Unit): KeySyncException {
        try {
            block()
        } catch (e: KeySyncException) {
            assertEquals(KeySyncException.API, e.code)
            return e
        }
        fail("expected api")
        throw AssertionError()
    }

    private val key = "ab".repeat(32)

    @Test
    fun readersAndTheTradeListAreReadStrictly() = runBlocking<Unit> {
        val a = api { c ->
            when (c.path) {
                "/v1/escrow-keys/readers" -> 200 to """{"readers":[{"id":"h","memberId":null,"memberName":null,"publicKey":"$key"},{"id":"m","memberId":"x","memberName":"Ann","publicKey":"$key"}]}"""
                "/v1/escrow-keys/trades" -> 200 to """{"trades":[{"code":"AAAA-BBBB-CCCC-DDDD","version":1764800000123,"updatedAt":"2026-12-04T00:00:00Z"}]}"""
                else -> 200 to """{"codes":["AAAA-BBBB-CCCC-DDDD"]}"""
            }
        }
        assertEquals(listOf(SyncReader("h", key), SyncReader("m", key)), a.readers())
        assertEquals("GET", last().method)
        assertEquals(listOf("AAAA-BBBB-CCCC-DDDD" to 1764800000123L), a.listTrades())
        assertEquals(listOf("AAAA-BBBB-CCCC-DDDD"), a.resealCodes())
        assertEquals("/v1/escrow-keys/reseal", last().path)

        for (bad in listOf(
            """{"readers":[{"id":"h"}]}""",
            """{"readers":[{"id":5,"publicKey":"$key"}]}""",
            """{"readers":{}}""",
            """{}""",
            """[]""",
        )) {
            apiRefused { api { 200 to bad }.readers() }
        }
        apiRefused { api { 200 to """{"trades":[{"code":"C","version":"7"}]}""" }.listTrades() }
        apiRefused { api { 200 to """{"codes":[5]}""" }.resealCodes() }
    }

    @Test
    fun aTradePutSendsTheCopyAndAStaleAnswerSaysTheStoredVersion() = runBlocking<Unit> {
        val copy = TradeCopy("CT", listOf(TradeCopy.Wrap("h", "W1"), TradeCopy.Wrap("m", "W2")))
        assertEquals(PutTradeResult.Ok, api { 200 to """{"version":9}""" }.putTrade("AAAA-BBBB-CCCC-DDDD", 9, copy))
        assertEquals("PUT", last().method)
        assertEquals("/v1/escrow-keys/trades/AAAA-BBBB-CCCC-DDDD", last().path)
        val body = Json.parseToJsonElement(last().body!!).jsonObject
        assertEquals("9", body["version"]!!.jsonPrimitive.content)
        assertFalse(body["version"]!!.jsonPrimitive.isString)
        assertEquals("CT", body["ciphertext"]!!.jsonPrimitive.content)
        assertEquals(listOf("h:W1", "m:W2"), body["wraps"]!!.jsonArray.map { it.jsonObject.let { w -> w["readerId"]!!.jsonPrimitive.content + ":" + w["wrapped"]!!.jsonPrimitive.content } })

        assertEquals(PutTradeResult.Stale(12), api { 409 to """{"error":"stale-version","version":12}""" }.putTrade("C", 9, copy))
        // Web `Number(version) || 0`.
        assertEquals(PutTradeResult.Stale(0), api { 409 to """{"error":"stale-version"}""" }.putTrade("C", 9, copy))
        assertEquals(PutTradeResult.Stale(0), api { 409 to "nope" }.putTrade("C", 9, copy))
        val e = apiRefused { api { 400 to """{"error":"holder-wrap-missing"}""" }.putTrade("C", 9, copy) }
        assertTrue(e.cause is X2fApiException)
    }

    @Test
    fun aMissingCopyIsNullAndADeleteIsSent() = runBlocking<Unit> {
        val got = api { 200 to """{"code":"C","version":4,"ciphertext":"CT","wrapped":"W","updatedAt":"x"}""" }.getTrade("C")!!
        assertEquals(4L, got.version)
        assertEquals("CT", got.ciphertext)
        assertEquals("W", got.wrapped)
        assertFalse(got.toString().contains("CT"))
        assertNull(api { 404 to """{"error":"not-found"}""" }.getTrade("C"))
        apiRefused { api { 403 to """{"error":"forbidden"}""" }.getTrade("C") }
        apiRefused { api { 200 to """{"version":4,"ciphertext":"CT"}""" }.getTrade("C") }

        api { 204 to "" }.deleteTrade("AAAA-BBBB-CCCC-DDDD")
        assertEquals("DELETE", last().method)
        assertEquals("/v1/escrow-keys/trades/AAAA-BBBB-CCCC-DDDD", last().path)
        apiRefused { api { 500 to """{"error":"internal"}""" }.deleteTrade("C") }
    }

    @Test
    fun theReaderIsReadyNoneOrHidden() = runBlocking<Unit> {
        val r = api {
            200 to """{"id":"r1","publicKey":"$key","unlocks":[{"id":"u1","method":"prf","ref":"CRED","salt":"SALT","envelope":"E1"},{"id":"u2","method":"pgp","ref":"FP","salt":null,"envelope":"E2"}]}"""
        }.readerState() as ReaderState.Ready
        assertEquals("r1", r.reader.id)
        assertEquals(key, r.reader.publicKey)
        assertEquals(listOf("u1", "u2"), r.reader.unlocks.map { it.id })
        assertEquals(UnlockEnvelope("prf", "CRED", "SALT", "E1"), r.reader.unlocks[0].unlock)
        assertEquals(UnlockEnvelope("pgp", "FP", null, "E2"), r.reader.unlocks[1].unlock)
        assertEquals("/v1/escrow-keys/reader", last().path)

        assertEquals(ReaderState.None, api { 404 to """{"error":"not-found"}""" }.readerState())
        assertEquals(ReaderState.Hidden("trade-access-ended"), api { 403 to """{"error":"trade-access-ended"}""" }.readerState())
        apiRefused { api { 401 to """{"error":"not-authenticated"}""" }.readerState() }
        apiRefused { api { 200 to """{"id":"r1","publicKey":"$key","unlocks":[{"method":"prf","ref":"C"}]}""" }.readerState() }
        apiRefused { api { 200 to """{"id":"r1","publicKey":"$key","unlocks":[{"method":"prf","ref":"C","salt":5,"envelope":"E"}]}""" }.readerState() }
        apiRefused { api { 200 to """{"id":"r1","unlocks":[]}""" }.readerState() }
    }

    @Test
    fun aReaderPutCarriesASaltForPrfOnly() = runBlocking<Unit> {
        val id = api { 200 to """{"id":"r9"}""" }.putReader(
            key,
            listOf(UnlockEnvelope("prf", "CRED", "SALT", "E1"), UnlockEnvelope("prf", "CRED2", null, "E3"), UnlockEnvelope("pgp", "FP", "IGNORED", "E2")),
        )
        assertEquals("r9", id)
        assertEquals("PUT", last().method)
        val body = Json.parseToJsonElement(last().body!!).jsonObject
        assertEquals(key, body["publicKey"]!!.jsonPrimitive.content)
        val u = body["unlocks"]!!.jsonArray.map { it.jsonObject }
        assertEquals("SALT", u[0]["salt"]!!.jsonPrimitive.content)
        assertEquals(JsonNull, u[1]["salt"])
        assertFalse(u[2].containsKey("salt"))
        assertFalse(u.any { it.containsKey("id") })
        assertEquals(listOf("prf", "prf", "pgp"), u.map { it["method"]!!.jsonPrimitive.content })
        apiRefused { api { 200 to """{}""" }.putReader(key, emptyList()) }
    }

    @Test
    fun theUnlockMethodsAreParsedStrictlyAndNeverAnAuthenticatorApp() = runBlocking<Unit> {
        val o = api {
            200 to """{"keys":[{"kind":"passkey","label":"Phone","credentialId":"C1"},{"kind":"security-key","label":"Yubi","credentialId":"C2"}],"pgp":[{"fingerprint":"FP","label":"Mine","publicKey":"-----BEGIN"}]}"""
        }.unlockMethods()
        assertEquals(listOf("passkey", "security-key"), o.keys.map { it.kind })
        assertEquals("C2", o.keys[1].credentialId)
        assertEquals("FP", o.pgp.single().fingerprint)
        assertEquals("/v1/escrow-keys/unlock-methods", last().path)
        for (bad in listOf(
            """{"keys":[{"kind":"totp","label":"App","credentialId":"C"}],"pgp":[]}""",
            """{"keys":[{"kind":"passkey","label":"P"}],"pgp":[]}""",
            """{"keys":[],"pgp":[{"fingerprint":"FP","label":"L"}]}""",
            """{"keys":[]}""",
            """{"pgp":[]}""",
        )) {
            apiRefused { api { 200 to bad }.unlockMethods() }
        }
    }
}
