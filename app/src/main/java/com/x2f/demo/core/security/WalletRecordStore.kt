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
 * Kept in the Android Keystore vault (KeystoreVault, AES-256-GCM: CLAUDE.md, never plaintext on disk), in
 * memory as the fallback when the vault throws. Never sent to the API. Recording an address also pins it
 * as the person's own payout ([PayoutPinStore.pinTypedPayout], web pinTypedPayout).
 */

/** The vault the records live in (a fake in tests; [asWalletRecordVault] in production). */
interface WalletRecordVault {
    fun read(key: String): String?
    fun write(key: String, value: String)
}

fun KeystoreVault.asWalletRecordVault(): WalletRecordVault {
    val vault = this
    return object : WalletRecordVault {
        override fun read(key: String): String? = vault.getSecretOrThrow(key)
        override fun write(key: String, value: String) = vault.putSecret(key, value)
        override fun toString(): String = "KeystoreWalletRecordVault"
    }
}

/** What the quote asks of the records (walletRecord.ts `matchesRecord`). */
fun interface WalletRecords {
    /** False when this wallet's listed [address] is a swap of an address typed on this device. */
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

    private fun stored(): Records = try {
        vault.read(KEY)?.let { JSON.decodeFromString(Records.serializer(), it) } ?: Records()
    } catch (_: Exception) {
        Records() // unreadable: memory below is what this process knows
    }

    private fun save(r: Records) {
        try {
            vault.write(KEY, JSON.encodeToString(Records.serializer(), r))
        } catch (_: Exception) {
            // Memory still remembers it for this process.
        }
    }

    /** Records that [address] (trimmed, as sent) was typed on this device for the wallet [id], and pins it. */
    suspend fun recordTypedAddress(id: String, address: String) {
        synchronized(lock) {
            memoryIds[id] = address
            val r = stored()
            save(r.copy(ids = r.ids + (id to address)))
        }
        pins?.pinTypedPayout(address)
    }

    /** Records [address] typed here for an add staged for review (no id yet), and pins it. */
    suspend fun recordStagedAddress(address: String) {
        synchronized(lock) {
            memoryStaged += address
            val r = stored()
            if (address !in r.staged) save(r.copy(staged = r.staged + address))
        }
        pins?.pinTypedPayout(address)
    }

    /** Every address typed on this device, with or without an id. */
    fun recordedAddresses(): Set<String> = synchronized(lock) {
        val r = stored()
        memoryIds.values.toSet() + memoryStaged + r.ids.values + r.staged
    }

    /** The address typed on this device for wallet [id], or null when none was recorded here. */
    fun typedAddressOf(id: String): String? = synchronized(lock) { memoryIds[id] ?: stored().ids[id] }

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
