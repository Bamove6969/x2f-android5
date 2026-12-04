package com.x2f.demo.core.state

import com.x2f.demo.core.escrow.BackupKey
import com.x2f.demo.core.escrow.EscrowBackupException
import com.x2f.demo.core.escrow.EscrowBackupLedgerStore
import com.x2f.demo.core.escrow.EscrowBackupUploadApi
import com.x2f.demo.core.escrow.EscrowBackupUploader
import com.x2f.demo.core.escrow.LocalEscrowStore
import com.x2f.demo.core.escrow.NativeWalletPasswordVault
import com.x2f.demo.core.escrow.NativeWalletPasswords
import com.x2f.demo.core.escrow.RestoreResult
import com.x2f.demo.core.escrow.SignalsVault
import com.x2f.demo.core.escrow.normalFingerprint
import com.x2f.demo.core.escrow.readBackup
import com.x2f.demo.core.escrow.restoreInto
import com.x2f.demo.core.escrow.storedBackupContent
import com.x2f.demo.core.network.EscrowBackupApi
import com.x2f.demo.core.security.EscrowBackupLedger
import com.x2f.demo.core.security.EscrowBackupPin
import com.x2f.demo.core.security.normalizeTradeCode
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext

/*
 * Web apps/web/src/screens/settings/EscrowBackup.tsx (Plan 6 Task 18, spec 6.4), the state behind the Trade backup
 * screen (account owner only):
 *  - pins the PGP key this device backs trades up to, only after the user saw its whole fingerprint and chose it
 *    (never a key picked for the user; when the pinned key left the account: "backups stopped", choose again).
 *    Once a key is pinned, every trade this device holds is backed up at once (security review B1);
 *  - restores a trade on this device: fetches the trade's encrypted backup for the user to decrypt with their own
 *    PGP key outside X2F, and stores the pasted plaintext (EscrowBackup.kt restoreInto: `exists`, a wallet password
 *    that differs, or a text that is not a whole backup are refused). The trade's run then starts with a fresh
 *    export/import round before any co-sign (restoredForRun) when its room next opens.
 *
 * The pasted plaintext is held only until it is handed over, and never logged.
 */

/** Web EscrowBackup View. */
sealed interface EscrowBackupView {
    data object Loading : EscrowBackupView
    data object Failed : EscrowBackupView
    /** [stopped]: a key was pinned and the account no longer has it. */
    data class NoKey(val stopped: Boolean) : EscrowBackupView
    data class Confirm(val keys: List<BackupKey>, val stopped: Boolean) : EscrowBackupView
    data class Pinned(val fingerprint: String) : EscrowBackupView
}

/** A restore's outcome as the screen shows it (web RestoreResult error codes). */
enum class EscrowRestoreNote { RESTORED, NO_BACKUP, BAD_BACKUP, EXISTS, PASSWORD_DIFFERS, FAILED }

/** The screen's dependencies (web EscrowBackupDeps); [EscrowBackupService] in the app, fakes in tests. */
interface EscrowBackupDeps {
    suspend fun keys(): List<BackupKey>
    fun pinned(): String?
    fun pin(fingerprint: String)
    suspend fun getBackup(code: String): String?
    suspend fun restore(text: String): EscrowRestoreNote
    fun backupAll()

    /** The trades whose backup failed for good (EscrowBackupUploader.failed). */
    val failedTrades: StateFlow<Set<String>>
}

/**
 * The app's backup wiring on one KeystoreVault: the pin, the ledger, the uploader (which [BackingUpVault]
 * schedules after every escrow write) and the restore.
 */
