package com.x2f.demo.core.network

import io.ktor.client.HttpClient
import io.ktor.client.engine.HttpClientEngine
import io.ktor.client.engine.okhttp.OkHttp
import io.ktor.client.plugins.HttpTimeout
import io.ktor.client.plugins.cookies.HttpCookies
import io.ktor.client.request.header
import io.ktor.client.request.request
import io.ktor.client.request.setBody
import io.ktor.client.statement.bodyAsText
import io.ktor.http.ContentType
import io.ktor.http.HttpHeaders
import io.ktor.http.HttpMethod
import io.ktor.http.URLBuilder
import io.ktor.http.Url
import io.ktor.http.appendPathSegments
import io.ktor.http.content.TextContent
import io.ktor.http.isSuccess
import com.x2f.demo.core.security.SessionProofCodec
import com.x2f.demo.core.security.requireJsonTextDepth
import kotlinx.coroutines.CancellationException
import kotlinx.serialization.DeserializationStrategy
import kotlinx.serialization.KSerializer
import kotlinx.serialization.Serializable
import kotlinx.serialization.SerializationException
import kotlinx.serialization.builtins.ListSerializer
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.longOrNull

/*
 * Typed Ktor clients for the X2F trader API (`/v1/...`) and staff API (`/staff/v1/...`), endpoint groups
 * trades, chat, disputes, wallets, liens, alerts, offers and staff. Shapes follow
 * Bamove6969/X2F docs/android-api-contract.md and the handler return values in apps/api/src (the
 * server has no schemas). Amounts are decimal strings (atomic units or fiat minor units) and dates
 * ISO-8601 strings, exactly as the server sends them. Enumerations stay `String` because the server's
 * lists grow; the KDoc lists the values known today.
 *
 * Transport rules (contract "Hosts and transport", "Notes for native clients"):
 * - The session is the `__Host-` cookie only. Ktor's `HttpCookies` runs over the shared [X2fCookieJar]
 *   (encrypted, persistent): every `Set-Cookie` (session, rotated session, device cookie, approval
 *   cookie, deletions) is stored and every request sends the cookies that match its URL. The jar is
 *   the only source of cookies; [X2fEventStream] and [X2fApiClient] read the same jar.
 * - Every request other than GET/HEAD carries `Origin: <web origin>` ([X2fSite.webOrigin]); the server
 *   answers 403 `origin-refused` otherwise.
 * - Request bodies are JSON only. A write with no fields sends `{}` (several routes refuse a missing body).
 * - Every non-2xx answer throws [X2fApiException] with the decoded `{ error, ...extra }` body.
 */

// ---------------------------------------------------------------------------------------------
// Site configuration
// ---------------------------------------------------------------------------------------------

/**
 * One X2F site: the trader site (API under `/v1/`) or the staff site (API under `/staff/v1/`). Each
 * has its own origin and session cookie. Cookies are not configured here: they live in the
 * [X2fCookieJar] of [X2fApiEndpoints], keyed by host, so the trader and staff sessions never mix.
 *
 * @param baseUrlProvider the server URL setting (e.g. `https://x2f.example`); read on every request.
 * @param webOriginOverride the web origin to send as `Origin` when it differs from the server URL's own
 *   origin (e.g. a dev API on another port than the web app); null derives it from [baseUrlProvider].
 */
class X2fSite(
    val baseUrlProvider: () -> String,
    val webOriginOverride: () -> String? = { null },
) {
    /** The server URL without trailing slashes. */
    fun baseUrl(): String = baseUrlProvider().trim().trimEnd('/')

    /** The exact `Origin` header value for writes. */
    fun webOrigin(): String = webOriginOverride()?.trim()?.trimEnd('/')?.takeIf { it.isNotEmpty() }
        ?: webOriginOf(baseUrl())
}

/**
 * The web origin (`scheme://host[:port]`, no path, no trailing slash) of a server URL, as a browser
 * would send it in `Origin`. The server compares it byte for byte with its configured origins.
 */
fun webOriginOf(serverUrl: String): String {
    val url = Url(serverUrl.trim())
    val scheme = url.protocol.name.lowercase()
    val host = url.host.lowercase()
    val port = if (url.port == url.protocol.defaultPort) "" else ":${url.port}"
    return "$scheme://$host$port"
}

// ---------------------------------------------------------------------------------------------
// Errors
// ---------------------------------------------------------------------------------------------

/**
 * The error body every X2F error carries: `{ "error": "<code>", ...extra }` (apps/api/src/app.ts
 * `installErrorAnswers`). The common extras are typed; [raw] keeps the whole object for the
 * route-specific ones (`sessions` on 409 `too-many-devices`, `field` on some 400s, …).
 */
@Serializable
data class ApiErrorBody(
    val error: String,
    /** 429 `slow-down` / `locked`, 503 `busy` / `lien-busy` (also sent as `Retry-After`). */
    val retryAfterSeconds: Long? = null,
    /** 403 `terms-required`: the Terms version to accept. */
    val version: JsonElement? = null,
    /** 403 `banned`. */
    val kind: String? = null,
    /** 403 `banned`. */
    val reasonCode: String? = null,
    /** 403 `banned`. */
    val until: String? = null,
    /** 409 `below-min-trade`. */
    val minAtomic: String? = null,
    /** Some key and PGP refusals. */
    val detail: JsonElement? = null,
    /** Some key and PGP refusals. */
    val reason: JsonElement? = null,
    /** 409 `methods-minimum`. */
    val min: Int? = null,
    /** Some staff 400s name the refused field. */
    val field: String? = null,
    @kotlinx.serialization.Transient val raw: JsonObject = JsonObject(emptyMap()),
)

/**
 * The contract's error codes as a sealed class; any code not listed (the list grows) is [Other].
 */
sealed class X2fApiError {
    abstract val code: String

    data object NotAuthenticated : X2fApiError() { override val code = "not-authenticated" }
    data object OutsideLoginHours : X2fApiError() { override val code = "outside-login-hours" }
    data object SessionProofRequired : X2fApiError() { override val code = "session-proof-required" }
    data object OriginRefused : X2fApiError() { override val code = "origin-refused" }
    data class TermsRequired(val version: JsonElement?) : X2fApiError() { override val code = "terms-required" }
    data class Banned(val kind: String?, val reasonCode: String?, val until: String?) : X2fApiError() { override val code = "banned" }
    data object AccountDisabled : X2fApiError() { override val code = "account-disabled" }
    data object OwnerOnly : X2fApiError() { override val code = "owner-only" }
    data object SecondMethodRequired : X2fApiError() { override val code = "second-method-required" }
    data object Forbidden : X2fApiError() { override val code = "forbidden" }
    data object ConfirmRequired : X2fApiError() { override val code = "confirm-required" }
    data object ConfirmInvalid : X2fApiError() { override val code = "confirm-invalid" }
    data object TapInvalid : X2fApiError() { override val code = "tap-invalid" }
    data object NotFound : X2fApiError() { override val code = "not-found" }
    data object BadRequest : X2fApiError() { override val code = "bad-request" }
    data object UnsupportedMediaType : X2fApiError() { override val code = "unsupported-media-type" }
    data object WrongState : X2fApiError() { override val code = "wrong-state" }
    data class BelowMinTrade(val minAtomic: String?) : X2fApiError() { override val code = "below-min-trade" }
    data class SlowDown(val retryAfterSeconds: Long?) : X2fApiError() { override val code = "slow-down" }
    data class Locked(val retryAfterSeconds: Long?) : X2fApiError() { override val code = "locked" }
    data class Busy(val retryAfterSeconds: Long?) : X2fApiError() { override val code = "busy" }
    data class LienBusy(val retryAfterSeconds: Long?) : X2fApiError() { override val code = "lien-busy" }
    data object Maintenance : X2fApiError() { override val code = "maintenance" }
    data object Internal : X2fApiError() { override val code = "internal" }

    /** Any other code; [body] carries its extras. */
    data class Other(override val code: String) : X2fApiError()

    /** The answer was not the contract's JSON error body (a proxy page, an empty body). */
    data class Unparsed(val status: Int) : X2fApiError() { override val code = "http-$status" }

    companion object {
        fun from(body: ApiErrorBody, retryAfterHeader: Long?): X2fApiError {
            val retry = body.retryAfterSeconds ?: retryAfterHeader
            return when (body.error) {
                "not-authenticated" -> NotAuthenticated
                "outside-login-hours" -> OutsideLoginHours
                "session-proof-required" -> SessionProofRequired
                "origin-refused" -> OriginRefused
                "terms-required" -> TermsRequired(body.version)
                "banned" -> Banned(body.kind, body.reasonCode, body.until)
                "account-disabled" -> AccountDisabled
                "owner-only" -> OwnerOnly
                "second-method-required" -> SecondMethodRequired
                "forbidden" -> Forbidden
                "confirm-required" -> ConfirmRequired
                "confirm-invalid" -> ConfirmInvalid
                "tap-invalid" -> TapInvalid
                "not-found" -> NotFound
                "bad-request" -> BadRequest
                "unsupported-media-type" -> UnsupportedMediaType
                "wrong-state" -> WrongState
                "below-min-trade" -> BelowMinTrade(body.minAtomic)
                "slow-down" -> SlowDown(retry)
                "locked" -> Locked(retry)
                "busy" -> Busy(retry)
                "lien-busy" -> LienBusy(retry)
                "maintenance" -> Maintenance
                "internal" -> Internal
                else -> Other(body.error)
            }
        }
    }
}

/** A non-2xx answer from the X2F API. */
class X2fApiException(
    val status: Int,
    val error: X2fApiError,
    /** The decoded body, or null when it was not the contract's error JSON. */
    val body: ApiErrorBody?,
    val method: String,
    val path: String,
) : Exception("HTTP $status ${error.code} on $method $path")

// ---------------------------------------------------------------------------------------------
// Transport
// ---------------------------------------------------------------------------------------------

/**
 * One decoded answer: its status (some routes answer 200, 201 and 202 differently), its body, and its
 * `Set-Cookie` header values (read only by routes that set a cookie, e.g. the session proof).
 */
class X2fRawAnswer(val status: Int, val text: String, val setCookies: List<String> = emptyList())

/** The JSON settings shared by every endpoint group. */
val X2fJson: Json = Json {
    ignoreUnknownKeys = true
    coerceInputValues = true
    // Absent optional request fields are left out: most routes refuse unknown or extra keys.
    encodeDefaults = false
}

/**
 * Sends requests to one [X2fSite]: path building, Origin on writes, JSON bodies, error decoding.
 * Cookies come from the client's `HttpCookies` plugin ([X2fCookieJar]), never from a header set here.
 */
class X2fTransport(private val client: HttpClient, private val site: X2fSite, val json: Json = X2fJson) {

    suspend fun exchange(
        method: HttpMethod,
        segments: List<String>,
        query: List<Pair<String, String?>> = emptyList(),
        body: JsonElement? = null,
        /** Extra request headers for this call only (e.g. `X2F-Session-Key` on a login). */
        headers: Map<String, String> = emptyMap(),
    ): X2fRawAnswer {
        val url = URLBuilder(site.baseUrl()).apply {
            appendPathSegments(segments, encodeSlash = true)
            query.forEach { (k, v) -> if (v != null) parameters.append(k, v) }
        }.build()
        val path = "/" + segments.joinToString("/")
        val isWrite = method != HttpMethod.Get && method != HttpMethod.Head
        val response = client.request(url) {
            this.method = method
            header(HttpHeaders.Accept, ContentType.Application.Json.toString())
            headers.forEach { (name, value) -> header(name, value) }
            if (isWrite) {
                header(HttpHeaders.Origin, site.webOrigin())
                // DELETE carries no body unless one is given; POST/PUT/PATCH always send JSON.
                val payload = body ?: if (method == HttpMethod.Delete) null else JsonObject(emptyMap())
                if (payload != null) {
                    setBody(TextContent(json.encodeToString(JsonElement.serializer(), payload), ContentType.Application.Json))
                }
            }
        }
        val text = response.bodyAsText()
        val status = response.status.value
        if (!response.status.isSuccess()) {
            val retryHeader = response.headers[HttpHeaders.RetryAfter]?.trim()?.toLongOrNull()
            val parsed = decodeErrorBody(text)
            val error = if (parsed == null) X2fApiError.Unparsed(status) else X2fApiError.from(parsed, retryHeader)
            throw X2fApiException(status, error, parsed, method.value, path)
        }
        return X2fRawAnswer(status, text, response.headers.getAll(HttpHeaders.SetCookie).orEmpty())
    }

