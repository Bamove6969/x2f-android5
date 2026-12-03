package com.x2f.demo.core.network

import io.ktor.http.HttpMethod
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject

/*
 * Trader WebAuthn routes (apps/api/src/auth/webauthn.ts, contract "Login methods (trader)",
 * "Confirm tokens"). Every `start` answers `{ challengeId, options }`, where `options` is the
 * PublicKeyCredentialRequestOptionsJSON (login, confirm) or PublicKeyCredentialCreationOptionsJSON
 * (register, add a key) from @simplewebauthn/server. The app passes `options` unchanged to Credential
 * Manager and sends the RegistrationResponseJSON / AuthenticationResponseJSON it returns, unchanged,
 * as `response` on the matching `finish`.
 *
 * Cookies: `start` sets the device cookie `__Host-x2f_dev` (when missing) and records its hash on the
 * challenge; login and register `finish` set the session cookie `__Host-x2f_session`. `finish` is NOT
 * refused for a missing or different device cookie: `consumeChallenge` (auth/challenges.ts) looks the
 * challenge up by id only. The device cookie matters in two other ways: a login `finish` from the device
 * that started it skips the global start budget once (`takeStartBudgetUnlessOpen`; without the cookie it
 * takes a token, so a busy server can refuse it), and it is what makes this a trusted device (auth/device.ts
 * `isTrusted`): without it, a login to an account with an open session elsewhere waits for approval on
 * that device (`approve-on-device`, auth/approval.ts), and the approval poll needs both this device cookie
 * and the `__Host-x2f_approval` cookie. [X2fApiEndpoints] keeps all of these in its [X2fCookieJar].
 *
 * The signed `response` JSON is never printed: the request types redact it in `toString()`.
 */

/** `kind` of a WebAuthn credential (`credentialKind` in webauthn.ts). */
object WebAuthnKind {
    const val PASSKEY = "passkey"
    const val SECURITY_KEY = "security-key"
}

/** Every WebAuthn `start` answer. `loginNonce` is sent by the staff site only. */
@Serializable
data class WebAuthnStartDto(
    val challengeId: String,
    val options: JsonObject,
    val loginNonce: String? = null,
)

/** `POST /v1/login/webauthn/start`: `{ loginName }`, or `{}` (both null) for a discoverable passkey. */
@Serializable
data class WebAuthnLoginStartRequest(
    val loginName: String? = null,
    val pendingId: String? = null,
)

@Serializable
data class WebAuthnLoginFinishRequest(
    val challengeId: String,
    val response: JsonObject,
    val deviceLabel: String,
    val pendingId: String? = null,
) {
    override fun toString(): String =
        "WebAuthnLoginFinishRequest(challengeId=$challengeId, response=<redacted>, deviceLabel=$deviceLabel, pendingId=$pendingId)"
}

/**
 * `LoginResult` (auth/login.ts): `status` is `ok` (session cookie set), `second-factor`
 * (`pendingId`, `needs`; staff and owner only) or `approve-on-device` (auth/approval.ts `ApprovalWait`:
 * `approvalId`, the number 10-99 to pick on the approving device, and `expiresAt`, ISO-8601; the
 * approval cookie `__Host-x2f_approval` is set with it).
 */
@Serializable
data class WebAuthnLoginResultDto(
    val status: String,
    val pendingId: String? = null,
    val needs: List<String> = emptyList(),
    val approvalId: String? = null,
    val number: Int? = null,
    val expiresAt: String? = null,
)

/** `POST /v1/register/webauthn/start { tradeTag, loginName, kind }`. */
@Serializable
data class WebAuthnRegisterStartRequest(
    val tradeTag: String,
    val loginName: String,
    // No default: X2fJson leaves defaults out, and the server needs `kind` on the wire.
    val kind: String,
)

/**
 * `POST /v1/register/webauthn/finish`. `acceptedTerms` must equal the server's current Terms version
 * (400 `terms-not-accepted { version }` otherwise); a trader's `termsSignature` is optional.
 */
