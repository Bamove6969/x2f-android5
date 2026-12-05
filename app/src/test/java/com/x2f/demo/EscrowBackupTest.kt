package com.x2f.demo

import com.x2f.demo.core.crypto.ChatProtocolV2
import com.x2f.demo.core.escrow.BACKUP_HEADER
import com.x2f.demo.core.escrow.BACKUP_MAX_BYTES
import com.x2f.demo.core.escrow.BACKUP_RETRY_MAX_MS
import com.x2f.demo.core.escrow.BACKUP_RETRY_MS
import com.x2f.demo.core.escrow.BackingUpVault
import com.x2f.demo.core.escrow.BackupKey
import com.x2f.demo.core.escrow.ConfirmedDealRecord
import com.x2f.demo.core.escrow.ConfirmedTradeRecord
import com.x2f.demo.core.escrow.EscrowBackupContent
import com.x2f.demo.core.escrow.EscrowBackupException
import com.x2f.demo.core.escrow.EscrowBackupLedgerStore
import com.x2f.demo.core.escrow.EscrowBackupUploadApi
import com.x2f.demo.core.escrow.EscrowBackupUploader
import com.x2f.demo.core.escrow.LocalEscrowStore
import com.x2f.demo.core.escrow.LocalEscrowVault
import com.x2f.demo.core.escrow.NATIVE_WALLET_PASSWORD_KEY
import com.x2f.demo.core.escrow.NativeWalletPasswordVault
import com.x2f.demo.core.escrow.NativeWalletPasswords
import com.x2f.demo.core.escrow.PartyState
import com.x2f.demo.core.escrow.PartyStateStore
import com.x2f.demo.core.escrow.RESTORE_SEQ_GAP
import com.x2f.demo.core.escrow.RestoreResult
import com.x2f.demo.core.escrow.SignalsState
import com.x2f.demo.core.escrow.SignalsStateStore
import com.x2f.demo.core.escrow.SignalsVault
import com.x2f.demo.core.escrow.freshRoundAfterRestore
import com.x2f.demo.core.escrow.isDeterministicBackupFailure
import com.x2f.demo.core.escrow.makeBackup
import com.x2f.demo.core.escrow.normalFingerprint
import com.x2f.demo.core.escrow.readBackup
import com.x2f.demo.core.escrow.restoreInto
import com.x2f.demo.core.escrow.partyHasCache
import com.x2f.demo.core.escrow.restoredForRun
import com.x2f.demo.core.escrow.storedBackupContent
import com.x2f.demo.core.escrow.withoutWalletCache
import com.x2f.demo.core.network.ApiErrorBody
import com.x2f.demo.core.network.X2fApiError
import com.x2f.demo.core.network.X2fApiException
import com.x2f.demo.core.security.BackupPinVault
import com.x2f.demo.core.security.EscrowBackupLedger
import com.x2f.demo.core.security.EscrowBackupPin
import com.x2f.demo.core.security.fingerprintEnd
import com.x2f.demo.core.security.fingerprintFull
import com.x2f.demo.core.state.EscrowBackupDeps
import com.x2f.demo.core.state.EscrowBackupModel
import com.x2f.demo.core.state.EscrowBackupView
import com.x2f.demo.core.state.EscrowRestoreNote
import com.x2f.demo.core.state.EscrowRunRecord
import com.x2f.demo.core.state.EscrowRunStore
import com.x2f.demo.core.state.LocalMarksVault
import com.x2f.demo.core.state.TradeLocalMarks
import java.io.ByteArrayOutputStream
import java.math.BigInteger
import java.security.SecureRandom
import java.util.Date
import kotlin.time.Duration.Companion.minutes
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import org.bouncycastle.bcpg.ArmoredOutputStream
import org.bouncycastle.bcpg.HashAlgorithmTags
import org.bouncycastle.bcpg.PublicSubkeyPacket
import org.bouncycastle.bcpg.sig.KeyFlags
import org.bouncycastle.crypto.generators.RSAKeyPairGenerator
import org.bouncycastle.crypto.params.RSAKeyGenerationParameters
import org.bouncycastle.openpgp.PGPEncryptedDataList
import org.bouncycastle.openpgp.PGPKeyRingGenerator
import org.bouncycastle.openpgp.PGPLiteralData
import org.bouncycastle.openpgp.PGPPublicKey
import org.bouncycastle.openpgp.PGPPublicKeyEncryptedData
import org.bouncycastle.openpgp.PGPPublicKeyRing
import org.bouncycastle.openpgp.PGPSecretKeyRing
import org.bouncycastle.openpgp.PGPSignature
import org.bouncycastle.openpgp.PGPSignatureGenerator
import org.bouncycastle.openpgp.PGPSignatureSubpacketGenerator
import org.bouncycastle.openpgp.PGPUtil
import org.bouncycastle.openpgp.bc.BcPGPObjectFactory
import org.bouncycastle.openpgp.operator.bc.BcKeyFingerprintCalculator
import org.bouncycastle.openpgp.operator.bc.BcPGPContentSignerBuilder
import org.bouncycastle.openpgp.operator.bc.BcPGPDigestCalculatorProvider
import org.bouncycastle.openpgp.operator.bc.BcPGPKeyPair
import org.bouncycastle.openpgp.operator.bc.BcPublicKeyDataDecryptorFactory
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test

/**
 * The escrow-key backup (web apps/web/src/escrow/backup.ts, backupPin.ts, packages/escrow/src/restore.ts,
 * screens/settings/EscrowBackup.tsx): encrypted only to the pinned key, read back only whole, restored never over a
 * held trade or under another wallet password, resumed only after a fresh export/import round.
 */
@OptIn(ExperimentalCoroutinesApi::class)
class EscrowBackupTest {
    private class Vault : SignalsVault, LocalEscrowVault, NativeWalletPasswordVault, BackupPinVault {
        val values = LinkedHashMap<String, String>()
        val writes = mutableListOf<String>()
        override fun read(key: String): String? = values[key]
        override fun contains(key: String): Boolean = key in values
        override fun write(key: String, value: String) {
            values[key] = value
            writes += key
        }
        override fun erase(key: String): Boolean = values.remove(key).let { true }
        var keepRemoved = false
        override fun remove(key: String) {
            if (!keepRemoved) values.remove(key)
        }
    }

    private val vectors = Json.parseToJsonElement(javaClass.classLoader!!.getResourceAsStream("restore-vectors.json")!!.bufferedReader().use { it.readText() }).jsonObject
    private val code = "ABCD-EFGH-JKMN-PQRS"
    private val escrowChannel = ChatProtocolV2.channelFor(code, "escrow")
    private val signalsChannel = ChatProtocolV2.channelFor(code, "signals")
    private val cases = vectors.getValue("cases").jsonArray.map { it.jsonObject }
    private val party = cases.first { (Json.parseToJsonElement(it.getValue("state").jsonPrimitive.content).jsonObject["release"] as? JsonObject)?.get("phase")?.jsonPrimitive?.content == "export" }
        .getValue("state").jsonPrimitive.content
    private val password = "ab".repeat(32)

    private fun runRecord(role: String = "seller", c: String = code) = EscrowRunRecord(
        code = c, role = role, identitySeed = "c2VlZA==", identityCreatedAt = 1, sizeAtomic = "1000", registered = true,
    )

    private fun confirmed(role: String = "seller", c: String = code) = ConfirmedTradeRecord(
        code = c, role = role, ownAddress = "4OwnAddress", deal = ConfirmedDealRecord("seller", "1000", "USD", "15000", "15000"),
    )