    /** The exact `Origin` this transport sends on writes (the session proof signs it). */
    fun webOrigin(): String = site.webOrigin()

    /** The contract's `{ error, ...extra }` body, or null for anything else. */
    fun decodeErrorBody(text: String): ApiErrorBody? {
        val obj = try {
            requireJsonTextDepth(text)
            json.parseToJsonElement(text) as? JsonObject
        } catch (_: SerializationException) {
            null
        } ?: return null
        val code = (obj["error"] as? JsonPrimitive)?.takeIf { it.isString }?.contentOrNull ?: return null
        return try {
            json.decodeFromJsonElement(ApiErrorBody.serializer(), obj).copy(raw = obj)
        } catch (_: SerializationException) {
            ApiErrorBody(error = code, raw = obj)
        }
    }

    fun <B> encode(serializer: KSerializer<B>, value: B): JsonElement = json.encodeToJsonElement(serializer, value)

    /** Hostile nesting is a SerializationException here, never a StackOverflowError ([requireJsonTextDepth]). */
    fun <T> decode(deserializer: DeserializationStrategy<T>, answer: X2fRawAnswer): T {
        requireJsonTextDepth(answer.text)
        return json.decodeFromString(deserializer, answer.text)
    }

    suspend fun <T> get(segments: List<String>, out: DeserializationStrategy<T>, query: List<Pair<String, String?>> = emptyList()): T =
        decode(out, exchange(HttpMethod.Get, segments, query))

    suspend fun <T> send(
        method: HttpMethod,
        segments: List<String>,
        body: JsonElement?,
        out: DeserializationStrategy<T>,
        headers: Map<String, String> = emptyMap(),
    ): T = decode(out, exchange(method, segments, body = body, headers = headers))

    /** A write whose answer has no body we need (204, or an `{ ok: true }`). */
    suspend fun sendUnit(method: HttpMethod, segments: List<String>, body: JsonElement? = null) {
        exchange(method, segments, body = body)
    }
}

// ---------------------------------------------------------------------------------------------
// Shared DTOs
// ---------------------------------------------------------------------------------------------

/** One imported-volume line of a trader summary (traders/tradedTotal.ts `ImportedLine`). */
@Serializable
data class ImportedLineDto(val site: String, val overUsd: Long)

/** "Disputes: N won, M lost". */
@Serializable
data class DisputeTallyDto(val won: Int = 0, val lost: Int = 0)

/** A trader as others see them (traders/summary.ts `TraderSummary`). */
@Serializable
data class TraderSummaryDto(
    /** Older answers' name field; the API now sends [tradeTag] (traders/summary.ts). */
    val displayName: String = "",
    /** The PUBLIC Trade Tag (spec 6.1, traders/summary.ts `tradeTag`). */
    val tradeTag: String = "",
    val completedTrades: Int = 0,
    val online: Boolean = false,
    val lastSeenAt: String? = null,
    val typicalMinutes: Double? = null,
    val positivePct: Double? = null,
    val badges: List<String> = emptyList(),
    val featuredBadges: Int = 0,
    /** `starter` | `building` | `graduated`. */
    val stage: String = "starter",
    val tradedOverXmr: Long? = null,
    val imported: List<ImportedLineDto> = emptyList(),
    val disputes: DisputeTallyDto = DisputeTallyDto(),
)

/** An `{ id }` answer (201 on creates). */
@Serializable
data class IdDto(val id: String)

/** `202 { status: 'staged', changeId }`: a change held by a recovery-code hold (auth/hold.ts `stagedReply`). */
@Serializable
data class StagedChangeDto(val status: String, val changeId: String)

/** An alert (`GET /v1/account/alerts`, `GET /staff/v1/account/alerts`); `detail` is kind-specific. */
@Serializable
data class AlertDto(
    val id: String,
    val kind: String,
    val detail: JsonElement? = null,
    val createdAt: String,
    val seenAt: String? = null,
)

// ---------------------------------------------------------------------------------------------
// Trades DTOs
// ---------------------------------------------------------------------------------------------

@Serializable
data class TradeCounterpartyNameDto(val displayName: String)

@Serializable
data class LastActedByDto(val memberName: String, val at: String)

/** One row of `GET /v1/trades` (trades/list.ts `TradeListItem`). */
@Serializable
data class TradeListItemDto(
    val code: String,
    /** `buyer` | `seller`. */
    val role: String,
    val state: String,
    val amountAtomic: String,
    val fiatCents: String,
    val currency: String,
    val counterparty: TradeCounterpartyNameDto,
    val takenAt: String,
    val closedAt: String? = null,
    /** Only on the account owner's open rows. */
    val lastActedBy: LastActedByDto? = null,
)

/** `GET /v1/trades` page; pass [next] back as `cursor` until it is null. */
@Serializable
data class TradeListPageDto(val trades: List<TradeListItemDto>, val next: String? = null)

@Serializable
data class LockedRateDto(val currency: String, val centsPerXmr: String)

@Serializable
data class GrownDto(val at: String, val fromAtomic: String, val fromFiatCents: String)

@Serializable
data class FundingDto(
    val sellerFundsAtomic: String,
    val escrowAddress: String? = null,
    val uri: String? = null,
    val walletApp: String? = null,
)

@Serializable
data class FeeDto(val atomic: String)

@Serializable
data class TradeDisputeMarkDto(
    /** `buyer` | `seller` | `system`. */
    val by: String,
    val at: String,
)

/**
 * `GET /v1/trades/:code` and the answer of `POST /v1/trades/:code/events` (trades/view.ts `TradeView`).
 * States: setup, funding, securing, secured, paid, settling, released, refunded, lapsed, cancelled, disputed.
 */
@Serializable
data class TradeViewDto(
    val code: String,
    val role: String,
    val poster: String,
    val state: String,
    val counterparty: TraderSummaryDto,
    val methodId: String,
    /**
     * The view's `paymentInstructions` as served (unsigned): null before the escrow is secured, '' when the offer
     * gave none. Kept raw so a value that is not text is [instructionsMalformed], never a failed parse or "none".
     * Never shown as such: the escrow run passes the text on only when it hashes to the attested
     * `instructionsSha256` and the method is the attested one (web runtime.ts `instructionsAttested`).
     */
    @kotlinx.serialization.SerialName("paymentInstructions")
    val paymentInstructionsJson: JsonElement? = null,
    val profile: JsonElement? = null,
    val amountAtomic: String,
    val fiatCents: String,
    val lockedRate: LockedRateDto,
    val maxFiatCents: String,
    val grown: GrownDto? = null,
    val receivedAtomic: String,
    val confirmations: Int = 0,
    val releasable: Boolean = false,
    val releasableEtaMin: Int? = null,
    /** The seller's only, while unfunded. */
    val funding: FundingDto? = null,
    /** The poster's view only. */
    val fee: FeeDto? = null,
    val extensions: Int = 0,
    val cancelProposedBy: String? = null,
    /** `release` | `mutual-cancel` | `buyer-cancel` | `auto-refund` | `lapse-refund`, or null. */
    val settling: String? = null,
    val dispute: TradeDisputeMarkDto? = null,
    val appealUntil: String? = null,
    /** The buyer's view only, when this trade pays a lien. */
    val lienRecoveryAtomic: String? = null,
    /** The seller's view only, when this trade funds the seller's lien. */
    val sellerLienRecoveryAtomic: String? = null,
    val txHash: String? = null,
    /**
     * Settled-without-device proof (web adapters.ts): the API recorded this trade's settle after the settled
     * statement shipped. Kept raw: only a JSON `true` counts ([settledStatementExpected]); anything else, or none,
     * is false (it can only add to what the device expects by itself).
     */
    @kotlinx.serialization.SerialName("settledStatementExpected")
    val settledStatementExpectedJson: JsonElement? = null,
    val takenAt: String,
    val setupBy: String? = null,
    val fundBy: String? = null,
    val fundingSeenAt: String? = null,
    val fundStartedAt: String? = null,
    val securedAt: String? = null,
    val payBy: String? = null,
    val payWindowMin: Int = 0,
    val paidAt: String? = null,
    val confirmBy: String? = null,
    val confirmWindowMin: Int = 0,
    val settleBy: String? = null,
    val releaseClaimedAt: String? = null,
    val pausedAt: String? = null,
    val closedAt: String? = null,
    /**
     * Web TradeView `deleteAt`: [OptionalStringField.Absent] when an older API sends no field (the room then changes
     * nothing, web SelfDestruct.tsx `known`); read it as [deleteAt].
     */
    @kotlinx.serialization.SerialName("deleteAt")
    val deleteAtField: OptionalStringField = OptionalStringField.Absent,
    val cancelConfirmedAt: String? = null,
    val cancelConfirmableAt: String? = null,
    val sellerNudgedAt: String? = null,
    val nextDeadline: String? = null,
    val serverNow: String,
    val counterpartyProblem: Boolean = false,
    val cancelWaiting: Boolean = false,
) {
    /** The self-destruct date (web `TradeView.deleteAt`), or null when the view has none (or no field at all). */
    val deleteAt: String? get() = deleteAtField.value

    /** The view carries a `deleteAt` field at all (web SelfDestruct.tsx `known`): an older API sends none. */
    val deleteAtKnown: Boolean get() = deleteAtField !is OptionalStringField.Absent

    /** Web adapters.ts parseTradeView `paymentInstructions`: the text, or null when absent, null, or malformed. */
    @kotlinx.serialization.Transient
    val paymentInstructions: String? = instructionsText(paymentInstructionsJson)

    /**
     * Web adapters.ts `instructionsMalformed` (review M1): the view carried a `paymentInstructions` that is neither
     * text nor null (a number, an object, ...) or is longer than any trade can lock. The run counts it as a mismatch.
     */
    @kotlinx.serialization.Transient
    val instructionsMalformed: Boolean = paymentInstructionsJson != null && paymentInstructionsJson !is kotlinx.serialization.json.JsonNull &&
        instructionsText(paymentInstructionsJson) == null

    /** Web adapters.ts `settledStatementExpected === true`: a JSON boolean true only. */
    val settledStatementExpected: Boolean
        get() = (settledStatementExpectedJson as? kotlinx.serialization.json.JsonPrimitive)?.let { !it.isString && it.content == "true" } == true

    /** Web adapters.ts `securedSeen`: the escrow has been secured per the view (`securedAt` set). */
    val securedSeen: Boolean get() = securedAt != null

    /** Leaves out the payment instructions (the seller's payment details) and the counterparty: never in logs. */
    override fun toString(): String =
        "TradeViewDto(code=$code, role=$role, state=$state, methodId=$methodId, instructions=${when {
            instructionsMalformed -> "malformed"
            paymentInstructions != null -> "present"
            else -> "none"
        }})"

    companion object {
        /** Web adapters.ts MAX_INSTRUCTIONS_CHARS: the most a trade can lock, in code points (migration 490). */
        const val MAX_INSTRUCTIONS_CHARS = 1000

        /**
         * Web adapters.ts `instructionsText`: the value as text, or null when it is not a JSON string or is longer than
         * [MAX_INSTRUCTIONS_CHARS] code points (re-verify R2: a lying API cannot hand the run megabytes to hash and keep).
         */
        fun instructionsText(v: JsonElement?): String? {
            val p = v as? JsonPrimitive ?: return null
            if (!p.isString) return null
            val t = p.content
            if (t.length <= MAX_INSTRUCTIONS_CHARS) return t
            if (t.length > 2 * MAX_INSTRUCTIONS_CHARS) return null
            return if (t.codePointCount(0, t.length) > MAX_INSTRUCTIONS_CHARS) null else t
        }
    }
}

