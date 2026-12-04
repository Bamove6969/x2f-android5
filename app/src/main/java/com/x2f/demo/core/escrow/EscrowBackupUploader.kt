package com.x2f.demo.core.escrow

import com.x2f.demo.core.crypto.ChatProtocolV2
import com.x2f.demo.core.network.X2fApiException
import com.x2f.demo.core.security.canonicalJson
import com.x2f.demo.core.security.normalizeTradeCode
import com.x2f.demo.core.state.EscrowRunStore
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import java.security.MessageDigest
import java.util.concurrent.ConcurrentHashMap

/*
 * Web backup.ts backupUploader / withBackup / backUpEvery: uploads each trade's latest backup after every saved state
 * change, one at a time per trade; a save while one is running asks for one more run afterwards (never a queue of
 * stale ones). Backs up only to the pinned key, and only when the API still offers that key: without a pin, or with
 * a pin the API no longer offers, nothing is uploaded (and the settings screen says backups stopped). `version` is
 * the device clock in ms, always above the last one sent for the trade.
 *
 * Security review B1: a failed backup (the API or the network) is tried again on its own, [BACKUP_RETRY_MS] later and
 * then twice as long each time up to [BACKUP_RETRY_MAX_MS], until one goes through; a save in between runs at once
 * and starts the wait over. A failure the same content would hit again ([isDeterministicBackupFailure]) waits for the
 * next save. Nothing about a failure is logged.
 */

/** The first retry of a failed upload waits this long; each next one twice as long, up to [BACKUP_RETRY_MAX_MS]. */
const val BACKUP_RETRY_MS = 30_000L
const val BACKUP_RETRY_MAX_MS = 30 * 60_000L

/** One of the account's PGP keys the API offers for backups. */
data class BackupKey(val fingerprint: String, val publicKey: String) {
    override fun toString(): String = "BackupKey($fingerprint)"
}

/** The API side of the uploader (core/network EscrowBackupApi in the app). */
interface EscrowBackupUploadApi {
    /** The account's usable PGP public keys (empty: none). */
    suspend fun backupKeys(): List<BackupKey>

    suspend fun putBackup(code: String, armored: String, version: Long)
}

/** What this device last backed up per trade (EscrowBackupLedger in the app): a digest only. */
interface EscrowBackupLedgerStore {
    fun last(code: String): String?

    fun mark(code: String, digest: String)

    /** The trades whose last backup failed for good, as last saved (trade codes only); empty when none or unreadable. */
    fun failed(): Set<String> = emptySet()

    /** Saves [codes] as the trades whose last backup failed for good (durable before it returns, or throws). */
    fun saveFailed(codes: Set<String>) {}
}

/**
 * Web isDeterministicFailure: a failure the same content would hit again (a request refused as such, a member's
 * session refused as owner-only, a key that will not encrypt, a backup too large or not whole). A 409 (another
 * version raced), a 5xx, a network fault or a timeout is retried.
 */
fun isDeterministicBackupFailure(e: Throwable): Boolean = when (e) {
    is EscrowBackupException -> e.code == EscrowBackupException.BAD_KEY || e.code == EscrowBackupException.TOO_LARGE || e.code == EscrowBackupException.BAD_BACKUP
    is X2fApiException -> e.status == 400 || e.status == 403 || e.status == 404 || e.status == 413
    else -> false
}

