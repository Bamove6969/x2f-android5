package com.x2f.demo.core.crypto

import com.x2f.demo.core.security.requireJsonTextDepth
import kotlinx.serialization.SerializationException
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.intOrNull
import org.bouncycastle.crypto.InvalidCipherTextException
import org.bouncycastle.crypto.digests.SHA256Digest
import org.bouncycastle.crypto.engines.AESEngine
import org.bouncycastle.crypto.generators.HKDFBytesGenerator
import org.bouncycastle.crypto.modes.GCMBlockCipher
import org.bouncycastle.crypto.params.AEADParameters
import org.bouncycastle.crypto.params.HKDFParameters
import org.bouncycastle.crypto.params.KeyParameter
import java.util.Base64

/*
 * Escrow-key sync, the crypto (web apps/web/src/escrow/keySync.ts, Plan 3 Task 42; API escrowSync/routes.ts).
 * Owner 26 Nov 2026: each trade's escrow keys are kept on X2F end to end encrypted, readable only by the account
 * holder and the members they assign. The API stores ciphertext only and holds no key that opens it.
 *
 * - Reader key: an X25519 box pair ([ReaderKey]). Its secret leaves the device only inside unlock envelopes:
 *   `prf` = AES-256-GCM under HKDF-SHA256 of a passkey or security key's WebAuthn PRF output (a fresh 32-byte salt
 *   per envelope; the credential id is its `ref`), or `pgp` = an OpenPGP message of the secret (64 hex) to the
 *   person's own PGP key, which they decrypt in their own tool and paste back ([openPgpPaste]). Never an
 *   authenticator code or a recovery code: neither makes a key.
 * - Trade copy: a payload under a fresh 32-byte content key (AES-256-GCM, iv || ct || tag, the trade code and
 *   version bound in as additional data), the content key `crypto_box_seal`ed to each reader ([sealTrade]).
 *
 * Byte-for-byte with the web: Bouncy Castle's lightweight API (as [ChatSodium], no JCA provider: the same on every
 * Android API level and in JVM tests), checked against vectors made with the web's own libsodium, WebCrypto and
 * openpgp (app/src/test/resources/keysync-vectors.json, KeySyncCryptoTest).
 *
 * The reader secret, the PRF output's AES key and every content key live in memory only and are zeroed once used;
 * nothing here persists or logs them, and every failure is a [KeySyncException] carrying only its code.
 */

/** `locked` | `bad-copy` | `bad-unlock` | `no-prf` | `api` (web KeySyncError). Carries nothing else. */
class KeySyncException(val code: String, cause: Throwable? = null) : Exception(code, cause) {
    companion object {
        const val LOCKED = "locked"
        const val BAD_COPY = "bad-copy"
        const val BAD_UNLOCK = "bad-unlock"
        const val NO_PRF = "no-prf"
        const val API = "api"
    }
}

/** A reader's X25519 box keys: [boxPublic] is 64 lower-case hex. [wipe] zeroes the secret once it is used. */
class ReaderKey(val boxPublic: String, val boxSecret: ByteArray) {
    fun wipe() = boxSecret.fill(0)
    override fun toString(): String = "ReaderKey($boxPublic)"
}

/** One stored way to unlock the reader secret (`PUT /v1/escrow-keys/reader` `unlocks[]`). */
data class UnlockEnvelope(
    /** `prf` | `pgp`. */
    val method: String,
    /** The credential id (base64url, `prf`) or the PGP key's fingerprint (`pgp`). */
    val ref: String,
    /** base64url, `prf` only. */
    val salt: String? = null,
    /** base64url. */
    val envelope: String,
) {
    companion object {
        const val PRF = "prf"
        const val PGP = "pgp"
    }
}

/** A reader the holder seals to (`GET /v1/escrow-keys/readers`). [publicKey] is 64 lower-case hex. */
data class SyncReader(val id: String, val publicKey: String)

/** One trade's sealed copy: the ciphertext and each reader's wrap of its content key (all base64url). */
data class TradeCopy(val ciphertext: String, val wraps: List<Wrap>) {
    data class Wrap(val readerId: String, val wrapped: String)
}

