package com.x2f.demo.core.crypto

import com.x2f.demo.core.escrow.MoneroBase58
import com.x2f.demo.core.escrow.MoneroNetwork
import com.x2f.demo.core.security.PayoutOutput
import java.io.ByteArrayOutputStream
import java.nio.ByteBuffer
import java.security.GeneralSecurityException
import java.security.KeyFactory
import java.security.MessageDigest
import java.security.PublicKey
import java.security.Signature
import java.security.spec.X509EncodedKeySpec
import org.bouncycastle.crypto.digests.KeccakDigest

private const val PAYOUT_PIN_DOMAIN = "x2f:payout-pin:v1"
private const val MODERATION_RULING_DOMAIN = "x2f:moderation-ruling:v1"

private const val MONERO_STANDARD_OR_SUBADDRESS_LEN = 95
private const val MONERO_INTEGRATED_ADDRESS_LEN = 106
private const val ED25519_SIGNATURE_LEN = 64
private const val ED25519_RAW_PUBLIC_KEY_LEN = 32

/**
 * Monero Base58 alphabet (excludes ambiguous characters `0`, `O`, `I`, `l`).
 */
private val MONERO_BASE58_CHARS: Set<Char> =
    "123456789ABCDEFGHJKLMNPQRSTUVWXYZabcdefghijkmnopqrstuvwxyz".toSet()

/**
 * RFC 8410 ASN.1 SubjectPublicKeyInfo DER header for a 32-byte Ed25519 public key.
 */
private val ED25519_X509_PREFIX: ByteArray = byteArrayOf(
    0x30, 0x2A, 0x30, 0x05, 0x06, 0x03, 0x2B, 0x65, 0x70, 0x03, 0x21, 0x00,
)

/**
 * The first Base58 character of each address kind on [network]: the encoded network byte (Monero
 * `cryptonote_config.h`), as the web's `apps/api/src/wallets/address.ts` checks it through
 * `MoneroUtils.isValidAddress(address, networkType)`.
 *
 * | network | standard (tag) | subaddress (tag) | integrated (tag) |
 * |---|---|---|---|
 * | mainnet | `4` (18) | `8` (42) | `4` (19) |
 * | stagenet | `5` (24) | `7` (36) | `5` (25) |
 *
 * Regtest wallets use the mainnet format ([MoneroNetwork.REGTEST]).
 */
class MoneroAddressPrefixes private constructor(val standard: Char, val subaddress: Char, val integrated: Char) {
    companion object {
        private val MAINNET = MoneroAddressPrefixes('4', '8', '4')
        private val STAGENET = MoneroAddressPrefixes('5', '7', '5')

        fun of(network: MoneroNetwork): MoneroAddressPrefixes = when (network) {
            MoneroNetwork.MAINNET, MoneroNetwork.REGTEST -> MAINNET
            MoneroNetwork.STAGENET -> STAGENET
        }
    }
}

/**
 * Structural validator for Monero addresses of [network] (the build's network, `-Px2f.moneroNetwork`;
 * [MoneroAddressPrefixes]):
 * - 95-character Base58 standard address (mainnet `4`, stagenet `5`)
 * - 95-character Base58 subaddress (mainnet `8`, stagenet `7`)
 * - 106-character Base58 integrated address (mainnet `4`, stagenet `5`)
 *
 * An address of another network is refused. Rejects any character outside the Monero Base58 alphabet
 * (including `0`, `O`, `I`, `l`, whitespace, and punctuation).
 */
fun isValidMoneroAddress(address: String, network: MoneroNetwork = MoneroNetwork.MAINNET): Boolean {
    val p = MoneroAddressPrefixes.of(network)
    val validLengthAndPrefix = when (address.length) {
        MONERO_STANDARD_OR_SUBADDRESS_LEN -> address[0] == p.standard || address[0] == p.subaddress
        MONERO_INTEGRATED_ADDRESS_LEN -> address[0] == p.integrated
        else -> false
    }
    if (!validLengthAndPrefix) return false
    return address.all { it in MONERO_BASE58_CHARS }
}

/** A decoded standard address or subaddress: network tag, spend key, view key, checksum (1 + 32 + 32 + 4). */
private const val MONERO_DECODED_ADDRESS_LEN = 69
private const val MONERO_CHECKSUM_LEN = 4

