package com.x2f.demo.core.escrow

import com.x2f.demo.core.crypto.ChatProtocolV2
import com.x2f.demo.core.security.normalizeTradeCode
import com.x2f.demo.core.security.requireJsonTextDepth
import com.x2f.demo.core.state.EscrowRunRecord
import com.x2f.demo.core.state.EscrowRunStore
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.longOrNull
import kotlinx.serialization.json.contentOrNull
import kotlinx.coroutines.runBlocking
import org.bouncycastle.bcpg.ArmoredOutputStream
import org.bouncycastle.bcpg.SymmetricKeyAlgorithmTags
import org.bouncycastle.bcpg.sig.KeyFlags
import org.bouncycastle.openpgp.PGPEncryptedDataGenerator
import org.bouncycastle.openpgp.PGPLiteralData
import org.bouncycastle.openpgp.PGPLiteralDataGenerator
import org.bouncycastle.openpgp.PGPPublicKey
import org.bouncycastle.openpgp.PGPPublicKeyRing
import org.bouncycastle.openpgp.PGPSignature
import org.bouncycastle.openpgp.PGPUtil
import org.bouncycastle.openpgp.bc.BcPGPObjectFactory
import org.bouncycastle.openpgp.operator.bc.BcPGPDataEncryptorBuilder
import org.bouncycastle.openpgp.operator.bc.BcPublicKeyKeyEncryptionMethodGenerator
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.security.SecureRandom
import java.util.Date

/*
 * Web apps/web/src/escrow/backup.ts (Plan 6 Task 18, spec 6.4): the escrow-key backup, encrypted on this device to
 * the user's own PGP key, and the restore on a new device after the old one is lost.
 *
 *  - [makeBackup] encrypts one trade's stored escrow state and the wallet password to the public key whose
 *    fingerprint this device pinned (core/security/EscrowBackupPin.kt). A key with any other fingerprint is
 *    `wrong-key`: the API serves the key, so it could serve its own; the pin is the device's (fail closed).
 *  - The API stores only the armored ciphertext (`PUT /v1/trades/:code/escrow-backup`); it never sees a key share,
 *    the wallet password or any other part of the state.
 *  - Restoring: the user decrypts the backup with their own PGP key, outside X2F, and pastes the text
 *    ([readBackup]). [restoreInto] stores it marked `restored`, and the runtime's first run of it goes through
 *    [restoredForRun]: a fresh export/import round before any build or co-sign (R26).
 *
 * Android keeps a trade's state in several KeystoreVault entries where the web keeps one EscrowRecord, so the
 * plaintext is Android's own (its first line [BACKUP_HEADER] says so; a web backup is `bad-backup` here and an
 * Android one is `bad-backup` on the web): the run record, the confirmed trade, the escrow record, the party state
 * and the signals state, each exactly as its store wrote it (each store's own parser checks it again on restore),
 * and the device's native wallet password (R27; the saved wallet opens only with it).
 *
 * Not in a backup, on purpose: the buyer's payout pin (a restored buyer confirms its payout address again on the
 * new device), the chat keys (prepared again), anything of another trade.
 *
 * Nothing here logs, and no error carries the state, the password or the plaintext.
 */

/** The API's limit on one stored backup (armored), and so the device's. */
const val BACKUP_MAX_BYTES = 64 * 1024

/** The first line of a backup's plaintext: what a pasted text must start with (Android's, see above). */
const val BACKUP_HEADER = "X2F Android escrow backup v1"

/** How long the device reuses the account's key list before asking the API again. */
const val BACKUP_KEY_TTL_MS = 10 * 60_000L

/** @x2f/escrow RESTORE_SEQ_GAP: far more messages than a device sends between two backups. */
const val RESTORE_SEQ_GAP = 1_000_000L

/** `wrong-key` | `bad-key` | `too-large` | `bad-backup` (web BackupErrorCode). Carries nothing else. */
class EscrowBackupException(val code: String) : Exception(code) {
    companion object {
        const val WRONG_KEY = "wrong-key"
        const val BAD_KEY = "bad-key"
        const val TOO_LARGE = "too-large"
        const val BAD_BACKUP = "bad-backup"
    }
}

/**
 * What a backup holds for one trade: each store's entry as it is stored (null: none), and the wallet password
 * (64 lower-case hex; null when this device never made one: no native wallet). Secrets: never logged.
 */
