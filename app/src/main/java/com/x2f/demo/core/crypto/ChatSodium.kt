package com.x2f.demo.core.crypto

import org.bouncycastle.crypto.digests.Blake2bDigest
import org.bouncycastle.crypto.engines.XSalsa20Engine
import org.bouncycastle.crypto.macs.Poly1305
import org.bouncycastle.crypto.modes.ChaCha20Poly1305
import org.bouncycastle.crypto.params.AEADParameters
import org.bouncycastle.crypto.params.KeyParameter
import org.bouncycastle.crypto.params.ParametersWithIV
import org.bouncycastle.math.ec.rfc7748.X25519
import org.bouncycastle.math.ec.rfc8032.Ed25519
import java.math.BigInteger
import java.security.MessageDigest
import java.security.SecureRandom

/**
 * The libsodium primitives the web's trade chat uses (packages/protocol, libsodium-wrappers 0.8.4),
 * byte-for-byte, on Bouncy Castle's lightweight API (no JCA provider is registered, so it runs the same
 * on every Android API level and in plain JVM unit tests). Checked against vectors made by the web's own
 * libsodium (app/src/test/resources/chat-v2-vectors.json, ChatV2GoldenVectorsTest).
 *
 * - Ed25519 (`crypto_sign_*`): a libsodium secret key is seed(32) || public(32); BC signs from the seed.
 * - X25519 (`crypto_scalarmult`, clamped), refusing an all-zero shared secret as libsodium does.
 * - Ed25519 → X25519 key conversion (`crypto_sign_ed25519_pk_to_curve25519` / `_sk_to_curve25519`).
 * - BLAKE2b (`crypto_generichash`), optionally keyed.
 * - XChaCha20-Poly1305 IETF (`crypto_aead_xchacha20poly1305_ietf_*`) = HChaCha20 subkey + RFC 8439 AEAD.
 * - XSalsa20-Poly1305 (`crypto_secretbox_easy`), HSalsa20 (`crypto_box_beforenm`'s core) and
 *   `crypto_box_seal` / `crypto_box_seal_open` (ephemeral X25519, nonce = BLAKE2b-24(epk || pk)).
 *
 * Every opening failure is a [ChatSodiumException] with no detail about the secret material.
 */
object ChatSodium {
    const val SIGN_PUBLIC_BYTES = 32
    const val SIGN_SECRET_BYTES = 64
    const val SIGNATURE_BYTES = 64
    const val BOX_KEY_BYTES = 32
    const val XCHACHA_NONCE_BYTES = 24
    const val MAC_BYTES = 16
    const val SEAL_BYTES = BOX_KEY_BYTES + MAC_BYTES

    private val P: BigInteger = BigInteger.ONE.shiftLeft(255).subtract(BigInteger.valueOf(19))

    /** Thrown for an AEAD/box that does not open, or a key libsodium would refuse. */
    class ChatSodiumException(message: String) : Exception(message)

    // ── Ed25519 ────────────────────────────────────────────────────────────

    /** `crypto_sign_seed_keypair`: (public 32, secret 64 = seed || public). */
    fun ed25519KeyPairFromSeed(seed: ByteArray): Pair<ByteArray, ByteArray> {
        require(seed.size == 32) { "seed must be 32 bytes" }
        val pk = ByteArray(SIGN_PUBLIC_BYTES)
        Ed25519.generatePublicKey(seed, 0, pk, 0)
        return pk to (seed + pk)
    }

    /** `crypto_sign_detached` with a libsodium secret key (seed || public). */
    fun ed25519Sign(secret: ByteArray, message: ByteArray): ByteArray {
        require(secret.size == SIGN_SECRET_BYTES) { "secret key must be 64 bytes" }
        val pk = ByteArray(SIGN_PUBLIC_BYTES)
        Ed25519.generatePublicKey(secret, 0, pk, 0)
        // As libsodium's own check in the web's signerSecret: the key's public half is its seed's.
        require(MessageDigest.isEqual(pk, secret.copyOfRange(32, 64))) { "secret key does not match its public half" }
        val sig = ByteArray(SIGNATURE_BYTES)
        Ed25519.sign(secret, 0, message, 0, message.size, sig, 0)
        return sig
    }

