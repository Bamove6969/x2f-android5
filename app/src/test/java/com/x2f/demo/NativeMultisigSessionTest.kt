package com.x2f.demo

import com.x2f.demo.core.escrow.EscrowEngineException
import com.x2f.demo.core.escrow.JniMoneroNativeBridge
import com.x2f.demo.core.escrow.MoneroBase58
import com.x2f.demo.core.escrow.MoneroNetwork
import com.x2f.demo.core.escrow.MultisigSession
import com.x2f.demo.core.escrow.NATIVE_ERR_BAD_ARGUMENT
import com.x2f.demo.core.escrow.NATIVE_ERR_BAD_MULTISIG
import com.x2f.demo.core.escrow.NATIVE_ERR_BAD_SAVED_SESSION
import com.x2f.demo.core.escrow.NATIVE_ERR_EXCEPTION
import com.x2f.demo.core.escrow.NATIVE_ERR_LINK
import com.x2f.demo.core.escrow.NATIVE_ERR_MALFORMED
import com.x2f.demo.core.escrow.NATIVE_ERR_NOT_BUILT
import com.x2f.demo.core.escrow.NATIVE_ERR_NOT_READY
import com.x2f.demo.core.escrow.NATIVE_ERR_WALLET
import com.x2f.demo.core.escrow.NATIVE_ERR_UNKNOWN
import com.x2f.demo.core.escrow.NATIVE_ERR_WALLET_NOT_OPEN
import com.x2f.demo.core.escrow.NATIVE_ERR_WALLET_BUSY
import com.x2f.demo.core.escrow.onNativeWalletLane
import com.x2f.demo.core.escrow.NATIVE_SESSION_NO_PASSWORDS
import com.x2f.demo.core.escrow.NATIVE_SESSION_UNAVAILABLE
import com.x2f.demo.core.escrow.NATIVE_WALLET_PASSWORD_KEY
import com.x2f.demo.core.escrow.NativeCallResult
import com.x2f.demo.core.escrow.NativeLoadState
import com.x2f.demo.core.escrow.NativeMoneroException
import com.x2f.demo.core.escrow.NativeMoneroWalletEngine
import com.x2f.demo.core.escrow.NativeMultisigSession
import com.x2f.demo.core.escrow.NativeWalletPasswordVault
import com.x2f.demo.core.escrow.NativeWalletPasswords
import com.x2f.demo.core.escrow.SavedMultisigSession
import com.x2f.demo.core.escrow.contractLoadState
import com.x2f.demo.core.escrow.kexSignerKey
import com.x2f.demo.core.escrow.nativeSessionError
import java.security.MessageDigest
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test

/** An in-memory stand-in for the KeystoreVault adapter. */
class MemoryPasswordVault : NativeWalletPasswordVault {
    val map = HashMap<String, String>()
    val unreadable = HashSet<String>()
    var writes = 0
    override fun read(key: String): String? = if (key in unreadable) null else map[key]
    override fun contains(key: String): Boolean = key in map || key in unreadable
    override fun write(key: String, value: String) {
        writes++
        map[key] = value
    }
}

/** Wallet ids are unique per process, as the engine's random ids are (the native side refuses a duplicate). */
private val walletIds = java.util.concurrent.atomic.AtomicInteger()

private fun nativeEngine(
    bridge: FakeWallet2Bridge,
    passwords: NativeWalletPasswords? = NativeWalletPasswords(MemoryPasswordVault()),
    network: MoneroNetwork = MoneroNetwork.MAINNET,
): NativeMoneroWalletEngine {
    return NativeMoneroWalletEngine(
        bridge = bridge,
        walletPasswords = passwords,
        network = network,
        newWalletId = { "w${walletIds.incrementAndGet()}" },
    )
}

/** The shared contract on NativeMultisigSession over the wallet2-modelling fake bridge (JNI contract v2). */
class NativeMultisigSessionContractTest : MultisigSessionContract() {
    private val bridge = FakeWallet2Bridge()
    private val engine = nativeEngine(bridge)

