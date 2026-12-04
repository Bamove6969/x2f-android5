package com.x2f.demo.core.escrow

import com.x2f.demo.core.security.requireJsonTextDepth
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
 * attestation and both sides' signed trade.terms (deal, addresses, lien/fee figures). The trade-start
 * flow (core/state/LiveTradeStartViewModel.kt) writes only the [ConfirmedTradeRecord] below; the escrow
 * record itself is written ([putIfAbsent]) only once a party has derived an escrow address (EscrowParty, written
 * through EscrowAddressCheck.commit after the check against the attested terms; not wired yet). Every read of a missing record is null, which the room treats as "this device holds no escrow"
 * (fail closed).
 *
 * The confirmed trade ([putConfirmed] / [readConfirmed]) is web runtime.ts `ConfirmedTrade` (stored by
 * apps/web/src/screens/quote/confirmed.ts `storeConfirmed` and copied into the escrow record's `role`,
 * `ownAddress`, `deal` and lien/fee figures when the runtime first runs): what the user SAW and TAPPED on
 * the quote, at the rate that locked. It is the only source of what this device will sign in
 * trade.terms; the API's trade view and the attestation are only checked against it. It lives under its
 * own key prefix, so it never reads as an escrow record (it has no escrow address), and once written for
 * a trade it is never replaced by different figures (a second write must be identical).
 */

/** The narrow vault seam the store needs (a fake in unit tests). Values are encrypted at rest. */
interface LocalEscrowVault {
    /** The value under [key]; null when missing or permanently undecryptable; throws on a transient failure. */
    fun read(key: String): String?

    /** Whether an entry exists under [key], decryptable or not. */
    fun contains(key: String): Boolean

    fun write(key: String, value: String)

    /** Removes [key]; true only once that is durable. The default removes nothing (false). */
    fun erase(key: String): Boolean = false
}

