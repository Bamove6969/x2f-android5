package com.x2f.demo

import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.boolean
import kotlinx.serialization.json.int
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.long
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.BeforeClass
import org.junit.Test
import java.io.ByteArrayOutputStream
import java.math.BigInteger
import java.security.GeneralSecurityException
import java.security.KeyFactory
import java.security.MessageDigest
import java.security.PublicKey
import java.security.Signature
import java.security.spec.PKCS8EncodedKeySpec
import java.security.spec.X509EncodedKeySpec
import java.time.Instant
import java.util.Base64
import javax.crypto.AEADBadTagException
import javax.crypto.Cipher
import javax.crypto.Mac
import javax.crypto.spec.GCMParameterSpec
import javax.crypto.spec.SecretKeySpec

/**
 * Verifies byte-for-byte cross-platform cryptographic parity between X2F-Android (JVM/JCA)
 * and the X2F TypeScript server/web apps using the canonical golden vector file
 * `docs/android-crypto-vectors.json`.
 */
class GoldenCryptoVectorsTest {

    companion object {
        private lateinit var root: JsonObject

        // RFC 8410 ASN.1 SubjectPublicKeyInfo prefix for a 32-byte Ed25519 public key
        private val ED25519_X509_PREFIX = byteArrayOf(
            0x30, 0x2A, 0x30, 0x05, 0x06, 0x03, 0x2B, 0x65, 0x70, 0x03, 0x21, 0x00,
        )

        // RFC 8410 ASN.1 PKCS#8 PrivateKeyInfo prefix for a 32-byte Ed25519 seed
        private val ED25519_PKCS8_PREFIX = byteArrayOf(
            0x30, 0x2E, 0x02, 0x01, 0x00, 0x30, 0x05, 0x06, 0x03, 0x2B, 0x65, 0x70,
            0x04, 0x22, 0x04, 0x20,
        )

        private val CROCKFORD_ALPHABET = "0123456789ABCDEFGHJKMNPQRSTVWXYZ"
        private val CROCKFORD_SET = CROCKFORD_ALPHABET.toSet()

        // Field prime p = 2^255 - 19 for Ed25519 <-> X25519 birational map
        private val CURVE25519_P: BigInteger = BigInteger.ONE.shiftLeft(255).subtract(BigInteger.valueOf(19))

        private const val ATTESTATION_CLOCK_SKEW_MS = 10L * 60L * 1000L

        private val ISO_INSTANT_REGEX = Regex("""^\d{4}-\d{2}-\d{2}T\d{2}:\d{2}:\d{2}\.\d{3}Z$""")

        @JvmStatic
        @BeforeClass
        fun loadVectors() {
            val stream = GoldenCryptoVectorsTest::class.java.classLoader
                ?.getResourceAsStream("android-crypto-vectors.json")
            assertNotNull("android-crypto-vectors.json must exist in test resources", stream)
            val text = stream!!.bufferedReader(Charsets.UTF_8).use { it.readText() }
            root = Json.parseToJsonElement(text).jsonObject
        }
    }

    // -------------------------------------------------------------------------
    // 1. Keys: deterministic SHA-256 seeds, Ed25519 JCA sign/verify, X25519 map
    // -------------------------------------------------------------------------

    @Test
    fun keys_derivationAndConversionsMatchByteForByte() {
        val keys = root.getValue("keys").jsonObject
        assertEquals(5, keys.size)

        val probe = "x2f-golden-key-probe".toByteArray(Charsets.UTF_8)
        for ((name, entryElem) in keys) {
            val entry = entryElem.jsonObject
            val seedLabel = entry.getValue("seedLabel").jsonPrimitive.content
            val expectedSeed = entry.getValue("seed").jsonPrimitive.content
            val expectedEd25519Pub = entry.getValue("ed25519Public").jsonPrimitive.content
            val expectedSodiumSk = entry.getValue("libsodiumSecretKey").jsonPrimitive.content
            val expectedX25519Pub = entry.getValue("x25519Public").jsonPrimitive.content
            val expectedX25519Sec = entry.getValue("x25519Secret").jsonPrimitive.content

            // seed = SHA-256(seedLabel)
            val actualSeed = sha256(seedLabel.toByteArray(Charsets.UTF_8)).toLowerHex()
            assertEquals("seed mismatch for $name", expectedSeed, actualSeed)

            // libsodium secret key = seed || ed25519Public
            assertEquals("libsodiumSecretKey mismatch for $name", expectedSeed + expectedEd25519Pub, expectedSodiumSk)

            // JCA Ed25519 private key from seed signs and verifies against ed25519Public
            val privKey = KeyFactory.getInstance("Ed25519")
                .generatePrivate(PKCS8EncodedKeySpec(ED25519_PKCS8_PREFIX + expectedSeed.hexToBytes()))
            val pubKey = ed25519PublicKeyFromRaw(expectedEd25519Pub.hexToBytes())
            val sig = Signature.getInstance("Ed25519").run {
                initSign(privKey)
                update(probe)
                sign()
            }
            assertTrue("Ed25519 sign/verify failed for $name", ed25519Verify(pubKey, probe, sig))

            // Ed25519 public -> X25519 public (birational map u = (1 + y) / (1 - y) mod p)
            val actualX25519Pub = ed25519PkToX25519(expectedEd25519Pub.hexToBytes()).toLowerHex()
            assertEquals("x25519Public mismatch for $name", expectedX25519Pub, actualX25519Pub)

            // Ed25519 seed -> X25519 secret (clamped first 32 bytes of SHA-512(seed))
            val actualX25519Sec = ed25519SeedToX25519Secret(expectedSeed.hexToBytes()).toLowerHex()
            assertEquals("x25519Secret mismatch for $name", expectedX25519Sec, actualX25519Sec)
        }
    }

    // -------------------------------------------------------------------------
    // 2. Canonical JSON
    // -------------------------------------------------------------------------

    @Test
    fun canonicalJson_allVectorsMatchTextAndUtf8Bytes() {
        val vectors = root.getValue("canonicalJson").jsonObject.getValue("vectors").jsonArray
        assertEquals(6, vectors.size)

        for (vecElem in vectors) {
            val vec = vecElem.jsonObject
            val name = vec.getValue("name").jsonPrimitive.content
            val input = vec.getValue("input")
            val expectedCanonical = vec.getValue("canonical").jsonPrimitive.content
            val expectedHex = vec.getValue("canonicalUtf8Hex").jsonPrimitive.content

            val actualCanonical = canonicalJson(input)
            assertEquals("canonicalJson text mismatch for $name", expectedCanonical, actualCanonical)
            assertEquals(
                "canonicalJson UTF-8 hex mismatch for $name",
                expectedHex,
                actualCanonical.toByteArray(Charsets.UTF_8).toLowerHex(),
            )
        }
    }

    // -------------------------------------------------------------------------
    // 3. Trade Code Normalization
    // -------------------------------------------------------------------------

