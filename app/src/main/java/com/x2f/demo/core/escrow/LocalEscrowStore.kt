package com.x2f.demo.core.escrow

import com.x2f.demo.core.security.KeystoreVault
import com.x2f.demo.core.security.normalizeTradeCode
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json

/*
 * This device's escrow record per trade: the subset of web apps/web/src/escrow/store.ts `EscrowRecord`
 * that the live trade room reads (LiveTradeEscrowSource, core/state/DeviceLiveTradeEscrowSource.kt).
 *
 * Kept in [KeystoreVault] (Android Keystore AES-256-GCM), one entry per normalised trade code, never in
 * plaintext. The format is device-local: docs/android-crypto-vectors.json `notVectorised` says a native
 * client need not match the web's IndexedDB stores, so only the field meanings follow the web.
 *
 * What maps to the web record:
 *  - [LocalEscrowRecord.role]            `role`
 *  - [LocalEscrowRecord.escrowAddress]   the address the party's `make_multisig` derived (`this.address`)
 *  - [LocalEscrowRecord.ownAddress]      `ownAddress` (buyer payout / seller refund, as signed in trade.terms)
 *  - [LocalEscrowRecord.deviceFiatCents] the fiat total this device accepted (payModel.ts device total)
 *  - [LocalEscrowRecord.paidSeen]        `paidSeen`
 *  - [LocalEscrowRecord.rulingWinner]    `rulingWinner` (first verified winner; never switched, runtime.ts loadRuling)
 *
 * NOT here yet, so nothing on Android can sign a settlement: the trade identity, the party state, the
 * attestation and both sides' signed trade.terms (deal, addresses, lien/fee figures). Android has no
 * trade-start flow (identity registration, attestation verification, prepare/make multisig over the
 * relay), so nothing writes a record today except [put], kept for that flow. Every read of a missing
 * record is null, which the room treats as "this device holds no escrow" (fail closed).
 */

/** The narrow vault seam the store needs (a fake in unit tests). Values are encrypted at rest. */
interface LocalEscrowVault {
    /** The value under [key]; null when missing or permanently undecryptable; throws on a transient failure. */
    fun read(key: String): String?

    fun write(key: String, value: String)
}

/** [KeystoreVault] as a [LocalEscrowVault] (reads via `getSecretOrThrow`: a transient failure is never "missing"). */
fun KeystoreVault.asLocalEscrowVault(): LocalEscrowVault {
    val vault = this
    return object : LocalEscrowVault {
        override fun read(key: String): String? = vault.getSecretOrThrow(key)
        override fun write(key: String, value: String) = vault.putSecret(key, value)
        override fun toString(): String = "KeystoreLocalEscrowVault"
    }
}

/** One trade's record. [toString] never shows an address. */
@Serializable
data class LocalEscrowRecord(
    val v: Int = LocalEscrowStore.RECORD_VERSION,
    /** Normalised trade code (`XXXX-XXXX-XXXX-XXXX`). */
    val code: String,
    /** `buyer` | `seller`. */
    val role: String,
    val escrowAddress: String,
    val ownAddress: String,
    /** Minor units as a decimal string; null when this device has not fixed a total. */
    val deviceFiatCents: String? = null,
    val paidSeen: Boolean = false,
    /** `buyer` | `seller`; null until a verified ruling was recorded. */
    val rulingWinner: String? = null,
) {
    override fun toString(): String =
        "LocalEscrowRecord(code=$code, role=$role, paidSeen=$paidSeen, rulingWinner=$rulingWinner)"
}

/** Store refusals. */
class LocalEscrowException(val code: String) : Exception(code) {
    companion object {
        /** The vault could not be read or written. */
        const val UNAVAILABLE = "unavailable"
        /** No record for the trade. */
        const val NO_RECORD = "no-local-escrow"
        /** A record that is not well formed (bad role, code, empty address, bad cents). */
        const val BAD_RECORD = "bad-record"
        /** A different verified winner than the one recorded first (web runtime.ts loadRuling). */
        const val WINNER_FLIP = "ruling-winner-flip"
        /** "I've paid" with a total other than the one this device fixed. */
        const val AMOUNT_DIFFERS = "amount-differs"
        /** "I've paid" recorded on a seller's record. */
        const val NOT_BUYER = "not-buyer"
    }
}

/**
 * @param ioDispatcher where vault reads and writes run (Keystore crypto and SharedPreferences).
 */
