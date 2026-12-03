package com.x2f.demo.core.security

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json
import java.security.MessageDigest

/*
 * The buyer's own payout addresses, pinned on this device: a 1:1 port of web
 * apps/web/src/escrow/payoutPins.ts (Plan 6 Task 17).
 *
 * An address is pinned when the user confirms "Is this your wallet 4AdUnd…k3Fzq9Xs?" in a trade room
 * (LiveTradeViewModel.confirmPayout, the web's `confirm-payout`), or when the user adds a wallet on
 * this device ([pinTypedPayout], the web's walletRecord.ts). Pins are keyed by address, as on the web:
 * once confirmed, an address counts for every trade that pays it. Nothing that pays the buyer is
 * co-signed to an address that is not pinned here (CosignPolicy `payoutPinned`).
 *
 * The pin is local: the API can never pin or unpin anything, and nothing here is ever removed by it.
 * Losing the store only means the device asks again (fail closed). A new device starts with no pins.
 *
 * Stored through [KeystoreVault] (Android Keystore AES-256-GCM) in place of the web's IndexedDB
 * AES-256-GCM key. Unlike the web, the binding is NOT cryptographic: KeystoreVault encrypts every
 * entry under one key shared by the whole vault, with no per-entry additional data, so a ciphertext
 * moved to another vault key still decrypts. Where the web binds the address in as AES-GCM additional
 * data, here each record sits under a key derived from a hash of its address ([keyOf]) and carries the
 * address itself in the encrypted record; it counts only when that field is the address asked about.
 * That field check is the only thing that makes a record copied under another address's key no pin.
 */

/** The narrow vault seam the pin store needs (a fake in unit tests). Values are encrypted at rest. */
interface PayoutPinVault {
    /** The value under [key]; null when missing or permanently undecryptable; throws on a transient failure. */
    fun read(key: String): String?

    fun write(key: String, value: String)
}

/** [KeystoreVault] as a [PayoutPinVault] (reads via `getSecretOrThrow`: transient failures are never "missing"). */
fun KeystoreVault.asPayoutPinVault(): PayoutPinVault {
    val vault = this
    return object : PayoutPinVault {
        override fun read(key: String): String? = vault.getSecretOrThrow(key)
        override fun write(key: String, value: String) = vault.putSecret(key, value)
        override fun toString(): String = "KeystorePayoutPinVault"
    }
}

/** One pinned payout address (web `PayoutPin`). [toString] never shows the address. */
data class PayoutPin(
    val address: String,
    /** The wallet's name when it was pinned ('' when none was known). */
    val label: String,
    /** Device clock (ms) when this device first pinned the address. */
    val pinnedAt: Long,
) {
    override fun toString(): String = "PayoutPin(address=<redacted>, label=$label, pinnedAt=$pinnedAt)"
}

/**
 * A payout address this device holds pinned: only [PayoutPinStore.pinned] makes one (after reading the pin
 * back), so a policy that takes it ([com.x2f.demo.core.escrow.PolicyOwn.payout]) can never be handed an
 * API string as the buyer's pinned payout (review N2). [toString] never shows the address.
 */
class PinnedPayout internal constructor(val address: String) {
    override fun equals(other: Any?): Boolean = other is PinnedPayout && other.address == address

    override fun hashCode(): Int = address.hashCode()

    override fun toString(): String = "PinnedPayout(<redacted>)"
}

/** Web `PayoutPinsError`. */
class PayoutPinException(val code: String) : Exception(code) {
    companion object {
        /** Empty, too long, or not trimmed (web `pinnable`). */
        const val BAD_ADDRESS = "bad-address"
        /** The vault could not be read or written. */
        const val UNAVAILABLE = "unavailable"
    }
}

/**
 * @param ioDispatcher where vault reads and writes run (Keystore crypto and SharedPreferences).
 * @param now device clock in ms.
 */
