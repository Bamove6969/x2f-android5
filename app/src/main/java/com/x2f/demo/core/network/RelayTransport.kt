package com.x2f.demo.core.network

import com.x2f.demo.core.crypto.ChatIdentity
import com.x2f.demo.core.crypto.ChatRole
import com.x2f.demo.core.crypto.EscrowEnvelopeV1
import com.x2f.demo.core.escrow.EscrowTransport
import io.ktor.client.HttpClient
import io.ktor.client.engine.HttpClientEngine
import io.ktor.client.engine.okhttp.OkHttp
import io.ktor.client.plugins.websocket.DefaultClientWebSocketSession
import io.ktor.client.plugins.websocket.WebSockets
import io.ktor.client.plugins.websocket.webSocket
import io.ktor.websocket.CloseReason
import io.ktor.websocket.Frame
import io.ktor.websocket.close
import io.ktor.websocket.readText
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.channels.BufferOverflow
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive

/** The relay ended this transport for good (web `TransportClosedError`): [closeCode] 1000 for [RelayTransport.close]. */
class RelayClosedException(val closeCode: Int) : Exception("transport closed ($closeCode)")

/**
 * A relay connection for one role on one trade channel: the port of @x2f/escrow `wsTransport`
 * (packages/escrow/src/transport.ts) against apps/relay/src/server.ts.
 *
 *  - Connects to `<relayUrl>/v1/trade/<encodeURIComponent(code)>` (a WebSocket; the relay is not the API
 *    and gets no API cookies). The relay sends `{"type":"challenge","challenge":<base64 of 32 bytes>}`; this
 *    side answers `{"role","sig"}`, Ed25519 over [EscrowEnvelopeV1.joinMessage] with the trade identity, and
 *    waits for `{"type":"joined"}`. Anything else before the join closes the socket (not our relay).
 *  - Joined: envelopes (objects without a `type` key) go to [next]; `queue-full` fires the reconnect
 *    callbacks (the caller resends); other control frames are ignored. Nothing is verified here: every
 *    frame is untrusted and goes through [EscrowEnvelopeV1.open] in the caller.
 *  - Outgoing envelopes wait in memory until joined. Both queues hold at most [MAX_BUFFERED] frames; the
 *    oldest go first (resends recover them). Delivery is at most once.
 *  - Reconnects with backoff 200, 500, 1000, 2000, 5000 ms (reset after [stableMs] joined); every rejoin
 *    after the first fires the reconnect callbacks. Close codes 4401 (bad join), 4404 (unknown or closed
 *    trade) and 4409 (replaced by a newer socket for the role) end it for good ([RelayClosedException]).
 */