/** The subaddress network tag (`cryptonote_config.h` `CRYPTONOTE_PUBLIC_SUBADDRESS_BASE58_PREFIX`). */
private fun subaddressTag(network: MoneroNetwork): Int = when (network) {
    MoneroNetwork.MAINNET, MoneroNetwork.REGTEST -> 42
    MoneroNetwork.STAGENET -> 36
}

/** The standard (primary) address network tag (`cryptonote_config.h` `CRYPTONOTE_PUBLIC_ADDRESS_BASE58_PREFIX`). */
internal fun standardAddressTag(network: MoneroNetwork): Int = when (network) {
    MoneroNetwork.MAINNET, MoneroNetwork.REGTEST -> 18
    MoneroNetwork.STAGENET -> 24
}

/** The first 4 bytes of Keccak-256 (Monero's `cn_fast_hash`) over [body]: a decoded address's checksum. */
internal fun moneroAddressChecksum(body: ByteArray): ByteArray {
    val hash = ByteArray(32)
    KeccakDigest(256).apply { update(body, 0, body.size) }.doFinal(hash, 0)
    return hash.copyOf(MONERO_CHECKSUM_LEN)
}

/**
 * A 95-character address decoded: its Base58 payload is 69 bytes, its network tag (byte 0) is [tag], and its last 4
 * bytes are the first 4 of Keccak-256 over the rest. A one-character typo that keeps the prefix fails here.
 */
private fun isChecksummedWithTag(address: String, tag: Int): Boolean {
    val raw = MoneroBase58.decode(address) ?: return false
    if (raw.size != MONERO_DECODED_ADDRESS_LEN || (raw[0].toInt() and 0xff) != tag) return false
    val body = MONERO_DECODED_ADDRESS_LEN - MONERO_CHECKSUM_LEN
    return MessageDigest.isEqual(moneroAddressChecksum(raw.copyOf(body)), raw.copyOfRange(body, MONERO_DECODED_ADDRESS_LEN))
}

/**
 * A subaddress of [network], decoded: [isValidMoneroAddress]'s structural checks, then the Base58 payload's
 * network tag must be [network]'s subaddress tag (mainnet 42, stagenet 36) and its last 4 bytes the first 4 of
 * Keccak-256 (Monero's `cn_fast_hash`) over the rest. A one-character typo that keeps the prefix fails here.
 */
fun isChecksummedMoneroSubaddress(address: String, network: MoneroNetwork = MoneroNetwork.MAINNET): Boolean {
    if (address.length != MONERO_STANDARD_OR_SUBADDRESS_LEN || !isValidMoneroAddress(address, network)) return false
    return isChecksummedWithTag(address, subaddressTag(network))
}

/**
 * A standard (primary) address of [network], decoded, as a 2-of-3 multisig wallet's address is: [isValidMoneroAddress]'s
 * structural checks, then the network tag must be [network]'s standard tag (mainnet and regtest 18, stagenet 24) and
 * the checksum must hold. A subaddress, an integrated address or another network's address is refused.
 */
fun isChecksummedMoneroStandardAddress(address: String, network: MoneroNetwork = MoneroNetwork.MAINNET): Boolean {
    if (address.length != MONERO_STANDARD_OR_SUBADDRESS_LEN || !isValidMoneroAddress(address, network)) return false
    return isChecksummedWithTag(address, standardAddressTag(network))
}

/**
 * Computes the deterministic SHA-256 hex digest binding a trade's pinned payout address
 * to its trade code and multisig escrow address under domain `"x2f:payout-pin:v1"`.
 */
fun computePayoutPinHash(
    tradeCode: String,
    escrowAddress: String,
    payoutAddress: String,
): String {
    val digest = MessageDigest.getInstance("SHA-256")
    digest.updateLengthPrefixedUtf8(PAYOUT_PIN_DOMAIN)
    digest.updateLengthPrefixedUtf8(tradeCode)
    digest.updateLengthPrefixedUtf8(escrowAddress)
    digest.updateLengthPrefixedUtf8(payoutAddress)
    return digest.digest().toLowerHex()
}