class EscrowBackupContent(
    val code: String,
    val role: String,
    val run: String,
    val confirmed: String,
    val local: String?,
    val party: String?,
    val signals: String?,
    val walletPassword: String?,
) {
    override fun toString(): String = "EscrowBackupContent($code, $role)"

    override fun equals(other: Any?): Boolean = other is EscrowBackupContent && body() == other.body()

    override fun hashCode(): Int = body().hashCode()

    /** The canonical JSON of the content (the backup's body, and the uploader's digest input). */
    fun body(): String = com.x2f.demo.core.security.canonicalJson(
        JsonObject(
            linkedMapOf(
                "v" to JsonPrimitive(1),
                "code" to JsonPrimitive(code),
                "role" to JsonPrimitive(role),
                "run" to JsonPrimitive(run),
                "confirmed" to JsonPrimitive(confirmed),
                "local" to (local?.let { JsonPrimitive(it) } ?: JsonNull),
                "party" to (party?.let { JsonPrimitive(it) } ?: JsonNull),
                "signals" to (signals?.let { JsonPrimitive(it) } ?: JsonNull),
                "walletPassword" to (walletPassword?.let { JsonPrimitive(it) } ?: JsonNull),
            ),
        ),
    )
}

private val PASSWORD = Regex("^[0-9a-f]{64}$")
private val FINGERPRINT = Regex("^(?:[0-9a-f]{40}|[0-9a-f]{64})$")
private val BODY_KEYS = setOf("v", "code", "role", "run", "confirmed", "local", "party", "signals", "walletPassword")

/** A fingerprint as the API and the pin keep it: lower-case hex, nothing else; null otherwise (web normalFingerprint). */
fun normalFingerprint(fp: String): String? = fp.trim().lowercase().takeIf { FINGERPRINT.matches(it) }

/** The vault keys of one trade's stores (the names each store uses). */
internal object BackupKeys {
    fun run(code: String) = EscrowRunStore.KEY_PREFIX + code
    fun confirmed(code: String) = LocalEscrowStore.CONFIRMED_KEY_PREFIX + code
    fun local(code: String) = LocalEscrowStore.KEY_PREFIX + code
    fun party(code: String) = PartyStateStore.KEY_PREFIX + ChatProtocolV2.channelFor(code, "escrow")
    fun signals(code: String) = SignalsStateStore.KEY_PREFIX + ChatProtocolV2.channelFor(code, "signals")
}

/**
 * Web makeBackup: the armored PGP message of [content], encrypted to [publicKeyArmored] only. Throws `wrong-key`
 * when that key's fingerprint is not [expectedFingerprint] (or that is no fingerprint), `bad-key` when it cannot be
 * read, is a private key, or cannot encrypt (revoked, expired, no encryption-capable key), `too-large` above
 * [BACKUP_MAX_BYTES], `bad-backup` for content that is not whole.
 */
fun makeBackup(content: EscrowBackupContent, publicKeyArmored: String, expectedFingerprint: String, now: Long = System.currentTimeMillis()): String {
    val expected = normalFingerprint(expectedFingerprint) ?: throw EscrowBackupException(EscrowBackupException.WRONG_KEY)
    if (!wholeContent(content)) throw EscrowBackupException(EscrowBackupException.BAD_BACKUP)
    val ring = readPublicRing(publicKeyArmored)
    if (ring.publicKey.fingerprint.toHex() != expected) throw EscrowBackupException(EscrowBackupException.WRONG_KEY)
    val key = encryptionKey(ring, now) ?: throw EscrowBackupException(EscrowBackupException.BAD_KEY)
    val plain = "$BACKUP_HEADER\n${content.body()}\n".toByteArray(Charsets.UTF_8)
    val armored = try {
        val out = ByteArrayOutputStream()
        val armor = ArmoredOutputStream.builder().clearHeaders().build(out)
        val gen = PGPEncryptedDataGenerator(
            BcPGPDataEncryptorBuilder(SymmetricKeyAlgorithmTags.AES_256).setWithIntegrityPacket(true).setSecureRandom(SecureRandom()),
        )
        gen.addMethod(BcPublicKeyKeyEncryptionMethodGenerator(key).setSecureRandom(SecureRandom()))
        // Not compressed (web security review nit 5).
        gen.open(armor, ByteArray(1 shl 12)).use { enc ->
            PGPLiteralDataGenerator().open(enc, PGPLiteralData.UTF8, "", plain.size.toLong(), Date(0)).use { it.write(plain) }
        }
        armor.close()
        out.toString(Charsets.US_ASCII.name())
    } catch (_: Exception) {
        throw EscrowBackupException(EscrowBackupException.BAD_KEY)
    } finally {
        plain.fill(0)
    }
    if (armored.toByteArray(Charsets.UTF_8).size > BACKUP_MAX_BYTES) throw EscrowBackupException(EscrowBackupException.TOO_LARGE)
    return armored
}

