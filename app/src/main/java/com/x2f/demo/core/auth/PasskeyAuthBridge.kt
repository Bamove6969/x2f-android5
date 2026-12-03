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
 * Abstraction over Android passkey ceremonies so Demo Mode works offline while production builds
 * can plug directly into `androidx.credentials.CredentialManager`.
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
}

/**
 * Deterministic offline authenticator for Demo Mode. Produces structurally valid Base64URL
 * WebAuthn payloads without requiring Play Services or network connectivity.
 */
class OfflineDemoPasskeyAuthenticator(
    private val defaultCredentialId: String = "demo-passkey-cred-01",
    private val defaultUserHandle: String = "demo-user-handle",
) : PasskeyAuthenticator {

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