    /** A device holding one trade in its stores, as the runtime and the trade start wrote them. */
    private fun device(role: String = "seller", withParty: Boolean = true, pw: String? = password): Vault {
        val v = Vault()
        EscrowRunStore(v).save(runRecord(role))
        runBlocking { LocalEscrowStore(v, kotlinx.coroutines.Dispatchers.Unconfined).putConfirmed(confirmed(role)) }
        if (withParty) v.write(PartyStateStore.KEY_PREFIX + escrowChannel, party)
        SignalsStateStore(v).save(SignalsState.new(signalsChannel).copy(seq = 7))
        pw?.let { v.write(NATIVE_WALLET_PASSWORD_KEY, it) }
        return v
    }

    private fun content(v: Vault = device()) = storedBackupContent(v, v, code)!!

    private fun backupCode(block: () -> Unit): String {
        try {
            block()
        } catch (e: EscrowBackupException) {
            return e.code
        }
        fail("expected a backup error")
        throw AssertionError()
    }

    // ── PGP ─────────────────────────────────────────────────────────

    private class Ring(
        val secret: PGPSecretKeyRing,
        val publicRing: PGPPublicKeyRing,
        val publicArmored: String,
        val secretArmored: String,
        val primary: BcPGPKeyPair,
    ) {
        val fingerprint: String = secret.publicKey.fingerprint.joinToString("") { "%02x".format(it) }
        val subkey: PGPPublicKey get() = publicRing.publicKeys.asSequence().first { it.keyID != publicRing.publicKey.keyID }
    }

    private companion object {
        fun ring(created: Date = Date(), expiresSeconds: Long = 0, encryptFlag: Boolean = true, subExpiresSeconds: Long = 0, subFlags: Boolean = true, hash: Int = HashAlgorithmTags.SHA256): Ring {
            val kpg = RSAKeyPairGenerator().apply { init(RSAKeyGenerationParameters(BigInteger.valueOf(0x10001), SecureRandom(), 2048, 12)) }
            val primary = BcPGPKeyPair(PGPPublicKey.RSA_GENERAL, kpg.generateKeyPair(), created)
            val sub = BcPGPKeyPair(PGPPublicKey.RSA_GENERAL, kpg.generateKeyPair(), created)
            val primaryAttrs = PGPSignatureSubpacketGenerator().apply {
                setSignatureCreationTime(false, created)
                setKeyFlags(false, KeyFlags.SIGN_DATA or KeyFlags.CERTIFY_OTHER)
                if (expiresSeconds > 0) setKeyExpirationTime(false, expiresSeconds)
            }
            val subAttrs = PGPSignatureSubpacketGenerator().apply {
                setSignatureCreationTime(false, created)
                if (subFlags) setKeyFlags(false, if (encryptFlag) KeyFlags.ENCRYPT_COMMS or KeyFlags.ENCRYPT_STORAGE else KeyFlags.SIGN_DATA)
                if (subExpiresSeconds > 0) setKeyExpirationTime(false, subExpiresSeconds)
            }
            val sha1 = BcPGPDigestCalculatorProvider().get(HashAlgorithmTags.SHA1)
            val gen = PGPKeyRingGenerator(
                PGPSignature.POSITIVE_CERTIFICATION, primary, "backup test <t@example.org>", sha1, primaryAttrs.generate(), null,
                BcPGPContentSignerBuilder(primary.publicKey.algorithm, hash), null,
            )
            gen.addSubKey(sub, subAttrs.generate(), null)
            fun armor(write: (java.io.OutputStream) -> Unit): String = ByteArrayOutputStream().also { o -> ArmoredOutputStream(o).use(write) }.toString("US-ASCII")
            val secret = gen.generateSecretKeyRing()
            val pub = gen.generatePublicKeyRing()
            return Ring(secret, pub, armored(pub), armor { secret.encode(it) }, primary)
        }

        fun armored(r: PGPPublicKeyRing): String = ByteArrayOutputStream().also { o -> ArmoredOutputStream(o).use { r.encode(it) } }.toString("US-ASCII")

        /** A revocation of [target] (the primary itself, or one of its subkeys) made by [by]'s primary. */
        fun revocation(by: Ring, owner: PGPPublicKey, target: PGPPublicKey): PGPSignature {
            val g = PGPSignatureGenerator(BcPGPContentSignerBuilder(by.primary.publicKey.algorithm, HashAlgorithmTags.SHA256), by.primary.publicKey)
            val subkey = target.keyID != owner.keyID
            g.init(if (subkey) PGPSignature.SUBKEY_REVOCATION else PGPSignature.KEY_REVOCATION, by.primary.privateKey)
            return if (subkey) g.generateCertification(owner, target) else g.generateCertification(target)
        }

        val key: Ring by lazy { ring() }
        val other: Ring by lazy { ring() }
    }

    /** What the user's own PGP tool does: decrypts with the private key, integrity checked, not compressed. */
    private fun decrypt(armored: String, r: Ring): String {
        val list = BcPGPObjectFactory(PGPUtil.getDecoderStream(armored.byteInputStream())).nextObject() as PGPEncryptedDataList
        val ped = list.encryptedDataObjects.next() as PGPPublicKeyEncryptedData
        val clear = ped.getDataStream(BcPublicKeyDataDecryptorFactory(r.secret.getSecretKey(ped.keyID).extractPrivateKey(null)))
        val lit = BcPGPObjectFactory(clear).nextObject()
        assertTrue("not compressed (web review nit 5)", lit is PGPLiteralData)
        val text = (lit as PGPLiteralData).inputStream.readBytes().toString(Charsets.UTF_8)
        assertTrue(ped.isIntegrityProtected && ped.verify())
        return text
    }

    @Test
    fun aBackupDecryptsWithThePinnedKeyAndReadsBackWhole() {
        val c = content()
        val armored = makeBackup(c, key.publicArmored, key.fingerprint.uppercase())
        assertTrue(armored.trim().startsWith("-----BEGIN PGP MESSAGE-----") && armored.trim().endsWith("-----END PGP MESSAGE-----"))
        assertTrue("armor only: printable ASCII and line breaks", armored.all { it == '\n' || it == '\r' || it.code in 0x20..0x7e })
        assertFalse("no plaintext in the ciphertext", armored.contains(password) || armored.contains(BACKUP_HEADER))
        val plain = decrypt(armored, key)
        assertTrue(plain.startsWith("$BACKUP_HEADER\n"))
        assertEquals(c, readBackup(plain))
        assertEquals(c, readBackup(plain.replace("\n", "\r\n") + "\n\n"))
    }