    override suspend fun newSession(label: String): MultisigSession {
        bridge.nextSeeds.addLast(MessageDigest.getInstance("SHA-256").digest(label.toByteArray()))
        return engine.createMultisigSession()
    }

    override suspend fun resume(saved: SavedMultisigSession, keysOnlyAllowed: Boolean): MultisigSession =
        engine.resumeMultisigSession(saved, keysOnlyAllowed)

    override fun signerOf(prepared: String): String = kexSignerKey(prepared)!!.joinToString("") { "%02x".format(it) }

    override fun isEscrowAddress(address: String): Boolean =
        address.length == 95 && address[0] == '4' && MoneroBase58.decode(address)?.size == 69
}

/** What only the native session has: the bridge's own errors, malformed answers, passwords, contract version. */
class NativeMultisigSessionTest {
    private val bridge = FakeWallet2Bridge()
    private val passwords = NativeWalletPasswords(MemoryPasswordVault())
    private val engine = nativeEngine(bridge, passwords)

    private suspend fun code(block: suspend () -> Unit): String = try {
        block()
        "ok"
    } catch (e: EscrowEngineException) {
        e.code
    } catch (e: NativeMoneroException) {
        e.code
    }

    /** Three native sessions run to [stage] (1 prepared, 2 made, 3 one exchange, 4 ready). */
    private suspend fun trio(stage: Int): Triple<List<MultisigSession>, List<String>, List<String>> {
        val s = (0..2).map { engine.createMultisigSession() }
        val r1 = s.map { it.prepare() }
        if (stage < 2) return Triple(s, r1, emptyList())
        val r2 = s.mapIndexed { i, x -> x.make(r1.filterIndexed { j, _ -> j != i }) }
        if (stage < 3) return Triple(s, r1, r2)
        val r3 = s.mapIndexed { i, x -> x.exchange(r2.filterIndexed { j, _ -> j != i }).hex }
        if (stage < 4) return Triple(s, r1, r3)
        val r4 = s.mapIndexed { i, x -> x.exchange(r3.filterIndexed { j, _ -> j != i }).hex }
        return Triple(s, r1, r4)
    }

    @Test
    fun contractVersionSevenIsTheOnlyOneThatLoads() {
        // v3 added the settlement calls, v4 the tx-key proof reads, v5 the daemon network read, v6 the disconnect from
        // a daemon that read refuses, v7 the keys-only open of a restored backup: an older library is refused whole,
        // never half-used (a v6 one would refuse the restored wallet's empty cache).
        assertEquals(7, JniMoneroNativeBridge.CONTRACT_VERSION)
        assertEquals(NativeLoadState.Loaded, contractLoadState(7))
        for (v in listOf(0, 1, 2, 3, 4, 5, 6, 8, -1)) {
            val state = contractLoadState(v)
            assertTrue("v=$v", state is NativeLoadState.Unavailable)
            assertTrue((state as NativeLoadState.Unavailable).reason.startsWith("contract-version-mismatch: native=$v kotlin=7"))
        }
    }

    @Test
    fun anEmptyCacheOpensOnlyForARestoredTrade() = runBlocking {
        val s = engine.createMultisigSession()
        val saved = s.save()
        (s as NativeMultisigSession).close()
        val keysOnly = saved.copy(cache = "")
        // N5: outside a restore an empty cache is a save that lost its cache (and with it the nonces it used).
        val before = synchronized(bridge.calls) { bridge.calls.toList() }
        assertEquals(EscrowEngineException.BAD_SAVED_SESSION, code { engine.resumeMultisigSession(keysOnly) })
        assertEquals(EscrowEngineException.BAD_SAVED_SESSION, code { engine.resumeMultisigSession(keysOnly, keysOnlyAllowed = false) })
        assertEquals("never asked native", before, synchronized(bridge.calls) { bridge.calls.toList() })
        assertEquals(0, bridge.keysOnlyOpens)
        // A restored trade: its keys alone open it.
        val reopened = engine.resumeMultisigSession(keysOnly, keysOnlyAllowed = true)
        assertEquals(1, bridge.keysOnlyOpens)
        (reopened as NativeMultisigSession).close()
        // A save with its cache opens either way.
        (engine.resumeMultisigSession(saved) as NativeMultisigSession).close()
    }

