package com.x2f.demo.core.auth

import kotlinx.serialization.Serializable
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json
import java.security.MessageDigest
import java.util.Base64

enum class AuthenticatorPreference {
    HARDWARE_ONLY,
    DEVICE_OR_HARDWARE,
}

@Serializable
data class PasskeyChallengeRequest(
    val challenge: String,
    val rpId: String,
    val allowCredentialIds: List<String> = emptyList(),
    val timeoutMs: Long = 60_000L,
    val userVerification: String = "preferred",
    val authenticatorPreference: AuthenticatorPreference = AuthenticatorPreference.DEVICE_OR_HARDWARE,
    /** Registration only: the server's WebAuthn user handle (base64url), `options.user.id`. */
    val userId: String? = null,
    /** Registration only: `options.user.name` (the Trade Tag); defaults to the display name. */
    val userName: String? = null,
    /** Registration only: `options.rp.name`; defaults to [rpId]. */
    val rpName: String? = null,
)

@Serializable
data class PasskeyAssertionPayload(
    val credentialId: String,
    val rawId: String,
    val clientDataJson: String,
    val authenticatorData: String,
    val signature: String,
    val userHandle: String? = null,
    val authenticatorAttachment: String? = null,
)

@Serializable
data class PasskeyRegistrationPayload(
    val credentialId: String,
    val rawId: String,
    val clientDataJson: String,
    val attestationObject: String,
    val transports: List<String> = emptyList(),
    val authenticatorAttachment: String? = null,
)

@Serializable
private data class CollectedClientData(
    val type: String,
    val challenge: String,
    val origin: String,
    val crossOrigin: Boolean = false,
)

/**
 * Helpers for Android FIDO2 / WebAuthn origin derivation and clientDataJSON construction,
 * matching Google Credential Manager and SimpleWebAuthn specifications.
 */
object PasskeyOriginHelper {

    private val clientDataJsonFormat = Json {
        encodeDefaults = true
    }

    /**
     * Computes the WebAuthn origin string for an Android APK signing certificate SHA-256 digest:
     * `"android:apk-key-hash:<base64url-without-padding>"`.
     */
    fun computeAndroidApkOrigin(signingCertSha256: ByteArray): String {
        require(signingCertSha256.isNotEmpty()) { "Signing certificate SHA-256 digest must not be empty" }
        val base64UrlNoPad = Base64.getUrlEncoder()
            .withoutPadding()
            .encodeToString(signingCertSha256)
        return "android:apk-key-hash:$base64UrlNoPad"
    }

    /**
     * Builds a serialized WebAuthn `clientDataJSON` string for ceremonies such as
     * `"webauthn.get"` or `"webauthn.create"`.
     */
    fun buildClientDataJson(type: String, challenge: String, origin: String): String {
        require(type.isNotBlank()) { "WebAuthn ceremony type must not be blank" }
        require(challenge.isNotBlank()) { "WebAuthn challenge must not be blank" }
        require(origin.isNotBlank()) { "WebAuthn origin must not be blank" }
        return clientDataJsonFormat.encodeToString(
            CollectedClientData(
                type = type,
                challenge = challenge,
                origin = origin,
                crossOrigin = false,
            ),
        )
    }
}

/**
 * The typed end of a passkey ceremony. Nothing here carries a secret in its `toString()`: a
 * [Success]'s response JSON (a signed assertion or a new public key) is redacted there, so it never
 * reaches a log by accident.
 */
sealed interface PasskeyOutcome {
    /** The RegistrationResponseJSON / AuthenticationResponseJSON to send as the `finish` `response`. */
    class Success(val responseJson: String) : PasskeyOutcome {
        override fun toString(): String = "Success(<response redacted>)"
        override fun equals(other: Any?): Boolean = other is Success && other.responseJson == responseJson
        override fun hashCode(): Int = responseJson.hashCode()
    }

