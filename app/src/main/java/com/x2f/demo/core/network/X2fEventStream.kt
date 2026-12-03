package com.x2f.demo.core.network

import io.ktor.client.HttpClient
import io.ktor.client.engine.okhttp.OkHttp
import io.ktor.client.plugins.HttpTimeout
import io.ktor.client.request.header
import io.ktor.client.request.prepareGet
import io.ktor.client.statement.bodyAsChannel
import io.ktor.http.HttpHeaders
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.channels.BufferOverflow
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharedFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asSharedFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.channelFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.jsonObject
import kotlin.math.min
import kotlin.random.Random

/*
 * Client for the trader API's live stream, `GET /v1/events` (apps/api/src/events/routes.ts).
 *
 * Server ground truth (Bamove6969/X2F docs/android-api-contract.md, "Live updates: SSE and push"):
 *  - `text/event-stream`, one JSON object per `data:` line (events/bus.ts `LiveEvent`).
 *  - The stream opens with `retry: 3000`, sends a `:` comment heartbeat every 25 s, and the server
 *    ends every stream after 10 minutes (or at the session's end).
 *  - At most 5 streams per account: beyond that the open is refused with 429 `busy`.
 *  - 401 `not-authenticated` means the session is gone: stop, never retry.
 *  - Events are hints only. There is no history, no replay and no `id:` field today, so anything
 *    published while disconnected is lost: after every (re)connect, repositories must reload state
 *    from the REST routes. [X2fStreamSignal.Resync] is that cue.
 *  - Opening a stream never refreshes the session (it is not user activity).
 */

// ---------------------------------------------------------------------------------------------
// Live events (1:1 with apps/api/src/events/bus.ts `LiveEvent`)
// ---------------------------------------------------------------------------------------------

sealed interface X2fLiveEvent {
    data class Trade(val code: String, val state: String) : X2fLiveEvent
    data class Accepted(val code: String, val by: String) : X2fLiveEvent
    data class Chat(val chat: String) : X2fLiveEvent
    data class Nudge(val from: String, val context: String) : X2fLiveEvent
    data class LoginApproval(val id: String) : X2fLiveEvent
    data class ModeratorJoined(val code: String, val username: String) : X2fLiveEvent
    data class ProofRequested(val code: String, val username: String) : X2fLiveEvent

    /** A `type` this client does not know yet (forward compatible), or a frame that is not JSON. */
    data class Unknown(val type: String?, val raw: String) : X2fLiveEvent

    companion object {
        private val json = Json { ignoreUnknownKeys = true; isLenient = true }

        /** Decodes one `data:` payload. Never throws: anything unexpected becomes [Unknown]. */
        fun decode(data: String): X2fLiveEvent {
            val obj: JsonObject = runCatching { json.parseToJsonElement(data).jsonObject }
                .getOrElse { return Unknown(null, data) }
            fun str(key: String): String? = (obj[key] as? JsonPrimitive)?.takeIf { it.isString }?.contentOrNull
            val type = str("type")
            return when (type) {
                "trade" -> Trade(str("code") ?: return Unknown(type, data), str("state") ?: return Unknown(type, data))
                "accepted" -> Accepted(str("code") ?: return Unknown(type, data), str("by") ?: return Unknown(type, data))
                "chat" -> Chat(str("chat") ?: return Unknown(type, data))
                "nudge" -> Nudge(str("from") ?: return Unknown(type, data), str("context") ?: return Unknown(type, data))
                "login-approval" -> LoginApproval(str("id") ?: return Unknown(type, data))
                "moderator-joined" -> ModeratorJoined(str("code") ?: return Unknown(type, data), str("username") ?: return Unknown(type, data))
                "proof-requested" -> ProofRequested(str("code") ?: return Unknown(type, data), str("username") ?: return Unknown(type, data))
                else -> Unknown(type, data)
            }
        }
    }
}

// ---------------------------------------------------------------------------------------------
// SSE wire parser (WHATWG HTML "event stream interpretation", line based)
// ---------------------------------------------------------------------------------------------

/** One dispatched SSE event. [type] is the `event:` field, "message" when absent. */
data class SseFrame(val type: String, val data: String, val id: String?)

/**
 * Incremental parser, fed one line at a time (without its terminator). Keeps `lastEventId` and
 * `retryMs` across reconnects, as EventSource does; call [resetEvent] when a connection drops so a
 * half-received event is never dispatched.
 */
class SseParser(initialRetryMs: Long) {
    var retryMs: Long = initialRetryMs
        private set

    /** The last `id:` the server sent; null while it sends none (it sends none today). */
    var lastEventId: String? = null
        private set

    private val data = StringBuilder()
    private var hasData = false
    private var eventType: String? = null
    private var pendingId: String? = null
    private var firstLine = true

