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
import org.bouncycastle.bcpg.HashAlgorithmTags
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
import org.bouncycastle.openpgp.operator.bc.BcPGPContentVerifierBuilderProvider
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
 * The key of [ring] to encrypt to (openpgp.js getEncryptionKey): only what the primary key itself signed counts.
 * The API serves the ring, so anything in it the primary did not sign (a subkey appended by the server, a binding
 * or a flag in an unverified signature, a revocation nobody checked) is ignored, never trusted (security review B1).
 *  - The primary needs a self-signature that verifies (a user ID certification or a direct-key signature) and no
 *    verified key revocation; its expiry and key flags come from its newest verified self-signature.
 *  - A subkey counts only with a binding signature by the primary that verifies over it, and no verified subkey
 *    revocation; its expiry and key flags come from its newest verified binding, which must flag it for encryption.
 * The newest such subkey is used, else the primary when its own self-signature flags it for encryption. Null when
 * none: no backup (fail closed).
 */
private fun encryptionKey(ring: PGPPublicKeyRing, now: Long): PGPPublicKey? {
    val primary = ring.publicKey
    val self = newestSelfSignature(primary, now) ?: return null
    if (revoked(primary, now) { it.signatureType == PGPSignature.KEY_REVOCATION && verifies(it, primary) { it.verifyCertification(primary) } }) return null
    if (expired(primary, self, now)) return null
    val subkeys = ring.publicKeys.asSequence().filter { it !== primary && it.keyID != primary.keyID }.toList()
    val sub = subkeys.mapNotNull { k ->
        if (!k.isEncryptionKey) return@mapNotNull null
        val binding = k.signatures.asSequence().map { it as PGPSignature }
            .filter { it.signatureType == PGPSignature.SUBKEY_BINDING && strongHash(it) && current(it, now) && verifies(it, primary) { s -> s.verifyCertification(primary, k) } }
            .maxByOrNull { it.creationTime.time } ?: return@mapNotNull null
        if (revoked(k, now) { it.signatureType == PGPSignature.SUBKEY_REVOCATION && verifies(it, primary) { s -> s.verifyCertification(primary, k) } }) return@mapNotNull null
        if (expired(k, binding, now) || !flagsEncrypt(binding, absentMeans = false)) return@mapNotNull null
        k
    }.maxByOrNull { it.creationTime.time }
    if (sub != null) return sub
    return primary.takeIf { it.isEncryptionKey && flagsEncrypt(self, absentMeans = true) }
}

/**
 * The primary's newest self-signature that verifies: a user ID certification, or a direct-key signature. A user ID
 * the primary itself revoked (a verified certification revocation) vouches for nothing (openpgp.js skips it).
 */
private fun newestSelfSignature(primary: PGPPublicKey, now: Long): PGPSignature? {
    val certs = primary.userIDs.asSequence().flatMap { id ->
        val sigs = primary.getSignaturesForID(id)?.asSequence()?.map { it as PGPSignature }.orEmpty().toList()
        val idRevoked = sigs.any {
            it.signatureType == PGPSignature.CERTIFICATION_REVOCATION && it.creationTime.time <= now &&
                verifies(it, primary) { s -> s.verifyCertification(id, primary) }
        }
        if (idRevoked) emptySequence() else sigs.asSequence()
            .filter { it.isCertification && it.signatureType != PGPSignature.CERTIFICATION_REVOCATION && strongHash(it) && current(it, now) && verifies(it, primary) { s -> s.verifyCertification(id, primary) } }
    }
    val direct = primary.getSignaturesOfType(PGPSignature.DIRECT_KEY).asSequence().map { it as PGPSignature }
        .filter { strongHash(it) && current(it, now) && verifies(it, primary) { s -> s.verifyCertification(primary) } }
    return (certs + direct).maxByOrNull { it.creationTime.time }
}

/**
 * Hashes openpgp.js rejects (config.rejectHashAlgorithms, and SHA-1 as its message-signature rule): a self-signature
 * or binding made with one never counts. Revocations are not filtered by this (a weak revocation still revokes).
 */
private val WEAK_HASHES: Set<Int> = setOf(
    HashAlgorithmTags.MD5, HashAlgorithmTags.SHA1, HashAlgorithmTags.RIPEMD160,
    HashAlgorithmTags.MD2, HashAlgorithmTags.TIGER_192, HashAlgorithmTags.HAVAL_5_160,
)

private fun strongHash(sig: PGPSignature): Boolean = sig.hashAlgorithm !in WEAK_HASHES

/** Made by [signer] (issuer key ID) and verifies under it; anything that throws is not verified. */
private fun verifies(sig: PGPSignature, signer: PGPPublicKey, check: (PGPSignature) -> Boolean): Boolean = try {
    sig.keyID == signer.keyID && run {
        sig.init(BcPGPContentVerifierBuilderProvider(), signer)
        check(sig)
    }
} catch (_: Exception) {
    false
}

/** Made by now and not expired itself (its own signature expiration, hashed). */
private fun current(sig: PGPSignature, now: Long): Boolean {
    val made = sig.creationTime.time
    if (made > now) return false
    val life = sig.hashedSubPackets?.signatureExpirationTime ?: 0L
    return life <= 0L || made + life * 1000 > now
}

private fun revoked(k: PGPPublicKey, now: Long, verified: (PGPSignature) -> Boolean): Boolean =
    k.signatures.asSequence().map { it as PGPSignature }.any { it.creationTime.time <= now && verified(it) }