    @Test
    fun onlyThePinnedKeyIsEncryptedTo() {
        val c = content()
        // The API served another key than the one pinned: never encrypted to it.
        assertEquals(EscrowBackupException.WRONG_KEY, backupCode { makeBackup(c, other.publicArmored, key.fingerprint) })
        assertEquals(EscrowBackupException.WRONG_KEY, backupCode { makeBackup(c, key.publicArmored, "not-a-fingerprint") })
        assertEquals(EscrowBackupException.WRONG_KEY, backupCode { makeBackup(c, key.publicArmored, key.fingerprint.dropLast(1)) })
        // A private key, a key that cannot encrypt, an expired one, or text that is no key: bad-key.
        assertEquals(EscrowBackupException.BAD_KEY, backupCode { makeBackup(c, key.secretArmored, key.fingerprint) })
        assertEquals(EscrowBackupException.BAD_KEY, backupCode { makeBackup(c, "-----BEGIN PGP PUBLIC KEY BLOCK-----\n\nAAAA\n-----END PGP PUBLIC KEY BLOCK-----", key.fingerprint) })
        assertEquals(EscrowBackupException.BAD_KEY, backupCode { makeBackup(c, key.publicArmored + "\n" + other.publicArmored, key.fingerprint) })
        val signOnly = ring(encryptFlag = false)
        assertEquals(EscrowBackupException.BAD_KEY, backupCode { makeBackup(c, signOnly.publicArmored, signOnly.fingerprint) })
        val expired = ring(created = Date(System.currentTimeMillis() - 3 * 86_400_000L), expiresSeconds = 86_400)
        assertEquals(EscrowBackupException.BAD_KEY, backupCode { makeBackup(c, expired.publicArmored, expired.fingerprint) })
        assertNotNull(makeBackup(c, expired.publicArmored, expired.fingerprint, now = System.currentTimeMillis() - 5 * 43_200_000L))
    }

    /** The one key the backup was encrypted to. */
    private fun recipient(armored: String): Long {
        val list = BcPGPObjectFactory(PGPUtil.getDecoderStream(armored.byteInputStream())).nextObject() as PGPEncryptedDataList
        assertEquals("one recipient only", 1, list.size())
        return (list.encryptedDataObjects.next() as PGPPublicKeyEncryptedData).keyID
    }

    @Test
    fun aSubkeyThePrimaryNeverSignedIsNeverEncryptedTo() {
        // Security review B1: the server appends its own encryption subkey (bound by ITS primary) to the user's ring.
        val c = content()
        val victim = ring()
        val attacker = ring()
        val forged = PGPPublicKeyRing.insertPublicKey(victim.publicRing, attacker.subkey)
        assertEquals(victim.subkey.keyID, recipient(makeBackup(c, armored(forged), victim.fingerprint)))
        // A user whose own key cannot encrypt: the appended subkey makes it no more usable.
        val signOnly = ring(encryptFlag = false)
        assertEquals(EscrowBackupException.BAD_KEY, backupCode { makeBackup(c, armored(PGPPublicKeyRing.insertPublicKey(signOnly.publicRing, attacker.subkey)), signOnly.fingerprint) })
        // A subkey with no signature at all.
        val bare = PGPPublicKey(PublicSubkeyPacket(PGPPublicKey.RSA_GENERAL, Date(), attacker.subkey.publicKeyPacket.key), BcKeyFingerprintCalculator())
        assertEquals(EscrowBackupException.BAD_KEY, backupCode { makeBackup(c, armored(PGPPublicKeyRing.insertPublicKey(signOnly.publicRing, bare)), signOnly.fingerprint) })
        // The user's own encryption subkey, but its binding replaced by one the attacker's primary made.
        val rebound = victim.subkey.signatures.asSequence().fold(victim.subkey) { k, sig -> PGPPublicKey.removeCertification(k, sig as PGPSignature) ?: k }
        val g = PGPSignatureGenerator(BcPGPContentSignerBuilder(attacker.primary.publicKey.algorithm, HashAlgorithmTags.SHA256), attacker.primary.publicKey)
        g.init(PGPSignature.SUBKEY_BINDING, attacker.primary.privateKey)
        g.setHashedSubpackets(PGPSignatureSubpacketGenerator().apply { setKeyFlags(false, KeyFlags.ENCRYPT_COMMS or KeyFlags.ENCRYPT_STORAGE) }.generate())
        val fakeBinding = PGPPublicKey.addCertification(rebound, g.generateCertification(victim.publicRing.publicKey, rebound))
        val signOnlyWithFake = PGPPublicKeyRing.insertPublicKey(signOnly.publicRing, fakeBinding)
        assertEquals(EscrowBackupException.BAD_KEY, backupCode { makeBackup(c, armored(signOnlyWithFake), signOnly.fingerprint) })
    }

    @Test
    fun anExpiredOrRevokedSubkeyIsNeverEncryptedTo() {
        val c = content()
        val day = 86_400_000L
        val subExpired = ring(created = Date(System.currentTimeMillis() - 3 * day), subExpiresSeconds = 86_400)
        assertEquals(EscrowBackupException.BAD_KEY, backupCode { makeBackup(c, subExpired.publicArmored, subExpired.fingerprint) })
        assertEquals(subExpired.subkey.keyID, recipient(makeBackup(c, subExpired.publicArmored, subExpired.fingerprint, now = System.currentTimeMillis() - 5 * day / 2)))

        val k = ring()
        val revokedSub = PGPPublicKey.addCertification(k.subkey, revocation(k, k.publicRing.publicKey, k.subkey))
        assertEquals(EscrowBackupException.BAD_KEY, backupCode { makeBackup(c, armored(PGPPublicKeyRing.insertPublicKey(k.publicRing, revokedSub)), k.fingerprint) })
        val revokedPrimary = PGPPublicKey.addCertification(k.publicRing.publicKey, revocation(k, k.publicRing.publicKey, k.publicRing.publicKey))
        assertEquals(EscrowBackupException.BAD_KEY, backupCode { makeBackup(c, armored(PGPPublicKeyRing.insertPublicKey(k.publicRing, revokedPrimary)), k.fingerprint) })
        // A revocation the key's own primary did not make revokes nothing (the server cannot stop backups this way either).
        val attacker = ring()
        val fakeSubRevocation = PGPPublicKey.addCertification(k.subkey, revocation(attacker, k.publicRing.publicKey, k.subkey))
        assertEquals(k.subkey.keyID, recipient(makeBackup(c, armored(PGPPublicKeyRing.insertPublicKey(k.publicRing, fakeSubRevocation)), k.fingerprint)))
    }

    @Test
    fun aPrimaryWithNoValidSelfSignatureIsBadKey() {
        val c = content()
        val k = ring()
        // Every user ID certification stripped: nothing the primary signed vouches for the ring.
        val p = k.publicRing.publicKey
        val stripped = p.userIDs.asSequence().toList().fold(p) { acc, id -> PGPPublicKey.removeCertification(acc, id) ?: acc }
        assertEquals(EscrowBackupException.BAD_KEY, backupCode { makeBackup(c, armored(PGPPublicKeyRing.insertPublicKey(k.publicRing, stripped)), k.fingerprint) })
        // A user ID certification another key made in the primary's place vouches for nothing either.
        val attacker = ring()
        val id = p.userIDs.next()
        val g = PGPSignatureGenerator(BcPGPContentSignerBuilder(attacker.primary.publicKey.algorithm, HashAlgorithmTags.SHA256), attacker.primary.publicKey)
        g.init(PGPSignature.POSITIVE_CERTIFICATION, attacker.primary.privateKey)
        val forgedSelf = PGPPublicKey.addCertification(stripped, id, g.generateCertification(id, stripped))
        assertEquals(EscrowBackupException.BAD_KEY, backupCode { makeBackup(c, armored(PGPPublicKeyRing.insertPublicKey(k.publicRing, forgedSelf)), k.fingerprint) })
    }