    /**
     * `crypto_sign_verify_detached`. The public key must be a canonical point of the prime-order
     * subgroup (BC's full validation, as libsodium refuses small-order keys); never throws.
     */
    fun ed25519Verify(signature: ByteArray, message: ByteArray, publicKey: ByteArray): Boolean {
        if (signature.size != SIGNATURE_BYTES || publicKey.size != SIGN_PUBLIC_BYTES) return false
        return try {
            Ed25519.validatePublicKeyFull(publicKey, 0) && Ed25519.verify(signature, 0, publicKey, 0, message, 0, message.size)
        } catch (_: RuntimeException) {
            false
        }
    }

    /**
     * `crypto_sign_ed25519_pk_to_curve25519`: u = (1 + y) / (1 − y) mod p, for a valid public key
     * only (libsodium refuses small-order and off-subgroup points; so does this).
     */
    fun ed25519PublicToX25519(publicKey: ByteArray): ByteArray {
        if (publicKey.size != SIGN_PUBLIC_BYTES || !runCatching { Ed25519.validatePublicKeyFull(publicKey, 0) }.getOrDefault(false)) {
            throw ChatSodiumException("invalid Ed25519 public key")
        }
        val le = publicKey.copyOf()
        le[31] = (le[31].toInt() and 0x7f).toByte()
        val y = BigInteger(1, le.reversedArray())
        val one = BigInteger.ONE
        val u = one.add(y).multiply(one.subtract(y).mod(P).modInverse(P)).mod(P)
        return toLittleEndian32(u)
    }

    /** `crypto_sign_ed25519_sk_to_curve25519`: the clamped first half of SHA-512(seed). */
    fun ed25519SecretToX25519(secret: ByteArray): ByteArray {
        require(secret.size == SIGN_SECRET_BYTES || secret.size == 32) { "secret key must be 64 (or a 32-byte seed)" }
        val h = MessageDigest.getInstance("SHA-512").digest(secret.copyOfRange(0, 32))
        val out = h.copyOfRange(0, 32)
        h.fill(0)
        out[0] = (out[0].toInt() and 248).toByte()
        out[31] = ((out[31].toInt() and 127) or 64).toByte()
        return out
    }

    // ── X25519 ─────────────────────────────────────────────────────────────

    /** `crypto_scalarmult_base`. */
    fun x25519Base(secret: ByteArray): ByteArray {
        require(secret.size == BOX_KEY_BYTES) { "X25519 secret must be 32 bytes" }
        val out = ByteArray(BOX_KEY_BYTES)
        X25519.scalarMultBase(secret, 0, out, 0)
        return out
    }

    /** `crypto_scalarmult`; an all-zero result (a low-order public key) is refused, as libsodium does. */
    fun x25519(secret: ByteArray, publicKey: ByteArray): ByteArray {
        require(secret.size == BOX_KEY_BYTES && publicKey.size == BOX_KEY_BYTES) { "X25519 keys must be 32 bytes" }
        val out = ByteArray(BOX_KEY_BYTES)
        if (!X25519.calculateAgreement(secret, 0, publicKey, 0, out, 0)) throw ChatSodiumException("low-order public key")
        return out
    }

    // ── BLAKE2b ────────────────────────────────────────────────────────────

    /** `crypto_generichash(outLen, input, key)`. */
    fun blake2b(outLen: Int, input: ByteArray, key: ByteArray? = null): ByteArray {
        require(outLen in 16..64) { "BLAKE2b output must be 16..64 bytes" }
        val d = Blake2bDigest(key?.takeIf { it.isNotEmpty() }, outLen, null, null)
        d.update(input, 0, input.size)
        val out = ByteArray(outLen)
        d.doFinal(out, 0)
        return out
    }

    // ── ChaCha20 / XChaCha20-Poly1305 ─────────────────────────────────────

