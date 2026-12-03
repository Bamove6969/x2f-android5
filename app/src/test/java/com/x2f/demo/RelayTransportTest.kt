package com.x2f.demo

import com.x2f.demo.core.crypto.ChatIdentity
import com.x2f.demo.core.crypto.ChatParticipants
import com.x2f.demo.core.crypto.ChatProtocolV2
import com.x2f.demo.core.crypto.ChatRole
import com.x2f.demo.core.crypto.ChatSodium
import com.x2f.demo.core.crypto.EscrowEnvelopeV1
import com.x2f.demo.core.crypto.PayloadValue
import com.x2f.demo.core.network.RelayClosedException
import com.x2f.demo.core.network.RelayTransport
import io.ktor.client.engine.mock.MockEngine
import io.ktor.client.engine.mock.respond
import io.ktor.client.request.HttpResponseData
import io.ktor.http.Headers
import io.ktor.http.HttpProtocolVersion
import io.ktor.http.HttpStatusCode
import io.ktor.util.date.GMTDate
import io.ktor.websocket.CloseReason
import io.ktor.websocket.Frame
import io.ktor.websocket.WebSocketExtension
import io.ktor.websocket.WebSocketSession
import io.ktor.websocket.readReason
import io.ktor.websocket.readText
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.channels.ReceiveChannel
import kotlinx.coroutines.channels.SendChannel
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test
import java.util.Base64
import java.util.Collections
import java.util.concurrent.atomic.AtomicInteger
import kotlin.coroutines.CoroutineContext

/**
 * RelayTransport (the port of @x2f/escrow wsTransport) against a scripted relay behind Ktor's MockEngine:
 * the engine answers the WebSocket upgrade with 101 and a raw in-memory socket, which Ktor's WebSockets
 * plugin wraps exactly as it wraps OkHttp's. The scripted relay follows apps/relay/src/server.ts: a
 * challenge, the signed join (verified here against the role's key), `joined`, then frames both ways,
 * `queue-full`, and close codes.
 */
