package com.x2f.demo

import com.x2f.demo.core.crypto.NativeChatProofCrypto
import javax.crypto.AEADBadTagException
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.fail
import org.junit.Test

class NativeChatProofCryptoTest {

    private val tradeCode = "X2F-9A4B-7C2D"
    private val otherTradeCode = "X2F-0000-FFFF"

    @Test
    fun x25519AliceBobSharedSecretParity() {
        val alice = NativeChatProofCrypto.generateX25519KeyPair()
        val bob = NativeChatProofCrypto.generateX25519KeyPair()

        val aliceSecret = NativeChatProofCrypto.deriveTradeSharedSecret(
            myX25519PrivateKey = alice.private,
            peerX25519PublicKey = bob.public,
            tradeCode = tradeCode,
        )
        val bobSecret = NativeChatProofCrypto.deriveTradeSharedSecret(
            myX25519PrivateKey = bob.private,
            peerX25519PublicKey = alice.public,
            tradeCode = tradeCode,
        )

        assertEquals(NativeChatProofCrypto.SHARED_SECRET_BYTES, aliceSecret.size)
        assertArrayEquals(aliceSecret, bobSecret)
        assertFalse(aliceSecret.all { it == 0.toByte() })
    }

    @Test
    fun deriveTradeSharedSecretSeparatesByTradeCode() {
        val alice = NativeChatProofCrypto.generateX25519KeyPair()
        val bob = NativeChatProofCrypto.generateX25519KeyPair()

        val secretTradeA = NativeChatProofCrypto.deriveTradeSharedSecret(alice.private, bob.public, tradeCode)
        val secretTradeB = NativeChatProofCrypto.deriveTradeSharedSecret(alice.private, bob.public, otherTradeCode)

        assertFalse(secretTradeA.contentEquals(secretTradeB))
    }

    @Test
    fun chatMessageRoundTripBetweenAliceAndBob() {
        val alice = NativeChatProofCrypto.generateX25519KeyPair()
        val bob = NativeChatProofCrypto.generateX25519KeyPair()
        val aliceSecret = NativeChatProofCrypto.deriveTradeSharedSecret(alice.private, bob.public, tradeCode)
        val bobSecret = NativeChatProofCrypto.deriveTradeSharedSecret(bob.private, alice.public, tradeCode)

        val message = """{"type":"chat.msg","text":"SEPA instant sent — ref #8472 💶"}"""
        val seq = 42L

        val envelope = NativeChatProofCrypto.encryptChatMessage(
            plaintext = message,
            sharedSecret = aliceSecret,
            tradeCode = tradeCode,
            seq = seq,
        )

        assertEquals(NativeChatProofCrypto.ENVELOPE_VERSION, envelope.version)
        assertEquals(NativeChatProofCrypto.ALGORITHM_AES_256_GCM, envelope.algorithm)
        assertEquals(NativeChatProofCrypto.AES_GCM_NONCE_BYTES, envelope.nonce.size)

        val decrypted = NativeChatProofCrypto.decryptChatMessage(
            envelope = envelope,
            sharedSecret = bobSecret,
            tradeCode = tradeCode,
            seq = seq,
        )
        assertEquals(message, decrypted)

        // Fresh random nonce ensures semantic security for identical plaintext
        val secondEnvelope = NativeChatProofCrypto.encryptChatMessage(message, aliceSecret, tradeCode, seq)
        assertFalse(envelope.nonce.contentEquals(secondEnvelope.nonce))
        assertFalse(envelope.ciphertext.contentEquals(secondEnvelope.ciphertext))
    }

    @Test
    fun proofBlurJpegRoundTripBetweenAliceAndBob() {
        val alice = NativeChatProofCrypto.generateX25519KeyPair()
        val bob = NativeChatProofCrypto.generateX25519KeyPair()
        val aliceSecret = NativeChatProofCrypto.deriveTradeSharedSecret(alice.private, bob.public, tradeCode)
        val bobSecret = NativeChatProofCrypto.deriveTradeSharedSecret(bob.private, alice.public, tradeCode)

        // Synthetic ProofBlur redacted JPEG payload (SOI FF D8 FF E0 ... EOI FF D9)
        val redactedJpeg = ByteArray(4096) { idx -> ((idx * 31 + 17) and 0xFF).toByte() }.apply {
            this[0] = 0xFF.toByte()
            this[1] = 0xD8.toByte()
            this[2] = 0xFF.toByte()
            this[3] = 0xE0.toByte()
            this[size - 2] = 0xFF.toByte()
            this[size - 1] = 0xD9.toByte()
        }
        val proofId = "proof_01JXYZ9876543210"

        val envelope = NativeChatProofCrypto.encryptProofBytes(
            redactedJpeg = redactedJpeg,
            sharedSecret = aliceSecret,
            tradeCode = tradeCode,
            proofId = proofId,
        )

        val decrypted = NativeChatProofCrypto.decryptProofBytes(
            envelope = envelope,
            sharedSecret = bobSecret,
            tradeCode = tradeCode,
            proofId = proofId,
        )

        assertArrayEquals(redactedJpeg, decrypted)
        assertNotEquals(0, envelope.ciphertextBase64().length)
        assertNotEquals(0, envelope.nonceBase64().length)
    }