    fun resetEvent() {
        data.setLength(0)
        hasData = false
        eventType = null
        pendingId = null
        firstLine = true
    }

    /** Returns a frame when [rawLine] is the blank line that ends an event with data, else null. */
    fun feed(rawLine: String): SseFrame? {
        var line = rawLine
        if (firstLine) {
            firstLine = false
            if (line.startsWith('﻿')) line = line.substring(1)
        }
        if (line.isEmpty()) return dispatch()
        if (line[0] == ':') return null // comment (the server's heartbeat)
        val colon = line.indexOf(':')
        val field: String
        var value: String
        if (colon < 0) {
            field = line
            value = ""
        } else {
            field = line.substring(0, colon)
            value = line.substring(colon + 1)
            if (value.startsWith(' ')) value = value.substring(1)
        }
        when (field) {
            "data" -> {
                if (hasData) data.append('\n')
                data.append(value)
                hasData = true
            }
            "event" -> eventType = value
            "id" -> if ('\u0000' !in value) pendingId = value
            "retry" -> if (value.isNotEmpty() && value.all { it in '0'..'9' }) {
                value.toLongOrNull()?.let { retryMs = it }
            }
            else -> Unit // unknown fields are ignored
        }
        return null
    }

    private fun dispatch(): SseFrame? {
        // The id is committed even for an event without data (spec: "set the last event ID buffer").
        pendingId?.let { lastEventId = it.ifEmpty { null } }
        pendingId = null
        if (!hasData) {
            eventType = null
            return null
        }
        val frame = SseFrame(eventType?.ifEmpty { null } ?: "message", data.toString(), lastEventId)
        data.setLength(0)
        hasData = false
        eventType = null
        return frame
    }
}

// ---------------------------------------------------------------------------------------------
// Transport seam (Ktor in production, a fake in unit tests)
// ---------------------------------------------------------------------------------------------

/** The body of an open stream, read line by line. `readLine` returns null at end of stream. */
fun interface SseLineSource {
    suspend fun readLine(): String?
}

/** What the server answered to one `GET /v1/events`. */
class SseResponse(
    val status: Int,
    /** `Retry-After` in seconds when the server sent one (the API does on some 429s). */
    val retryAfterSeconds: Long?,
    val body: SseLineSource,
)

/**
 * Opens one stream and hands it to [handler] for as long as it is read; the connection is released
 * when [handler] returns or throws. Transport failures are thrown (any non-cancellation exception).
 */
fun interface SseConnector {
    suspend fun connect(lastEventId: String?, handler: suspend (SseResponse) -> Unit)
}

/**
 * [SseConnector] over Ktor. Uses the same base URL / session cookie providers as [X2fApiClient].
 * The [client] must not carry a short request timeout (the shared REST client's 8 s would cut every
 * stream): use [X2fEventStream.createHttpClient].
 */
class KtorSseConnector(
    private val client: HttpClient,
    private val baseUrlProvider: () -> String,
    private val sessionCookieProvider: () -> String?,
) : SseConnector {
    override suspend fun connect(lastEventId: String?, handler: suspend (SseResponse) -> Unit) {
        val url = "${baseUrlProvider().trim().trimEnd('/')}/v1/events"
        client.prepareGet(url) {
            header(HttpHeaders.Accept, "text/event-stream")
            header(HttpHeaders.CacheControl, "no-store")
            sessionCookieProvider()?.let { header(HttpHeaders.Cookie, it) }
            // The server sends no ids today and ignores this header; harmless when it ever does.
            if (!lastEventId.isNullOrEmpty()) header("Last-Event-ID", lastEventId)
        }.execute { response ->
            val channel = response.bodyAsChannel()
            handler(
                SseResponse(
                    status = response.status.value,
                    retryAfterSeconds = response.headers[HttpHeaders.RetryAfter]?.trim()?.toLongOrNull(),
                    body = SseLineSource { channel.readUTF8Line(MAX_LINE_CHARS) },
                ),
            )
        }
    }

    private companion object {
        const val MAX_LINE_CHARS = 1 shl 20
    }
}

// ---------------------------------------------------------------------------------------------
// Signals and policy
// ---------------------------------------------------------------------------------------------

sealed interface X2fStreamSignal {
    /** A live event (a hint: the REST routes are the source of truth). */
    data class Event(val event: X2fLiveEvent) : X2fStreamSignal

    /**
     * A stream has just opened (200). Emitted on the first connect too, since anything published
     * between the last REST load and this open was not delivered. Repositories refetch via REST.
     */
    data class Resync(val reconnect: Boolean) : X2fStreamSignal

    /** Connection state changes, for the UI's "live" dot and debugging. */
    data class State(val state: X2fStreamState) : X2fStreamSignal
}

sealed interface X2fStreamState {
    data object Idle : X2fStreamState
    data object Connecting : X2fStreamState
    data object Connected : X2fStreamState

