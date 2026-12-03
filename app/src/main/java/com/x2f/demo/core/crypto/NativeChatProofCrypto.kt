package com.x2f.demo.core.crypto

import java.security.KeyPair
import java.security.KeyPairGenerator
import java.security.PrivateKey
import java.security.PublicKey
import java.security.SecureRandom
import java.util.Arrays
import java.util.Base64
import javax.crypto.AEADBadTagException
import javax.crypto.Cipher
import javax.crypto.KeyAgreement
import javax.crypto.Mac
import javax.crypto.spec.GCMParameterSpec
import javax.crypto.spec.SecretKeySpec

/**
 * Encrypted envelope produced by [NativeChatProofCrypto] for E2E trade chat messages and
 * ProofBlur redacted JPEG payment receipts.
 *
 * Maps conceptually to X2F's `ChatEnvelopeV2Shape` (`packages/trade/src/chat.ts`) and
 * `ChatEnvelopeV2` (`packages/protocol/src/chatV2.ts`), carrying the protocol version,
 * AEAD algorithm identifier, fresh per-message nonce, and authenticated ciphertext (including
 * the 16-byte authentication tag).
 */
data class EncryptedEnvelope(
    val version: Int = NativeChatProofCrypto.ENVELOPE_VERSION,
    val algorithm: String = NativeChatProofCrypto.ALGORITHM_AES_256_GCM,
    val nonce: ByteArray,
    val ciphertext: ByteArray,
) {
    /** Canonical standard Base64 encoding of [nonce], matching `chat.ts` wire expectations. */
    fun nonceBase64(): String = Base64.getEncoder().encodeToString(nonce)

    /** Canonical standard Base64 encoding of [ciphertext], matching `chat.ts` wire expectations. */
    fun ciphertextBase64(): String = Base64.getEncoder().encodeToString(ciphertext)

    override fun equals(other: Any?): Boolean {
        if (this === other) return true
        if (other !is EncryptedEnvelope) return false
        return version == other.version &&
            algorithm == other.algorithm &&
            nonce.contentEquals(other.nonce) &&
            ciphertext.contentEquals(other.ciphertext)
    }

    override fun hashCode(): Int {
        var result = version
        result = 31 * result + algorithm.hashCode()
        result = 31 * result + nonce.contentHashCode()
        result = 31 * result + ciphertext.contentHashCode()
        return result
    }
}

/**
 * Pure-Kotlin / JCA native E2E encryption for X2F trade chat messages and ProofBlur receipts,
 * enabling Android to encrypt and decrypt with **zero WebView**.
 *
 * ### Mapping to X2F `packages/trade/src/chat.ts` & `@x2f/protocol` (`chatV2.ts`)
 * In X2F's TypeScript stack:
 * - `chat.ts` enforces envelope shapes (`ChatEnvelope` v1, `ChatEnvelopeV2Shape` v2, and
 *   `ChatEnvelopeV3Shape` v3 private mod lanes), `CHAT_BODY_MAX_BYTES = 16 KiB`,
 *   `CHAT_TEXT_MAX_BYTES = 2000` UTF-8 bytes, non-negative integer `seq` (`isValidSeq`), and
 *   verifies chat identity proofs (`chatIdentityProofBytes` / `chatIdentityProofValid`) where
 *   each trader's Ed25519 `signPublic` is mapped to an X25519 `boxPublic`.
 * - `packages/protocol/src/chatV2.ts` wraps a 32-byte per-chat key (`TK`) to each member's
 *   X25519 `boxPublic` via `crypto_box_seal`, encrypts padded `{type, payload}` using
 *   `crypto_aead_xchacha20poly1305_ietf` with a 24-byte nonce and NUL-separated associated data
 *   (`"x2f/chat/v2\0" || trade || "\0" || from || "\0" || seq`), and attaches a detached Ed25519
 *   signature over `"x2f/chat-envelope/v2\0" || canonicalJson(...)`.
 *
 * ### Native Android JCA Construction
 * This implementation uses only standard JCA primitives (JDK 17 / Android Conscrypt, zero JNI):
 * 1. **Key Agreement**: X25519 (`KeyPairGenerator.getInstance("X25519")` /
 *    `KeyAgreement.getInstance("X25519")`) matching X2F's Curve25519 `boxPublic`/`boxPrivate`.
 *    All-zero shared secrets from low-order points are rejected per RFC 7748 §6.1.
 * 2. **Key Derivation**: HKDF-SHA256 (RFC 5869) binds the raw 32-byte X25519 secret to
 *    `tradeCode` using domain-separated salt (`"x2f/hkdf-salt/v1\0" || tradeCode`) and info
 *    (`"x2f/chat-proof/v1\0" || tradeCode`), yielding a 32-byte AES-256 symmetric key.
 * 3. **Authenticated Encryption**: AES-256-GCM (`AES/GCM/NoPadding`, 12-byte `SecureRandom`
 *    nonce, 128-bit authentication tag) with strict NUL-separated domain AAD:
 *    - Chat messages: `"x2f/chat/v2\0" || tradeCode || "\0" || seq`
 *    - ProofBlur JPEG receipts: `"x2f/proof/v1\0" || tradeCode || "\0" || proofId`
 *    Decryption always recomputes the expected AAD from caller-supplied parameters, so any
 *    tampered ciphertext, wrong `tradeCode`, wrong `seq`, wrong `proofId`, or cross-domain
 *    replay fails tag verification with [AEADBadTagException].
 *
 * ### Web Interop Note (libsodium XChaCha20-Poly1305 Bridge)
 * `@x2f/web` uses `libsodium-wrappers` (`crypto_aead_xchacha20poly1305_ietf` with 24-byte
 * nonces, `crypto_box_seal` for wrapping `TK`, BLAKE2b `crypto_generichash` for `tkh`, bucket
 * padding `[256, 1024, 4096, 16384, 65536]`, and Ed25519 detached signatures). JCA does not
 * ship XChaCha20-Poly1305 or BLAKE2b natively; therefore, for direct wire-level interop with
 * `@x2f/web` v2 envelopes, plug in a `lazysodium-android` (or libsodium JNI) cipher adapter
 * behind this same envelope & AAD contract while using this pure-JCA AES-256-GCM path for
 * native Android-to-Android E2E encryption and local encrypted storage.
 */
