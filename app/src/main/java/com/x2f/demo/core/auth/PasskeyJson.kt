package com.x2f.demo.core.auth

import com.x2f.demo.core.security.requireJsonTextDepth
import kotlinx.serialization.SerializationException
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.add
import kotlinx.serialization.json.addJsonObject
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.put
import kotlinx.serialization.json.putJsonArray
import kotlinx.serialization.json.putJsonObject
import java.util.Base64

/**
 * The pure JSON side of passkey ceremonies, kept free of Android types so it is unit-testable:
 * - reading the server's options (`PublicKeyCredentialRequestOptionsJSON` /
 *   `PublicKeyCredentialCreationOptionsJSON` from @simplewebauthn/server),
 * - building options from the legacy [PasskeyChallengeRequest],
 * - checking a Credential Manager response against the options it answers (ceremony type, challenge,
 *   allowed credential, optionally the expected `android:apk-key-hash:` origin) before it is sent,
 * - mapping response JSON to [PasskeyAssertionPayload] / [PasskeyRegistrationPayload].
 *
 * The server stays the verifier (signature, RP ID hash, origin allowlist, counter); these checks only
 * stop the app from sending an answer to the wrong challenge. Nothing here logs.
 */
object PasskeyJson {

    const val CEREMONY_GET = "webauthn.get"
    const val CEREMONY_CREATE = "webauthn.create"

    /** COSE algorithms the server accepts (`ALGORITHMS` in webauthn.ts): ES256, EdDSA, RS256. */
    val DEFAULT_ALGORITHMS = listOf(-7, -8, -257)

    private val json = Json { ignoreUnknownKeys = true }

    /** Parses a JSON object, or null when [text] is not one. */
    fun parseObject(text: String): JsonObject? = try {
        requireJsonTextDepth(text)
        json.parseToJsonElement(text) as? JsonObject
    } catch (_: SerializationException) {
        null
    } catch (_: IllegalArgumentException) {
        null
    }

    private fun JsonObject.string(key: String): String? =
        (this[key] as? JsonPrimitive)?.takeIf { it.isString }?.contentOrNull

    private fun JsonObject.obj(key: String): JsonObject? = this[key] as? JsonObject

    /** The fields of server options that the app checks the answer against. */
    data class OptionsSummary(
        val challenge: String,
        /** `rpId` (request options) or `rp.id` (creation options); null lets the platform default it. */
        val rpId: String?,
        /** `allowCredentials[].id` (request options), empty for a discoverable login. */
        val allowCredentialIds: List<String>,
    )

    /** Reads request options: `challenge` is required, the rest optional. Null when malformed. */
    fun requestOptions(optionsJson: String): OptionsSummary? {
        val o = parseObject(optionsJson) ?: return null
        val challenge = o.string("challenge")?.takeIf { it.isNotBlank() } ?: return null
        val allow = (o["allowCredentials"] as? JsonArray).orEmpty().mapNotNull { (it as? JsonObject)?.string("id") }
        return OptionsSummary(challenge, o.string("rpId"), allow)
    }

    /** Reads creation options: `challenge`, `rp` and `user.id` are required (WebAuthn L2 §5.4). */
    fun creationOptions(optionsJson: String): OptionsSummary? {
        val o = parseObject(optionsJson) ?: return null
        val challenge = o.string("challenge")?.takeIf { it.isNotBlank() } ?: return null
        val rp = o.obj("rp") ?: return null
        val user = o.obj("user") ?: return null
        if (user.string("id").isNullOrBlank()) return null
        return OptionsSummary(challenge, rp.string("id"), emptyList())
    }

    /** PublicKeyCredentialRequestOptionsJSON for the legacy [PasskeyChallengeRequest]. */
    fun requestOptionsJson(request: PasskeyChallengeRequest): String = buildJsonObject {
        put("challenge", request.challenge)
        put("rpId", request.rpId)
        put("timeout", request.timeoutMs)
        put("userVerification", request.userVerification)
        putJsonArray("allowCredentials") {
            request.allowCredentialIds.filter { it.isNotBlank() }.forEach { id ->
                addJsonObject {
                    put("id", id)
                    put("type", "public-key")
                    putJsonArray("transports") { transportsFor(request.authenticatorPreference).forEach { add(it) } }
                }
            }
        }
    }.toString()

