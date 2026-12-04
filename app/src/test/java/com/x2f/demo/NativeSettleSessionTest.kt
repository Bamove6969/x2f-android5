package com.x2f.demo

import com.x2f.demo.core.escrow.EscrowEngineException
import com.x2f.demo.core.escrow.MAX_TX_SET_HEX
import com.x2f.demo.core.escrow.MultisigSession
import com.x2f.demo.core.escrow.NATIVE_ERR_BAD_TX_SET
import com.x2f.demo.core.escrow.NATIVE_ERR_DAEMON_UNAVAILABLE
import com.x2f.demo.core.escrow.NATIVE_ERR_SIGN_REFUSED
import com.x2f.demo.core.escrow.NATIVE_NO_DAEMON
import com.x2f.demo.core.escrow.NativeCallResult
import com.x2f.demo.core.escrow.NativeMoneroException
import com.x2f.demo.core.escrow.NativeMoneroWalletEngine
import com.x2f.demo.core.escrow.NativeWalletPasswords
import com.x2f.demo.core.escrow.Payout
import com.x2f.demo.core.escrow.ReleaseMath
import com.x2f.demo.core.escrow.TxStatus
import com.x2f.demo.core.escrow.isDaemonAddress
import com.x2f.demo.core.escrow.nativeLaneSubmittedProbe
import java.math.BigInteger
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * NativeMultisigSession settlement (JNI contract v3) over the wallet2-modelling fake bridge: the order of the native
 * calls (describe and check before any sign), the refusals that must keep a set unsigned, the error mapping, and
 * the daemon gate. The same flow on real wallet2 + monerod --regtest is Wallet2JniSettleTest (opt-in).
 */
class NativeSettleSessionTest {
    private val bridge = FakeWallet2Bridge()
    private var ids = 0

    private fun engine(daemon: String? = "http://127.0.0.1:18081") = NativeMoneroWalletEngine(
        bridge = bridge,
        walletPasswords = NativeWalletPasswords(MemoryPasswordVault()),
        newWalletId = { "s${ids++}" },
        daemonUri = daemon,
    )

    private suspend fun code(block: suspend () -> Unit): String = try {
        block()
        "ok"
    } catch (e: EscrowEngineException) {
        e.code
    } catch (e: NativeMoneroException) {
        e.code
    }

    private fun <T> others(all: List<T>, i: Int) = all.filterIndexed { j, _ -> j != i }

    /** buyer, seller, moderator: a finished 2-of-3 holding [funds]. */
    private suspend fun trio(daemon: String? = "http://127.0.0.1:18081", funds: BigInteger = BigInteger("1000000000000")): List<MultisigSession> {
        val e = engine(daemon)
        val s = (0..2).map { e.createMultisigSession() }
        val r1 = s.map { it.prepare() }
        val r2 = s.mapIndexed { i, x -> x.make(others(r1, i)) }
        val r3 = s.mapIndexed { i, x -> x.exchange(others(r2, i)).hex }
        s.forEachIndexed { i, x -> assertTrue(x.exchange(others(r3, i)).ready) }
        bridge.chain.balances[bridge.escrowAddress()] = funds
        return s
    }

    private val a = "4" + "A".repeat(94)
    private val b = "4" + "B".repeat(94)
    private val total = BigInteger("1000000000000")
    private val payouts = listOf(Payout(a, BigInteger("600000000000"), bearsNetworkFee = true), Payout(b, BigInteger("400000000000")))

    /** Seller and buyer exchange multisig info; the seller builds. */
    private suspend fun built(s: List<MultisigSession>, outcome: List<Payout> = payouts): String {
        val (buyer, seller) = s
        buyer.sync()
        seller.sync()
        val se = seller.exportState()
        val be = buyer.exportState()
        seller.importState(listOf(be))
        buyer.importState(listOf(se))
        return seller.buildRelease(outcome).txSet
    }

