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
 * Cookies: `start` sets the device cookie `__Host-x2f_dev`, and `finish` is refused (400
 * `challenge-expired`) unless the same cookie comes back; login and register `finish` set the session
 * cookie. [X2fTransport] sends only [X2fSite.sessionCookieProvider] and keeps no jar, so a caller must
 * supply a cookie provider that carries the device cookie across the pair (docs/android-auth.md §2).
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
)

/**
 * `LoginResult` (auth/login.ts): `status` is `ok` (session cookie set), `second-factor`
 * (`pendingId`, `needs`; staff and owner only) or `approve-on-device` (`approvalId`, `number`).
 */
@Serializable
data class WebAuthnLoginResultDto(
    val status: String,
    val pendingId: String? = null,
    val needs: List<String> = emptyList(),
    val approvalId: String? = null,
    val number: JsonElement? = null,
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
)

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
)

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
)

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

    /** `POST /v1/login/webauthn/finish { challengeId, response, deviceLabel }`. */
    suspend fun loginFinish(challengeId: String, response: JsonObject, deviceLabel: String): WebAuthnLoginResultDto =
        t.send(
            HttpMethod.Post,
            listOf("v1", "login", "webauthn", "finish"),
            t.encode(WebAuthnLoginFinishRequest.serializer(), WebAuthnLoginFinishRequest(challengeId, response, deviceLabel)),
            WebAuthnLoginResultDto.serializer(),
        )

    /** `POST /v1/register/webauthn/start { tradeTag, loginName, kind }`. */
    suspend fun registerStart(body: WebAuthnRegisterStartRequest): WebAuthnStartDto =
        t.send(
            HttpMethod.Post,
            listOf("v1", "register", "webauthn", "start"),
            t.encode(WebAuthnRegisterStartRequest.serializer(), body),
            WebAuthnStartDto.serializer(),
        )

    /** `POST /v1/register/webauthn/finish` → 201 `{ tradeTag }`. */
    suspend fun registerFinish(body: WebAuthnRegisterFinishRequest): WebAuthnRegisteredDto =
        t.send(
            HttpMethod.Post,
            listOf("v1", "register", "webauthn", "finish"),
            t.encode(WebAuthnRegisterFinishRequest.serializer(), body),
            WebAuthnRegisteredDto.serializer(),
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