    @Test
    fun tradeCode_allVectorsMatchNormalizationRules() {
        val vectors = root.getValue("tradeCode").jsonObject.getValue("vectors").jsonArray
        assertEquals(11, vectors.size)

        for (vecElem in vectors) {
            val vec = vecElem.jsonObject
            val input = vec.getValue("input").jsonPrimitive.content
            val expected = vec.getValue("normalized").let {
                if (it is JsonNull) null else it.jsonPrimitive.content
            }
            assertEquals("normalizeTradeCode mismatch for '$input'", expected, normalizeTradeCode(input))
        }
    }

    // -------------------------------------------------------------------------
    // 4. Relay Channels (HKDF-SHA256 -> Crockford base32)
    // -------------------------------------------------------------------------

    @Test
    fun channels_allVectorsMatchHkdfDerivation() {
        val vectors = root.getValue("channels").jsonObject.getValue("vectors").jsonArray
        assertEquals(9, vectors.size)

        for (vecElem in vectors) {
            val vec = vecElem.jsonObject
            val code = vec.getValue("code").jsonPrimitive.content
            val kind = vec.getValue("kind").jsonPrimitive.content
            val expected = vec.getValue("channel").jsonPrimitive.content
            assertEquals("channelFor($code, $kind) mismatch", expected, channelFor(code, kind))
        }
    }

    // -------------------------------------------------------------------------
    // 5. Identity Proofs (trade + chat)
    // -------------------------------------------------------------------------

    @Test
    fun identityProof_tradeVectorsMatchByteForByte() {
        val vectors = root.getValue("identityProof").jsonObject
            .getValue("trade").jsonObject
            .getValue("vectors").jsonArray
        assertEquals(7, vectors.size)

        for (vecElem in vectors) {
            val vec = vecElem.jsonObject
            val name = vec.getValue("name").jsonPrimitive.content
            val code = vec.getValue("code").jsonPrimitive.content
            val role = vec.getValue("role").jsonPrimitive.content
            val keysObj = vec.getValue("keys").jsonObject
            val signPublic = keysObj.getValue("signPublic").jsonPrimitive.content
            val boxPublic = keysObj.getValue("boxPublic").jsonPrimitive.content
            val proof = keysObj.getValue("proof").jsonPrimitive.content
            val expectedValid = vec.getValue("valid").jsonPrimitive.boolean
            val expectedMsgHex = vec.getValue("messageHex").nullableString()

            val msgBytes = "x2f/trade-identity/v1\u0000$code\u0000$role\u0000$signPublic$boxPublic"
                .toByteArray(Charsets.UTF_8)
            if (expectedMsgHex != null) {
                assertEquals("trade identityProof messageHex mismatch for $name", expectedMsgHex, msgBytes.toLowerHex())
            }

            val actualValid = verifyIdentityProof(msgBytes, signPublic, boxPublic, proof)
            assertEquals("trade identityProof valid mismatch for $name", expectedValid, actualValid)
        }
    }

    @Test
    fun identityProof_chatVectorsMatchByteForByte() {
        val vectors = root.getValue("identityProof").jsonObject
            .getValue("chat").jsonObject
            .getValue("vectors").jsonArray
        assertEquals(4, vectors.size)

        for (vecElem in vectors) {
            val vec = vecElem.jsonObject
            val name = vec.getValue("name").jsonPrimitive.content
            val chat = vec.getValue("chat").jsonPrimitive.content
            val role = vec.getValue("role").jsonPrimitive.content
            val keysObj = vec.getValue("keys").jsonObject
            val signPublic = keysObj.getValue("signPublic").jsonPrimitive.content
            val boxPublic = keysObj.getValue("boxPublic").jsonPrimitive.content
            val proof = keysObj.getValue("proof").jsonPrimitive.content
            val expectedValid = vec.getValue("valid").jsonPrimitive.boolean
            val expectedMsgHex = vec.getValue("messageHex").nullableString()

            val normChat = normalizeTradeCode(chat) ?: chat
            val msgBytes = "x2f/chat-identity/v1\u0000$normChat\u0000$role\u0000$signPublic$boxPublic"
                .toByteArray(Charsets.UTF_8)
            if (expectedMsgHex != null) {
                assertEquals("chat identityProof messageHex mismatch for $name", expectedMsgHex, msgBytes.toLowerHex())
            }

            val actualValid = verifyIdentityProof(msgBytes, signPublic, boxPublic, proof)
            assertEquals("chat identityProof valid mismatch for $name", expectedValid, actualValid)
        }
    }

    // -------------------------------------------------------------------------
    // 6. Ruling Statement (base + 17 verdict cases)
    // -------------------------------------------------------------------------

    @Test
    fun rulingStatement_baseAndAllCasesMatchVerdicts() {
        val section = root.getValue("rulingStatement").jsonObject
        val baseStatement = section.getValue("statement")
        val baseCanonical = section.getValue("canonicalJson").jsonPrimitive.content
        val baseMsgHex = section.getValue("messageHex").jsonPrimitive.content
        val baseSig = section.getValue("signature").jsonPrimitive.content
        val basePub = section.getValue("modSigningPublic").jsonPrimitive.content

        val actualCanonical = canonicalJson(baseStatement)
        assertEquals("rulingStatement canonicalJson mismatch", baseCanonical, actualCanonical)
        val actualMsg = ("x2f/ruling-statement/v1\u0000" + actualCanonical).toByteArray(Charsets.UTF_8)
        assertEquals("rulingStatement messageHex mismatch", baseMsgHex, actualMsg.toLowerHex())
        assertTrue(
            "rulingStatement base signature failed",
            ed25519VerifyHex(basePub, actualMsg, baseSig),
        )

        val cases = section.getValue("cases").jsonArray
        assertEquals(17, cases.size)
        for (caseElem in cases) {
            val c = caseElem.jsonObject
            val name = c.getValue("name").jsonPrimitive.content
            val stmt = c.getValue("statement").jsonObject
            val sig = c.getValue("sig").jsonPrimitive.content
            val pub = c.getValue("modSigningPublic").jsonPrimitive.content
            val want = c.getValue("want").jsonObject
            val expectedVerdict = c.getValue("verdict").jsonObject

            val actual = verifyRulingStatement(stmt, sig, pub, want)
            assertVerdictEquals("rulingStatement[$name]", expectedVerdict, actual)
        }
    }

    // -------------------------------------------------------------------------
    // 7. After-Refund Statement (base + 7 verdict cases)
    // -------------------------------------------------------------------------

