package com.x2f.demo.core.network

import com.x2f.demo.core.security.requireJsonTextDepth
import io.ktor.client.HttpClient
import io.ktor.client.engine.okhttp.OkHttp
import io.ktor.client.plugins.HttpTimeout
import io.ktor.client.request.header
import io.ktor.client.request.prepareGet
import io.ktor.client.statement.bodyAsChannel
import io.ktor.http.HttpHeaders
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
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
 *  - 401 (`not-authenticated`, `session-proof-required`, ...) means the session cannot stream: stop,
 *    never retry. 403 `terms-required` / `account-disabled` / `banned` / `second-method-required` /
 *    `recovery-session` / `wrong-account-kind` / `owner-only` / `forbidden` (apps/api/src/auth/sessions.ts
 *    `requireSession`) are terminal too; `recovery-hold` clears with time and is retried. Refusals carry a JSON body
 *    `{ "error": "<code>", ...extra }` (apps/api/src/app.ts error handler).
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
            val obj: JsonObject = runCatching { requireJsonTextDepth(data); json.parseToJsonElement(data).jsonObject }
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
 * [SseConnector] over Ktor. Uses the same base URL provider as [X2fApiEndpoints]; [sessionCookieProvider]
 * reads the shared [X2fCookieJar] ([X2fCookieJar.cookieHeaderFor], wired by [X2fEventStream.create]).
 * The [client] must not carry a short request timeout (the shared REST client's 8 s would cut every
 * stream): use [X2fEventStream.createHttpClient].
 */
