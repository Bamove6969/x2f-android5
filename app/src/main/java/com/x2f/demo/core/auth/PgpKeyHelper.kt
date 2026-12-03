package com.x2f.demo.core.auth

import java.security.MessageDigest
import java.util.Base64

sealed interface PgpKeyParseResult {
    data class Valid(
        val fingerprintPreview: String,
        val keyType: String,
        val lineCount: Int,
    ) : PgpKeyParseResult

    data class Invalid(
        val reason: String,
    ) : PgpKeyParseResult
}

private const val PGP_PUBLIC_KEY_HEADER = "-----BEGIN PGP PUBLIC KEY BLOCK-----"
private const val PGP_PUBLIC_KEY_FOOTER = "-----END PGP PUBLIC KEY BLOCK-----"
private const val PGP_SIGNED_MESSAGE_HEADER = "-----BEGIN PGP SIGNED MESSAGE-----"
private const val PGP_SIGNATURE_HEADER = "-----BEGIN PGP SIGNATURE-----"
private const val PGP_SIGNATURE_FOOTER = "-----END PGP SIGNATURE-----"

private val ARMOR_HEADER_REGEX = Regex("^[A-Za-z0-9-]+:\\s.*$")
private val CRC24_LINE_REGEX = Regex("^=[A-Za-z0-9+/]{4}$")

/**
 * Parses and validates an ASCII-armored OpenPGP public key block, returning a deterministic
 * SHA-256 display fingerprint formatted in 4-hex-character groups (e.g. `"9F4C 2A18 ..."`).
 */
fun parseArmoredPublicKey(armored: String): PgpKeyParseResult {
    val normalized = armored.replace("\r\n", "\n").replace("\r", "\n").trim()
    if (normalized.isEmpty()) {
        return PgpKeyParseResult.Invalid("Empty PGP public key block")
    }

    val lines = normalized.split("\n")
    if (lines.first().trim() != PGP_PUBLIC_KEY_HEADER) {
        return PgpKeyParseResult.Invalid("Missing PGP public key header")
    }
    if (lines.size < 2 || lines.last().trim() != PGP_PUBLIC_KEY_FOOTER) {
        return PgpKeyParseResult.Invalid("Missing or truncated PGP public key footer")
    }

    val innerLines = lines.subList(1, lines.size - 1)
    val base64Lines = extractArmorBase64Lines(innerLines)
    if (base64Lines.isEmpty()) {
        return PgpKeyParseResult.Invalid("PGP public key body is empty")
    }

    val decodedBytes = decodeBase64Lines(base64Lines)
        ?: return PgpKeyParseResult.Invalid("Invalid Base64 data in PGP public key body")

    if (decodedBytes.isEmpty()) {
        return PgpKeyParseResult.Invalid("PGP public key body is empty")
    }

    val fingerprintPreview = computeDisplayFingerprint(decodedBytes)
    val keyType = detectOpenPgpKeyType(decodedBytes)
    return PgpKeyParseResult.Valid(
        fingerprintPreview = fingerprintPreview,
        keyType = keyType,
        lineCount = lines.size,
    )
}

/**
 * Validates that [submittedText] is a structurally valid PGP clearsigned message whose signed
 * payload contains [challengeToken] and whose signature block contains a valid Base64 payload.
 */
fun validateSignedChallenge(challengeToken: String, submittedText: String): Boolean {
    val expectedToken = challengeToken.trim()
    if (expectedToken.isEmpty() || submittedText.isBlank()) {
        return false
    }

    val normalized = submittedText.replace("\r\n", "\n").replace("\r", "\n").trim()
    val lines = normalized.split("\n")

    val signedHeaderIdx = lines.indexOfFirst { it.trim() == PGP_SIGNED_MESSAGE_HEADER }
    val sigHeaderIdx = lines.indexOfFirst { it.trim() == PGP_SIGNATURE_HEADER }
    val sigFooterIdx = lines.indexOfLast { it.trim() == PGP_SIGNATURE_FOOTER }

    if (signedHeaderIdx < 0 || sigHeaderIdx <= signedHeaderIdx || sigFooterIdx <= sigHeaderIdx) {
        return false
    }

    // Extract message body after optional clearsign headers (e.g. "Hash: SHA256") and blank line.
    val rawMessageLines = lines.subList(signedHeaderIdx + 1, sigHeaderIdx)
    var msgStart = 0
    while (msgStart < rawMessageLines.size && ARMOR_HEADER_REGEX.matches(rawMessageLines[msgStart].trim())) {
        msgStart++
    }
    while (msgStart < rawMessageLines.size && rawMessageLines[msgStart].isBlank()) {
        msgStart++
    }

    val messageBody = rawMessageLines
        .subList(msgStart, rawMessageLines.size)
        .joinToString("\n") { line ->
            // RFC 4880 Section 7.1 dash-escaped text
            if (line.startsWith("- ")) line.removePrefix("- ") else line
        }
        .trim()

    if (!messageBody.contains(expectedToken)) {
        return false
    }

    // Validate the PGP signature block contains non-empty valid Base64.
    val rawSigLines = lines.subList(sigHeaderIdx + 1, sigFooterIdx)
    val sigBase64Lines = extractArmorBase64Lines(rawSigLines)
    if (sigBase64Lines.isEmpty()) {
        return false
    }

    val sigBytes = decodeBase64Lines(sigBase64Lines) ?: return false
    return sigBytes.isNotEmpty()
}

