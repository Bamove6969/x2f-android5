package com.x2f.demo

import com.x2f.demo.core.auth.PasskeyJson
import com.x2f.demo.core.crypto.ChatState
import com.x2f.demo.core.escrow.LocalEscrowStore
import com.x2f.demo.core.escrow.LocalEscrowVault
import com.x2f.demo.core.network.X2fApiClient
import com.x2f.demo.core.network.X2fCookieJar
import com.x2f.demo.core.network.X2fCookiePersistence
import com.x2f.demo.core.security.PayoutPinStore
import com.x2f.demo.core.state.LiveChatStateStore
import com.x2f.demo.core.state.LiveChatVault
import io.ktor.client.engine.mock.MockEngine
import io.ktor.client.engine.mock.respond
import io.ktor.http.HttpHeaders
import io.ktor.http.HttpStatusCode
import io.ktor.http.Url
import io.ktor.http.headersOf
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.SerializationException
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test

/**
 * Every place that parses untrusted or stored JSON text checks its nesting first
 * (`requireJsonTextDepth`): kotlinx.serialization 1.7.3 reads arrays recursively, so 100k-deep
 * arrays would otherwise throw StackOverflowError, an Error that `catch (e: Exception)` misses.
 */
class JsonTextDepthGuardTest {
    private companion object {
        const val N = 100_000
        val DEEP = "[".repeat(N) + "]".repeat(N)

        /** A deep value under a key the reader does not know, inside an otherwise plausible object. */
        val DEEP_FIELD = """{"x":$DEEP}"""
    }

    private inline fun <T> noError(what: String, block: () -> T): T = try {
        block()
    } catch (e: Error) {
        fail("$what: ${e.javaClass.simpleName} escaped")
        throw e
    }

    @Test
    fun apiClient_healthAndOffers_refuseHostileBodies() = runBlocking {
        for (body in listOf(DEEP, DEEP_FIELD, """{"offers":$DEEP}""")) {
            val accepts = mutableListOf<String?>()
            val engine = MockEngine { request ->
                accepts += request.headers[HttpHeaders.Accept]
                respond(body, HttpStatusCode.OK, headersOf(HttpHeaders.ContentType, "application/json"))
            }
            val client = X2fApiClient(baseUrlProvider = { "https://a.example" }, sessionCookieProvider = { null }, engine = engine)
            // Health: an unreadable body is still a reachable server (as before).
            assertEquals("HTTP 200", noError("checkHealth") { client.checkHealth() }.getOrThrow().status)
            val offers = noError("fetchOffers") { client.fetchOffers() }
            assertTrue("got ${offers.exceptionOrNull()}", offers.exceptionOrNull() is SerializationException)
            assertEquals(listOf("application/json", "application/json"), accepts)
            client.close()
        }
    }

    @Test
    fun passkeyJson_parseObject_refusesHostileText() {
        for (text in listOf(DEEP, DEEP_FIELD)) assertNull(noError("parseObject") { PasskeyJson.parseObject(text) })
        // Ordinary objects still parse.
        assertEquals(setOf("a"), PasskeyJson.parseObject("""{"a":[[1]]}""")!!.keys)
    }

    @Test
    fun cookieJar_aHostileStoredEntryIsNoCookies() {
        val persistence = X2fCookiePersistence.InMemory()
        for (text in listOf(DEEP, DEEP_FIELD)) {
            persistence.write(X2fCookieJar.keyOf("x2f.example"), text)
            val jar = X2fCookieJar(persistence) { 1_800_000_000_000L }
            assertNull(noError("cookieHeader") { jar.cookieHeader(Url("https://x2f.example/")) })
        }
    }

    @Test
    fun localEscrowStore_aHostileStoredRecordIsNone() = runBlocking {
        val code = "ABCD-EFGH-JKMN-PQRS"
        for (text in listOf(DEEP, DEEP_FIELD)) {
            val vault = object : LocalEscrowVault {
                override fun read(key: String): String? = text
                override fun contains(key: String): Boolean = true
                override fun write(key: String, value: String) = Unit
            }
            val store = LocalEscrowStore(vault, Dispatchers.Unconfined)
            assertNull(noError("read") { store.read(code) })
            assertNull(noError("readConfirmed") { store.readConfirmed(code) })
        }
    }

    @Test
    fun payoutPinStore_aHostileStoredPinIsNotAPin() = runBlocking {
        val address = "4TestBuyerPayoutAddressOnlyForVectorsNotARealMoneroAddress0000000000000000000000000000000"
        for (text in listOf(DEEP, DEEP_FIELD)) {
            val vault = PayoutPinStoreTest.FakePinVault().apply { entries[PayoutPinStore.keyOf(address)] = text }
            val store = PayoutPinStore(vault, Dispatchers.Unconfined) { 1_000L }
            assertNull(noError("pinOf") { store.pinOf(address) })
            assertFalse(noError("isPinned") { store.isPinned(address) })
        }
    }

    @Test
    fun liveChatStateStore_aHostileSavedStateIsReset() {
        val channel = "ABCD-EFGH-JKMN-PQRS"
        for (text in listOf(DEEP, DEEP_FIELD)) {
            val map = HashMap<String, String>()
            val vault = object : LiveChatVault {
                override fun read(key: String): String? = map[key]
                override fun contains(key: String): Boolean = map.containsKey(key)
                override fun write(key: String, value: String) {
                    map[key] = value
                }
                override fun remove(key: String) {
                    map.remove(key)
                }
            }
            map["x2f.chat.state.v2.$channel"] = text
            val loaded = noError("load") { LiveChatStateStore(vault).load(channel) }
            assertTrue(loaded.resetNow && loaded.resyncRequired)
            assertEquals(ChatState.new(channel), loaded.state)
        }
    }
}