    /** [k]'s subkey with its binding replaced by one [k]'s own primary made with [hash]. */
    private fun rebound(k: Ring, hash: Int): PGPPublicKeyRing {
        val bare = k.subkey.signatures.asSequence().fold(k.subkey) { acc, sig -> PGPPublicKey.removeCertification(acc, sig as PGPSignature) ?: acc }
        val g = PGPSignatureGenerator(BcPGPContentSignerBuilder(k.primary.publicKey.algorithm, hash), k.primary.publicKey)
        g.init(PGPSignature.SUBKEY_BINDING, k.primary.privateKey)
        g.setHashedSubpackets(PGPSignatureSubpacketGenerator().apply { setSignatureCreationTime(false, Date()); setKeyFlags(false, KeyFlags.ENCRYPT_COMMS or KeyFlags.ENCRYPT_STORAGE) }.generate())
        return PGPPublicKeyRing.insertPublicKey(k.publicRing, PGPPublicKey.addCertification(bare, g.generateCertification(k.publicRing.publicKey, bare)))
    }

    /** [k]'s primary with its user ID certification replaced by one it made itself with [hash]. */
    private fun recertified(k: Ring, hash: Int): PGPPublicKeyRing {
        val p = k.publicRing.publicKey
        val id = p.userIDs.next()
        val stripped = PGPPublicKey.removeCertification(p, id) ?: p
        val g = PGPSignatureGenerator(BcPGPContentSignerBuilder(k.primary.publicKey.algorithm, hash), k.primary.publicKey)
        g.init(PGPSignature.POSITIVE_CERTIFICATION, k.primary.privateKey)
        g.setHashedSubpackets(PGPSignatureSubpacketGenerator().apply { setSignatureCreationTime(false, Date()); setKeyFlags(false, KeyFlags.SIGN_DATA or KeyFlags.CERTIFY_OTHER) }.generate())
        return PGPPublicKeyRing.insertPublicKey(k.publicRing, PGPPublicKey.addCertification(stripped, id, g.generateCertification(id, stripped)))
    }

    @Test
    fun aWeakHashNeverVouchesForAKey() {
        // N1 (openpgp.js rejectHashAlgorithms): MD5, RIPEMD-160 and SHA-1 self-signatures and bindings count for nothing.
        val c = content()
        val k = ring()
        for (weak in listOf(HashAlgorithmTags.MD5, HashAlgorithmTags.RIPEMD160, HashAlgorithmTags.SHA1)) {
            assertEquals("binding $weak", EscrowBackupException.BAD_KEY, backupCode { makeBackup(c, armored(rebound(k, weak)), k.fingerprint) })
            assertEquals("self-signature $weak", EscrowBackupException.BAD_KEY, backupCode { makeBackup(c, armored(recertified(k, weak)), k.fingerprint) })
        }
        val weakRing = ring(hash = HashAlgorithmTags.SHA1)
        assertEquals(EscrowBackupException.BAD_KEY, backupCode { makeBackup(c, weakRing.publicArmored, weakRing.fingerprint) })
        // The same rebuilt with SHA-256 or SHA-512: used.
        for (strong in listOf(HashAlgorithmTags.SHA256, HashAlgorithmTags.SHA512)) {
            assertEquals(k.subkey.keyID, recipient(makeBackup(c, armored(rebound(k, strong)), k.fingerprint)))
            assertEquals(k.subkey.keyID, recipient(makeBackup(c, armored(recertified(k, strong)), k.fingerprint)))
        }
    }

    @Test
    fun aWeakDirectKeySignatureVouchesForNothing() {
        // N1 for a primary whose only self-signature is a direct-key one (no user ID certification).
        val c = content()
        val k = ring()
        val p = k.publicRing.publicKey
        val stripped = p.userIDs.asSequence().toList().fold(p) { acc, id -> PGPPublicKey.removeCertification(acc, id) ?: acc }
        fun direct(hash: Int): PGPPublicKeyRing {
            val g = PGPSignatureGenerator(BcPGPContentSignerBuilder(k.primary.publicKey.algorithm, hash), k.primary.publicKey)
            g.init(PGPSignature.DIRECT_KEY, k.primary.privateKey)
            g.setHashedSubpackets(PGPSignatureSubpacketGenerator().apply { setSignatureCreationTime(false, Date()) }.generate())
            return PGPPublicKeyRing.insertPublicKey(k.publicRing, PGPPublicKey.addCertification(stripped, g.generateCertification(stripped)))
        }
        assertEquals(k.subkey.keyID, recipient(makeBackup(c, armored(direct(HashAlgorithmTags.SHA256)), k.fingerprint)))
        assertEquals(EscrowBackupException.BAD_KEY, backupCode { makeBackup(c, armored(direct(HashAlgorithmTags.SHA1)), k.fingerprint) })
    }

    @Test
    fun aSelfSignatureOfARevokedUserIdVouchesForNothing() {
        // N2: the primary revoked its only user ID; its certification of that ID no longer counts.
        val c = content()
        val k = ring()
        val p = k.publicRing.publicKey
        val id = p.userIDs.next()
        fun revokedBy(by: Ring): PGPPublicKeyRing {
            val g = PGPSignatureGenerator(BcPGPContentSignerBuilder(by.primary.publicKey.algorithm, HashAlgorithmTags.SHA256), by.primary.publicKey)
            g.init(PGPSignature.CERTIFICATION_REVOCATION, by.primary.privateKey)
            return PGPPublicKeyRing.insertPublicKey(k.publicRing, PGPPublicKey.addCertification(p, id, g.generateCertification(id, p)))
        }
        assertEquals(EscrowBackupException.BAD_KEY, backupCode { makeBackup(c, armored(revokedBy(k)), k.fingerprint) })
        // A revocation another key made revokes nothing.
        assertEquals(k.subkey.keyID, recipient(makeBackup(c, armored(revokedBy(other)), k.fingerprint)))
    }

    @Test
    fun aSubkeyBindingWithNoKeyFlagsIsNotForEncryption() {
        // Stricter than openpgp.js (which reads no flags as any use): only a binding that says "encrypt" counts.
        val noFlags = ring(subFlags = false)
        assertEquals(EscrowBackupException.BAD_KEY, backupCode { makeBackup(content(), noFlags.publicArmored, noFlags.fingerprint) })
    }

    @Test
    fun aBackupAboveTheApisLimitIsTooLarge() {
        val big = com.x2f.demo.core.security.canonicalJson(JsonObject(Json.parseToJsonElement(party).jsonObject.toMutableMap().also { m ->
            val s = m.getValue("session").jsonObject
            // The keys go in a backup (the cache never does): a party whose keys alone pass the API's limit.
            m["session"] = JsonObject(s + ("keys" to JsonPrimitive("A".repeat(BACKUP_MAX_BYTES))))
        }))
        val v = device().also { it.write(PartyStateStore.KEY_PREFIX + escrowChannel, PartyState.fromWire(big, escrowChannel).toWire()) }
        assertEquals(EscrowBackupException.TOO_LARGE, backupCode { makeBackup(content(v), key.publicArmored, key.fingerprint) })
    }

    // ── readBackup ──────────────────────────────────────────────────