    /**
     * PublicKeyCredentialCreationOptionsJSON for the legacy [PasskeyChallengeRequest]. The WebAuthn
     * user handle must come from the server ([PasskeyChallengeRequest.userId]); a handle invented here
     * would never match the account's and the server's discoverable login would refuse it.
     */
    fun creationOptionsJson(request: PasskeyChallengeRequest, userDisplayName: String): String {
        val userId = requireNotNull(request.userId?.takeIf { it.isNotBlank() }) {
            "Passkey registration needs the server's WebAuthn user handle (PasskeyChallengeRequest.userId)"
        }
        val name = request.userName?.takeIf { it.isNotBlank() } ?: userDisplayName
        return buildJsonObject {
            put("challenge", request.challenge)
            putJsonObject("rp") {
                put("id", request.rpId)
                put("name", request.rpName ?: request.rpId)
            }
            putJsonObject("user") {
                put("id", userId)
                put("name", name)
                put("displayName", userDisplayName)
            }
            putJsonArray("pubKeyCredParams") {
                DEFAULT_ALGORITHMS.forEach { alg -> addJsonObject { put("alg", alg); put("type", "public-key") } }
            }
            put("timeout", request.timeoutMs)
            put("attestation", "none")
            putJsonArray("excludeCredentials") {
                request.allowCredentialIds.filter { it.isNotBlank() }.forEach { id -> addJsonObject { put("id", id); put("type", "public-key") } }
            }
            putJsonObject("authenticatorSelection") {
                when (request.authenticatorPreference) {
                    AuthenticatorPreference.HARDWARE_ONLY -> {
                        put("authenticatorAttachment", "cross-platform")
                        put("residentKey", "discouraged")
                        put("requireResidentKey", false)
                    }
                    AuthenticatorPreference.DEVICE_OR_HARDWARE -> {
                        put("residentKey", "required")
                        put("requireResidentKey", true)
                    }
                }
                put("userVerification", request.userVerification)
            }
        }.toString()
    }

    private fun transportsFor(preference: AuthenticatorPreference): List<String> = when (preference) {
        AuthenticatorPreference.HARDWARE_ONLY -> listOf("usb", "nfc", "ble")
        AuthenticatorPreference.DEVICE_OR_HARDWARE -> listOf("internal", "hybrid", "usb", "nfc", "ble")
    }

    /** Why an answer was not sent; the codes are stable for UI copy and tests. */
    enum class ResponseProblem(val code: String) {
        MALFORMED("malformed-response"),
        WRONG_TYPE("wrong-credential-type"),
        ID_MISMATCH("id-mismatch"),
        CLIENT_DATA("client-data-unreadable"),
        CEREMONY("wrong-ceremony"),
        CHALLENGE("challenge-mismatch"),
        ORIGIN("origin-mismatch"),
        NOT_ALLOWED("credential-not-offered"),
        MISSING_FIELD("missing-field"),
    }

    /** A checked response: the JSON object to send as `response`, or the reason it was refused. */
    sealed interface Checked {
        data class Ok(val response: JsonObject) : Checked {
            override fun toString(): String = "Ok(<response redacted>)"
        }
        data class Refused(val problem: ResponseProblem) : Checked
    }

    /** The decoded `response.clientDataJSON` fields the app checks. */
    data class ClientData(val type: String, val challenge: String, val origin: String)

    /** Decodes a base64url `clientDataJSON` (padding tolerated). Null when unreadable. */
    fun clientData(clientDataB64Url: String): ClientData? {
        val bytes = decodeBase64Url(clientDataB64Url) ?: return null
        val o = parseObject(bytes.toString(Charsets.UTF_8)) ?: return null
        val type = o.string("type") ?: return null
        val challenge = o.string("challenge") ?: return null
        val origin = o.string("origin") ?: return null
        return ClientData(type, challenge, origin)
    }

    /** Checks an AuthenticationResponseJSON against the request options it answers. */
    fun checkAssertion(optionsJson: String, responseJson: String, expectedOrigin: String? = null): Checked {
        val options = requestOptions(optionsJson) ?: return Checked.Refused(ResponseProblem.MALFORMED)
        return check(responseJson, CEREMONY_GET, options, expectedOrigin, listOf("authenticatorData", "signature"))
    }

    /** Checks a RegistrationResponseJSON against the creation options it answers. */
    fun checkRegistration(optionsJson: String, responseJson: String, expectedOrigin: String? = null): Checked {
        val options = creationOptions(optionsJson) ?: return Checked.Refused(ResponseProblem.MALFORMED)
        return check(responseJson, CEREMONY_CREATE, options, expectedOrigin, listOf("attestationObject"))
    }

