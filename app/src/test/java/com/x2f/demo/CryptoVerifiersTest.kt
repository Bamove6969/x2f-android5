package com.x2f.demo

import com.x2f.demo.core.crypto.ChainVerificationResult
import com.x2f.demo.core.crypto.GENESIS_PREV_HASH_HEX
import com.x2f.demo.core.crypto.JcaEd25519RulingVerifier
import com.x2f.demo.core.crypto.LogEntry
import com.x2f.demo.core.crypto.canonicalRulingBytes
import com.x2f.demo.core.crypto.computeEntryHash
import com.x2f.demo.core.crypto.computePayoutPinHash
import com.x2f.demo.core.crypto.isChecksummedMoneroSubaddress
import com.x2f.demo.core.crypto.isValidMoneroAddress
import com.x2f.demo.core.escrow.MoneroNetwork
import com.x2f.demo.core.crypto.verifyChain
import com.x2f.demo.core.security.PayoutOutput
import java.security.KeyPairGenerator
import java.security.Signature
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class CryptoVerifiersTest {

    private val tradeCode = "AB12-CD34-EF56-GH78"
    private val validStandardAddress = "4" + "123456789ABCDEFGHJKLMNPQRSTUVWXYZabcdefghijkmnopqrstuvwxyz".repeat(2).take(94)
    private val validSubaddress = "8" + "987654321ABCDEFGHJKLMNPQRSTUVWXYZabcdefghijkmnopqrstuvwxyz".repeat(2).take(94)
    private val validIntegratedAddress = "4" + "ABCDEFGHJKLMNPQRSTUVWXYZabcdefghijkmnopqrstuvwxyz123456789".repeat(2).take(105)

    private fun buildValidChain(): List<LogEntry> {
        val e1Hash = computeEntryHash(
            seq = 1L,
            event = "trade.created",
            actorKind = "user",
            actorId = "buyer_1",
            payloadJson = """{"tradeCode":"AB12-CD34-EF56-GH78","amountXmr":"1.25"}""",
            prevHashHex = GENESIS_PREV_HASH_HEX,
        )
        val e1 = LogEntry(
            seq = 1L,
            event = "trade.created",
            actorKind = "user",
            actorId = "buyer_1",
            payloadJson = """{"tradeCode":"AB12-CD34-EF56-GH78","amountXmr":"1.25"}""",
            prevHashHex = GENESIS_PREV_HASH_HEX,
            hashHex = e1Hash,
        )

        val e2Hash = computeEntryHash(
            seq = 2L,
            event = "escrow.funded",
            actorKind = "system",
            actorId = "watcher",
            payloadJson = """{"confirmations":10,"atomicAmount":1250000000000}""",
            prevHashHex = e1.hashHex,
        )
        val e2 = LogEntry(
            seq = 2L,
            event = "escrow.funded",
            actorKind = "system",
            actorId = "watcher",
            payloadJson = """{"confirmations":10,"atomicAmount":1250000000000}""",
            prevHashHex = e1.hashHex,
            hashHex = e2Hash,
        )

        val e3Hash = computeEntryHash(
            seq = 3L,
            event = "trade.released",
            actorKind = "user",
            actorId = "seller_1",
            payloadJson = """{"txid":"deadbeef"}""",
            prevHashHex = e2.hashHex,
        )
        val e3 = LogEntry(
            seq = 3L,
            event = "trade.released",
            actorKind = "user",
            actorId = "seller_1",
            payloadJson = """{"txid":"deadbeef"}""",
            prevHashHex = e2.hashHex,
            hashHex = e3Hash,
        )

        return listOf(e1, e2, e3)
    }

    // --- ActivityLogChainVerifier ---

    @Test
    fun verifyChainAcceptsEmptyAndValidMultiEntryChain() {
        assertEquals(ChainVerificationResult.Valid(0), verifyChain(emptyList()))

        val chain = buildValidChain()
        assertEquals(ChainVerificationResult.Valid(3), verifyChain(chain))
    }

    @Test
    fun verifyChainDetectsTamperedPayload() {
        val chain = buildValidChain()
        val tampered = listOf(
            chain[0],
            chain[1].copy(payloadJson = """{"confirmations":10,"atomicAmount":9999999999999}"""),
            chain[2],
        )

        val result = verifyChain(tampered)
        assertTrue("Expected Broken result, got $result", result is ChainVerificationResult.Broken)
        val broken = result as ChainVerificationResult.Broken
        assertEquals(2L, broken.seq)
        assertEquals("tampered-entry-hash", broken.reason)
    }

    @Test
    fun verifyChainDetectsBrokenPrevHashLink() {
        val chain = buildValidChain()
        val fakePrevHash = "f".repeat(64)
        val rehashedEntry3 = chain[2].copy(
            prevHashHex = fakePrevHash,
            hashHex = computeEntryHash(
                seq = chain[2].seq,
                event = chain[2].event,
                actorKind = chain[2].actorKind,
                actorId = chain[2].actorId,
                payloadJson = chain[2].payloadJson,
                prevHashHex = fakePrevHash,
            ),
        )
        val brokenChain = listOf(chain[0], chain[1], rehashedEntry3)

        val result = verifyChain(brokenChain)
        assertEquals(ChainVerificationResult.Broken(3L, "broken-prev-hash-link"), result)
    }

    @Test
    fun verifyChainDetectsNonContiguousSequence() {
        val chain = buildValidChain()
        // Drop seq 2 so sequence jumps 1 -> 3
        val missingMiddle = listOf(chain[0], chain[2])
        val result = verifyChain(missingMiddle)

        assertTrue("Expected Broken result, got $result", result is ChainVerificationResult.Broken)
        val broken = result as ChainVerificationResult.Broken
        assertEquals(3L, broken.seq)
        assertTrue(broken.reason.startsWith("non-contiguous-seq"))
    }

    @Test
    fun computeEntryHashPreventsFieldBoundaryCollisions() {
        val h1 = computeEntryHash(1L, "ab", "c", "id", "{}", GENESIS_PREV_HASH_HEX)
        val h2 = computeEntryHash(1L, "a", "bc", "id", "{}", GENESIS_PREV_HASH_HEX)
        assertNotEquals(h1, h2)
        assertEquals(64, h1.length)
        assertTrue(h1.all { it in '0'..'9' || it in 'a'..'f' })
    }

    // --- Monero Address Validation ---

    @Test
    fun aSubaddressIsDecodedForItsNetworkTagAndChecksum() {
        // monero v0.18.5.1 tests/functional_tests: wallet.py (fakechain = mainnet format) and validate_address.py (stagenet).
        val mainnetSub = "8Bdb75y2MhvbkvaBnG7vYP6DCNneLWcXqNmfPmyyDkavAUUgrHQEAhTNK3jEq69kGPDrd3i5inPivCwTvvA12eQ4SJk9iyy"
        val stagenetSub = "73LhUiix4DVFMcKhsPRG51QmCsv8dYYbL6GcQoLwEEFvPvkVvc7BhebfA4pnEFF9Lq66hwvLqBvpHjTcqvpJMHmmNjPPBqa"
        val stagenetSub2 = "7A1Hr63MfgUa8pkWxueD5xBqhQczkusYiCMYMnJGcGmuQxa7aDBxN1G7iCuLCNB3VPeb2TW7U9FdxB27xKkWKfJ8VhUZthF"
        val mainnetStandard = "44AFFq5kSiGBoZ4NMDwYtN18obc8AemS33DBLWs3H7otXft3XjrpDtQGv7SqSsaBYBb98uNbr2VBBEt7f2wfn3RVGQBEP3A"
        assertTrue(isChecksummedMoneroSubaddress(mainnetSub, MoneroNetwork.MAINNET))
        assertTrue(isChecksummedMoneroSubaddress(mainnetSub, MoneroNetwork.REGTEST))
        assertTrue(isChecksummedMoneroSubaddress(stagenetSub, MoneroNetwork.STAGENET))
        assertTrue(isChecksummedMoneroSubaddress(stagenetSub2, MoneroNetwork.STAGENET))
        // The staff payout screen's mainnet sample is a real subaddress.
        assertTrue(isChecksummedMoneroSubaddress("888tNkZrPN6JsEgekjMnABU4TBzc2Dt29EPAvkRxbANsAnjyPbb3iQ1YBRk1UXcdRsiKc9dhwMVgN5S9cQUiyoogDavup3H", MoneroNetwork.MAINNET))
        // Another network's subaddress, or a standard address, is not a subaddress of this network.
        assertFalse(isChecksummedMoneroSubaddress(stagenetSub, MoneroNetwork.MAINNET))
        assertFalse(isChecksummedMoneroSubaddress(mainnetSub, MoneroNetwork.STAGENET))
        assertFalse(isChecksummedMoneroSubaddress(mainnetStandard, MoneroNetwork.MAINNET))
        // Structurally valid (prefix, length, alphabet) but a typo: the checksum refuses it.
        for (i in listOf(1, 40, 94)) {
            val c = mainnetSub[i]
            val typo = mainnetSub.substring(0, i) + (if (c == 'A') 'B' else 'A') + mainnetSub.substring(i + 1)
            assertTrue(isValidMoneroAddress(typo, MoneroNetwork.MAINNET))
            assertFalse("typo at $i", isChecksummedMoneroSubaddress(typo, MoneroNetwork.MAINNET))
        }
        assertFalse(isChecksummedMoneroSubaddress("", MoneroNetwork.MAINNET))
        assertFalse(isChecksummedMoneroSubaddress("8" + "B".repeat(94), MoneroNetwork.MAINNET))
    }

    @Test
    fun isValidMoneroAddressAcceptsStandardSubaddressAndIntegrated() {
        assertTrue(isValidMoneroAddress(validStandardAddress))
        assertTrue(isValidMoneroAddress(validSubaddress))
        assertTrue(isValidMoneroAddress(validIntegratedAddress))
    }

    @Test
    fun isValidMoneroAddressRejectsInvalidLengthPrefixAndCharacters() {
        val invalidAddresses = listOf(
            "",
            "4" + "A".repeat(93), // 94 chars (too short)
            "4" + "A".repeat(95), // 96 chars (wrong length)
            "8" + "B".repeat(105), // 106 chars starting with 8 (integrated must start with 4)
            "4" + "A".repeat(106), // 107 chars (too long)
            "5" + "A".repeat(94), // invalid prefix
            "9" + "A".repeat(94), // stagenet/testnet prefix, not mainnet
            "4" + "0" + "A".repeat(93), // invalid Base58 '0'
            "8" + "O" + "B".repeat(93), // invalid Base58 'O'
            "4" + "I" + "A".repeat(93), // invalid Base58 'I'
            "8" + "l" + "B".repeat(93), // invalid Base58 'l'
            " $validStandardAddress", // leading whitespace
            "$validStandardAddress ", // trailing whitespace
        )

        for (addr in invalidAddresses) {
            assertFalse("Expected invalid Monero address: $addr", isValidMoneroAddress(addr))
        }
    }

    @Test
    fun isValidMoneroAddressTakesEachNetworksOwnPrefixes() {
        val net = com.x2f.demo.core.escrow.MoneroNetwork.STAGENET
        val main = com.x2f.demo.core.escrow.MoneroNetwork.MAINNET
        // The web's known-good primary addresses (apps/api/src/wallets/address.ts KNOWN_GOOD).
        val webMainnet = "45jbUykptBnFdRdx6S1dYkY8pjefaP2B58TAP6QkBiRXPeMWEJQaN2sjHgyThrvPehRjCgZsLLwhNTZQxLcuW1U97m3N3vS"
        val webStagenet = "53dxXP3XQ8XG2xyKwxE71xMz3twFhBZXXbgPpuhXe8SgQAaqqWhXfnQRv9mLjhiWrZWZbpm9iJtw3D9Z4geYNMVGLfbcDiA"
        val stagenet = listOf(webStagenet, "5" + "A".repeat(94), "7" + "B".repeat(94), "5" + "C".repeat(105))
        val mainnet = listOf(webMainnet, validStandardAddress, validSubaddress, validIntegratedAddress)
        for (a in stagenet) {
            assertTrue("stagenet accepts $a", isValidMoneroAddress(a, net))
            assertFalse("mainnet refuses $a", isValidMoneroAddress(a, main))
            assertFalse("the default is mainnet: $a", isValidMoneroAddress(a))
        }
        for (a in mainnet) {
            assertTrue("mainnet accepts $a", isValidMoneroAddress(a, main))
            assertTrue("the default is mainnet: $a", isValidMoneroAddress(a))
            assertFalse("stagenet refuses $a", isValidMoneroAddress(a, net))
            // Regtest wallets use the mainnet format.
            assertTrue(isValidMoneroAddress(a, com.x2f.demo.core.escrow.MoneroNetwork.REGTEST))
        }
        // Stagenet integrated addresses start with 5 only; testnet (9, A, B) is no app network.
        for (bad in listOf("7" + "C".repeat(105), "9" + "A".repeat(94), "A" + "A".repeat(105), "B" + "A".repeat(94), "5" + "0".repeat(94), "5" + "A".repeat(93))) {
            assertFalse(bad, isValidMoneroAddress(bad, net))
        }
    }

    // --- Payout Pin Hash ---

    @Test
    fun computePayoutPinHashIsDeterministicAndDomainBound() {
        val pin1 = computePayoutPinHash(tradeCode, validStandardAddress, validSubaddress)
        val pin2 = computePayoutPinHash(tradeCode, validStandardAddress, validSubaddress)
        val differentPayout = computePayoutPinHash(tradeCode, validStandardAddress, validIntegratedAddress)
        val differentTrade = computePayoutPinHash("ZZZZ-YYYY-XXXX-WWWW", validStandardAddress, validSubaddress)

        assertEquals(pin1, pin2)
        assertEquals(64, pin1.length)
        assertTrue(pin1.all { it in '0'..'9' || it in 'a'..'f' })
        assertNotEquals(pin1, differentPayout)
        assertNotEquals(pin1, differentTrade)
    }

    // --- Ed25519 Ruling Verification ---

    @Test
    fun ed25519RulingVerifierSignAndVerifyPassAndTamperRejections() {
        val keyGen = KeyPairGenerator.getInstance("Ed25519")
        val modKeyPair = keyGen.generateKeyPair()
        val wrongKeyPair = keyGen.generateKeyPair()

        val outputs = listOf(
            PayoutOutput(validSubaddress, 1_250_000_000_000L),
            PayoutOutput(validStandardAddress, 12_500_000_000L),
        )
        val message = canonicalRulingBytes(
            tradeCode = tradeCode,
            escrowAddress = validStandardAddress,
            round = 1,
            winner = "buyer",
            outputs = outputs,
        )

        val signer = Signature.getInstance("Ed25519")
        signer.initSign(modKeyPair.private)
        signer.update(message)
        val signature = signer.sign()
        assertEquals(64, signature.size)

        val verifier = JcaEd25519RulingVerifier()

        // Valid ruling verifies cleanly
        assertTrue(
            verifier.verifyRuling(
                publicKey = modKeyPair.public,
                tradeCode = tradeCode,
                escrowAddress = validStandardAddress,
                round = 1,
                winner = "buyer",
                outputs = outputs,
                signature = signature,
            ),
        )

        // Tampered winner fails
        assertFalse(
            verifier.verifyRuling(
                publicKey = modKeyPair.public,
                tradeCode = tradeCode,
                escrowAddress = validStandardAddress,
                round = 1,
                winner = "seller",
                outputs = outputs,
                signature = signature,
            ),
        )

        // Tampered round fails
        assertFalse(
            verifier.verifyRuling(
                publicKey = modKeyPair.public,
                tradeCode = tradeCode,
                escrowAddress = validStandardAddress,
                round = 2,
                winner = "buyer",
                outputs = outputs,
                signature = signature,
            ),
        )

        // Tampered output amount fails
        val tamperedOutputs = listOf(
            PayoutOutput(validSubaddress, 1_249_999_999_999L),
            PayoutOutput(validStandardAddress, 12_500_000_001L),
        )
        assertFalse(
            verifier.verifyRuling(
                publicKey = modKeyPair.public,
                tradeCode = tradeCode,
                escrowAddress = validStandardAddress,
                round = 1,
                winner = "buyer",
                outputs = tamperedOutputs,
                signature = signature,
            ),
        )

        // Wrong public key fails
        assertFalse(
            verifier.verifyRuling(
                publicKey = wrongKeyPair.public,
                tradeCode = tradeCode,
                escrowAddress = validStandardAddress,
                round = 1,
                winner = "buyer",
                outputs = outputs,
                signature = signature,
            ),
        )

        // Malformed / truncated signature fails closed without throwing
        assertFalse(
            verifier.verifyRuling(
                publicKey = modKeyPair.public,
                tradeCode = tradeCode,
                escrowAddress = validStandardAddress,
                round = 1,
                winner = "buyer",
                outputs = outputs,
                signature = signature.copyOf(32),
            ),
        )

        // Reconstructing PublicKey from raw 32-byte key (last 32 bytes of X.509 encoding) also verifies
        val encoded = modKeyPair.public.encoded
        val raw32 = encoded.copyOfRange(encoded.size - 32, encoded.size)
        val reconstructedKey = JcaEd25519RulingVerifier.publicKeyFromRaw32Bytes(raw32)
        assertTrue(
            verifier.verifyRuling(
                publicKey = reconstructedKey,
                tradeCode = tradeCode,
                escrowAddress = validStandardAddress,
                round = 1,
                winner = "buyer",
                outputs = outputs,
                signature = signature,
            ),
        )
    }
}