@Serializable
data class WebAuthnRegisterFinishRequest(
    val challengeId: String,
    val response: JsonObject,
    val deviceLabel: String,
    val acceptedTerms: String,
    val label: String? = null,
    val termsSignature: JsonElement? = null,
) {
    override fun toString(): String =
        "WebAuthnRegisterFinishRequest(challengeId=$challengeId, response=<redacted>, deviceLabel=$deviceLabel, " +
            "acceptedTerms=$acceptedTerms, label=$label, termsSignature=${if (termsSignature == null) "null" else "<redacted>"})"
}

/** 201 `{ tradeTag }` (session cookie set). */
@Serializable
data class WebAuthnRegisteredDto(val tradeTag: String)

/** `POST /v1/confirm/webauthn/start { action }`, `action` a ConfirmAction (`{ kind, ... }`). */
@Serializable
data class WebAuthnConfirmStartRequest(val action: JsonObject)

@Serializable
data class WebAuthnFinishRequest(
    val challengeId: String,
    val response: JsonObject,
) {
    override fun toString(): String = "WebAuthnFinishRequest(challengeId=$challengeId, response=<redacted>)"
}

/** `{ confirmToken }`, or `{ tested: true }` for the `key-test` action (no token). */
@Serializable
data class WebAuthnConfirmDto(
    val confirmToken: String? = null,
    val tested: Boolean = false,
) {
    override fun toString(): String = "WebAuthnConfirmDto(confirmToken=${if (confirmToken == null) "null" else "<redacted>"}, tested=$tested)"
}

/** `POST /v1/account/webauthn/start { kind, confirmToken? }` (no token inside the sign-up window). */
@Serializable
data class WebAuthnAddKeyStartRequest(
    // No default: X2fJson leaves defaults out, and the server needs `kind` on the wire.
    val kind: String,
    val confirmToken: String? = null,
) {
    override fun toString(): String = "WebAuthnAddKeyStartRequest(kind=$kind, confirmToken=${if (confirmToken == null) "null" else "<redacted>"})"
}

@Serializable
data class WebAuthnAddKeyFinishRequest(
    val challengeId: String,
    val response: JsonObject,
    val label: String? = null,
) {
    override fun toString(): String = "WebAuthnAddKeyFinishRequest(challengeId=$challengeId, response=<redacted>, label=$label)"
}

@Serializable
data class WebAuthnLabelRequest(val credentialId: String, val label: String)

@Serializable
data class WebAuthnLabelDto(val label: String)

/** Trader WebAuthn: `/v1/login/webauthn`, `/v1/register/webauthn`, `/v1/confirm/webauthn`, `/v1/account/webauthn`. */
class WebAuthnApi internal constructor(private val t: X2fTransport) {

    /** `POST /v1/login/webauthn/start`; an unknown login name gets decoy options, indistinguishable. */
    suspend fun loginStart(loginName: String? = null): WebAuthnStartDto =
        t.send(
            HttpMethod.Post,
            listOf("v1", "login", "webauthn", "start"),
            t.encode(WebAuthnLoginStartRequest.serializer(), WebAuthnLoginStartRequest(loginName = loginName)),
            WebAuthnStartDto.serializer(),
        )

    /**
     * `POST /v1/login/webauthn/finish { challengeId, response, deviceLabel }`. [sessionKey] is the
     * device key's `X2F-Session-Key` value ([sessionKeyHeaders]): with the server's
     * `X2F_DEVICE_BOUND_SESSIONS` on, the session this opens is bound to it; off, the server ignores it.
     */
    suspend fun loginFinish(challengeId: String, response: JsonObject, deviceLabel: String, sessionKey: String? = null): WebAuthnLoginResultDto =
        t.send(
            HttpMethod.Post,
            listOf("v1", "login", "webauthn", "finish"),
            t.encode(WebAuthnLoginFinishRequest.serializer(), WebAuthnLoginFinishRequest(challengeId, response, deviceLabel)),
            WebAuthnLoginResultDto.serializer(),
            sessionKeyHeaders(sessionKey),
        )