    @Test
    fun afterRefundStatement_baseAndAllCasesMatchVerdicts() {
        val section = root.getValue("afterRefundStatement").jsonObject
        val baseStatement = section.getValue("statement")
        val baseCanonical = section.getValue("canonicalJson").jsonPrimitive.content
        val baseMsgHex = section.getValue("messageHex").jsonPrimitive.content
        val baseSig = section.getValue("signature").jsonPrimitive.content
        val basePub = section.getValue("modSigningPublic").jsonPrimitive.content

        val actualCanonical = canonicalJson(baseStatement)
        assertEquals("afterRefundStatement canonicalJson mismatch", baseCanonical, actualCanonical)
        val actualMsg = ("x2f/ruling-statement-after-refund/v1\u0000" + actualCanonical).toByteArray(Charsets.UTF_8)
        assertEquals("afterRefundStatement messageHex mismatch", baseMsgHex, actualMsg.toLowerHex())
        assertTrue(
            "afterRefundStatement base signature failed",
            ed25519VerifyHex(basePub, actualMsg, baseSig),
        )

        val cases = section.getValue("cases").jsonArray
        assertEquals(7, cases.size)
        for (caseElem in cases) {
            val c = caseElem.jsonObject
            val name = c.getValue("name").jsonPrimitive.content
            val stmt = c.getValue("statement").jsonObject
            val sig = c.getValue("sig").jsonPrimitive.content
            val pub = c.getValue("modSigningPublic").jsonPrimitive.content
            val want = c.getValue("want").jsonObject
            val expectedVerdict = c.getValue("verdict").jsonObject

            val actual = verifyAfterRefundStatement(stmt, sig, pub, want)
            assertVerdictEquals("afterRefundStatement[$name]", expectedVerdict, actual)
        }
    }

    // -------------------------------------------------------------------------
    // 8. Settled Statement (base + 8 verdict cases)
    // -------------------------------------------------------------------------

    @Test
    fun settledStatement_baseAndAllCasesMatchVerdicts() {
        val section = root.getValue("settledStatement").jsonObject
        val baseStatement = section.getValue("statement")
        val baseCanonical = section.getValue("canonicalJson").jsonPrimitive.content
        val baseMsgHex = section.getValue("messageHex").jsonPrimitive.content
        val baseSig = section.getValue("signature").jsonPrimitive.content
        val basePub = section.getValue("modSigningPublic").jsonPrimitive.content

        val actualCanonical = canonicalJson(baseStatement)
        assertEquals("settledStatement canonicalJson mismatch", baseCanonical, actualCanonical)
        val actualMsg = ("x2f/settled-statement/v1\u0000" + actualCanonical).toByteArray(Charsets.UTF_8)
        assertEquals("settledStatement messageHex mismatch", baseMsgHex, actualMsg.toLowerHex())
        assertTrue(
            "settledStatement base signature failed",
            ed25519VerifyHex(basePub, actualMsg, baseSig),
        )

        val cases = section.getValue("cases").jsonArray
        assertEquals(8, cases.size)
        for (caseElem in cases) {
            val c = caseElem.jsonObject
            val name = c.getValue("name").jsonPrimitive.content
            val stmt = c.getValue("statement").jsonObject
            val sig = c.getValue("sig").jsonPrimitive.content
            val pub = c.getValue("modSigningPublic").jsonPrimitive.content
            val want = c.getValue("want").jsonObject
            val expectedVerdict = c.getValue("verdict").jsonObject

            val actual = verifySettledStatement(stmt, sig, pub, want)
            assertVerdictEquals("settledStatement[$name]", expectedVerdict, actual)
        }
    }

    // -------------------------------------------------------------------------
    // 9. Trade Attestation (base + 12 verdict cases)
    // -------------------------------------------------------------------------

    @Test
    fun attestation_baseAndAllCasesMatchVerdicts() {
        val section = root.getValue("attestation").jsonObject
        val instructions = section.getValue("instructions").jsonPrimitive.content
        val baseAtt = section.getValue("attestation").jsonObject
        val baseCanonical = section.getValue("canonicalJson").jsonPrimitive.content
        val baseMsgHex = section.getValue("messageHex").jsonPrimitive.content
        val baseSig = section.getValue("signature").jsonPrimitive.content
        val basePub = section.getValue("modSigningPublic").jsonPrimitive.content

        // instructionsSha256 matches SHA-256(instructions)
        val expectedInstrHash = baseAtt.getValue("terms").jsonObject
            .getValue("deal").jsonObject
            .getValue("instructionsSha256").jsonPrimitive.content
        assertEquals(
            "instructionsSha256 mismatch",
            expectedInstrHash,
            sha256(instructions.toByteArray(Charsets.UTF_8)).toLowerHex(),
        )

        val actualCanonical = canonicalJson(baseAtt)
        assertEquals("attestation canonicalJson mismatch", baseCanonical, actualCanonical)
        val actualMsg = ("x2f/attestation/v1\u0000" + actualCanonical).toByteArray(Charsets.UTF_8)
        assertEquals("attestation messageHex mismatch", baseMsgHex, actualMsg.toLowerHex())
        assertTrue(
            "attestation base signature failed",
            ed25519VerifyHex(basePub, actualMsg, baseSig),
        )

        val cases = section.getValue("cases").jsonArray
        assertEquals(12, cases.size)
        for (caseElem in cases) {
            val c = caseElem.jsonObject
            val name = c.getValue("name").jsonPrimitive.content
            val att = c.getValue("attestation").jsonObject
            val sig = c.getValue("sig").jsonPrimitive.content
            val pub = c.getValue("modSigningPublic").jsonPrimitive.content
            val me = c.getValue("me").jsonObject
            val expectedVerdict = c.getValue("verdict").jsonObject

            val actual = verifyAttestation(att, sig, pub, me)
            assertVerdictEquals("attestation[$name]", expectedVerdict, actual)
        }
    }

    // -------------------------------------------------------------------------
    // 10. Activity Log Chain (4 chain entries + 6 tamper cases)
    // -------------------------------------------------------------------------

    @Test
    fun activityLog_chainHashesAndAllTamperCasesMatch() {
        val section = root.getValue("activityLog").jsonObject
        val chain = section.getValue("chain").jsonArray
        assertEquals(4, chain.size)

        val chainRows = mutableListOf<ActivityLogRow>()
        for (entryElem in chain) {
            val entry = entryElem.jsonObject
            val rowObj = entry.getValue("row").jsonObject
            val prevHash = entry.getValue("prevHash").nullableString()
            val expectedLine = entry.getValue("hashedLine").jsonPrimitive.content
            val expectedInputHex = entry.getValue("hashInputHex").jsonPrimitive.content
            val expectedHash = entry.getValue("hash").jsonPrimitive.content

            val row = parseActivityRow(rowObj, prevHash, expectedHash)
            chainRows.add(row)

            val actualLine = formatActivityLine(row)
            assertEquals("activityLog hashedLine mismatch for id=${row.id}", expectedLine, actualLine)

            val hashInput = (prevHash?.hexToBytes() ?: ByteArray(0)) + actualLine.toByteArray(Charsets.UTF_8)
            assertEquals("activityLog hashInputHex mismatch for id=${row.id}", expectedInputHex, hashInput.toLowerHex())

            val actualHash = sha256(hashInput).toLowerHex()
            assertEquals("activityLog hash mismatch for id=${row.id}", expectedHash, actualHash)
        }

        val tampers = section.getValue("tampers").jsonArray
        assertEquals(6, tampers.size)
        for (tamperElem in tampers) {
            val t = tamperElem.jsonObject
            val name = t.getValue("name").jsonPrimitive.content
            val rowsElem = t.getValue("rows")
            val rows: List<ActivityLogRow> = if (rowsElem is JsonPrimitive && rowsElem.content == "chain") {
                chainRows
            } else {
                rowsElem.jsonArray.map { item ->
                    val o = item.jsonObject
                    parseActivityRow(
                        o.getValue("row").jsonObject,
                        o.getValue("prevHash").nullableString(),
                        o.getValue("hash").jsonPrimitive.content,
                    )
                }
            }
            val fromObj = t["from"]?.jsonObject
            val checkpoint = fromObj?.let {
                ActivityCheckpoint(
                    id = it.getValue("id").jsonPrimitive.content,
                    hash = it.getValue("hash").jsonPrimitive.content,
                )
            }
            val expectedResult = t.getValue("result").jsonObject
            val expectedOk = expectedResult.getValue("ok").jsonPrimitive.boolean

            val actual = verifyActivityChain(rows, checkpoint)
            assertEquals("activityLog tamper[$name] ok mismatch", expectedOk, actual.ok)
            if (expectedOk) {
                val expectedHead = expectedResult.getValue("head").jsonObject
                assertEquals(
                    "activityLog tamper[$name] head.id mismatch",
                    expectedHead.getValue("id").jsonPrimitive.content,
                    actual.headId,
                )
                assertEquals(
                    "activityLog tamper[$name] head.hash mismatch",
                    expectedHead.getValue("hash").jsonPrimitive.content,
                    actual.headHash,
                )
            } else {
                assertEquals(
                    "activityLog tamper[$name] brokenAt mismatch",
                    expectedResult.getValue("brokenAt").jsonPrimitive.content,
                    actual.brokenAt,
                )
            }
        }
    }