class EscrowBackupUploader(
    private val api: EscrowBackupUploadApi,
    /** The pinned fingerprint, or null (EscrowBackupPin.get). */
    private val pin: () -> String?,
    /** What to back up for a trade now (storedBackupContent), null: nothing; the flag: skip a trade seen closed. */
    private val read: (code: String, skipClosed: Boolean) -> EscrowBackupContent?,
    private val ledger: EscrowBackupLedgerStore,
    private val scope: CoroutineScope,
    private val now: () -> Long = System::currentTimeMillis,
    private val encrypt: (EscrowBackupContent, String, String) -> String = { c, key, fp -> makeBackup(c, key, fp, now()) },
) {
    private class Run(var dirty: Boolean, var unlessUnchanged: Boolean, var skipClosed: Boolean) {
        val done = CompletableDeferred<Unit>()
    }

    private val lock = Any()
    private val runs = HashMap<String, Run>()
    private val lastVersion = HashMap<String, Long>()
    private val retry = HashMap<String, Pair<Long, Int>>() // code -> (delay, generation)
    @Volatile private var keys: Pair<Long, List<BackupKey>>? = null
    private val _failed = MutableStateFlow(runCatching { ledger.failed() }.getOrDefault(emptySet()))
    private val failedLock = Any()

    /**
     * The trades whose last backup failed for good ([isDeterministicBackupFailure]: refused by the API, a key that
     * cannot encrypt, content that is not whole): nothing is retried until the trade's next save, so the settings
     * screen says so instead of "backed up". A later run that ends without such a failure clears it. Kept in the
     * ledger (trade codes only), so the screen stays honest after a restart until such a run.
     */
    val failed: StateFlow<Set<String>> = _failed.asStateFlow()

    /**
     * Backs up [code] again soon. [unlessUnchanged]: skip it when the content and pinned key are what last went up
     * (a save of the trade in the meantime clears this). [skipClosed]: nothing for a trade this device saw closed.
     */
    fun schedule(code: String, unlessUnchanged: Boolean = false, skipClosed: Boolean = false) {
        val c = normalizeTradeCode(code) ?: return
        val r: Run
        synchronized(lock) {
            val running = runs[c]
            if (running != null) {
                // A save asks for a backup whatever the ledger says; a pending one stays a save's.
                running.unlessUnchanged = (if (running.dirty) running.unlessUnchanged else true) && unlessUnchanged
                running.skipClosed = (if (running.dirty) running.skipClosed else true) && skipClosed
                running.dirty = true
                return
            }
            r = Run(true, unlessUnchanged, skipClosed)
            runs[c] = r
        }
        scope.launch {
            var failed = Outcome.OK
            while (true) {
                // (skip, closed), or null once nothing more was asked for (the run is removed under the same lock).
                val next = synchronized(lock) {
                    if (!r.dirty) {
                        runs.remove(c)
                        null
                    } else {
                        r.dirty = false
                        (r.unlessUnchanged to r.skipClosed).also {
                            r.unlessUnchanged = false
                            r.skipClosed = false
                        }
                    }
                } ?: break
                val (skip, closed) = next
                failed = try {
                    once(c, skip, closed)
                    Outcome.OK
                } catch (e: CancellationException) {
                    synchronized(lock) { runs.remove(c) }
                    r.done.complete(Unit)
                    throw e
                } catch (e: Throwable) {
                    if (isDeterministicBackupFailure(e)) Outcome.FINAL else Outcome.RETRY
                }
            }
            r.done.complete(Unit)
            afterRun(c, failed)
        }
    }

    private enum class Outcome { OK, RETRY, FINAL }

    private fun afterRun(code: String, failed: Outcome) {
        val gen: Int
        val wait: Long
        if (failed != Outcome.RETRY) {
            synchronized(failedLock) {
                val before = _failed.value
                val after = if (failed == Outcome.FINAL) before + code else before - code
                if (after != before) {
                    _failed.value = after
                    // Not saved: the screen still shows it now; a restart shows the last saved set (never fewer).
                    runCatching { ledger.saveFailed(after) }
                }
            }
        }
        synchronized(lock) {
            val prev = retry[code]
            // Done, or a failure the same content would hit again: nothing retried until the next save.
            if (failed != Outcome.RETRY) {
                retry.remove(code)
                return
            }
            wait = prev?.let { minOf(it.first * 2, BACKUP_RETRY_MAX_MS) } ?: BACKUP_RETRY_MS
            gen = (prev?.second ?: 0) + 1
            retry[code] = wait to gen
        }
        scope.launch {
            delay(wait)
            // Only the latest failure's timer runs; a later success cleared it.
            if (synchronized(lock) { retry[code]?.second } == gen) schedule(code)
        }
    }

    /** Web backUpEvery: every trade held now, unchanged ones and ones seen closed skipped. */
    fun backUpEvery(codes: Collection<String>) {
        codes.forEach { schedule(it, unlessUnchanged = true, skipClosed = true) }
    }

    /** Returns once nothing is running (tests; a retry waiting on its timer does not count). */
    suspend fun idle() {
        while (true) {
            val pending = synchronized(lock) { runs.values.map { it.done } }
            if (pending.isEmpty()) return
            pending.forEach { it.await() }
        }
    }

    private suspend fun backupKeys(): List<BackupKey> {
        keys?.let { (at, list) -> if (now() - at < BACKUP_KEY_TTL_MS) return list }
        val list = api.backupKeys()
        keys = now() to list
        return list
    }

    private suspend fun once(code: String, unlessUnchanged: Boolean, skipClosed: Boolean) {
        val fp = pin()?.let { normalFingerprint(it) } ?: return
        val content = read(code, skipClosed) ?: return
        val key = backupKeys().firstOrNull { normalFingerprint(it.fingerprint) == fp } ?: return
        // The served key itself is in the digest: a key re-issued under the same primary fingerprint gets a fresh upload.
        val d = digest(fp, key.publicKey, content)
        if (unlessUnchanged && runCatching { ledger.last(code) }.getOrNull() == d) return
        val armored = encrypt(content, key.publicKey, fp)
        val version = synchronized(lock) { maxOf(now(), (lastVersion[code] ?: 0L) + 1).also { lastVersion[code] = it } }
        api.putBackup(code, armored, version)
        runCatching { ledger.mark(code, d) }
    }

    override fun toString(): String = "EscrowBackupUploader"

    companion object {
        /** The ledger's digest: SHA-256 over the pinned fingerprint, the served key and what the backup holds. */
        fun digest(fp: String, publicKey: String, content: EscrowBackupContent): String {
            val body = canonicalJson(
                JsonObject(
                    mapOf(
                        "fp" to JsonPrimitive(fp),
                        "publicKey" to JsonPrimitive(publicKey.replace("\r\n", "\n").trim()),
                        "content" to JsonPrimitive(content.body()),
                    ),
                ),
            )
            return MessageDigest.getInstance("SHA-256").digest(body.toByteArray(Charsets.UTF_8)).joinToString("") { "%02x".format(it) }
        }
    }
}