object NativeChatProofCrypto {

    const val ENVELOPE_VERSION: Int = 2
    const val ALGORITHM_AES_256_GCM: String = "AES-256-GCM"

    const val SHARED_SECRET_BYTES: Int = 32
    const val AES_GCM_NONCE_BYTES: Int = 12
    const val AES_GCM_TAG_BITS: Int = 128
    const val AES_GCM_TAG_BYTES: Int = AES_GCM_TAG_BITS / 8

    private const val X25519_ALGORITHM = "X25519"
    private const val HMAC_SHA256_ALGORITHM = "HmacSHA256"
    private const val AES_ALGORITHM = "AES"
    private const val AES_GCM_TRANSFORMATION = "AES/GCM/NoPadding"

    private const val HKDF_SALT_DOMAIN = "x2f/hkdf-salt/v1\u0000"
    private const val HKDF_INFO_DOMAIN = "x2f/chat-proof/v1\u0000"
    private const val CHAT_AAD_DOMAIN = "x2f/chat/v2\u0000"
    private const val PROOF_AAD_DOMAIN = "x2f/proof/v1\u0000"

    private val secureRandom: SecureRandom = SecureRandom()

    /**
     * Generates an ephemeral or per-trade X25519 key pair using JCA's `"X25519"` provider.
     */
    fun generateX25519KeyPair(): KeyPair {
        val generator = KeyPairGenerator.getInstance(X25519_ALGORITHM)
        return generator.generateKeyPair()
    }

    /**
     * Derives a 32-byte trade-scoped symmetric key from X25519 Diffie-Hellman key agreement
     * followed by HKDF-SHA256 (RFC 5869) bound to [tradeCode].
     *
     * Both Alice (`deriveTradeSharedSecret(alicePriv, bobPub, tradeCode)`) and Bob
     * (`deriveTradeSharedSecret(bobPriv, alicePub, tradeCode)`) derive the exact same 32-byte key.
     *
     * @throws IllegalArgumentException if [tradeCode] is blank or X25519 yields an all-zero
     * low-order shared secret.
     */
    fun deriveTradeSharedSecret(
        myX25519PrivateKey: PrivateKey,
        peerX25519PublicKey: PublicKey,
        tradeCode: String,
    ): ByteArray {
        require(tradeCode.isNotBlank()) { "tradeCode must not be blank" }

        val agreement = KeyAgreement.getInstance(X25519_ALGORITHM)
        agreement.init(myX25519PrivateKey)
        agreement.doPhase(peerX25519PublicKey, true)
        val rawShared = agreement.generateSecret()

        try {
            require(rawShared.size == SHARED_SECRET_BYTES) {
                "Unexpected X25519 shared secret length: ${rawShared.size}"
            }
            require(!isAllZero(rawShared)) {
                "Low-order X25519 public key rejected (all-zero shared secret)"
            }

            val salt = (HKDF_SALT_DOMAIN + tradeCode).toByteArray(Charsets.UTF_8)
            val info = (HKDF_INFO_DOMAIN + tradeCode).toByteArray(Charsets.UTF_8)
            return hkdfSha256(ikm = rawShared, salt = salt, info = info, length = SHARED_SECRET_BYTES)
        } finally {
            Arrays.fill(rawShared, 0.toByte())
        }
    }