    @Test(expected = AEADBadTagException::class)
    fun chatDecryptThrowsOnTamperedCiphertext() {
        val secret = deriveSharedSecretPair()
        val envelope = NativeChatProofCrypto.encryptChatMessage("hello", secret, tradeCode, seq = 1L)
        val tampered = envelope.copy(
            ciphertext = envelope.ciphertext.copyOf().also { it[0] = (it[0].toInt() xor 0x01).toByte() },
        )

        NativeChatProofCrypto.decryptChatMessage(tampered, secret, tradeCode, seq = 1L)
    }

    @Test(expected = AEADBadTagException::class)
    fun chatDecryptThrowsOnTamperedNonce() {
        val secret = deriveSharedSecretPair()
        val envelope = NativeChatProofCrypto.encryptChatMessage("hello", secret, tradeCode, seq = 1L)
        val tampered = envelope.copy(
            nonce = envelope.nonce.copyOf().also { it[0] = (it[0].toInt() xor 0x80).toByte() },
        )

        NativeChatProofCrypto.decryptChatMessage(tampered, secret, tradeCode, seq = 1L)
    }

    @Test(expected = AEADBadTagException::class)
    fun chatDecryptThrowsOnWrongTradeCode() {
        val secret = deriveSharedSecretPair()
        val envelope = NativeChatProofCrypto.encryptChatMessage("hello", secret, tradeCode, seq = 7L)

        NativeChatProofCrypto.decryptChatMessage(envelope, secret, otherTradeCode, seq = 7L)
    }

    @Test(expected = AEADBadTagException::class)
    fun chatDecryptThrowsOnWrongSeq() {
        val secret = deriveSharedSecretPair()
        val envelope = NativeChatProofCrypto.encryptChatMessage("hello", secret, tradeCode, seq = 7L)

        NativeChatProofCrypto.decryptChatMessage(envelope, secret, tradeCode, seq = 8L)
    }

    @Test(expected = AEADBadTagException::class)
    fun proofDecryptThrowsOnTamperedCiphertext() {
        val secret = deriveSharedSecretPair()
        val jpeg = byteArrayOf(0xFF.toByte(), 0xD8.toByte(), 0x01, 0x02, 0xFF.toByte(), 0xD9.toByte())
        val envelope = NativeChatProofCrypto.encryptProofBytes(jpeg, secret, tradeCode, proofId = "proof-1")
        val tampered = envelope.copy(
            ciphertext = envelope.ciphertext.copyOf().also {
                it[it.lastIndex] = (it[it.lastIndex].toInt() xor 0xFF).toByte()
            },
        )

        NativeChatProofCrypto.decryptProofBytes(tampered, secret, tradeCode, proofId = "proof-1")
    }

    @Test(expected = AEADBadTagException::class)
    fun proofDecryptThrowsOnWrongTradeCode() {
        val secret = deriveSharedSecretPair()
        val jpeg = byteArrayOf(0xFF.toByte(), 0xD8.toByte(), 0x11, 0x22, 0xFF.toByte(), 0xD9.toByte())
        val envelope = NativeChatProofCrypto.encryptProofBytes(jpeg, secret, tradeCode, proofId = "proof-1")

        NativeChatProofCrypto.decryptProofBytes(envelope, secret, otherTradeCode, proofId = "proof-1")
    }

    @Test(expected = AEADBadTagException::class)
    fun proofDecryptThrowsOnWrongProofId() {
        val secret = deriveSharedSecretPair()
        val jpeg = byteArrayOf(0xFF.toByte(), 0xD8.toByte(), 0x11, 0x22, 0xFF.toByte(), 0xD9.toByte())
        val envelope = NativeChatProofCrypto.encryptProofBytes(jpeg, secret, tradeCode, proofId = "proof-1")

        NativeChatProofCrypto.decryptProofBytes(envelope, secret, tradeCode, proofId = "proof-2")
    }

    @Test
    fun crossDomainReplayBetweenChatAndProofIsRejected() {
        val secret = deriveSharedSecretPair()
        val chatEnvelope = NativeChatProofCrypto.encryptChatMessage("secret", secret, tradeCode, seq = 5L)

        try {
            NativeChatProofCrypto.decryptProofBytes(chatEnvelope, secret, tradeCode, proofId = "5")
            fail("Expected AEADBadTagException when replaying chat envelope as proof")
        } catch (_: AEADBadTagException) {
            // Expected: chat AAD domain ("x2f/chat/v2\0") != proof AAD domain ("x2f/proof/v1\0")
        }
    }

    @Test(expected = AEADBadTagException::class)
    fun decryptWithUnrelatedPartySecretThrows() {
        val alice = NativeChatProofCrypto.generateX25519KeyPair()
        val bob = NativeChatProofCrypto.generateX25519KeyPair()
        val carol = NativeChatProofCrypto.generateX25519KeyPair()

        val aliceBobSecret = NativeChatProofCrypto.deriveTradeSharedSecret(alice.private, bob.public, tradeCode)
        val carolBobSecret = NativeChatProofCrypto.deriveTradeSharedSecret(carol.private, bob.public, tradeCode)

        val envelope = NativeChatProofCrypto.encryptChatMessage("only for bob", aliceBobSecret, tradeCode, seq = 0L)
        NativeChatProofCrypto.decryptChatMessage(envelope, carolBobSecret, tradeCode, seq = 0L)
    }

    private fun deriveSharedSecretPair(): ByteArray {
        val alice = NativeChatProofCrypto.generateX25519KeyPair()
        val bob = NativeChatProofCrypto.generateX25519KeyPair()
        return NativeChatProofCrypto.deriveTradeSharedSecret(alice.private, bob.public, tradeCode)
    }
}