    @Test
    fun onlyAWholeBackupReadsBack() {
        val body = content().body()
        fun bad(text: String) = assertEquals(text.take(60), EscrowBackupException.BAD_BACKUP, backupCode { readBackup(text) })
        fun edited(change: (MutableMap<String, kotlinx.serialization.json.JsonElement>) -> Unit) =
            "$BACKUP_HEADER\n" + JsonObject(Json.parseToJsonElement(body).jsonObject.toMutableMap().also(change)).toString()
        bad(body)
        bad("X2F escrow backup v1\n$body") // a web backup's header
        bad("$BACKUP_HEADER\n")
        bad("$BACKUP_HEADER\n[$body]")
        bad("$BACKUP_HEADER\n" + "[".repeat(200) + "]".repeat(200))
        bad(edited { it["extra"] = JsonPrimitive(1) })
        bad(edited { it.remove("signals") })
        bad(edited { it["v"] = JsonPrimitive(2) })
        bad(edited { it["v"] = JsonPrimitive("1") })
        bad(edited { it["role"] = JsonPrimitive("buyer") }) // the records say seller
        bad(edited { it["role"] = JsonPrimitive("mod") })
        bad(edited { it["code"] = JsonPrimitive("abcd-efgh-jkmn-pqrs") }) // not normalised
        bad(edited { it["code"] = JsonPrimitive("ZZZZ-EFGH-JKMN-PQRS") }) // another trade than its records
        bad(edited { it["walletPassword"] = JsonPrimitive("AB".repeat(32)) })
        bad(edited { it["walletPassword"] = JsonPrimitive(1) })
        bad(edited { it["run"] = JsonPrimitive("{}") })
        bad(edited { it["run"] = JsonPrimitive(Json.encodeToString(EscrowRunRecord.serializer(), runRecord(c = "ZZZZ-EFGH-JKMN-PQRS"))) })
        bad(edited { it["confirmed"] = JsonPrimitive(Json.encodeToString(ConfirmedTradeRecord.serializer(), confirmed(role = "buyer"))) })
        bad(edited { it["party"] = JsonPrimitive(party.replace("\"seq\":", "\"seq\":\"")) })
        bad(edited { it["signals"] = JsonPrimitive(SignalsState.new("ZZZZ-ZZZZ-ZZZZ-ZZZZ").toWire()) })
        // A party without its wallet password restores nothing that opens (web makeBackup refuses it too).
        bad(edited { it["walletPassword"] = kotlinx.serialization.json.JsonNull })
        // Optional parts may be absent (no party yet, no native wallet).
        val none = edited { it["party"] = kotlinx.serialization.json.JsonNull; it["walletPassword"] = kotlinx.serialization.json.JsonNull }
        assertNull(readBackup(none).party)
    }

    // ── freshRoundAfterRestore (vectors from the web's own function) ──────────

    @Test
    fun theFreshRoundMatchesTheWebForEveryPhase() {
        assertEquals(escrowChannel, vectors.getValue("channel").jsonPrimitive.content)
        assertEquals(RESTORE_SEQ_GAP, vectors.getValue("gap").jsonPrimitive.content.toLong())
        val phases = mutableSetOf<String>()
        for (c in cases) {
            val state = c.getValue("state").jsonPrimitive.content
            val fresh = freshRoundAfterRestore(state, escrowChannel)
            assertEquals(c.getValue("fresh"), Json.parseToJsonElement(fresh))
            assertEquals("the store's canonical form", fresh, PartyState.fromWire(fresh, escrowChannel).toWire())
            ((Json.parseToJsonElement(state).jsonObject["release"] as? JsonObject)?.get("phase")?.jsonPrimitive?.content)?.let { phases += it }
        }
        assertTrue(phases.containsAll(listOf("waiting-funds", "export", "cosigning", "built", "signed", "done")))
    }

    @Test
    fun aReleaseOutOfAttemptsIsExhausted() {
        val s = Json.parseToJsonElement(party).jsonObject
        val rel = s.getValue("release").jsonObject
        val at20 = com.x2f.demo.core.security.canonicalJson(JsonObject(s + ("release" to JsonObject(rel + ("attempt" to JsonPrimitive(20))))))
        val fresh = Json.parseToJsonElement(freshRoundAfterRestore(PartyState.fromWire(at20, escrowChannel).toWire(), escrowChannel)).jsonObject.getValue("release").jsonObject
        assertEquals("exhausted", fresh.getValue("phase").jsonPrimitive.content)
        assertEquals(21L, fresh.getValue("attempt").jsonPrimitive.content.toLong())
    }

    // ── restore ─────────────────────────────────────────────────────

    @Test
    fun aRestoreStoresEveryPartMarkedRestoredAndTheConfirmedTradeLast() {
        val c = content()
        val fresh = Vault()
        assertEquals(RestoreResult.RESTORED, restoreInto(fresh, NativeWalletPasswords(fresh), c))
        assertEquals("the confirmed trade is written last", LocalEscrowStore.CONFIRMED_KEY_PREFIX + code, fresh.writes.last())
        assertEquals(password, fresh.values[NATIVE_WALLET_PASSWORD_KEY])
        assertEquals(withoutWalletCache(party, code), fresh.values[PartyStateStore.KEY_PREFIX + escrowChannel])
        val rec = EscrowRunStore(fresh).load(code, "seller")!!
        assertTrue(rec.restored)
        assertEquals(runRecord().copy(restored = true), rec)
        // Once there: another restore of the same trade is refused, nothing written.
        val writes = fresh.writes.size
        assertEquals(RestoreResult.EXISTS, restoreInto(fresh, NativeWalletPasswords(fresh), c))
        assertEquals(writes, fresh.writes.size)
    }

    private fun session(partyWire: String) = Json.parseToJsonElement(partyWire).jsonObject.getValue("session").jsonObject

    @Test
    fun aBackupCarriesTheWalletsKeysButNeverItsCache() {
        // R26 (web store.ts withoutWalletCache): a cache can hold multisig nonces this device already used.
        val cache = "Q0FDSEVDQUNIRQ=="
        fun withCache(c: String) = PartyState.fromWire(party, escrowChannel).also { it.session = it.session.copy(cache = c) }.toWire()
        val v = device().also { it.write(PartyStateStore.KEY_PREFIX + escrowChannel, withCache(cache)) }
        val c = content(v)
        assertEquals("", session(c.party!!).getValue("cache").jsonPrimitive.content)
        assertEquals("the keys stay", session(party).getValue("keys"), session(c.party!!).getValue("keys"))
        assertFalse(decrypt(makeBackup(c, key.publicArmored, key.fingerprint), key).contains(cache))
        // Nor in the digest: a save that only changed the cache is no new backup.
        val other = content(device().also { it.write(PartyStateStore.KEY_PREFIX + escrowChannel, withCache("T1RIRVI=")) })
        assertEquals(EscrowBackupUploader.digest("aa".repeat(20), "K", c), EscrowBackupUploader.digest("aa".repeat(20), "K", other))
        // A backup made before the cache was left out: restored with its keys only.
        val old = EscrowBackupContent(c.code, c.role, c.run, c.confirmed, c.local, withCache(cache), c.signals, c.walletPassword)
        val fresh = Vault()
        assertEquals(RestoreResult.RESTORED, restoreInto(fresh, NativeWalletPasswords(fresh), old))
        assertEquals("", session(fresh.values.getValue(PartyStateStore.KEY_PREFIX + escrowChannel)).getValue("cache").jsonPrimitive.content)
    }

