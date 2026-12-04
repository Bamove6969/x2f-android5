package com.x2f.demo.core.security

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
 *  - a vault read that throws, or an entry that does not decode, makes every check throw, so the quote's
 *    wallet load fails (QuoteLoad.Failed) and Trade stays off;
 *  - an entry the Keystore can never decrypt again (corrupt, or sealed with a key that no longer exists:
 *    [KeystoreVault.getSecretOrThrow] returns null for it) is treated the same: [asWalletRecordVault]
 *    throws [WalletRecordsUnreadable] while the entry exists. Nothing here clears it, so a device in that
 *    state cannot take a live quote with a listed wallet; that is the choice, as any wallet could be a
 *    swap of an address typed here;
 *  - recording reads first and writes nothing when that read fails (the earlier records are never
 *    overwritten by "nothing + the new one"), and a failed write is thrown to the caller.
 * What this process recorded is also held in memory, and checked alongside the vault.
 */

/** The vault the records live in (a fake in tests; [asWalletRecordVault] in production). */
interface WalletRecordVault {
    /** The entry under [key], or null when there is none. Throws when an entry exists but cannot be read. */
    fun read(key: String): String?

    /** Stores [value] under [key]; throws when it was not written. */
    fun write(key: String, value: String)
}

/** The device's wallet records exist but cannot be read (now, or ever again); see WalletRecordStore. */
class WalletRecordsUnreadable(message: String) : IllegalStateException(message)

fun KeystoreVault.asWalletRecordVault(): WalletRecordVault {
    val vault = this
    return object : WalletRecordVault {
        override fun read(key: String): String? =
            vault.getSecretOrThrow(key) ?: if (vault.contains(key)) throw WalletRecordsUnreadable("wallet records undecryptable") else null
        override fun write(key: String, value: String) = vault.putSecret(key, value, sync = true)
        override fun toString(): String = "KeystoreWalletRecordVault"
    }
}

/** What the quote asks of the records (walletRecord.ts `matchesRecord`). */
fun interface WalletRecords {
    /** False when this wallet's listed [address] is a swap of an address typed on this device; throws when that cannot be known. */
    fun matchesRecord(id: String, address: String): Boolean
}

class WalletRecordStore(
    private val vault: WalletRecordVault,
    private val pins: PayoutPinStore? = null,
) : WalletRecords {

    @Serializable
    private data class Records(val ids: Map<String, String> = emptyMap(), val staged: List<String> = emptyList())

    private val lock = Any()
    private val memoryIds = LinkedHashMap<String, String>()
    private val memoryStaged = LinkedHashSet<String>()

    /** The vault's records; none only when there is no entry. Throws when the entry cannot be read or decoded. */
    private fun stored(): Records =
        vault.read(KEY)?.let { JSON.decodeFromString(Records.serializer(), it) } ?: Records()

    private fun save(r: Records) = vault.write(KEY, JSON.encodeToString(Records.serializer(), r))

    /**
     * Records that [address] (trimmed, as sent) was typed on this device for the wallet [id], and pins it.
     * Throws when the records could not be read (nothing is written then) or the write failed; the pin
     * and this process's memory of it are kept either way.
     */
    suspend fun recordTypedAddress(id: String, address: String) {
        try {
            synchronized(lock) {
                memoryIds[id] = address
                val r = stored()
                save(r.copy(ids = r.ids + (id to address)))
            }
        } finally {
            pins?.pinTypedPayout(address)
        }
    }

    /** Records [address] typed here for an add staged for review (no id yet), and pins it. Throws as [recordTypedAddress]. */
    suspend fun recordStagedAddress(address: String) {
        try {
            synchronized(lock) {
                memoryStaged += address
                val r = stored()
                if (address !in r.staged) save(r.copy(staged = r.staged + address))
            }
        } finally {
            pins?.pinTypedPayout(address)
        }
    }

    /** Every address typed on this device, with or without an id. Throws when the records cannot be read. */
    fun recordedAddresses(): Set<String> = synchronized(lock) {
        val r = stored()
        memoryIds.values.toSet() + memoryStaged + r.ids.values + r.staged
    }

    /** The address typed on this device for wallet [id], or null when none was recorded here. Throws as [recordedAddresses]. */
    fun typedAddressOf(id: String): String? = synchronized(lock) { stored().ids[id] ?: memoryIds[id] }

    /** Throws when the records cannot be read: the caller must not trust the wallet then (fails closed). */
    override fun matchesRecord(id: String, address: String): Boolean {
        val typed = typedAddressOf(id)
        if (typed != null && typed != address) return false
        val end = address.takeLast(ENDING)
        return recordedAddresses().none { it != address && it.takeLast(ENDING) == end }
    }

    override fun toString(): String = "WalletRecordStore"

    companion object {
        const val KEY = "wallet_typed/v1"

        /** How many trailing characters the look-alike check compares (the ending the screens show). */
        const val ENDING = 6

        private val JSON = Json { ignoreUnknownKeys = true }
    }
}