class EscrowBackupService(
    private val api: EscrowBackupApi,
    private val vault: SignalsVault,
    private val passwordVault: NativeWalletPasswordVault,
    private val pinStore: EscrowBackupPin,
    ledger: EscrowBackupLedger,
    /** The trade codes this device holds (its confirmed trades). */
    private val codes: () -> List<String>,
    scope: CoroutineScope,
    private val io: CoroutineDispatcher = Dispatchers.IO,
) : EscrowBackupDeps {
    val uploader = EscrowBackupUploader(
        api = object : EscrowBackupUploadApi {
            override suspend fun backupKeys(): List<BackupKey> = api.keys().map { BackupKey(it.fingerprint, it.publicKey) }
            override suspend fun putBackup(code: String, armored: String, version: Long) = api.put(code, armored, version)
        },
        pin = { pinStore.get() },
        read = { code, skipClosed -> storedBackupContent(vault, passwordVault, code, skipClosed) },
        ledger = object : EscrowBackupLedgerStore {
            override fun last(code: String): String? = ledger.last(code)
            override fun mark(code: String, digest: String) = ledger.mark(code, digest)
            override fun failed(): Set<String> = ledger.failed()
            override fun saveFailed(codes: Set<String>) = ledger.saveFailed(codes)
        },
        // Vault reads and the PGP encryption never on the caller's (main) thread.
        scope = CoroutineScope(scope.coroutineContext + io),
    )

    /** Web oneRestoreAtATime: two restores never interleave their check and writes. */
    private val restoring = Mutex()

    override suspend fun keys(): List<BackupKey> = api.keys().map { BackupKey(it.fingerprint, it.publicKey) }
    override fun pinned(): String? = pinStore.get()
    override fun pin(fingerprint: String) = pinStore.set(fingerprint)
    override suspend fun getBackup(code: String): String? = api.get(code)?.armored
    override fun backupAll() = uploader.backUpEvery(codes())
    override val failedTrades: StateFlow<Set<String>> get() = uploader.failed

    override suspend fun restore(text: String): EscrowRestoreNote {
        val content = try {
            readBackup(text)
        } catch (_: EscrowBackupException) {
            return EscrowRestoreNote.BAD_BACKUP
        }
        val result = restoring.withLock {
            withContext(io) { restoreInto(vault, NativeWalletPasswords(passwordVault), content) }
        }
        return when (result) {
            RestoreResult.RESTORED -> EscrowRestoreNote.RESTORED.also { backupAll() }
            RestoreResult.EXISTS -> EscrowRestoreNote.EXISTS
            RestoreResult.PASSWORD_DIFFERS -> EscrowRestoreNote.PASSWORD_DIFFERS
        }
    }

    override fun toString(): String = "EscrowBackupService"

    companion object {
        fun heldCodes(names: List<String>): List<String> =
            names.mapNotNull { normalizeTradeCode(it.removePrefix(LocalEscrowStore.CONFIRMED_KEY_PREFIX)) }
    }
}

/** The screen's state holder (web EscrowBackup + RestoreTrade). */
class EscrowBackupModel(private val deps: EscrowBackupDeps) {
    private val _view = MutableStateFlow<EscrowBackupView>(EscrowBackupView.Loading)
    val view: StateFlow<EscrowBackupView> = _view.asStateFlow()

    private val _armored = MutableStateFlow<String?>(null)
    val armored: StateFlow<String?> = _armored.asStateFlow()

    private val _note = MutableStateFlow<EscrowRestoreNote?>(null)
    val note: StateFlow<EscrowRestoreNote?> = _note.asStateFlow()

    private val _busy = MutableStateFlow(false)
    val busy: StateFlow<Boolean> = _busy.asStateFlow()

    /** The trades whose backup failed for good: the screen names them instead of "backed up". */
    val failed: StateFlow<Set<String>> = deps.failedTrades

    suspend fun load() {
        _view.value = try {
            val keys = deps.keys()
            val pinned = deps.pinned()
            val stopped = pinned != null && keys.none { normalFingerprint(it.fingerprint) == pinned }
            when {
                keys.isEmpty() -> EscrowBackupView.NoKey(stopped)
                // The pinned key; otherwise every key of the account to choose from (none is picked for the user).
                pinned != null && !stopped -> EscrowBackupView.Pinned(pinned)
                else -> EscrowBackupView.Confirm(keys, stopped)
            }
        } catch (e: CancellationException) {
            throw e
        } catch (_: Exception) {
            EscrowBackupView.Failed
        }
    }

    /** The user saw [key]'s whole fingerprint and chose it. */
    fun usePinned(key: BackupKey) {
        val fp = normalFingerprint(key.fingerprint)
        _view.value = try {
            if (fp == null) throw IllegalArgumentException("not a fingerprint")
            deps.pin(fp)
            deps.backupAll()
            EscrowBackupView.Pinned(fp)
        } catch (_: Exception) {
            EscrowBackupView.Failed
        }
    }

    suspend fun fetchBackup(code: String) {
        _busy.value = true
        _note.value = null
        try {
            val c = normalizeTradeCode(code)
            val got = if (c == null) null else deps.getBackup(c)
            if (got == null) _note.value = EscrowRestoreNote.NO_BACKUP
            _armored.value = got
        } catch (e: CancellationException) {
            throw e
        } catch (_: Exception) {
            _note.value = EscrowRestoreNote.NO_BACKUP
            _armored.value = null
        } finally {
            _busy.value = false
        }
    }

    /** Hands [text] over; true when restored (the screen then clears its field). */
    suspend fun restore(text: String): Boolean {
        _busy.value = true
        _note.value = null
        val r = try {
            deps.restore(text)
        } catch (e: CancellationException) {
            throw e
        } catch (_: Exception) {
            EscrowRestoreNote.FAILED
        }
        _busy.value = false
        _note.value = r
        return r == EscrowRestoreNote.RESTORED
    }
}