    @Test
    fun withoutTheLibraryOrAPasswordStoreSessionsAreUnsupportedAndNativeIsNeverCalled() = runBlocking {
        bridge.state = NativeLoadState.Unavailable("contract-version-mismatch: native=1 kotlin=2")
        for (call in listOf<suspend () -> Unit>({ engine.createMultisigSession() }, { engine.resumeMultisigSession(SavedMultisigSession(1, "AAAA", "AAAA")) })) {
            try {
                call()
                fail("expected unsupported")
            } catch (e: EscrowEngineException) {
                assertEquals(EscrowEngineException.UNSUPPORTED, e.code)
                assertTrue(e.message!!.contains(NATIVE_SESSION_UNAVAILABLE))
            }
        }
        bridge.state = NativeLoadState.Loaded
        val noPasswords = nativeEngine(bridge, passwords = null)
        try {
            noPasswords.createMultisigSession()
            fail("expected unsupported")
        } catch (e: EscrowEngineException) {
            assertEquals("unsupported: $NATIVE_SESSION_NO_PASSWORDS", e.message)
        }
        assertEquals(EscrowEngineException.UNSUPPORTED, code { noPasswords.resumeMultisigSession(SavedMultisigSession(1, "AAAA", "AAAA")) })
        assertTrue("bridge calls: ${bridge.calls}", bridge.calls.isEmpty())
        // The real JNI bridge on the JVM: no library, so the default engine is unsupported too.
        if (System.getProperty("x2f.nativeTestLibDir") == null) assertEquals(EscrowEngineException.UNSUPPORTED, code { NativeMoneroWalletEngine(walletPasswords = NativeWalletPasswords(MemoryPasswordVault())).createMultisigSession() })
    }

    @Test
    fun everyNativeErrorCodeMapsToTheWebCodeOrAnOpaqueNativeError() {
        val web = mapOf(
            NATIVE_ERR_BAD_MULTISIG to EscrowEngineException.BAD_MULTISIG,
            NATIVE_ERR_NOT_READY to EscrowEngineException.NOT_READY,
            NATIVE_ERR_BAD_SAVED_SESSION to EscrowEngineException.BAD_SAVED_SESSION,
        )
        for ((native, expected) in web) {
            val e = nativeSessionError(native, "detail")
            assertTrue(native, e is EscrowEngineException)
            assertEquals(native, expected, (e as EscrowEngineException).code)
        }
        val opaque = listOf(NATIVE_ERR_NOT_BUILT, NATIVE_ERR_WALLET, NATIVE_ERR_WALLET_NOT_OPEN, NATIVE_ERR_BAD_ARGUMENT, NATIVE_ERR_LINK, NATIVE_ERR_EXCEPTION, NATIVE_ERR_MALFORMED)
        for (native in opaque) {
            val e = nativeSessionError(native, "x".repeat(1000))
            assertTrue(native, e is NativeMoneroException.NativeError)
            assertEquals(native, (e as NativeMoneroException.NativeError).nativeCode)
            assertEquals(200, e.nativeMessage.length)
        }
        // A code outside the contract is never echoed by name (nor as a web code).
        for (native in listOf("bad-multisig", "SOMETHING_NEW", "not-ready", "")) {
            val e = nativeSessionError(native, "detail")
            assertTrue(native, e is NativeMoneroException.NativeError)
            assertEquals("native-error:$NATIVE_ERR_UNKNOWN", (e as NativeMoneroException).code)
        }
    }

