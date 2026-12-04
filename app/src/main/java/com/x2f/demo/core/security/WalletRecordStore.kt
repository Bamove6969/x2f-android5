package com.x2f.demo.core.security

import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json

/*
 * The payout addresses typed on this device (web apps/web/src/screens/walletRecord.ts, review 17 Nov 2026
 * M4 and re-verify N1): the address typed for each wallet added here, keyed by the id the API gave it, and
 * every address typed here with no id yet (an add staged for review). The quote checks the API's wallet
 * list against them before it offers or picks a wallet:
 *  - a listed wallet whose id was recorded here with another address is a swap;
 *  - a listed wallet, under any id, whose address ends in the same last 6 characters as an address typed
 *    here but differs from it in full is a swap too (the API chooses ids, so a look-alike ground to the
 *    same ending could otherwise come back under a new id).
 * Still trusted, as on the web: a wallet added on another device or before this check, and any address
 * whose ending differs from every address typed here (the screen shows a different ending).
 *
 * Kept in the Android Keystore vault (KeystoreVault, AES-256-GCM: CLAUDE.md, never plaintext on disk) and
 * never sent to the API. Recording an address also pins it as the person's own payout
 * ([PayoutPinStore.pinTypedPayout], web pinTypedPayout).
 *
 * Fails closed (PR #37 re-review). Records that cannot be read are never "no records":
 *  - a vault read that throws (the Keystore unavailable now) makes [WalletRecords.check] throw: the quote's
 *    wallet load fails and Trade stays off until a later read works ("Try again in a moment");
 *  - an entry that can never be read again makes it throw [WalletRecordsUnreadable]: one the Keystore can
 *    no longer decrypt (corrupt, or sealed with a key that no longer exists: [KeystoreVault.getSecretOrThrow]
 *    returns null while the entry exists), or one that does not decode. Trade stays off with its own
 *    message until the person confirms "Reset this device's wallet records" ([WalletRecords.resetUnreadable]).
 *    After that reset the listed wallets are trusted as wallets added on another device are; only the
 *    addresses typed in this process (memory) are still checked. The web has no such state: its records
 *    are in localStorage and fall back to memory when it throws.
 *  - recording reads first and writes nothing when that read fails (the earlier records are never
 *    overwritten by "nothing + the new one"), and a failed write is thrown to the caller.
 *
 * Off Main: every vault read, decrypt and synchronous write runs on [WalletRecordStore]'s io dispatcher,
 * and a check reads the vault once for the whole wallet list ([RecordCheck]).
 *
 * Never logged: a decode failure would name addresses in its message, so it is replaced by a
 * [WalletRecordsUnreadable] that carries neither the message nor the cause.
 */

/** The vault the records live in (a fake in tests; [asWalletRecordVault] in production). */
interface WalletRecordVault {
    /** The entry under [key], or null when there is none. Throws when an entry exists but cannot be read. */
    fun read(key: String): String?

    /** Stores [value] under [key]; throws when it was not written. */
    fun write(key: String, value: String)

    /** Removes the entry under [key]; throws when it was not removed. */
    fun remove(key: String)
}

/**
 * The device's wallet records exist but can never be read again (undecryptable, or not decodable). Carries
 * no cause and a fixed message: nothing of the entry (addresses) is ever in it.
 */
class WalletRecordsUnreadable(message: String) : IllegalStateException(message)

fun KeystoreVault.asWalletRecordVault(): WalletRecordVault {
    val vault = this
    return object : WalletRecordVault {
        override fun read(key: String): String? =
            vault.getSecretOrThrow(key) ?: if (vault.contains(key)) throw WalletRecordsUnreadable("wallet records undecryptable") else null
        override fun write(key: String, value: String) = vault.putSecret(key, value, sync = true)
        override fun remove(key: String) = vault.remove(key, sync = true)
        override fun toString(): String = "KeystoreWalletRecordVault"
    }
}

/** One read of the records, for a whole wallet list (walletRecord.ts `matchesRecord`). */
fun interface RecordCheck {
    /** False when this wallet's listed [address] is a swap of an address typed on this device. */
    fun matchesRecord(id: String, address: String): Boolean
}

/** What the quote asks of the device's records. */
interface WalletRecords {
    /**
     * Reads the records once, off Main. Throws [WalletRecordsUnreadable] when they can never be read again,
     * and any other exception when they cannot be read now: the caller must not trust a wallet then.
     */
    suspend fun check(): RecordCheck