    @Test
    fun aReleaseIsBuiltCheckedSignedAndBroadcastAndDescribeAlwaysComesBeforeSign() = runBlocking {
        val s = trio()
        val (buyer, seller) = s
        assertEquals(total, buyer.sync().balance)
        assertEquals(1, buyer.incoming().size)
        val set = built(s)
        bridge.calls.clear()
        val bound = buyer.checkRelease(set, payouts)
        assertTrue(bound <= ReleaseMath.MAX_NETWORK_FEE && bound >= ReleaseMath.FEE_BOUND_FLOOR)
        val signed = buyer.signRelease(set, payouts, bound)
        // The fee bound was read once (checkRelease); signRelease re-checked offline with it, then signed.
        assertEquals(listOf("info", "describe", "balance", "fee", "info", "describe", "balance", "address", "sign"), bridge.calls)
        assertEquals(signed.txHash, buyer.submit(signed.signedHex))
        assertEquals(TxStatus.POOL, seller.txStatus(signed.txHash))
        assertFalse(seller.spentBy(signed.txHash))
        bridge.chain.mine()
        assertTrue(seller.txSeen(signed.txHash))
        assertTrue(seller.spentBy(signed.txHash))
        assertEquals(BigInteger.ZERO, seller.sync().balance)
        assertEquals(TxStatus.NONE, seller.txStatus("c".repeat(64)))
        assertEquals(TxStatus.NONE, seller.txStatus("not a hash"))
        assertEquals(listOf("http://127.0.0.1:18081"), bridge.daemons.distinct())
    }

    @Test
    fun aSetThatDoesNotPayTheOutcomeIsNeverSigned() = runBlocking {
        val s = trio()
        val buyer = s[0]
        val set = built(s)
        bridge.calls.clear()
        val wrongAddress = listOf(Payout(b, BigInteger("600000000000"), bearsNetworkFee = true), Payout(a, BigInteger("400000000000")))
        val wrongBearer = listOf(Payout(a, BigInteger("600000000000")), Payout(b, BigInteger("400000000000"), bearsNetworkFee = true))
        val notASweep = listOf(Payout(a, BigInteger("600000000000"), bearsNetworkFee = true), Payout(b, BigInteger("300000000000")))
        for (expected in listOf(wrongAddress, wrongBearer, notASweep)) {
            assertEquals(EscrowEngineException.PAYOUT_MISMATCH, code { buyer.signRelease(set, expected) })
        }
        assertTrue(bridge.calls.contains("describe"))
        assertFalse("signed: ${bridge.calls}", bridge.calls.contains("sign"))
        // The same set against its real outcome still signs: nothing was spent by the refusals.
        assertTrue(ReleaseMath.TX_HASH.matches(buyer.signRelease(set, payouts).txHash))
    }

    @Test
    fun aMalformedOrOversizedSetIsRefusedBeforeWallet2SeesIt() = runBlocking {
        val s = trio()
        val buyer = s[0]
        val set = built(s)
        bridge.calls.clear()
        val bad = listOf(
            "",
            "zz",
            set.uppercase(),
            set + "0", // odd length
            "00" + set, // not the wallet2 tx-set magic
            FakeWallet2Bridge.SET_MAGIC, // the magic alone
            set.take(FakeWallet2Bridge.SET_MAGIC.length) + "a".repeat(MAX_TX_SET_HEX), // oversized
        )
        for (x in bad) {
            assertEquals(EscrowEngineException.PAYOUT_MISMATCH, code { buyer.signRelease(x, payouts) })
            assertEquals(EscrowEngineException.PAYOUT_MISMATCH, code { buyer.checkRelease(x, payouts) })
        }
        assertFalse(bridge.calls.contains("describe"))
        assertFalse(bridge.calls.contains("sign"))
        // A well-formed set wallet2 cannot decode: refused, never signed.
        val garbage = FakeWallet2Bridge.SET_MAGIC + "00ff"
        assertEquals(EscrowEngineException.PAYOUT_MISMATCH, code { buyer.signRelease(garbage, payouts) })
        assertFalse(bridge.calls.contains("sign"))
    }

    @Test
    fun aDescriptionThatBreaksTheChecksBlocksTheSignature() = runBlocking {
        val s = trio()
        val buyer = s[0]
        val set = built(s)
        val good = (bridge.describeMultisigTxSet("s0", set) as NativeCallResult.Ok).fields
        val lies = listOf(
            good.toMutableList().also { it[3] = "1" }, // a change output
            good.toMutableList().also { it[2] = "10" }, // an unlock time
            good.toMutableList().also { it[1] = "10000000001" }, // a fee above 0.01 XMR
            good.toMutableList().also { it[4] = "999999999999" }, // inputs that are not the escrow balance
            good + listOf(a, "1"), // an extra output
        )
        for (lie in lies) {
            bridge.calls.clear()
            bridge.overrides["describe"] = NativeCallResult.Ok(lie)
            assertEquals(EscrowEngineException.PAYOUT_MISMATCH, code { buyer.signRelease(set, payouts) })
            assertFalse(bridge.calls.contains("sign"))
        }
        // Off the field contract is malformed (fatal), never a description.
        bridge.overrides["describe"] = NativeCallResult.Ok(good.toMutableList().also { it[1] = "-5" })
        assertEquals("native-malformed-result", code { buyer.signRelease(set, payouts) })
        bridge.overrides["describe"] = NativeCallResult.Ok(good.toMutableList().also { it[0] = "2" })
        assertEquals("native-malformed-result", code { buyer.signRelease(set, payouts) })
        bridge.overrides.remove("describe")
        assertFalse(bridge.calls.contains("sign"))
    }