    @Test
    fun aNativeErrorFromEachCallIsMappedNeverSwallowed() = runBlocking {
        val calls = listOf("prepare", "make", "exchange", "info", "address", "save")
        val codes = mapOf(
            NATIVE_ERR_BAD_MULTISIG to EscrowEngineException.BAD_MULTISIG,
            NATIVE_ERR_BAD_SAVED_SESSION to EscrowEngineException.BAD_SAVED_SESSION,
            NATIVE_ERR_WALLET to "native-error:$NATIVE_ERR_WALLET",
            NATIVE_ERR_NOT_BUILT to "native-error:$NATIVE_ERR_NOT_BUILT",
        )
        for (call in calls) {
            for ((native, expected) in codes) {
                // A session at the stage where [call] is reached: ready for address/save, otherwise per step.
                val stage = when (call) { "prepare" -> 1; "make" -> 1; "exchange" -> 2; else -> 4 }
                val (s, r1, last) = trio(stage)
                bridge.overrides[call] = NativeCallResult.Err(native, "scripted")
                val got = code {
                    when (call) {
                        "prepare" -> s[0].prepare()
                        "make" -> s[0].make(r1.drop(1))
                        "exchange" -> s[0].exchange(last.drop(1))
                        "info", "address" -> s[0].address()
                        "save" -> s[0].save()
                    }
                }
                bridge.overrides.clear()
                assertEquals("$call/$native", expected, got)
            }
        }
        // NOT_READY from address: not-ready.
        val (s, _, _) = trio(4)
        bridge.overrides["address"] = NativeCallResult.Err(NATIVE_ERR_NOT_READY, "")
        assertEquals(EscrowEngineException.NOT_READY, code { s[0].address() })
    }

    @Test
    fun kotlinRefusesWhatTheWebRefusesBeforeWallet2SeesIt() = runBlocking {
        // Defence in depth: wallet2 would refuse these too, but they must never reach it.
        val (s, r1, r2) = trio(2)
        val fresh = engine.createMultisigSession()
        val freshPeers = listOf(r1[1], r1[2])
        bridge.calls.clear()
        assertEquals(EscrowEngineException.BAD_MULTISIG, code { fresh.make(listOf(r1[1], r2[2])) }) // a round-2 message
        assertEquals(EscrowEngineException.BAD_MULTISIG, code { fresh.make(listOf(r1[1], "MultisigxV2R1" + MoneroBase58.encode(ByteArray(64)))) })
        assertEquals(EscrowEngineException.BAD_MULTISIG, code { s[0].make(freshPeers) }) // already multisig
        // Its own round-1 message as a peer (wallet2 would skip it and make a 2-of-2).
        assertEquals(EscrowEngineException.BAD_MULTISIG, code { fresh.make(listOf(fresh.prepare(), r1[1])) })
        assertFalse("make reached native: ${bridge.calls}", "make" in bridge.calls)
        assertEquals(EscrowEngineException.BAD_MULTISIG, code { s[0].exchange(listOf(r2[1], r2[1])) })
        assertEquals(EscrowEngineException.BAD_MULTISIG, code { s[0].exchange(listOf(r2[1], r1[2])) })
        assertEquals(EscrowEngineException.BAD_MULTISIG, code { fresh.exchange(listOf(r2[1], r2[2])) })
        assertFalse("exchange reached native: ${bridge.calls}", "exchange" in bridge.calls)
    }

