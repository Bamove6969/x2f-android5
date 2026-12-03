package com.x2f.demo

import com.x2f.demo.core.auth.AuthenticatorPreference
import com.x2f.demo.core.auth.OfflineDemoPasskeyAuthenticator
import com.x2f.demo.core.auth.PasskeyChallengeRequest
import com.x2f.demo.core.auth.PasskeyOriginHelper
import com.x2f.demo.core.auth.PgpKeyParseResult
import com.x2f.demo.core.auth.parseArmoredPublicKey
import com.x2f.demo.core.auth.validateSignedChallenge
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.util.Base64

class AuthHelpersTest {

    // --- PasskeyOriginHelper & OfflineDemoPasskeyAuthenticator ---

    @Test
    fun computeAndroidApkOriginProducesExactBase64UrlNoPadding() {
        // 32-byte digest chosen to exercise URL-safe '-' (62), '_' (63), and stripped '=' padding.
        val sha256Digest = ByteArray(32) { idx ->
            when {
                idx < 30 -> when (idx % 3) {
                    0 -> 0xFB.toByte()
                    1 -> 0xFF.toByte()
                    else -> 0xFE.toByte()
                }
                idx == 30 -> 0xFB.toByte()
                else -> 0xEF.toByte()
            }
        }

        val origin = PasskeyOriginHelper.computeAndroidApkOrigin(sha256Digest)
        val expectedHash = "-__-".repeat(10) + "--8"
        assertEquals("android:apk-key-hash:$expectedHash", origin)
        assertFalse(origin.contains('+'))
        assertFalse(origin.contains('/'))
        assertFalse(origin.contains('='))
    }

    @Test(expected = IllegalArgumentException::class)
    fun computeAndroidApkOriginRejectsEmptyDigest() {
        PasskeyOriginHelper.computeAndroidApkOrigin(ByteArray(0))
    }

    @Test
    fun buildClientDataJsonSerializesWebAuthnFields() {
        val json = PasskeyOriginHelper.buildClientDataJson(
            type = "webauthn.get",
            challenge = "dGVzdC1jaGFsbGVuZ2U",
            origin = "android:apk-key-hash:abc123_-",
        )
        assertEquals(
            """{"type":"webauthn.get","challenge":"dGVzdC1jaGFsbGVuZ2U","origin":"android:apk-key-hash:abc123_-","crossOrigin":false}""",
            json,
        )
    }

    @Test
    fun offlineDemoPasskeyAuthenticatorBuildsValidAssertionAndRegistration() = runBlocking {
        val authenticator = OfflineDemoPasskeyAuthenticator()
        val origin = "android:apk-key-hash:demoOriginHash"
        val request = PasskeyChallengeRequest(
            challenge = "Y2hhbGxlbmdlLXRva2Vu",
            rpId = "x2f.trade",
            allowCredentialIds = listOf("cred-123"),
            authenticatorPreference = AuthenticatorPreference.HARDWARE_ONLY,
        )

        val assertion = authenticator.authenticate(request, origin)
        assertEquals("cred-123", assertion.credentialId)
        assertEquals("cross-platform", assertion.authenticatorAttachment)
        val decodedAssertionClientData = String(Base64.getUrlDecoder().decode(assertion.clientDataJson), Charsets.UTF_8)
        assertTrue(decodedAssertionClientData.contains("\"type\":\"webauthn.get\""))
        assertTrue(decodedAssertionClientData.contains("\"challenge\":\"Y2hhbGxlbmdlLXRva2Vu\""))
        assertTrue(decodedAssertionClientData.contains("\"origin\":\"$origin\""))

        val registration = authenticator.register(request, "alice", origin)
        assertTrue(registration.credentialId.isNotEmpty())
        assertEquals(listOf("usb", "nfc"), registration.transports)
        val decodedRegClientData = String(Base64.getUrlDecoder().decode(registration.clientDataJson), Charsets.UTF_8)
        assertTrue(decodedRegClientData.contains("\"type\":\"webauthn.create\""))
        assertTrue(decodedRegClientData.contains("\"origin\":\"$origin\""))
    }

    // --- parseArmoredPublicKey ---