class KtorSseConnector(
    private val client: HttpClient,
    private val baseUrlProvider: () -> String,
    /** The `Cookie` header for the exact stream URL (one base-URL read per connect). */
    private val sessionCookieProvider: (requestUrl: String) -> String?,
) : SseConnector {
    override suspend fun connect(lastEventId: String?, handler: suspend (SseResponse) -> Unit) {
        val url = "${baseUrlProvider().trim().trimEnd('/')}/v1/events"
        client.prepareGet(url) {
            header(HttpHeaders.Accept, "text/event-stream")
            header(HttpHeaders.CacheControl, "no-store")
            sessionCookieProvider(url)?.let { header(HttpHeaders.Cookie, it) }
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
        /**
         * Passed to `readUTF8Line` as its limit, but NOT enforced by it: Ktor 2.3's reader keeps
         * waiting for a line terminator rather than failing a longer line, so a peer that never sends
         * one makes `readLine` suspend instead of erroring. What bounds that case is
         * [X2fEventStream]'s heartbeat watchdog: every `readLine` must return within
         * [X2fEventStreamConfig.heartbeatTimeoutMs], or the connection is dropped and reopened (and
         * the socket read timeout of [X2fEventStream.createHttpClient] backs it up). The server's own
         * frames are one small JSON object per `data:` line, far below this.
         */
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
     * [connection] counts the opens of this [X2fEventStream] from 1, so two resyncs never compare
     * equal (see [X2fEventStream.resync]).
     */
    data class Resync(val reconnect: Boolean, val connection: Long = 0) : X2fStreamSignal

    /** Connection state changes, for the UI's "live" dot and debugging. */
    data class State(val state: X2fStreamState) : X2fStreamSignal
}

sealed interface X2fStreamState {
    data object Idle : X2fStreamState
    data object Connecting : X2fStreamState
    data object Connected : X2fStreamState

    /**
     * Waiting [delayMs] before connect attempt number [attempt]. For a refused open ([Reason.BUSY],
     * [Reason.HTTP_ERROR]) [httpStatus] is the status and [errorCode] the server's `error` field
     * (`{ "error": "<code>", ... }`, apps/api/src/app.ts error handler) when it sent one.
     */
    data class Waiting(
        val attempt: Int,
        val delayMs: Long,
        val reason: Reason,
        val httpStatus: Int? = null,
        val errorCode: String? = null,
    ) : X2fStreamState

    /** States after which the loop has stopped and only a new [X2fEventStream.start] restarts it. */
    sealed interface Terminal : X2fStreamState

    /**
     * 401: the session is gone. Terminal until the caller starts the stream again. [errorCode] tells
     * the cases apart (apps/api/src/auth/sessions.ts `requireSession`):
     *  - `not-authenticated` / `outside-login-hours`: log in again;
     *  - `session-proof-required`: the session is alive but its device-bound cookie is missing or
     *    stale (S-085): renew the bound cookie with the device key, then [X2fEventStream.start] again,
     *    rather than sending the user to the login screen.
     */
    data class LoggedOut(val errorCode: String? = null) : Terminal {
        val needsSessionProof: Boolean get() = errorCode == SESSION_PROOF_REQUIRED
    }

    /**
     * 403 with a code that retrying cannot change ([TERMINAL_403_CODES]): the account must act
     * first (accept the Terms, add a second method, leave the recovery session) or cannot use the
     * stream at all (disabled, banned, wrong account kind, a team member without the ability). Terminal until the caller starts the stream again once that is resolved.
     */
    data class Blocked(val httpStatus: Int, val errorCode: String) : Terminal

    enum class Reason { SERVER_CLOSED, NETWORK, HEARTBEAT_TIMEOUT, BUSY, HTTP_ERROR }

    companion object {
        const val SESSION_PROOF_REQUIRED = "session-proof-required"

        /** apps/api/src/auth/sessions.ts `requireSession`: 403s that no retry resolves. */
        val TERMINAL_403_CODES: Set<String> = setOf(
            "terms-required",
            "account-disabled",
            "banned",
            "second-method-required",
            // A recovery session, a non-trader account, or a team member without the stream's
            // ability: the same session is refused the same way on every retry.
            "recovery-session",
            "wrong-account-kind",
            "owner-only",
            "forbidden",
            // Not here: `recovery-hold` `{ holdUntil }`, which clears with time, so it keeps retrying.
        )
    }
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
    /**
     * Fraction of each delay that is randomised (0.5 = delay in [d/2, d]). A delay that would land
     * on the floor (the server's `retry:`, or its `Retry-After`) is spread *above* it instead, by up
     * to this fraction of `retry:` (0.5 = floor + 0..retry/2), so clients cut together by a server
     * restart do not all come back in the same instant.
     */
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
        val jitter = config.jitter.coerceIn(0.0, 1.0)
        val shift = (attempt - 1).coerceIn(0, 20)
        val exp = min(cap, base.coerceAtLeast(1) shl shift).coerceAtLeast(retryMs.coerceAtMost(cap))
        val jitterSpan = (exp * jitter).toLong()
        val jittered = exp - (if (jitterSpan > 0) random.nextLong(jitterSpan + 1) else 0L)
        // Never sooner than the server's retry, never sooner than its Retry-After.
        val floor = maxOf(retryMs, (retryAfterSeconds ?: 0L) * 1000)
        if (jittered > floor) return jittered
        // On the floor (always so for the first retry after a cut): spread upwards instead, so a
        // server restart does not bring every client back at exactly `retry:` ms.
        val above = (retryMs.coerceAtLeast(0) * jitter).toLong()
        return floor + (if (above > 0) random.nextLong(above + 1) else 0L)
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
 * Collect [signals] for events and [X2fStreamSignal.Resync]; read [state] for the connection, and
 * [resync] (a state, so a late subscriber still sees it) for the "reload from REST" cue.
 * The cold [connect] flow is the whole reconnect loop and can also be collected directly.
 *
 * [random] drives every jitter, so tests inject a seeded one.
 */
class X2fEventStream(
    private val connector: SseConnector,
    private val config: X2fEventStreamConfig = X2fEventStreamConfig(),
    private val random: Random = Random.Default,
    private val nowMs: () -> Long = { System.nanoTime() / 1_000_000 },
) {
    private val _state = MutableStateFlow<X2fStreamState>(X2fStreamState.Idle)
    val state: StateFlow<X2fStreamState> = _state.asStateFlow()

    private val _signals = MutableSharedFlow<X2fStreamSignal>(
        extraBufferCapacity = 64,
        onBufferOverflow = BufferOverflow.DROP_OLDEST,
    )

    /**
     * Events and resyncs from the running stream (hot; started by [start]). No replay: an event
     * is a hint of the moment, and a subscriber that arrives late must not act on a stale one. A
     * subscriber that may arrive after the stream opened reads [resync] for the reload cue instead.
     */
    val signals: SharedFlow<X2fStreamSignal> = _signals.asSharedFlow()

    private val _resync = MutableStateFlow<X2fStreamSignal.Resync?>(null)

    /**
     * The latest open's [X2fStreamSignal.Resync], null before the first one. A state, not an event:
     * a repository that starts collecting after the stream opened still gets the cue at once, and
     * several opens in a row conflate into one reload, which is all a refetch needs. Each open
     * carries a new [X2fStreamSignal.Resync.connection], so equal-looking resyncs are never dropped.
     */
    val resync: StateFlow<X2fStreamSignal.Resync?> = _resync.asStateFlow()

    private var job: Job? = null
    private var connections = 0L

    /**
     * Starts the stream in [scope] unless one is already running (one per process). Cancelling
     * [scope] (the app went to the background) closes the connection. After a
     * [X2fStreamState.Terminal] state the stream stays stopped until [start] is called again (after
     * a new login, a renewed device-bound cookie, accepted Terms, ...).
     *
     * Only the current job writes [state]: a job that [stop] replaced can still be completing (its
     * cancellation runs on its own dispatcher), and must not overwrite the new stream's state.
     */
    @Synchronized
    fun start(scope: CoroutineScope): Job {
        job?.takeIf { it.isActive }?.let { return it }
        // LAZY so `job` is assigned before the body runs (an immediate dispatcher would otherwise
        // run it, and drop its first writes as "not current", before `start` returns).
        lateinit var self: Job
        val started = scope.launch(start = CoroutineStart.LAZY) {
            connect().collect { signal ->
                when (signal) {
                    is X2fStreamSignal.State -> setStateIfCurrent(self, signal.state)
                    else -> if (isCurrent(self)) {
                        if (signal is X2fStreamSignal.Resync) _resync.value = signal
                        _signals.emit(signal)
                    }
                }
            }
        }
        self = started
        job = started
        started.invokeOnCompletion {
            synchronized(this) {
                // A replaced job (stop() then start()) completes after the new one started: leave
                // the new one's state alone.
                if (job === started && _state.value !is X2fStreamState.Terminal) _state.value = X2fStreamState.Idle
            }
        }
        started.start()
        return started
    }

    @Synchronized
    fun stop() {
        val current = job ?: return
        job = null
        current.cancel()
        if (_state.value !is X2fStreamState.Terminal) _state.value = X2fStreamState.Idle
    }

    @Synchronized
    private fun isCurrent(self: Job): Boolean = job === self

    @Synchronized
    private fun setStateIfCurrent(self: Job, state: X2fStreamState) {
        if (job === self) _state.value = state
    }

    @Synchronized
    private fun nextConnection(): Long = ++connections

    /**
     * The reconnect loop as a cold flow. Completes only on a [X2fStreamState.Terminal] state (401,
     * or a 403 in [X2fStreamState.TERMINAL_403_CODES]), after emitting it; otherwise runs until
     * cancelled. Each collection has its own parser, so concurrent collections never share state.
     */
    fun connect(): Flow<X2fStreamSignal> = channelFlow {
        val parser = SseParser(config.initialRetryMs)
        var attempt = 0 // consecutive failures
        var everConnected = false
        while (true) {
            send(X2fStreamSignal.State(X2fStreamState.Connecting))
            var outcome = Outcome.Network
            var retryAfter: Long? = null
            var httpStatus: Int? = null
            var errorCode: String? = null
            var openedAt = -1L
            parser.resetEvent()
            try {
                connector.connect(parser.lastEventId) { response ->
                    retryAfter = response.retryAfterSeconds
                    if (response.status !in 200..299) {
                        httpStatus = response.status
                        errorCode = readErrorCode(response.body)
                    }
                    outcome = when {
                        response.status == 401 -> Outcome.LoggedOut
                        response.status == 403 && errorCode in X2fStreamState.TERMINAL_403_CODES -> Outcome.Blocked
                        response.status == 429 -> Outcome.Busy
                        response.status !in 200..299 -> Outcome.HttpError
                        else -> {
                            openedAt = nowMs()
                            send(X2fStreamSignal.State(X2fStreamState.Connected))
                            send(X2fStreamSignal.Resync(reconnect = everConnected, connection = nextConnection()))
                            everConnected = true
                            readUntilEnd(parser, response.body) { send(X2fStreamSignal.Event(it)) }
                        }
                    }
                }
            } catch (e: CancellationException) {
                throw e
            } catch (_: Exception) {
                outcome = Outcome.Network
            }

            when (outcome) {
                Outcome.LoggedOut -> {
                    send(X2fStreamSignal.State(X2fStreamState.LoggedOut(errorCode)))
                    return@channelFlow
                }
                Outcome.Blocked -> {
                    send(X2fStreamSignal.State(X2fStreamState.Blocked(httpStatus ?: 403, errorCode.orEmpty())))
                    return@channelFlow
                }
                else -> Unit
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
            send(X2fStreamSignal.State(X2fStreamState.Waiting(attempt, wait, reason, httpStatus, errorCode)))
            delay(wait)
        }
    }

    /** Reads lines until the server ends the stream or the heartbeat goes quiet. */
    private suspend fun readUntilEnd(
        parser: SseParser,
        body: SseLineSource,
        onEvent: suspend (X2fLiveEvent) -> Unit,
    ): Outcome {
        while (true) {
            val read = withTimeoutOrNull(config.heartbeatTimeoutMs) { LineRead(body.readLine()) }
                ?: return Outcome.HeartbeatTimeout
            val line = read.line ?: return Outcome.ServerClosed
            val frame = parser.feed(line) ?: continue
            if (frame.type == "message") onEvent(X2fLiveEvent.decode(frame.data))
        }
    }

    /**
     * The `error` field of a refused open's JSON body (`{ ...extra, "error": "<code>" }`), or null.
     * Bounded in size and time: a refusal body is one small object, and an odd one never stalls
     * the loop. Read failures (other than cancellation) just mean "no code".
     */
    private suspend fun readErrorCode(body: SseLineSource): String? {
        val text = StringBuilder()
        try {
            withTimeoutOrNull(minOf(ERROR_BODY_TIMEOUT_MS, config.heartbeatTimeoutMs)) {
                while (text.length < MAX_ERROR_BODY_CHARS) {
                    val line = body.readLine() ?: break
                    if (text.isNotEmpty()) text.append('\n')
                    text.append(line)
                }
            }
        } catch (e: CancellationException) {
            throw e
        } catch (_: Exception) {
            // A broken body still has its status; the code is just unknown.
        }
        if (text.length > MAX_ERROR_BODY_CHARS) return null
        return runCatching {
            requireJsonTextDepth(text.toString())
            (errorJson.parseToJsonElement(text.toString()).jsonObject["error"] as? JsonPrimitive)
                ?.takeIf { it.isString }?.contentOrNull
        }.getOrNull()
    }

    private class LineRead(val line: String?)

    private enum class Outcome { ServerClosed, HeartbeatTimeout, Network, Busy, HttpError, LoggedOut, Blocked }

    companion object {
        private const val ERROR_BODY_TIMEOUT_MS = 5_000L
        private const val MAX_ERROR_BODY_CHARS = 4_096
        private val errorJson = Json { ignoreUnknownKeys = true; isLenient = true }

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

        /**
         * Production wiring: the same server URL setting as [X2fApiEndpoints], and the `Cookie` header
         * read from the same [cookies] jar for the stream URL (`<server>/v1/events`).
         */
        fun create(
            baseUrlProvider: () -> String,
            cookies: X2fCookieJar,
            config: X2fEventStreamConfig = X2fEventStreamConfig(),
        ): X2fEventStream = X2fEventStream(
            KtorSseConnector(
                createHttpClient(config),
                baseUrlProvider,
                cookies::cookieHeaderFor,
            ),
            config,
        )
    }
}