/** The key expiry the verified [sig] gives [k] (hashed key expiration time, seconds after the key's creation). */
private fun expired(k: PGPPublicKey, sig: PGPSignature, now: Long): Boolean {
    val life = sig.hashedSubPackets?.keyExpirationTime ?: 0L
    return life > 0L && k.creationTime.time + life * 1000 <= now
}

/** The verified [sig]'s hashed key flags allow encryption; with no key flags, [absentMeans]. */
private fun flagsEncrypt(sig: PGPSignature, absentMeans: Boolean): Boolean {
    val flags = sig.hashedSubPackets?.keyFlags ?: 0
    if (flags == 0) return absentMeans
    return flags and (KeyFlags.ENCRYPT_COMMS or KeyFlags.ENCRYPT_STORAGE) != 0
}

private fun ByteArray.toHex(): String = joinToString("") { "%02x".format(it) }

/** Each part is what its store would load for this trade (the stores' own parsers, over an in-memory vault). */
private fun wholeContent(c: EscrowBackupContent): Boolean {
    val code = normalizeTradeCode(c.code) ?: return false
    if (code != c.code || (c.role != "buyer" && c.role != "seller")) return false
    if (c.walletPassword != null && !PASSWORD.matches(c.walletPassword)) return false
    // Web makeBackup refuses a backup without the wallet password: a party's saved wallet opens only with it (the
    // native wallets are sealed under the device's one password), so a party without it restores nothing usable.
    if (c.party != null && c.walletPassword == null) return false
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
    val out = rec.copy(restored = false, chatPrepared = false, restoredKeysOnly = vault.contains(partyKey))
    EscrowRunStore(vault).save(out)
    return out
}

/**
 * Whether [code]'s stored party state holds its wallet's cache (not the keys alone a backup restores). False for no
 * party state, or one that does not read (the party's own load then refuses it).
 */
fun partyHasCache(vault: SignalsVault, code: String): Boolean = try {
    val wire = vault.read(BackupKeys.party(code))
    wire != null && PartyState.fromWire(wire, ChatProtocolV2.channelFor(code, "escrow")).session.cache.isNotEmpty()
} catch (_: Exception) {
    false
}

/** Web restoreInto's answer. */
enum class RestoreResult { RESTORED, EXISTS, PASSWORD_DIFFERS }

/**
 * Stores a read backup on this device, as the worker's restoreInto: never over a trade this device already holds
 * (`exists`: its confirmed trade is the one entry a resumable trade always has). The wallet password of a backup
 * with a party: adopted when this device has none yet, kept when it is the same; another one already here is
 * [RestoreResult.PASSWORD_DIFFERS] and nothing is written (the saved wallet would never open under it; fail
 * closed). Entries of the trade the backup does not hold are erased, the party is stored with its keys only
 * ([withoutWalletCache]), and the confirmed trade is written last, so a restore cut short is never a trade the
 * runtime opens, and a retry writes it whole.
 */
fun restoreInto(vault: SignalsVault, passwords: NativeWalletPasswords?, content: EscrowBackupContent): RestoreResult {
    val c = readBackup("$BACKUP_HEADER\n${content.body()}\n") // whole, or bad-backup
    val code = c.code
    if (vault.contains(BackupKeys.confirmed(code))) return RestoreResult.EXISTS
    // A backup with a party always carries its wallet password (readBackup: whole). It is adopted, or the restore
    // refused: the party's wallet opens only under it. One without a party has no wallet to open; its password is
    // adopted only when this device has none yet, and never refuses the restore.
    if (c.party != null) {
        if (passwords == null || !passwords.adopt(c.walletPassword!!)) return RestoreResult.PASSWORD_DIFFERS
    } else if (c.walletPassword != null && passwords != null) {
        passwords.adopt(c.walletPassword)
    }
    // Stale entries of this trade the backup does not hold (a forget or an earlier restore cut short) go first, so
    // the restored run never resumes a party, signals or local record that is not the backup's.
    for ((key, part) in listOf(BackupKeys.party(code) to c.party, BackupKeys.signals(code) to c.signals, BackupKeys.local(code) to c.local)) {
        if (part == null && vault.contains(key)) {
            vault.erase(key)
            check(!vault.contains(key)) { "a stale entry of the trade was kept" }
        }
    }
    // The keys only, never the cache (a backup made before the cache was left out still carries one: dropped here).
    c.party?.let { vault.write(BackupKeys.party(code), withoutWalletCache(it, code)) }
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
        party = vault.read(BackupKeys.party(c))?.let { withoutWalletCache(it, c) },
        signals = vault.read(BackupKeys.signals(c)),
        walletPassword = passwordVault?.read(NATIVE_WALLET_PASSWORD_KEY),
    )
}

/**
 * Web store.ts withoutWalletCache: the party state with its wallet's cache left out, the keys only. Every copy that
 * leaves this device carries this, never the cache: a cache can hold multisig nonces this device already used (R26).
 * A wallet opened from its keys scans the chain again (NativeMoneroWalletEngine.resumeMultisigSession, wallet2
 * `load` with no cache) and holds no nonce from before; its key images come back with the fresh export/import round
 * that `restored` asks for. A party state that does not read is returned as it is (the backup's own check then
 * refuses it as `bad-backup`, so it never goes up).
 */
fun withoutWalletCache(partyWire: String, code: String): String = try {
    val st = PartyState.fromWire(partyWire, ChatProtocolV2.channelFor(code, "escrow"))
    st.session = st.session.copy(cache = "")
    st.toWire()
} catch (_: Exception) {
    partyWire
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