/** A trade copy's payload as the web seals it: `{ v: 1, code, record, password }` (store.ts `encode`). */
class TradeCopyPayload(val code: String, val record: JsonObject, val password: String?) {
    override fun toString(): String = "TradeCopyPayload($code)"
}

object KeySyncCrypto {
    const val SYNC_VERSION_TAG = "x2f-escrow-sync/v1"
    const val CONTENT_KEY_BYTES = 32
    private const val IV_BYTES = 12
    private const val TAG_BYTES = 16
    private val HEX64 = Regex("^[0-9a-f]{64}$")

    /** JS `/\b([0-9a-f]{64})\b/i` with JS's ASCII word boundary (ICU's `\b` is Unicode on Android). */
    private val PASTED_HEX = Regex("(?<![A-Za-z0-9_])([0-9a-fA-F]{64})(?![A-Za-z0-9_])")

    // ── bytes ────────────────────────────────────────────────────────────

    /** base64url without padding (web `toB64`). */
    fun toB64(b: ByteArray): String = Base64.getUrlEncoder().withoutPadding().encodeToString(b)

    /** base64url, padded or not (web `fromB64`); [IllegalArgumentException] for anything else. */
    fun fromB64(s: String): ByteArray = Base64.getUrlDecoder().decode(s)

    private fun hex(b: ByteArray): String = b.joinToString("") { "%02x".format(it.toInt() and 0xff) }

    private fun unhex(s: String): ByteArray = ByteArray(s.length / 2) { i -> s.substring(i * 2, i * 2 + 2).toInt(16).toByte() }

    private fun utf8(s: String): ByteArray = s.toByteArray(Charsets.UTF_8)

    private fun gcm(encrypt: Boolean, key: ByteArray, iv: ByteArray, aad: ByteArray, input: ByteArray): ByteArray {
        val c = GCMBlockCipher.newInstance(AESEngine.newInstance())
        c.init(encrypt, AEADParameters(KeyParameter(key), TAG_BYTES * 8, iv, aad))
        val out = ByteArray(c.getOutputSize(input.size))
        val n = c.processBytes(input, 0, input.size, out, 0)
        val total = n + c.doFinal(out, n)
        return if (total == out.size) out else out.copyOf(total)
    }

    /** iv(12) || AES-256-GCM(plain, aad) || tag(16) (web `gcmSeal`). */
    internal fun gcmSeal(key: ByteArray, plain: ByteArray, aad: ByteArray, iv: ByteArray = ChatSodium.randomBytes(IV_BYTES)): ByteArray =
        iv + gcm(true, key, iv, aad, plain)

    /** Web `gcmOpen`: [KeySyncException] `bad-copy` for a short box or one that does not open. */
    internal fun gcmOpen(key: ByteArray, box: ByteArray, aad: ByteArray): ByteArray {
        if (box.size < IV_BYTES + TAG_BYTES) throw KeySyncException(KeySyncException.BAD_COPY)
        return try {
            gcm(false, key, box.copyOfRange(0, IV_BYTES), aad, box.copyOfRange(IV_BYTES, box.size))
        } catch (_: InvalidCipherTextException) {
            throw KeySyncException(KeySyncException.BAD_COPY)
        } catch (_: IllegalArgumentException) {
            throw KeySyncException(KeySyncException.BAD_COPY)
        }
    }

    // ── reader key and its unlocks ───────────────────────────────────────

    /** A fresh reader key (`crypto_box_keypair`). Its secret stays in memory and in unlock envelopes only. */
    fun newReaderKey(): ReaderKey {
        val secret = ChatSodium.randomBytes(ChatSodium.BOX_KEY_BYTES)
        return ReaderKey(hex(ChatSodium.x25519Base(secret)), secret)
    }

    private fun prfAad(ref: String): ByteArray = utf8("$SYNC_VERSION_TAG\u0000reader-unlock\u0000prf\u0000$ref")