    /** Waiting [delayMs] before connect attempt number [attempt]. */
    data class Waiting(val attempt: Int, val delayMs: Long, val reason: Reason) : X2fStreamState

    /** 401: the session is gone. Terminal until the caller starts the stream again after login. */
    data object LoggedOut : X2fStreamState

    enum class Reason { SERVER_CLOSED, NETWORK, HEARTBEAT_TIMEOUT, BUSY, HTTP_ERROR }
}

data class X2fEventStreamConfig(
    /** Used until the server's `retry:` arrives (the server sends 3000). */
    val initialRetryMs: Long = 3_000,
    /** Silence longer than this (no data, no heartbeat) means the connection is dead. Server beats every 25 s. */
    val heartbeatTimeoutMs: Long = 60_000,
    /** Cap for ordinary failures (network, heartbeat timeout, 5xx). */
    val maxBackoffMs: Long = 60_000,
    /** 429 `busy` (5 streams per account): start here and double. */
    val busyBaseBackoffMs: Long = 30_000,
    val busyMaxBackoffMs: Long = 5 * 60_000,
    /** A stream that stayed open this long counts as healthy: the backoff starts over. */
    val healthyAfterMs: Long = 30_000,
    /** Fraction of each delay that is randomised (0.5 = delay in [d/2, d]). */
    val jitter: Double = 0.5,
)

/**
 * Pure backoff math, separate so tests can pin it. [attempt] counts consecutive failures from 1.
 */
internal object X2fBackoff {
    fun delayMs(
        reason: X2fStreamState.Reason,
        attempt: Int,
        retryMs: Long,
        retryAfterSeconds: Long?,
        config: X2fEventStreamConfig,
        random: Random,
    ): Long {
        val (base, cap) = when (reason) {
            // A clean end (the server's 10-minute cut) after a healthy stream: the server's retry.
            X2fStreamState.Reason.SERVER_CLOSED -> retryMs to config.maxBackoffMs
            X2fStreamState.Reason.BUSY -> config.busyBaseBackoffMs to config.busyMaxBackoffMs
            X2fStreamState.Reason.HTTP_ERROR -> maxOf(retryMs, config.busyBaseBackoffMs / 2) to config.busyMaxBackoffMs
            else -> retryMs to config.maxBackoffMs
        }
        val shift = (attempt - 1).coerceIn(0, 20)
        val exp = min(cap, base.coerceAtLeast(1) shl shift).coerceAtLeast(retryMs.coerceAtMost(cap))
        val jitterSpan = (exp * config.jitter.coerceIn(0.0, 1.0)).toLong()
        val jittered = exp - (if (jitterSpan > 0) random.nextLong(jitterSpan + 1) else 0L)
        // Never sooner than the server's retry, never sooner than its Retry-After.
        val floor = maxOf(retryMs, (retryAfterSeconds ?: 0L) * 1000)
        return maxOf(jittered, floor)
    }
}

// ---------------------------------------------------------------------------------------------
// The stream
// ---------------------------------------------------------------------------------------------

/**
 * One live stream per app process. Hold a single instance (e.g. in the Application / DI graph) and
 * drive it from a process-lifecycle scope:
 *
 * ```
 * ProcessLifecycleOwner.get().lifecycleScope.launch {
 *     ProcessLifecycleOwner.get().repeatOnLifecycle(Lifecycle.State.STARTED) {
 *         eventStream.start(this)   // cancelled when the app goes to the background
 *     }
 * }
 * ```
 *
 * Collect [signals] for events and [X2fStreamSignal.Resync]; read [state] for the connection.
 * The cold [connect] flow is the whole reconnect loop and can also be collected directly.
 */