/** Exactly one public key ring, nothing else in the text; a private key or anything unreadable is `bad-key`. */
private fun readPublicRing(armored: String): PGPPublicKeyRing {
    // One armor block only: the decoder would read the first and silently drop whatever follows.
    if (Regex("-----BEGIN ").findAll(armored).count() != 1) throw EscrowBackupException(EscrowBackupException.BAD_KEY)
    try {
        val f = BcPGPObjectFactory(PGPUtil.getDecoderStream(ByteArrayInputStream(armored.toByteArray(Charsets.UTF_8))))
        val ring = f.nextObject() as? PGPPublicKeyRing ?: throw EscrowBackupException(EscrowBackupException.BAD_KEY)
        if (f.nextObject() != null) throw EscrowBackupException(EscrowBackupException.BAD_KEY)
        return ring
    } catch (e: EscrowBackupException) {
        throw e
    } catch (_: Exception) {
        throw EscrowBackupException(EscrowBackupException.BAD_KEY)
    }
}

/**
 * The key of [ring] to encrypt to (openpgp.js getEncryptionKey, in spirit): the primary key must be neither revoked
 * nor expired; then the newest subkey (else the primary) that is encryption-capable, not revoked, not expired, and
 * flagged for encryption when its binding carries key flags. Null when none.
 */
private fun encryptionKey(ring: PGPPublicKeyRing, now: Long): PGPPublicKey? {
    val primary = ring.publicKey
    if (!usable(primary, now)) return null
    val keys = ring.publicKeys.asSequence().toList()
    return keys.filter { it !== primary }.sortedByDescending { it.creationTime.time }.plus(primary)
        .firstOrNull { it.isEncryptionKey && usable(it, now) && flaggedForEncryption(it) }
}

private fun usable(k: PGPPublicKey, now: Long): Boolean {
    if (k.hasRevocation()) return false
    val valid = k.validSeconds
    return valid <= 0 || k.creationTime.time + valid * 1000 > now
}

private fun flaggedForEncryption(k: PGPPublicKey): Boolean {
    val flags = k.signatures.asSequence().mapNotNull { (it as PGPSignature).hashedSubPackets?.keyFlags?.takeIf { f -> f != 0 } }.toList()
    return flags.isEmpty() || flags.any { it and (KeyFlags.ENCRYPT_COMMS or KeyFlags.ENCRYPT_STORAGE) != 0 }
}

private fun ByteArray.toHex(): String = joinToString("") { "%02x".format(it) }

/** Each part is what its store would load for this trade (the stores' own parsers, over an in-memory vault). */
private fun wholeContent(c: EscrowBackupContent): Boolean {
    val code = normalizeTradeCode(c.code) ?: return false
    if (code != c.code || (c.role != "buyer" && c.role != "seller")) return false
    if (c.walletPassword != null && !PASSWORD.matches(c.walletPassword)) return false
    val mem = MemoryBackupVault()
    mem.write(BackupKeys.run(code), c.run)
    mem.write(BackupKeys.confirmed(code), c.confirmed)
    c.local?.let { mem.write(BackupKeys.local(code), it) }
    c.party?.let { mem.write(BackupKeys.party(code), it) }
    c.signals?.let { mem.write(BackupKeys.signals(code), it) }
    return try {
        EscrowRunStore(mem).load(code, c.role) ?: return false
        val local = LocalEscrowStore(mem, kotlinx.coroutines.Dispatchers.Unconfined)
        val confirmed = runBlocking { local.readConfirmed(code) } ?: return false
        if (confirmed.role != c.role) return false
        if (c.local != null && runBlocking { local.read(code) }?.role != c.role) return false
        if (c.party != null) runBlocking { PartyStateStore(mem, ChatProtocolV2.channelFor(code, "escrow")).load() }
        if (c.signals != null) SignalsStateStore(mem).load(ChatProtocolV2.channelFor(code, "signals"))
        true
    } catch (_: Exception) {
        false
    }
}