    @Test
    fun malformedNativeAnswersAreRefusedNeverPassedOn() = runBlocking {
        val r1 = "MultisigxV2R1" + MoneroBase58.encode(ByteArray(128) { 3 })
        val rn = "MultisigxV2Rn" + MoneroBase58.encode(ByteArray(65) { 4 })
        val stagenetAddress = MoneroBase58.encode(byteArrayOf(24) + ByteArray(68) { 1 })
        val subaddress = MoneroBase58.encode(byteArrayOf(42) + ByteArray(68) { 1 })
        val cases = listOf(
            Triple("prepare", 1, NativeCallResult.Ok(listOf("MultisigV1abc", "ab".repeat(32)))),
            Triple("prepare", 1, NativeCallResult.Ok(listOf(r1, "ab".repeat(32)))), // key is not the message's
            Triple("prepare", 1, NativeCallResult.Ok(listOf(r1))),
            Triple("make", 1, NativeCallResult.Ok(listOf(r1))), // a round-1 message back
            Triple("make", 1, NativeCallResult.Ok(listOf("4" + "1".repeat(94)))), // a v1 "address"
            Triple("make", 1, NativeCallResult.Ok(listOf(rn, "2", "3"))),
            Triple("exchange", 2, NativeCallResult.Ok(listOf(""))), // not ready yet, no message
            Triple("exchange", 2, NativeCallResult.Ok(listOf("MultisigxV2Rn"))),
            Triple("exchange", 2, NativeCallResult.Ok(emptyList())),
            Triple("info", 4, NativeCallResult.Ok(listOf("1", "yes", "2", "3"))),
            Triple("info", 4, NativeCallResult.Ok(listOf("0", "1", "2", "3"))), // ready but not multisig
            Triple("info", 4, NativeCallResult.Ok(listOf("1", "1", "-2", "3"))),
            Triple("info", 4, NativeCallResult.Ok(listOf("1", "1", "2"))),
            Triple("address", 4, NativeCallResult.Ok(listOf(stagenetAddress))),
            Triple("address", 4, NativeCallResult.Ok(listOf(subaddress))),
            Triple("address", 4, NativeCallResult.Ok(listOf("4" + "1".repeat(94)))),
            Triple("save", 4, NativeCallResult.Ok(listOf("ABCD", "00"))),
            Triple("save", 4, NativeCallResult.Ok(listOf("abc", "00"))),
            Triple("save", 4, NativeCallResult.Ok(listOf("", "00"))),
            Triple("save", 4, NativeCallResult.Ok(listOf("00"))),
        )
        for ((call, stage, answer) in cases) {
            val (s, r1s, last) = trio(stage)
            bridge.overrides[call] = answer
            val got = code {
                when (call) {
                    "prepare" -> s[0].prepare()
                    "make" -> s[0].make(r1s.drop(1))
                    "exchange" -> s[0].exchange(last.drop(1))
                    "info", "address" -> s[0].address()
                    "save" -> s[0].save()
                }
            }
            bridge.overrides.clear()
            assertEquals("$call ${(answer as NativeCallResult.Ok).fields}", "native-malformed-result", got)
        }
        // create/open must answer no fields.
        bridge.overrides["create"] = NativeCallResult.Ok(listOf("w9"))
        assertEquals("native-malformed-result", code { engine.createMultisigSession() })
    }

    @Test
    fun aWalletOfAnotherShapeIsBadMultisigAndHasNoAddress() = runBlocking {
        // make leaves the wallet "not multisig": malformed; a 2-of-2 (e.g. own message taken as a peer): bad-multisig.
        val (s, r1, _) = trio(1)
        bridge.queued["info"] = ArrayDeque(listOf(NativeCallResult.Ok(listOf("0", "0", "0", "0")), NativeCallResult.Ok(listOf("0", "0", "0", "0"))))
        assertEquals("native-malformed-result", code { s[0].make(r1.drop(1)) })
        val (s2, r12, _) = trio(1)
        bridge.queued["info"] = ArrayDeque(listOf(NativeCallResult.Ok(listOf("0", "0", "0", "0")), NativeCallResult.Ok(listOf("1", "0", "2", "2"))))
        assertEquals(EscrowEngineException.BAD_MULTISIG, code { s2[0].make(r12.drop(1)) })
        // exchange that leaves a 3-of-3: bad-multisig.
        val (s3, _, r2) = trio(2)
        bridge.queued["info"] = ArrayDeque(listOf(NativeCallResult.Ok(listOf("1", "0", "2", "3")), NativeCallResult.Ok(listOf("1", "0", "3", "3"))))
        assertEquals(EscrowEngineException.BAD_MULTISIG, code { s3[0].exchange(r2.drop(1)) })
        bridge.queued.clear()
        val (ready, _, _) = trio(4)
        for (shape in listOf(listOf("1", "1", "2", "2"), listOf("1", "1", "3", "3"), listOf("1", "1", "1", "3"))) {
            bridge.overrides["info"] = NativeCallResult.Ok(shape)
            assertEquals("$shape", EscrowEngineException.BAD_MULTISIG, code { ready[0].address() })
            assertFalse("address" in bridge.calls.takeLast(1))
        }
        bridge.overrides.clear()
    }