    @Test
    fun nativeSignRefusalsAreRefusedAttemptsAndOffContractAnswersAreFatal() = runBlocking {
        val s = trio()
        val buyer = s[0]
        val set = built(s)
        for (c in listOf(NATIVE_ERR_SIGN_REFUSED, NATIVE_ERR_BAD_TX_SET)) {
            bridge.queued.getOrPut("sign") { ArrayDeque() }.addLast(NativeCallResult.Err(c, "Transaction already signed"))
            assertEquals(EscrowEngineException.PAYOUT_MISMATCH, code { buyer.signRelease(set, payouts) })
        }
        bridge.queued.getOrPut("sign") { ArrayDeque() }.addLast(NativeCallResult.Ok(listOf("abcd", "1".repeat(64))))
        assertEquals("native-malformed-result", code { buyer.signRelease(set, payouts) })
        bridge.queued.getOrPut("sign") { ArrayDeque() }.addLast(NativeCallResult.Ok(listOf(FakeWallet2Bridge.SET_MAGIC + "00", "short")))
        assertEquals("native-malformed-result", code { buyer.signRelease(set, payouts) })
    }

    @Test
    fun buildRefusalsMapAsTheWebs() = runBlocking {
        val s = trio()
        val seller = s[1]
        built(s)
        fun queue(r: NativeCallResult) = bridge.queued.getOrPut("build") { ArrayDeque() }.addLast(r)
        queue(NativeCallResult.Err("BUILD_REFUSED", "destination amount is zero"))
        assertEquals(EscrowEngineException.BUILD_FAILED, code { seller.buildRelease(payouts) })
        queue(NativeCallResult.Err("BUILD_REFUSED", "not enough outputs for specified ring size"))
        assertEquals(EscrowEngineException.NOT_READY, code { seller.buildRelease(payouts) })
        queue(NativeCallResult.Err(NATIVE_ERR_DAEMON_UNAVAILABLE, "no connection to daemon"))
        assertEquals(EscrowEngineException.NOT_READY, code { seller.buildRelease(payouts) })
        queue(NativeCallResult.Err("BUILD_FAILED", "expected 1 transaction, got 2"))
        assertEquals(EscrowEngineException.BUILD_FAILED, code { seller.buildRelease(payouts) })
        // Payouts that are not a sweep, or not payouts, never reach wallet2.
        bridge.calls.clear()
        assertEquals(EscrowEngineException.BAD_PAYOUTS, code { seller.buildRelease(listOf(Payout(a, BigInteger.ONE))) })
        assertEquals(EscrowEngineException.BAD_PAYOUTS, code { seller.buildRelease(emptyList()) })
        assertEquals(EscrowEngineException.BAD_PAYOUTS, code { seller.buildRelease(listOf(Payout(a, total), Payout(a, BigInteger.ZERO))) })
        // Part of the escrow still locked: not a full sweep yet.
        bridge.chain.locked = true
        assertEquals(EscrowEngineException.NOT_READY, code { seller.buildRelease(payouts) })
        assertFalse(bridge.calls.contains("build"))
        bridge.chain.locked = false
        // A built set that does not describe to the outcome is never handed out.
        bridge.overrides["describe"] = NativeCallResult.Ok(listOf("1", "30000000", "0", "0", total.toString(), b, total.subtract(BigInteger.valueOf(30_000_000)).toString()))
        assertEquals(EscrowEngineException.PAYOUT_MISMATCH, code { seller.buildRelease(payouts) })
        bridge.overrides.remove("describe")
        assertEquals(2, seller.buildRelease(payouts).payouts.size)
    }