/**
 * `POST /v1/trades/:code/events` body. [type] is one of the client events except `open-dispute`:
 * mark-paid, extend, request-refund, buyer-cancel, propose-cancel, accept-cancel, withdraw-cancel,
 * fund-started, walk-away, confirm-cancel, release-started. `fiatCents` only with `mark-paid`.
 * The route reads nothing else from the body (trades/routes.ts `clientEvent`), so there is no
 * `confirmToken` here even though the generated reference flags the route `confirm token`.
 */
@Serializable
data class TradeEventRequest(
    val type: String,
    val fiatCents: String? = null,
)

/** `GET /v1/trades/:code/confirmations`. */
@Serializable
data class TradeConfirmationsDto(
    /** Null when X2F's node does not know the tx or cannot be asked. */
    val confirmations: Int? = null,
    val target: Int,
    /** The buyer's own payout address ending, on a release. */
    val payoutEnd: String? = null,
)

/** `POST /v1/trades/:code/wallet` body (the poster, in `setup`, once). */
@Serializable
data class TradeWalletRequest(
    val walletId: String,
    val sellerLienRecoveryAtomic: String? = null,
)

/** `POST /v1/trades/:code/payment-proof` body. */
@Serializable
data class PaymentProofRequest(val txHash: String, val txKey: String) {
    /** The tx key is a secret of the seller's payment: never in a log. */
    override fun toString(): String = "PaymentProofRequest(<redacted>)"
}

/** `POST /v1/trades/:code/payment-proof` answer: 200 `accepted`, 202 `pending-confirmations`. */
@Serializable
data class PaymentProofDto(val status: String, val confirmations: Int = 0)

/**
 * `GET /v1/trades/:code/ruling-statement` (trades/identity.ts): the moderation service's signed ruling
 * statement, `{ statement, sig }`. Both stay raw: they are untrusted until verified on the device
 * against the pinned moderation key (core/security/RulingStatementVerifier.kt).
 */
@Serializable
data class RulingStatementEnvelopeDto(val statement: JsonElement? = null, val sig: JsonElement? = null)

// ---------------------------------------------------------------------------------------------
// Chat DTOs
// ---------------------------------------------------------------------------------------------

/** One row of `GET /v1/chats` (chat/routes.ts `ChatSummary`). */
@Serializable
data class ChatSummaryDto(
    val chat: String,
    val role: String,
    val offerId: String,
    val counterparty: String? = null,
    val lastMessageAt: String? = null,
)

@Serializable
data class ChatListDto(val chats: List<ChatSummaryDto>)

/** `POST /v1/chats` (201 new, 200 existing) and `POST /v1/trades/:code/chat`. */
@Serializable
data class ChatOpenedDto(val chat: String, val role: String)

@Serializable
data class OpenChatRequest(val offerId: String)

/** One grant of the chat key to the moderator, with the moderator's signed acceptance (null until opened). */
@Serializable
data class ChatGrantDto(val grant: JsonElement, val accepted: JsonElement? = null)

/** `GET /v1/chats/:chat` (chat/routes.ts `ChatView`). Signed records stay raw JSON for on-device verification. */
@Serializable
data class ChatViewDto(
    val chat: String,
    val role: String,
    val offerId: String,
    val counterparty: TraderSummaryDto? = null,
    val tradeCode: String? = null,
    val disputeOpen: Boolean = false,
    val tradeSecuredAt: String? = null,
    val attested: Boolean = false,
    val grants: List<ChatGrantDto> = emptyList(),
    val notice: JsonElement? = null,
    val mySignPublic: String? = null,
    val createdAt: String,
    val lastMessageAt: String? = null,
)

/** One stored envelope; [to] is null for the shared chat, else the caller's own private lane role. */
@Serializable
data class ChatEnvelopeDto(
    val id: String,
    val senderRole: String,
    val to: String? = null,
    val envelope: JsonElement,
    val at: String,
)

/** `GET /v1/chats/:chat/envelopes?after=<id>`; [more] means another page follows. */
@Serializable
data class ChatEnvelopePageDto(val envelopes: List<ChatEnvelopeDto>, val more: Boolean = false)

/** `POST /v1/chats/:chat/identity` body. */
@Serializable
data class ChatIdentityRequest(val signPublic: String, val boxPublic: String, val proof: String)

/** `GET /v1/chats/:chat/key` and `GET /v1/chats/:chat/lane`: a signed record, verified on the device. */
@Serializable
data class ChatRecordDto(val record: JsonElement)

/** `GET /v1/chats/:chat/attestation`: 200 `{ attestation, sig }`, or 202 `{ status: 'pending' }`. */
@Serializable
data class ChatAttestationDto(
    val attestation: JsonElement? = null,
    val sig: String? = null,
    val status: String? = null,
) {
    val pending: Boolean get() = attestation == null
}

// ---------------------------------------------------------------------------------------------
// Dispute DTOs
// ---------------------------------------------------------------------------------------------

@Serializable
data class ModeratorJoinDto(val name: String, val joinedAt: String)

@Serializable
data class RulingDestinationDto(val walletApp: String? = null, val addressEnd: String)

/** The latest ruling of a dispute as a trader sees it. */
@Serializable
data class TraderRulingDto(
    val round: Int,
    /** release-to-buyer, refund-to-seller, seller-sends-xmr, seller-returns-fiat, no-action. */
    val outcome: String,
    val reason: String,
    val evidence: List<String> = emptyList(),
    val moderatorName: String,
    val ruledAt: String,
    val appealUntil: String? = null,
    val destination: RulingDestinationDto? = null,
    val executedAt: String? = null,
)

@Serializable
data class AppealMarkDto(val by: String, val at: String)

@Serializable
data class ProofRequestDto(val username: String, val at: String, val sentAt: String? = null)

/** `GET /v1/trades/:code/dispute` and the answers of opening and appealing (disputes/routes.ts `DisputeView`). */
@Serializable
data class DisputeViewDto(
    val incidentId: String,
    /** `buyer` | `seller` | `system`. */
    val openedBy: String,
    /** paid, silent, terms, other, escalated. */
    val reason: String,
    val openedAt: String,
    val afterRefund: Boolean = false,
    val dueAt: String? = null,
    val goalAt: String,
    val replyDueAt: String,
    val firstReplyAt: String? = null,
    val queuePosition: Int? = null,
    val round: Int,
    /** open, ruled, appealed, final, closed. */
    val status: String,
    val complyBy: String? = null,
    val moderator: ModeratorJoinDto? = null,
    val ruling: TraderRulingDto? = null,
    val appeal: AppealMarkDto? = null,
    val appealWaiting: Boolean = false,
    val proofRequest: ProofRequestDto? = null,
    val appealWindowH: Int = 0,
    /** Poster only: `poster-pays` | `none` | `waits`, or null before a ruling. */
    val fee: String? = null,
    val serverNow: String,
    /** The 1% this side still owes for the trade (atomic), sent only to the side that owes it (web `feeOwedAtomic`). */
    val feeOwedAtomic: String? = null,
)

/**
 * `POST /v1/trades/:code/dispute` body. [reason] is paid, silent, terms or other; [note] at most 1000
 * characters (required, may be empty); [grant] the disputer's signed chat-key grant, required once the
 * trade's chat has a key record and refused when it has none.
 */
@Serializable
data class OpenDisputeRequest(
    val reason: String,
    val note: String,
    val grant: JsonElement? = null,
)

/** `POST /v1/trades/:code/appeal` body: [why] 10 to 1000 characters. */
@Serializable
data class AppealRequest(val why: String)

@Serializable
data class FreezeDisputeDto(
    val code: String,
    val incidentId: String? = null,
    val side: String,
    val amountAtomic: String,
    val counterparty: String,
)

@Serializable
data class FreezeDto(val since: String, val dispute: FreezeDisputeDto? = null)

/** `GET /v1/account/freeze`: active trading freezes, oldest first. */
@Serializable
data class FreezeViewDto(val freezes: List<FreezeDto>)

// ---------------------------------------------------------------------------------------------
// Wallet DTOs
// ---------------------------------------------------------------------------------------------

/** A payout wallet (wallets/routes.ts `Wallet`); a team member's view has no whole [address]. */
@Serializable
data class WalletDto(
    val id: String,
    /** cake, edge, feather, monerujo, stack, monero-gui-cli, ledger-trezor, other. */
    val app: String,
    val label: String,
    val address: String? = null,
    val addressEnd: String,
    val usableFrom: String,
    val usable: Boolean,
    val oneTime: Boolean = false,
    val isDefault: Boolean = false,
    val inUseByTrade: String? = null,
)

/**
 * `GET /v1/wallets/rule` (apps/api wallets/routes.ts `WalletRule`): `{ firstWallet, strongMethods }` only
 * (owner, 26 Nov 2026: no passwords and no waits any more).
 */
@Serializable
data class WalletRuleDto(
    val firstWallet: Boolean,
    /** pgp, passkey, security-key. */
    val strongMethods: List<String> = emptyList(),
)

/** One wallet to add. [label] 1-40 characters; [oneTime] absent means saved for future trades. */
@Serializable
data class WalletItemRequest(
    val app: String,
    val label: String,
    val address: String,
    val oneTime: Boolean? = null,
)

/** `POST /v1/wallets` body for one wallet. */
@Serializable
data class AddWalletRequest(
    val app: String,
    val label: String,
    val address: String,
    val oneTime: Boolean? = null,
    val confirmToken: String? = null,
) {
    /** Never prints the address or the confirm token. */
    override fun toString(): String =
        "AddWalletRequest(app=$app, oneTime=$oneTime, address=<redacted>, confirmToken=${if (confirmToken == null) "null" else "<redacted>"})"
}

/** `POST /v1/wallets` body for a batch under one confirm. */
@Serializable
data class AddWalletsRequest(
    val wallets: List<WalletItemRequest>,
    val confirmToken: String? = null,
)

/** `PUT /v1/wallets/:id/label` body. */
@Serializable
data class RenameWalletRequest(val label: String)

/** What adding wallets did: added at once (201), or staged behind a recovery-code hold (202). */
sealed class WalletAddResult {
    data class Added(val wallets: List<WalletDto>) : WalletAddResult()
    data class Staged(val change: StagedChangeDto) : WalletAddResult()
}

// ---------------------------------------------------------------------------------------------
// Lien DTOs
// ---------------------------------------------------------------------------------------------

/** The 7-day grace of a lien (present only on a lien given one). */
@Serializable
data class LienGraceDto(
    /** `collect` | `grace`. */
    val mode: String,
    val method: String? = null,
    val graceUntil: String? = null,
    val lapsed: Boolean = false,
    val paidOffPlatform: Boolean = false,
)

/** A lien the caller owes. */
@Serializable
data class LienOwedDto(
    val id: String,
    /** `active` | `suspended` (repaid liens are left out of [AccountLiensDto.owes]). */
    val status: String,
    val amountAtomic: String,
    val recoveredAtomic: String,
    val remainingAtomic: String,
    val rateBps: Int,
    val defaultRateBps: Int,
    val fromCode: String,
    val paidOffPlatform: Boolean = false,
    val grace: LienGraceDto? = null,
)

/** A lien owed to the caller (totals only). */
@Serializable
data class LienOwedToDto(
    val id: String,
    /** `active` | `suspended` | `repaid`. */
    val status: String,
    val amountAtomic: String,
    val recoveredAtomic: String,
    val remainingAtomic: String,
    val fromCode: String,
    val recoveryAddressSet: Boolean = false,
    val paidOffPlatform: Boolean = false,
    val grace: LienGraceDto? = null,
)

/** `GET /v1/account/liens`. */
@Serializable
data class AccountLiensDto(val owes: List<LienOwedDto> = emptyList(), val owedTo: List<LienOwedToDto> = emptyList())