    /**
     * Forgets this device's records, only when they are unreadable ([WalletRecordsUnreadable]), after the
     * person confirmed it. False (nothing changed) when they can be read, or cannot be read only for now.
     */
    suspend fun resetUnreadable(): Boolean
}

/** What adding a wallet asks of the records (walletRecord.ts `recordTypedAddress`, and the staged add). */
interface TypedAddressRecords {
    /** Records [address] typed here for wallet [id] and pins it; throws when the record could not be kept. */
    suspend fun recordTypedAddress(id: String, address: String)

    /** Records [address] typed here for an add with no wallet id yet (staged) and pins it; throws as above. */
    suspend fun recordStagedAddress(address: String)
}

/** Every record as read once: the address typed here for each id, and every address typed here. */
private class RecordSnapshot(private val ids: Map<String, String>, private val addresses: Set<String>) : RecordCheck {
    override fun matchesRecord(id: String, address: String): Boolean {
        val typed = ids[id]
        if (typed != null && typed != address) return false
        val end = address.takeLast(WalletRecordStore.ENDING)
        return addresses.none { it != address && it.takeLast(WalletRecordStore.ENDING) == end }
    }

    override fun toString(): String = "RecordSnapshot"
}

class WalletRecordStore(
    private val vault: WalletRecordVault,
    private val pins: PayoutPinStore? = null,
    private val io: CoroutineDispatcher = Dispatchers.IO,
) : WalletRecords, TypedAddressRecords {

    @Serializable
    private data class Records(val ids: Map<String, String> = emptyMap(), val staged: List<String> = emptyList())

    private val lock = Any()
    private val memoryIds = LinkedHashMap<String, String>()
    private val memoryStaged = LinkedHashSet<String>()

    /**
     * The vault's records; none only when there is no entry. Throws the vault's exception when it cannot be
     * read now, and [WalletRecordsUnreadable] when the entry can never be read (the decode error, which
     * names addresses, is dropped).
     */
    private fun stored(): Records {
        val raw = vault.read(KEY) ?: return Records()
        return try {
            JSON.decodeFromString(Records.serializer(), raw)
        } catch (_: Exception) {
            throw WalletRecordsUnreadable("wallet records do not decode")
        }
    }

    private fun save(r: Records) = vault.write(KEY, JSON.encodeToString(Records.serializer(), r))

    /**
     * Records that [address] (trimmed, as sent) was typed on this device for the wallet [id], and pins it.
     * Throws when the records could not be read (nothing is written then) or the write failed; the pin
     * and this process's memory of it are kept either way. The read and the write run on [io].
     */
    override suspend fun recordTypedAddress(id: String, address: String) {
        try {
            withContext(io) {
                synchronized(lock) {
                    memoryIds[id] = address
                    val r = stored()
                    save(r.copy(ids = r.ids + (id to address)))
                }
            }
        } finally {
            pins?.pinTypedPayout(address)
        }
    }

    /** Records [address] typed here for an add staged for review (no id yet), and pins it. Throws as [recordTypedAddress]. */
    override suspend fun recordStagedAddress(address: String) {
        try {
            withContext(io) {
                synchronized(lock) {
                    memoryStaged += address
                    val r = stored()
                    if (address !in r.staged) save(r.copy(staged = r.staged + address))
                }
            }
        } finally {
            pins?.pinTypedPayout(address)
        }
    }

    override suspend fun check(): RecordCheck = withContext(io) {
        synchronized(lock) {
            val r = stored()
            RecordSnapshot(
                // What this process typed wins over the vault (web typedAddressOf reads memory first): an
                // address typed here while the vault could not be read is never overridden by its old entry.
                ids = r.ids + memoryIds,
                addresses = memoryIds.values.toSet() + memoryStaged + r.ids.values + r.staged,
            )
        }
    }

    override suspend fun resetUnreadable(): Boolean = withContext(io) {
        synchronized(lock) {
            try {
                stored()
                false
            } catch (_: WalletRecordsUnreadable) {
                // One write: the unreadable entry is replaced by what this process typed (still known, and
                // checked from now on), or removed when it typed nothing.
                if (memoryIds.isNotEmpty() || memoryStaged.isNotEmpty()) save(Records(LinkedHashMap(memoryIds), memoryStaged.toList()))
                else vault.remove(KEY)
                true
            }
        }
    }

    override fun toString(): String = "WalletRecordStore"

    companion object {
        const val KEY = "wallet_typed/v1"

        /** How many trailing characters the look-alike check compares (the ending the screens show). */
        const val ENDING = 6

        private val JSON = Json { ignoreUnknownKeys = true }
    }
}
