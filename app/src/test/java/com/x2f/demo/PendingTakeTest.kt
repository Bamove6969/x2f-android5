package com.x2f.demo

import com.x2f.demo.core.state.PENDING_TAKE_KEY
import com.x2f.demo.core.state.PENDING_TAKE_MS
import com.x2f.demo.core.state.PendingTake
import com.x2f.demo.core.state.PendingTakeVault
import com.x2f.demo.core.state.VaultPendingTakes
import com.x2f.demo.core.state.pendingTakeJson
import com.x2f.demo.core.state.pendingTakeMatches
import com.x2f.demo.core.state.pendingTakeNonce
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.security.SecureRandom

/** apps/web/src/screens/quote/pendingTake.ts (rememberTake / claimTake), over the Keystore vault's place. */
class PendingTakeTest {
    private val p = PendingTake("offer-1", "fiat", "412.50")
    private val nonce = "0123456789abcdef0123456789abcdef"
    private val now = 1_764_547_200_000L

    private class Vault : PendingTakeVault {
        val map = mutableMapOf<String, String>()
        var failRead = false
        var failWrite = false
        var failRemove = false
        override fun read(key: String): String? = if (failRead) throw IllegalStateException("keystore") else map[key]
        override fun write(key: String, value: String) {
            if (failWrite) throw IllegalStateException("disk")
            map[key] = value
        }
        override fun remove(key: String) {
            if (failRemove) throw IllegalStateException("disk")
            map.remove(key)
        }
    }

    private fun store(v: Vault) = VaultPendingTakes(v, Dispatchers.Unconfined)

    @Test
    fun matches_onlyTheSameOfferAmountUnitAndNonce_beforeItExpires() {
        val raw = pendingTakeJson(p, nonce, now + PENDING_TAKE_MS)
        assertTrue(pendingTakeMatches(raw, p, nonce, now))
        assertTrue(pendingTakeMatches(raw, p, nonce, now + PENDING_TAKE_MS - 1))
        assertFalse(pendingTakeMatches(raw, p, nonce, now + PENDING_TAKE_MS))
        assertFalse(pendingTakeMatches(raw, p, "f" + nonce.drop(1), now))
        assertFalse(pendingTakeMatches(raw, p.copy(offerId = "offer-2"), nonce, now))
        assertFalse(pendingTakeMatches(raw, p.copy(unit = "xmr"), nonce, now))
        assertFalse(pendingTakeMatches(raw, p.copy(text = "412.5"), nonce, now))
    }

    @Test
    fun matches_refusesAMalformedMarker() {
        val short = pendingTakeJson(p, "abc", now + PENDING_TAKE_MS)
        assertFalse(pendingTakeMatches(short, p, "abc", now))
        val stringExpiry = """{"offerId":"offer-1","unit":"fiat","text":"412.50","nonce":"$nonce","expiresAt":"${now + 1000}"}"""
        assertFalse(pendingTakeMatches(stringExpiry, p, nonce, now))
        val noExpiry = """{"offerId":"offer-1","unit":"fiat","text":"412.50","nonce":"$nonce"}"""
        assertFalse(pendingTakeMatches(noExpiry, p, nonce, now))
        val numberNonce = """{"offerId":"offer-1","unit":"fiat","text":"412.50","nonce":1,"expiresAt":${now + 1000}}"""
        assertFalse(pendingTakeMatches(numberNonce, p, "1", now))
        assertFalse(pendingTakeMatches("not json", p, nonce, now))
        assertFalse(pendingTakeMatches("[]", p, nonce, now))
    }

    @Test
    fun nonce_is16RandomBytesAs32Hex() {
        val r = SecureRandom()
        val a = pendingTakeNonce(r)
        assertTrue(Regex("^[0-9a-f]{32}$").matches(a))
        assertTrue(a != pendingTakeNonce(r))
    }

    @Test
    fun claim_countsOnce() = runBlocking {
        val v = Vault()
        val s = store(v)
        val n = s.remember(p, now)!!
        assertTrue(s.claim(p, n, now + 1))
        assertNull(v.map[PENDING_TAKE_KEY])
        assertFalse(s.claim(p, n, now + 1))
        Unit
    }

    @Test
    fun claim_clearsTheMarkerEvenWhenItDoesNotMatch() = runBlocking {
        val v = Vault()
        val s = store(v)
        val n = s.remember(p, now)!!
        assertFalse(s.claim(p.copy(text = "1"), n, now))
        assertNull(v.map[PENDING_TAKE_KEY])
        assertFalse(s.claim(p, n, now))
        Unit
    }

    @Test
    fun remember_overwritesTheLastMarker_aNewTripAwayIsTheOnlyOne() = runBlocking {
        val v = Vault()
        val s = store(v)
        val first = s.remember(p, now)!!
        val second = s.remember(p, now)!!
        assertFalse(s.claim(p, first, now))
        val third = s.remember(p, now)!!
        assertTrue(s.claim(p, third, now))
        assertTrue(first != second)
        Unit
    }

    @Test
    fun storageFailures_failClosed() = runBlocking {
        val v = Vault()
        v.failWrite = true
        assertNull("no marker, no nonce", store(v).remember(p, now))
        v.failWrite = false
        val n = store(v).remember(p, now)!!
        v.failRemove = true
        assertFalse("a marker that cannot be cleared never counts", store(v).claim(p, n, now))
        assertNotNull(v.map[PENDING_TAKE_KEY])
        v.failRemove = false
        v.failRead = true
        assertFalse(store(v).claim(p, n, now))
        assertNull("a marker that cannot be read now is still cleared", v.map[PENDING_TAKE_KEY])
        Unit
    }

    @Test
    fun remember_storesTheExpiryThirtyMinutesOn() = runBlocking {
        val v = Vault()
        val n = store(v).remember(p, now)!!
        assertEquals(pendingTakeJson(p, n, now + 30 * 60_000L), v.map[PENDING_TAKE_KEY])
    }
}