/** `GET /v1/account/liens/preview`. */
@Serializable
data class LienPreviewDto(
    /** The buyer's lien recovery. Absent or null: unknown, never none (web previewTake fails closed; so does takePreviewOf). */
    val lienRecoveryAtomic: String? = null,
    val sellerLienRecoveryAtomic: String? = null,
    /** Owed fees (docs/lien-recovery.md "Owed fees"): what this trade collects of a fee owed from an earlier trade. Absent: unknown, never none. */
    val feeOwedAtomic: String? = null,
)

/** `POST /v1/account/liens/:id/recovery-address` body: the signed RecoveryAddressStatement and its signature. */
@Serializable
data class RecoveryAddressRequest(val statement: JsonElement, val sig: String)

/** The answer of ending a lien as paid off the platform (trader `…/paid`, staff `…/paid-off-platform`). */
@Serializable
data class LienOffPlatformDto(val status: String, val repaidOffPlatformAt: String)

// ---------------------------------------------------------------------------------------------
// Offer DTOs
// ---------------------------------------------------------------------------------------------

/** Absent or null fields are unknown, never market / 0: the quote refuses such an offer (web parsePricing). */
@Serializable
data class OfferPricingDto(val mode: String? = null, val marginBps: Int? = null)

/** A band as covered ranges in the unit's minor units; [methodIds] null means every method. */
@Serializable
data class OfferTierDto(
    val min: String,
    val max: String,
    val marginBps: Int,
    val minTrades: Int? = null,
    val methodIds: List<String>? = null,
)

@Serializable
data class CardMethodDto(
    val methodId: String,
    /** Absent or null: unknown, never 0 (web parseOfferMethod refuses it; so does quoteOfferOf). */
    val adjustBps: Int? = null,
    val instructions: String? = null,
)

/** One card of `GET /v1/offers` (offers/routes.ts `OfferCard`). */
@Serializable
data class OfferCardDto(
    val id: String,
    val poster: TraderSummaryDto,
    val currency: String,
    val currencies: List<String> = emptyList(),
    val rate: String? = null,
    val pricing: OfferPricingDto? = null,
    /** `xmr` | `fiat`. */
    val amountUnit: String,
    val minAtomic: String? = null,
    val maxAtomic: String? = null,
    val minFiatCents: String? = null,
    val maxFiatCents: String? = null,
    val minTrades: Int? = null,
    val tiers: List<OfferTierDto> = emptyList(),
    val methods: List<CardMethodDto> = emptyList(),
    val country: String? = null,
    /** `building` | `graduated`. */
    val opensAt: String? = null,
    val viewerTrades: Int? = null,
)

/** `GET /v1/offers/:id` (`OfferDetail`: an [OfferCardDto] plus side, methodId, terms, status). */
@Serializable
data class OfferDetailDto(
    val id: String,
    val poster: TraderSummaryDto,
    val currency: String,
    val currencies: List<String> = emptyList(),
    val rate: String? = null,
    val pricing: OfferPricingDto? = null,
    val amountUnit: String,
    val minAtomic: String? = null,
    val maxAtomic: String? = null,
    val minFiatCents: String? = null,
    val maxFiatCents: String? = null,
    val minTrades: Int? = null,
    val tiers: List<OfferTierDto> = emptyList(),
    val methods: List<CardMethodDto> = emptyList(),
    val country: String? = null,
    val opensAt: String? = null,
    val viewerTrades: Int? = null,
    /** `sell` | `buy`. */
    val side: String,
    val methodId: String,
    val terms: String,
    /** live, paused, removed. */
    val status: String,
)

@Serializable
data class MyOfferCurrencyDto(val currency: String, val rate: String? = null, val tiers: List<OfferTierDto> = emptyList())

@Serializable
data class MyOfferMethodDto(
    val methodId: String,
    val methodName: String,
    val adjustBps: Int = 0,
    val instructions: String = "",
    val currencies: List<String> = emptyList(),
    val instructionsByCurrency: Map<String, String> = emptyMap(),
    val payWindowMin: Int = 0,
)

/** One of `GET /v1/account/offers` (`MyOffer`). */
@Serializable
data class MyOfferDto(
    val id: String,
    val side: String,
    val methodId: String,
    val methodName: String,
    val currency: String,
    val rate: String? = null,
    val pricing: OfferPricingDto? = null,
    val amountUnit: String,
    val minAtomic: String? = null,
    val maxAtomic: String? = null,
    val minFiatCents: String? = null,
    val maxFiatCents: String? = null,
    val minTrades: Int? = null,
    val tiers: List<OfferTierDto> = emptyList(),
    val currencies: List<MyOfferCurrencyDto> = emptyList(),
    val methods: List<MyOfferMethodDto> = emptyList(),
    val country: String? = null,
    /** `live` | `paused`. */
    val status: String,
    val payWindowMin: Int = 0,
    /** Why a live offer is not listed now, absent otherwise. */
    val hidden: String? = null,
    val createdAt: String,
)

/**
 * A band of a new offer, in whole units of the offer's unit for fiat (atomic units for XMR).
 * [minTrades] is 5, 10, 25, 50 or null (no minimum) and is always sent.
 */
@Serializable
data class OfferBandRequest(
    val min: String,
    val max: String,
    val marginBps: Int,
    val minTrades: Int?,
    val methodIds: List<String>? = null,
)

@Serializable
data class OfferCurrencyRequest(val currency: String, val bands: List<OfferBandRequest>)

@Serializable
data class OfferMethodRequest(
    val methodId: String,
    val adjustBps: Int,
    val instructions: String,
    val currencies: List<String>? = null,
    val instructionsByCurrency: Map<String, String>? = null,
)

/** `POST /v1/offers` body. */
@Serializable
data class NewOfferRequest(
    /** `sell` | `buy`. */
    val side: String,
    val currencies: List<OfferCurrencyRequest>,
    val methods: List<OfferMethodRequest>,
    val terms: String,
    /** `fiat` (default) | `xmr`. */
    val amountUnit: String? = null,
    val country: String? = null,
    val giftCardTerms: String? = null,
)

/** `PATCH /v1/offers/:id` body and answer: live, paused or removed. */
@Serializable
data class OfferStatusRequest(val status: String)

@Serializable
data class OfferStatusDto(val id: String, val status: String)

/** `POST /v1/account/offers/status` body: [ids] is a JSON array of ids or the string `"all"`. */
@Serializable
data class OffersSwitchRequest(val ids: JsonElement, val status: String) {
    companion object {
        fun of(ids: List<String>, status: String) = OffersSwitchRequest(JsonArray(ids.map { JsonPrimitive(it) }), status)
        fun all(status: String) = OffersSwitchRequest(JsonPrimitive("all"), status)
    }
}

@Serializable
data class OfferSwitchResultDto(val id: String, val status: String? = null, val refused: String? = null)

@Serializable
data class OffersSwitchDto(val status: String, val results: List<OfferSwitchResultDto> = emptyList())

/**
 * `POST /v1/offers/:id/take` body: amounts, rates and totals are decimal strings.
 *
 * Fields are declared in the order the web sends them (apps/web/src/screens/quote/Quote.tsx `startTake`
 * builds `{ amountAtomic, centsPerXmr, fiatCents, methodId, currency, <lien>, <fee owed>, giftCardTerms? }`
 * and useTake.tsx appends `walletId`), so the JSON is byte-for-byte the web's. Absent (null) optional
 * fields are left out ([X2fJson] `encodeDefaults = false`): the server (trades/take.ts `parseTake`)
 * refuses any key outside the six required and the five optional ones.
 *
 * A buying taker sends [lienRecoveryAtomic] and [buyerFeeOwedAtomic]; a selling taker
 * [sellerLienRecoveryAtomic] and [sellerFeeOwedAtomic]; each is the figure the quote showed and the
 * taker accepted, `"0"` for none (409 `lien-recovery-changed` / `fee-owed-changed` on any other).
 */
@Serializable
data class TakeOfferRequest(
    val amountAtomic: String,
    val centsPerXmr: String,
    val fiatCents: String,
    val methodId: String,
    val currency: String,
    val lienRecoveryAtomic: String? = null,
    val sellerLienRecoveryAtomic: String? = null,
    val buyerFeeOwedAtomic: String? = null,
    val sellerFeeOwedAtomic: String? = null,
    /** J-17: the gift-card terms version ticked (`gift-card-terms-unsigned-1`); only on a gift-card offer. */
    val giftCardTerms: String? = null,
    val walletId: String,
)

/**
 * `POST /v1/offers/:id/take` answer (trades/take.ts): the trade's code, the rate and total that locked,
 * and the growth ceiling. Each optional figure is sent only to the taker it concerns (the buyer's lien
 * recovery and owed fee to a buying taker, the seller's to a selling taker); absent means none. Every
 * one of them must be read: a figure dropped here would be a reservation the device never checked.
 */
@Serializable
data class TakeOfferDto(
    val code: String,
    val centsPerXmr: String,
    val fiatCents: String,
    val maxFiatCents: String,
    val lienRecoveryAtomic: String? = null,
    val sellerLienRecoveryAtomic: String? = null,
    val buyerFeeOwedAtomic: String? = null,
    val sellerFeeOwedAtomic: String? = null,
)

// ---------------------------------------------------------------------------------------------
// Staff DTOs
// ---------------------------------------------------------------------------------------------

/** `GET /staff/v1/me` (staff/login.ts). */
@Serializable
data class StaffMeDto(
    val displayName: String,
    /** owner, senior, mod, helper. */
    val role: String,
    val nav: List<String> = emptyList(),
    val grants: List<String> = emptyList(),
    val sessionEndsAt: String,
)

@Serializable
data class StaffAutoAssignDto(val on: Boolean = false, val minutes: Double = 0.0)

@Serializable
data class StaffQueueSettingsDto(
    val firstResponseH: Double,
    /**
     * Whole US dollars (disputes/settings.ts, a JS `number` checked finite and >= 0 by
     * `limitUsdCentsOf`). A JS number is an IEEE-754 double, so `Double` holds every value the
     * server can send exactly; no precision is lost.
     */
    val largeTradeLimitUsd: Double,
    val autoAssign: StaffAutoAssignDto = StaffAutoAssignDto(),
)

/** One row of the moderator queue. */
@Serializable
data class StaffDisputeRowDto(
    val code: String,
    val incidentId: String,
    val status: String,
    val round: Int,
    val xmr: String,
    /** Dollars with two decimals, e.g. `"125.00"`. */
    val usd: String,
    val method: String,
    val methodName: String,
    val openedBy: String,
    val waitingMs: Long,
    val replyDueAt: String,
    val rulingDueAt: String,
    /** replied, overdue, due. */
    val deadlineTone: String,
    /** `"needs-second"`, `"not-needed"`, or `{ waitingFor: 'second-approval', proposedBy }`. */
    val approval: JsonElement,
    val assignee: String? = null,
    val mine: Boolean = false,
    val noReviewer: Boolean = false,
    val complyLapsed: Boolean = false,
    val graceLapsed: Boolean = false,
    val autoAssignAt: String? = null,
    val autoAssigned: Boolean = false,
)

@Serializable
data class StaffQueueCountsDto(val open: Int, val overdue: Int, val unassigned: Int, val needApproval: Int)

/** `GET /staff/v1/disputes?filter=all|mine|free|approval`. */
@Serializable
data class StaffDisputeQueueDto(
    val settings: StaffQueueSettingsDto,
    val rows: List<StaffDisputeRowDto> = emptyList(),
    val counts: StaffQueueCountsDto,
)

/** `POST /staff/v1/disputes/next` (code null when nothing to take) and `POST …/:code/take`. */
@Serializable
data class StaffCaseCodeDto(val code: String? = null)

@Serializable
data class StaffTakenDto(val by: String? = null, val at: String, val openedAt: String? = null, val auto: Boolean = false)

@Serializable
data class StaffCaseTradersDto(val buyer: TraderSummaryDto? = null, val seller: TraderSummaryDto? = null)

@Serializable
data class StaffCaseCancelsDto(val buyer: Int = 0, val seller: Int = 0)

@Serializable
data class StaffCaseEscrowDto(
    val state: String,
    val amountAtomic: String,
    val methodId: String,
    val methodName: String,
    val currency: String,
    val centsPerXmr: String,
    val fiatCents: String,
    val confirmations: Int = 0,
    val takenAt: String,
)