    /** HChaCha20 (draft-irtf-cfrg-xchacha section 2.2): 32-byte key, 16-byte input → 32-byte subkey. */
    fun hchacha20(key: ByteArray, input: ByteArray): ByteArray {
        require(key.size == 32 && input.size == 16) { "hchacha20: a 32-byte key and a 16-byte input" }
        val x = IntArray(16)
        x[0] = 0x61707865; x[1] = 0x3320646e; x[2] = 0x79622d32; x[3] = 0x6b206574
        for (i in 0 until 8) x[4 + i] = le32(key, 4 * i)
        for (i in 0 until 4) x[12 + i] = le32(input, 4 * i)
        fun qr(a: Int, b: Int, c: Int, d: Int) {
            x[a] += x[b]; x[d] = Integer.rotateLeft(x[d] xor x[a], 16)
            x[c] += x[d]; x[b] = Integer.rotateLeft(x[b] xor x[c], 12)
            x[a] += x[b]; x[d] = Integer.rotateLeft(x[d] xor x[a], 8)
            x[c] += x[d]; x[b] = Integer.rotateLeft(x[b] xor x[c], 7)
        }
        repeat(10) {
            qr(0, 4, 8, 12); qr(1, 5, 9, 13); qr(2, 6, 10, 14); qr(3, 7, 11, 15)
            qr(0, 5, 10, 15); qr(1, 6, 11, 12); qr(2, 7, 8, 13); qr(3, 4, 9, 14)
        }
        val out = ByteArray(32)
        intArrayOf(0, 1, 2, 3, 12, 13, 14, 15).forEachIndexed { i, w -> putLe32(out, 4 * i, x[w]) }
        x.fill(0)
        return out
    }

    /** `crypto_aead_xchacha20poly1305_ietf_encrypt`: ciphertext || 16-byte tag. */
    fun xchacha20poly1305Encrypt(message: ByteArray, ad: ByteArray, nonce: ByteArray, key: ByteArray): ByteArray =
        xchacha(true, message, ad, nonce, key)

    /** `crypto_aead_xchacha20poly1305_ietf_decrypt`; [ChatSodiumException] when the tag does not verify. */
    fun xchacha20poly1305Decrypt(ciphertext: ByteArray, ad: ByteArray, nonce: ByteArray, key: ByteArray): ByteArray {
        if (ciphertext.size < MAC_BYTES) throw ChatSodiumException("ciphertext too short")
        return xchacha(false, ciphertext, ad, nonce, key)
    }

    private fun xchacha(encrypt: Boolean, input: ByteArray, ad: ByteArray, nonce: ByteArray, key: ByteArray): ByteArray {
        require(key.size == 32 && nonce.size == XCHACHA_NONCE_BYTES) { "xchacha20poly1305: a 32-byte key and a 24-byte nonce" }
        val subkey = hchacha20(key, nonce.copyOfRange(0, 16))
        val ietfNonce = ByteArray(12)
        System.arraycopy(nonce, 16, ietfNonce, 4, 8)
        try {
            val aead = ChaCha20Poly1305()
            aead.init(encrypt, AEADParameters(KeyParameter(subkey), MAC_BYTES * 8, ietfNonce, ad))
            val out = ByteArray(aead.getOutputSize(input.size))
            val n = aead.processBytes(input, 0, input.size, out, 0)
            aead.doFinal(out, n)
            return out
        } catch (e: org.bouncycastle.crypto.InvalidCipherTextException) {
            throw ChatSodiumException("decryption failed")
        } finally {
            subkey.fill(0)
        }
    }

    // ── Salsa: HSalsa20, secretbox, sealed boxes ──────────────────────────