    @Test
    fun passwordIsMadeOnceKeptInTheVaultAndWipedAfterEveryNativeCall() = runBlocking {
        val vault = MemoryPasswordVault()
        val passwords = NativeWalletPasswords(vault, random = { n -> ByteArray(n) { 0x5a } })
        val e = nativeEngine(bridge, passwords)
        val s = e.createMultisigSession()
        val saved = s.save()
        e.resumeMultisigSession(saved)
        assertEquals(1, vault.writes)
        assertEquals("5a".repeat(32), vault.map[NATIVE_WALLET_PASSWORD_KEY])
        assertEquals(2, bridge.passwordArgs.size)
        for (copy in bridge.passwordCopies) assertArrayEquals("5a".repeat(32).toByteArray(), copy)
        for (arg in bridge.passwordArgs + bridge.openArgs) assertTrue("wiped", arg.all { it == 0.toByte() })
        // Another password does not open the saved wallet.
        val other = nativeEngine(bridge, NativeWalletPasswords(MemoryPasswordVault(), random = { n -> ByteArray(n) { 1 } }))
        assertEquals(EscrowEngineException.BAD_SAVED_SESSION, code { other.resumeMultisigSession(saved) })
    }

    @Test
    fun aWalletOpenedNativelyIsClosedWhenKotlinFailsOrIsCancelledAfterIt() = runBlocking {
        // Off-contract answer after a native create/open that succeeded: refused AND closed natively.
        bridge.offContractOpenAnswer = true
        assertEquals("native-malformed-result", code { engine.createMultisigSession() })
        assertTrue("left open: ${bridge.openWallets}", bridge.openWallets.isEmpty())
        bridge.offContractOpenAnswer = false
        val saved = engine.createMultisigSession().let { val v = it.save(); it.close(); v }
        bridge.offContractOpenAnswer = true
        assertEquals("native-malformed-result", code { engine.resumeMultisigSession(saved) })
        assertTrue("left open: ${bridge.openWallets}", bridge.openWallets.isEmpty())
        bridge.offContractOpenAnswer = false

        // The caller is cancelled while the native create runs: the wallet it made is closed, not leaked.
        val dispatched = NativeMoneroWalletEngine(bridge = bridge, walletPasswords = passwords)
        for (open in listOf<suspend () -> Unit>({ dispatched.createMultisigSession() }, { dispatched.resumeMultisigSession(saved) })) {
            lateinit var job: kotlinx.coroutines.Job
            bridge.afterOpen = { job.cancel() }
            job = launch(Dispatchers.Default, start = kotlinx.coroutines.CoroutineStart.LAZY) { open() }
            job.start()
            job.join()
            assertTrue(job.isCancelled)
            assertTrue("left open: ${bridge.openWallets}", bridge.openWallets.isEmpty())
        }
        bridge.afterOpen = null
        // A clean native refusal opened nothing and closes nothing.
        bridge.calls.clear()
        assertEquals(EscrowEngineException.BAD_SAVED_SESSION, code { engine.resumeMultisigSession(SavedMultisigSession(1, "AAAA", "AAAA")) })
        assertFalse("close" in bridge.calls)
    }