class RelayTransportTest {
    private val ids = ChatRole.entries.associateWith { ChatIdentity.fromSeed(EscrowSignalsGoldenVectorsTest.seed("relay/${it.wire}")) }
    private val participants = ChatParticipants(ids.getValue(ChatRole.BUYER).publicKeys, ids.getValue(ChatRole.SELLER).publicKeys, ids.getValue(ChatRole.MOD).publicKeys)
    private val channel = ChatProtocolV2.channelFor("ABCD-EFGH-JKMN-PQRS", "signals")
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)

    @After
    fun tearDown() {
        scope.cancel()
    }

    /** The raw socket the engine hands Ktor: the test plays the relay on the other end. */
    private class RawSocket(override val coroutineContext: CoroutineContext) : WebSocketSession {
        val toClient = Channel<Frame>(Channel.UNLIMITED)
        val fromClient = Channel<Frame>(Channel.UNLIMITED)
        override var masking: Boolean = false
        override var maxFrameSize: Long = Long.MAX_VALUE
        override val incoming: ReceiveChannel<Frame> get() = toClient
        override val outgoing: SendChannel<Frame> get() = fromClient
        override val extensions: List<WebSocketExtension<*>> get() = emptyList()
        override suspend fun flush() {}

        @Deprecated("Use cancel() instead.", ReplaceWith("cancel()", "kotlinx.coroutines.cancel"))
        override fun terminate() {
            toClient.close()
            fromClient.close()
        }

        suspend fun say(text: String) = toClient.send(Frame.Text(text))

        /** The next text frame from the client (null when it closed, with its close code in [closedWith]). */
        suspend fun hear(): String? {
            for (f in fromClient) {
                when (f) {
                    is Frame.Text -> return f.readText()
                    is Frame.Close -> {
                        closedWith = f.readReason()?.code?.toInt()
                        return null
                    }
                    else -> Unit
                }
            }
            return null
        }

        var closedWith: Int? = null

        suspend fun closeWith(code: Int) {
            toClient.send(Frame.Close(CloseReason(code.toShort(), "")))
        }
    }

    private class Relay {
        val urls: MutableList<String> = Collections.synchronizedList(mutableListOf())
        val sockets = Channel<RawSocket>(Channel.UNLIMITED)
        val refuse = AtomicInteger(0)
    }

    private fun relayEngine(relay: Relay) = MockEngine { request ->
        relay.urls += request.url.toString()
        if (relay.refuse.getAndDecrement() > 0) return@MockEngine respond("nope", HttpStatusCode.NotFound)
        val raw = RawSocket(Job() + Dispatchers.Default)
        // The call's context must hold a CompletableJob (Ktor completes it when the session ends).
        relay.sockets.send(raw)
        HttpResponseData(HttpStatusCode.SwitchingProtocols, GMTDate(), Headers.Empty, HttpProtocolVersion.HTTP_1_1, raw, Job() + Dispatchers.Default)
    }

    /** The relay's side of the join: challenge, verify the signed answer against [role]'s key, joined. */
    private suspend fun RawSocket.join(role: ChatRole, n: Int = 0) {
        val challenge = Base64.getEncoder().encodeToString(EscrowSignalsGoldenVectorsTest.bytesOf("challenge/$n", 32))
        say("""{"type":"challenge","challenge":"$challenge"}""")
        val answer = Json.parseToJsonElement(hear()!!).jsonObject
        assertEquals(setOf("role", "sig"), answer.keys)
        assertEquals(role.wire, answer.getValue("role").jsonPrimitive.content)
        val sig = Base64.getDecoder().decode(answer.getValue("sig").jsonPrimitive.content)
        assertTrue("join signature", ChatSodium.ed25519Verify(sig, EscrowEnvelopeV1.joinMessage(channel, role, challenge), ids.getValue(role).signPublic.chunked(2).map { it.toInt(16).toByte() }.toByteArray()))
        say("""{"type":"joined"}""")
    }

    private fun envelope(from: ChatRole, seq: Long): JsonObject =
        EscrowEnvelopeV1.seal(channel, from, seq, "trade.cancel", PayloadValue.EMPTY, ChatRole.entries, ids.getValue(from), participants)

    private fun transport(relay: Relay, role: ChatRole = ChatRole.BUYER) =
        RelayTransport("wss://relay.example.test/", channel, role, ids.getValue(role), scope, relayEngine(relay), backoffMs = listOf(10, 20), stableMs = 50)

    private fun <T> timed(block: suspend () -> T): T = runBlocking { withTimeout(10_000) { block() } }

    @Test
    fun joinsWithASignedChallengeThenCarriesEnvelopesBothWays() = timed {
        val relay = Relay()
        val t = transport(relay)
        val first = envelope(ChatRole.BUYER, 1)
        t.send(first) // before the join: held, then flushed
        val ws = relay.sockets.receive()
        assertEquals("wss://relay.example.test/v1/trade/$channel", relay.urls.single())
        ws.join(ChatRole.BUYER)
        assertEquals(EscrowEnvelopeV1.frameText(first), ws.hear())
        val second = envelope(ChatRole.BUYER, 2)
        t.send(second)
        assertEquals(EscrowEnvelopeV1.frameText(second), ws.hear())
        // Inbound: control frames and non-JSON are dropped; envelopes (no `type` key) and arrays go to next().
        val peer = envelope(ChatRole.SELLER, 1)
        ws.say("not json")
        ws.say("""{"type":"something-new"}""")
        ws.say("42")
        ws.say(EscrowEnvelopeV1.frameText(peer))
        ws.say("""[1]""")
        assertEquals(peer, t.next())
        assertEquals(Json.parseToJsonElement("[1]"), t.next())
        t.close()
        try {
            t.next()
            fail("closed")
        } catch (e: RelayClosedException) {
            assertEquals(1000, e.closeCode)
        }
    }

    @Test
    fun queueFullAndEveryRejoinAskTheCallerToResend() = timed {
        val relay = Relay()
        val t = transport(relay)
        val losses = AtomicInteger()
        t.onReconnect { losses.incrementAndGet() }
        val ws = relay.sockets.receive()
        ws.join(ChatRole.BUYER)
        delay(30)
        assertEquals("the first join is not a loss", 0, losses.get())
        ws.say("""{"type":"queue-full","seq":3}""")
        withTimeout(2000) { while (losses.get() < 1) delay(5) }
        // The relay drops the socket (not a fatal code): the transport reconnects and rejoins.
        ws.closeWith(1011)
        val ws2 = relay.sockets.receive()
        ws2.join(ChatRole.BUYER, 1)
        withTimeout(2000) { while (losses.get() < 2) delay(5) }
        val e = envelope(ChatRole.BUYER, 9)
        t.send(e)
        assertEquals(EscrowEnvelopeV1.frameText(e), ws2.hear())
        assertEquals(2, relay.urls.size)
        t.close()
    }

    @Test
    fun fatalCloseCodesEndTheTransportAfterTheBufferedFrames() = timed {
        for (code in listOf(4401, 4404, 4409)) {
            val relay = Relay()
            val t = transport(relay)
            val ws = relay.sockets.receive()
            ws.join(ChatRole.BUYER)
            val peer = envelope(ChatRole.MOD, 1)
            ws.say(EscrowEnvelopeV1.frameText(peer))
            ws.closeWith(code)
            assertEquals(peer, t.next()) // buffered frames still come first, as on the web
            try {
                t.next()
                fail("$code must end the transport")
            } catch (e: RelayClosedException) {
                assertEquals(code, e.closeCode)
            }
            delay(60)
            assertEquals("no reconnect after $code", 1, relay.urls.size)
        }
    }

    @Test
    fun failedUpgradesAreRetriedWithBackoff() = timed {
        val relay = Relay()
        relay.refuse.set(3)
        val t = transport(relay, ChatRole.SELLER)
        val ws = relay.sockets.receive()
        ws.join(ChatRole.SELLER)
        assertEquals(4, relay.urls.size)
        t.close()
    }

    @Test
    fun anythingButTheJoinBeforeJoiningClosesTheSocket() = timed {
        val relay = Relay()
        val t = transport(relay)
        val ws = relay.sockets.receive()
        ws.say("""{"type":"challenge","challenge":"AAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAB="}""") // not canonical base64 of 32 bytes
        assertEquals(null, ws.hear())
        assertEquals(1000, ws.closedWith)
        // It tries again; an envelope before the join is not our relay speaking either.
        val ws2 = relay.sockets.receive()
        ws2.say(EscrowEnvelopeV1.frameText(envelope(ChatRole.SELLER, 1)))
        assertEquals(null, ws2.hear())
        assertEquals(1000, ws2.closedWith)
        val ws3 = relay.sockets.receive()
        ws3.join(ChatRole.BUYER)
        val peer = envelope(ChatRole.SELLER, 2)
        ws3.say(EscrowEnvelopeV1.frameText(peer))
        assertEquals(peer, t.next()) // nothing from before the join was delivered
        t.close()
    }

    @Test
    fun theOutboxKeepsOnlyTheNewestFramesWhileOffline() = timed {
        val relay = Relay()
        relay.refuse.set(Int.MAX_VALUE)
        val t = transport(relay)
        repeat(RelayTransport.MAX_BUFFERED + 5) { t.send(envelope(ChatRole.BUYER, it.toLong())) }
        relay.refuse.set(0)
        val ws = relay.sockets.receive()
        ws.join(ChatRole.BUYER)
        val firstSeq = Json.parseToJsonElement(ws.hear()!!).jsonObject.getValue("seq").jsonPrimitive.content
        assertEquals("5", firstSeq)
        t.close()
    }

    @Test
    fun hostileDeepFramesAreDroppedWithoutOverflowingTheStack() = timed {
        val deepArray = "[".repeat(100_000) + "]".repeat(100_000)
        val deepObject = "{\"a\":".repeat(100_000) + "1" + "}".repeat(100_000)
        for (text in listOf(deepArray, deepObject)) {
            assertTrue(runCatching { EscrowEnvelopeV1.parseFrame(text) }.exceptionOrNull() is kotlinx.serialization.SerializationException)
        }
        val relay = Relay()
        val t = transport(relay)
        val ws = relay.sockets.receive()
        ws.join(ChatRole.BUYER)
        ws.say(deepArray) // 200 KB: under the relay's 256 KiB frame cap, so it reaches the parser
        ws.say("{\"a\":".repeat(40_000) + "1" + "}".repeat(40_000))
        val peer = envelope(ChatRole.SELLER, 1)
        ws.say(EscrowEnvelopeV1.frameText(peer))
        assertEquals(peer, t.next()) // the deep frames were dropped; the socket and the transport live on
        val mine = envelope(ChatRole.BUYER, 1)
        t.send(mine)
        assertEquals(EscrowEnvelopeV1.frameText(mine), ws.hear())
        assertEquals(1, relay.urls.size)
        t.close()
    }

    @Test
    fun onlyWssRelaysAreAcceptedAndWsOnlyOnLoopback() {
        for (ok in listOf("wss://relay.example.test", "wss://relay.example.test/", "WSS://Relay.Example.Test:8443/r", "ws://localhost:8787", "ws://127.0.0.1:1", "ws://[::1]:9/")) {
            RelayTransport.checkedRelayUrl(ok)
        }
        for (bad in listOf("ws://relay.example.test", "https://relay.example.test", "http://localhost", "wss://", "wss://u:p@relay.example.test", "wss://relay.example.test/?x=1", "wss://relay.example.test/#f", "ws://localhost.example.test", "relay.example.test", "")) {
            assertTrue(bad, runCatching { RelayTransport.checkedRelayUrl(bad) }.exceptionOrNull() is IllegalArgumentException)
        }
        assertTrue(runCatching { RelayTransport("ws://relay.example.test", channel, ChatRole.BUYER, ids.getValue(ChatRole.BUYER), scope) }.exceptionOrNull() is IllegalArgumentException)
    }

    @Test
    fun encodeUriComponentMatchesTheWeb() {
        assertEquals("XGHB-YNXH-VSS1-JW7Y", RelayTransport.encodeUriComponent("XGHB-YNXH-VSS1-JW7Y"))
        assertEquals("a%2Fb%3F%20%C3%A9~*'()!._", RelayTransport.encodeUriComponent("a/b? é~*'()!._"))
    }
}