    /** HSalsa20 (the core of `crypto_box_beforenm`): 32-byte key, 16-byte input → 32 bytes. */
    fun hsalsa20(key: ByteArray, input: ByteArray = ByteArray(16)): ByteArray {
        require(key.size == 32 && input.size == 16) { "hsalsa20: a 32-byte key and a 16-byte input" }
        val x = IntArray(16)
        x[0] = 0x61707865; x[5] = 0x3320646e; x[10] = 0x79622d32; x[15] = 0x6b206574
        for (i in 0 until 4) {
            x[1 + i] = le32(key, 4 * i)
            x[11 + i] = le32(key, 16 + 4 * i)
            x[6 + i] = le32(input, 4 * i)
        }
        fun qr(a: Int, b: Int, c: Int, d: Int) {
            x[b] = x[b] xor Integer.rotateLeft(x[a] + x[d], 7)
            x[c] = x[c] xor Integer.rotateLeft(x[b] + x[a], 9)
            x[d] = x[d] xor Integer.rotateLeft(x[c] + x[b], 13)
            x[a] = x[a] xor Integer.rotateLeft(x[d] + x[c], 18)
        }
        repeat(10) {
            qr(0, 4, 8, 12); qr(5, 9, 13, 1); qr(10, 14, 2, 6); qr(15, 3, 7, 11)
            qr(0, 1, 2, 3); qr(5, 6, 7, 4); qr(10, 11, 8, 9); qr(15, 12, 13, 14)
        }
        val out = ByteArray(32)
        intArrayOf(0, 5, 10, 15, 6, 7, 8, 9).forEachIndexed { i, w -> putLe32(out, 4 * i, x[w]) }
        x.fill(0)
        return out
    }

    /** `crypto_secretbox_easy`: 16-byte Poly1305 tag || XSalsa20 ciphertext. */
    fun secretboxEasy(message: ByteArray, nonce: ByteArray, key: ByteArray): ByteArray {
        require(key.size == 32 && nonce.size == 24) { "secretbox: a 32-byte key and a 24-byte nonce" }
        val stream = XSalsa20Engine()
        stream.init(true, ParametersWithIV(KeyParameter(key), nonce))
        val polyKey = ByteArray(32)
        stream.processBytes(ByteArray(32), 0, 32, polyKey, 0)
        val ct = ByteArray(message.size)
        stream.processBytes(message, 0, message.size, ct, 0)
        val tag = poly1305(polyKey, ct)
        polyKey.fill(0)
        return tag + ct
    }

    /** `crypto_secretbox_open_easy`; [ChatSodiumException] when the tag does not verify. */
    fun secretboxOpenEasy(boxed: ByteArray, nonce: ByteArray, key: ByteArray): ByteArray {
        require(key.size == 32 && nonce.size == 24) { "secretbox: a 32-byte key and a 24-byte nonce" }
        if (boxed.size < MAC_BYTES) throw ChatSodiumException("box too short")
        val stream = XSalsa20Engine()
        stream.init(false, ParametersWithIV(KeyParameter(key), nonce))
        val polyKey = ByteArray(32)
        stream.processBytes(ByteArray(32), 0, 32, polyKey, 0)
        val ct = boxed.copyOfRange(MAC_BYTES, boxed.size)
        val tag = poly1305(polyKey, ct)
        polyKey.fill(0)
        if (!MessageDigest.isEqual(tag, boxed.copyOfRange(0, MAC_BYTES))) throw ChatSodiumException("box does not open")
        val out = ByteArray(ct.size)
        stream.processBytes(ct, 0, ct.size, out, 0)
        return out
    }

    private fun poly1305(key: ByteArray, message: ByteArray): ByteArray {
        val mac = Poly1305()
        mac.init(KeyParameter(key))
        mac.update(message, 0, message.size)
        val out = ByteArray(MAC_BYTES)
        mac.doFinal(out, 0)
        return out
    }

    /** `crypto_box_beforenm`: HSalsa20(X25519(secret, public), 0^16). */
    fun boxBeforeNm(publicKey: ByteArray, secret: ByteArray): ByteArray {
        val shared = x25519(secret, publicKey)
        try {
            return hsalsa20(shared)
        } finally {
            shared.fill(0)
        }
    }