    // -------------------------------------------------------------------------
    // 11. Session Proof (ECDSA P-256, P1363 <-> DER, 3 sig shapes + 8 cases)
    // -------------------------------------------------------------------------

    @Test
    fun sessionProof_p1363DerConversionsAndAllCasesMatch() {
        val section = root.getValue("sessionProof").jsonObject
        val keyObj = section.getValue("key").jsonObject
        val spkiDerHex = keyObj.getValue("spkiDerHex").jsonPrimitive.content
        val sessionKeyHeader = keyObj.getValue("sessionKeyHeader").jsonPrimitive.content
        val origin = section.getValue("origin").jsonPrimitive.content
        val session = section.getValue("session").jsonPrimitive.content
        val challenge = section.getValue("challenge").jsonPrimitive.content
        val expectedMessage = section.getValue("message").jsonPrimitive.content
        val expectedMessageHex = section.getValue("messageHex").jsonPrimitive.content

        val actualMessage = "x2f-session-proof-v2\n$origin\n$session\n$challenge"
        assertEquals("sessionProof message mismatch", expectedMessage, actualMessage)
        val messageBytes = actualMessage.toByteArray(Charsets.UTF_8)
        assertEquals("sessionProof messageHex mismatch", expectedMessageHex, messageBytes.toLowerHex())

        val spkiBytes = spkiDerHex.hexToBytes()
        assertEquals("sessionKeyHeader mismatch", sessionKeyHeader, base64UrlNoPadEncode(spkiBytes))
        val pubKey = KeyFactory.getInstance("EC").generatePublic(X509EncodedKeySpec(spkiBytes))

        val signatures = section.getValue("signatures").jsonArray
        assertEquals(3, signatures.size)
        for (sigElem in signatures) {
            val s = sigElem.jsonObject
            val name = s.getValue("name").jsonPrimitive.content
            val p1363Hex = s.getValue("p1363Hex").jsonPrimitive.content
            val p1363B64 = s.getValue("p1363Base64url").jsonPrimitive.content
            val derHex = s.getValue("derHex").jsonPrimitive.content
            val derB64 = s.getValue("derBase64url").jsonPrimitive.content

            val p1363Bytes = p1363Hex.hexToBytes()
            val derBytes = derHex.hexToBytes()

            assertEquals("p1363Base64url mismatch for $name", p1363B64, base64UrlNoPadEncode(p1363Bytes))
            assertEquals("derBase64url mismatch for $name", derB64, base64UrlNoPadEncode(derBytes))
            assertEquals("p1363ToDer mismatch for $name", derHex, p1363ToDer(p1363Bytes).toLowerHex())
            assertEquals("derToP1363 mismatch for $name", p1363Hex, derToP1363(derBytes).toLowerHex())

            assertTrue(
                "ECDSA P-256 verify failed for $name",
                ecdsaP256VerifyDer(pubKey, messageBytes, derBytes),
            )
        }

        val cases = section.getValue("cases").jsonArray
        assertEquals(8, cases.size)
        for (caseElem in cases) {
            val c = caseElem.jsonObject
            val name = c.getValue("name").jsonPrimitive.content
            val boundSpkiHex = c.getValue("boundKeySpkiHex").jsonPrimitive.content
            val caseMessage = c.getValue("message").jsonPrimitive.content
            val sigB64 = c.getValue("signature").jsonPrimitive.content
            val expectedValid = c.getValue("valid").jsonPrimitive.boolean

            val actualValid = verifySessionProofCase(boundSpkiHex, caseMessage, sigB64)
            assertEquals("sessionProof case[$name] valid mismatch", expectedValid, actualValid)
        }
    }

    // -------------------------------------------------------------------------
    // 12. Payout Pins (AES-256-GCM with AAD + pinnable address rules)
    // -------------------------------------------------------------------------