/**
 * `GET /staff/v1/disputes/:code`. The ruling block (drafts, round 1, compliance, gate refusals), the
 * freezes and the liens are kept as raw JSON: their shapes are internal to the moderation screens and
 * change with them.
 */
@Serializable
data class StaffDisputeCaseDto(
    val code: String,
    val incidentId: String,
    val seq: Int,
    val status: String,
    val round: Int,
    val openedBy: String,
    val reason: String,
    val note: String = "",
    val afterRefund: Boolean = false,
    val openedAt: String,
    val replyDueAt: String,
    val rulingDueAt: String,
    val firstReplyAt: String? = null,
    val usd: String,
    val overLimit: Boolean = false,
    /** `non-usd` | `over-limit` | null. */
    val secondReason: String? = null,
    val limitUsd: Long,
    val assignee: String? = null,
    val assignedToYou: Boolean = false,
    val autoAssigned: Boolean = false,
    val proposedByYou: Boolean = false,
    val taken: StaffTakenDto? = null,
    val mayWork: Boolean = false,
    val moderator: ModeratorJoinDto? = null,
    val traders: StaffCaseTradersDto = StaffCaseTradersDto(),
    val cancels: StaffCaseCancelsDto = StaffCaseCancelsDto(),
    val escrow: StaffCaseEscrowDto,
    val ruling: JsonObject = JsonObject(emptyMap()),
    val freezes: JsonElement? = null,
    val liens: JsonElement? = null,
)

/** `POST /staff/v1/taps/start` answer: WebAuthn request options for the key tap. */
@Serializable
data class StaffTapStartDto(val tapId: String, val options: JsonElement)

@Serializable
data class StaffTapFinishRequest(val response: JsonElement)

@Serializable
data class StaffTapIdDto(val tapId: String)

@Serializable
data class StaffLienFiguresDto(
    val id: String,
    val debtorId: String,
    val creditorId: String,
    val status: String,
    val amountAtomic: String,
    val feeAtomic: String,
    val recoveredAtomic: String,
    val remainingAtomic: String,
    val rateBps: Int,
    val defaultRateBps: Int,
    val fromCode: String,
    val createdAt: String,
)

/** The staff view of a lien's grace (disputes/lienCase.ts `GraceView`). */
@Serializable
data class StaffLienGraceDto(
    val mode: String,
    val method: String? = null,
    val graceUntil: String? = null,
    val lapsedAt: String? = null,
    val escalatedAt: String? = null,
    val collectStartedAt: String? = null,
    val repaidOffPlatformAt: String? = null,
)

@Serializable
data class StaffLienChatDto(val code: String, val disputeOpen: Boolean)

@Serializable
data class StaffLienRecoveryDto(val tradeCode: String, val amountAtomic: String, val at: String)

@Serializable
data class StaffLienRateRequestDto(
    val id: String,
    val rateBps: Int,
    val reason: String,
    val proposedBy: String,
    val proposedAt: String,
    /** pending, approved, rejected, expired. */
    val status: String,
    val decidedBy: String? = null,
    val decidedAt: String? = null,
)

/** `GET /staff/v1/liens/:id`. */
@Serializable
data class StaffLienDto(
    val lien: StaffLienFiguresDto,
    val grace: StaffLienGraceDto? = null,
    val chat: StaffLienChatDto,
    val recoveries: List<StaffLienRecoveryDto> = emptyList(),
    val rateRequests: List<StaffLienRateRequestDto> = emptyList(),
)

/** `POST /staff/v1/liens/:id/rate` body. */
@Serializable
data class StaffLienRateRequest(val rateBps: Int, val reason: String)

/** Rate request created (201 `pending`), approved (with [rateBps]) or rejected. */
@Serializable
data class StaffLienRateDecisionDto(val id: String, val status: String, val rateBps: Int? = null)

@Serializable
data class StaffTapRequest(val tapId: String)

/** `POST /staff/v1/liens/:id/collect` body. */
@Serializable
data class StaffLienCollectRequest(val tapId: String, val rateBps: Int? = null, val rateReason: String? = null)

@Serializable
data class StaffLienCollectDto(val mode: String, val collectStartedAt: String, val rateRequest: String? = null)

@Serializable
data class StaffLienStatusDto(val status: String)

@Serializable
data class StaffLienEscalatedDto(val escalatedAt: String)

// ---------------------------------------------------------------------------------------------
// Endpoint groups
// ---------------------------------------------------------------------------------------------

private fun seg(vararg parts: String): List<String> = parts.toList()

/** Trades: `/v1/trades/...`. */
class TradesApi internal constructor(private val t: X2fTransport) {
    /** `GET /v1/trades?status=open|completed&cursor&limit` (paged). */
    suspend fun list(status: String? = null, cursor: String? = null, limit: Int? = null): TradeListPageDto =
        t.get(seg("v1", "trades"), TradeListPageDto.serializer(), listOf("status" to status, "cursor" to cursor, "limit" to limit?.toString()))

    /** `GET /v1/trades/:code`. */
    suspend fun get(code: String): TradeViewDto = t.get(seg("v1", "trades", code), TradeViewDto.serializer())

    /** `POST /v1/trades/:code/events` → the trade after the event. */
    suspend fun postEvent(code: String, event: TradeEventRequest): TradeViewDto =
        t.send(HttpMethod.Post, seg("v1", "trades", code, "events"), t.encode(TradeEventRequest.serializer(), event), TradeViewDto.serializer())

    /** `GET /v1/trades/:code/confirmations`. */
    suspend fun confirmations(code: String): TradeConfirmationsDto =
        t.get(seg("v1", "trades", code, "confirmations"), TradeConfirmationsDto.serializer())

    /** `POST /v1/trades/:code/wallet` → 204. */
    suspend fun setWallet(code: String, body: TradeWalletRequest) =
        t.sendUnit(HttpMethod.Post, seg("v1", "trades", code, "wallet"), t.encode(TradeWalletRequest.serializer(), body))

    /** `POST /v1/trades/:code/payment-proof` (the seller of a `seller-sends-xmr` ruling). */
    suspend fun paymentProof(code: String, body: PaymentProofRequest): PaymentProofDto =
        t.send(HttpMethod.Post, seg("v1", "trades", code, "payment-proof"), t.encode(PaymentProofRequest.serializer(), body), PaymentProofDto.serializer())

    /**
     * `POST /v1/trades/:code/identity` → 201: this device's per-trade escrow identity with its proof
     * (trades/identity.ts; same body as a chat identity). 409 `identity-exists` throws (the caller counts it as
     * registered, as the web's registerIdentity does).
     */
    suspend fun postIdentity(code: String, body: ChatIdentityRequest) =
        t.sendUnit(HttpMethod.Post, seg("v1", "trades", code, "identity"), t.encode(ChatIdentityRequest.serializer(), body))

    /**
     * `GET /v1/trades/:code/attestation`: 200 `{ attestation, sig }` (untrusted: verified on the device), or 202
     * `{ status: 'pending' }`. 409 `attestation-refused` and `trade-closed` throw.
     */
    suspend fun attestation(code: String): ChatAttestationDto =
        t.get(seg("v1", "trades", code, "attestation"), ChatAttestationDto.serializer())

    /**
     * `GET /v1/trades/:code/after-refund-statement`: the moderation service's signed after-refund statement (untrusted
     * until verified on-device, core/security/AfterRefundStatementVerifier.kt), or null on 204.
     */
    suspend fun afterRefundStatement(code: String): RulingStatementEnvelopeDto? {
        val answer = t.exchange(HttpMethod.Get, seg("v1", "trades", code, "after-refund-statement"))
        return if (answer.status == 204 || answer.text.isBlank()) null else t.decode(RulingStatementEnvelopeDto.serializer(), answer)
    }

    /**
     * `GET /v1/trades/:code/settled-statement`: the moderation service's signed settled statement (untrusted until
     * verified on-device, core/security/SettledStatementVerifier.kt), or null on 204 (none stored yet).
     */
    suspend fun settledStatement(code: String): RulingStatementEnvelopeDto? {
        val answer = t.exchange(HttpMethod.Get, seg("v1", "trades", code, "settled-statement"))
        return if (answer.status == 204 || answer.text.isBlank()) null else t.decode(RulingStatementEnvelopeDto.serializer(), answer)
    }

    /** `GET /v1/trades/:code/ruling-statement`: the signed statement, or null on 204 (no ruling statement yet). */
    suspend fun rulingStatement(code: String): RulingStatementEnvelopeDto? {
        val answer = t.exchange(HttpMethod.Get, seg("v1", "trades", code, "ruling-statement"))
        return if (answer.status == 204 || answer.text.isBlank()) null else t.decode(RulingStatementEnvelopeDto.serializer(), answer)
    }
}

/** Chat: `/v1/chats/...` and `POST /v1/trades/:code/chat`. Envelopes and key records stay raw JSON (client-side crypto). */
class ChatApi internal constructor(private val t: X2fTransport) {
    /** `GET /v1/chats`. */
    suspend fun list(): ChatListDto = t.get(seg("v1", "chats"), ChatListDto.serializer())

    /** `POST /v1/chats { offerId }` → 201 new or 200 existing. */
    suspend fun open(offerId: String): ChatOpenedDto =
        t.send(HttpMethod.Post, seg("v1", "chats"), t.encode(OpenChatRequest.serializer(), OpenChatRequest(offerId)), ChatOpenedDto.serializer())

    /** `POST /v1/trades/:code/chat`: the trade's chat for its buyer or seller. */
    suspend fun forTrade(code: String): ChatOpenedDto =
        t.send(HttpMethod.Post, seg("v1", "trades", code, "chat"), null, ChatOpenedDto.serializer())

    /** `GET /v1/chats/:chat`. */
    suspend fun get(chat: String): ChatViewDto = t.get(seg("v1", "chats", chat), ChatViewDto.serializer())

    /** `GET /v1/chats/:chat/envelopes?after=<id>`. */
    suspend fun envelopes(chat: String, after: String? = null): ChatEnvelopePageDto =
        t.get(seg("v1", "chats", chat, "envelopes"), ChatEnvelopePageDto.serializer(), listOf("after" to after))

    /** `POST /v1/chats/:chat/envelopes` (an `Envelope`, at most 16 KiB) → 201 `{ id }`. */
    suspend fun postEnvelope(chat: String, envelope: JsonObject): IdDto =
        t.send(HttpMethod.Post, seg("v1", "chats", chat, "envelopes"), envelope, IdDto.serializer())

    /** `POST /v1/chats/:chat/identity` → 201. */
    suspend fun postIdentity(chat: String, body: ChatIdentityRequest) =
        t.sendUnit(HttpMethod.Post, seg("v1", "chats", chat, "identity"), t.encode(ChatIdentityRequest.serializer(), body))

    /** `GET /v1/chats/:chat/attestation`: 200 ready, 202 pending (409 `attestation-refused` throws). */
    suspend fun attestation(chat: String): ChatAttestationDto =
        t.get(seg("v1", "chats", chat, "attestation"), ChatAttestationDto.serializer())

    /** `GET /v1/chats/:chat/key` (404 `no-key` throws). */
    suspend fun key(chat: String): ChatRecordDto = t.get(seg("v1", "chats", chat, "key"), ChatRecordDto.serializer())

    /** `POST /v1/chats/:chat/key`: the creator's signed key record → 201. */
    suspend fun postKey(chat: String, record: JsonObject) = t.sendUnit(HttpMethod.Post, seg("v1", "chats", chat, "key"), record)

    /** `POST /v1/chats/:chat/grant`: the counterparty's fallback grant to the moderator → 201. */
    suspend fun postGrant(chat: String, grant: JsonObject) = t.sendUnit(HttpMethod.Post, seg("v1", "chats", chat, "grant"), grant)

    /** `GET /v1/chats/:chat/lane`: the caller's private moderator lane record (404 `no-lane` throws). */
    suspend fun lane(chat: String): ChatRecordDto = t.get(seg("v1", "chats", chat, "lane"), ChatRecordDto.serializer())
}