private fun extractArmorBase64Lines(innerLines: List<String>): List<String> {
    var index = 0
    while (index < innerLines.size) {
        val trimmed = innerLines[index].trim()
        if (trimmed.isEmpty() || ARMOR_HEADER_REGEX.matches(trimmed)) {
            index++
        } else {
            break
        }
    }

    val bodyLines = innerLines
        .subList(index, innerLines.size)
        .map { it.trim() }
        .dropLastWhile { it.isEmpty() }

    if (bodyLines.isEmpty()) {
        return emptyList()
    }

    // Strip optional RFC 4880 CRC24 checksum line (e.g. "=ABCD") at the end of the body.
    val withoutCrc = if (CRC24_LINE_REGEX.matches(bodyLines.last())) {
        bodyLines.dropLast(1)
    } else {
        bodyLines
    }

    // Reject internal blank lines or armor headers inside the Base64 payload.
    if (withoutCrc.any { it.isEmpty() || it.contains(' ') || it.contains('\t') }) {
        return emptyList()
    }
    return withoutCrc
}

private fun decodeBase64Lines(base64Lines: List<String>): ByteArray? {
    val joined = base64Lines.joinToString(separator = "")
    if (joined.isEmpty()) {
        return null
    }
    return try {
        Base64.getDecoder().decode(joined)
    } catch (_: IllegalArgumentException) {
        null
    }
}

private fun computeDisplayFingerprint(decodedKeyBytes: ByteArray): String {
    val digest = MessageDigest.getInstance("SHA-256").digest(decodedKeyBytes)
    val hex = digest.take(20).joinToString(separator = "") { byte ->
        "%02X".format(byte.toInt() and 0xFF)
    }
    return hex.chunked(4).joinToString(separator = " ")
}

private fun detectOpenPgpKeyType(decodedKeyBytes: ByteArray): String {
    if (decodedKeyBytes.size < 8) {
        return "OpenPGP"
    }
    val headerByte = decodedKeyBytes[0].toInt() and 0xFF
    if ((headerByte and 0x80) == 0) {
        return "OpenPGP"
    }

    val isNewFormat = (headerByte and 0x40) != 0
    val packetTag = if (isNewFormat) {
        headerByte and 0x3F
    } else {
        (headerByte shr 2) and 0x0F
    }
    if (packetTag != 6) {
        return "OpenPGP"
    }

    val bodyOffset = if (isNewFormat) {
        val lenByte = decodedKeyBytes[1].toInt() and 0xFF
        when {
            lenByte < 192 -> 2
            lenByte < 224 -> 3
            lenByte == 255 -> 6
            else -> return "OpenPGP"
        }
    } else {
        when (headerByte and 0x03) {
            0 -> 2
            1 -> 3
            2 -> 5
            else -> return "OpenPGP"
        }
    }

    // RFC 4880 v4 Public-Key Packet: [version=4][4-byte creation time][1-byte algorithm]
    if (bodyOffset + 5 >= decodedKeyBytes.size) {
        return "OpenPGP"
    }
    val version = decodedKeyBytes[bodyOffset].toInt() and 0xFF
    if (version != 4) {
        return "OpenPGP"
    }
    return when (decodedKeyBytes[bodyOffset + 5].toInt() and 0xFF) {
        1, 2, 3 -> "RSA"
        17 -> "DSA"
        18 -> "ECDH"
        19 -> "ECDSA"
        22 -> "Ed25519"
        else -> "OpenPGP"
    }
}
