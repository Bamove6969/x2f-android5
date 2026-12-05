package com.x2f.demo

import com.x2f.demo.core.escrow.EscrowEngineException
import com.x2f.demo.core.escrow.KexResult
import com.x2f.demo.core.escrow.MultisigSession
import com.x2f.demo.core.escrow.SavedMultisigSession
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * The [MultisigSession] contract (engine.ts `EscrowSession`, setup half) every implementation must keep, in
 * implementation-neutral terms: only messages the sessions themselves produced are fed back, so the same
 * scenarios run against the debug StagingMultisigSession (testDebug) and the JNI-v2 NativeMultisigSession over
 * [FakeWallet2Bridge] (test). Each refusal must carry the same web code in both.
 */
abstract class MultisigSessionContract {
    /** A new wallet; the same [label] always gives the same wallet (so a setup can be replayed). */
    protected abstract suspend fun newSession(label: String): MultisigSession

    protected abstract suspend fun resume(saved: SavedMultisigSession, keysOnlyAllowed: Boolean = false): MultisigSession

    /**
     * The session keeps its multisig keys in `keys` (wallet2 does: its keys buffer), so a save with the cache left out
     * (a restored backup, JNI v7) resumes the same wallet. The debug staging fake keeps its round state in the cache
     * (byte for byte with tools/party-vectors), so it opts out and refuses such a save (fail closed).
     */
    protected open val resumesFromKeysOnly: Boolean = true

    /** The signer key a round-1 message names (what must stay the same however often prepare runs). */
    protected abstract fun signerOf(prepared: String): String

    /** Whether [address] is a finished escrow address in this implementation's format. */
    protected abstract fun isEscrowAddress(address: String): Boolean

    private val roles = listOf("buyer", "seller", "mod")

    private fun <T> others(all: List<T>, i: Int): List<T> = all.filterIndexed { j, _ -> j != i }

    private suspend fun trio(tag: String = "a"): List<MultisigSession> = roles.map { newSession("$tag/$it") }

    private class Run(val s: List<MultisigSession>, val r1: List<String>, val r2: List<String>, val r3: List<KexResult>, val r4: List<KexResult>)

    /** Runs [s] to the given stage (1 prepared, 2 made, 3 exchanged once, 4 ready). */
    private suspend fun advance(s: List<MultisigSession>, stage: Int): Run {
        val r1 = s.map { it.prepare() }
        if (stage < 2) return Run(s, r1, emptyList(), emptyList(), emptyList())
        val r2 = s.mapIndexed { i, x -> x.make(others(r1, i)) }
        if (stage < 3) return Run(s, r1, r2, emptyList(), emptyList())
        val r3 = s.mapIndexed { i, x -> x.exchange(others(r2, i)) }
        if (stage < 4) return Run(s, r1, r2, r3, emptyList())
        val r4 = s.mapIndexed { i, x -> x.exchange(others(r3.map { it.hex }, i)) }
        return Run(s, r1, r2, r3, r4)
    }

    private suspend fun code(block: suspend () -> Unit): String = try {
        block()
        "ok"
    } catch (e: EscrowEngineException) {
        e.code
    }

    @Test
    fun threeSessionsAgreeOnOneEscrowAddressAfterTwoExchangeRounds() = runBlocking {
        val prepared = advance(trio(), 1)
        // Before make, prepare names the same signer every time. Only the signer: wallet2 signs the round-1 message
        // afresh on every call, so its bytes differ (seen on the real library). After make the spend key it derives
        // from is replaced, so prepare is not part of the contract then: the party only prepares a fresh wallet.
        assertEquals("prepare names the same signer every time", prepared.r1.map(::signerOf), prepared.s.map { signerOf(it.prepare()) })
        assertEquals(3, prepared.r1.map(::signerOf).toSet().size)
        val run = advance(trio(), 4)
        assertEquals(3, run.r1.toSet().size)
        assertEquals(3, run.r2.toSet().size)
        assertTrue("first exchange is not ready", run.r3.none { it.ready })
        assertEquals(3, run.r3.map { it.hex }.toSet().size)
        assertTrue("second exchange is ready", run.r4.all { it.ready })
        val addresses = run.s.map { it.address() }
        assertEquals(1, addresses.toSet().size)
        assertTrue(addresses[0], isEscrowAddress(addresses[0]))
        // Another trio, another address.
        assertNotEquals(addresses[0], advance(trio("b"), 4).s[0].address())
    }

    @Test
    fun addressIsNotReadyUntilSetupEnds() = runBlocking {
        val s = trio()
        for (stage in 1..3) {
            val run = advance(trio("n$stage"), stage)
            for (x in run.s) assertEquals("stage $stage", EscrowEngineException.NOT_READY, code { x.address() })
        }
        assertEquals(EscrowEngineException.NOT_READY, code { s[0].address() })
    }

    @Test
    fun makeRefusesAnythingButTwoDistinctRoundOneSignersWithBadMultisig() = runBlocking {
        val run = advance(trio(), 2) // r1 and r2 of trio a
        val r1 = run.r1
        val fresh = { newSessionBlocking("a/buyer") }
        val cases = mapOf(
            "no peers" to emptyList(),
            "one peer" to listOf(r1[1]),
            "three peers" to listOf(r1[1], r1[2], advance(trio("x"), 1).r1[0]),
            "a round-2 message" to listOf(r1[1], run.r2[2]),
            "not a kex message" to listOf(r1[1], "hello"),
            "the same peer twice" to listOf(r1[1], r1[1]),
            "own message as a peer" to listOf(r1[0], r1[1]),
        )
        for ((what, peers) in cases) {
            val s = fresh()
            assertEquals(what, EscrowEngineException.BAD_MULTISIG, code { s.make(peers) })
            // A refused make leaves the wallet as it was: the right peers still make it.
            assertEquals(what, run.r2[0], s.make(listOf(r1[1], r1[2])))
        }
    }

