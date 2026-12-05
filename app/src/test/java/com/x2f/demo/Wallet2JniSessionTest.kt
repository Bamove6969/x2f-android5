package com.x2f.demo

import com.x2f.demo.core.escrow.EscrowEngineException
import com.x2f.demo.core.escrow.JniMoneroNativeBridge
import com.x2f.demo.core.escrow.MoneroBase58
import com.x2f.demo.core.escrow.MultisigSession
import com.x2f.demo.core.escrow.NativeLoadState
import com.x2f.demo.core.escrow.NativeMoneroException
import com.x2f.demo.core.escrow.NativeMoneroWalletEngine
import com.x2f.demo.core.escrow.NativeMultisigSession
import com.x2f.demo.core.escrow.NativeWalletPasswords
import com.x2f.demo.core.escrow.SavedMultisigSession
import com.x2f.demo.core.escrow.kexSignerKey
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Assume.assumeTrue
import org.junit.Before
import org.junit.Test

/**
 * NativeMultisigSession over the REAL libx2f_monero.so linked with wallet2 (monero v0.18.5.1), on the JVM.
 * Skipped unless the unit tests run with `-Px2f.nativeTestLibDir=<dir holding a host build of libx2f_monero.so>`
 * (app/src/main/cpp/README.md, "Host wallet2 test"); the default build has no library, so this never runs in CI.
 * Real wallet2 wallets are random, so this checks outcomes, not exact messages.
 */
class Wallet2JniSessionTest {
    private val engine = NativeMoneroWalletEngine(walletPasswords = NativeWalletPasswords(MemoryPasswordVault()))

    @Before
    fun needsTheLibrary() {
        assumeTrue("run with -Px2f.nativeTestLibDir", System.getProperty("x2f.nativeTestLibDir") != null)
        // Asked for: a library that does not load (or is of another contract) fails, never skips.
        assertEquals(NativeLoadState.Loaded, JniMoneroNativeBridge.loadState())
    }

    private suspend fun code(block: suspend () -> Unit): String = try {
        block()
        "ok"
    } catch (e: EscrowEngineException) {
        e.code
    } catch (e: NativeMoneroException) {
        e.code
    }

    private fun <T> others(all: List<T>, i: Int) = all.filterIndexed { j, _ -> j != i }

    @Test
    fun threeWallet2WalletsReachOneTwoOfThreeAddressWithTheContractsRefusals() = runBlocking {
        val s = (0..2).map { engine.createMultisigSession() }
        assertEquals(EscrowEngineException.NOT_READY, code { s[0].address() })
        val r1 = s.map { it.prepare() }
        // wallet2 re-signs the round-1 message on every call: the same signer key, other bytes.
        assertEquals(r1.map { kexSignerKey(it)!!.toList() }, s.map { kexSignerKey(it.prepare())!!.toList() })
        assertTrue(r1.all { it.startsWith("MultisigxV2R1") })
        assertEquals(EscrowEngineException.BAD_MULTISIG, code { s[0].exchange(others(r1, 0)) })
        assertEquals(EscrowEngineException.BAD_MULTISIG, code { s[0].make(listOf(r1[1], r1[1])) })
        assertEquals(EscrowEngineException.BAD_MULTISIG, code { s[0].make(listOf(r1[0], r1[1])) })
        assertEquals(EscrowEngineException.BAD_MULTISIG, code { s[0].make(listOf(r1[1])) })

        val r2 = s.mapIndexed { i, x -> x.make(others(r1, i)) }
        assertTrue(r2.all { it.startsWith("MultisigxV2Rn") })
        assertEquals(EscrowEngineException.NOT_READY, code { s[0].address() })
        assertEquals(EscrowEngineException.BAD_MULTISIG, code { s[0].make(others(r1, 0)) })
        // wallet2's own refusals: round-1 messages, a signer of another setup, a message of the next round.
        assertEquals(EscrowEngineException.BAD_MULTISIG, code { s[0].exchange(listOf(r1[1], r1[2])) })
        val outsiders = (0..2).map { engine.createMultisigSession() }
        val o1 = outsiders.map { it.prepare() }
        val o2 = outsiders.mapIndexed { i, x -> x.make(others(o1, i)) }
        assertEquals(EscrowEngineException.BAD_MULTISIG, code { s[0].exchange(listOf(r2[1], o2[2])) })

        // Save mid-setup, reopen under the same KeystoreVault password, and continue on the reopened wallet.
        val saved = s[0].save()
        assertEquals(1, saved.v)
        val reopened = engine.resumeMultisigSession(saved)
        val wallets = listOf(reopened, s[1], s[2])

        val r3 = wallets.mapIndexed { i, x -> x.exchange(others(r2, i)) }
        assertTrue(r3.none { it.ready })
        assertEquals(EscrowEngineException.BAD_MULTISIG, code { s[1].exchange(others(r2, 1)) }) // round 2 again
        val r4 = wallets.mapIndexed { i, x -> x.exchange(others(r3.map { it.hex }, i)) }
        assertTrue(r4.all { it.ready })
        val addresses = wallets.map { it.address() }
        assertEquals(1, addresses.toSet().size)
        assertEquals(95, addresses[0].length)
        assertEquals(18, MoneroBase58.decode(addresses[0])!![0].toInt())
        assertEquals(EscrowEngineException.BAD_MULTISIG, code { wallets[0].exchange(others(r4.map { it.hex }, 0)) })

        // A finished wallet saves and reopens to the same address.
        assertEquals(addresses[0], engine.resumeMultisigSession(wallets[2].save()).address())
        // From its keys only (a restored backup, JNI v7): wallet2 keeps the multisig keys in the keys buffer, so the
        // same 2-of-3 wallet opens with no cache at all.
        assertEquals(EscrowEngineException.BAD_SAVED_SESSION, code { engine.resumeMultisigSession(wallets[1].save().copy(cache = "")) })
        val keysOnly = engine.resumeMultisigSession(wallets[1].save().copy(cache = ""), keysOnlyAllowed = true)
        assertEquals(addresses[0], keysOnly.address())
        (keysOnly as NativeMultisigSession).close()
        (wallets[2] as NativeMultisigSession).close()
        assertEquals("native-error:WALLET_NOT_OPEN", code { wallets[2].address() })
    }

    @Test
    fun wallet2RefusesSavesItCannotOpen() = runBlocking {
        val s: MultisigSession = engine.createMultisigSession()
        val saved = s.save()
        val other = NativeMoneroWalletEngine(walletPasswords = NativeWalletPasswords(MemoryPasswordVault()))
        assertEquals(EscrowEngineException.BAD_SAVED_SESSION, code { other.resumeMultisigSession(saved) })
        assertEquals(EscrowEngineException.BAD_SAVED_SESSION, code { engine.resumeMultisigSession(SavedMultisigSession(1, "AAAA", saved.cache)) })
        assertEquals(EscrowEngineException.BAD_SAVED_SESSION, code { engine.resumeMultisigSession(SavedMultisigSession(1, saved.cache, saved.cache)) })
        assertFalse(code { engine.resumeMultisigSession(saved) } != "ok")
    }
}