/**
 * Builds the canonical, length-prefixed UTF-8/big-endian byte representation of a moderation
 * ruling signed by the pinned moderation Ed25519 key.
 */
fun canonicalRulingBytes(
    tradeCode: String,
    escrowAddress: String,
    round: Int,
    winner: String,
    outputs: List<PayoutOutput>,
): ByteArray {
    val out = ByteArrayOutputStream()
    out.writeLengthPrefixedUtf8(MODERATION_RULING_DOMAIN)
    out.writeLengthPrefixedUtf8(tradeCode)
    out.writeLengthPrefixedUtf8(escrowAddress)
    out.writeIntBigEndian(round)
    out.writeLengthPrefixedUtf8(winner)
    out.writeIntBigEndian(outputs.size)
    for (output in outputs) {
        out.writeLengthPrefixedUtf8(output.address)
        out.writeLongBigEndian(output.atomicAmount)
    }
    return out.toByteArray()
}

/**
 * On-device Ed25519 signature verifier for moderation dispute rulings.
 */
interface Ed25519RulingVerifier {
    /**
     * Verifies [signature] over arbitrary [message] bytes against [publicKey].
     */
    fun verify(
        publicKey: PublicKey,
        message: ByteArray,
        signature: ByteArray,
    ): Boolean

    /**
     * Verifies [signature] over the canonical encoding of a moderation ruling.
     */
    fun verifyRuling(
        publicKey: PublicKey,
        tradeCode: String,
        escrowAddress: String,
        round: Int,
        winner: String,
        outputs: List<PayoutOutput>,
        signature: ByteArray,
    ): Boolean = verify(
        publicKey = publicKey,
        message = canonicalRulingBytes(
            tradeCode = tradeCode,
            escrowAddress = escrowAddress,
            round = round,
            winner = winner,
            outputs = outputs,
        ),
        signature = signature,
    )
}

/**
 * JCA-backed [Ed25519RulingVerifier] using Java 17 / Android `Signature.getInstance("Ed25519")`.
 *
 * Fails closed (returns `false`) on malformed keys, non-64-byte signatures, or JCA errors.
 */
class JcaEd25519RulingVerifier : Ed25519RulingVerifier {
    override fun verify(
        publicKey: PublicKey,
        message: ByteArray,
        signature: ByteArray,
    ): Boolean {
        if (signature.size != ED25519_SIGNATURE_LEN) return false
        return try {
            val verifier = Signature.getInstance("Ed25519")
            verifier.initVerify(publicKey)
            verifier.update(message)
            verifier.verify(signature)
        } catch (_: GeneralSecurityException) {
            false
        } catch (_: IllegalArgumentException) {
            false
        }
    }

    companion object {
        /**
         * Wraps a raw 32-byte Ed25519 public key into a JCA [PublicKey] using its RFC 8410
         * X.509 SubjectPublicKeyInfo encoding.
         */
        fun publicKeyFromRaw32Bytes(rawPublicKey: ByteArray): PublicKey {
            require(rawPublicKey.size == ED25519_RAW_PUBLIC_KEY_LEN) {
                "Expected $ED25519_RAW_PUBLIC_KEY_LEN-byte raw Ed25519 public key, got ${rawPublicKey.size}"
            }
            val x509Bytes = ED25519_X509_PREFIX + rawPublicKey
            return publicKeyFromX509Bytes(x509Bytes)
        }

        /**
         * Decodes an X.509 SubjectPublicKeyInfo DER-encoded Ed25519 [PublicKey].
         */
        fun publicKeyFromX509Bytes(x509Bytes: ByteArray): PublicKey =
            KeyFactory.getInstance("Ed25519").generatePublic(X509EncodedKeySpec(x509Bytes))
    }
}

private fun ByteArrayOutputStream.writeLengthPrefixedUtf8(value: String) {
    val bytes = value.toByteArray(Charsets.UTF_8)
    writeIntBigEndian(bytes.size)
    write(bytes)
}

private fun ByteArrayOutputStream.writeIntBigEndian(value: Int) {
    write(ByteBuffer.allocate(Int.SIZE_BYTES).putInt(value).array())
}

private fun ByteArrayOutputStream.writeLongBigEndian(value: Long) {
    write(ByteBuffer.allocate(Long.SIZE_BYTES).putLong(value).array())
}