    /** `crypto_box_easy(m, n, pk, sk)`: XSalsa20-Poly1305 under [boxBeforeNm] (the escrow envelope's key slots). */
    fun boxEasy(message: ByteArray, nonce: ByteArray, recipientPublic: ByteArray, senderSecret: ByteArray): ByteArray {
        require(nonce.size == XCHACHA_NONCE_BYTES) { "box nonce must be 24 bytes" }
        val k = boxBeforeNm(recipientPublic, senderSecret)
        try {
            return secretboxEasy(message, nonce, k)
        } finally {
            k.fill(0)
        }
    }

    /** `crypto_box_open_easy`; [ChatSodiumException] for any box this pair does not open (or a low-order key). */
    fun boxOpenEasy(boxed: ByteArray, nonce: ByteArray, senderPublic: ByteArray, recipientSecret: ByteArray): ByteArray {
        require(nonce.size == XCHACHA_NONCE_BYTES) { "box nonce must be 24 bytes" }
        val k = boxBeforeNm(senderPublic, recipientSecret)
        try {
            return secretboxOpenEasy(boxed, nonce, k)
        } finally {
            k.fill(0)
        }
    }

    /**
     * `crypto_box_seal` to [recipientPublic]: epk || crypto_box_easy(m, BLAKE2b-24(epk || pk), pk, esk).
     * The ephemeral key is always fresh randomness.
     */
    fun boxSeal(message: ByteArray, recipientPublic: ByteArray): ByteArray = boxSealWith(message, recipientPublic, randomBytes(32))

    /** Test seam (golden vectors): [boxSeal] with a pinned ephemeral secret. */
    internal fun boxSealWith(message: ByteArray, recipientPublic: ByteArray, ephemeralSecret: ByteArray): ByteArray {
        require(recipientPublic.size == BOX_KEY_BYTES && ephemeralSecret.size == BOX_KEY_BYTES) { "box keys must be 32 bytes" }
        val epk = x25519Base(ephemeralSecret)
        val nonce = blake2b(24, epk + recipientPublic)
        val k = boxBeforeNm(recipientPublic, ephemeralSecret)
        try {
            return epk + secretboxEasy(message, nonce, k)
        } finally {
            k.fill(0)
        }
    }

    /** `crypto_box_seal_open`; [ChatSodiumException] for any box this pair does not open. */
    fun boxSealOpen(sealed: ByteArray, recipientPublic: ByteArray, recipientSecret: ByteArray): ByteArray {
        if (sealed.size < SEAL_BYTES) throw ChatSodiumException("sealed box too short")
        val epk = sealed.copyOfRange(0, BOX_KEY_BYTES)
        val nonce = blake2b(24, epk + recipientPublic)
        val k = try {
            boxBeforeNm(epk, recipientSecret)
        } catch (_: ChatSodiumException) {
            throw ChatSodiumException("sealed box does not open")
        }
        try {
            return secretboxOpenEasy(sealed.copyOfRange(BOX_KEY_BYTES, sealed.size), nonce, k)
        } finally {
            k.fill(0)
        }
    }

    // ── helpers ────────────────────────────────────────────────────────────

    private val rng: SecureRandom by lazy { SecureRandom() }

    fun randomBytes(n: Int): ByteArray = ByteArray(n).also { rng.nextBytes(it) }

    private fun le32(b: ByteArray, i: Int): Int =
        (b[i].toInt() and 0xff) or ((b[i + 1].toInt() and 0xff) shl 8) or ((b[i + 2].toInt() and 0xff) shl 16) or ((b[i + 3].toInt() and 0xff) shl 24)

    private fun putLe32(out: ByteArray, i: Int, v: Int) {
        out[i] = v.toByte(); out[i + 1] = (v ushr 8).toByte(); out[i + 2] = (v ushr 16).toByte(); out[i + 3] = (v ushr 24).toByte()
    }

    private fun toLittleEndian32(v: BigInteger): ByteArray {
        val be = v.toByteArray()
        val out = ByteArray(32)
        for (i in be.indices) {
            val pos = be.size - 1 - i
            if (pos < 32) out[pos] = be[i]
        }
        return out
    }
}