/**
 * Web withBackup: [inner], backing a trade up after each of its saved entries (never before the write landed, never
 * holding it up). A write to a trade's run record, confirmed trade, escrow record, party state or signals state
 * schedules that trade; the party and signals entries are named by channel, which is learned from the trade's
 * other entries as they are read or written (the runtime reads its run record before its party starts).
 */
class BackingUpVault(private val inner: SignalsVault, private val uploader: () -> EscrowBackupUploader?) : SignalsVault, LocalEscrowVault {
    private val channels = ConcurrentHashMap<String, String>()

    private fun codeOf(key: String): String? {
        for (p in CODE_PREFIXES) {
            if (key.startsWith(p)) return normalizeTradeCode(key.removePrefix(p))?.also { learn(it) }
        }
        if (key.startsWith(PartyStateStore.KEY_PREFIX)) return channels[key.removePrefix(PartyStateStore.KEY_PREFIX)]
        if (key.startsWith(SignalsStateStore.KEY_PREFIX)) return channels[key.removePrefix(SignalsStateStore.KEY_PREFIX)]
        return null
    }

    private fun learn(code: String) {
        if (channels.containsValue(code)) return
        channels[ChatProtocolV2.channelFor(code, "escrow")] = code
        channels[ChatProtocolV2.channelFor(code, "signals")] = code
    }

    override fun read(key: String): String? = inner.read(key).also { codeOf(key) }

    override fun contains(key: String): Boolean = inner.contains(key)

    override fun write(key: String, value: String) {
        inner.write(key, value)
        codeOf(key)?.let { code -> uploader()?.schedule(code) }
    }

    override fun erase(key: String): Boolean = inner.erase(key)

    override fun toString(): String = "BackingUpVault($inner)"

    private companion object {
        val CODE_PREFIXES = listOf(EscrowRunStore.KEY_PREFIX, LocalEscrowStore.CONFIRMED_KEY_PREFIX, LocalEscrowStore.KEY_PREFIX)
    }
}