    /** The AES key a PRF output makes: HKDF-SHA256, empty salt, info `x2f-escrow-sync/v1\0reader-unlock`. */
    internal fun prfKey(prfOutput: ByteArray): ByteArray {
        if (prfOutput.size < 32) throw KeySyncException(KeySyncException.NO_PRF)
        val gen = HKDFBytesGenerator(SHA256Digest())
        gen.init(HKDFParameters(prfOutput, ByteArray(0), utf8("$SYNC_VERSION_TAG\u0000reader-unlock")))
        return ByteArray(32).also { gen.generateBytes(it, 0, it.size) }
    }

    /** Wraps the reader secret under a passkey or security key's PRF output ([salt] was its PRF input). */
    fun prfEnvelope(reader: ReaderKey, credentialId: String, salt: ByteArray, prfOutput: ByteArray): UnlockEnvelope {
        val key = prfKey(prfOutput)
        try {
            val env = gcmSeal(key, reader.boxSecret.copyOf(), prfAad(credentialId))
            return UnlockEnvelope(UnlockEnvelope.PRF, credentialId, toB64(salt), toB64(env))
        } finally {
            key.fill(0)
        }
    }

    /** Opens a `prf` envelope with the PRF output of the same credential and salt; checked against [boxPublic]. */
    fun openPrfEnvelope(u: UnlockEnvelope, boxPublic: String, prfOutput: ByteArray): ReaderKey {
        if (u.method != UnlockEnvelope.PRF) throw KeySyncException(KeySyncException.BAD_UNLOCK)
        val secret = try {
            val key = prfKey(prfOutput)
            try {
                gcmOpen(key, fromB64(u.envelope), prfAad(u.ref))
            } finally {
                key.fill(0)
            }
        } catch (e: KeySyncException) {
            // Web: any failure to open (a PRF output too short included) is `bad-unlock`.
            throw KeySyncException(KeySyncException.BAD_UNLOCK)
        } catch (_: IllegalArgumentException) {
            throw KeySyncException(KeySyncException.BAD_UNLOCK)
        }
        return checkedPair(boxPublic, secret)
    }

    /** The armored message a `pgp` envelope holds, for the person to decrypt in their own tool. */
    fun pgpEnvelopeText(u: UnlockEnvelope): String {
        if (u.method != UnlockEnvelope.PGP) throw KeySyncException(KeySyncException.BAD_UNLOCK)
        return try {
            String(fromB64(u.envelope), Charsets.UTF_8)
        } catch (_: IllegalArgumentException) {
            throw KeySyncException(KeySyncException.BAD_UNLOCK)
        }
    }

    /** The plaintext a `pgp` envelope holds (web `pgpEnvelope`'s message text). */
    fun pgpEnvelopePlaintext(reader: ReaderKey): String = "$SYNC_VERSION_TAG reader key: ${hex(reader.boxSecret)}\n"

    /** The reader key from what the person pasted after decrypting the `pgp` envelope (the 64 hex in it). */
    fun openPgpPaste(pasted: String, boxPublic: String): ReaderKey {
        val m = PASTED_HEX.find(pasted.trim()) ?: throw KeySyncException(KeySyncException.BAD_UNLOCK)
        return checkedPair(boxPublic, unhex(m.groupValues[1].lowercase()))
    }

    /** The pair, only when [secret] derives [boxPublic] (a sealed probe opens); else `bad-unlock`, secret zeroed. */
    private fun checkedPair(boxPublic: String, secret: ByteArray): ReaderKey {
        val ok = HEX64.matches(boxPublic) && secret.size == ChatSodium.BOX_KEY_BYTES && try {
            val pub = unhex(boxPublic)
            val probe = ChatSodium.randomBytes(16)
            ChatSodium.boxSealOpen(ChatSodium.boxSeal(probe, pub), pub, secret).contentEquals(probe)
        } catch (_: ChatSodium.ChatSodiumException) {
            false
        } catch (_: IllegalArgumentException) {
            false
        }
        if (!ok) {
            secret.fill(0)
            throw KeySyncException(KeySyncException.BAD_UNLOCK)
        }
        return ReaderKey(boxPublic, secret)
    }

