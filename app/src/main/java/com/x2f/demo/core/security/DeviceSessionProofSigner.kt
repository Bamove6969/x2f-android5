package com.x2f.demo.core.security

import android.content.Context
import android.content.pm.PackageManager
import android.os.Build
import android.security.keystore.KeyGenParameterSpec
import android.security.keystore.KeyProperties
import java.security.GeneralSecurityException
import java.security.KeyFactory
import java.security.KeyPair
import java.security.KeyPairGenerator
import java.security.KeyStore
import java.security.ProviderException
import java.security.PublicKey
import java.security.Signature
import java.security.spec.ECGenParameterSpec
import java.security.spec.X509EncodedKeySpec
import java.util.Base64

/*
 * S-085 device-bound sessions, Android side. Server truth: apps/api/src/auth/deviceBound.ts
 * (`proofMessage`, `sessionKeyOf`, `POST /v1/account/session/proof[/challenge]`); web twin:
 * apps/web/src/session/deviceKey.ts. Vectors: docs/android-crypto-vectors.json `sessionProof`.
 *
 * - One ECDSA P-256 key per install, generated inside the Android Keystore (StrongBox when the device
 *   has it, TEE otherwise), never exportable. Only its public key leaves the device: SPKI DER,
 *   base64url, in the `X2F-Session-Key` header of the login that opens the session.
 * - When the API answers 401 `session-proof-required` (X2fStreamState.LoggedOut.needsSessionProof),
 *   the session is alive but its short-lived `__Host-x2f_bound` cookie is missing or stale: ask for a
 *   challenge, sign `x2f-session-proof-v2\n<origin>\n<session>\n<challenge>` (UTF-8, SHA-256) and send
 *   the signature as base64url IEEE-P1363 r || s (64 bytes, 86 characters). Keystore signs DER, so it
 *   is converted here. The answer sets a fresh bound cookie (10 minutes); no re-login.
 *
 * The pure parts ([SessionProofCodec]) and the signer take no Android types, so JVM unit tests run
 * them with a software P-256 key through [DeviceKeyProvider].
 */

/** Supplies the device's P-256 key pair; the private key may be a non-exportable Keystore handle. */
interface DeviceKeyProvider {
    /** The key pair, generated on first use. */
    fun keyPair(): KeyPair

    /** Forgets the key (logout / wipe). The next [keyPair] makes a new one, so the next login binds it. */
    fun delete()
}

/** Pure, JVM-testable parts: the signed message, DER <-> IEEE-P1363 and SPKI handling. */
object SessionProofCodec {
    const val SESSION_KEY_HEADER = "X2F-Session-Key"
    const val BOUND_COOKIE = "__Host-x2f_bound"
    const val CONTEXT = "x2f-session-proof-v2"
    const val SIGNATURE_ALGORITHM = "SHA256withECDSA"
    const val P1363_LENGTH = 64
    private const val SCALAR = 32

    /** The fixed SPKI DER prefix of an uncompressed P-256 key (id-ecPublicKey, prime256v1, BIT STRING 0x04…). */
    val P256_SPKI_PREFIX: ByteArray = hex("3059301306072a8648ce3d020106082a8648ce3d030107034200")
    const val P256_SPKI_LENGTH = 91

    /** The server's `CHALLENGE` (56 bytes of nonce, expiry and HMAC, base64url). */
    private val CHALLENGE = Regex("^[A-Za-z0-9_-]{75}$")
    /** The web client's `SESSION_ID` check: only a session id rides into the message. */
    private val SESSION_ID = Regex("^[0-9a-f]{8}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{12}$")
    /** The server's `SIG`: 64 bytes, base64url, no padding. */
    private val SIGNATURE = Regex("^[A-Za-z0-9_-]{86}$")
    private val ORIGIN = Regex("^https?://[^/\\s?#]+$")

    fun isChallenge(value: String): Boolean = CHALLENGE.matches(value)
    fun isSessionId(value: String): Boolean = SESSION_ID.matches(value)

    /** The exact string the server verifies (`proofMessage(origin, session, challenge)`). */
    fun messageText(origin: String, session: String, challenge: String): String {
        require(ORIGIN.matches(origin)) { "origin must be scheme://host[:port]" }
        require(isSessionId(session)) { "session id has the wrong shape" }
        require(isChallenge(challenge)) { "challenge has the wrong shape" }
        return "$CONTEXT\n$origin\n$session\n$challenge"
    }

    /** UTF-8 of [messageText]: the bytes signed. */
    fun message(origin: String, session: String, challenge: String): ByteArray =
        messageText(origin, session, challenge).toByteArray(Charsets.UTF_8)