/** [KeystoreVault] as a [LocalEscrowVault] (reads via `getSecretOrThrow`: a transient failure is never "missing"). */
fun KeystoreVault.asLocalEscrowVault(): LocalEscrowVault {
    val vault = this
    return object : LocalEscrowVault {
        override fun read(key: String): String? = vault.getSecretOrThrow(key)
        override fun contains(key: String): Boolean = vault.contains(key)
        override fun write(key: String, value: String) = vault.putSecret(key, value)
        override fun erase(key: String): Boolean {
            vault.remove(key, sync = true)
            return true
        }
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

/**
 * The deal both sides sign in trade.terms, fixed at take (web escrow/policy.ts `Deal`). Figures are
 * positive decimal strings: atomic units, minor units of [currency], minor units per XMR.
 */
@Serializable
data class ConfirmedDealRecord(
    /** `seller` | `buyer`: who posted the offer. */
    val poster: String,
    val takeAmountAtomic: String,
    val currency: String,
    val centsPerXmr: String,
    val maxFiatCents: String,
)

/**
 * Web runtime.ts `ConfirmedTrade`, as this device confirmed it at take. Lien and owed-fee figures are
 * each side's own only (absent: none; present: positive). [toString] never shows the address.
 */
@Serializable
data class ConfirmedTradeRecord(
    val v: Int = LocalEscrowStore.CONFIRMED_VERSION,
    /** Normalised trade code. */
    val code: String,
    /** `buyer` | `seller`: this device's side (the taker of a sell ad buys). */
    val role: String,
    /** The buyer's payout or the seller's refund address: the full address of the wallet picked on the quote. */
    val ownAddress: String,
    val deal: ConfirmedDealRecord,
    val lienRecoveryAtomic: String? = null,
    val sellerLienRecoveryAtomic: String? = null,
    val buyerFeeOwedAtomic: String? = null,
    val sellerFeeOwedAtomic: String? = null,
) {
    override fun toString(): String = "ConfirmedTradeRecord(code=$code, role=$role, deal=$deal)"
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
        /** A confirmed trade is already stored for the code with other figures: never replaced. */
        const val CONFIRMED_DIFFERS = "confirmed-differs"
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
     * Writes [record] only when its trade has no record yet, read and write under the store's lock (so two
     * writers never both see "none"): returns null when [record] was written, else the record already
     * stored, unchanged (EscrowAddressCheck.commit judges it). An entry that exists but cannot be read back
     * (undecryptable, unparseable, another version or code, malformed) is BAD_RECORD and is never
     * overwritten: it may hold the escrow address and paid / ruling marks this device committed to.
     * Throws BAD_RECORD or UNAVAILABLE.
     */
    suspend fun putIfAbsent(record: LocalEscrowRecord): LocalEscrowRecord? {
        val code = normalizeTradeCode(record.code)
        if (code == null || code != record.code || !wellFormed(record)) throw LocalEscrowException(LocalEscrowException.BAD_RECORD)
        return lock.withLock {
            withContext(ioDispatcher) {
                readStrictLocked(code) ?: run {
                    writeLocked(record)
                    null
                }
            }
        }
    }

    /**
     * Stores what the user confirmed for [record]'s trade (web confirmed.ts `storeConfirmed`, before the
     * room opens). Write-once: the same record again is a no-op; a different one for the same trade is
     * refused (CONFIRMED_DIFFERS) and nothing is written. An entry that exists but cannot be read back is
     * BAD_RECORD, never overwritten (write-once holds for figures this device can no longer compare).
     * Throws BAD_RECORD, CONFIRMED_DIFFERS or UNAVAILABLE.
     */
    suspend fun putConfirmed(record: ConfirmedTradeRecord) {
        val code = normalizeTradeCode(record.code)
        if (code == null || code != record.code || !validConfirmed(record)) throw LocalEscrowException(LocalEscrowException.BAD_RECORD)
        lock.withLock {
            withContext(ioDispatcher) {
                val existing = readConfirmedStrictLocked(code)
                if (existing == record) return@withContext
                if (existing != null) throw LocalEscrowException(LocalEscrowException.CONFIRMED_DIFFERS)
                vaultCall { vault.write(confirmedKeyOf(code), JSON.encodeToString(ConfirmedTradeRecord.serializer(), record)) }
            }
        }
    }

    /**
     * Forgets [tradeCode] on this device (web store.delete, once the after-close keep rules are met): the confirmed
     * trade and the escrow record. True only when both are gone (a vault that cannot remove keeps them). The confirmed
     * trade goes last: a forget cut short keeps it, so the trade still opens and its keep rule forgets again (erasing
     * an escrow record already gone is harmless). Erased first, a failure after it would strand the rest for good.
     */
    suspend fun forget(tradeCode: String): Boolean {
        val code = normalizeTradeCode(tradeCode) ?: return false
        return lock.withLock {
            withContext(ioDispatcher) { vaultCall { vault.erase(keyOf(code)) && vault.erase(confirmedKeyOf(code)) } }
        }
    }

    /** The confirmed trade for [tradeCode], or null when none (or malformed, or stored under another code). Throws UNAVAILABLE. */
    suspend fun readConfirmed(tradeCode: String): ConfirmedTradeRecord? {
        val code = normalizeTradeCode(tradeCode) ?: return null
        return withContext(ioDispatcher) { readConfirmedLocked(code) }
    }

    /**
     * Web `escrow.markPaid` (`paidSeen = true`): the buyer's own "I've paid" only (a seller learns of paid
     * from the buyer's signed trade.paid, never from its own tap), and only with the total this device
     * fixed, when it fixed one. Idempotent. Throws NO_RECORD, BAD_RECORD, NOT_BUYER, AMOUNT_DIFFERS or UNAVAILABLE.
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

    /**
     * Read, change ([change] returns null for "nothing to write") and write under one lock. A missing record
     * is NO_RECORD; one that exists but cannot be read back is BAD_RECORD (neither is ever written).
     */
    private suspend fun update(tradeCode: String, change: (LocalEscrowRecord) -> LocalEscrowRecord?) {
        val code = normalizeTradeCode(tradeCode) ?: throw LocalEscrowException(LocalEscrowException.NO_RECORD)
        lock.withLock {
            withContext(ioDispatcher) {
                val r = readStrictLocked(code) ?: throw LocalEscrowException(LocalEscrowException.NO_RECORD)
                change(r)?.let { writeLocked(it) }
            }
        }
    }

    /** For readers: a record that cannot be read back counts as none (the room fails closed on none). */
    private fun readLocked(code: String): LocalEscrowRecord? = try {
        readStrictLocked(code)
    } catch (e: LocalEscrowException) {
        if (e.code == LocalEscrowException.BAD_RECORD) null else throw e
    }

    /**
     * For writers (LiveChatRecordStore.load, SignalsStateStore.load): null only when no entry exists; an
     * entry that is present but undecryptable, unparseable, of another version or code, or malformed is
     * BAD_RECORD, so a writer never mistakes it for "none" and overwrites it.
     */
    private fun readStrictLocked(code: String): LocalEscrowRecord? {
        val key = keyOf(code)
        val raw = vaultCall { vault.read(key) } ?: return if (vaultCall { vault.contains(key) }) throw badRecord() else null
        val r = runCatching { requireJsonTextDepth(raw); JSON.decodeFromString(LocalEscrowRecord.serializer(), raw) }.getOrNull() ?: throw badRecord()
        // The record counts only for exactly the trade asked about (a record copied under another key is none).
        if (r.v != RECORD_VERSION || r.code != code || !wellFormed(r)) throw badRecord()
        return r
    }

    private fun readConfirmedLocked(code: String): ConfirmedTradeRecord? = try {
        readConfirmedStrictLocked(code)
    } catch (e: LocalEscrowException) {
        if (e.code == LocalEscrowException.BAD_RECORD) null else throw e
    }

    private fun readConfirmedStrictLocked(code: String): ConfirmedTradeRecord? {
        val key = confirmedKeyOf(code)
        val raw = vaultCall { vault.read(key) } ?: return if (vaultCall { vault.contains(key) }) throw badRecord() else null
        val r = runCatching { requireJsonTextDepth(raw); JSON.decodeFromString(ConfirmedTradeRecord.serializer(), raw) }.getOrNull() ?: throw badRecord()
        if (r.v != CONFIRMED_VERSION || r.code != code || !validConfirmed(r)) throw badRecord()
        return r
    }

    private fun badRecord() = LocalEscrowException(LocalEscrowException.BAD_RECORD)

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
        const val CONFIRMED_VERSION = 1
        const val CONFIRMED_KEY_PREFIX = "escrow_confirmed/v1/"
        private const val ROLE_BUYER = "buyer"
        private const val ROLE_SELLER = "seller"
        /** Web payoutPins.ts / ui/addressEnd MAX_ADDRESS_LENGTH. */
        private const val MAX_ADDRESS = 256
        private val CENTS = Regex("^(0|[1-9][0-9]{0,17})$")
        private val JSON = Json { ignoreUnknownKeys = false }

        fun keyOf(normalizedCode: String): String = KEY_PREFIX + normalizedCode

        fun confirmedKeyOf(normalizedCode: String): String = CONFIRMED_KEY_PREFIX + normalizedCode

        private val POSITIVE = Regex("^[1-9][0-9]{0,29}$")
        private val CURRENCY = Regex("^[A-Z]{3}$")

        /**
         * Web runtime.ts `validConfirmed`: a role and a poster, an own address, a currency, positive
         * figures, and each lien / owed-fee figure positive and only on its own side.
         */
        fun validConfirmed(r: ConfirmedTradeRecord): Boolean {
            val d = r.deal
            fun own(figure: String?, side: String) = figure == null || (r.role == side && POSITIVE.matches(figure))
            return (r.role == ROLE_BUYER || r.role == ROLE_SELLER) &&
                address(r.ownAddress) &&
                (d.poster == ROLE_BUYER || d.poster == ROLE_SELLER) &&
                CURRENCY.matches(d.currency) &&
                listOf(d.takeAmountAtomic, d.centsPerXmr, d.maxFiatCents).all { POSITIVE.matches(it) } &&
                own(r.lienRecoveryAtomic, ROLE_BUYER) &&
                own(r.sellerLienRecoveryAtomic, ROLE_SELLER) &&
                own(r.buyerFeeOwedAtomic, ROLE_BUYER) &&
                own(r.sellerFeeOwedAtomic, ROLE_SELLER)
        }

        private fun address(a: String) = a.isNotEmpty() && a.length <= MAX_ADDRESS && a.trim() == a

        private fun wellFormed(r: LocalEscrowRecord): Boolean =
            (r.role == ROLE_BUYER || r.role == ROLE_SELLER) &&
                address(r.escrowAddress) && address(r.ownAddress) &&
                (r.deviceFiatCents == null || CENTS.matches(r.deviceFiatCents)) &&
                (r.rulingWinner == null || r.rulingWinner == ROLE_BUYER || r.rulingWinner == ROLE_SELLER)
    }
}