    @Test
    fun aBackupWithoutAPartyReplacesTheTradesStaleEntries() {
        val stale = Vault()
        stale.write(PartyStateStore.KEY_PREFIX + escrowChannel, party)
        stale.write(LocalEscrowStore.KEY_PREFIX + code, "{\"stale\":true}")
        stale.write(SignalsStateStore.KEY_PREFIX + signalsChannel, SignalsState.new(signalsChannel).copy(seq = 99).toWire())
        val noParty = content(device(withParty = false))
        assertEquals(RestoreResult.RESTORED, restoreInto(stale, NativeWalletPasswords(stale), noParty))
        assertFalse("a party the backup does not hold is gone", stale.values.containsKey(PartyStateStore.KEY_PREFIX + escrowChannel))
        assertFalse(stale.values.containsKey(LocalEscrowStore.KEY_PREFIX + code))
        assertEquals("the backup's signals", 7L, SignalsStateStore(stale).load(signalsChannel).seq)
        assertEquals("its password is adopted where none is", password, stale.values[NATIVE_WALLET_PASSWORD_KEY])
        // A device that runs other trades keeps its own password; with no wallet to open, the restore goes on.
        val other = Vault().also { it.write(NATIVE_WALLET_PASSWORD_KEY, "cd".repeat(32)) }
        assertEquals(RestoreResult.RESTORED, restoreInto(other, NativeWalletPasswords(other), noParty))
        assertEquals("cd".repeat(32), other.values[NATIVE_WALLET_PASSWORD_KEY])
        // A stale entry that will not go stops the restore before the trade is written.
        val stuck = object : SignalsVault by Vault() {
            val inner = Vault().also { it.write(PartyStateStore.KEY_PREFIX + escrowChannel, party) }
            override fun read(key: String) = inner.read(key)
            override fun contains(key: String) = inner.contains(key)
            override fun write(key: String, value: String) = inner.write(key, value)
            override fun erase(key: String): Boolean = true
        }
        try {
            restoreInto(stuck, null, noParty)
            fail()
        } catch (_: IllegalStateException) {
        }
        assertFalse(stuck.inner.values.containsKey(LocalEscrowStore.CONFIRMED_KEY_PREFIX + code))
    }

    @Test
    fun aRestoreCutShortIsNeverATradeTheRuntimeOpens() {
        // The vault fails on each write in turn: whatever was written before, the confirmed trade never is.
        for (failAt in 1..4) { // party, signals, run record, confirmed trade
            var n = 0
            val v = object : SignalsVault {
                val values = HashMap<String, String>()
                override fun read(key: String): String? = values[key]
                override fun contains(key: String): Boolean = key in values
                override fun write(key: String, value: String) {
                    if (key != NATIVE_WALLET_PASSWORD_KEY && ++n == failAt) throw java.io.IOException("vault")
                    values[key] = value
                }
            }
            val pw = Vault()
            try {
                restoreInto(v, NativeWalletPasswords(pw), content())
                fail("write $failAt should have failed")
            } catch (_: java.io.IOException) {
            }
            assertFalse("cut at write $failAt", v.contains(LocalEscrowStore.CONFIRMED_KEY_PREFIX + code))
            // A retry writes it whole.
            assertEquals(RestoreResult.RESTORED, restoreInto(object : SignalsVault by v {
                override fun write(key: String, value: String) {
                    v.values[key] = value
                }
            }, NativeWalletPasswords(pw), content()))
        }
    }

    @Test
    fun aDeviceWithAnotherWalletPasswordRefusesTheRestore() {
        val here = Vault().also { it.write(NATIVE_WALLET_PASSWORD_KEY, "cd".repeat(32)) }
        assertEquals(RestoreResult.PASSWORD_DIFFERS, restoreInto(here, NativeWalletPasswords(here), content()))
        assertEquals("nothing written", listOf(NATIVE_WALLET_PASSWORD_KEY), here.values.keys.toList())
        assertEquals("cd".repeat(32), here.values[NATIVE_WALLET_PASSWORD_KEY])
        // No passwords at all (no native engine) cannot open a saved wallet either.
        assertEquals(RestoreResult.PASSWORD_DIFFERS, restoreInto(Vault(), null, content()))
        // The same password is accepted; a backup without a wallet needs none.
        val same = Vault().also { it.write(NATIVE_WALLET_PASSWORD_KEY, password) }
        assertEquals(RestoreResult.RESTORED, restoreInto(same, NativeWalletPasswords(same), content()))
        assertEquals(RestoreResult.RESTORED, restoreInto(Vault(), null, content(device(withParty = false, pw = null))))
    }

    @Test
    fun theFirstRunOfARestoredTradeStartsAFreshRoundAndJumpsBothSeqs() {
        val v = Vault()
        restoreInto(v, NativeWalletPasswords(v), content())
        // A backup made after the chat was prepared: its chat keys were on the lost device, so it is prepared again.
        val rec = EscrowRunStore(v).load(code, "seller")!!.copy(chatPrepared = true)
        val out = restoredForRun(v, rec)
        assertFalse(out.restored)
        assertFalse(out.chatPrepared)
        assertFalse(EscrowRunStore(v).load(code, "seller")!!.chatPrepared)
        assertFalse(EscrowRunStore(v).load(code, "seller")!!.restored)
        assertEquals(freshRoundAfterRestore(withoutWalletCache(party, code), escrowChannel), v.values[PartyStateStore.KEY_PREFIX + escrowChannel])
        assertEquals(7 + RESTORE_SEQ_GAP, SignalsStateStore(v).load(signalsChannel).seq)
        // N5: its party's wallet may open from its keys alone, and the record says so.
        assertTrue(out.restoredKeysOnly)
        assertTrue(EscrowRunStore(v).load(code, "seller")!!.restoredKeysOnly)
        assertFalse(partyHasCache(v, code))
        val keys = v.writes.takeLast(3)
        assertEquals("the restored mark is cleared last", EscrowRunStore.KEY_PREFIX + code, keys.last())
    }

    @Test
    fun onlyARestoredPartyMayOpenFromItsKeysAlone() {
        // A restore without a party: nothing to open from keys.
        val v = Vault()
        restoreInto(v, NativeWalletPasswords(v), content(device(withParty = false)))
        assertFalse(restoredForRun(v, EscrowRunStore(v).load(code, "seller")!!).restoredKeysOnly)
        // A record from before this field reads as not restored.
        assertFalse(runRecord().restoredKeysOnly)
        // partyHasCache: a stored cache, none, no party, or a party that does not read.
        val w = device()
        assertTrue("the test vector carries a cache", session(party).getValue("cache").jsonPrimitive.content.isNotEmpty())
        assertTrue(partyHasCache(w, code))
        w.write(PartyStateStore.KEY_PREFIX + escrowChannel, withoutWalletCache(party, code))
        assertFalse(partyHasCache(w, code))
        w.write(PartyStateStore.KEY_PREFIX + escrowChannel, "{")
        assertFalse(partyHasCache(w, code))
        assertFalse(partyHasCache(Vault(), code))
    }

    // ── the uploader ────────────────────────────────────────────────

    private class Api : EscrowBackupUploadApi {
        var keys = listOf(BackupKey("AA".repeat(20), "KEY-A"))
        var keyReads = 0
        val puts = mutableListOf<Triple<String, String, Long>>()
        var fail: Throwable? = null
        var gate: kotlinx.coroutines.CompletableDeferred<Unit>? = null
        override suspend fun backupKeys(): List<BackupKey> = keys.also { keyReads++ }
        var attempts = 0
        override suspend fun putBackup(code: String, armored: String, version: Long) {
            attempts++
            gate?.await()
            fail?.let { throw it }
            puts += Triple(code, armored, version)
        }
    }

    private class Ledger : EscrowBackupLedgerStore {
        val m = HashMap<String, String>()
        var saved: Set<String> = emptySet()
        var saves = 0
        override fun last(code: String): String? = m[code]
        override fun mark(code: String, digest: String) {
            m[code] = digest
        }
        override fun failed(): Set<String> = saved
        override fun saveFailed(codes: Set<String>) {
            saved = codes
            saves++
        }
    }