    /**
     * The SPKI DER of a P-256 public key, exactly as the server's `sessionKeyOf` accepts it
     * (uncompressed point, named curve). Anything else is refused rather than sent.
     */
    fun spkiDer(publicKey: PublicKey): ByteArray {
        val der = publicKey.encoded ?: throw IllegalArgumentException("public key has no encoding")
        require(isP256Spki(der)) { "not an uncompressed P-256 SPKI key" }
        return der
    }

    fun isP256Spki(der: ByteArray): Boolean =
        der.size == P256_SPKI_LENGTH && der.copyOfRange(0, P256_SPKI_PREFIX.size).contentEquals(P256_SPKI_PREFIX)

    /** The `X2F-Session-Key` header value: base64url (no padding) SPKI DER. */
    fun sessionKeyHeader(publicKey: PublicKey): String = base64Url(spkiDer(publicKey))

    /**
     * A DER ECDSA-Sig-Value (SEQUENCE { INTEGER r, INTEGER s }) as strict IEEE-P1363 r || s, each
     * left-padded to 32 bytes. Refuses non-minimal, negative, oversize or trailing encodings.
     */
    fun derToP1363(der: ByteArray): ByteArray {
        var i = 0
        fun byte(): Int {
            if (i >= der.size) throw IllegalArgumentException("DER signature truncated")
            return der[i++].toInt() and 0xff
        }
        require(byte() == 0x30) { "DER signature must be a SEQUENCE" }
        val seqLen = byte()
        // P-256 signatures are at most 72 bytes: always the short length form.
        require(seqLen < 0x80) { "DER SEQUENCE length must be short form" }
        require(seqLen == der.size - 2) { "DER SEQUENCE length mismatch" }
        fun integer(): ByteArray {
            require(byte() == 0x02) { "DER component must be an INTEGER" }
            val len = byte()
            require(len in 1..SCALAR + 1) { "DER INTEGER length out of range" }
            require(i + len <= der.size) { "DER INTEGER truncated" }
            val v = der.copyOfRange(i, i + len)
            i += len
            require(v[0].toInt() and 0x80 == 0) { "DER INTEGER must be positive" }
            if (len > 1 && v[0].toInt() == 0) require(v[1].toInt() and 0x80 != 0) { "DER INTEGER not minimal" }
            val stripped = if (v[0].toInt() == 0 && len > 1) v.copyOfRange(1, len) else v
            require(stripped.size <= SCALAR) { "DER INTEGER larger than 32 bytes" }
            require(stripped.any { it.toInt() != 0 }) { "DER INTEGER is zero" }
            return ByteArray(SCALAR - stripped.size) + stripped
        }
        val r = integer()
        val s = integer()
        require(i == der.size) { "trailing bytes after DER signature" }
        return r + s
    }

    /** IEEE-P1363 r || s (64 bytes) as DER, for JCA verification. */
    fun p1363ToDer(p1363: ByteArray): ByteArray {
        require(p1363.size == P1363_LENGTH) { "IEEE-P1363 signature must be 64 bytes" }
        fun integer(half: ByteArray): ByteArray {
            var start = 0
            while (start < half.size - 1 && half[start].toInt() == 0) start++
            var v = half.copyOfRange(start, half.size)
            if (v[0].toInt() and 0x80 != 0) v = byteArrayOf(0) + v
            return byteArrayOf(0x02, v.size.toByte()) + v
        }
        val body = integer(p1363.copyOfRange(0, SCALAR)) + integer(p1363.copyOfRange(SCALAR, P1363_LENGTH))
        return byteArrayOf(0x30, body.size.toByte()) + body
    }

    /**
     * The server's verdict on a proof (deviceBound.ts: `SIG` shape, P-256 SPKI, ECDSA SHA-256 over
     * the UTF-8 message, IEEE-P1363 signature). No low-S rule, as on the server.
     */
    fun verify(boundKeySpki: ByteArray, message: ByteArray, signatureBase64Url: String): Boolean {
        if (!SIGNATURE.matches(signatureBase64Url) || !isP256Spki(boundKeySpki)) return false
        return try {
            val p1363 = base64UrlDecode(signatureBase64Url)
            if (p1363.size != P1363_LENGTH) return false
            val key = KeyFactory.getInstance("EC").generatePublic(X509EncodedKeySpec(boundKeySpki))
            Signature.getInstance(SIGNATURE_ALGORITHM).run {
                initVerify(key)
                update(message)
                verify(p1363ToDer(p1363))
            }
        } catch (_: GeneralSecurityException) {
            false
        } catch (_: IllegalArgumentException) {
            false
        }
    }

    fun base64Url(bytes: ByteArray): String = Base64.getUrlEncoder().withoutPadding().encodeToString(bytes)

    fun base64UrlDecode(text: String): ByteArray {
        require(!text.contains('=')) { "base64url must be unpadded" }
        return Base64.getUrlDecoder().decode(text)
    }