    @Test
    fun badMultisigInfoIsRefusedBeforeImportAndNeverAsAnEscrowCode() = runBlocking {
        val s = trio()
        val buyer = s[0]
        bridge.calls.clear()
        for (peers in listOf(emptyList(), listOf("zz"), listOf("00" + FakeWallet2Bridge.INFO_MAGIC), listOf(FakeWallet2Bridge.INFO_MAGIC + "00", FakeWallet2Bridge.INFO_MAGIC + "01", FakeWallet2Bridge.INFO_MAGIC + "02"))) {
            val e = runCatching { buyer.importState(peers) }.exceptionOrNull()
            assertTrue("$e", e is NativeMoneroException.NativeError && e.nativeCode == "BAD_MULTISIG_INFO")
        }
        assertFalse(bridge.calls.contains("import"))
        // wallet2's own refusal is the same kind (the party wraps it: payout-mismatch / bad-spend-info).
        val e = runCatching { buyer.importState(listOf(FakeWallet2Bridge.INFO_MAGIC + "00")) }.exceptionOrNull()
        assertTrue("$e", e is NativeMoneroException.NativeError && e.nativeCode == "BAD_MULTISIG_INFO")
        // A daemon that does not answer is retried later, never a bad info.
        bridge.queued.getOrPut("import") { ArrayDeque() }.addLast(NativeCallResult.Err(NATIVE_ERR_DAEMON_UNAVAILABLE, "no connection"))
        assertEquals(EscrowEngineException.DAEMON_UNAVAILABLE, code { buyer.importState(listOf(s[1].exportState())) })
    }

    @Test
    fun withoutADaemonSettlementIsUnsupportedBeforeAnyNativeCall() = runBlocking {
        val s = trio(daemon = null)
        bridge.calls.clear()
        for (call in listOf<suspend () -> Unit>(
            { s[0].sync() },
            { s[0].buildRelease(payouts) },
            { s[0].importState(listOf(FakeWallet2Bridge.INFO_MAGIC + "00")) },
            { s[0].submit(FakeWallet2Bridge.SET_MAGIC + "00") },
            { s[0].txStatus("a".repeat(64)) },
        )) {
            val e = runCatching { call() }.exceptionOrNull()
            assertTrue("$e", e is EscrowEngineException && e.code == EscrowEngineException.UNSUPPORTED)
        }
        assertEquals(NATIVE_NO_DAEMON, runCatching { s[0].sync() }.exceptionOrNull()!!.message!!.substringAfter(": "))
        for (c in listOf("connect", "refresh", "import", "build", "submit", "status", "fee")) assertFalse("$c called", bridge.calls.contains(c))
        // Local reads still answer, and spentBy fails closed (false).
        assertEquals(total, s[0].incoming().single().amountAtomic)
        assertFalse(s[0].spentBy("a".repeat(64)))
        // A daemon address that is not a plain http(s) host is refused the same way.
        // So is plain http to anything but loopback (TLS is never optional off this device), and any .onion host.
        for (refused in listOf("http://user:pw@node.example:18081", "http://node.example:18081", "http://10.0.0.2:18081", "http://127.0.0.1.example:18081", "ftp://127.0.0.1:18081")) {
            val t = trio(daemon = refused)
            bridge.calls.clear()
            assertEquals(refused, EscrowEngineException.UNSUPPORTED, code { t[0].sync() })
            assertFalse(refused, bridge.calls.contains("connect"))
            t.forEach { it.close() }
        }
    }

    @Test
    fun theDaemonAddressRuleIsHttpsOrALoopbackHttpAndNeverOnion() {
        for (ok in listOf("https://node.example:18089", "https://node.example", "http://127.0.0.1:18081", "http://127.8.9.10/", "http://localhost:18081", "http://LOCALHOST:18081", "https://Node.Example.", "https://node.example:65535", "http://127.0.0.1:1", "http://127.255.255.254:18081", "http://127.0.0.0:18081")) {
            assertTrue(ok, isDaemonAddress(ok))
        }
        for (no in listOf("http://node.example:18081", "http://192.168.1.2:18081", "http://.onion", "http://abcdefghijklmnop.onion:18081", "https://abcdefghijklmnop.onion:18089",
            "https://X.ONION", "https://x.onion.", "https://x.Onion..:18089", "http://x.onion.:18081", "https://onion", "http://LOCALHOST.example:18081", "https://...",
            "http://localhost.:18081", "http://127.0.0.1.:18081", "http://LOCALHOST..:18081", "https://node.example:65536", "https://node.example:99999", "http://127.0.0.1:0",
            "http://127.999.0.1:18081", "http://127.256.0.1:18081", "http://127.08.0.1:18081", "http://127.010.0.1:18081", "http://127.0.0.00:18081", "http://0127.0.0.1:18081", "http://128.0.0.1:18081", "http://127.0.0:18081", "https://", "https://a b", "https://user@node.example")) {
            assertFalse(no, isDaemonAddress(no))
        }
    }