/**
 * Web readBackup: the content of a backup's decrypted text. Anything that is not a whole backup made by
 * [makeBackup] is `bad-backup` (never says which part).
 */
fun readBackup(decryptedText: String): EscrowBackupContent {
    fun bad(): Nothing = throw EscrowBackupException(EscrowBackupException.BAD_BACKUP)
    val text = decryptedText.replace("\r\n", "\n").trim()
    if (!text.startsWith("$BACKUP_HEADER\n")) bad()
    val body = text.substring(BACKUP_HEADER.length + 1)
    val o = try {
        requireJsonTextDepth(body, 2)
        Json.parseToJsonElement(body) as? JsonObject
    } catch (_: Exception) {
        null
    } ?: bad()
    if (o.keys != BODY_KEYS || (o["v"] as? JsonPrimitive)?.takeIf { !it.isString }?.longOrNull != 1L) bad()
    fun str(k: String): String? = when (val e: JsonElement? = o[k]) {
        is JsonNull -> null
        is JsonPrimitive -> if (e.isString) e.contentOrNull else bad()
        else -> bad()
    }
    val c = EscrowBackupContent(
        code = str("code") ?: bad(),
        role = str("role") ?: bad(),
        run = str("run") ?: bad(),
        confirmed = str("confirmed") ?: bad(),
        local = str("local"),
        party = str("party"),
        signals = str("signals"),
        walletPassword = str("walletPassword"),
    )
    if (!wholeContent(c)) bad()
    return c
}

/**
 * @x2f/escrow freshRoundAfterRestore over a stored party state's text (party.ts wire): the seq jumps by
 * [RESTORE_SEQ_GAP], and a release whose next step builds or signs with the saved nonces (`waiting-funds`, `export`,
 * `cosigning`) starts a new attempt: committed false, no set, tx key, fee or ceiling, `waiting-funds` (`exhausted`
 * past PartySchema.MAX_ATTEMPT). Every other phase is kept as it is. Returns the store's canonical text.
 */
fun freshRoundAfterRestore(partyWire: String, channel: String): String {
    requireJsonTextDepth(partyWire)
    val o = Json.parseToJsonElement(partyWire) as? JsonObject ?: throw IllegalArgumentException("party state: shape")
    val m = LinkedHashMap(o)
    val seq = (o["seq"] as? JsonPrimitive)?.takeIf { !it.isString }?.longOrNull ?: throw IllegalArgumentException("party state: seq")
    m["seq"] = JsonPrimitive(seq + RESTORE_SEQ_GAP)
    val rel = o["release"] as? JsonObject
    val phase = (rel?.get("phase") as? JsonPrimitive)?.contentOrNull
    if (rel != null && phase in UNSIGNED) {
        val r = LinkedHashMap(rel)
        val attempt = ((rel["attempt"] as? JsonPrimitive)?.longOrNull ?: throw IllegalArgumentException("party state: attempt")) + 1
        r["attempt"] = JsonPrimitive(attempt)
        r["committed"] = JsonPrimitive(false)
        listOf("txSet", "txKey", "txFee", "feeCeiling").forEach { r.remove(it) }
        r["phase"] = JsonPrimitive(if (attempt > PartySchema.MAX_ATTEMPT) ReleasePhase.EXHAUSTED.wire else ReleasePhase.WAITING_FUNDS.wire)
        m["release"] = JsonObject(r)
    }
    // Through the store's own parser and writer: the result is a state the party loads, in its canonical form.
    return PartyState.fromWire(com.x2f.demo.core.security.canonicalJson(JsonObject(m)), channel).toWire()
}

private val UNSIGNED = setOf(ReleasePhase.WAITING_FUNDS.wire, ReleasePhase.EXPORT.wire, ReleasePhase.COSIGNING.wire)

/**
 * Web restoredForRun, for the stores a restored trade's first run reads (called by the runtime before anything
 * else runs, while its run record still says `restored`): the party state starts a fresh export/import round
 * ([freshRoundAfterRestore]), both seqs jump past anything the lost device may have sent after the backup, and the
 * trade chat is prepared again (`chatPrepared` cleared: its chat keys were on the lost device, never in a backup). The
 * party and signals entries are written first and the record's `restored` mark is cleared last, so a crash in
 * between applies the round again (one more attempt and gap: harmless), never resumes from the saved nonces.
 * Returns the run record to run with.
 */
