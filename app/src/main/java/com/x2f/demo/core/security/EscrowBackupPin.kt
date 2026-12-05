package com.x2f.demo.core.security

import com.x2f.demo.core.escrow.EscrowBackupLedgerStore

/*
 * Web apps/web/src/escrow/backupPin.ts (Plan 6 Task 18): the PGP key this device backs escrow keys up to, pinned by
 * its fingerprint. The settings screen pins it only after showing the whole fingerprint to the user ("Back up to
 * your PGP key 0123 4567 ...?"); the uploader reads it before every backup (core/escrow/EscrowBackupUploader.kt).
 * The API serves the account's keys, so without this pin it could hand the device a key of its own.
 *
 * Kept in [KeystoreVault] (Android Keystore AES-256-GCM) in place of the web's IndexedDB: the pin, and per trade
 * the digest of what was last backed up (the ledger: a SHA-256 hex only, never key material). A stored value that
 * is not a fingerprint (or a digest) reads as none: no pin means no backup (fail closed), never another key.
 */

/** The narrow vault seam (a fake in unit tests). Values are encrypted at rest. */
interface BackupPinVault {
    /** The value under [key]; null when missing or permanently undecryptable; throws on a transient failure. */
    fun read(key: String): String?

    /** Durable before it returns. */
    fun write(key: String, value: String)

    /** Removes [key]; durable before it returns, throws when the removal did not land. */
    fun remove(key: String)
}

fun KeystoreVault.asBackupPinVault(): BackupPinVault {
    val vault = this
    return object : BackupPinVault {
        override fun read(key: String): String? = vault.getSecretOrThrow(key)
        override fun write(key: String, value: String) = vault.putSecret(key, value, sync = true)
        override fun remove(key: String) = vault.remove(key, sync = true)
        override fun toString(): String = "KeystoreBackupPinVault"
    }
}

private val FINGERPRINT = Regex("^(?:[0-9a-f]{40}|[0-9a-f]{64})$")
private val DIGEST = Regex("^[0-9a-f]{64}$")

/** Web backupPin(): the pinned fingerprint. */
class EscrowBackupPin(private val vault: BackupPinVault) {
    /** The pinned fingerprint (lower-case hex), or null when none (or what is stored is not one). */
    fun get(): String? = vault.read(PIN_KEY)?.takeIf { FINGERPRINT.matches(it) }

    /** Pins [fingerprint]; the user saw the whole of it and chose it. Throws for anything that is not a fingerprint. */
    fun set(fingerprint: String) {
        val fp = fingerprint.trim().lowercase()
        require(FINGERPRINT.matches(fp)) { "not a fingerprint" }
        vault.write(PIN_KEY, fp)
    }

    override fun toString(): String = "EscrowBackupPin"

    companion object {
        const val PIN_KEY = "escrow_backup_pin/v1"
    }
}

/** Web backupLedger(): per trade, the digest of what this device last backed up (only a SHA-256 hex). */
class EscrowBackupLedger(private val vault: BackupPinVault) : EscrowBackupLedgerStore {
    override fun last(code: String): String? = vault.read(LEDGER_PREFIX + code)?.takeIf { DIGEST.matches(it) }

    override fun mark(code: String, digest: String) {
        require(DIGEST.matches(digest)) { "not a digest" }
        vault.write(LEDGER_PREFIX + code, digest)
    }

    /**
     * Android's own (the web's purge leaves its ledger): the trade's local purge (TradeLocalMarks) drops the digest
     * too, so no entry here names a purged trade. The server's copy needs nothing: the API deletes a backup with its
     * trade (escrow_backups `on delete cascade`), and offers no DELETE of its own. Throws when the entry was kept.
     */
    fun forget(code: String) {
        val k = LEDGER_PREFIX + code
        vault.remove(k)
        if (vault.read(k) != null) throw IllegalStateException("a backup digest was kept")
        if (code in failed()) saveFailed(failed() - code)
    }

    /**
     * The trades whose last backup failed for good (EscrowBackupUploader.failed), kept so the settings screen stays
     * honest across restarts: trade codes only, one per line. A stored value that does not read, or a line that is
     * not a trade code, is left out.
     */
    override fun failed(): Set<String> = vault.read(FAILED_KEY)?.split('\n')?.filter { it.isNotEmpty() && normalizeTradeCode(it) == it }?.toSet().orEmpty()

    /** Durable before it returns; an empty set removes the entry. */
    override fun saveFailed(codes: Set<String>) {
        val clean = codes.filter { normalizeTradeCode(it) == it }.sorted()
        if (clean.isEmpty()) vault.remove(FAILED_KEY) else vault.write(FAILED_KEY, clean.joinToString("\n"))
    }

    override fun toString(): String = "EscrowBackupLedger"

    companion object {
        const val LEDGER_PREFIX = "escrow_backup_uploaded/v1/"
        const val FAILED_KEY = "escrow_backup_failed/v1"
    }
}

/** Web fingerprintFull: the whole fingerprint, upper case, in fours (what the user compares against their key). */
fun fingerprintFull(fingerprint: String): String = fingerprint.filterNot { it.isWhitespace() }.uppercase().chunked(4).joinToString(" ")

/** Web fingerprintEnd: its last 16 hex digits, upper case, in fours. */
fun fingerprintEnd(fingerprint: String): String = fingerprint.takeLast(16).uppercase().chunked(4).joinToString(" ")