    private fun check(
        responseJson: String,
        ceremony: String,
        options: OptionsSummary,
        expectedOrigin: String?,
        required: List<String>,
    ): Checked {
        val r = parseObject(responseJson) ?: return Checked.Refused(ResponseProblem.MALFORMED)
        val id = r.string("id")?.takeIf { it.isNotBlank() } ?: return Checked.Refused(ResponseProblem.MALFORMED)
        val rawId = r.string("rawId") ?: return Checked.Refused(ResponseProblem.MALFORMED)
        if (r.string("type") != "public-key") return Checked.Refused(ResponseProblem.WRONG_TYPE)
        if (!sameBase64Url(id, rawId)) return Checked.Refused(ResponseProblem.ID_MISMATCH)
        val inner = r.obj("response") ?: return Checked.Refused(ResponseProblem.MALFORMED)
        if (required.any { inner.string(it).isNullOrBlank() }) return Checked.Refused(ResponseProblem.MISSING_FIELD)
        val cd = inner.string("clientDataJSON")?.let(::clientData) ?: return Checked.Refused(ResponseProblem.CLIENT_DATA)
        if (cd.type != ceremony) return Checked.Refused(ResponseProblem.CEREMONY)
        if (!sameBase64Url(cd.challenge, options.challenge)) return Checked.Refused(ResponseProblem.CHALLENGE)
        if (expectedOrigin != null && cd.origin != expectedOrigin) return Checked.Refused(ResponseProblem.ORIGIN)
        if (options.allowCredentialIds.isNotEmpty() && options.allowCredentialIds.none { sameBase64Url(it, id) }) {
            return Checked.Refused(ResponseProblem.NOT_ALLOWED)
        }
        return Checked.Ok(normalize(r))
    }

    /**
     * @simplewebauthn/server reads `clientExtensionResults`; some providers leave it out. An absent one
     * is added as `{}`; nothing else is touched.
     */
    fun normalize(response: JsonObject): JsonObject =
        if (response["clientExtensionResults"] is JsonObject) response
        else JsonObject(response + ("clientExtensionResults" to JsonObject(emptyMap())))

    /** An AuthenticationResponseJSON as the legacy [PasskeyAssertionPayload]. Null when malformed. */
    fun assertionPayload(response: JsonObject): PasskeyAssertionPayload? {
        val inner = response.obj("response") ?: return null
        return PasskeyAssertionPayload(
            credentialId = response.string("id") ?: return null,
            rawId = response.string("rawId") ?: return null,
            clientDataJson = inner.string("clientDataJSON") ?: return null,
            authenticatorData = inner.string("authenticatorData") ?: return null,
            signature = inner.string("signature") ?: return null,
            userHandle = inner.string("userHandle"),
            authenticatorAttachment = response.string("authenticatorAttachment"),
        )
    }

    /** A RegistrationResponseJSON as the legacy [PasskeyRegistrationPayload]. Null when malformed. */
    fun registrationPayload(response: JsonObject): PasskeyRegistrationPayload? {
        val inner = response.obj("response") ?: return null
        return PasskeyRegistrationPayload(
            credentialId = response.string("id") ?: return null,
            rawId = response.string("rawId") ?: return null,
            clientDataJson = inner.string("clientDataJSON") ?: return null,
            attestationObject = inner.string("attestationObject") ?: return null,
            transports = (inner["transports"] as? JsonArray).orEmpty().mapNotNull { (it as? JsonPrimitive)?.contentOrNull },
            authenticatorAttachment = response.string("authenticatorAttachment"),
        )
    }

    /** The legacy assertion payload as AuthenticationResponseJSON (Demo Mode's JSON ceremony). */
    fun assertionResponseJson(p: PasskeyAssertionPayload): String = buildJsonObject {
        put("id", p.credentialId)
        put("rawId", p.rawId)
        put("type", "public-key")
        putJsonObject("response") {
            put("clientDataJSON", p.clientDataJson)
            put("authenticatorData", p.authenticatorData)
            put("signature", p.signature)
            p.userHandle?.let { put("userHandle", it) }
        }
        p.authenticatorAttachment?.let { put("authenticatorAttachment", it) }
        putJsonObject("clientExtensionResults") {}
    }.toString()

    /** The legacy registration payload as RegistrationResponseJSON (Demo Mode's JSON ceremony). */
    fun registrationResponseJson(p: PasskeyRegistrationPayload): String = buildJsonObject {
        put("id", p.credentialId)
        put("rawId", p.rawId)
        put("type", "public-key")
        putJsonObject("response") {
            put("clientDataJSON", p.clientDataJson)
            put("attestationObject", p.attestationObject)
            putJsonArray("transports") { p.transports.forEach { add(it) } }
        }
        p.authenticatorAttachment?.let { put("authenticatorAttachment", it) }
        putJsonObject("clientExtensionResults") {}
    }.toString()

    /** Decodes base64url with or without padding; null when not base64url. */
    fun decodeBase64Url(value: String): ByteArray? = try {
        Base64.getUrlDecoder().decode(value.trimEnd('='))
    } catch (_: IllegalArgumentException) {
        null
    }

    /** Two base64url strings naming the same bytes (padding differences ignored). */
    fun sameBase64Url(a: String, b: String): Boolean {
        val x = decodeBase64Url(a) ?: return false
        val y = decodeBase64Url(b) ?: return false
        return x.contentEquals(y)
    }
}