fun restoredForRun(vault: SignalsVault, rec: EscrowRunRecord): EscrowRunRecord {
    val code = rec.code
    val partyKey = BackupKeys.party(code)
    vault.read(partyKey)?.let { vault.write(partyKey, freshRoundAfterRestore(it, ChatProtocolV2.channelFor(code, "escrow"))) }
        ?: check(!vault.contains(partyKey)) { "party state unreadable" }
    val signalsChannel = ChatProtocolV2.channelFor(code, "signals")
    val signals = SignalsStateStore(vault)
    if (vault.contains(BackupKeys.signals(code))) {
        val s = signals.load(signalsChannel)
        signals.save(s.copy(seq = s.seq + RESTORE_SEQ_GAP))
    }
    val out = rec.copy(restored = false, chatPrepared = false)
    EscrowRunStore(vault).save(out)
    return out
}

/** Web restoreInto's answer. */
enum class RestoreResult { RESTORED, EXISTS, PASSWORD_DIFFERS }

/**
 * Stores a read backup on this device, as the worker's restoreInto: never over a trade this device already holds
 * (`exists`: its confirmed trade is the one entry a resumable trade always has). The wallet password: adopted when
 * this device has none yet, kept when it is the same; another one already here is [RestoreResult.PASSWORD_DIFFERS]
 * and nothing is written (the saved wallet would never open under it; fail closed). The confirmed trade is written
 * last, so a restore cut short is never a trade the runtime opens, and a retry writes it whole.
 */
fun restoreInto(vault: SignalsVault, passwords: NativeWalletPasswords?, content: EscrowBackupContent): RestoreResult {
    val c = readBackup("$BACKUP_HEADER\n${content.body()}\n") // whole, or bad-backup
    val code = c.code
    if (vault.contains(BackupKeys.confirmed(code))) return RestoreResult.EXISTS
    if (c.walletPassword != null && c.party != null) {
        if (passwords == null || !passwords.adopt(c.walletPassword)) return RestoreResult.PASSWORD_DIFFERS
    }
    c.party?.let { vault.write(BackupKeys.party(code), it) }
    c.signals?.let { vault.write(BackupKeys.signals(code), it) }
    c.local?.let { vault.write(BackupKeys.local(code), it) }
    // The run record as the backup holds it (readBackup checked it with the store's own parser), marked restored.
    val rec = Json.decodeFromString(EscrowRunRecord.serializer(), c.run)
    EscrowRunStore(vault).save(rec.copy(restored = true))
    vault.write(BackupKeys.confirmed(code), c.confirmed)
    return RestoreResult.RESTORED
}

/**
 * What the uploader backs up for [code]: each store's entry as stored, as a resume would read it; null when the
 * trade has no run record or no confirmed trade (nothing to resume), or [skipClosed] and the run saw the trade closed.
 */
fun storedBackupContent(vault: SignalsVault, passwordVault: NativeWalletPasswordVault?, code: String, skipClosed: Boolean = false): EscrowBackupContent? {
    val c = normalizeTradeCode(code) ?: return null
    val run = vault.read(BackupKeys.run(c)) ?: return null
    val confirmed = vault.read(BackupKeys.confirmed(c)) ?: return null
    val role = runCatching { Json { ignoreUnknownKeys = false }.decodeFromString(EscrowRunRecord.serializer(), run) }.getOrNull() ?: return null
    if (skipClosed && role.closedSeenAt != null) return null
    return EscrowBackupContent(
        code = c,
        role = role.role,
        run = run,
        confirmed = confirmed,
        local = vault.read(BackupKeys.local(c)),
        party = vault.read(BackupKeys.party(c)),
        signals = vault.read(BackupKeys.signals(c)),
        walletPassword = passwordVault?.read(NATIVE_WALLET_PASSWORD_KEY),
    )
}

/** A vault in memory: the stores' parsers run over it to check a backup's parts. */
internal class MemoryBackupVault : SignalsVault, LocalEscrowVault {
    private val m = HashMap<String, String>()
    override fun read(key: String): String? = m[key]
    override fun contains(key: String): Boolean = key in m
    override fun write(key: String, value: String) {
        m[key] = value
    }
    override fun erase(key: String): Boolean = m.remove(key).let { true }
    override fun toString(): String = "MemoryBackupVault"
}