    /** The person dismissed the sheet. Not an error: show nothing, let them try again. */
    data object Cancelled : PasskeyOutcome

    /** No passkey on this device (or in its providers) matches the request. */
    data object NoCredential : PasskeyOutcome

    /** The ceremony was interrupted (another request, the app went away); retrying may work. */
    data object Interrupted : PasskeyOutcome

    /**
     * No provider can do this here: no Play services / credential provider, provider misconfigured,
     * no create option, or an Android version without support.
     */
    data class Unavailable(val reason: String) : PasskeyOutcome

    /**
     * A WebAuthn DOM error from the platform (`androidx.credentials.TYPE_*_ERROR`). Common ones:
     * `InvalidStateError` (this authenticator already holds a credential in `excludeCredentials`),
     * `NotAllowedError` (often the RP ID / Digital Asset Links check failing), `SecurityError`.
     */
    data class DomError(val name: String) : PasskeyOutcome {
        val alreadyRegistered: Boolean get() = name == "InvalidStateError"
    }

    /** The server's options were not valid WebAuthn JSON; nothing was shown to the person. */
    data object InvalidOptions : PasskeyOutcome

    /** The provider answered, but not to these options (see [PasskeyJson.ResponseProblem]); not sent. */
    data class InvalidResponse(val problem: String) : PasskeyOutcome

    /** Any other failure, by its Credential Manager error type only (never its message). */
    data class Failed(val type: String) : PasskeyOutcome
}

/** A legacy-API ceremony that did not end in [PasskeyOutcome.Success]. */
class PasskeyCeremonyException(val outcome: PasskeyOutcome) : Exception("Passkey ceremony ended: $outcome")

/**
 * Abstraction over Android passkey ceremonies so Demo Mode works offline while production builds
 * plug into `androidx.credentials.CredentialManager` ([AndroidCredentialPasskeyAuthenticator]).
 *
 * The X2F server hands out complete options JSON on every WebAuthn `start` and verifies the response
 * JSON on `finish`, so [getAssertion] / [createCredential] are the paths to use against it: the
 * options pass through unchanged. [authenticate] / [register] are the older structured form; they
 * throw [PasskeyCeremonyException] on anything but success.
 */
interface PasskeyAuthenticator {
    suspend fun authenticate(
        request: PasskeyChallengeRequest,
        origin: String,
    ): PasskeyAssertionPayload

    suspend fun register(
        request: PasskeyChallengeRequest,
        userDisplayName: String,
        origin: String,
    ): PasskeyRegistrationPayload

    /** PublicKeyCredentialRequestOptionsJSON (from `/v1/{login,confirm}/webauthn/start`) → AuthenticationResponseJSON. */
    suspend fun getAssertion(requestOptionsJson: String): PasskeyOutcome

    /** PublicKeyCredentialCreationOptionsJSON (from `/v1/{register,account}/webauthn/start`) → RegistrationResponseJSON. */
    suspend fun createCredential(creationOptionsJson: String): PasskeyOutcome
}

/**
 * Deterministic offline authenticator for Demo Mode. Produces structurally valid Base64URL
 * WebAuthn payloads without requiring Play Services or network connectivity.
 */