    @Test
    fun aCallerCancelledWhileItsCallRanNeverGetsTheResultEvenWhenTheCallFinishedFirst() = runBlocking {
        val s = trio()
        val tx = built(s)
        val buyer = s[0]
        bridge.calls.clear()
        lateinit var job: kotlinx.coroutines.Job
        var got: Any? = null
        // The sign runs and the caller is cancelled meanwhile; then the caller only reaches its await once the call
        // finished (the probe waits for it), the case where CompletableFuture.await returns without a cancel check.
        bridge.onCall = { if (it == "sign") job.cancel() }
        // signRelease is this job's only lane call (one block: describe, check, sign).
        nativeLaneSubmittedProbe = { f -> runCatching { f.join() } }
        try {
            job = launch(Dispatchers.Default, start = kotlinx.coroutines.CoroutineStart.LAZY) { got = buyer.signRelease(tx, payouts) }
            job.start()
            job.join()
        } finally {
            bridge.onCall = null
            nativeLaneSubmittedProbe = null
        }
        assertTrue("sign" in bridge.calls)
        assertTrue(job.isCancelled)
        assertEquals("a cancelled caller got the signed set", null, got)
        s.forEach { it.close() }
    }

    @Test
    fun aCallerThatGivesUpOnAHungWalletCallReturnsWhileTheCloseStaysQueued() = runBlocking {
        val s = trio()
        val release = java.util.concurrent.CountDownLatch(1)
        bridge.beforeRefresh = { release.await() }
        // wallet2 blocks (a hung daemon): the caller's timeout returns at once, the lane stays busy.
        val started = System.nanoTime()
        assertEquals(null, kotlinx.coroutines.withTimeoutOrNull(200) { s[0].sync() })
        assertTrue(System.nanoTime() - started < 5_000_000_000L)
        // A call queued behind it and abandoned never runs.
        bridge.calls.clear()
        assertEquals(null, kotlinx.coroutines.withTimeoutOrNull(100) { s[1].exportState() })
        // The close is queued: it runs once the hung call returns, never dropped.
        val closing = launch(Dispatchers.Default) { s[0].close() }
        assertFalse(bridge.calls.contains("close"))
        bridge.beforeRefresh = null
        release.countDown()
        closing.join()
        assertTrue(bridge.calls.contains("close"))
        assertFalse("an abandoned queued call ran", bridge.calls.contains("export"))
        s.drop(1).forEach { it.close() }
    }

    @Test
    fun settlementBeforeSetupEndsIsNotReady() = runBlocking {
        val s = engine().createMultisigSession()
        for (call in listOf<suspend () -> Unit>({ s.sync() }, { s.exportState() }, { s.buildRelease(payouts) }, { s.signRelease(FakeWallet2Bridge.SET_MAGIC + "00", payouts) })) {
            assertEquals(EscrowEngineException.NOT_READY, code { call() })
        }
        s.close()
        assertTrue(bridge.openWallets.isEmpty())
    }

    @Test
    fun theFeeBoundFollowsTheWebsFeeCeiling() {
        val est = ReleaseMath.feeEstimate(BigInteger.valueOf(20_000), BigInteger.valueOf(80_000), BigInteger.valueOf(10_000))
        // verify.ts: ceil(weight * 80000 / 10000) * 10000 * 4, at least 0.0002 XMR.
        val weight = ReleaseMath.estimateTxWeight(1, 2)
        val normal = (weight * BigInteger.valueOf(80_000) + BigInteger.valueOf(9_999)).divide(BigInteger.valueOf(10_000)) * BigInteger.valueOf(10_000)
        assertEquals((normal * BigInteger.valueOf(4)).max(ReleaseMath.FEE_BOUND_FLOOR), ReleaseMath.feeCeiling(est, 1, 2))
        assertEquals(ReleaseMath.MAX_NETWORK_FEE, ReleaseMath.feeCeiling(ReleaseMath.feeEstimate(BigInteger.TEN.pow(9), null, null), 100, 16))
        assertEquals(EscrowEngineException.DAEMON_UNAVAILABLE, runCatching { ReleaseMath.feeEstimate(BigInteger.ZERO, null, null) }.exceptionOrNull().let { (it as EscrowEngineException).code })
        assertEquals(EscrowEngineException.PAYOUT_MISMATCH, runCatching { ReleaseMath.estimateTxWeight(1, 17) }.exceptionOrNull().let { (it as EscrowEngineException).code })
    }
}