    // ── trade copies ─────────────────────────────────────────────────────

    private fun tradeAad(code: String, version: Long): ByteArray = utf8("$SYNC_VERSION_TAG\u0000trade\u0000$code\u0000$version")

    /**
     * Encrypts one trade's payload under a fresh content key, sealed to every reader (web `sealTrade`'s envelope).
     * `locked` with no readers; a reader key that is not 64 lower-case hex (or one libsodium refuses) is an
     * [IllegalArgumentException]: nothing is sealed to a mixed-up key.
     */
    fun sealTrade(code: String, version: Long, payload: ByteArray, readers: List<SyncReader>): TradeCopy {
        if (readers.isEmpty()) throw KeySyncException(KeySyncException.LOCKED)
        for (r in readers) require(HEX64.matches(r.publicKey)) { "invalid reader key" }
        val contentKey = ChatSodium.randomBytes(CONTENT_KEY_BYTES)
        try {
            val ciphertext = gcmSeal(contentKey, payload, tradeAad(code, version))
            val wraps = readers.map { r ->
                val wrapped = try {
                    ChatSodium.boxSeal(contentKey, unhex(r.publicKey))
                } catch (_: ChatSodium.ChatSodiumException) {
                    throw IllegalArgumentException("invalid reader key")
                }
                TradeCopy.Wrap(r.id, toB64(wrapped))
            }
            return TradeCopy(toB64(ciphertext), wraps)
        } finally {
            contentKey.fill(0)
        }
    }

    /** Opens a trade copy's payload with the reader's own wrap; `bad-copy` for another code or version, or any tamper. */
    fun openTrade(code: String, version: Long, ciphertext: String, wrapped: String, reader: ReaderKey): ByteArray {
        val contentKey = try {
            ChatSodium.boxSealOpen(fromB64(wrapped), unhex(reader.boxPublic), reader.boxSecret)
        } catch (_: ChatSodium.ChatSodiumException) {
            throw KeySyncException(KeySyncException.BAD_COPY)
        } catch (_: IllegalArgumentException) {
            throw KeySyncException(KeySyncException.BAD_COPY)
        }
        try {
            if (contentKey.size != CONTENT_KEY_BYTES) throw KeySyncException(KeySyncException.BAD_COPY)
            val box = try {
                fromB64(ciphertext)
            } catch (_: IllegalArgumentException) {
                throw KeySyncException(KeySyncException.BAD_COPY)
            }
            return gcmOpen(contentKey, box, tradeAad(code, version))
        } finally {
            contentKey.fill(0)
        }
    }

    /**
     * The web payload's own checks (keySync.ts `openTrade`): `v` 1, its code and its record's code are [code], the
     * record's `v` is 1, and the password is null or 64 lower-case hex. Anything else is `bad-copy`.
     */
    fun webPayload(code: String, plain: ByteArray): TradeCopyPayload {
        val bad = { KeySyncException(KeySyncException.BAD_COPY) }
        val p = try {
            val text = String(plain, Charsets.UTF_8)
            requireJsonTextDepth(text)
            Json.parseToJsonElement(text) as? JsonObject
        } catch (_: SerializationException) {
            null
        } catch (_: IllegalArgumentException) {
            null
        } ?: throw bad()
        fun JsonElement?.isOne() = (this as? JsonPrimitive)?.let { !it.isString && it.intOrNull == 1 && it.content == "1" } == true
        fun JsonElement?.isText(s: String) = (this as? JsonPrimitive)?.let { it.isString && it.content == s } == true
        val record = p["record"] as? JsonObject ?: throw bad()
        if (!p["v"].isOne() || !p["code"].isText(code) || !record["v"].isOne() || !record["code"].isText(code)) throw bad()
        val password = when (val pw = p["password"]) {
            JsonNull -> null
            is JsonPrimitive -> if (pw.isString && HEX64.matches(pw.content)) pw.content else throw bad()
            else -> throw bad()
        }
        return TradeCopyPayload(code, record, password)
    }
}