class RelayTransport internal constructor(
    relayUrl: String,
    private val code: String,
    private val role: ChatRole,
    private val me: ChatIdentity,
    private val scope: CoroutineScope,
    /** Test seam (Ktor MockEngine); null: OkHttp. */
    engine: HttpClientEngine?,
    private val backoffMs: List<Long>,
    private val stableMs: Long,
) : EscrowTransport {
    /** A relay connection over OkHttp, on its own client (WebSockets only: no API cookies or defaults). */
    constructor(relayUrl: String, code: String, role: ChatRole, me: ChatIdentity, scope: CoroutineScope) :
        this(relayUrl, code, role, me, scope, null, BACKOFF_MS, STABLE_MS)

    private val url = "${checkedRelayUrl(relayUrl)}/v1/trade/${encodeUriComponent(code)}"
    private val client: HttpClient = newClient(engine)
    private val lock = Any()
    private val inbox = Channel<JsonElement>(MAX_BUFFERED, BufferOverflow.DROP_OLDEST)
    private val outbox = ArrayDeque<String>()
    private val wake = Channel<Unit>(Channel.CONFLATED)
    private var lossCbs: List<() -> Unit> = emptyList()
    private var joined = false
    private var everJoined = false
    private var attempts = 0
    private var closed: RelayClosedException? = null
    private var live: DefaultClientWebSocketSession? = null
    private val job: Job

    init {
        require(com.x2f.demo.core.crypto.ChatProtocolV2.isValidTrade(code)) { "relay: invalid channel" }
        job = scope.launch { connectLoop() }
    }

    private fun lost() {
        val cbs = synchronized(lock) { lossCbs }
        for (cb in cbs) cb()
    }

    private fun finish(err: RelayClosedException) {
        synchronized(lock) {
            if (closed != null) return
            closed = err
            joined = false
        }
        inbox.close(err)
        wake.close()
    }

    private suspend fun connectLoop() {
        try {
            connectUntilClosed()
        } finally {
            client.close()
        }
    }

    private suspend fun connectUntilClosed() {
        while (synchronized(lock) { closed == null }) {
            var closeCode: Int? = null
            try {
                client.webSocket(urlString = url) {
                    synchronized(lock) { live = this }
                    try {
                        closeCode = session(this)
                    } finally {
                        synchronized(lock) {
                            if (live === this) live = null
                            joined = false
                        }
                    }
                }
            } catch (e: CancellationException) {
                throw e
            } catch (_: Exception) {
                // Connect or socket failure (the browser's close 1006): try again.
            }
            if (synchronized(lock) { closed != null }) return
            val c = closeCode
            if (c != null && c in FATAL) {
                finish(RelayClosedException(c))
                return
            }
            val wait = synchronized(lock) { backoffMs[minOf(attempts, backoffMs.size - 1)].also { attempts += 1 } }
            delay(wait)
        }
    }

    /** One socket's life; returns the relay's close code, or null when it went without one. */
    private suspend fun session(ws: DefaultClientWebSocketSession): Int? {
        var writer: Job? = null
        var stable: Job? = null
        try {
            for (frame in ws.incoming) {
                if (frame !is Frame.Text) continue
                val msg = try {
                    EscrowEnvelopeV1.parseFrame(frame.readText()) // depth-checked before kotlinx parses it
                } catch (_: Exception) {
                    continue
                }
                if (msg !is JsonObject && msg !is JsonArray) continue
                val obj = msg as? JsonObject
                val type = (obj?.get("type") as? JsonPrimitive)?.takeIf { it.isString }?.content
                if (!synchronized(lock) { joined }) {
                    val challenge = (obj?.get("challenge") as? JsonPrimitive)?.takeIf { it.isString }?.content
                    if (type == "challenge" && challenge != null && EscrowEnvelopeV1.isChallenge(challenge)) {
                        ws.send(Frame.Text(EscrowEnvelopeV1.joinFrame(code, role, challenge, me)))
                    } else if (type == "joined") {
                        val again = synchronized(lock) {
                            joined = true
                            everJoined.also { everJoined = true }
                        }
                        stable = ws.launch {
                            delay(stableMs)
                            synchronized(lock) { attempts = 0 }
                        }
                        writer = ws.launch { writeLoop(ws) }
                        wake.trySend(Unit)
                        if (again) lost()
                    } else {
                        ws.close(CloseReason(1000, "")) // anything else before joining is not our relay speaking
                        return null
                    }
                    continue
                }
                if (type == "queue-full") {
                    lost()
                    continue
                }
                if (obj != null && obj.containsKey("type")) continue // other control frames; envelopes have no type key
                inbox.trySend(msg)
            }
            return ws.closeReason.await()?.code?.toInt()
        } finally {
            writer?.cancel()
            stable?.cancel()
        }
    }

    private suspend fun writeLoop(ws: DefaultClientWebSocketSession) {
        for (ignored in wake) {
            while (true) {
                val next = synchronized(lock) { if (joined && live === ws) outbox.removeFirstOrNull() else null } ?: break
                try {
                    ws.send(Frame.Text(next))
                } catch (e: CancellationException) {
                    throw e
                } catch (_: Exception) {
                    return // the socket is gone; the frame is lost (at most once), resends recover it
                }
            }
        }
    }

    override fun send(envelope: JsonObject) {
        val frame = EscrowEnvelopeV1.frameText(envelope)
        synchronized(lock) {
            if (closed != null) return
            if (outbox.size >= MAX_BUFFERED) outbox.removeFirst()
            outbox.addLast(frame)
        }
        wake.trySend(Unit)
    }

    override suspend fun next(): JsonElement = inbox.receive()

    override fun onReconnect(cb: () -> Unit) {
        synchronized(lock) { lossCbs = lossCbs + cb }
    }

    override fun close() {
        val ws = synchronized(lock) { if (closed != null) return else live }
        finish(RelayClosedException(1000))
        if (ws != null) {
            scope.launch {
                runCatching { ws.close(CloseReason(1000, "")) }
                job.cancel()
            }
        } else {
            job.cancel()
        }
    }

    companion object {
        val BACKOFF_MS = listOf(200L, 500L, 1000L, 2000L, 5000L)
        const val STABLE_MS = 10_000L
        const val MAX_BUFFERED = 1000
        /** Relay close codes after which reconnecting cannot help. */
        val FATAL = setOf(4401, 4404, 4409)
        /** The relay's own envelope cap (apps/relay limits.ts maxEnvelopeBytes); larger frames are not ours. */
        const val MAX_FRAME_BYTES = 262_144L

        private val LOOPBACK = setOf("localhost", "127.0.0.1", "[::1]", "::1")

        /**
         * The relay base URL without a trailing slash: `wss://` only (the join signature and every envelope
         * are public anyway, but the relay's identity and the metadata are not), `ws://` only to a loopback
         * host (a local relay in development and tests). No user info, query or fragment.
         */
        internal fun checkedRelayUrl(relayUrl: String): String {
            val trimmed = relayUrl.trim().trimEnd('/')
            val uri = try {
                java.net.URI(trimmed)
            } catch (_: java.net.URISyntaxException) {
                throw IllegalArgumentException("relay: invalid URL")
            }
            val scheme = uri.scheme?.lowercase()
            val host = uri.host?.lowercase()
            require(host != null && host.isNotEmpty()) { "relay: URL needs a host" }
            require(uri.rawUserInfo == null && uri.rawQuery == null && uri.rawFragment == null) { "relay: no user info, query or fragment" }
            require(scheme == "wss" || (scheme == "ws" && host in LOOPBACK)) { "relay: wss:// only (ws:// only to localhost)" }
            return trimmed
        }

        /** A client for the relay only: WebSockets, no cookies, no API defaults. Null [engine]: OkHttp. */
        private fun newClient(engine: HttpClientEngine?): HttpClient {
            val configure: io.ktor.client.HttpClientConfig<*>.() -> Unit = {
                install(WebSockets) { maxFrameSize = MAX_FRAME_BYTES }
            }
            return if (engine != null) HttpClient(engine, configure) else HttpClient(OkHttp, configure)
        }

        /** ECMAScript encodeURIComponent. */
        fun encodeUriComponent(s: String): String {
            val sb = StringBuilder()
            for (b in s.toByteArray(Charsets.UTF_8)) {
                val c = b.toInt() and 0xff
                val ch = c.toChar()
                if (ch in 'A'..'Z' || ch in 'a'..'z' || ch in '0'..'9' || ch in "-_.!~*'()") sb.append(ch) else sb.append("%%%02X".format(c))
            }
            return sb.toString()
        }
    }
}
