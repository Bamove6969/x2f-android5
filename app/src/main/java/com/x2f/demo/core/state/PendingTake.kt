package com.x2f.demo.core.state

import com.x2f.demo.core.security.KeystoreVault
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.longOrNull
import kotlinx.serialization.json.put
import java.security.SecureRandom

/*
 * apps/web/src/screens/quote/pendingTake.ts, 1:1: the single-use marker that tells a quote the person is
 * back from a trip away (log in / sign up, or Add a wallet) after tapping Trade there. It never takes the
 * offer by itself (lead 2026-10-27: the rate the person confirms must be the one they see, and they may be
 * back up to 30 minutes later): a matching marker re-shows the quote at the price now, picks the one usable
 * wallet when there is exactly one, and says to check the total and tap Trade.
 *
 * The web keeps the marker in the tab's sessionStorage and the nonce in the quote's URL (`resume=<nonce>`).
 * Android keeps the marker in the Keystore vault (encrypted, so it survives process death as the tab's
 * storage survives a reload) and the nonce in the quote's saved draft (the URL's place: the back stack's
 * saved state). The nonce only counts when the vault holds a marker this device created on this quote, for
 * the same offer and the same amount as typed, with the same nonce, within [PENDING_TAKE_MS]; the marker is
 * cleared when it is read, whether or not it matches, so it counts at most once. Anything else is a plain
 * quote with the amount filled in. The marker holds no address, no token and no wallet.
 *
 * The amount is matched as typed (text and unit), not as XMR: a fiat amount is re-quoted at the price of
 * the moment, as on any quote.
 */

/** pendingTake.ts PENDING_TAKE_KEY (the vault key). */
const val PENDING_TAKE_KEY = "x2f.pendingTake"

/** pendingTake.ts PENDING_TAKE_MS: 30 minutes. */
const val PENDING_TAKE_MS: Long = 30 * 60_000L

/** The take the person was sent away from: the offer and the amount as typed. */
data class PendingTake(val offerId: String, val unit: String, val text: String)

/** Where the marker is kept (a fake in tests; [asPendingTakeVault] in production). */
interface PendingTakeVault {
    /** The marker, or null when there is none (or it can never be decrypted). Throws when it cannot be read now. */
    fun read(key: String): String?

    /** Stores the marker; throws when it was not written. */
    fun write(key: String, value: String)

    /** Removes the marker; throws when it was not removed. */
    fun remove(key: String)
}

fun KeystoreVault.asPendingTakeVault(): PendingTakeVault {
    val vault = this
    return object : PendingTakeVault {
        override fun read(key: String): String? = vault.getSecretOrThrow(key)
        override fun write(key: String, value: String) = vault.putSecret(key, value, sync = true)
        override fun remove(key: String) = vault.remove(key, sync = true)
        override fun toString(): String = "KeystorePendingTakeVault"
    }
}

/** pendingTake.ts `rememberTake` / `claimTake`. */
interface PendingTakes {
    /** Records a pending take and returns its nonce for the quote's draft; null when it cannot be stored. */
    suspend fun remember(p: PendingTake, now: Long): String?

    /** True only for a live marker matching [p] and [resumeNonce]. Always clears the marker first. */
    suspend fun claim(p: PendingTake, resumeNonce: String, now: Long): Boolean
}

/** No storage: no marker is ever recorded or claimed (the quote comes back filled in, waiting for a tap). */
object NoPendingTakes : PendingTakes {
    override suspend fun remember(p: PendingTake, now: Long): String? = null
    override suspend fun claim(p: PendingTake, resumeNonce: String, now: Long): Boolean = false
}

/** 16 random bytes as 32 lowercase hex characters (pendingTake.ts `nonce`). */
fun pendingTakeNonce(random: SecureRandom): String {
    val b = ByteArray(16)
    random.nextBytes(b)
    return b.joinToString("") { "%02x".format(it.toInt() and 0xff) }
}

/** The stored marker (pendingTake.ts `Stored`). */
fun pendingTakeJson(p: PendingTake, nonce: String, expiresAt: Long): String = buildJsonObject {
    put("offerId", p.offerId)
    put("unit", p.unit)
    put("text", p.text)
    put("nonce", nonce)
    put("expiresAt", expiresAt)
}.toString()

/**
 * The match `claimTake` checks on a marker read back: a 32-character nonce equal to [resumeNonce], the same
 * offer, unit and text, and a numeric expiry still in the future. Anything malformed is no match.
 */
fun pendingTakeMatches(raw: String, p: PendingTake, resumeNonce: String, now: Long): Boolean {
    val v = try {
        Json.parseToJsonElement(raw) as? JsonObject
    } catch (_: Exception) {
        null
    } ?: return false
    fun str(k: String): String? = (v[k] as? JsonPrimitive)?.takeIf { it.isString }?.content
    val nonce = str("nonce")
    val expiresAt = (v["expiresAt"] as? JsonPrimitive)?.takeIf { !it.isString }?.longOrNull
    return nonce != null &&
        nonce.length == 32 &&
        nonce == resumeNonce &&
        str("offerId") == p.offerId &&
        str("unit") == p.unit &&
        str("text") == p.text &&
        expiresAt != null &&
        now < expiresAt
}

/** The vault-backed marker, every read and write off the main thread. */
class VaultPendingTakes(
    private val vault: PendingTakeVault,
    private val io: CoroutineDispatcher = Dispatchers.IO,
    private val random: SecureRandom = SecureRandom(),
) : PendingTakes {
    override suspend fun remember(p: PendingTake, now: Long): String? = withContext(io) {
        val n = pendingTakeNonce(random)
        try {
            vault.write(PENDING_TAKE_KEY, pendingTakeJson(p, n, now + PENDING_TAKE_MS))
            n
        } catch (_: Exception) {
            null
        }
    }

    override suspend fun claim(p: PendingTake, resumeNonce: String, now: Long): Boolean = withContext(io) {
        // Cleared whether or not it matches, so it counts once. A marker that cannot be read now is still
        // removed (the web's read and remove fail together; here a failed read never leaves it behind).
        val raw = try {
            vault.read(PENDING_TAKE_KEY)
        } catch (_: Exception) {
            runCatching { vault.remove(PENDING_TAKE_KEY) }
            return@withContext false
        }
        try {
            vault.remove(PENDING_TAKE_KEY)
        } catch (_: Exception) {
            return@withContext false
        }
        raw != null && pendingTakeMatches(raw, p, resumeNonce, now)
    }

    override fun toString(): String = "VaultPendingTakes"
}