    /** `POST /v1/register/webauthn/start { tradeTag, loginName, kind }`. */
    suspend fun registerStart(body: WebAuthnRegisterStartRequest): WebAuthnStartDto =
        t.send(
            HttpMethod.Post,
            listOf("v1", "register", "webauthn", "start"),
            t.encode(WebAuthnRegisterStartRequest.serializer(), body),
            WebAuthnStartDto.serializer(),
        )

    /** `POST /v1/register/webauthn/finish` → 201 `{ tradeTag }`; [sessionKey] as on [loginFinish]. */
    suspend fun registerFinish(body: WebAuthnRegisterFinishRequest, sessionKey: String? = null): WebAuthnRegisteredDto =
        t.send(
            HttpMethod.Post,
            listOf("v1", "register", "webauthn", "finish"),
            t.encode(WebAuthnRegisterFinishRequest.serializer(), body),
            WebAuthnRegisteredDto.serializer(),
            sessionKeyHeaders(sessionKey),
        )

    /** `POST /v1/confirm/webauthn/start { action }`. */
    suspend fun confirmStart(action: JsonObject): WebAuthnStartDto =
        t.send(
            HttpMethod.Post,
            listOf("v1", "confirm", "webauthn", "start"),
            t.encode(WebAuthnConfirmStartRequest.serializer(), WebAuthnConfirmStartRequest(action)),
            WebAuthnStartDto.serializer(),
        )

    /** `POST /v1/confirm/webauthn/finish { challengeId, response }` → `{ confirmToken }`. */
    suspend fun confirmFinish(challengeId: String, response: JsonObject): WebAuthnConfirmDto =
        t.send(
            HttpMethod.Post,
            listOf("v1", "confirm", "webauthn", "finish"),
            t.encode(WebAuthnFinishRequest.serializer(), WebAuthnFinishRequest(challengeId, response)),
            WebAuthnConfirmDto.serializer(),
        )

    /** `POST /v1/account/webauthn/start { kind, confirmToken? }`. */
    suspend fun addKeyStart(body: WebAuthnAddKeyStartRequest): WebAuthnStartDto =
        t.send(
            HttpMethod.Post,
            listOf("v1", "account", "webauthn", "start"),
            t.encode(WebAuthnAddKeyStartRequest.serializer(), body),
            WebAuthnStartDto.serializer(),
        )

    /** `POST /v1/account/webauthn/finish { challengeId, response, label? }` → 201 `{ ok: true }`. */
    suspend fun addKeyFinish(challengeId: String, response: JsonObject, label: String? = null) =
        t.sendUnit(
            HttpMethod.Post,
            listOf("v1", "account", "webauthn", "finish"),
            t.encode(WebAuthnAddKeyFinishRequest.serializer(), WebAuthnAddKeyFinishRequest(challengeId, response, label)),
        )

    /** `PUT /v1/account/webauthn/label { credentialId, label }` → `{ label }` (400 `key-name-invalid { reason }`). */
    suspend fun setLabel(credentialId: String, label: String): WebAuthnLabelDto =
        t.send(
            HttpMethod.Put,
            listOf("v1", "account", "webauthn", "label"),
            t.encode(WebAuthnLabelRequest.serializer(), WebAuthnLabelRequest(credentialId, label)),
            WebAuthnLabelDto.serializer(),
        )
}

/**
 * The `X2F-Session-Key` header (apps/api/src/auth/deviceBound.ts `SESSION_KEY_HEADER`) for a request
 * that may open a session, or none. Sent whether or not the server's `X2F_DEVICE_BOUND_SESSIONS` is
 * on (as the web's auth client does): off, the server never reads it (`sessionKeyOf`).
 */
internal fun sessionKeyHeaders(sessionKey: String?): Map<String, String> =
    if (sessionKey.isNullOrBlank()) emptyMap() else mapOf(com.x2f.demo.core.security.SessionProofCodec.SESSION_KEY_HEADER to sessionKey)