    @Test
    fun payoutPins_aesGcmRecordAndPinnableRulesMatch() {
        val section = root.getValue("payoutPins").jsonObject
        val rec = section.getValue("record").jsonObject
        val address = rec.getValue("address").jsonPrimitive.content
        val plaintext = rec.getValue("plaintext").jsonPrimitive.content
        val aesKey = rec.getValue("aesKeyHex").jsonPrimitive.content.hexToBytes()
        val iv = rec.getValue("ivHex").jsonPrimitive.content.hexToBytes()
        val aadText = rec.getValue("aadText").jsonPrimitive.content
        val aadHex = rec.getValue("aadHex").jsonPrimitive.content
        val expectedCiphertextWithTag = rec.getValue("ciphertextWithTagHex").jsonPrimitive.content
        val copiedIsPinned = rec.getValue("copiedUnderAnotherAddressIsPinned").jsonPrimitive.boolean

        assertEquals("payoutPins aadText mismatch", "x2f-payout-pins/v1\u0000pins\u0000$address", aadText)
        val aadBytes = aadText.toByteArray(Charsets.UTF_8)
        assertEquals("payoutPins aadHex mismatch", aadHex, aadBytes.toLowerHex())

        // Encrypt and verify exact ciphertext + 16-byte GCM tag
        val encCipher = Cipher.getInstance("AES/GCM/NoPadding")
        encCipher.init(Cipher.ENCRYPT_MODE, SecretKeySpec(aesKey, "AES"), GCMParameterSpec(128, iv))
        encCipher.updateAAD(aadBytes)
        val actualCiphertext = encCipher.doFinal(plaintext.toByteArray(Charsets.UTF_8))
        assertEquals(
            "payoutPins AES-256-GCM ciphertextWithTagHex mismatch",
            expectedCiphertextWithTag,
            actualCiphertext.toLowerHex(),
        )

        // Decrypt and verify plaintext
        val decCipher = Cipher.getInstance("AES/GCM/NoPadding")
        decCipher.init(Cipher.DECRYPT_MODE, SecretKeySpec(aesKey, "AES"), GCMParameterSpec(128, iv))
        decCipher.updateAAD(aadBytes)
        val decrypted = decCipher.doFinal(expectedCiphertextWithTag.hexToBytes())
        assertArrayEquals(plaintext.toByteArray(Charsets.UTF_8), decrypted)

        // Copying record under another address (different AAD) MUST fail GCM authentication
        assertFalse(copiedIsPinned)
        try {
            val badCipher = Cipher.getInstance("AES/GCM/NoPadding")
            badCipher.init(Cipher.DECRYPT_MODE, SecretKeySpec(aesKey, "AES"), GCMParameterSpec(128, iv))
            badCipher.updateAAD("x2f-payout-pins/v1\u0000pins\u00004AnotherAddress".toByteArray(Charsets.UTF_8))
            badCipher.doFinal(expectedCiphertextWithTag.hexToBytes())
            fail("Expected AEADBadTagException when decrypting with mismatched AAD")
        } catch (_: AEADBadTagException) {
            // Expected
        }

        // Verify all 6 pinnable address cases
        val pinnable = section.getValue("pinnable").jsonArray
        assertEquals(6, pinnable.size)
        for (pElem in pinnable) {
            val p = pElem.jsonObject
            val input = p.getValue("input").jsonPrimitive.content
            val expectedAccepted = p.getValue("accepted").jsonPrimitive.boolean
            val actualAccepted = input.isNotEmpty() && input.length <= 256 && input == input.trim()
            assertEquals("payoutPins pinnable mismatch for '${input.take(32)}'", expectedAccepted, actualAccepted)
        }
    }

    // =========================================================================
    // Helper implementations
    // =========================================================================

    private data class Verdict(val ok: Boolean, val reason: String? = null)

    private fun assertVerdictEquals(label: String, expectedObj: JsonObject, actual: Verdict) {
        val expectedOk = expectedObj.getValue("ok").jsonPrimitive.boolean
        val expectedReason = expectedObj["reason"]?.jsonPrimitive?.content
        assertEquals("$label ok mismatch (actual reason=${actual.reason})", expectedOk, actual.ok)
        assertEquals("$label reason mismatch", expectedReason, actual.reason)
    }

    private fun verifyIdentityProof(
        messageBytes: ByteArray,
        signPublicHex: String,
        boxPublicHex: String,
        proofHex: String,
    ): Boolean {
        if (!isLowerHex(signPublicHex, 64) || !isLowerHex(boxPublicHex, 64) || !isLowerHex(proofHex, 128)) {
            return false
        }
        val signPubBytes = signPublicHex.hexToBytes()
        val expectedBoxHex = try {
            ed25519PkToX25519(signPubBytes).toLowerHex()
        } catch (_: Exception) {
            return false
        }
        if (expectedBoxHex != boxPublicHex) return false
        return ed25519VerifyHex(signPublicHex, messageBytes, proofHex)
    }

    private fun verifyRulingStatement(
        stmt: JsonObject,
        sigHex: String,
        modSigningPublicHex: String,
        want: JsonObject,
    ): Verdict {
        val requiredKeys = setOf(
            "v", "trade", "escrowAddress", "round", "rulingId",
            "outcome", "winner", "payouts", "issuedAt",
        )
        if (stmt.keys != requiredKeys) return Verdict(false, "bad-signature")
        if (!isLowerHex(sigHex, 128) || !isLowerHex(modSigningPublicHex, 64)) {
            return Verdict(false, "bad-signature")
        }
        val msg = ("x2f/ruling-statement/v1\u0000" + canonicalJson(stmt)).toByteArray(Charsets.UTF_8)
        if (!ed25519VerifyHex(modSigningPublicHex, msg, sigHex)) {
            return Verdict(false, "bad-signature")
        }

        val stmtTrade = normalizeTradeCode(stmt.getValue("trade").jsonPrimitive.content)
        val wantTrade = normalizeTradeCode(want.getValue("trade").jsonPrimitive.content)
        if (stmtTrade == null || stmtTrade != wantTrade) return Verdict(false, "wrong-trade")

        if (stmt.getValue("escrowAddress").jsonPrimitive.content != want.getValue("escrowAddress").jsonPrimitive.content) {
            return Verdict(false, "wrong-escrow")
        }

        val wantWinner = want["winner"]?.jsonPrimitive?.content
        if (wantWinner != null && stmt.getValue("winner").jsonPrimitive.content != wantWinner) {
            return Verdict(false, "not-winner")
        }

        val wantPayouts = want["payouts"]?.jsonArray
        if (wantPayouts != null) {
            val stmtPayouts = stmt.getValue("payouts").jsonArray
            if (stmtPayouts.size != wantPayouts.size) return Verdict(false, "wrong-payouts")
            for (i in stmtPayouts.indices) {
                val sp = stmtPayouts[i].jsonObject
                val wp = wantPayouts[i].jsonObject
                if (sp.getValue("address").jsonPrimitive.content != wp.getValue("address").jsonPrimitive.content ||
                    sp.getValue("amountAtomic").jsonPrimitive.content != wp.getValue("amountAtomic").jsonPrimitive.content
                ) {
                    return Verdict(false, "wrong-payouts")
                }
            }
        }

        return Verdict(true)
    }

    private fun verifyAfterRefundStatement(
        stmt: JsonObject,
        sigHex: String,
        modSigningPublicHex: String,
        want: JsonObject,
    ): Verdict {
        val requiredKeys = setOf(
            "v", "kind", "trade", "round", "rulingId",
            "outcome", "amountAtomic", "buyerPayout", "issuedAt",
        )
        if (stmt.keys != requiredKeys) return Verdict(false, "bad-signature")
        if (!isLowerHex(sigHex, 128) || !isLowerHex(modSigningPublicHex, 64)) {
            return Verdict(false, "bad-signature")
        }
        val msg = ("x2f/ruling-statement-after-refund/v1\u0000" + canonicalJson(stmt)).toByteArray(Charsets.UTF_8)
        if (!ed25519VerifyHex(modSigningPublicHex, msg, sigHex)) {
            return Verdict(false, "bad-signature")
        }

        val stmtTrade = normalizeTradeCode(stmt.getValue("trade").jsonPrimitive.content)
        val wantTrade = normalizeTradeCode(want.getValue("trade").jsonPrimitive.content)
        if (stmtTrade == null || stmtTrade != wantTrade) return Verdict(false, "wrong-trade")

        if (stmt.getValue("amountAtomic").jsonPrimitive.content != want.getValue("amountAtomic").jsonPrimitive.content) {
            return Verdict(false, "wrong-amount")
        }

        if (stmt.getValue("buyerPayout").jsonPrimitive.content != want.getValue("buyerPayout").jsonPrimitive.content) {
            return Verdict(false, "wrong-address")
        }

        return Verdict(true)
    }