    private fun TestScope.uploader(api: Api, ledger: Ledger = Ledger(), pin: () -> String? = { "aa".repeat(20) }, read: () -> EscrowBackupContent? = { content() }) =
        EscrowBackupUploader(api, pin, { _, _ -> read() }, ledger, this, now = { testScheduler.currentTime + 1_000 }, encrypt = { c, k, fp -> "$k|$fp|${c.code}" })

    private fun status(s: Int) = X2fApiException(s, X2fApiError.Unparsed(s), null as ApiErrorBody?, "PUT", "/x")

    @Test
    fun uploadsOnlyToThePinnedKeyTheApiStillOffers() = runTest(timeout = 2.minutes) {
        val api = Api()
        var pinned: String? = null
        val up = uploader(api, pin = { pinned })
        up.schedule(code)
        runCurrent()
        assertTrue("no pin, no backup", api.puts.isEmpty())
        pinned = "bb".repeat(20)
        up.schedule(code)
        runCurrent()
        assertTrue("a pin the API no longer offers: no backup", api.puts.isEmpty())
        pinned = "aa".repeat(20)
        up.schedule(code)
        runCurrent()
        assertEquals(listOf(Triple(code, "KEY-A|${"aa".repeat(20)}|$code", 1_000L)), api.puts)
        up.schedule(code)
        runCurrent()
        assertEquals("the version always rises", 1_001L, api.puts.last().third)
    }

    @Test
    fun aSaveWhileOneRunsAsksForExactlyOneMore() = runTest(timeout = 2.minutes) {
        val api = Api().also { it.gate = kotlinx.coroutines.CompletableDeferred() }
        val up = uploader(api)
        up.schedule(code)
        runCurrent()
        repeat(5) { up.schedule(code) }
        api.gate!!.complete(Unit)
        runCurrent()
        up.idle()
        assertEquals(2, api.puts.size)
    }

    @Test
    fun anUnchangedTradeIsSkippedOnlyWhenNoSaveAskedForIt() = runTest(timeout = 2.minutes) {
        val api = Api()
        val ledger = Ledger()
        val up = uploader(api, ledger)
        up.backUpEvery(listOf(code))
        runCurrent()
        assertEquals(1, api.puts.size)
        up.backUpEvery(listOf(code))
        runCurrent()
        assertEquals("unchanged since the last upload", 1, api.puts.size)
        up.schedule(code)
        runCurrent()
        assertEquals("a save backs up whatever the ledger says", 2, api.puts.size)
        // The served key is in the digest: a re-issued key gets a fresh upload.
        api.keys = listOf(BackupKey("AA".repeat(20), "KEY-A2"))
        advanceTimeBy(11 * 60_000L)
        up.backUpEvery(listOf(code))
        runCurrent()
        assertEquals(3, api.puts.size)
        assertEquals(2, api.keyReads)
    }

    @Test
    fun aFailedUploadIsRetriedWithBackoffAndADeterministicOneWaitsForTheNextSave() = runTest(timeout = 2.minutes) {
        val api = Api().also { it.fail = status(503) }
        val up = uploader(api)
        up.schedule(code)
        runCurrent()
        advanceTimeBy(BACKUP_RETRY_MS - 1)
        runCurrent()
        api.fail = null
        assertTrue(api.puts.isEmpty())
        advanceTimeBy(2)
        runCurrent()
        assertEquals("retried after BACKUP_RETRY_MS", 1, api.puts.size)
        // Doubling, capped.
        api.fail = status(500)
        up.schedule(code)
        runCurrent()
        advanceTimeBy(BACKUP_RETRY_MS + 1)
        runCurrent()
        val tried = api.attempts
        advanceTimeBy(2 * BACKUP_RETRY_MS - 2)
        runCurrent()
        assertEquals("no attempt within twice the first wait", tried, api.attempts)
        api.fail = null
        assertEquals(1, api.puts.size)
        advanceTimeBy(3)
        runCurrent()
        assertEquals("the second retry waits twice as long", 2, api.puts.size)
        assertEquals("retried failures are not final", emptySet<String>(), up.failed.value)
        // A refusal the same content would hit again is not retried, and the trade is shown as failed.
        api.fail = status(403)
        up.schedule(code)
        runCurrent()
        api.fail = null
        advanceTimeBy(BACKUP_RETRY_MAX_MS * 2)
        runCurrent()
        assertEquals(2, api.puts.size)
        assertEquals(setOf(code), up.failed.value)
        // The next save that goes up clears it.
        up.schedule(code)
        runCurrent()
        assertEquals(3, api.puts.size)
        assertEquals(emptySet<String>(), up.failed.value)
    }

    @Test
    fun aFinalFailureIsKeptAcrossARestartUntilABackupGoesUp() = runTest(timeout = 2.minutes) {
        // N4: the settings screen stays honest after a restart.
        val ledger = Ledger()
        val api = Api().also { it.fail = status(403) }
        val up = uploader(api, ledger)
        up.schedule(code)
        runCurrent()
        assertEquals(setOf(code), up.failed.value)
        assertEquals(setOf(code), ledger.saved)
        // A retried failure saves nothing new.
        val saves = ledger.saves
        api.fail = status(503)
        up.schedule(code)
        runCurrent()
        assertEquals(saves, ledger.saves)
        // The restarted uploader starts from what was saved.
        api.fail = null
        val again = uploader(api, ledger)
        assertEquals(setOf(code), again.failed.value)
        again.schedule(code)
        runCurrent()
        assertEquals(emptySet<String>(), again.failed.value)
        assertEquals(emptySet<String>(), ledger.saved)
        // A ledger that cannot be read starts empty (the uploader still runs).
        val broken = object : EscrowBackupLedgerStore {
            override fun last(code: String): String? = null
            override fun mark(code: String, digest: String) {}
            override fun failed(): Set<String> = throw IllegalStateException("vault")
        }
        assertEquals(emptySet<String>(), EscrowBackupUploader(api, { "aa".repeat(20) }, { _, _ -> content() }, broken, this).failed.value)
        // The app's ledger (KeystoreVault) is the store itself.
        val vault = Vault()
        api.fail = status(400)
        val kept = EscrowBackupUploader(api, { "aa".repeat(20) }, { _, _ -> content() }, EscrowBackupLedger(vault), this)
        kept.schedule(code)
        runCurrent()
        assertEquals(setOf(code), EscrowBackupUploader(api, { "aa".repeat(20) }, { _, _ -> content() }, EscrowBackupLedger(vault), this).failed.value)
    }

    @Test
    fun theLedgerKeepsFailedTradeCodesOnlyAndAPurgeDropsTheTrade() {
        val v = Vault()
        val ledger = EscrowBackupLedger(v)
        val other = "WXYZ-EFGH-JKMN-PQRS"
        assertEquals(emptySet<String>(), ledger.failed())
        ledger.saveFailed(setOf(code, other, "not a code", "abcd-efgh-jkmn-pqrs"))
        assertEquals(setOf(code, other), ledger.failed())
        assertEquals("$code\n$other", v.values[EscrowBackupLedger.FAILED_KEY])
        // What is stored is read back strictly.
        v.values[EscrowBackupLedger.FAILED_KEY] = "$code\nnot a code\n"
        assertEquals(setOf(code), ledger.failed())
        ledger.saveFailed(setOf(code, other))
        ledger.forget(code)
        assertEquals(setOf(other), ledger.failed())
        ledger.saveFailed(emptySet())
        assertFalse(EscrowBackupLedger.FAILED_KEY in v.values)
    }