class PayoutPinStore(
    private val vault: PayoutPinVault,
    private val ioDispatcher: CoroutineDispatcher = Dispatchers.IO,
    private val now: () -> Long = System::currentTimeMillis,
) {
    private val lock = Mutex()

    /**
     * Pins [address] (kept as given). A second pin of the same address keeps the first record (web `pin`).
     * Throws [PayoutPinException]: [PayoutPinException.BAD_ADDRESS], or [PayoutPinException.UNAVAILABLE]
     * when the vault fails (an existing entry is never overwritten after a transient read failure).
     */
    suspend fun pin(address: String, label: String = "") {
        if (!pinnable(address)) throw PayoutPinException(PayoutPinException.BAD_ADDRESS)
        lock.withLock {
            withContext(ioDispatcher) {
                val key = keyOf(address)
                if (vaultCall { vault.read(key) }?.let { decode(address, it) } != null) return@withContext
                val record = PinRecord(v = RECORD_VERSION, address = address, label = label.take(MAX_LABEL), pinnedAt = now())
                vaultCall { vault.write(key, JSON.encodeToString(PinRecord.serializer(), record)) }
            }
        }
    }

    /** True only for an address this device pinned. Never throws: any failure is false (fail closed). */
    suspend fun isPinned(address: String): Boolean {
        if (!pinnable(address)) return false
        return try {
            pinOf(address) != null
        } catch (e: CancellationException) {
            throw e
        } catch (_: Exception) {
            false
        }
    }

    /** The pin of [address], or null when it is not pinned. Throws [PayoutPinException.UNAVAILABLE] on a vault failure. */
    suspend fun pinOf(address: String): PayoutPin? {
        if (!pinnable(address)) return null
        return withContext(ioDispatcher) {
            vaultCall { vault.read(keyOf(address)) }?.let { decode(address, it) }
        }?.let { PayoutPin(it.address, it.label, it.pinnedAt) }
    }

    /** [address] as a [PinnedPayout] when this device holds it pinned, else null. Never throws (fail closed). */
    suspend fun pinned(address: String): PinnedPayout? = if (isPinned(address)) PinnedPayout(address) else null

    override fun toString(): String = "PayoutPinStore"

    @Serializable
    private data class PinRecord(val v: Int, val address: String, val label: String, val pinnedAt: Long) {
        override fun toString(): String = "PinRecord(address=<redacted>)"
    }

    /** A record is a pin only in this version and for exactly the address asked about (the web's AAD check). */
    private fun decode(address: String, raw: String): PinRecord? {
        val r = runCatching { requireJsonTextDepth(raw); JSON.decodeFromString(PinRecord.serializer(), raw) }.getOrNull() ?: return null
        if (r.v != RECORD_VERSION || r.address != address) return null
        return r
    }

    private inline fun <T> vaultCall(block: () -> T): T = try {
        block()
    } catch (e: CancellationException) {
        throw e
    } catch (_: Exception) {
        throw PayoutPinException(PayoutPinException.UNAVAILABLE)
    }

    companion object {
        /** Vault key prefix; the hex SHA-256 of the domain-separated address follows. */
        const val KEY_PREFIX = "payout_pin/v1/"
        /** The longest address pinned (web payoutPins.ts / ui/addressEnd MAX_ADDRESS_LENGTH). */
        const val MAX_ADDRESS = 256
        private const val MAX_LABEL = 200
        private const val RECORD_VERSION = 1
        private const val KEY_DOMAIN = "x2f-payout-pins/v1\u0000pins\u0000"
        private val JSON = Json

        /** The vault key of [address]: never the address itself, so the vault's key list names no address. */
        fun keyOf(address: String): String {
            val digest = MessageDigest.getInstance("SHA-256").digest((KEY_DOMAIN + address).toByteArray(Charsets.UTF_8))
            return KEY_PREFIX + digest.joinToString("") { "%02x".format(it) }
        }

        /** Web payoutPins.ts `pinnable`: non-empty, at most 256 characters, already trimmed. */
        fun pinnable(address: String): Boolean = address.isNotEmpty() && address.length <= MAX_ADDRESS && address.trim() == address

        /**
         * The address as the confirmation prompt shows it (web ui/addressEnd.ts `addressGlance`): the first 6
         * and last 8 characters of the trimmed address ("4AdUnd…k3Fzq9Xs"); 14 characters or fewer, whole.
         */
        fun glance(address: String): String {
            val a = address.trim()
            return if (a.length <= 14) a else "${a.take(6)}…${a.takeLast(8)}"
        }
    }
}

/**
 * Web payoutPins.ts `pinTypedPayout`: the pin for an address the user typed on this device when adding
 * a wallet. Best effort, never throws: a pin that fails to save only means the trade room asks the user
 * to confirm the wallet before it is paid there.
 */
suspend fun PayoutPinStore.pinTypedPayout(address: String, label: String = "") {
    try {
        pin(address.trim(), label)
    } catch (e: CancellationException) {
        throw e
    } catch (_: Exception) {
        // Not pinned: the trade room asks instead.
    }
}