    private fun newSessionBlocking(label: String): MultisigSession = runBlocking { newSession(label) }

    @Test
    fun makeTwiceAndMakeAfterReadyAreBadMultisig() = runBlocking {
        val made = advance(trio(), 2)
        assertEquals(EscrowEngineException.BAD_MULTISIG, code { made.s[0].make(others(made.r1, 0)) })
        val ready = advance(trio("r"), 4)
        assertEquals(EscrowEngineException.BAD_MULTISIG, code { ready.s[0].make(others(ready.r1, 0)) })
    }

    @Test
    fun exchangeBeforeMakeAndAfterReadyIsBadMultisig() = runBlocking {
        val prepared = advance(trio(), 1)
        val made = advance(trio("m"), 2)
        assertEquals(EscrowEngineException.BAD_MULTISIG, code { prepared.s[0].exchange(others(made.r2, 0)) })
        val ready = advance(trio("r"), 4)
        assertEquals(EscrowEngineException.BAD_MULTISIG, code { ready.s[0].exchange(others(ready.r3.map { it.hex }, 0)) })
        assertEquals(EscrowEngineException.BAD_MULTISIG, code { ready.s[0].exchange(others(ready.r4.map { it.hex }, 0)) })
    }

    @Test
    fun exchangeRefusesMessagesNotOfThisRoundOrSetupWithBadMultisig() = runBlocking {
        val ahead = advance(trio(), 3) // trio a, one exchange done: its r3 are round-3 messages
        val outsider = advance(trio("o"), 2)
        val cases = mapOf(
            "round-1 messages" to { run: Run -> others(run.r1, 0) },
            "one peer" to { run: Run -> listOf(run.r2[1]) },
            "no peers" to { _: Run -> emptyList() },
            "the same message twice" to { run: Run -> listOf(run.r2[1], run.r2[1]) },
            "a message of the next round" to { _: Run -> others(ahead.r3.map { it.hex }, 0) },
            "a signer of another setup" to { run: Run -> listOf(run.r2[1], outsider.r2[2]) },
            "not a kex message" to { run: Run -> listOf(run.r2[1], "hello") },
        )
        for ((what, peers) in cases) {
            // The same wallets as trio a, replayed to just after make.
            val run = advance(trio(), 2)
            assertEquals(what, EscrowEngineException.BAD_MULTISIG, code { run.s[0].exchange(peers(run)) })
        }
    }

    @Test
    fun aSaveAtEveryStepResumesToTheSameAddress() = runBlocking {
        val expected = advance(trio(), 4).s[0].address()
        for (stage in 1..4) {
            val run = advance(trio(), stage)
            val resumed = run.s.map { resume(it.save()) }
            // The resumed wallets continue where they were.
            val r2 = if (stage < 2) resumed.mapIndexed { i, x -> x.make(others(run.r1, i)) } else run.r2
            val r3 = if (stage < 3) resumed.mapIndexed { i, x -> x.exchange(others(r2, i)) }.map { it.hex } else run.r3.map { it.hex }
            if (stage < 4) {
                val fin = resumed.mapIndexed { i, x -> x.exchange(others(r3, i)) }
                assertTrue("stage $stage", fin.all { it.ready })
            }
            assertEquals("stage $stage", expected, resumed[0].address())
            assertEquals("stage $stage", 1, resumed.map { it.address() }.toSet().size)
            assertEquals("stage $stage: saved form", 1, run.s[0].save().v)
        }
    }

    @Test
    fun resumeRefusesWhatSaveCannotWriteWithBadSavedSession() = runBlocking {
        val good = advance(trio(), 2).s[0].save()
        val cases = mapOf(
            "another version" to SavedMultisigSession(2, good.keys, good.cache),
            "empty" to SavedMultisigSession(1, "", ""),
            "keys not base64" to SavedMultisigSession(1, "not base64!", good.cache),
            "keys of the wrong shape" to SavedMultisigSession(1, "AAAA", good.cache),
            "cache not base64" to SavedMultisigSession(1, good.keys, "not base64!"),
            "cache garbage" to SavedMultisigSession(1, good.keys, "AAAA"),
        )
        for ((what, saved) in cases) assertEquals(what, EscrowEngineException.BAD_SAVED_SESSION, code { resume(saved) })
        assertEquals("ok", code { resume(good) })
    }

    @Test
    fun aSaveWithItsCacheLeftOutResumesTheSameWalletFromItsKeys() = runBlocking {
        org.junit.Assume.assumeTrue(resumesFromKeysOnly)
        // A trade restored from a backup (keys only, R26): the same 2-of-3 wallet, opened from its keys.
        val run = advance(trio(), 4)
        val good = run.s[0].save()
        val expected = run.s[0].address()
        assertEquals("an empty cache off the restored path is refused", EscrowEngineException.BAD_SAVED_SESSION, code { resume(SavedMultisigSession(1, good.keys, "")) })
        val resumed = resume(SavedMultisigSession(1, good.keys, ""), keysOnlyAllowed = true)
        assertEquals(expected, resumed.address())
        assertEquals("keys only, still refused when the keys are not", EscrowEngineException.BAD_SAVED_SESSION, code { resume(SavedMultisigSession(1, "", ""), keysOnlyAllowed = true) })
    }

    @Test
    fun savedSessionNeverPrintsItsKeys() = runBlocking {
        val saved = advance(trio(), 1).s[0].save()
        assertFalse(saved.toString().contains(saved.keys))
        assertFalse(saved.toString().contains(saved.cache))
    }
}