    /**
     * Encrypts a UTF-8 trade chat [plaintext] with AES-256-GCM under [sharedSecret],
     * binding [tradeCode] and sequence number [seq] in the authenticated associated data (AAD).
     */
    fun encryptChatMessage(
        plaintext: String,
        sharedSecret: ByteArray,
        tradeCode: String,
        seq: Long,
    ): EncryptedEnvelope {
        validateSharedSecret(sharedSecret)
        validateChatContext(tradeCode, seq)

        val aad = chatAad(tradeCode, seq)
        val plaintextBytes = plaintext.toByteArray(Charsets.UTF_8)
        return encryptAead(plaintextBytes, sharedSecret, aad)
    }

    /**
     * Authenticates and decrypts a trade chat [envelope] under [sharedSecret], verifying
     * that the envelope's GCM tag matches the caller-supplied [tradeCode] and [seq].
     *
     * @throws AEADBadTagException if the ciphertext/nonce was tampered with or if
     * [sharedSecret], [tradeCode], or [seq] does not match the encrypted envelope.
     */
    fun decryptChatMessage(
        envelope: EncryptedEnvelope,
        sharedSecret: ByteArray,
        tradeCode: String,
        seq: Long,
    ): String {
        validateSharedSecret(sharedSecret)
        validateChatContext(tradeCode, seq)

        val aad = chatAad(tradeCode, seq)
        val plaintextBytes = decryptAead(envelope, sharedSecret, aad)
        return String(plaintextBytes, Charsets.UTF_8)
    }

    /**
     * Encrypts ProofBlur redacted JPEG receipt bytes ([redactedJpeg]) with AES-256-GCM under
     * [sharedSecret], binding [tradeCode] and [proofId] in the authenticated associated data (AAD).
     */
    fun encryptProofBytes(
        redactedJpeg: ByteArray,
        sharedSecret: ByteArray,
        tradeCode: String,
        proofId: String,
    ): EncryptedEnvelope {
        validateSharedSecret(sharedSecret)
        validateProofContext(tradeCode, proofId)

        val aad = proofAad(tradeCode, proofId)
        return encryptAead(redactedJpeg, sharedSecret, aad)
    }

    /**
     * Authenticates and decrypts ProofBlur redacted JPEG bytes from [envelope] under
     * [sharedSecret], verifying that the GCM tag matches the caller-supplied [tradeCode]
     * and [proofId].
     *
     * @throws AEADBadTagException if the ciphertext/nonce was tampered with or if
     * [sharedSecret], [tradeCode], or [proofId] does not match the encrypted envelope.
     */
    fun decryptProofBytes(
        envelope: EncryptedEnvelope,
        sharedSecret: ByteArray,
        tradeCode: String,
        proofId: String,
    ): ByteArray {
        validateSharedSecret(sharedSecret)
        validateProofContext(tradeCode, proofId)

        val aad = proofAad(tradeCode, proofId)
        return decryptAead(envelope, sharedSecret, aad)
    }

    private fun encryptAead(
        plaintext: ByteArray,
        sharedSecret: ByteArray,
        aad: ByteArray,
    ): EncryptedEnvelope {
        val nonce = ByteArray(AES_GCM_NONCE_BYTES).also { secureRandom.nextBytes(it) }
        val cipher = Cipher.getInstance(AES_GCM_TRANSFORMATION)
        val keySpec = SecretKeySpec(sharedSecret, AES_ALGORITHM)
        val gcmSpec = GCMParameterSpec(AES_GCM_TAG_BITS, nonce)
        cipher.init(Cipher.ENCRYPT_MODE, keySpec, gcmSpec)
        cipher.updateAAD(aad)
        val ciphertext = cipher.doFinal(plaintext)
        return EncryptedEnvelope(
            version = ENVELOPE_VERSION,
            algorithm = ALGORITHM_AES_256_GCM,
            nonce = nonce,
            ciphertext = ciphertext,
        )
    }