/** Trader disputes: `/v1/trades/:code/dispute`, `/v1/trades/:code/appeal`, `/v1/account/freeze`. */
class DisputesApi internal constructor(private val t: X2fTransport) {
    /** `GET /v1/trades/:code/dispute`. */
    suspend fun get(code: String): DisputeViewDto = t.get(seg("v1", "trades", code, "dispute"), DisputeViewDto.serializer())

    /** `POST /v1/trades/:code/dispute { reason, note, grant? }`. */
    suspend fun open(code: String, body: OpenDisputeRequest): DisputeViewDto =
        t.send(HttpMethod.Post, seg("v1", "trades", code, "dispute"), t.encode(OpenDisputeRequest.serializer(), body), DisputeViewDto.serializer())

    /** `POST /v1/trades/:code/appeal { why }`; null on 204 (a member without the Answer the moderator box). */
    suspend fun appeal(code: String, why: String): DisputeViewDto? {
        val answer = t.exchange(HttpMethod.Post, seg("v1", "trades", code, "appeal"), body = t.encode(AppealRequest.serializer(), AppealRequest(why)))
        return if (answer.status == 204 || answer.text.isBlank()) null else t.decode(DisputeViewDto.serializer(), answer)
    }

    /** `GET /v1/account/freeze`. */
    suspend fun freezes(): FreezeViewDto = t.get(seg("v1", "account", "freeze"), FreezeViewDto.serializer())
}

/** Wallets: `/v1/wallets/...`. */
class WalletsApi internal constructor(private val t: X2fTransport) {
    /** `GET /v1/wallets` (a bare array). */
    suspend fun list(): List<WalletDto> = t.get(seg("v1", "wallets"), ListSerializer(WalletDto.serializer()))

    /** `GET /v1/wallets/rule`. */
    suspend fun rule(): WalletRuleDto = t.get(seg("v1", "wallets", "rule"), WalletRuleDto.serializer())

    /** `POST /v1/wallets` (one wallet): 201 the wallet, or 202 staged. */
    suspend fun add(body: AddWalletRequest): WalletAddResult =
        addResult(t.exchange(HttpMethod.Post, seg("v1", "wallets"), body = t.encode(AddWalletRequest.serializer(), body)), batch = false)

    /** `POST /v1/wallets { wallets: [...] }`: 201 the wallets, or 202 staged. */
    suspend fun addBatch(body: AddWalletsRequest): WalletAddResult =
        addResult(t.exchange(HttpMethod.Post, seg("v1", "wallets"), body = t.encode(AddWalletsRequest.serializer(), body)), batch = true)

    private fun addResult(answer: X2fRawAnswer, batch: Boolean): WalletAddResult = when {
        answer.status == 202 -> WalletAddResult.Staged(t.decode(StagedChangeDto.serializer(), answer))
        batch -> WalletAddResult.Added(t.decode(ListSerializer(WalletDto.serializer()), answer))
        else -> WalletAddResult.Added(listOf(t.decode(WalletDto.serializer(), answer)))
    }

    /** `DELETE /v1/wallets/:id`: null when removed (204), the staged change on 202. */
    suspend fun remove(id: String): StagedChangeDto? {
        val answer = t.exchange(HttpMethod.Delete, seg("v1", "wallets", id))
        return if (answer.status == 202) t.decode(StagedChangeDto.serializer(), answer) else null
    }

    /** `PUT /v1/wallets/:id/default` → 204. */
    suspend fun setDefault(id: String) = t.sendUnit(HttpMethod.Put, seg("v1", "wallets", id, "default"))

    /** `PUT /v1/wallets/:id/label { label }` → 204. */
    suspend fun rename(id: String, label: String) =
        t.sendUnit(HttpMethod.Put, seg("v1", "wallets", id, "label"), t.encode(RenameWalletRequest.serializer(), RenameWalletRequest(label)))
}

/** `GET /v1/price?currency` (price/routes.ts): `{ currency, centsPerXmr, exponent, at, usdCentsPerXmr }`. */
@Serializable
data class PriceDto(
    val currency: String,
    val centsPerXmr: String,
    val exponent: Int,
    val at: String,
    val usdCentsPerXmr: String? = null,
)

/** One row of `GET /v1/methods` (`live` / `all`): the id, its name and whether it is a gift card (J-17). */
@Serializable
data class MethodRowDto(val id: String, val name: String, val giftCard: Boolean? = null)

/** `GET /v1/methods?side&currency&sort`. */
@Serializable
data class MethodListsDto(val live: List<MethodRowDto> = emptyList(), val all: List<MethodRowDto> = emptyList())

/** `GET /v1/news` (news/routes.ts `{ items, serverNow }`); only the server's clock is read here (the local purge). */
class NewsApi internal constructor(private val t: X2fTransport) {
    @Serializable
    private data class NewsClockDto(val serverNow: String? = null)

    /** The server's `serverNow`, or null when the answer carries none. */
    suspend fun serverNow(): String? = t.get(seg("v1", "news"), NewsClockDto.serializer()).serverNow
}

/** The market, the catalog and the site: `/v1/price`, `/v1/methods`, `/v1/site`. */
class MarketApi internal constructor(private val t: X2fTransport) {
    /** `GET /v1/price?currency` (503 `price-unavailable` while the feed is down). */
    suspend fun price(currency: String): PriceDto = t.get(seg("v1", "price"), PriceDto.serializer(), listOf("currency" to currency))

    /** `GET /v1/methods?side&currency&sort`. */
    suspend fun methods(side: String, currency: String, sort: String = "az"): MethodListsDto =
        t.get(seg("v1", "methods"), MethodListsDto.serializer(), listOf("side" to side, "currency" to currency, "sort" to sort))

    /** `GET /v1/site`, raw: parsed field by field (quoteSiteOf, web api/site.ts `parseSite`), so one bad field never hides another. */
    suspend fun site(): JsonElement = t.get(seg("v1", "site"), JsonElement.serializer())
}

/**
 * The trader-to-trader block (web screens/settings/blockApi.ts, Plan 3 Task 37), by the PUBLIC Trade Tag:
 * `POST /v1/account/blocks {tradeTag}` and `PUT /v1/account/blocks/:tradeTag/note {note}` (S-093).
 */
class BlocksApi internal constructor(private val t: X2fTransport) {
    /** `POST /v1/account/blocks`: 400 for yourself, 404 for a closed account. */
    suspend fun block(tradeTag: String) =
        t.sendUnit(HttpMethod.Post, seg("v1", "account", "blocks"), JsonObject(mapOf("tradeTag" to JsonPrimitive(tradeTag))))

    /**
     * `PUT /v1/account/blocks/:tradeTag/note`: sets my private note; blank text is sent as null (clears it).
     * Answers the stored note (blockApi.ts `setBlockNote`: `r.note ?? null`).
     */
    suspend fun setNote(tradeTag: String, text: String): String? {
        val answer = t.send(
            HttpMethod.Put,
            seg("v1", "account", "blocks", tradeTag, "note"),
            JsonObject(mapOf("note" to if (text.isBlank()) kotlinx.serialization.json.JsonNull else JsonPrimitive(text))),
            JsonElement.serializer(),
        )
        return ((answer as? JsonObject)?.get("note") as? JsonPrimitive)?.takeIf { it.isString }?.content
    }

    /** `GET /v1/account/blocks`, raw: parsed strictly by [com.x2f.demo.core.state.parseBlocked] (blockApi.ts `fetchBlocked`). */
    suspend fun list(): JsonElement = t.get(seg("v1", "account", "blocks"), JsonElement.serializer())

    /** `DELETE /v1/account/blocks/:tradeTag` (blockApi.ts `unblockTrader`): 404 when no account has that name now. */
    suspend fun unblock(tradeTag: String) = t.sendUnit(HttpMethod.Delete, seg("v1", "account", "blocks", tradeTag))
}

/**
 * The reviews the rate-first gate asks for (web screens/review/api.ts, Plan 5 Task 6): the pending list, the
 * side this trader rates on a trade, a rating and Skip review.
 */
class ReviewsApi internal constructor(private val t: X2fTransport) {
    /** `GET /v1/reviews/pending`, raw: filtered by [com.x2f.demo.core.state.pendingReviewsOf]. */
    suspend fun pending(): JsonElement = t.get(seg("v1", "reviews", "pending"), JsonElement.serializer())

    /** `GET /v1/trades/:code`, raw: only its `role` is read ([com.x2f.demo.core.state.ratedSideOf]). */
    suspend fun tradeView(code: String): JsonElement = t.get(seg("v1", "trades", code), JsonElement.serializer())

    /** `POST /v1/trades/:code/review` (201): the reviewer's side and the subject come from the server. */
    suspend fun review(code: String, body: JsonObject) = t.sendUnit(HttpMethod.Post, seg("v1", "trades", code, "review"), body)

    /** `POST /v1/trades/:code/review/skip {}` (204, "Skip review": shows nothing to anyone). */
    suspend fun skip(code: String) = t.sendUnit(HttpMethod.Post, seg("v1", "trades", code, "review", "skip"), JsonObject(emptyMap()))

    /** `GET /v1/trades/:code/review` (participant), raw: parsed by [com.x2f.demo.core.state.tradeReviewViewOf]. */
    suspend fun tradeReview(code: String): JsonElement = t.get(seg("v1", "trades", code, "review"), JsonElement.serializer())

    /** `GET /v1/account/me`, raw: only `completedTrades` is read ([com.x2f.demo.core.state.completedTradesOf]), fresh. */
    suspend fun me(): JsonElement = t.get(seg("v1", "account", "me"), JsonElement.serializer())

    /** `POST /v1/feedback { mood, note }` (202): exactly these two keys, nothing about the trade before it (P5-A19). */
    suspend fun feedback(mood: String, note: String) = t.sendUnit(
        HttpMethod.Post,
        seg("v1", "feedback"),
        JsonObject(mapOf("mood" to JsonPrimitive(mood), "note" to JsonPrimitive(note))),
    )

    /** `POST /v1/reviews/:id/dispute { reason }` (201): only the person the review is about (Plan 5 Task 19). */
    suspend fun dispute(id: String, reason: String) =
        t.sendUnit(HttpMethod.Post, seg("v1", "reviews", id, "dispute"), JsonObject(mapOf("reason" to JsonPrimitive(reason))))
}

/** Trader profiles (web screens/profile/api.ts). */
class TradersApi internal constructor(private val t: X2fTransport) {
    /** `GET /v1/traders/:name`, raw: parsed strictly by [com.x2f.demo.core.state.parseProfile]. */
    suspend fun profile(name: String): JsonElement = t.get(seg("v1", "traders", name), JsonElement.serializer())

    /** `GET /v1/traders/:name/record` `{ text }`: a trader's public signed record (profile/api.ts `fetchPublicRecord`). */
    suspend fun publicRecord(name: String): JsonElement = t.get(seg("v1", "traders", name, "record"), JsonElement.serializer())

    /** `GET /v1/account/badges` (profile/api.ts `fetchBadgeSettings`), raw. */
    suspend fun badges(): JsonElement = t.get(seg("v1", "account", "badges"), JsonElement.serializer())

    /** `PUT /v1/account/badges { id, level }` → the settings as the server now has them, plus `notice` (`chooseBadge`). */
    suspend fun chooseBadge(id: String, level: String): JsonElement = t.send(
        HttpMethod.Put,
        seg("v1", "account", "badges"),
        JsonObject(mapOf("id" to JsonPrimitive(id), "level" to JsonPrimitive(level))),
        JsonElement.serializer(),
    )

    /** `GET /v1/account/record[?pgp=1]` `{ text }`: my own signed record, once a minute (`fetchMyRecord`). */
    suspend fun myRecord(withPgp: Boolean): JsonElement =
        t.get(seg("v1", "account", "record"), JsonElement.serializer(), if (withPgp) listOf("pgp" to "1") else emptyList())

