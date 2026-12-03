package com.x2f.demo

import com.x2f.demo.core.security.PayoutPin
import com.x2f.demo.core.security.PayoutPinException
import com.x2f.demo.core.security.PayoutPinStore
import com.x2f.demo.core.security.PayoutPinVault
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test

/** PayoutPinStore (port of web apps/web/src/escrow/payoutPins.ts, keyed per trade) over a fake vault. */
class PayoutPinStoreTest {

    /** In-memory stand-in for KeystoreVault (which encrypts at rest; that is not this store's job). */
    class FakePinVault : PayoutPinVault {
        val entries = LinkedHashMap<String, String>()
        var writes = 0
        var failReads = false
        var failWrites = false

        override fun read(key: String): String? {
            if (failReads) throw IllegalStateException("keystore unavailable")
            return entries[key]
        }

        override fun write(key: String, value: String) {
            if (failWrites) throw IllegalStateException("keystore unavailable")
            writes++
            entries[key] = value
        }
    }

    private val vault = FakePinVault()
    private var clock = 1_000L
    private val store = PayoutPinStore(vault, Dispatchers.Unconfined) { clock }

    private fun expectPinError(code: String, block: suspend () -> Unit) = runBlocking {
        try {
            block()
            fail("expected $code")
        } catch (e: PayoutPinException) {
            assertEquals(code, e.code)
        }
    }

    @Test
    fun pinsOnlyThatAddressForThatTrade() = runBlocking {
        store.pin(CODE, ADDR)
        assertTrue(store.isPinned(CODE, ADDR))
        assertFalse(store.isPinned(CODE, OTHER))
        assertFalse(store.isPinned(OTHER_CODE, ADDR))
        // The trade code is normalized as everywhere else (case, dashes, look-alikes).
        assertTrue(store.isPinned("abcd efgh jkmn pqrs", ADDR))
        assertEquals(setOf(PayoutPinStore.keyOf(CODE)), vault.entries.keys)
        assertEquals(PayoutPin(CODE, ADDR, 1_000L), store.pinFor(CODE))
    }

    @Test
    fun pinIsIdempotentAndKeepsTheFirstRecord() = runBlocking {
        store.pin(CODE, ADDR)
        clock = 9_999L
        store.pin(CODE, ADDR)
        assertEquals(1, vault.writes)
        assertEquals(1_000L, store.pinFor(CODE)!!.pinnedAt)
    }

    @Test
    fun anotherAddressForAPinnedTradeIsRefusedAndNeverReplaces() {
        runBlocking { store.pin(CODE, ADDR) }
        expectPinError(PayoutPinException.PIN_MISMATCH) { store.pin(CODE, OTHER) }
        runBlocking {
            assertTrue(store.isPinned(CODE, ADDR))
            assertFalse(store.isPinned(CODE, OTHER))
        }
        assertEquals(1, vault.writes)
    }

    @Test
    fun unpinnableAddressesAreRefused() {
        for (bad in listOf("", " $ADDR", "$ADDR\n", "8" + "x".repeat(256))) {
            expectPinError(PayoutPinException.BAD_ADDRESS) { store.pin(CODE, bad) }
            runBlocking { assertFalse(store.isPinned(CODE, bad)) }
        }
        expectPinError(PayoutPinException.BAD_TRADE) { store.pin("not a code!", ADDR) }
        assertEquals(0, vault.writes)
    }

    @Test
    fun recordCopiedUnderAnotherTradeOrCorruptIsNoPin() = runBlocking {
        store.pin(CODE, ADDR)
        vault.entries[PayoutPinStore.keyOf(OTHER_CODE)] = vault.entries.values.single()
        assertFalse(store.isPinned(OTHER_CODE, ADDR))
        vault.entries[PayoutPinStore.keyOf(OTHER_CODE)] = "{not json"
        assertFalse(store.isPinned(OTHER_CODE, ADDR))
        assertNull(store.pinFor(OTHER_CODE))
    }

    @Test
    fun vaultFailureFailsClosedAndNeverOverwrites() {
        runBlocking { store.pin(CODE, ADDR) }
        vault.failReads = true
        runBlocking { assertFalse(store.isPinned(CODE, ADDR)) }
        expectPinError(PayoutPinException.UNAVAILABLE) { store.pin(CODE, OTHER) }
        expectPinError(PayoutPinException.UNAVAILABLE) { store.pin(OTHER_CODE, ADDR) }
        assertEquals(1, vault.writes)
        vault.failReads = false
        vault.failWrites = true
        expectPinError(PayoutPinException.UNAVAILABLE) { store.pin(OTHER_CODE, ADDR) }
        runBlocking { assertFalse(store.isPinned(OTHER_CODE, ADDR)) }
    }

    @Test
    fun toStringNeverShowsTheAddress() = runBlocking {
        store.pin(CODE, ADDR)
        val text = listOf(store.pinFor(CODE).toString(), store.toString(), PayoutPinException(PayoutPinException.PIN_MISMATCH).toString()).joinToString()
        assertFalse(ADDR in text)
        assertFalse(ADDR.take(20) in text)
    }

    @Test
    fun glanceIsFirstSixAndLastEightAsTheWeb() {
        assertEquals("8BBBBB…BBBBBBBC", PayoutPinStore.glance("8" + "B".repeat(93) + "C"))
        assertEquals("4AdUnd…k3Fzq9Xs", PayoutPinStore.glance("  4AdUndXYZk3Fzq9Xs "))
        assertEquals("12345678901234", PayoutPinStore.glance("12345678901234"))
    }

    private companion object {
        const val CODE = "ABCD-EFGH-JKMN-PQRS"
        const val OTHER_CODE = "WXYZ-WXYZ-WXYZ-WXYZ"
        val ADDR = "8" + "B".repeat(94)
        val OTHER = "8" + "E".repeat(94)
    }
}