    @Test
    fun aNativeOpenThatAnswersAnyErrButACleanRefusalIsClosedToo() = runBlocking {
        val saved = engine.createMultisigSession().let { val v = it.save(); it.close(); v }
        // The wallet was made natively, but the answer is an Err that is not a clean refusal (a result that did not
        // decode under OOM, a native exception, a wallet2 error after the insert): it may be open, so it is closed.
        for (answer in listOf(
            NativeCallResult.Err(NATIVE_ERR_MALFORMED, "makeResult returned null"),
            NativeCallResult.Err(NATIVE_ERR_EXCEPTION, "std::bad_alloc"),
            NativeCallResult.Err(NATIVE_ERR_WALLET, "after the insert"),
        )) {
            for (open in listOf<suspend () -> Unit>({ engine.createMultisigSession() }, { engine.resumeMultisigSession(saved) })) {
                bridge.openAnswer = answer
                bridge.calls.clear()
                assertNotEquals("ok", code { open() })
                assertTrue("${answer.code}: no close in ${bridge.calls}", "close" in bridge.calls)
                assertTrue("${answer.code} left open: ${bridge.openWallets}", bridge.openWallets.isEmpty())
            }
        }
        bridge.openAnswer = null
        // The clean refusals opened nothing and close nothing (native checks them before any wallet is made).
        bridge.calls.clear()
        assertEquals(EscrowEngineException.BAD_SAVED_SESSION, code { engine.resumeMultisigSession(SavedMultisigSession(1, "AAAA", "AAAA")) })
        assertFalse("close" in bridge.calls)
    }

    @Test
    fun aCreateQueuedBehindAHungCallIsBusyAndTheLateWalletIsClosedOnceTheLaneMoves() = runBlocking {
        val busy = NativeMoneroWalletEngine(
            bridge = bridge,
            walletPasswords = passwords,
            newWalletId = { "w${walletIds.incrementAndGet()}" },
            nativeWaitMs = 200,
        )
        val hung = java.util.concurrent.CountDownLatch(1)
        val release = java.util.concurrent.CountDownLatch(1)
        // A wallet2 call that hangs the wallet thread (a daemon that never answers).
        val hang = launch(Dispatchers.Default) { onNativeWalletLane { hung.countDown(); release.await() } }
        try {
            hung.await()
            bridge.calls.clear()
            val started = System.nanoTime()
            assertEquals("native-error:$NATIVE_ERR_WALLET_BUSY", code { busy.createMultisigSession() })
            assertTrue("bounded", System.nanoTime() - started < 10_000_000_000L)
            // Nothing ran yet: the create and the close after it are both still queued behind the hung call.
            assertTrue(bridge.calls.isEmpty())
        } finally {
            release.countDown() // a failed assertion must not leave the wallet thread (and this test) hung
        }
        hang.join()
        onNativeWalletLane { } // one thread, in order: the late create and then its close ran before this
        assertEquals(listOf("create", "close"), bridge.calls.toList())
        assertTrue("left open: ${bridge.openWallets}", bridge.openWallets.isEmpty())
    }

    @Test
    fun closeIsIdempotentAndEveryCallAfterItRefuses() = runBlocking {
        val s = engine.createMultisigSession()
        s.close()
        s.close()
        assertEquals(1, bridge.calls.count { it == "close" })
        assertTrue(bridge.openWallets.isEmpty())
        assertEquals("native-error:$NATIVE_ERR_WALLET_NOT_OPEN", code { s.prepare() })
    }

