package com.x2f.demo

import com.x2f.demo.core.security.SensitiveKind
import com.x2f.demo.core.security.detectSensitiveText
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class SensitiveTextGuardTest {

    // Valid 95-char Base58 Monero addresses (no 0, O, I, l)
    private val validStandardXmr = "4" + "A".repeat(94)
    private val validSubaddressXmr = "8" + "B".repeat(94)

    @Test
    fun cleanMessagesReturnEmptyList() {
        val cleanInputs = listOf(
            "",
            "   ",
            "Payment sent, please check your account.",
            "Trade code AB12-CD34-EF56-GH78 for 1.25 XMR at 150.00 EUR",
            "Transfer dated 2026-12-03, reference #987654",
            "Amount: 2500 USD via SEPA Instant",
        )
        for (text in cleanInputs) {
            assertEquals("Expected no detections for: $text", emptyList<SensitiveKind>(), detectSensitiveText(text))
        }
    }

    @Test
    fun detectsEmailAddresses() {
        assertEquals(listOf(SensitiveKind.EMAIL), detectSensitiveText("Contact me at alice@example.com"))
        assertEquals(listOf(SensitiveKind.EMAIL), detectSensitiveText("bob.smith+x2f@proton.me"))
        assertEquals(listOf(SensitiveKind.EMAIL), detectSensitiveText("ops_team@sub.domain.co.uk"))
        assertTrue(detectSensitiveText("meet @ 14:00 or user@localhost").isEmpty())
    }

    @Test
    fun detectsPhoneNumbers() {
        val phoneSamples = listOf(
            "Call me on +1 415-555-2671",
            "WhatsApp +44 20 7946 0958",
            "Signal: +4915123456789",
            "Phone: (415) 555-2671",
            "Reach me at 415-555-2671",
            "Number 415.555.2671",
            "Call 4155552671 now",
        )
        for (sample in phoneSamples) {
            assertEquals("Expected PHONE for: $sample", listOf(SensitiveKind.PHONE), detectSensitiveText(sample))
        }
    }

    @Test
    fun detectsIbansWithoutFalsePositivesOnCardOrPhone() {
        val ibanSamples = listOf(
            "DE89 3704 0044 0532 0130 00",
            "GB29 NWBK 6016 1331 9268 19",
            "FR7630006000011234567890189",
            "ES91-2100-0418-4502-0005-1332",
        )
        for (sample in ibanSamples) {
            assertEquals("Expected only IBAN for: $sample", listOf(SensitiveKind.IBAN), detectSensitiveText("Send to $sample"))
        }
    }

    @Test
    fun detects13To19DigitCardNumbersWithoutFalsePositivePhone() {
        val cardSamples = listOf(
            "4111111111111", // 13 digits
            "4532 1234 5678 9010", // 16 digits spaced
            "5425-2334-3010-9903", // 16 digits hyphenated
            "378282246310005", // 15 digits
            "6011000990139424123", // 19 digits
        )
        for (sample in cardSamples) {
            assertEquals(
                "Expected only CARD_NUMBER for: $sample",
                listOf(SensitiveKind.CARD_NUMBER),
                detectSensitiveText("Card: $sample"),
            )
        }

        // 20 digits is above card number upper bound
        assertTrue(SensitiveKind.CARD_NUMBER !in detectSensitiveText("Ref 12345678901234567890"))
    }

    @Test
    fun detects95CharMoneroStandardAndSubaddresses() {
        assertEquals(
            listOf(SensitiveKind.MONERO_ADDRESS),
            detectSensitiveText("Send XMR to $validStandardXmr please"),
        )
        assertEquals(
            listOf(SensitiveKind.MONERO_ADDRESS),
            detectSensitiveText("My subaddress: $validSubaddressXmr"),
        )

        // Invalid lengths, prefix, or non-Base58 characters (0, O, I, l)
        val invalidAddresses = listOf(
            "4" + "A".repeat(93), // 94 chars
            "4" + "A".repeat(95), // 96 chars
            "5" + "A".repeat(94), // invalid prefix
            "4" + "0" + "A".repeat(93), // invalid Base58 '0'
            "8" + "O" + "B".repeat(93), // invalid Base58 'O'
            "4" + "I" + "A".repeat(93), // invalid Base58 'I'
            "8" + "l" + "B".repeat(93), // invalid Base58 'l'
        )
        for (addr in invalidAddresses) {
            assertTrue("Should not match MONERO_ADDRESS for $addr", SensitiveKind.MONERO_ADDRESS !in detectSensitiveText(addr))
        }
    }

    @Test
    fun detectsMultipleSensitiveKindsDeduplicated() {
        val message = """
            Email: alice@example.com and bob@example.org
            Phone: +1 415-555-2671
            IBAN: DE89 3704 0044 0532 0130 00
            Card: 4532 1234 5678 9010
            XMR: $validSubaddressXmr
        """.trimIndent()

        assertEquals(
            listOf(
                SensitiveKind.EMAIL,
                SensitiveKind.PHONE,
                SensitiveKind.IBAN,
                SensitiveKind.CARD_NUMBER,
                SensitiveKind.MONERO_ADDRESS,
            ),
            detectSensitiveText(message),
        )
    }
}
