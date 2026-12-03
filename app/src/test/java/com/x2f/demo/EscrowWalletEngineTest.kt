package com.x2f.demo

import com.x2f.demo.core.crypto.canonicalRulingBytes
import com.x2f.demo.core.crypto.isValidMoneroAddress
import com.x2f.demo.core.escrow.SignTxResult
import com.x2f.demo.core.escrow.StagingEscrowWalletEngine
import com.x2f.demo.core.escrow.WalletEngineMode
import com.x2f.demo.core.security.EscrowOutcome
import com.x2f.demo.core.security.PayoutOutput
import java.security.KeyPairGenerator
import java.security.PrivateKey
import java.security.Signature
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test

class EscrowWalletEngineTest {

    private val engine = StagingEscrowWalletEngine()

    private val tradeCode = "X2F-9910-ABCD-4242"
    private val buyerPayoutAddress =
        "4" + "123456789ABCDEFGHJKLMNPQRSTUVWXYZabcdefghijkmnopqrstuvwxyz".repeat(2).take(94)
    private val attackerAddress =
        "4" + "987654321ABCDEFGHJKLMNPQRSTUVWXYZabcdefghijkmnopqrstuvwxyz".repeat(2).take(94)
    private val unsignedTxHex = "deadbeef0102030405060708090a0b0c"

    private fun signEd25519(privateKey: PrivateKey, message: ByteArray): ByteArray {
        val signer = Signature.getInstance("Ed25519")
        signer.initSign(privateKey)
        signer.update(message)
        return signer.sign()
    }

    @Test
    fun prepareAndMakeMultisigProducesValid95CharMoneroSubaddress() = runBlocking {
        assertEquals(WalletEngineMode.STAGING_TEST, engine.mode)

        val prep = engine.prepareMultisig(tradeCode)
        assertEquals(tradeCode, prep.tradeCode)
        assertTrue(prep.localMultisigInfo.isNotBlank())
        assertEquals(64, prep.localPublicKeyHex.length)

        val peer1 = "MultisigV1peer1infoabc123"
        val peer2 = "MultisigV1peer2infoxyz789"
        val addressResult = engine.makeMultisig(tradeCode, listOf(peer1, peer2))
        val reversedOrderResult = engine.makeMultisig(tradeCode, listOf(peer2, peer1))

        assertEquals(tradeCode, addressResult.tradeCode)
        assertEquals(2, addressResult.threshold)
        assertEquals(3, addressResult.totalSigners)
        assertEquals(95, addressResult.escrowAddress.length)
        assertTrue(
            "Expected subaddress starting with '8', got ${addressResult.escrowAddress}",
            addressResult.escrowAddress.startsWith("8"),
        )
        assertTrue(
            "Expected valid Monero address, got ${addressResult.escrowAddress}",
            isValidMoneroAddress(addressResult.escrowAddress),
        )
        assertEquals(addressResult.escrowAddress, reversedOrderResult.escrowAddress)
    }

    @Test
    fun makeMultisigRequiresExactlyTwoPeerInfosForTwoOfThree() = runBlocking {
        val invalidPeerLists = listOf(
            emptyList(),
            listOf("MultisigV1onlyone"),
            listOf("MultisigV1p1", "MultisigV1p2", "MultisigV1p3"),
            listOf("MultisigV1p1", "   "),
        )

        for (peers in invalidPeerLists) {
            try {
                engine.makeMultisig(tradeCode, peers)
                fail("Expected IllegalArgumentException for peers=$peers")
            } catch (_: IllegalArgumentException) {
                // Expected
            }
        }
    }

    @Test
    fun cosignTransactionRefusesReleaseWhenPayoutNotPinned() = runBlocking {
        val escrowAddress = engine.makeMultisig(
            tradeCode,
            listOf("MultisigV1peerA", "MultisigV1peerB"),
        ).escrowAddress

        val result = engine.cosignTransaction(
            tradeCode = tradeCode,
            escrowAddress = escrowAddress,
            outcome = EscrowOutcome.RELEASE,
            ownRole = "buyer",
            ownPayoutAddress = buyerPayoutAddress,
            payoutPinned = false,
            outputs = listOf(PayoutOutput(buyerPayoutAddress, 1_500_000_000_000L)),
            ruling = null,
            firstRecordedWinner = null,
            unsignedTxHex = unsignedTxHex,
        )

        assertEquals(SignTxResult.Refused("payout-not-confirmed"), result)
    }

    @Test
    fun cosignTransactionRefusesReleaseWhenDestinationMismatchesOwnPayoutAddress() = runBlocking {
        val escrowAddress = engine.makeMultisig(
            tradeCode,
            listOf("MultisigV1peerA", "MultisigV1peerB"),
        ).escrowAddress

        val result = engine.cosignTransaction(
            tradeCode = tradeCode,
            escrowAddress = escrowAddress,
            outcome = EscrowOutcome.RELEASE,
            ownRole = "buyer",
            ownPayoutAddress = buyerPayoutAddress,
            payoutPinned = true,
            outputs = listOf(PayoutOutput(attackerAddress, 1_500_000_000_000L)),
            ruling = null,
            firstRecordedWinner = null,
            unsignedTxHex = unsignedTxHex,
        )

        assertEquals(SignTxResult.Refused("missing-buyer-payout"), result)
    }