    @Test
    fun twoPasswordStoresRacingFirstUseAgreeOnOnePassword() {
        // Two NativeWalletPasswords (two LiveTradeGraphs) over the same vault, both seeing it empty at once.
        repeat(5) {
            val vault = object : NativeWalletPasswordVault {
                val map = java.util.concurrent.ConcurrentHashMap<String, String>()
                val writes = java.util.concurrent.atomic.AtomicInteger()
                override fun read(key: String): String? {
                    val v = map[key]
                    if (v == null) Thread.sleep(50) // widen the window between "absent" and the write
                    return v
                }
                override fun contains(key: String): Boolean = map.containsKey(key)
                override fun write(key: String, value: String) {
                    writes.incrementAndGet()
                    map[key] = value
                }
            }
            val a = NativeWalletPasswords(vault, random = { k -> ByteArray(k) { 0x11 } })
            val b = NativeWalletPasswords(vault, random = { k -> ByteArray(k) { 0x22 } })
            val start = java.util.concurrent.CountDownLatch(1)
            val results = arrayOfNulls<ByteArray>(2)
            val threads = listOf(a, b).mapIndexed { i, p -> Thread { start.await(); results[i] = p.password() } }
            threads.forEach { it.start() }
            start.countDown()
            threads.forEach { it.join() }
            assertArrayEquals(results[0], results[1])
            assertEquals(1, vault.writes.get())
            assertArrayEquals(results[0], vault.map[NATIVE_WALLET_PASSWORD_KEY]!!.toByteArray())
        }
    }

    @Test
    fun aPasswordStoreFailureHasItsOwnCode() = runBlocking {
        val broken = object : NativeWalletPasswordVault {
            override fun read(key: String): String? = throw java.security.KeyStoreException("keystore unavailable")
            override fun contains(key: String) = false
            override fun write(key: String, value: String) {}
        }
        val e = nativeEngine(bridge, NativeWalletPasswords(broken))
        assertEquals("native-password-store", code { e.createMultisigSession() })
        assertEquals("native-password-store", code { e.resumeMultisigSession(SavedMultisigSession(1, "AAAA", "AAAA")) })
        assertTrue(bridge.calls.isEmpty())
    }

    @Test
    fun passwordStoreRefusesAnUnreadableOrMalformedEntryRatherThanReplacingIt() {
        val vault = MemoryPasswordVault()
        vault.unreadable += NATIVE_WALLET_PASSWORD_KEY
        try {
            NativeWalletPasswords(vault).password()
            fail("expected refusal")
        } catch (_: IllegalStateException) {
        }
        assertEquals(0, vault.writes)
        val bad = MemoryPasswordVault().apply { map[NATIVE_WALLET_PASSWORD_KEY] = "AB".repeat(32) }
        try {
            NativeWalletPasswords(bad).password()
            fail("expected refusal")
        } catch (_: IllegalStateException) {
        }
        val fresh = NativeWalletPasswords(MemoryPasswordVault())
        val a = fresh.password()
        assertEquals(64, a.size)
        assertArrayEquals(a, fresh.password())
        assertNotEquals(String(a), String(NativeWalletPasswords(MemoryPasswordVault()).password()))
    }

    @Test
    fun savedSessionIsTheWebFormAndClosedWalletsAreGone() = runBlocking {
        val (s, _, _) = trio(4)
        val saved = s[0].save()
        assertEquals(1, saved.v)
        assertTrue(java.util.Base64.getDecoder().decode(saved.keys).isNotEmpty())
        val id = (s[0] as NativeMultisigSession).walletId
        assertTrue(id in bridge.openWallets)
        (s[0] as NativeMultisigSession).close()
        assertFalse(id in bridge.openWallets)
        assertEquals("native-error:$NATIVE_ERR_WALLET_NOT_OPEN", code { s[0].save() })
        // Every session is its own native wallet.
        assertEquals(3, s.map { (it as NativeMultisigSession).walletId }.toSet().size)
        assertFalse(s[1].toString().contains(id))
    }

    @Test
    fun stagenetSessionsGiveStagenetAddresses() = runBlocking {
        val stagenet = nativeEngine(bridge, passwords, network = MoneroNetwork.STAGENET)
        val s = stagenet.createMultisigSession()
        assertEquals("create", bridge.calls.last())
        // The fake gives mainnet-tagged addresses: a stagenet session must refuse them.
        val (ready, _, _) = trio(4)
        val saved = ready[0].save()
        val reopened = stagenet.resumeMultisigSession(saved)
        assertEquals("native-malformed-result", code { reopened.address() })
        assertTrue(s.toString().contains("STAGENET"))
    }
}