    /** `PUT /v1/account/record/public { on }` → `{ on }` (`setRecordPublic`). */
    suspend fun setRecordPublic(on: Boolean): JsonElement =
        t.send(HttpMethod.Put, seg("v1", "account", "record", "public"), JsonObject(mapOf("on" to JsonPrimitive(on))), JsonElement.serializer())
}

/** The account's private notes on traders (web settings/teamApi.ts; apps/api/src/team/notes.ts). Kept on the server. */
class NotesApi internal constructor(private val t: X2fTransport) {
    /** `GET /v1/account/notes/:tradeTag`, raw: a list parsed strictly by [com.x2f.demo.core.state.parseNotes]. */
    suspend fun list(tradeTag: String): JsonElement = t.get(seg("v1", "account", "notes", tradeTag), JsonElement.serializer())

    /** `POST /v1/account/notes { about, text }` → the note saved. */
    suspend fun add(about: String, text: String): JsonElement = t.send(
        HttpMethod.Post,
        seg("v1", "account", "notes"),
        JsonObject(mapOf("about" to JsonPrimitive(about), "text" to JsonPrimitive(text))),
        JsonElement.serializer(),
    )

    /** `DELETE /v1/account/notes/:id` (the account owner only). */
    suspend fun delete(id: String) = t.sendUnit(HttpMethod.Delete, seg("v1", "account", "notes", id))
}

/** Trader liens: `/v1/account/liens/...`. */
class LiensApi internal constructor(private val t: X2fTransport) {
    /** `GET /v1/account/liens`. */
    suspend fun list(): AccountLiensDto = t.get(seg("v1", "account", "liens"), AccountLiensDto.serializer())

    /** `GET /v1/account/liens/preview?offerId&amountAtomic&walletId`. */
    suspend fun preview(offerId: String, amountAtomic: String, walletId: String): LienPreviewDto =
        t.get(
            seg("v1", "account", "liens", "preview"),
            LienPreviewDto.serializer(),
            listOf("offerId" to offerId, "amountAtomic" to amountAtomic, "walletId" to walletId),
        )

    /** `POST /v1/account/liens/:id/paid {}`: the person owed confirms "I've been paid". */
    suspend fun markPaid(id: String): LienOffPlatformDto =
        t.send(HttpMethod.Post, seg("v1", "account", "liens", id, "paid"), null, LienOffPlatformDto.serializer())

    /** `POST /v1/account/liens/:id/recovery-address { statement, sig }` → 204. */
    suspend fun setRecoveryAddress(id: String, body: RecoveryAddressRequest) =
        t.sendUnit(HttpMethod.Post, seg("v1", "account", "liens", id, "recovery-address"), t.encode(RecoveryAddressRequest.serializer(), body))
}

/** Alerts: `/v1/account/alerts` (trader) or `/staff/v1/account/alerts` (staff). */
class AlertsApi internal constructor(private val t: X2fTransport, private val prefix: List<String>) {
    /** The newest 50 alerts (a bare array). */
    suspend fun list(): List<AlertDto> = t.get(prefix + listOf("account", "alerts"), ListSerializer(AlertDto.serializer()))

    /** Marks one alert seen → 204. */
    suspend fun markSeen(id: String) = t.sendUnit(HttpMethod.Post, prefix + listOf("account", "alerts", id, "seen"))
}

/** Offers: `/v1/offers/...` and `/v1/account/offers*`. */
class OffersApi internal constructor(private val t: X2fTransport) {
    /** `GET /v1/offers?side&method&currency[&amount][&sort=best|online|trades]` (a bare array). */
    suspend fun list(side: String, method: String, currency: String, amount: String? = null, sort: String? = null): List<OfferCardDto> =
        t.get(
            seg("v1", "offers"),
            ListSerializer(OfferCardDto.serializer()),
            listOf("side" to side, "method" to method, "currency" to currency, "amount" to amount, "sort" to sort),
        )

    /** `GET /v1/offers/:id[?currency][&method][&amount]`. */
    suspend fun get(id: String, currency: String? = null, method: String? = null, amount: String? = null): OfferDetailDto =
        t.get(seg("v1", "offers", id), OfferDetailDto.serializer(), listOf("currency" to currency, "method" to method, "amount" to amount))

    /** `POST /v1/offers` → 201 `{ id }`. */
    suspend fun create(body: NewOfferRequest): IdDto =
        t.send(HttpMethod.Post, seg("v1", "offers"), t.encode(NewOfferRequest.serializer(), body), IdDto.serializer())

    /** `PATCH /v1/offers/:id { status }`. */
    suspend fun setStatus(id: String, status: String): OfferStatusDto =
        t.send(HttpMethod.Patch, seg("v1", "offers", id), t.encode(OfferStatusRequest.serializer(), OfferStatusRequest(status)), OfferStatusDto.serializer())

    /** `POST /v1/offers/:id/take`. */
    suspend fun take(id: String, body: TakeOfferRequest): TakeOfferDto =
        t.send(HttpMethod.Post, seg("v1", "offers", id, "take"), t.encode(TakeOfferRequest.serializer(), body), TakeOfferDto.serializer())

    /** `GET /v1/account/offers` (a bare array). */
    suspend fun mine(): List<MyOfferDto> = t.get(seg("v1", "account", "offers"), ListSerializer(MyOfferDto.serializer()))

    /** `POST /v1/account/offers/status { ids, status }`. */
    suspend fun switchStatus(body: OffersSwitchRequest): OffersSwitchDto =
        t.send(HttpMethod.Post, seg("v1", "account", "offers", "status"), t.encode(OffersSwitchRequest.serializer(), body), OffersSwitchDto.serializer())
}

/** Staff API (`/staff/v1/...`) on the staff origin with the staff cookie: session, alerts, disputes, liens, key taps. */
class StaffApi internal constructor(private val t: X2fTransport) {
    /** `GET /staff/v1/account/alerts`, `POST /staff/v1/account/alerts/:id/seen`. */
    val alerts = AlertsApi(t, seg("staff", "v1"))

    /** `GET /staff/v1/me`. */
    suspend fun me(): StaffMeDto = t.get(seg("staff", "v1", "me"), StaffMeDto.serializer())

    /** `POST /staff/v1/logout` (never 401). */
    suspend fun logout() = t.sendUnit(HttpMethod.Post, seg("staff", "v1", "logout"))

    /** `GET /staff/v1/disputes?filter=all|mine|free|approval`. */
    suspend fun disputes(filter: String? = null): StaffDisputeQueueDto =
        t.get(seg("staff", "v1", "disputes"), StaffDisputeQueueDto.serializer(), listOf("filter" to filter))

    /** `GET /staff/v1/disputes/:code` (a trade code or incident ID). */
    suspend fun dispute(code: String): StaffDisputeCaseDto = t.get(seg("staff", "v1", "disputes", code), StaffDisputeCaseDto.serializer())

    /** `POST /staff/v1/disputes/next {}`. */
    suspend fun nextDispute(): StaffCaseCodeDto = t.send(HttpMethod.Post, seg("staff", "v1", "disputes", "next"), null, StaffCaseCodeDto.serializer())

    /** `POST /staff/v1/disputes/:code/take {}`. */
    suspend fun takeDispute(code: String): StaffCaseCodeDto =
        t.send(HttpMethod.Post, seg("staff", "v1", "disputes", code, "take"), null, StaffCaseCodeDto.serializer())

    /** `POST /staff/v1/taps/start <intent>`: the body is the key tap intent itself. */
    suspend fun startTap(intent: JsonObject): StaffTapStartDto =
        t.send(HttpMethod.Post, seg("staff", "v1", "taps", "start"), intent, StaffTapStartDto.serializer())

    /** `POST /staff/v1/taps/:id/finish { response }` (the WebAuthn AuthenticationResponseJSON). */
    suspend fun finishTap(tapId: String, response: JsonObject): StaffTapIdDto =
        t.send(HttpMethod.Post, seg("staff", "v1", "taps", tapId, "finish"), t.encode(StaffTapFinishRequest.serializer(), StaffTapFinishRequest(response)), StaffTapIdDto.serializer())

    /** `GET /staff/v1/liens/:id`. */
    suspend fun lien(id: String): StaffLienDto = t.get(seg("staff", "v1", "liens", id), StaffLienDto.serializer())

    /** `POST /staff/v1/liens/:id/rate { rateBps, reason }` → 201 pending. */
    suspend fun proposeLienRate(id: String, rateBps: Int, reason: String): StaffLienRateDecisionDto =
        t.send(HttpMethod.Post, seg("staff", "v1", "liens", id, "rate"), t.encode(StaffLienRateRequest.serializer(), StaffLienRateRequest(rateBps, reason)), StaffLienRateDecisionDto.serializer())

    /** `POST /staff/v1/liens/:id/rate/:req/approve {}`. */
    suspend fun approveLienRate(id: String, requestId: String): StaffLienRateDecisionDto =
        t.send(HttpMethod.Post, seg("staff", "v1", "liens", id, "rate", requestId, "approve"), null, StaffLienRateDecisionDto.serializer())

    /** `POST /staff/v1/liens/:id/rate/:req/reject {}`. */
    suspend fun rejectLienRate(id: String, requestId: String): StaffLienRateDecisionDto =
        t.send(HttpMethod.Post, seg("staff", "v1", "liens", id, "rate", requestId, "reject"), null, StaffLienRateDecisionDto.serializer())

    /** `POST /staff/v1/liens/:id/collect { tapId, rateBps?, rateReason? }` (key tap). */
    suspend fun collectLien(id: String, body: StaffLienCollectRequest): StaffLienCollectDto =
        t.send(HttpMethod.Post, seg("staff", "v1", "liens", id, "collect"), t.encode(StaffLienCollectRequest.serializer(), body), StaffLienCollectDto.serializer())

    /** `POST /staff/v1/liens/:id/escalate {}`. */
    suspend fun escalateLien(id: String): StaffLienEscalatedDto =
        t.send(HttpMethod.Post, seg("staff", "v1", "liens", id, "escalate"), null, StaffLienEscalatedDto.serializer())

    /** `POST /staff/v1/liens/:id/paid-off-platform { tapId }` (key tap). */
    suspend fun lienPaidOffPlatform(id: String, tapId: String): LienOffPlatformDto =
        t.send(HttpMethod.Post, seg("staff", "v1", "liens", id, "paid-off-platform"), t.encode(StaffTapRequest.serializer(), StaffTapRequest(tapId)), LienOffPlatformDto.serializer())

    /** `POST /staff/v1/liens/:id/uncollectible { tapId }` (owner, key tap). */
    suspend fun lienUncollectible(id: String, tapId: String): StaffLienStatusDto =
        t.send(HttpMethod.Post, seg("staff", "v1", "liens", id, "uncollectible"), t.encode(StaffTapRequest.serializer(), StaffTapRequest(tapId)), StaffLienStatusDto.serializer())
}

// ---------------------------------------------------------------------------------------------
// Device-bound session proof (S-085, apps/api/src/auth/deviceBound.ts)
// ---------------------------------------------------------------------------------------------

/** `POST /v1/account/session/proof/challenge {}` answer. */
@Serializable
data class SessionProofChallengeDto(val challenge: String, val session: String)

/** `POST /v1/account/session/proof` body: [signature] is base64url IEEE-P1363 (86 characters). */
@Serializable
data class SessionProofRequest(val challenge: String, val signature: String)

/** `POST /v1/account/session/proof` answer. */
@Serializable
data class SessionProofRenewedDto(val boundUntil: String)

/** The outcome of one renewal, as the web client's `ProofResult` (apps/web/src/session/deviceKey.ts). */
sealed interface SessionProofResult {
    /**
     * A new bound cookie is set until [boundUntil] (null when the answer's body could not be read but
     * the cookie was set). [boundCookie] is the `__Host-x2f_bound=<token>` pair from `Set-Cookie`
     * (null if the engine hid it), reported for confirmation only: the client's `HttpCookies` already
     * stored it in the [X2fCookieJar] (encrypted, Max-Age honoured, replacing the previous bound cookie)
     * and sends it from there, so a caller must NOT add it to a `Cookie` header or store it elsewhere
     * (that would send it twice). [toString] never prints it.
     */
    data class Renewed(val boundUntil: String?, val boundCookie: String?) : SessionProofResult {
        override fun toString(): String =
            "Renewed(boundUntil=$boundUntil, boundCookie=${if (boundCookie == null) "null" else "<redacted>"})"
    }