class X2fEventStream(
    private val connector: SseConnector,
    private val config: X2fEventStreamConfig = X2fEventStreamConfig(),
    private val random: Random = Random.Default,
    private val nowMs: () -> Long = { System.nanoTime() / 1_000_000 },
) {
    private val parser = SseParser(config.initialRetryMs)

    private val _state = MutableStateFlow<X2fStreamState>(X2fStreamState.Idle)
    val state: StateFlow<X2fStreamState> = _state.asStateFlow()

    private val _signals = MutableSharedFlow<X2fStreamSignal>(
        extraBufferCapacity = 64,
        onBufferOverflow = BufferOverflow.DROP_OLDEST,
    )

    /** Events and resyncs from the running stream (hot; started by [start]). */
    val signals: SharedFlow<X2fStreamSignal> = _signals.asSharedFlow()

    private var job: Job? = null

    /**
     * Starts the stream in [scope] unless one is already running (one per process). Cancelling
     * [scope] (the app went to the background) closes the connection. After [X2fStreamState.LoggedOut]
     * the stream stays stopped until [start] is called again, after a new login.
     */
    @Synchronized
    fun start(scope: CoroutineScope): Job {
        job?.takeIf { it.isActive }?.let { return it }
        return scope.launch {
            connect().collect { signal ->
                if (signal is X2fStreamSignal.State) _state.value = signal.state
                else _signals.emit(signal)
            }
        }.also { started ->
            job = started
            started.invokeOnCompletion {
                if (_state.value != X2fStreamState.LoggedOut) _state.value = X2fStreamState.Idle
            }
        }
    }

    @Synchronized
    fun stop() {
        job?.cancel()
        job = null
    }

    /**
     * The reconnect loop as a cold flow. Completes only on 401 (after emitting
     * [X2fStreamState.LoggedOut]); otherwise runs until cancelled.
     */
    fun connect(): Flow<X2fStreamSignal> = channelFlow {
        var attempt = 0 // consecutive failures
        var everConnected = false
        while (true) {
            send(X2fStreamSignal.State(X2fStreamState.Connecting))
            var outcome = Outcome.Network
            var retryAfter: Long? = null
            var openedAt = -1L
            parser.resetEvent()
            try {
                connector.connect(parser.lastEventId) { response ->
                    retryAfter = response.retryAfterSeconds
                    outcome = when {
                        response.status == 401 -> Outcome.LoggedOut
                        response.status == 429 -> Outcome.Busy
                        response.status !in 200..299 -> Outcome.HttpError
                        else -> {
                            openedAt = nowMs()
                            send(X2fStreamSignal.State(X2fStreamState.Connected))
                            send(X2fStreamSignal.Resync(reconnect = everConnected))
                            everConnected = true
                            readUntilEnd(response.body) { send(X2fStreamSignal.Event(it)) }
                        }
                    }
                }
            } catch (e: CancellationException) {
                throw e
            } catch (_: Exception) {
                outcome = Outcome.Network
            }

            if (outcome == Outcome.LoggedOut) {
                send(X2fStreamSignal.State(X2fStreamState.LoggedOut))
                return@channelFlow
            }

            val healthy = openedAt >= 0 && nowMs() - openedAt >= config.healthyAfterMs
            attempt = if (healthy) 1 else attempt + 1
            val reason = when (outcome) {
                Outcome.ServerClosed -> if (healthy) X2fStreamState.Reason.SERVER_CLOSED else X2fStreamState.Reason.NETWORK
                Outcome.HeartbeatTimeout -> X2fStreamState.Reason.HEARTBEAT_TIMEOUT
                Outcome.Busy -> X2fStreamState.Reason.BUSY
                Outcome.HttpError -> X2fStreamState.Reason.HTTP_ERROR
                else -> X2fStreamState.Reason.NETWORK
            }
            val wait = X2fBackoff.delayMs(reason, attempt, parser.retryMs, retryAfter, config, random)
            send(X2fStreamSignal.State(X2fStreamState.Waiting(attempt, wait, reason)))
            delay(wait)
        }
    }

    /** Reads lines until the server ends the stream or the heartbeat goes quiet. */
    private suspend fun readUntilEnd(body: SseLineSource, onEvent: suspend (X2fLiveEvent) -> Unit): Outcome {
        while (true) {
            val read = withTimeoutOrNull(config.heartbeatTimeoutMs) { LineRead(body.readLine()) }
                ?: return Outcome.HeartbeatTimeout
            val line = read.line ?: return Outcome.ServerClosed
            val frame = parser.feed(line) ?: continue
            if (frame.type == "message") onEvent(X2fLiveEvent.decode(frame.data))
        }
    }

    private class LineRead(val line: String?)

    private enum class Outcome { ServerClosed, HeartbeatTimeout, Network, Busy, HttpError, LoggedOut }

    companion object {
        /**
         * An OkHttp client for streaming: no request timeout (a stream lives 10 minutes), a socket
         * read timeout above the heartbeat watchdog so the watchdog decides first.
         */
        fun createHttpClient(config: X2fEventStreamConfig = X2fEventStreamConfig()): HttpClient =
            HttpClient(OkHttp) {
                install(HttpTimeout) {
                    requestTimeoutMillis = HttpTimeout.INFINITE_TIMEOUT_MS
                    connectTimeoutMillis = 10_000
                    socketTimeoutMillis = config.heartbeatTimeoutMs + 15_000
                }
            }

        /** Production wiring with the same providers as [X2fApiClient]. */
        fun create(
            baseUrlProvider: () -> String,
            sessionCookieProvider: () -> String?,
            config: X2fEventStreamConfig = X2fEventStreamConfig(),
        ): X2fEventStream = X2fEventStream(
            KtorSseConnector(createHttpClient(config), baseUrlProvider, sessionCookieProvider),
            config,
        )
    }
}