    private fun verifySettledStatement(
        stmt: JsonObject,
        sigHex: String,
        modSigningPublicHex: String,
        want: JsonObject,
    ): Verdict {
        val requiredKeys = setOf("v", "trade", "escrowAddress", "kind", "txHash", "txKey")
        if (stmt.keys != requiredKeys) return Verdict(false, "bad-signature")
        if (!isLowerHex(sigHex, 128) || !isLowerHex(modSigningPublicHex, 64)) {
            return Verdict(false, "bad-signature")
        }
        val msg = ("x2f/settled-statement/v1\u0000" + canonicalJson(stmt)).toByteArray(Charsets.UTF_8)
        if (!ed25519VerifyHex(modSigningPublicHex, msg, sigHex)) {
            return Verdict(false, "bad-signature")
        }

        val stmtTrade = normalizeTradeCode(stmt.getValue("trade").jsonPrimitive.content)
        val wantTrade = normalizeTradeCode(want.getValue("trade").jsonPrimitive.content)
        if (stmtTrade == null || stmtTrade != wantTrade) return Verdict(false, "wrong-trade")

        if (stmt.getValue("escrowAddress").jsonPrimitive.content != want.getValue("escrowAddress").jsonPrimitive.content) {
            return Verdict(false, "wrong-escrow")
        }

        val wantKinds = want["kinds"]?.jsonArray?.map { it.jsonPrimitive.content }
        if (wantKinds != null && stmt.getValue("kind").jsonPrimitive.content !in wantKinds) {
            return Verdict(false, "wrong-kind")
        }

        return Verdict(true)
    }

    private fun verifyAttestation(
        att: JsonObject,
        sigHex: String,
        modSigningPublicHex: String,
        me: JsonObject,
    ): Verdict {
        val requiredKeys = setOf("v", "trade", "channels", "participants", "issuedAt", "terms")
        if (att.keys != requiredKeys) return Verdict(false, "bad-signature")
        val issuedAt = att.getValue("issuedAt").jsonPrimitive.content
        if (!ISO_INSTANT_REGEX.matches(issuedAt)) return Verdict(false, "bad-signature")
        if (!isLowerHex(sigHex, 128) || !isLowerHex(modSigningPublicHex, 64)) {
            return Verdict(false, "bad-signature")
        }
        val msg = ("x2f/attestation/v1\u0000" + canonicalJson(att)).toByteArray(Charsets.UTF_8)
        if (!ed25519VerifyHex(modSigningPublicHex, msg, sigHex)) {
            return Verdict(false, "bad-signature")
        }

        // 2. Own slot holds both own keys
        val role = me.getValue("role").jsonPrimitive.content
        val slot = att.getValue("participants").jsonObject[role]?.jsonObject
            ?: return Verdict(false, "not-me")
        if (slot.getValue("signPublic").jsonPrimitive.content != me.getValue("signPublic").jsonPrimitive.content ||
            slot.getValue("boxPublic").jsonPrimitive.content != me.getValue("boxPublic").jsonPrimitive.content
        ) {
            return Verdict(false, "not-me")
        }

        // 3. Trade code
        val attTrade = normalizeTradeCode(att.getValue("trade").jsonPrimitive.content)
        val meTrade = normalizeTradeCode(me.getValue("trade").jsonPrimitive.content)
        if (attTrade == null || attTrade != meTrade) return Verdict(false, "wrong-trade")

        // 4. Exact channel set
        val channels = att.getValue("channels").jsonObject
        if (channels.keys != setOf("escrow", "signals") ||
            channels.getValue("escrow").jsonPrimitive.content != channelFor(attTrade, "escrow") ||
            channels.getValue("signals").jsonPrimitive.content != channelFor(attTrade, "signals")
        ) {
            return Verdict(false, "wrong-channel")
        }

        // 5. Terms vs confirmed deal and own address
        val terms = att.getValue("terms").jsonObject
        val attDeal = terms.getValue("deal").jsonObject
        val meDeal = me.getValue("deal").jsonObject
        val dealMatches =
            attDeal.getValue("poster").jsonPrimitive.content == meDeal.getValue("poster").jsonPrimitive.content &&
                attDeal.getValue("takeAmountAtomic").jsonPrimitive.content == meDeal.getValue("takeAmountAtomic").jsonPrimitive.content &&
                attDeal.getValue("currency").jsonPrimitive.content == meDeal.getValue("currency").jsonPrimitive.content &&
                attDeal.getValue("centsPerXmr").jsonPrimitive.content == meDeal.getValue("centsPerXmr").jsonPrimitive.content &&
                attDeal.getValue("maxFiatCents").jsonPrimitive.content == meDeal.getValue("maxFiatCents").jsonPrimitive.content &&
                attDeal.getValue("methodId").jsonPrimitive.content == me.getValue("methodId").jsonPrimitive.content &&
                terms.getValue("payWindowMin").jsonPrimitive.int == me.getValue("payWindowMin").jsonPrimitive.int
        val ownAddrField = if (role == "buyer") "buyerPayout" else "sellerRefund"
        val addrMatches = terms.getValue(ownAddrField).jsonPrimitive.content == me.getValue("ownAddress").jsonPrimitive.content
        if (!dealMatches || !addrMatches) return Verdict(false, "wrong-terms")

        // 6. issuedAt vs now & identityCreatedAt with 10 min skew
        val issuedMs = Instant.parse(issuedAt).toEpochMilli()
        val nowMs = me.getValue("now").jsonPrimitive.long
        val identityCreatedMs = me.getValue("identityCreatedAt").jsonPrimitive.long
        if (issuedMs > nowMs + ATTESTATION_CLOCK_SKEW_MS ||
            issuedMs < identityCreatedMs - ATTESTATION_CLOCK_SKEW_MS
        ) {
            return Verdict(false, "bad-time")
        }

        return Verdict(true)
    }

    private data class ActivityLogRow(
        val id: String,
        val at: String,
        val actorKind: String,
        val actorId: String?,
        val actorRole: String?,
        val tradeCode: String?,
        val action: String,
        val detail: String,
        val prevHash: String?,
        val hash: String,
    )

    private data class ActivityCheckpoint(val id: String, val hash: String)

    private data class ActivityChainResult(
        val ok: Boolean,
        val headId: String? = null,
        val headHash: String? = null,
        val brokenAt: String? = null,
    )

    private fun parseActivityRow(obj: JsonObject, prevHash: String?, hash: String): ActivityLogRow =
        ActivityLogRow(
            id = obj.getValue("id").jsonPrimitive.content,
            at = obj.getValue("at").jsonPrimitive.content,
            actorKind = obj.getValue("actorKind").jsonPrimitive.content,
            actorId = obj.getValue("actorId").nullableString(),
            actorRole = obj.getValue("actorRole").nullableString(),
            tradeCode = obj.getValue("tradeCode").nullableString(),
            action = obj.getValue("action").jsonPrimitive.content,
            detail = obj.getValue("detail").jsonPrimitive.content,
            prevHash = prevHash,
            hash = hash,
        )

