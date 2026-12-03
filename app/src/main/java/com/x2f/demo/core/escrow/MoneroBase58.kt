package com.x2f.demo.core.escrow

import java.math.BigInteger

/**
 * Monero's block base58 (8-byte blocks to 11 characters, last block shorter), as used by
 * addresses and multisig kex messages. Kept minimal: just enough to read the signer key
 * out of a `MultisigxV2R1` round-1 message.
 */
internal object MoneroBase58 {
    private const val ALPHABET = "123456789ABCDEFGHJKLMNPQRSTUVWXYZabcdefghijkmnopqrstuvwxyz"
    private const val FULL_BLOCK_BYTES = 8
    private const val FULL_ENCODED_BLOCK = 11

    /** Encoded length for a block of 0..8 bytes. */
    private val ENCODED_BLOCK_SIZES = intArrayOf(0, 2, 3, 5, 6, 7, 9, 10, 11)
    private val BASE = BigInteger.valueOf(58)

    fun encode(data: ByteArray): String {
        val out = StringBuilder()
        var offset = 0
        while (offset < data.size) {
            val size = minOf(FULL_BLOCK_BYTES, data.size - offset)
            var value = BigInteger(1, data.copyOfRange(offset, offset + size))
            val chars = CharArray(ENCODED_BLOCK_SIZES[size]) { ALPHABET[0] }
            var i = chars.size - 1
            while (value.signum() > 0) {
                val (q, r) = value.divideAndRemainder(BASE)
                chars[i--] = ALPHABET[r.toInt()]
                value = q
            }
            out.append(chars)
            offset += size
        }
        return out.toString()
    }

    /** Returns null for any invalid character, block length or block overflow. */
    fun decode(text: String): ByteArray? {
        val out = java.io.ByteArrayOutputStream()
        var offset = 0
        while (offset < text.length) {
            val encodedSize = minOf(FULL_ENCODED_BLOCK, text.length - offset)
            val byteSize = ENCODED_BLOCK_SIZES.indexOf(encodedSize)
            if (byteSize <= 0) return null
            var value = BigInteger.ZERO
            for (idx in offset until offset + encodedSize) {
                val digit = ALPHABET.indexOf(text[idx])
                if (digit < 0) return null
                value = value.multiply(BASE).add(BigInteger.valueOf(digit.toLong()))
            }
            if (value.bitLength() > byteSize * 8) return null
            val raw = value.toByteArray().dropWhile { it == 0.toByte() }.toByteArray()
            out.write(ByteArray(byteSize - raw.size))
            out.write(raw)
            offset += encodedSize
        }
        return out.toByteArray()
    }
}