class OfflineDemoPasskeyAuthenticator(
    private val defaultCredentialId: String = "demo-passkey-cred-01",
    private val defaultUserHandle: String = "demo-user-handle",
    /** The origin Demo Mode writes into clientDataJSON for the JSON ceremonies. */
    private val demoOrigin: String = "android:apk-key-hash:demo",
) : PasskeyAuthenticator {

    override suspend fun getAssertion(requestOptionsJson: String): PasskeyOutcome {
        val o = PasskeyJson.requestOptions(requestOptionsJson) ?: return PasskeyOutcome.InvalidOptions
        val payload = authenticate(
            PasskeyChallengeRequest(challenge = o.challenge, rpId = o.rpId ?: "demo.x2f", allowCredentialIds = o.allowCredentialIds),
            demoOrigin,
        )
        return PasskeyOutcome.Success(PasskeyJson.assertionResponseJson(payload))
    }

    override suspend fun createCredential(creationOptionsJson: String): PasskeyOutcome {
        val o = PasskeyJson.creationOptions(creationOptionsJson) ?: return PasskeyOutcome.InvalidOptions
        val payload = register(
            PasskeyChallengeRequest(challenge = o.challenge, rpId = o.rpId ?: "demo.x2f"),
            userDisplayName = "Demo trader",
            origin = demoOrigin,
        )
        return PasskeyOutcome.Success(PasskeyJson.registrationResponseJson(payload))
    }

    override suspend fun authenticate(
        request: PasskeyChallengeRequest,
        origin: String,
    ): PasskeyAssertionPayload {
        val credentialId = request.allowCredentialIds.firstOrNull()?.takeIf { it.isNotBlank() }
            ?: defaultCredentialId
        val clientDataJson = PasskeyOriginHelper.buildClientDataJson(
            type = "webauthn.get",
            challenge = request.challenge,
            origin = origin,
        )
        val rpIdHash = sha256(request.rpId.toByteArray(Charsets.UTF_8))
        // WebAuthn authenticatorData: 32-byte rpIdHash + 1-byte flags (UP|UV = 0x05) + 4-byte signCount
        val authDataBytes = rpIdHash + byteArrayOf(0x05, 0x00, 0x00, 0x00, 0x01)
        val clientDataHash = sha256(clientDataJson.toByteArray(Charsets.UTF_8))
        val signatureBytes = sha256(authDataBytes + clientDataHash)
        val attachment = when (request.authenticatorPreference) {
            AuthenticatorPreference.HARDWARE_ONLY -> "cross-platform"
            AuthenticatorPreference.DEVICE_OR_HARDWARE -> "platform"
        }

        return PasskeyAssertionPayload(
            credentialId = credentialId,
            rawId = credentialId,
            clientDataJson = encodeBase64Url(clientDataJson.toByteArray(Charsets.UTF_8)),
            authenticatorData = encodeBase64Url(authDataBytes),
            signature = encodeBase64Url(signatureBytes),
            userHandle = encodeBase64Url(defaultUserHandle.toByteArray(Charsets.UTF_8)),
            authenticatorAttachment = attachment,
        )
    }

    override suspend fun register(
        request: PasskeyChallengeRequest,
        userDisplayName: String,
        origin: String,
    ): PasskeyRegistrationPayload {
        val clientDataJson = PasskeyOriginHelper.buildClientDataJson(
            type = "webauthn.create",
            challenge = request.challenge,
            origin = origin,
        )
        val credentialSeed = "${request.rpId}:$userDisplayName:${request.challenge}"
        val credentialId = encodeBase64Url(sha256(credentialSeed.toByteArray(Charsets.UTF_8)).copyOf(16))
        val attestationBytes = sha256("demo-attestation:$credentialId:$origin".toByteArray(Charsets.UTF_8))
        val (transports, attachment) = when (request.authenticatorPreference) {
            AuthenticatorPreference.HARDWARE_ONLY -> listOf("usb", "nfc") to "cross-platform"
            AuthenticatorPreference.DEVICE_OR_HARDWARE -> listOf("internal", "hybrid") to "platform"
        }

        return PasskeyRegistrationPayload(
            credentialId = credentialId,
            rawId = credentialId,
            clientDataJson = encodeBase64Url(clientDataJson.toByteArray(Charsets.UTF_8)),
            attestationObject = encodeBase64Url(attestationBytes),
            transports = transports,
            authenticatorAttachment = attachment,
        )
    }

    private fun sha256(bytes: ByteArray): ByteArray =
        MessageDigest.getInstance("SHA-256").digest(bytes)

    private fun encodeBase64Url(bytes: ByteArray): String =
        Base64.getUrlEncoder().withoutPadding().encodeToString(bytes)
}