    private fun formatActivityLine(row: ActivityLogRow): String =
        listOf(
            row.id,
            row.at,
            row.actorKind,
            row.actorId.orEmpty(),
            row.actorRole.orEmpty(),
            row.tradeCode.orEmpty(),
            row.action,
            row.detail,
        ).joinToString("|")

    private fun verifyActivityChain(
        rows: List<ActivityLogRow>,
        from: ActivityCheckpoint?,
    ): ActivityChainResult {
        var expectedPrev: String? = null
        var startIndex = 0

        if (from != null) {
            val idx = rows.indexOfFirst { it.id == from.id }
            if (idx < 0) return ActivityChainResult(ok = false, brokenAt = from.id)
            if (rows[idx].hash != from.hash) return ActivityChainResult(ok = false, brokenAt = from.id)
            expectedPrev = from.hash
            startIndex = idx + 1
        }

        var headId: String? = from?.id
        var headHash: String? = from?.hash

        for (i in startIndex until rows.size) {
            val r = rows[i]
            if (r.prevHash != expectedPrev) {
                return ActivityChainResult(ok = false, brokenAt = r.id)
            }
            val line = formatActivityLine(r)
            val hashInput = (r.prevHash?.hexToBytes() ?: ByteArray(0)) + line.toByteArray(Charsets.UTF_8)
            val computed = sha256(hashInput).toLowerHex()
            if (computed != r.hash) {
                return ActivityChainResult(ok = false, brokenAt = r.id)
            }
            expectedPrev = r.hash
            headId = r.id
            headHash = r.hash
        }

        return ActivityChainResult(ok = true, headId = headId, headHash = headHash)
    }

    private fun verifySessionProofCase(
        boundKeySpkiHex: String,
        message: String,
        signatureBase64Url: String,
    ): Boolean {
        // Must have v2 context line
        if (!message.startsWith("x2f-session-proof-v2\n")) return false
        val p1363 = try {
            base64UrlNoPadDecode(signatureBase64Url)
        } catch (_: IllegalArgumentException) {
            return false
        }
        // Strictly 64-byte IEEE-P1363 (r || s); rejects DER-encoded signatures by shape
        if (p1363.size != 64) return false

        return try {
            val pubKey = KeyFactory.getInstance("EC")
                .generatePublic(X509EncodedKeySpec(boundKeySpkiHex.hexToBytes()))
            val der = p1363ToDer(p1363)
            ecdsaP256VerifyDer(pubKey, message.toByteArray(Charsets.UTF_8), der)
        } catch (_: GeneralSecurityException) {
            false
        } catch (_: IllegalArgumentException) {
            false
        }
    }

    // --- Crypto & encoding primitives ---

    private fun sha256(data: ByteArray): ByteArray =
        MessageDigest.getInstance("SHA-256").digest(data)

    private fun ed25519PublicKeyFromRaw(raw32: ByteArray): PublicKey {
        require(raw32.size == 32)
        return KeyFactory.getInstance("Ed25519")
            .generatePublic(X509EncodedKeySpec(ED25519_X509_PREFIX + raw32))
    }

    private fun ed25519Verify(pubKey: PublicKey, message: ByteArray, signature: ByteArray): Boolean {
        if (signature.size != 64) return false
        return try {
            val verifier = Signature.getInstance("Ed25519")
            verifier.initVerify(pubKey)
            verifier.update(message)
            verifier.verify(signature)
        } catch (_: GeneralSecurityException) {
            false
        }
    }

    private fun ed25519VerifyHex(pubHex: String, message: ByteArray, sigHex: String): Boolean {
        if (!isLowerHex(pubHex, 64) || !isLowerHex(sigHex, 128)) return false
        return try {
            ed25519Verify(ed25519PublicKeyFromRaw(pubHex.hexToBytes()), message, sigHex.hexToBytes())
        } catch (_: GeneralSecurityException) {
            false
        }
    }

    /**
     * Converts a 32-byte Ed25519 public key (compressed Edwards y-coordinate in little-endian,
     * sign bit in bit 255) to a 32-byte X25519 Montgomery u-coordinate via u = (1 + y) / (1 - y) mod p.
     */
    private fun ed25519PkToX25519(edPub: ByteArray): ByteArray {
        require(edPub.size == 32)
        val yBytes = edPub.copyOf()
        yBytes[31] = (yBytes[31].toInt() and 0x7F).toByte() // clear sign bit
        // Little-endian unsigned -> BigInteger
        val y = BigInteger(1, yBytes.reversedArray())
        val one = BigInteger.ONE
        val num = one.add(y).mod(CURVE25519_P)
        val den = one.subtract(y).mod(CURVE25519_P)
        val u = num.multiply(den.modInverse(CURVE25519_P)).mod(CURVE25519_P)
        val uBigEndian = u.toByteArray()
        val out = ByteArray(32)
        // Copy big-endian bytes into little-endian 32-byte array
        var srcIdx = uBigEndian.size - 1
        var dstIdx = 0
        while (srcIdx >= 0 && dstIdx < 32) {
            out[dstIdx++] = uBigEndian[srcIdx--]
        }
        return out
    }

    /**
     * libsodium crypto_sign_ed25519_sk_to_curve25519: first 32 bytes of SHA-512(seed), clamped.
     */
    private fun ed25519SeedToX25519Secret(seed: ByteArray): ByteArray {
        val h = MessageDigest.getInstance("SHA-512").digest(seed).copyOfRange(0, 32)
        h[0] = (h[0].toInt() and 248).toByte()
        h[31] = ((h[31].toInt() and 127) or 64).toByte()
        return h
    }

    private fun ecdsaP256VerifyDer(pubKey: PublicKey, message: ByteArray, derSig: ByteArray): Boolean =
        try {
            val sig = Signature.getInstance("SHA256withECDSA")
            sig.initVerify(pubKey)
            sig.update(message)
            sig.verify(derSig)
        } catch (_: GeneralSecurityException) {
            false
        }

    private fun p1363ToDer(p1363: ByteArray): ByteArray {
        require(p1363.size == 64)
        val r = encodeDerInteger(p1363.copyOfRange(0, 32))
        val s = encodeDerInteger(p1363.copyOfRange(32, 64))
        val seqLen = r.size + s.size
        val out = ByteArrayOutputStream()
        out.write(0x30)
        out.write(seqLen)
        out.write(r)
        out.write(s)
        return out.toByteArray()
    }

    private fun encodeDerInteger(raw32: ByteArray): ByteArray {
        var offset = 0
        while (offset < raw32.size - 1 && raw32[offset] == 0.toByte()) {
            offset++
        }
        val needsLeadingZero = (raw32[offset].toInt() and 0x80) != 0
        val len = (raw32.size - offset) + if (needsLeadingZero) 1 else 0
        val out = ByteArrayOutputStream()
        out.write(0x02)
        out.write(len)
        if (needsLeadingZero) out.write(0x00)
        out.write(raw32, offset, raw32.size - offset)
        return out.toByteArray()
    }