    /** The session has no device key, or the server's flag is off (404 / 409 `not-bound`): nothing to renew. */
    data object NotBound : SessionProofResult

    /** 401 `not-authenticated`: the session ended; log in again. */
    data object Gone : SessionProofResult

    /** The proof was refused or could not be made (bad challenge shape, no key, 401 `session-proof-invalid`). */
    data class Failed(val code: String?) : SessionProofResult

    /** Network, 5xx or 429: nothing is known about the session; try again later. */
    data object RetryLater : SessionProofResult
}

/**
 * `POST /v1/account/session/proof/challenge` and `POST /v1/account/session/proof`. Both run without
 * the bound cookie (the server's `allowUnproven`), so they are how a client answers 401
 * `session-proof-required` (X2fStreamState.LoggedOut.needsSessionProof) without a new login.
 */
class SessionProofApi internal constructor(private val t: X2fTransport) {
    /** The `Origin` these writes carry: the origin the proof must sign. */
    fun origin(): String = t.webOrigin()

    suspend fun challenge(): SessionProofChallengeDto =
        t.send(HttpMethod.Post, seg("v1", "account", "session", "proof", "challenge"), null, SessionProofChallengeDto.serializer())

    /**
     * Sends the proof. A 2xx answer is [SessionProofResult.Renewed] with the new bound cookie; when
     * its body cannot be decoded the cookie the server already set is still returned (boundUntil
     * null), and with neither body nor cookie the answer is [SessionProofResult.RetryLater].
     * Non-2xx answers throw [X2fApiException].
     */
    suspend fun prove(challenge: String, signature: String): SessionProofResult {
        val answer = t.exchange(
            HttpMethod.Post,
            seg("v1", "account", "session", "proof"),
            body = t.encode(SessionProofRequest.serializer(), SessionProofRequest(challenge, signature)),
        )
        val cookie = boundCookieOf(answer.setCookies)
        val boundUntil = try {
            t.decode(SessionProofRenewedDto.serializer(), answer).boundUntil
        } catch (_: SerializationException) {
            null
        } catch (_: IllegalArgumentException) {
            null
        }
        return if (boundUntil == null && cookie == null) SessionProofResult.RetryLater else SessionProofResult.Renewed(boundUntil, cookie)
    }

    /**
     * One full renewal: challenge, [sign] (origin, session, challenge) → base64url P1363 signature,
     * proof. Only a well-formed challenge and session id are ever passed to [sign]. Never throws for
     * HTTP or transport failures (maps them like the web client); coroutine cancellation propagates.
     */
    suspend fun renew(sign: (origin: String, session: String, challenge: String) -> String): SessionProofResult {
        val c = try {
            challenge()
        } catch (e: X2fApiException) {
            return mapError(e, notBoundOn409 = true)
        } catch (e: CancellationException) {
            throw e
        } catch (_: Exception) {
            // Undecodable body, network, TLS, timeout, engine failure: nothing is known about the session.
            return SessionProofResult.RetryLater
        }
        if (!SessionProofCodec.isChallenge(c.challenge) || !SessionProofCodec.isSessionId(c.session)) return SessionProofResult.Failed(null)
        val signature = try {
            sign(origin(), c.session, c.challenge)
        } catch (_: Exception) {
            return SessionProofResult.Failed(null)
        }
        return try {
            prove(c.challenge, signature)
        } catch (e: X2fApiException) {
            mapError(e, notBoundOn409 = false)
        } catch (e: CancellationException) {
            throw e
        } catch (_: Exception) {
            SessionProofResult.RetryLater
        }
    }

    private fun mapError(e: X2fApiException, notBoundOn409: Boolean): SessionProofResult = when {
        e.status == 429 || e.status >= 500 -> SessionProofResult.RetryLater
        e.status == 404 || (notBoundOn409 && e.status == 409) -> SessionProofResult.NotBound
        e.status == 401 && e.error == X2fApiError.NotAuthenticated -> SessionProofResult.Gone
        else -> SessionProofResult.Failed(e.error.code)
    }

    companion object {
        const val BOUND_COOKIE = SessionProofCodec.BOUND_COOKIE
        private val BOUND_TOKEN = Regex("^[A-Za-z0-9_-]{43}$")

        /** `__Host-x2f_bound=<token>` from `Set-Cookie` values, or null. */
        fun boundCookieOf(setCookies: List<String>): String? = setCookies.firstNotNullOfOrNull { line ->
            val pair = line.substringBefore(';').trim()
            val name = pair.substringBefore('=', "")
            val value = pair.substringAfter('=', "")
            if (name == BOUND_COOKIE && BOUND_TOKEN.matches(value)) "$name=$value" else null
        }
    }
}

/**
 * The typed X2F endpoint groups over one Ktor client.
 *
 * @param trader the trader site (its server URL setting; the `__Host-x2f_session` cookie is in [cookies]).
 * @param staff the staff site (its own origin; the `__Host-x2f_staff` cookie is in [cookies]); defaults
 *   to [trader]'s URL, where no staff session exists, so [staff] calls answer 401 until one is configured.
 * @param cookies the cookie jar shared with [X2fEventStream]: production passes one over
 *   `KeystoreCookiePersistence`; the default keeps cookies in memory only (tests).
 * @param engine a caller-owned Ktor engine (MockEngine in tests), which [close] leaves open for the
 *   caller to close; null (the default) builds an OkHttp engine owned and closed by this client.
 */
class X2fApiEndpoints(
    trader: X2fSite,
    staff: X2fSite = X2fSite(trader.baseUrlProvider),
    engine: HttpClientEngine? = null,
    val cookies: X2fCookieJar = X2fCookieJar(),
) {
    private val client: HttpClient = run {
        val config: io.ktor.client.HttpClientConfig<*>.() -> Unit = {
            install(HttpCookies) { storage = cookies }
            // After HttpCookies: honours `Max-Age=0`, which Ktor 2.3's parser cannot tell from no Max-Age.
            install(x2fSetCookieMaxAgePlugin(cookies))
            install(HttpTimeout) {
                requestTimeoutMillis = 15_000
                connectTimeoutMillis = 5_000
                socketTimeoutMillis = 15_000
            }
        }
        // HttpClient(factory) owns its engine and closes it on close(); HttpClient(engine) does not.
        if (engine == null) HttpClient(OkHttp, config) else HttpClient(engine, config)
    }

    /** The engine in use (for tests: whether [close] closed it). */
    internal val engine: HttpClientEngine get() = client.engine
    private val traderTransport = X2fTransport(client, trader)
    private val staffTransport = X2fTransport(client, staff)

    val trades = TradesApi(traderTransport)
    val chat = ChatApi(traderTransport)
    val disputes = DisputesApi(traderTransport)
    val wallets = WalletsApi(traderTransport)
    val liens = LiensApi(traderTransport)
    val blocks = BlocksApi(traderTransport)
    val reviews = ReviewsApi(traderTransport)
    val traders = TradersApi(traderTransport)
    val notes = NotesApi(traderTransport)
    val alerts = AlertsApi(traderTransport, seg("v1"))
    val offers = OffersApi(traderTransport)
    val market = MarketApi(traderTransport)
    val news = NewsApi(traderTransport)
    val sessionProof = SessionProofApi(traderTransport)
    val webauthn = WebAuthnApi(traderTransport)
    val account = AccountAuthApi(traderTransport)
    /** Escrow-key sync (EscrowKeysApi.kt). */
    val escrowKeys = EscrowKeysApi(traderTransport)
    val staff = StaffApi(staffTransport)
    val escrowBackup = EscrowBackupApi(traderTransport)
    /** Support tickets (`/v1/tickets/...`): the no-login compromised report. */
    val tickets = TicketsApi(traderTransport)

    fun close() = client.close()
}

// ---------------------------------------------------------------------------------------------
// Tickets
// ---------------------------------------------------------------------------------------------

/**
 * `POST /v1/tickets/compromised` body (apps/api tickets/compromisedRoutes.ts): the private login name, the
 * kinds of login method still in the sender's hands (never a secret), and the comment ("" for none).
 */
@Serializable
data class CompromisedReportRequest(
    val loginName: String,
    val methodsLeft: List<String>,
    val comment: String,
) {
    /** Never prints the login name or the comment. */
    override fun toString(): String = "CompromisedReportRequest(methodsLeft=$methodsLeft, loginName=<redacted>, comment=<redacted>)"
}

/** Its 202 answer, the same whatever the name matched: the ticket number and the site's moderator contact. */
@Serializable
data class CompromisedTicketDto(
    val number: Long,
    /** A string or null on the wire; anything else is treated as none. */
    val moderatorUrl: JsonElement? = null,
)

/** Support tickets: `/v1/tickets/...`. */
class TicketsApi internal constructor(private val t: X2fTransport) {
    /** `POST /v1/tickets/compromised` (public: no session needed) → 202 `{ number, moderatorUrl }`. */
    suspend fun compromised(body: CompromisedReportRequest): CompromisedTicketDto =
        t.send(HttpMethod.Post, seg("v1", "tickets", "compromised"), t.encode(CompromisedReportRequest.serializer(), body), CompromisedTicketDto.serializer())
}

/** `Retry-After` / `retryAfterSeconds` of an [X2fApiException], when the server sent one. */
val X2fApiException.retryAfterSeconds: Long?
    get() = when (val e = error) {
        is X2fApiError.SlowDown -> e.retryAfterSeconds
        is X2fApiError.Locked -> e.retryAfterSeconds
        is X2fApiError.Busy -> e.retryAfterSeconds
        is X2fApiError.LienBusy -> e.retryAfterSeconds
        else -> body?.raw?.get("retryAfterSeconds")?.let { (it as? JsonPrimitive)?.longOrNull }
    }

/** One of the account's PGP keys the API offers for backups (a candidate only: the device encrypts to its pin). */
@Serializable
data class EscrowBackupKeyDto(val fingerprint: String, val publicKey: String) {
    override fun toString(): String = "EscrowBackupKeyDto($fingerprint)"
}

@Serializable
data class EscrowBackupKeysDto(val keys: List<EscrowBackupKeyDto> = emptyList())

/** A stored backup: the armored PGP message (ciphertext only) and its version. */
@Serializable
data class EscrowBackupDto(val armored: String, val version: Long) {
    override fun toString(): String = "EscrowBackupDto(version=$version)"
}

/**
 * The escrow-key backup routes (web backup.ts httpBackupApi; API apps/api/src/trades/backupRoutes.ts), the
 * account owner only (a member's session gets 403 `owner-only`).
 */
class EscrowBackupApi internal constructor(private val t: X2fTransport) {
    /** `GET /v1/account/escrow-backup-key`: the account's usable PGP public keys (untrusted candidates). */
    suspend fun keys(): List<EscrowBackupKeyDto> = t.get(seg("v1", "account", "escrow-backup-key"), EscrowBackupKeysDto.serializer()).keys

    /**
     * `PUT /v1/trades/:code/escrow-backup { armored, version }`: 204; 409 `backup-version-stale` for a version not
     * above the stored one, 413 `backup-too-large`.
     */
    suspend fun put(code: String, armored: String, version: Long) {
        t.sendUnit(HttpMethod.Put, seg("v1", "trades", code, "escrow-backup"), t.encode(EscrowBackupDto.serializer(), EscrowBackupDto(armored, version)))
    }

    /** `GET /v1/trades/:code/escrow-backup`: this side's latest, or null on 204 (none). */
    suspend fun get(code: String): EscrowBackupDto? {
        val answer = t.exchange(HttpMethod.Get, seg("v1", "trades", code, "escrow-backup"))
        return if (answer.status == 204 || answer.text.isBlank()) null else t.decode(EscrowBackupDto.serializer(), answer)
    }
}
