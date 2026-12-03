package com.x2f.demo.core.crypto

import java.nio.ByteBuffer
import java.security.MessageDigest

/**
 * Default genesis `prevHashHex` (32 zero bytes encoded as 64 lowercase hex characters).
 */
const val GENESIS_PREV_HASH_HEX: String =
    "0000000000000000000000000000000000000000000000000000000000000000"

private const val ACTIVITY_LOG_DOMAIN = "x2f:activity-log:v1"
private const val SHA256_HEX_LENGTH = 64

/**
 * Single tamper-evident entry in X2F's hash-chained `activity_log`.
 */
data class LogEntry(
    val seq: Long,
    val event: String,
    val actorKind: String,
    val actorId: String,
    val payloadJson: String,
    val prevHashHex: String,
    val hashHex: String,
)

/**
 * Outcome of verifying a sequence of hash-chained [LogEntry] records.
 */
sealed class ChainVerificationResult {
    data class Valid(val count: Int) : ChainVerificationResult()
    data class Broken(val seq: Long, val reason: String) : ChainVerificationResult()
}

/**
 * Computes the canonical SHA-256 hex digest for an `activity_log` entry.
 *
 * All variable-length UTF-8 fields are length-prefixed with a 4-byte big-endian length
 * under the `"x2f:activity-log:v1"` domain separator to prevent boundary ambiguity.
 */
fun computeEntryHash(
    seq: Long,
    event: String,
    actorKind: String,
    actorId: String,
    payloadJson: String,
    prevHashHex: String,
): String {
    val digest = MessageDigest.getInstance("SHA-256")
    digest.updateLengthPrefixedUtf8(ACTIVITY_LOG_DOMAIN)
    digest.updateLongBigEndian(seq)
    digest.updateLengthPrefixedUtf8(event)
    digest.updateLengthPrefixedUtf8(actorKind)
    digest.updateLengthPrefixedUtf8(actorId)
    digest.updateLengthPrefixedUtf8(payloadJson)
    digest.updateLengthPrefixedUtf8(prevHashHex.lowercase())
    return digest.digest().toLowerHex()
}

/**
 * Convenience overload computing the canonical SHA-256 hash of [entry].
 */
fun computeEntryHash(entry: LogEntry): String = computeEntryHash(
    seq = entry.seq,
    event = entry.event,
    actorKind = entry.actorKind,
    actorId = entry.actorId,
    payloadJson = entry.payloadJson,
    prevHashHex = entry.prevHashHex,
)

/**
 * Verifies an ordered list of tamper-evident [LogEntry] records starting from `seq == 1`
 * and [expectedGenesisPrevHashHex].
 *
 * Detects:
 * - Missing, duplicated, or out-of-order sequence numbers
 * - Malformed or mismatched `prevHashHex` links
 * - Tampered entry fields or mismatched `hashHex` digests
 */
fun verifyChain(
    entries: List<LogEntry>,
    expectedGenesisPrevHashHex: String = GENESIS_PREV_HASH_HEX,
): ChainVerificationResult {
    if (entries.isEmpty()) {
        return ChainVerificationResult.Valid(0)
    }

    var expectedSeq = 1L
    var expectedPrevHash = expectedGenesisPrevHashHex.lowercase()

    for (entry in entries) {
        if (entry.seq != expectedSeq) {
            return ChainVerificationResult.Broken(
                seq = entry.seq,
                reason = "non-contiguous-seq: expected $expectedSeq, got ${entry.seq}",
            )
        }

        val normalizedPrevHash = entry.prevHashHex.lowercase()
        if (!isValidSha256Hex(normalizedPrevHash) ||
            !constantTimeHexEquals(normalizedPrevHash, expectedPrevHash)
        ) {
            return ChainVerificationResult.Broken(
                seq = entry.seq,
                reason = "broken-prev-hash-link",
            )
        }

        val expectedHash = computeEntryHash(entry)
        val normalizedHash = entry.hashHex.lowercase()
        if (!isValidSha256Hex(normalizedHash) ||
            !constantTimeHexEquals(normalizedHash, expectedHash)
        ) {
            return ChainVerificationResult.Broken(
                seq = entry.seq,
                reason = "tampered-entry-hash",
            )
        }

        expectedPrevHash = expectedHash
        expectedSeq += 1L
    }

    return ChainVerificationResult.Valid(entries.size)
}

internal fun MessageDigest.updateLengthPrefixedUtf8(value: String) {
    val bytes = value.toByteArray(Charsets.UTF_8)
    update(ByteBuffer.allocate(Int.SIZE_BYTES).putInt(bytes.size).array())
    update(bytes)
}

internal fun MessageDigest.updateLongBigEndian(value: Long) {
    update(ByteBuffer.allocate(Long.SIZE_BYTES).putLong(value).array())
}

internal fun ByteArray.toLowerHex(): String {
    val hexChars = "0123456789abcdef"
    val out = CharArray(size * 2)
    for (i in indices) {
        val v = this[i].toInt() and 0xFF
        out[i * 2] = hexChars[v ushr 4]
        out[i * 2 + 1] = hexChars[v and 0x0F]
    }
    return String(out)
}

private fun isValidSha256Hex(value: String): Boolean {
    if (value.length != SHA256_HEX_LENGTH) return false
    return value.all { ch -> ch in '0'..'9' || ch in 'a'..'f' }
}

private fun constantTimeHexEquals(a: String, b: String): Boolean =
    MessageDigest.isEqual(a.toByteArray(Charsets.US_ASCII), b.toByteArray(Charsets.US_ASCII))