class LocalEscrowStore(
    private val vault: LocalEscrowVault,
    private val ioDispatcher: CoroutineDispatcher = Dispatchers.IO,
) {
    private val lock = Mutex()

    /** The record of [tradeCode], or null when this device holds none (or it is malformed). Throws UNAVAILABLE. */
    suspend fun read(tradeCode: String): LocalEscrowRecord? {
        val code = normalizeTradeCode(tradeCode) ?: return null
        return withContext(ioDispatcher) { readLocked(code) }
    }

    /** Writes [record] (for the trade-start flow). Throws BAD_RECORD or UNAVAILABLE. */
    suspend fun put(record: LocalEscrowRecord) {
        val code = normalizeTradeCode(record.code)
        if (code == null || code != record.code || !wellFormed(record)) throw LocalEscrowException(LocalEscrowException.BAD_RECORD)
        lock.withLock { withContext(ioDispatcher) { writeLocked(record) } }
    }

    /**
     * Web `escrow.markPaid` (`paidSeen = true`): the buyer's own "I've paid" only (a seller learns of paid
     * from the buyer's signed trade.paid, never from its own tap), and only with the total this device
     * fixed, when it fixed one. Idempotent. Throws NO_RECORD, NOT_BUYER, AMOUNT_DIFFERS or UNAVAILABLE.
     */
    suspend fun recordPaid(tradeCode: String, fiatCents: String) = update(tradeCode) { r ->
        if (r.role != ROLE_BUYER) throw LocalEscrowException(LocalEscrowException.NOT_BUYER)
        if (r.deviceFiatCents != null && r.deviceFiatCents != fiatCents) throw LocalEscrowException(LocalEscrowException.AMOUNT_DIFFERS)
        if (r.paidSeen) null else r.copy(paidSeen = true)
    }

    /**
     * Web runtime.ts loadRuling: records the first verified winner; the same winner again is a no-op, a
     * different one is refused (WINNER_FLIP) and nothing is written. Throws NO_RECORD, BAD_RECORD or UNAVAILABLE.
     */
    suspend fun recordRulingWinner(tradeCode: String, winner: String) = update(tradeCode) { r ->
        if (winner != ROLE_BUYER && winner != ROLE_SELLER) throw LocalEscrowException(LocalEscrowException.BAD_RECORD)
        when (r.rulingWinner) {
            null -> r.copy(rulingWinner = winner)
            winner -> null
            else -> throw LocalEscrowException(LocalEscrowException.WINNER_FLIP)
        }
    }

    override fun toString(): String = "LocalEscrowStore"

    /** Read, change ([change] returns null for "nothing to write") and write under one lock. */
    private suspend fun update(tradeCode: String, change: (LocalEscrowRecord) -> LocalEscrowRecord?) {
        val code = normalizeTradeCode(tradeCode) ?: throw LocalEscrowException(LocalEscrowException.NO_RECORD)
        lock.withLock {
            withContext(ioDispatcher) {
                val r = readLocked(code) ?: throw LocalEscrowException(LocalEscrowException.NO_RECORD)
                change(r)?.let { writeLocked(it) }
            }
        }
    }

    private fun readLocked(code: String): LocalEscrowRecord? {
        val raw = vaultCall { vault.read(keyOf(code)) } ?: return null
        val r = runCatching { JSON.decodeFromString(LocalEscrowRecord.serializer(), raw) }.getOrNull() ?: return null
        // The record counts only for exactly the trade asked about (a record copied under another key is none).
        if (r.v != RECORD_VERSION || r.code != code || !wellFormed(r)) return null
        return r
    }

    private fun writeLocked(record: LocalEscrowRecord) {
        vaultCall { vault.write(keyOf(record.code), JSON.encodeToString(LocalEscrowRecord.serializer(), record)) }
    }

    private inline fun <T> vaultCall(block: () -> T): T = try {
        block()
    } catch (e: CancellationException) {
        throw e
    } catch (e: LocalEscrowException) {
        throw e
    } catch (_: Exception) {
        throw LocalEscrowException(LocalEscrowException.UNAVAILABLE)
    }

    companion object {
        const val RECORD_VERSION = 1
        const val KEY_PREFIX = "escrow_record/v1/"
        private const val ROLE_BUYER = "buyer"
        private const val ROLE_SELLER = "seller"
        /** Web payoutPins.ts / ui/addressEnd MAX_ADDRESS_LENGTH. */
        private const val MAX_ADDRESS = 256
        private val CENTS = Regex("^(0|[1-9][0-9]{0,17})$")
        private val JSON = Json { ignoreUnknownKeys = false }

        fun keyOf(normalizedCode: String): String = KEY_PREFIX + normalizedCode

        private fun address(a: String) = a.isNotEmpty() && a.length <= MAX_ADDRESS && a.trim() == a

        private fun wellFormed(r: LocalEscrowRecord): Boolean =
            (r.role == ROLE_BUYER || r.role == ROLE_SELLER) &&
                address(r.escrowAddress) && address(r.ownAddress) &&
                (r.deviceFiatCents == null || CENTS.matches(r.deviceFiatCents)) &&
                (r.rulingWinner == null || r.rulingWinner == ROLE_BUYER || r.rulingWinner == ROLE_SELLER)
    }
}
