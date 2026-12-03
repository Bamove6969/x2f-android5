package com.x2f.demo

import com.x2f.demo.core.security.PayoutPin
import com.x2f.demo.core.security.PayoutPinException
import com.x2f.demo.core.security.PayoutPinStore
import com.x2f.demo.core.security.PayoutPinVault
import com.x2f.demo.core.security.pinTypedPayout
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test

/** PayoutPinStore (1:1 port of web apps/web/src/escrow/payoutPins.ts, keyed by address) over a fake vault. */
class PayoutPinStoreTest {

    /** In-memory stand-in for KeystoreVault (which encrypts at rest; that is not this store's job). */
    class FakePinVault : PayoutPinVault {
        val entries = LinkedHashMap<String, String>()
        var writes = 0
        var failReads = false
        var failWrites = false
        /** The write "succeeds" but nothing is kept (exercises the read-back). */
        var dropWrites = false

        override fun read(key: String): String? {
            if (failReads) throw IllegalStateException("keystore unavailable")
            return entries[key]
        }

        override fun write(key: String, value: String) {
            if (failWrites) throw IllegalStateException("keystore unavailable")
            writes++
            if (!dropWrites) entries[key] = value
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
    fun pinsOnlyThatAddress() = runBlocking {
        store.pin(ADDR, "Cake")
        assertTrue(store.isPinned(ADDR))
        assertFalse(store.isPinned(OTHER))
        assertEquals(PayoutPin(ADDR, "Cake", 1_000L), store.pinOf(ADDR))
        assertNull(store.pinOf(OTHER))
        // Two addresses pin independently.
        store.pin(OTHER)
        assertTrue(store.isPinned(OTHER))
        assertTrue(store.isPinned(ADDR))
    }

    @Test
    fun vaultKeyIsAHashAndNeverTheAddress() = runBlocking {
        store.pin(ADDR)
        val key = vault.entries.keys.single()
        assertEquals(PayoutPinStore.keyOf(ADDR), key)
        assertTrue(key.startsWith(PayoutPinStore.KEY_PREFIX))
        assertFalse(ADDR in key)
        assertNotEquals(PayoutPinStore.keyOf(ADDR), PayoutPinStore.keyOf(OTHER))
    }

    @Test
    fun secondPinKeepsTheFirstRecord() = runBlocking {
        store.pin(ADDR, "first")
        clock = 9_999L
        store.pin(ADDR, "second")
        assertEquals(1, vault.writes)
        assertEquals(PayoutPin(ADDR, "first", 1_000L), store.pinOf(ADDR))
    }

    @Test
    fun unpinnableAddressesAreRefused() {
        for (bad in listOf("", " $ADDR", "$ADDR\n", "8" + "x".repeat(256))) {
            expectPinError(PayoutPinException.BAD_ADDRESS) { store.pin(bad) }
            runBlocking { assertFalse(store.isPinned(bad)) }
        }
        assertEquals(0, vault.writes)
    }

    @Test
    fun recordCopiedUnderAnotherAddressOrCorruptIsNoPin() = runBlocking {
        store.pin(ADDR)
        // The web binds the address in as AES-GCM additional data; here the record must name the address asked about.
        vault.entries[PayoutPinStore.keyOf(OTHER)] = vault.entries.getValue(PayoutPinStore.keyOf(ADDR))
        assertFalse(store.isPinned(OTHER))
        vault.entries[PayoutPinStore.keyOf(OTHER)] = "{not json"
        assertFalse(store.isPinned(OTHER))
        // A record that is no pin is replaced by a real one.
        store.pin(OTHER)
        assertTrue(store.isPinned(OTHER))
    }

    @Test
    fun readFailureIsNotPinnedAndNeverOverwrites() {
        runBlocking { store.pin(ADDR) }
        vault.failReads = true
        runBlocking { assertFalse(store.isPinned(ADDR)) }
        expectPinError(PayoutPinException.UNAVAILABLE) { store.pin(ADDR) }
        expectPinError(PayoutPinException.UNAVAILABLE) { store.pin(OTHER) }
        assertEquals(1, vault.writes)
        vault.failReads = false
        vault.failWrites = true
        expectPinError(PayoutPinException.UNAVAILABLE) { store.pin(OTHER) }
        runBlocking { assertFalse(store.isPinned(OTHER)) }
    }

    @Test
    fun pinTypedPayoutTrimsAndNeverThrows() = runBlocking {
        store.pinTypedPayout("  $ADDR\n", "typed")
        assertTrue(store.isPinned(ADDR))
        vault.failWrites = true
        store.pinTypedPayout(OTHER)
        store.pinTypedPayout("")
        assertFalse(store.isPinned(OTHER))
    }

    @Test
    fun toStringNeverShowsTheAddress() = runBlocking {
        store.pin(ADDR)
        val text = listOf(store.pinOf(ADDR).toString(), store.toString(), PayoutPinException(PayoutPinException.BAD_ADDRESS).toString()).joinToString()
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
        val ADDR = "8" + "B".repeat(94)
        val OTHER = "8" + "E".repeat(94)
    }
}