    @Test
    fun deterministicFailuresAreTheWebs() {
        for (s in listOf(400, 403, 404, 413)) assertTrue(isDeterministicBackupFailure(status(s)))
        for (s in listOf(409, 500, 502, 503)) assertFalse(isDeterministicBackupFailure(status(s)))
        for (c in listOf(EscrowBackupException.BAD_KEY, EscrowBackupException.TOO_LARGE, EscrowBackupException.BAD_BACKUP)) assertTrue(isDeterministicBackupFailure(EscrowBackupException(c)))
        assertFalse(isDeterministicBackupFailure(EscrowBackupException(EscrowBackupException.WRONG_KEY)))
        assertFalse(isDeterministicBackupFailure(java.io.IOException()))
    }

    @Test
    fun everyEscrowWriteOfATradeSchedulesItsBackup() = runTest(timeout = 2.minutes) {
        val api = Api()
        val inner = device()
        lateinit var up: EscrowBackupUploader
        val v = BackingUpVault(inner) { up }
        up = EscrowBackupUploader(api, { "aa".repeat(20) }, { c, s -> storedBackupContent(inner, inner, c, s) }, Ledger(), this, { 5L }, { _, _, _ -> "A" })
        // The party entry is named by channel: learned once the trade's run record was read.
        v.write(PartyStateStore.KEY_PREFIX + escrowChannel, party)
        runCurrent()
        assertTrue(api.puts.isEmpty())
        v.read(EscrowRunStore.KEY_PREFIX + code)
        v.write(PartyStateStore.KEY_PREFIX + escrowChannel, party)
        runCurrent()
        v.write(SignalsStateStore.KEY_PREFIX + signalsChannel, SignalsState.new(signalsChannel).toWire())
        runCurrent()
        v.write(LocalEscrowStore.CONFIRMED_KEY_PREFIX + code, inner.values.getValue(LocalEscrowStore.CONFIRMED_KEY_PREFIX + code))
        runCurrent()
        v.write("x2f_other", "1")
        runCurrent()
        assertEquals(3, api.puts.size)
        // A trade seen closed is skipped by backUpEvery, never by a save.
        EscrowRunStore(inner).save(runRecord().copy(closedSeenAt = 9))
        assertNull(storedBackupContent(inner, inner, code, skipClosed = true))
        assertNotNull(storedBackupContent(inner, inner, code))
    }

    // ── pin and screen ──────────────────────────────────────────────

    @Test
    fun thePinIsAFingerprintOrNothing() {
        val v = Vault()
        val pin = EscrowBackupPin(v)
        assertNull(pin.get())
        pin.set("  ${"AB".repeat(20)} ")
        assertEquals("ab".repeat(20), pin.get())
        try {
            pin.set("ab".repeat(19))
            fail()
        } catch (_: IllegalArgumentException) {
        }
        v.values[EscrowBackupPin.PIN_KEY] = "zz".repeat(20)
        assertNull(pin.get())
        assertEquals("ABAB ABAB ABAB ABAB", fingerprintEnd("ab".repeat(20)))
        assertEquals(10, fingerprintFull("ab".repeat(20)).split(" ").size)
        assertNull(normalFingerprint("ab".repeat(21)))
    }

    @Test
    fun aPurgedTradesBackupDigestGoesWithIt() = runBlocking {
        val v = Vault()
        val ledger = EscrowBackupLedger(v)
        val other = "WXYZ-EFGH-JKMN-PQRS"
        ledger.mark(code, "0".repeat(64))
        ledger.mark(other, "1".repeat(64))
        val marks = TradeLocalMarks(object : LocalMarksVault {
            val m = HashMap<String, String>()
            override fun keys(): Set<String> = m.keys.toSet()
            override fun read(key: String): String? = m[key]
            override fun write(key: String, value: String) {
                m[key] = value
            }
            override fun remove(key: String) {
                m.remove(key)
            }
        })
        marks.registerLocalPurge("escrow-backup") { ledger.forget(it) }
        // Fail closed: a digest that could not be removed keeps the purge pending.
        v.keepRemoved = true
        assertFalse(marks.purgeTradeLocally(code))
        assertEquals("0".repeat(64), ledger.last(code))
        v.keepRemoved = false
        assertTrue(marks.purgeTradeLocally(code))
        assertNull(ledger.last(code))
        assertEquals("another trade's digest stays", "1".repeat(64), ledger.last(other))
    }

    private class Deps(var keys: List<BackupKey>, var pin: String?) : EscrowBackupDeps {
        var backups = 0
        var restoreAnswer = EscrowRestoreNote.RESTORED
        override suspend fun keys() = keys
        override fun pinned() = pin
        override fun pin(fingerprint: String) {
            pin = fingerprint
        }
        override suspend fun getBackup(code: String): String? = if (code == "ABCD-EFGH-JKMN-PQRS") "ARMORED" else null
        override suspend fun restore(text: String) = restoreAnswer
        override fun backupAll() {
            backups++
        }
        override val failedTrades = kotlinx.coroutines.flow.MutableStateFlow<Set<String>>(emptySet())
    }

    @Test
    fun theBackupScreenIsSecure() {
        assertTrue(com.x2f.demo.model.DemoRoute.ESCROW_BACKUP in com.x2f.demo.core.security.SENSITIVE_ROUTES)
    }

    @Test
    fun theScreenNeverPicksAKeyForTheUser() = runBlocking {
        val a = BackupKey("AA".repeat(20), "A")
        val b = BackupKey("bb".repeat(20), "B")
        suspend fun viewOf(d: Deps) = EscrowBackupModel(d).also { it.load() }.view.value
        assertEquals(EscrowBackupView.NoKey(false), viewOf(Deps(emptyList(), null)))
        assertEquals(EscrowBackupView.NoKey(true), viewOf(Deps(emptyList(), "aa".repeat(20))))
        assertEquals(EscrowBackupView.Confirm(listOf(a, b), false), viewOf(Deps(listOf(a, b), null)))
        assertEquals(EscrowBackupView.Confirm(listOf(a, b), true), viewOf(Deps(listOf(a, b), "cc".repeat(20))))
        assertEquals(EscrowBackupView.Pinned("aa".repeat(20)), viewOf(Deps(listOf(a, b), "aa".repeat(20))))
        val d = Deps(listOf(a, b), null)
        val m = EscrowBackupModel(d)
        m.load()
        m.usePinned(a)
        assertEquals("aa".repeat(20), d.pin)
        assertEquals("every trade is backed up once a key is pinned", 1, d.backups)
        assertEquals(EscrowBackupView.Pinned("aa".repeat(20)), m.view.value)
        m.fetchBackup("abcd efgh jkmn pqrs")
        assertEquals("ARMORED", m.armored.value)
        m.fetchBackup("ZZZZ-ZZZZ-ZZZZ-ZZZZ")
        assertNull(m.armored.value)
        assertEquals(EscrowRestoreNote.NO_BACKUP, m.note.value)
        assertTrue(m.restore("text"))
        d.restoreAnswer = EscrowRestoreNote.EXISTS
        assertFalse(m.restore("text"))
        assertEquals(EscrowRestoreNote.EXISTS, m.note.value)
    }
}