    @Test
    fun cosignTransactionAllowsReleaseWhenPayoutPinnedAndDestinationMatches() = runBlocking {
        val escrowAddress = engine.makeMultisig(
            tradeCode,
            listOf("MultisigV1peerA", "MultisigV1peerB"),
        ).escrowAddress

        val outputs = listOf(PayoutOutput(buyerPayoutAddress, 1_500_000_000_000L))
        val first = engine.cosignTransaction(
            tradeCode = tradeCode,
            escrowAddress = escrowAddress,
            outcome = EscrowOutcome.RELEASE,
            ownRole = "buyer",
            ownPayoutAddress = buyerPayoutAddress,
            payoutPinned = true,
            outputs = outputs,
            ruling = null,
            firstRecordedWinner = null,
            unsignedTxHex = unsignedTxHex,
        )
        val second = engine.cosignTransaction(
            tradeCode = tradeCode,
            escrowAddress = escrowAddress,
            outcome = EscrowOutcome.RELEASE,
            ownRole = "buyer",
            ownPayoutAddress = buyerPayoutAddress,
            payoutPinned = true,
            outputs = outputs,
            ruling = null,
            firstRecordedWinner = null,
            unsignedTxHex = unsignedTxHex,
        )

        assertTrue("Expected Signed result, got $first", first is SignTxResult.Signed)
        val signed = first as SignTxResult.Signed
        assertTrue(signed.signedTxHex.startsWith(unsignedTxHex))
        assertTrue(signed.signedTxHex.length > unsignedTxHex.length)
        assertEquals(64, signed.txHash.length)
        assertTrue(signed.txHash.all { it in '0'..'9' || it in 'a'..'f' })
        assertEquals(first, second)
    }

    @Test
    fun verifyAndCosignRulingAllowsValidEd25519SignatureAndRefusesTamperedBytesOrWrongKey() = runBlocking {
        val keyGen = KeyPairGenerator.getInstance("Ed25519")
        val moderatorKeyPair = keyGen.generateKeyPair()
        val wrongKeyPair = keyGen.generateKeyPair()

        val escrowAddress = engine.makeMultisig(
            tradeCode,
            listOf("MultisigV1peerA", "MultisigV1peerB"),
        ).escrowAddress
        val outputs = listOf(PayoutOutput(buyerPayoutAddress, 2_000_000_000_000L))
        val canonicalBytes = canonicalRulingBytes(
            tradeCode = tradeCode,
            escrowAddress = escrowAddress,
            round = 1,
            winner = "buyer",
            outputs = outputs,
        )
        val validSignature = signEd25519(moderatorKeyPair.private, canonicalBytes)

        // 1. Valid Ed25519 signature -> Signed
        val validResult = engine.verifyAndCosignRuling(
            tradeCode = tradeCode,
            escrowAddress = escrowAddress,
            outcome = EscrowOutcome.DISPUTE_BUYER,
            ownRole = "buyer",
            ownPayoutAddress = buyerPayoutAddress,
            payoutPinned = true,
            outputs = outputs,
            rulingRound = 1,
            rulingWinner = "buyer",
            rulingMessageBytes = canonicalBytes,
            rulingSignature = validSignature,
            moderationPublicKey = moderatorKeyPair.public,
            unsignedTxHex = unsignedTxHex,
        )
        assertTrue("Expected Signed for valid Ed25519 ruling, got $validResult", validResult is SignTxResult.Signed)
        assertEquals(64, (validResult as SignTxResult.Signed).txHash.length)

        // 2. Tampered ruling bytes -> Refused
        val tamperedBytes = canonicalBytes.copyOf()
        tamperedBytes[tamperedBytes.lastIndex] = (tamperedBytes.last().toInt() xor 0xFF).toByte()
        val tamperedResult = engine.verifyAndCosignRuling(
            tradeCode = tradeCode,
            escrowAddress = escrowAddress,
            outcome = EscrowOutcome.DISPUTE_BUYER,
            ownRole = "buyer",
            ownPayoutAddress = buyerPayoutAddress,
            payoutPinned = true,
            outputs = outputs,
            rulingRound = 1,
            rulingWinner = "buyer",
            rulingMessageBytes = tamperedBytes,
            rulingSignature = validSignature,
            moderationPublicKey = moderatorKeyPair.public,
            unsignedTxHex = unsignedTxHex,
        )
        assertEquals(SignTxResult.Refused("unverified-ruling-signature"), tamperedResult)

        // 3. Wrong public key -> Refused
        val wrongKeyResult = engine.verifyAndCosignRuling(
            tradeCode = tradeCode,
            escrowAddress = escrowAddress,
            outcome = EscrowOutcome.DISPUTE_BUYER,
            ownRole = "buyer",
            ownPayoutAddress = buyerPayoutAddress,
            payoutPinned = true,
            outputs = outputs,
            rulingRound = 1,
            rulingWinner = "buyer",
            rulingMessageBytes = canonicalBytes,
            rulingSignature = validSignature,
            moderationPublicKey = wrongKeyPair.public,
            unsignedTxHex = unsignedTxHex,
        )
        assertEquals(SignTxResult.Refused("unverified-ruling-signature"), wrongKeyResult)
    }
}
