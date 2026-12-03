package com.x2f.demo

import com.x2f.demo.core.catalog.PaymentCatalog
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class PaymentCatalogTest {

    @Test
    fun catalogHasAll124UniqueMethods() {
        assertEquals(124, PaymentCatalog.methods.size)
        val uniqueCodes = PaymentCatalog.methods.map { it.code }.toSet()
        assertEquals(124, uniqueCodes.size)
    }

    @Test
    fun topSixCurrenciesArePinnedInExactOrderFollowedBySortedGlobalList() {
        val topSix = PaymentCatalog.currencies.take(6)
        assertEquals(
            listOf("USD", "EUR", "GBP", "CAD", "AUD", "JPY"),
            topSix.map { it.code },
        )
        assertTrue(topSix.all { it.isTop })

        val rest = PaymentCatalog.currencies.drop(6)
        assertTrue("Expected 30+ global currencies after top 6", rest.size >= 30)
        assertTrue(rest.none { it.isTop })
        assertEquals(rest.map { it.code }.sorted(), rest.map { it.code })
    }

    @Test
    fun cadAvailabilityAndUnavailability() {
        val availableCodes = PaymentCatalog.availableFor("CAD").map { it.code }.toSet()
        val unavailableCodes = PaymentCatalog.unavailableFor("CAD").map { it.code }.toSet()

        assertTrue("INTERAC_E_TRANSFER" in availableCodes)
        assertTrue("TIM_HORTONS_GIFT_CARD" in availableCodes)
        assertTrue("REVOLUT" in availableCodes)
        assertTrue("SEPA_INSTANT" in unavailableCodes)
        assertTrue("ZELLE" in unavailableCodes)
        assertFalse("SEPA_INSTANT" in availableCodes)
        assertFalse("ZELLE" in availableCodes)
    }

    @Test
    fun eurAvailabilityAndUnavailability() {
        val availableCodes = PaymentCatalog.availableFor("EUR").map { it.code }.toSet()
        val unavailableCodes = PaymentCatalog.unavailableFor("EUR").map { it.code }.toSet()

        assertTrue("SEPA_INSTANT" in availableCodes)
        assertTrue("SEPA" in availableCodes)
        assertTrue("BIZUM" in availableCodes)
        assertTrue("INTERAC_E_TRANSFER" in unavailableCodes)
        assertFalse("INTERAC_E_TRANSFER" in availableCodes)
    }

    @Test
    fun partitionIsExactForEveryCurrency() {
        PaymentCatalog.currencies.forEach { currency ->
            val available = PaymentCatalog.availableFor(currency.code)
            val unavailable = PaymentCatalog.unavailableFor(currency.code)
            assertEquals(
                "Partition count mismatch for ${currency.code}",
                124,
                available.size + unavailable.size,
            )
            val overlap = available.map { it.code }.toSet() intersect unavailable.map { it.code }.toSet()
            assertTrue("Overlap for ${currency.code}: $overlap", overlap.isEmpty())
        }
    }
}