    @Test
    fun parseArmoredPublicKeyAcceptsValidBlockAndComputesDeterministicFingerprint() {
        // Minimal RFC 4880 v4 Ed25519 public key packet (tag 6, version 4, algo 22)
        val ed25519Packet = byteArrayOf(
            0x99.toByte(), 0x00, 0x0D,
            0x04,
            0x65, 0x00, 0x00, 0x01,
            0x16,
            0x01, 0x02, 0x03, 0x04, 0x05, 0x06, 0x07,
        )
        val base64Body = Base64.getEncoder().encodeToString(ed25519Packet)
        val armored = """
            -----BEGIN PGP PUBLIC KEY BLOCK-----
            Version: GnuPG v2

            $base64Body
            =ABCD
            -----END PGP PUBLIC KEY BLOCK-----
        """.trimIndent()

        val result = parseArmoredPublicKey(armored)
        assertTrue("Expected Valid result, got $result", result is PgpKeyParseResult.Valid)
        val valid = result as PgpKeyParseResult.Valid
        assertEquals("Ed25519", valid.keyType)
        assertEquals(6, valid.lineCount)
        assertTrue(
            "Fingerprint must be 10 groups of 4 uppercase hex chars, got: ${valid.fingerprintPreview}",
            Regex("^[0-9A-F]{4}( [0-9A-F]{4}){9}$").matches(valid.fingerprintPreview),
        )

        // Same key without optional Version header or CRC24 must produce the exact same fingerprint.
        val compactArmored = """
            -----BEGIN PGP PUBLIC KEY BLOCK-----
            $base64Body
            -----END PGP PUBLIC KEY BLOCK-----
        """.trimIndent()
        val compactResult = parseArmoredPublicKey(compactArmored) as PgpKeyParseResult.Valid
        assertEquals(valid.fingerprintPreview, compactResult.fingerprintPreview)
        assertEquals(3, compactResult.lineCount)
    }

    @Test
    fun parseArmoredPublicKeyRejectsMissingHeader() {
        val missingHeader = """
            mQENBF3x9f8BCADK7z8=
            -----END PGP PUBLIC KEY BLOCK-----
        """.trimIndent()

        val result = parseArmoredPublicKey(missingHeader)
        assertTrue(result is PgpKeyParseResult.Invalid)
    }

    @Test
    fun parseArmoredPublicKeyRejectsEmptyBody() {
        val emptyBody = """
            -----BEGIN PGP PUBLIC KEY BLOCK-----
            Version: GnuPG v2

            -----END PGP PUBLIC KEY BLOCK-----
        """.trimIndent()

        val result = parseArmoredPublicKey(emptyBody)
        assertTrue(result is PgpKeyParseResult.Invalid)
    }

    @Test
    fun parseArmoredPublicKeyRejectsTruncatedFooter() {
        val truncatedFooter = """
            -----BEGIN PGP PUBLIC KEY BLOCK-----

            mQENBF3x9f8BCADK7z8=
            -----END PGP PUBLIC KEY
        """.trimIndent()

        val result = parseArmoredPublicKey(truncatedFooter)
        assertTrue(result is PgpKeyParseResult.Invalid)
    }

    @Test
    fun parseArmoredPublicKeyRejectsCorruptBase64Body() {
        val corruptBody = """
            -----BEGIN PGP PUBLIC KEY BLOCK-----

            !!!not-valid-base64!!!
            -----END PGP PUBLIC KEY BLOCK-----
        """.trimIndent()

        val result = parseArmoredPublicKey(corruptBody)
        assertTrue(result is PgpKeyParseResult.Invalid)
    }

    // --- validateSignedChallenge ---

    @Test
    fun validateSignedChallengeAcceptsValidClearsignedMessage() {
        val token = "x2f-login-9F4C2A18"
        val sigBody = Base64.getEncoder().encodeToString("mock-pgp-signature-bytes".toByteArray())
        val signed = """
            -----BEGIN PGP SIGNED MESSAGE-----
            Hash: SHA256

            $token
            -----BEGIN PGP SIGNATURE-----
            Version: GnuPG v2

            $sigBody
            =WXYZ
            -----END PGP SIGNATURE-----
        """.trimIndent()

        assertTrue(validateSignedChallenge(token, signed))
    }

    @Test
    fun validateSignedChallengeRejectsMismatchedToken() {
        val sigBody = Base64.getEncoder().encodeToString("mock-pgp-signature-bytes".toByteArray())
        val signed = """
            -----BEGIN PGP SIGNED MESSAGE-----
            Hash: SHA256

            x2f-login-DIFFERENT
            -----BEGIN PGP SIGNATURE-----

            $sigBody
            -----END PGP SIGNATURE-----
        """.trimIndent()

        assertFalse(validateSignedChallenge("x2f-login-9F4C2A18", signed))
    }

    @Test
    fun validateSignedChallengeRejectsMissingSignatureFramingOrEmptySignature() {
        val token = "x2f-login-9F4C2A18"
        val unsignedText = "-----BEGIN PGP SIGNED MESSAGE-----\n\n$token"
        assertFalse(validateSignedChallenge(token, unsignedText))

        val emptySig = """
            -----BEGIN PGP SIGNED MESSAGE-----
            Hash: SHA256

            $token
            -----BEGIN PGP SIGNATURE-----

            -----END PGP SIGNATURE-----
        """.trimIndent()
        assertFalse(validateSignedChallenge(token, emptySig))

        assertFalse(validateSignedChallenge("   ", emptySig))
    }
}
