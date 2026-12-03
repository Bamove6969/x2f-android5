package com.x2f.demo.core.security

/**
 * Categories of sensitive personal or payment data guarded before sending in chat or notes.
 */
enum class SensitiveKind {
    EMAIL,
    PHONE,
    IBAN,
    CARD_NUMBER,
    MONERO_ADDRESS,
}

private val MONERO_ADDRESS_REGEX = Regex("""(?<![A-Za-z0-9])[48][1-9A-HJ-NP-Za-km-z]{94}(?![A-Za-z0-9])""")
private val EMAIL_REGEX = Regex("""\b[A-Za-z0-9._%+-]+@[A-Za-z0-9.-]+\.[A-Za-z]{2,}\b""")
private val IBAN_REGEX = Regex("""(?<![A-Za-z0-9])[A-Z]{2}\d{2}(?:[ -]?[A-Z0-9]){11,30}(?![A-Za-z0-9])""")
private val CARD_NUMBER_REGEX = Regex("""(?<![+\dA-Za-z])(?:\d[ -]?){12,18}\d(?![\dA-Za-z])""")
private val PHONE_INTL_REGEX = Regex("""(?<!\d)\+\d(?:[ .\-()]?\d){6,14}(?!\d)""")
private val PHONE_LOCAL_REGEX = Regex("""(?<![+\dA-Za-z])(?:\(\d{2,4}\)[ .\-]?|\d{2,4}[ .\-])\d{2,4}[ .\-]?\d{3,4}(?![\dA-Za-z])""")
private val PHONE_PLAIN_REGEX = Regex("""(?<![+\dA-Za-z])\d{10,12}(?![\dA-Za-z])""")
private val ISO_DATE_REGEX = Regex("""^\d{4}-\d{2}-\d{2}$""")

/**
 * Scans [input] for sensitive personal/payment identifiers and returns all detected
 * [SensitiveKind] categories (deduplicated, in enum declaration order).
 *
 * Higher-specificity tokens (Monero addresses, emails, IBANs, card numbers) are masked
 * before running lower-specificity detectors so that e.g. digits inside an IBAN or card
 * number do not trigger false-positive phone matches.
 */
fun detectSensitiveText(input: String): List<SensitiveKind> {
    if (input.isBlank()) return emptyList()

    val found = linkedSetOf<SensitiveKind>()
    var remaining = input

    // 1. 95-char Monero standard (4...) or subaddress (8...)
    if (MONERO_ADDRESS_REGEX.containsMatchIn(remaining)) {
        found += SensitiveKind.MONERO_ADDRESS
        remaining = MONERO_ADDRESS_REGEX.replace(remaining, " ")
    }

    // 2. Email addresses
    if (EMAIL_REGEX.containsMatchIn(remaining)) {
        found += SensitiveKind.EMAIL
        remaining = EMAIL_REGEX.replace(remaining, " ")
    }

    // 3. IBANs (ISO 13616: 15-34 alphanumeric characters + MOD-97-10 checksum)
    val ibanMatches = IBAN_REGEX.findAll(remaining).filter { match ->
        val compact = match.value.replace(" ", "").replace("-", "")
        isValidIban(compact)
    }.toList()
    if (ibanMatches.isNotEmpty()) {
        found += SensitiveKind.IBAN
        remaining = maskMatches(remaining, ibanMatches)
    }

    // 4. 13-19 digit card numbers
    val cardMatches = CARD_NUMBER_REGEX.findAll(remaining).filter { match ->
        val digits = match.value.count { it.isDigit() }
        digits in 13..19
    }.toList()
    if (cardMatches.isNotEmpty()) {
        found += SensitiveKind.CARD_NUMBER
        remaining = maskMatches(remaining, cardMatches)
    }

    // 5. Phone numbers (international +..., formatted local, or 10-12 digit plain)
    val hasPhone =
        PHONE_INTL_REGEX.findAll(remaining).any { it.value.count(Char::isDigit) in 7..15 } ||
            PHONE_LOCAL_REGEX.findAll(remaining).any { match ->
                !ISO_DATE_REGEX.matches(match.value.trim()) &&
                    match.value.count(Char::isDigit) in 10..15
            } ||
            PHONE_PLAIN_REGEX.containsMatchIn(remaining)
    if (hasPhone) {
        found += SensitiveKind.PHONE
    }

    return SensitiveKind.entries.filter { it in found }
}

private fun maskMatches(source: String, matches: List<MatchResult>): String {
    val chars = source.toCharArray()
    for (match in matches) {
        for (i in match.range) {
            chars[i] = ' '
        }
    }
    return String(chars)
}

private fun isValidIban(compact: String): Boolean {
    if (compact.length !in 15..34) return false
    val rearranged = compact.substring(4) + compact.substring(0, 4)
    var remainder = 0
    for (ch in rearranged) {
        when (ch) {
            in '0'..'9' -> remainder = (remainder * 10 + (ch - '0')) % 97
            in 'A'..'Z' -> {
                val value = ch - 'A' + 10
                remainder = (remainder * 100 + value) % 97
            }
            else -> return false
        }
    }
    return remainder == 1
}
