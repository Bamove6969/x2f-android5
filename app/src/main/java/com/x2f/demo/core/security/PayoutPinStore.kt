package com.x2f.demo.core.security

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json

/*
 * The buyer's own payout address, pinned on this device (port of web apps/web/src/escrow/payoutPins.ts,
 * Plan 6 Task 17). An address is pinned when the buyer confirms "Is this your wallet 4AdUnd…k3Fzq9Xs?"
 * in the trade room; nothing that pays the buyer is co-signed to an address that is not pinned here
 * (CosignPolicy `payoutPinned`). The API can never pin or unpin anything: losing the store only means
 * the device asks again (fail closed).
 *
 * Differences from the web store, on purpose:
 *  - Keyed per trade (one pin per trade code), where the web keys by address. A pin therefore never
 *    carries over to another trade: the buyer confirms once per trade, and a trade's pin can never be
 *    replaced by another address (`pin-mismatch`).
 *  - Stored through [KeystoreVault] (Android Keystore AES-256-GCM) instead of an IndexedDB AES-GCM key.
 *    KeystoreVault has no additional-data input, so the record itself carries the trade code and the
 *    address and is accepted only under its own trade's key with the address asked about (the web binds
 *    the address in as AES-GCM additional data for the same reason: a record copied elsewhere is no pin).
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

/** One pinned payout address. [toString] never shows the address. */
data class PayoutPin(
    val tradeCode: String,
    val address: String,
    /** Device clock (ms) when this device pinned the address. */
    val pinnedAt: Long,
) {
    override fun toString(): String = "PayoutPin(tradeCode=$tradeCode, address=<redacted>, pinnedAt=$pinnedAt)"
}

class PayoutPinException(val code: String) : Exception(code) {
    companion object {
        /** Empty, too long, or not trimmed (web payoutPins.ts `pinnable`). */
        const val BAD_ADDRESS = "bad-address"
        const val BAD_TRADE = "bad-trade"
        /** This trade already has a pin for another address: it is never replaced. */
        const val PIN_MISMATCH = "pin-mismatch"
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
     * Pins [address] for [tradeCode]. Pinning the address already pinned for the trade keeps the first
     * record (idempotent, as the web's `pin`). Throws [PayoutPinException]: [PayoutPinException.PIN_MISMATCH]
     * when the trade is pinned to another address, [PayoutPinException.UNAVAILABLE] when the vault fails
     * (an unreadable existing entry is never overwritten for a transient reason).
     */
    suspend fun pin(tradeCode: String, address: String) {
        if (!pinnable(address)) throw PayoutPinException(PayoutPinException.BAD_ADDRESS)
        val trade = normalizeTradeCode(tradeCode) ?: throw PayoutPinException(PayoutPinException.BAD_TRADE)
        lock.withLock {
            withContext(ioDispatcher) {
                val existing = vaultCall { vault.read(keyOf(trade)) }?.let { decode(trade, it) }
                if (existing != null) {
                    if (existing.address == address) return@withContext
                    throw PayoutPinException(PayoutPinException.PIN_MISMATCH)
                }
                val record = PinRecord(v = RECORD_VERSION, trade = trade, address = address, pinnedAt = now())
                vaultCall { vault.write(keyOf(trade), JSON.encodeToString(PinRecord.serializer(), record)) }
            }
        }
    }

    /** True only when [address] is the address this device pinned for [tradeCode]. Never throws: any failure is false. */
    suspend fun isPinned(tradeCode: String, address: String): Boolean {
        if (!pinnable(address)) return false
        return try {
            pinFor(tradeCode)?.address == address
        } catch (e: CancellationException) {
            throw e
        } catch (_: Exception) {
            false
        }
    }

    /** The pin for [tradeCode], or null when none is stored. Throws [PayoutPinException.UNAVAILABLE] on a vault failure. */
    suspend fun pinFor(tradeCode: String): PayoutPin? {
        val trade = normalizeTradeCode(tradeCode) ?: return null
        return withContext(ioDispatcher) {
            vaultCall { vault.read(keyOf(trade)) }?.let { decode(trade, it) }
        }?.let { PayoutPin(it.trade, it.address, it.pinnedAt) }
    }

    override fun toString(): String = "PayoutPinStore"

    @Serializable
    private data class PinRecord(val v: Int, val trade: String, val address: String, val pinnedAt: Long) {
        override fun toString(): String = "PinRecord(trade=$trade, address=<redacted>)"
    }

    /** A record is a pin only under its own trade's key, in this version, with a pinnable address. */
    private fun decode(trade: String, raw: String): PinRecord? {
        val r = runCatching { JSON.decodeFromString(PinRecord.serializer(), raw) }.getOrNull() ?: return null
        if (r.v != RECORD_VERSION || r.trade != trade || !pinnable(r.address)) return null
        return r
    }

    private inline fun <T> vaultCall(block: () -> T): T = try {
        block()
    } catch (e: CancellationException) {
        throw e
    } catch (e: PayoutPinException) {
        throw e
    } catch (_: Exception) {
        throw PayoutPinException(PayoutPinException.UNAVAILABLE)
    }

    companion object {
        /** Vault key prefix; the normalized trade code follows. */
        const val KEY_PREFIX = "payout_pin/v1/"
        /** The longest address pinned (web payoutPins.ts / ui/addressEnd MAX_ADDRESS_LENGTH). */
        const val MAX_ADDRESS = 256
        private const val RECORD_VERSION = 1
        private val JSON = Json { ignoreUnknownKeys = false }

        fun keyOf(normalizedTradeCode: String): String = KEY_PREFIX + normalizedTradeCode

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