    private fun hex(s: String): ByteArray = ByteArray(s.length / 2) { s.substring(it * 2, it * 2 + 2).toInt(16).toByte() }
}

/**
 * Signs session proofs with the device key. Thread-safe as long as the [DeviceKeyProvider] is.
 */
class DeviceSessionProofSigner(private val keys: DeviceKeyProvider) {

    /** The `X2F-Session-Key` value to send with a login so the new session is bound to this device. */
    fun sessionKeyHeader(): String = SessionProofCodec.sessionKeyHeader(keys.keyPair().public)

    /** SPKI DER of the device key (registration). */
    fun publicKeySpki(): ByteArray = SessionProofCodec.spkiDer(keys.keyPair().public)

    /**
     * The `signature` field for `POST /v1/account/session/proof`: base64url IEEE-P1363 (86 chars) over
     * [SessionProofCodec.message]. [origin] must be the exact `Origin` the request carries.
     */
    fun sign(origin: String, session: String, challenge: String): String {
        val message = SessionProofCodec.message(origin, session, challenge)
        val der = Signature.getInstance(SessionProofCodec.SIGNATURE_ALGORITHM).run {
            initSign(keys.keyPair().private)
            update(message)
            sign()
        }
        return SessionProofCodec.base64Url(SessionProofCodec.derToP1363(der))
    }

    /** Drops the device key; sessions bound to it can no longer be renewed. */
    fun forgetKey() = keys.delete()
}

/**
 * Runs [generate] with StrongBox first when [strongBoxSupported], and again without it when StrongBox
 * refuses (StrongBoxUnavailableException is a [ProviderException]; some devices throw others).
 */
fun <T> withStrongBoxFallback(strongBoxSupported: Boolean, generate: (strongBox: Boolean) -> T): T {
    if (strongBoxSupported) {
        try {
            return generate(true)
        } catch (_: ProviderException) {
        } catch (_: GeneralSecurityException) {
        }
    }
    return generate(false)
}

/**
 * The device key in the Android Keystore: EC P-256, PURPOSE_SIGN, SHA-256, non-exportable by
 * construction, StrongBox-backed when available (API 28+), no user authentication (renewal runs in
 * the background every few minutes).
 */
class AndroidKeystoreDeviceKeyProvider(
    private val alias: String = DEFAULT_ALIAS,
    private val strongBoxSupported: Boolean = Build.VERSION.SDK_INT >= Build.VERSION_CODES.P,
) : DeviceKeyProvider {

    /**
     * Asks for StrongBox only when the device declares [PackageManager.FEATURE_STRONGBOX_KEYSTORE]
     * (API 28+); generation still falls back to the TEE if StrongBox refuses.
     */
    constructor(context: Context, alias: String = DEFAULT_ALIAS) : this(alias, hasStrongBox(context))

    @Synchronized
    override fun keyPair(): KeyPair {
        val ks = KeyStore.getInstance(ANDROID_KEYSTORE).apply { load(null) }
        val entry = ks.getEntry(alias, null) as? KeyStore.PrivateKeyEntry
        if (entry != null && entry.certificate.publicKey.algorithm == "EC") {
            return KeyPair(entry.certificate.publicKey, entry.privateKey)
        }
        if (ks.containsAlias(alias)) ks.deleteEntry(alias)
        return withStrongBoxFallback(strongBoxSupported) { strongBox -> generate(strongBox) }
    }

    private fun generate(strongBox: Boolean): KeyPair {
        val builder = KeyGenParameterSpec.Builder(alias, KeyProperties.PURPOSE_SIGN)
            .setAlgorithmParameterSpec(ECGenParameterSpec("secp256r1"))
            .setDigests(KeyProperties.DIGEST_SHA256)
            .setUserAuthenticationRequired(false)
        if (strongBox && Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) builder.setIsStrongBoxBacked(true)
        val generator = KeyPairGenerator.getInstance(KeyProperties.KEY_ALGORITHM_EC, ANDROID_KEYSTORE)
        generator.initialize(builder.build())
        return generator.generateKeyPair()
    }

    @Synchronized
    override fun delete() {
        val ks = KeyStore.getInstance(ANDROID_KEYSTORE).apply { load(null) }
        if (ks.containsAlias(alias)) ks.deleteEntry(alias)
    }

    companion object {
        const val DEFAULT_ALIAS = "x2f_device_session_p256"
        private const val ANDROID_KEYSTORE = "AndroidKeyStore"

        fun hasStrongBox(context: Context): Boolean =
            Build.VERSION.SDK_INT >= Build.VERSION_CODES.P &&
                context.packageManager.hasSystemFeature(PackageManager.FEATURE_STRONGBOX_KEYSTORE)
    }
}