    private fun derToP1363(der: ByteArray): ByteArray {
        require(der.size >= 8 && der[0] == 0x30.toByte())
        var pos = 2 // skip 0x30 and seqLen (P-256 DER seqLen is always < 128)
        require(der[pos] == 0x02.toByte())
        val rLen = der[pos + 1].toInt() and 0xFF
        val rBytes = der.copyOfRange(pos + 2, pos + 2 + rLen)
        pos += 2 + rLen
        require(der[pos] == 0x02.toByte())
        val sLen = der[pos + 1].toInt() and 0xFF
        val sBytes = der.copyOfRange(pos + 2, pos + 2 + sLen)

        val out = ByteArray(64)
        copyUnsignedIntToFixed32(rBytes, out, 0)
        copyUnsignedIntToFixed32(sBytes, out, 32)
        return out
    }

    private fun copyUnsignedIntToFixed32(src: ByteArray, dst: ByteArray, dstOffset: Int) {
        var sPos = 0
        while (sPos < src.size && src[sPos] == 0.toByte()) sPos++
        val len = src.size - sPos
        require(len <= 32)
        System.arraycopy(src, sPos, dst, dstOffset + (32 - len), len)
    }

    private fun normalizeTradeCode(raw: String): String? {
        if (raw.any { it.code > 0x7F }) return null
        val sb = StringBuilder(16)
        for (ch in raw) {
            if (ch.isWhitespace() || ch == '-') continue
            val mapped = when (val u = ch.uppercaseChar()) {
                'O' -> '0'
                'I', 'L' -> '1'
                else -> u
            }
            if (mapped !in CROCKFORD_SET) return null
            sb.append(mapped)
        }
        if (sb.length != 16) return null
        val s = sb.toString()
        return "${s.substring(0, 4)}-${s.substring(4, 8)}-${s.substring(8, 12)}-${s.substring(12, 16)}"
    }

    private fun channelFor(code: String, kind: String): String {
        val norm = normalizeTradeCode(code) ?: error("Invalid trade code: $code")
        val ikm = norm.toByteArray(Charsets.UTF_8)
        val info = "x2f/relay-channel/v1/$kind".toByteArray(Charsets.UTF_8)
        // HKDF-Extract with empty salt (= 32 zero bytes for SHA-256)
        val prk = hmacSha256(ByteArray(32), ikm)
        // HKDF-Expand for first block (T(1) = HMAC(PRK, info || 0x01))
        val okm = hmacSha256(prk, info + byteArrayOf(0x01))
        // Encode first 10 bytes (80 bits) as 16 Crockford base32 characters (5 bits each, big-endian)
        val chars = CharArray(16)
        var bitBuf = 0
        var bitCount = 0
        var outIdx = 0
        for (i in 0 until 10) {
            bitBuf = (bitBuf shl 8) or (okm[i].toInt() and 0xFF)
            bitCount += 8
            while (bitCount >= 5) {
                bitCount -= 5
                chars[outIdx++] = CROCKFORD_ALPHABET[(bitBuf ushr bitCount) and 0x1F]
            }
        }
        val raw = String(chars)
        return "${raw.substring(0, 4)}-${raw.substring(4, 8)}-${raw.substring(8, 12)}-${raw.substring(12, 16)}"
    }

    private fun hmacSha256(key: ByteArray, data: ByteArray): ByteArray {
        val mac = Mac.getInstance("HmacSHA256")
        mac.init(SecretKeySpec(key, "HmacSHA256"))
        return mac.doFinal(data)
    }

    private fun canonicalJson(element: JsonElement): String {
        val sb = StringBuilder()
        writeCanonicalJson(element, sb)
        return sb.toString()
    }

    private fun writeCanonicalJson(element: JsonElement, sb: StringBuilder) {
        when (element) {
            is JsonNull -> sb.append("null")
            is JsonPrimitive -> {
                if (element.isString) {
                    writeCanonicalJsonString(element.content, sb)
                } else {
                    sb.append(element.content)
                }
            }
            is JsonArray -> {
                sb.append('[')
                for (i in element.indices) {
                    if (i > 0) sb.append(',')
                    writeCanonicalJson(element[i], sb)
                }
                sb.append(']')
            }
            is JsonObject -> {
                sb.append('{')
                val sortedKeys = element.keys.sorted() // Kotlin String.compareTo is UTF-16 code unit order
                for (i in sortedKeys.indices) {
                    if (i > 0) sb.append(',')
                    val k = sortedKeys[i]
                    writeCanonicalJsonString(k, sb)
                    sb.append(':')
                    writeCanonicalJson(element.getValue(k), sb)
                }
                sb.append('}')
            }
        }
    }

    private fun writeCanonicalJsonString(s: String, sb: StringBuilder) {
        sb.append('"')
        var i = 0
        while (i < s.length) {
            val ch = s[i]
            when {
                ch == '"' -> sb.append("\\\"")
                ch == '\\' -> sb.append("\\\\")
                ch == '\b' -> sb.append("\\b")
                ch == '\u000C' -> sb.append("\\f")
                ch == '\n' -> sb.append("\\n")
                ch == '\r' -> sb.append("\\r")
                ch == '\t' -> sb.append("\\t")
                ch.code < 0x20 -> sb.append("\\u%04x".format(ch.code))
                ch.isHighSurrogate() -> {
                    if (i + 1 < s.length && s[i + 1].isLowSurrogate()) {
                        sb.append(ch).append(s[i + 1])
                        i++
                    } else {
                        sb.append("\\u%04x".format(ch.code))
                    }
                }
                ch.isLowSurrogate() -> sb.append("\\u%04x".format(ch.code))
                else -> sb.append(ch)
            }
            i++
        }
        sb.append('"')
    }

    private fun JsonElement.nullableString(): String? =
        if (this is JsonNull) null else this.jsonPrimitive.content

    private fun isLowerHex(s: String, expectedLen: Int): Boolean =
        s.length == expectedLen && s.all { it in '0'..'9' || it in 'a'..'f' }

    private fun String.hexToBytes(): ByteArray {
        require(length % 2 == 0)
        return ByteArray(length / 2) { i ->
            ((Character.digit(this[i * 2], 16) shl 4) or Character.digit(this[i * 2 + 1], 16)).toByte()
        }
    }

    private fun ByteArray.toLowerHex(): String {
        val hex = "0123456789abcdef"
        val out = CharArray(size * 2)
        for (i in indices) {
            val v = this[i].toInt() and 0xFF
            out[i * 2] = hex[v ushr 4]
            out[i * 2 + 1] = hex[v and 0x0F]
        }
        return String(out)
    }

    private fun base64UrlNoPadEncode(bytes: ByteArray): String =
        Base64.getUrlEncoder().withoutPadding().encodeToString(bytes)

    private fun base64UrlNoPadDecode(s: String): ByteArray {
        if (s.contains('=')) throw IllegalArgumentException("Unexpected padding in base64url")
        return Base64.getUrlDecoder().decode(s)
    }
}