    private fun decryptAead(
        envelope: EncryptedEnvelope,
        sharedSecret: ByteArray,
        aad: ByteArray,
    ): ByteArray {
        require(envelope.version == ENVELOPE_VERSION) {
            "Unsupported envelope version: ${envelope.version}"
        }
        require(envelope.algorithm == ALGORITHM_AES_256_GCM) {
            "Unsupported envelope algorithm: ${envelope.algorithm}"
        }
        require(envelope.nonce.size == AES_GCM_NONCE_BYTES) {
            "Invalid AES-GCM nonce length: ${envelope.nonce.size} (expected $AES_GCM_NONCE_BYTES)"
        }
        require(envelope.ciphertext.size >= AES_GCM_TAG_BYTES) {
            "Ciphertext too short to contain authentication tag"
        }

        val cipher = Cipher.getInstance(AES_GCM_TRANSFORMATION)
        val keySpec = SecretKeySpec(sharedSecret, AES_ALGORITHM)
        val gcmSpec = GCMParameterSpec(AES_GCM_TAG_BITS, envelope.nonce.copyOf())
        cipher.init(Cipher.DECRYPT_MODE, keySpec, gcmSpec)
        cipher.updateAAD(aad)
        return cipher.doFinal(envelope.ciphertext)
    }

    /**
     * RFC 5869 HKDF-SHA256 (Extract + Expand).
     */
    private fun hkdfSha256(
        ikm: ByteArray,
        salt: ByteArray,
        info: ByteArray,
        length: Int,
    ): ByteArray {
        require(length in 1..(255 * 32)) { "Invalid HKDF output length: $length" }

        // HKDF-Extract: PRK = HMAC-SHA256(salt, IKM)
        val prk = hmacSha256(key = salt, data = ikm)
        try {
            // HKDF-Expand: T(1) || T(2) || ... truncated to `length`
            val okm = ByteArray(length)
            var previousT = ByteArray(0)
            var offset = 0
            var counter = 1
            while (offset < length) {
                val mac = Mac.getInstance(HMAC_SHA256_ALGORITHM)
                mac.init(SecretKeySpec(prk, HMAC_SHA256_ALGORITHM))
                if (previousT.isNotEmpty()) {
                    mac.update(previousT)
                }
                mac.update(info)
                mac.update(counter.toByte())
                val block = mac.doFinal()
                val copyLen = minOf(block.size, length - offset)
                System.arraycopy(block, 0, okm, offset, copyLen)
                previousT = block
                offset += copyLen
                counter++
            }
            return okm
        } finally {
            Arrays.fill(prk, 0.toByte())
        }
    }

    private fun hmacSha256(key: ByteArray, data: ByteArray): ByteArray {
        val mac = Mac.getInstance(HMAC_SHA256_ALGORITHM)
        mac.init(SecretKeySpec(key, HMAC_SHA256_ALGORITHM))
        return mac.doFinal(data)
    }

    private fun chatAad(tradeCode: String, seq: Long): ByteArray =
        "$CHAT_AAD_DOMAIN$tradeCode\u0000$seq".toByteArray(Charsets.UTF_8)

    private fun proofAad(tradeCode: String, proofId: String): ByteArray =
        "$PROOF_AAD_DOMAIN$tradeCode\u0000$proofId".toByteArray(Charsets.UTF_8)

    private fun validateSharedSecret(sharedSecret: ByteArray) {
        require(sharedSecret.size == SHARED_SECRET_BYTES) {
            "sharedSecret must be $SHARED_SECRET_BYTES bytes, got ${sharedSecret.size}"
        }
    }

    private fun validateChatContext(tradeCode: String, seq: Long) {
        require(tradeCode.isNotBlank()) { "tradeCode must not be blank" }
        require(seq >= 0L) { "seq must be non-negative, got $seq" }
    }

    private fun validateProofContext(tradeCode: String, proofId: String) {
        require(tradeCode.isNotBlank()) { "tradeCode must not be blank" }
        require(proofId.isNotBlank()) { "proofId must not be blank" }
    }

    private fun isAllZero(bytes: ByteArray): Boolean {
        var acc = 0
        for (b in bytes) {
            acc = acc or b.toInt()
        }
        return acc == 0
    }
}
