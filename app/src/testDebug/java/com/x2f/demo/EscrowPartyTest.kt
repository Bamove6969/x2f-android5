package com.x2f.demo

import com.x2f.demo.core.crypto.ChatIdentity
import com.x2f.demo.core.crypto.ChatParticipants
import com.x2f.demo.core.crypto.ChatProtocolV2
import com.x2f.demo.core.crypto.ChatRole
import com.x2f.demo.core.crypto.EscrowEnvelopeV1
import com.x2f.demo.core.escrow.BuiltRelease
import com.x2f.demo.core.escrow.DerivedEscrowAddress
import com.x2f.demo.core.escrow.EscrowBalance
import com.x2f.demo.core.escrow.EscrowEngineException
import com.x2f.demo.core.escrow.EscrowParty
import com.x2f.demo.core.escrow.EscrowPartyChannel
import com.x2f.demo.core.escrow.EscrowTransport
import com.x2f.demo.core.escrow.EscrowWalletEngine
import com.x2f.demo.core.escrow.KexResult
import com.x2f.demo.core.escrow.MultisigSession
import com.x2f.demo.core.escrow.NativeMoneroWalletEngine
import com.x2f.demo.core.escrow.NativeWalletPasswords
import com.x2f.demo.core.escrow.Outcome
import com.x2f.demo.core.escrow.PartyError
import com.x2f.demo.core.escrow.PartyListener
import com.x2f.demo.core.escrow.PartyState
import com.x2f.demo.core.escrow.PartyStore
import com.x2f.demo.core.escrow.Payout
import com.x2f.demo.core.escrow.SavedMultisigSession
import com.x2f.demo.core.escrow.SignedRelease
import com.x2f.demo.core.escrow.StagingEscrowWalletEngine
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.long
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.math.BigInteger
import java.security.MessageDigest

/**
 * [EscrowParty] beyond the web's traces (EscrowPartyGoldenVectorsTest): three Android parties reach the
 * same address; state is saved before every frame leaves and before a received message is acted on; a
 * failed save stops the party with nothing sent; engines without a multisig session (the JNI engine) stop
 * it before anything is sent; non-converging setup; a slow daemon is retried, not fatal; the relay driver.
 */
class EscrowPartyTest {
    private val ids = listOf("buyer", "seller", "mod").associateWith { ChatIdentity.fromSeed(sha("party-test/$it")) }
    private val participants = ChatParticipants(ids.getValue("buyer").publicKeys, ids.getValue("seller").publicKeys, ids.getValue("mod").publicKeys)
    private val channel = ChatProtocolV2.channelFor("ABCD-EFGH-JKMN-PQRS", "escrow")

    private fun sha(s: String) = MessageDigest.getInstance("SHA-256").digest(s.toByteArray())

    private class Log {
        val events = mutableListOf<Pair<String, String>>()
        var stored: String? = null
        var failSaves = false
    }

    private inner class Node(
        val role: ChatRole,
        engine: EscrowWalletEngine = StagingEscrowWalletEngine(multisigSeed = { sha("wallet/${role.wire}") }),
        val log: Log = Log(),
    ) {
        val outbox = ArrayDeque<JsonObject>()
        var ready: DerivedEscrowAddress? = null
        var refused: String? = null
        var closed = false
        val ignored = mutableListOf<String>()
        val store = object : PartyStore {
            override suspend fun load() = log.stored
            override suspend fun save(wire: String) {
                if (log.failSaves) error("disk full")
                log.stored = wire
                log.events += "save" to wire
            }
        }
        val party = EscrowParty(
            role, channel, ids.getValue(role.wire), participants, engine, store,
            { e -> outbox += e; log.events += "send" to EscrowEnvelopeV1.frameText(e) },
            { closed = true },
            object : PartyListener {
                override fun onIgnored(reason: String) { ignored += reason }
                override fun onReady(address: DerivedEscrowAddress) { ready = address }
                override fun onReadyRefused(code: String) { refused = code }
            },
        )
    }

    /** Delivers every frame in flight to both other roles until none is left. */
    private suspend fun pump(nodes: List<Node>) {
        while (true) {
            val from = nodes.firstOrNull { it.outbox.isNotEmpty() } ?: return
            val f = from.outbox.removeFirst()
            for (n in nodes) if (n !== from) n.party.onFrame(EscrowEnvelopeV1.parseFrame(EscrowEnvelopeV1.frameText(f)))
        }
    }

    private fun stateOf(n: Node) = PartyState.fromWire(n.log.stored!!, channel)

    @Test
    fun threeAndroidPartiesAgreeOnTheAddressTheirOwnWalletsDerived() = runBlocking {
        val nodes = ChatRole.entries.map { Node(it) }
        nodes.forEach { it.party.start() }
        pump(nodes)
        val addrs = nodes.map { assertNotNull(it.ready); it.ready!!.address }
        assertEquals(1, addrs.toSet().size)
        nodes.forEach {
            assertEquals(it.ready!!.address, stateOf(it).address)
            assertEquals(it.role, it.ready!!.role)
            assertEquals(channel, it.ready!!.channel)
            assertTrue(it.ignored.isEmpty())
        }
        assertTrue(addrs[0].startsWith("4") && addrs[0].length == 95)
    }

    @Test
    fun threePartiesOnTheJniV2EngineReachTheSameAddressOverAWallet2ModelBridge() = runBlocking {
        // NativeMultisigSession end to end through the party (make returns a kex message, two exchange rounds).
        val bridge = FakeWallet2Bridge()
        val passwords = NativeWalletPasswords(MemoryPasswordVault())
        val nodes = ChatRole.entries.map { Node(it, NativeMoneroWalletEngine(bridge = bridge, walletPasswords = passwords)) }
        nodes.forEach { it.party.start() }
        pump(nodes)
        val addrs = nodes.map { assertNotNull(it.refused ?: "", it.ready); it.ready!!.address }
        assertEquals(1, addrs.toSet().size)
        assertTrue(addrs[0].startsWith("4") && addrs[0].length == 95)
        nodes.forEach { assertEquals(1, stateOf(it).session.v) }
        assertEquals(3, bridge.calls.count { it == "create" })
    }

    @Test
    fun aPartyThatFailsAfterItsNativeWalletOpenedKeepsItForReadsUntilStop() = runBlocking {
        // Review M1: a failure that is not a PartyError (here a failed save) leaves the wallet open for the reads
        // readable() still allows; stop() closes it.
        val bridge = FakeWallet2Bridge()
        val n = Node(ChatRole.BUYER, NativeMoneroWalletEngine(bridge = bridge, walletPasswords = NativeWalletPasswords(MemoryPasswordVault())))
        n.log.failSaves = true // the wallet is made, then the first save fails: the party fails
        n.party.start()
        assertEquals(1, bridge.calls.count { it == "create" })
        assertTrue(n.party.failure != null)
        assertEquals(1, bridge.openWallets.size)
        n.party.stop()
        assertTrue("left open: ${bridge.openWallets}", bridge.openWallets.isEmpty())
    }

    /** A session that counts close() calls and refuses every call after it (as the native one: WALLET_NOT_OPEN). */
    private class CloseTracking(val inner: MultisigSession) : MultisigSession by inner {
        var closes = 0
        private fun open() {
            if (closes > 0) throw EscrowEngineException("WALLET_NOT_OPEN", "closed")
        }
        override suspend fun sync(): EscrowBalance { open(); return inner.sync() }
        override suspend fun incoming() = run { open(); inner.incoming() }
        override suspend fun txSeen(txHash: String): Boolean { open(); return inner.txSeen(txHash) }
        override suspend fun spentBy(txHash: String): Boolean { open(); return inner.spentBy(txHash) }
        override suspend fun close() { closes += 1; inner.close() }
    }

    private class CloseTrackingEngine(val inner: StagingEscrowWalletEngine) : EscrowWalletEngine by inner {
        val sessions = mutableListOf<CloseTracking>()
        override suspend fun createMultisigSession(): MultisigSession = CloseTracking(inner.createMultisigSession()).also { sessions += it }
    }

    @Test
    fun afterTheTransportEndsTheWalletStaysOpenForReadsUntilStop() = runBlocking {
        val engine = CloseTrackingEngine(StagingEscrowWalletEngine(multisigSeed = { sha("wallet/buyer") }))
        val n = Node(ChatRole.BUYER, engine)
        n.party.start()
        n.party.transportEnded(IllegalStateException("4404"))
        assertTrue(n.closed)
        assertTrue(n.party.failure !is PartyError)
        assertEquals(0, engine.sessions.single().closes)
        // funds() and landed() still read the wallet (the web's after-close reads), never WALLET_NOT_OPEN.
        assertEquals(BigInteger.ZERO, n.party.funds().balance)
        assertNull(n.party.landed(Outcome(listOf(Payout("4" + "B".repeat(94), BigInteger.TEN)), ChatRole.SELLER, ChatRole.BUYER)))
        assertEquals(false, n.party.keyPays("a".repeat(64), "b".repeat(64), listOf(Payout("4" + "B".repeat(94), BigInteger.TEN))))
        n.party.stop()
        assertEquals(1, engine.sessions.single().closes)
        assertEquals(PartyError.STOPPED, (runCatching { n.party.funds() }.exceptionOrNull() as? PartyError)?.code)
    }

    @Test
    fun aPartyErrorClosesTheWalletAtOnceAndRefusesReads() = runBlocking {
        val engine = CloseTrackingEngine(StagingEscrowWalletEngine(multisigSeed = { sha("wallet/buyer") }))
        val n = Node(ChatRole.BUYER, engine)
        n.party.start()
        n.party.transportEnded(PartyError(PartyError.EQUIVOCATION))
        assertEquals(1, engine.sessions.single().closes)
        assertEquals(PartyError.EQUIVOCATION, (runCatching { n.party.funds() }.exceptionOrNull() as? PartyError)?.code)
        n.party.stop() // idempotent: closes again at most harmlessly
        assertTrue(engine.sessions.single().closes >= 1)
    }

    /** The staging engine under another mode, its sessions without MultisigChainProofs (no tx-key proof). */
    private class NoProofsEngine(val inner: StagingEscrowWalletEngine, override val mode: com.x2f.demo.core.escrow.WalletEngineMode) : EscrowWalletEngine by inner {
        override suspend fun createMultisigSession(): MultisigSession = RecordingSession(inner.createMultisigSession(), Recorder())
        override suspend fun resumeMultisigSession(saved: SavedMultisigSession, keysOnlyAllowed: Boolean): MultisigSession = RecordingSession(inner.resumeMultisigSession(saved, keysOnlyAllowed), Recorder())
    }

    /** Records what each resume was allowed (N5). */
    private class KeysOnlyEngine(val inner: StagingEscrowWalletEngine) : EscrowWalletEngine by inner {
        val allowed = mutableListOf<Boolean>()
        override suspend fun resumeMultisigSession(saved: SavedMultisigSession, keysOnlyAllowed: Boolean): MultisigSession {
            allowed += keysOnlyAllowed
            return inner.resumeMultisigSession(saved, keysOnlyAllowed)
        }
    }

    @Test
    fun aResumeIsAllowedAKeysOnlyOpenOnlyWhenThePartyIsToldSo() = runBlocking {
        val log = Log()
        val engine = KeysOnlyEngine(StagingEscrowWalletEngine(multisigSeed = { sha("wallet/buyer") }))
        Node(ChatRole.BUYER, engine, log).party.start()
        // A second start resumes from the store: by default never keys only.
        Node(ChatRole.BUYER, engine, log).party.start()
        // A restored trade's party (EscrowPartyChannel.forAttestation keysOnlyResume).
        Node(ChatRole.BUYER, engine, log).also { it.party.keysOnlyResume = true }.party.start()
        assertEquals(listOf(false, true), engine.allowed)
    }

    /** Review N3: a builder takes its DONE without a tx-key proof only on the staging engine. */
    private fun builderSettles(sellerMode: com.x2f.demo.core.escrow.WalletEngineMode): Pair<String?, Boolean> = runBlocking {
        val ledger = com.x2f.demo.core.escrow.StagingLedger()
        fun staging(r: ChatRole) = StagingEscrowWalletEngine(multisigSeed = { sha("wallet/${r.wire}") }, ledger = ledger)
        val nodes = ChatRole.entries.map { r -> Node(r, if (r == ChatRole.SELLER) NoProofsEngine(staging(r), sellerMode) else staging(r)) }
        nodes.forEach { it.party.start() }
        pump(nodes)
        nodes.forEach { assertNotNull(it.ready) }
        ledger.fund(BigInteger("1000000000000"))
        ledger.mine(12)
        val o = Outcome(listOf(Payout("4" + "B".repeat(94), BigInteger("1000000000000"), bearsNetworkFee = true)), ChatRole.SELLER, ChatRole.BUYER)
        val seller = nodes[1].party.settle(o)
        val buyer = nodes[0].party.settle(o)
        repeat(20) {
            nodes.forEach { it.party.tick() }
            pump(nodes)
            ledger.mine(1)
        }
        assertTrue(buyer.isCompleted)
        val sellerDone = seller.isCompleted
        (if (sellerDone) seller.await() else null) to (nodes[1].party.landed(o) != null)
    }

    /** Three parties on the JNI v3 engine over the wallet2-modelling bridge, funded with [funds]. */
    private suspend fun nativeTrio(bridge: FakeWallet2Bridge, funds: BigInteger): List<Node> {
        val passwords = NativeWalletPasswords(MemoryPasswordVault())
        val nodes = ChatRole.entries.map { Node(it, NativeMoneroWalletEngine(bridge = bridge, walletPasswords = passwords, daemonUri = "http://127.0.0.1:18081")) }
        nodes.forEach { it.party.start() }
        pump(nodes)
        nodes.forEach { assertNotNull(it.refused ?: "", it.ready) }
        bridge.chain.balances[nodes[0].ready!!.address] = funds
        return nodes
    }

    @Test
    fun aReleaseRunsThroughTheNativeSessionsSettleCallsAndTheBuyersCoSignLands() = runBlocking {
        // Contract v3 end to end through the party: the seller (builder) exports, imports and builds; the buyer
        // imports, checks the set against the outcome, signs exactly it, broadcasts, and reports done.
        val bridge = FakeWallet2Bridge()
        val total = BigInteger("1000000000000")
        val nodes = nativeTrio(bridge, total)
        val o = Outcome(listOf(Payout("4" + "B".repeat(94), BigInteger("990000000000"), bearsNetworkFee = true), Payout("4" + "C".repeat(94), BigInteger("10000000000"))), ChatRole.SELLER, ChatRole.BUYER)
        val seller = nodes[1].party.settle(o)
        val buyer = nodes[0].party.settle(o)
        repeat(20) {
            nodes.forEach { it.party.tick() }
            pump(nodes)
            bridge.chain.mine()
        }
        assertTrue(nodes.map { it.party.failure }.toString(), buyer.isCompleted)
        val txHash = buyer.await()!!
        assertEquals(BigInteger.ZERO, bridge.chain.balances[nodes[0].ready!!.address])
        assertEquals(txHash to true, bridge.chain.txs.keys.single() to bridge.chain.txs.values.single().second)
        // The buyer's wallet described the set before it signed it, and signed once.
        val describedAt = bridge.calls.indexOf("describe")
        assertTrue(describedAt >= 0 && describedAt < bridge.calls.indexOf("sign"))
        assertEquals(1, bridge.calls.count { it == "sign" })
        // JNI v4: the builder's own saved tx key proves (check_tx_key) the tx in a block pays the outcome: its DONE.
        assertTrue(seller.isCompleted)
        assertNull(seller.await()) // the builder's settle resolves with null once its own wallet saw the tx land
        assertEquals(txHash, nodes[1].party.landed(o))
        assertTrue(bridge.calls.contains("checkTxKey"))
        nodes.forEach { it.party.stop() }
        assertTrue("left open: ${bridge.openWallets}", bridge.openWallets.isEmpty())
    }

    @Test
    fun anOffContractNativeSignAnswerFailsTheCoSignerAndStopClosesEveryWallet() = runBlocking {
        val bridge = FakeWallet2Bridge()
        val total = BigInteger("1000000000000")
        val nodes = nativeTrio(bridge, total)
        val o = Outcome(listOf(Payout("4" + "B".repeat(94), total, bearsNetworkFee = true)), ChatRole.SELLER, ChatRole.BUYER)
        // wallet2 "signs" but answers off the field contract: fatal (never a broadcast), funds untouched.
        bridge.overrides["sign"] = com.x2f.demo.core.escrow.NativeCallResult.Ok(listOf("not hex", "x"))
        nodes[1].party.settle(o)
        val buyer = nodes[0].party.settle(o)
        repeat(10) {
            nodes.forEach { runCatching { it.party.tick() } }
            pump(nodes)
        }
        assertTrue(bridge.calls.contains("sign"))
        assertTrue(nodes[0].party.failure != null)
        assertTrue(runCatching { withTimeout(5_000) { buyer.await() } }.isFailure)
        assertEquals(0, bridge.calls.count { it == "submit" })
        assertEquals(total, bridge.chain.balances[nodes[0].ready!!.address])
        nodes.forEach { it.party.stop() }
        assertTrue("left open: ${bridge.openWallets}", bridge.openWallets.isEmpty())
    }

    @Test
    fun aNativeBuilderWhoseTxKeyDoesNotProveTheOutcomeNeverTakesItsDone() = runBlocking {
        // The tx lands (the buyer's co-sign), but check_tx_key with the builder's key shows the payouts received
        // nothing (or the daemon cannot be read): the builder fails closed and its settle stays open.
        for (answer in listOf("zeros", "unavailable", "refused")) {
            val bridge = FakeWallet2Bridge()
            val total = BigInteger("1000000000000")
            val nodes = nativeTrio(bridge, total)
            bridge.overrides["checkTxKey"] = when (answer) {
                "zeros" -> com.x2f.demo.core.escrow.NativeCallResult.Ok(listOf("0", bridge.chain.fee.toString(), "0", "0"))
                "unavailable" -> com.x2f.demo.core.escrow.NativeCallResult.Err(com.x2f.demo.core.escrow.NATIVE_ERR_DAEMON_UNAVAILABLE, "down")
                else -> com.x2f.demo.core.escrow.NativeCallResult.Err(com.x2f.demo.core.escrow.NATIVE_ERR_BAD_ARGUMENT, "an address does not derive")
            }
            val o = Outcome(listOf(Payout("4" + "B".repeat(94), BigInteger("990000000000"), bearsNetworkFee = true), Payout("4" + "C".repeat(94), BigInteger("10000000000"))), ChatRole.SELLER, ChatRole.BUYER)
            val seller = nodes[1].party.settle(o)
            val buyer = nodes[0].party.settle(o)
            repeat(20) {
                nodes.forEach { it.party.tick() }
                pump(nodes)
                bridge.chain.mine()
            }
            assertTrue(answer, buyer.isCompleted)
            assertTrue(answer, bridge.calls.contains("checkTxKey"))
            assertTrue(answer, !seller.isCompleted)
            assertNull(answer, nodes[1].party.landed(o))
            nodes.forEach { it.party.stop() }
        }
    }

    private class NativeRun(val bridge: FakeWallet2Bridge, val nodes: List<Node>, val o: Outcome, val seller: kotlinx.coroutines.Deferred<String?>, val buyer: kotlinx.coroutines.Deferred<String?>)

    private val payB = "4" + "B".repeat(94)
    private val payC = "4" + "C".repeat(94)

    /** B (990 XMR less the whole fee) and C (10 XMR), released by the seller (builder) and the buyer's co-sign. */
    private suspend fun nativeRelease(setup: (FakeWallet2Bridge) -> Unit = {}, afterMine: (FakeWallet2Bridge) -> Unit = {}): NativeRun {
        val bridge = FakeWallet2Bridge()
        val nodes = nativeTrio(bridge, BigInteger("1000000000000"))
        setup(bridge)
        val o = Outcome(listOf(Payout(payB, BigInteger("990000000000"), bearsNetworkFee = true), Payout(payC, BigInteger("10000000000"))), ChatRole.SELLER, ChatRole.BUYER)
        val seller = nodes[1].party.settle(o)
        val buyer = nodes[0].party.settle(o)
        repeat(20) {
            nodes.forEach { it.party.tick() }
            pump(nodes)
            bridge.chain.mine()
            afterMine(bridge)
        }
        assertTrue(nodes.map { it.party.failure }.toString(), buyer.isCompleted)
        return NativeRun(bridge, nodes, o, seller, buyer)
    }

    /** A checkTxKey answer with one field changed ([i]: 0 inPool, 1 fee, 2.. received). */
    private fun keyAnswer(answer: com.x2f.demo.core.escrow.NativeCallResult, i: Int, f: (String) -> String): com.x2f.demo.core.escrow.NativeCallResult {
        val ok = answer as? com.x2f.demo.core.escrow.NativeCallResult.Ok ?: return answer
        return com.x2f.demo.core.escrow.NativeCallResult.Ok(ok.fields.mapIndexed { j, v -> if (j == i) f(v) else v })
    }

    @Test
    fun aNativeBuilderTakesNoDoneForAPayoutShortByMoreThanItsFeeShare() = runBlocking {
        // B is answered one atomic unit below 990 XMR less the fee: positive, but short (amount guard, not >= 0).
        for (short in listOf(false, true)) {
            val run = nativeRelease(setup = { b ->
                if (short) b.rewrite = { name, _, a -> if (name == "checkTxKey") keyAnswer(a, 2) { (BigInteger(it) - BigInteger.ONE).toString() } else a }
            })
            assertEquals("short=$short", !short, run.seller.isCompleted)
            assertEquals("short=$short", !short, run.nodes[1].party.landed(run.o) != null)
            run.nodes.forEach { it.party.stop() }
        }
    }

    @Test
    fun aNativeBuilderTakesNoDoneWhileTheKeyCheckSaysThePoolForATxInABlock() = runBlocking {
        for (pool in listOf(false, true)) {
            val run = nativeRelease(setup = { b ->
                if (pool) b.rewrite = { name, _, a -> if (name == "checkTxKey") keyAnswer(a, 0) { "1" } else a }
            })
            assertTrue(run.bridge.chain.txs.values.single().second)
            assertEquals("pool=$pool", !pool, run.seller.isCompleted)
            assertEquals("pool=$pool", !pool, run.nodes[1].party.landed(run.o) != null)
            run.nodes.forEach { it.party.stop() }
        }
    }

    @Test
    fun aNativeBuilderNeverTakesAnOutgoingPoolTxAsLanded() = runBlocking {
        // The named tx does not read as spent; the wallet lists the same set under another hash, which the daemon
        // has in a block and the builder's key proves. landed() takes only a row the wallet shows in a block.
        val other = "ab".repeat(32)
        for (inPool in listOf(false, true)) {
            val run = nativeRelease(
                setup = { b ->
                    b.rewrite = { name, h, a ->
                        when {
                            name == "spentBy" && h != other -> com.x2f.demo.core.escrow.NativeCallResult.Ok(listOf("0"))
                            name == "outgoing" && inPool && a is com.x2f.demo.core.escrow.NativeCallResult.Ok ->
                                com.x2f.demo.core.escrow.NativeCallResult.Ok(a.fields.mapIndexed { j, v -> if (j > 0 && (j - 1) % 4 == 1 && a.fields[j - 1] == other) "" else v })
                            else -> a
                        }
                    }
                },
                afterMine = { b ->
                    val h = b.chain.txs.keys.firstOrNull { it != other }
                    if (h != null && other !in b.chain.txs) {
                        b.chain.txs[other] = b.chain.txs[h]!!
                        b.chain.sets[other] = b.chain.sets[h]!!
                    }
                },
            )
            assertTrue("inPool=$inPool", !run.seller.isCompleted) // settle's DONE takes only the named tx
            assertEquals("inPool=$inPool", if (inPool) null else other, run.nodes[1].party.landed(run.o))
            run.nodes.forEach { it.party.stop() }
        }
    }

    @Test
    fun keyPaysRefusesADustPayoutThatReceivedNothing() = runBlocking {
        // A fee-bearing payout no larger than the fee: its share covers it, yet it received nothing (received > 0).
        val run = nativeRelease()
        val h = run.buyer.await()!!
        val key = FakeWallet2Bridge.txKeyOf(run.bridge.chain.sets[h]!!)
        val fee = run.bridge.chain.fee
        val to = listOf(Payout(payB, fee, bearsNetworkFee = true), Payout(payC, BigInteger("10000000000")))
        for (got in listOf("1", "0")) {
            run.bridge.overrides["checkTxKey"] = com.x2f.demo.core.escrow.NativeCallResult.Ok(listOf("0", fee.toString(), got, "10000000000"))
            assertEquals("received=$got", got != "0", run.nodes[1].party.keyPays(h, key, to))
        }
        run.nodes.forEach { it.party.stop() }
    }

    @Test
    fun keyPaysRefusesAFeeAboveTheNetworkFeeCap() = runBlocking {
        val run = nativeRelease()
        val h = run.buyer.await()!!
        val key = FakeWallet2Bridge.txKeyOf(run.bridge.chain.sets[h]!!)
        val max = com.x2f.demo.core.escrow.ReleaseMath.MAX_NETWORK_FEE
        for (fee in listOf(max, max + BigInteger.ONE)) {
            val b = BigInteger("990000000000") - max
            run.bridge.overrides["checkTxKey"] = com.x2f.demo.core.escrow.NativeCallResult.Ok(listOf("0", fee.toString(), b.toString(), "10000000000"))
            assertEquals("fee=$fee", fee == max, run.nodes[1].party.keyPays(h, key, run.o.to))
        }
        run.nodes.forEach { it.party.stop() }
    }

    @Test
    fun aNonStagingBuilderWithoutTxKeyProofsNeverTakesItsDone() {
        val (_, stagingLanded) = builderSettles(com.x2f.demo.core.escrow.WalletEngineMode.STAGING_TEST)
        assertTrue(stagingLanded)
        val (_, nativeLanded) = builderSettles(com.x2f.demo.core.escrow.WalletEngineMode.NATIVE_MONERO_JNI)
        assertTrue(!nativeLanded)
    }

    @Test
    fun restartingAPartyNeverLeaksANativeWallet() = runBlocking {
        val bridge = FakeWallet2Bridge()
        val passwords = NativeWalletPasswords(MemoryPasswordVault())
        val log = Log()
        repeat(3) { i ->
            val n = Node(ChatRole.BUYER, NativeMoneroWalletEngine(bridge = bridge, walletPasswords = passwords), log)
            n.party.start()
            assertNull(n.party.failure)
            assertEquals("restart $i", 1, bridge.openWallets.size)
            n.party.stop()
            assertTrue("restart $i left open: ${bridge.openWallets}", bridge.openWallets.isEmpty())
        }
        assertEquals(1, bridge.calls.count { it == "create" })
        assertEquals(2, bridge.calls.count { it == "open" })
        assertEquals(3, bridge.calls.count { it == "close" })
    }

    @Test
    fun stoppingTheChannelClosesTheNativeWalletsAtReadyAndMidSetup() = runBlocking {
        for (midSetup in listOf(false, true)) {
            val bridge = FakeWallet2Bridge()
            val passwords = NativeWalletPasswords(MemoryPasswordVault())
            val relay = mutableMapOf<ChatRole, MemTransport>()
            val roles = if (midSetup) listOf(ChatRole.BUYER) else ChatRole.entries.toList()
            roles.forEach { relay[it] = MemTransport(it, relay) }
            val readies = mutableMapOf<ChatRole, String>()
            val channels = roles.map { role ->
                EscrowPartyChannel.forParty(relay.getValue(role), 50) { send, close ->
                    EscrowParty(
                        role, channel, ids.getValue(role.wire), participants,
                        NativeMoneroWalletEngine(bridge = bridge, walletPasswords = passwords),
                        object : PartyStore {
                            var s: String? = null
                            override suspend fun load() = s
                            override suspend fun save(wire: String) { s = wire }
                        },
                        send, close,
                        object : PartyListener {
                            override fun onReady(address: DerivedEscrowAddress) { synchronized(readies) { readies[role] = address.address } }
                        },
                        resendMs = 50, resendMaxMs = 200,
                    )
                }
            }
            channels.forEach { it.start(this) }
            if (midSetup) {
                withTimeout(5_000) { while (bridge.openWallets.isEmpty()) delay(10) }
            } else {
                withTimeout(10_000) { while (synchronized(readies) { readies.size } < 3) delay(10) }
            }
            assertEquals(roles.size, bridge.openWallets.size)
            channels.forEach { it.stop() }
            assertTrue("midSetup=$midSetup left open: ${bridge.openWallets}", bridge.openWallets.isEmpty())
        }
    }

    @Test
    fun everyFrameLeavesOnlyAfterItsSeqAndContentWereSaved() = runBlocking {
        val nodes = ChatRole.entries.map { Node(it) }
        nodes.forEach { it.party.start() }
        pump(nodes)
        for (n in nodes) {
            var lastSaved: PartyState? = null
            var sends = 0
            for ((kind, text) in n.log.events) {
                if (kind == "save") {
                    lastSaved = PartyState.fromWire(text, channel)
                    continue
                }
                sends++
                val seq = EscrowEnvelopeV1.parseFrame(text).let { (it as JsonObject).getValue("seq").jsonPrimitive.long }
                val saved = lastSaved!!
                assertEquals("${n.role}: the frame's seq is the one saved just before", saved.seq, seq)
                // Its content is in the saved state (sent) before it leaves: open it as a recipient.
                val to = ChatRole.entries.first { it != n.role }
                val opened = EscrowEnvelopeV1.open(EscrowEnvelopeV1.parseFrame(text), ids.getValue(to.wire), to, participants, channel, com.x2f.demo.core.crypto.ChatReplayGuard(channel))
                val key = ((opened.payload as com.x2f.demo.core.crypto.PayloadValue.Obj)["key"] as com.x2f.demo.core.crypto.PayloadValue.Str).value
                assertNotNull("${n.role}: $key saved before it was sent", saved.sent[key])
            }
            assertTrue(sends >= 5)
        }
    }

    @Test
    fun aReceivedMessageIsSavedBeforeThePartyActsOnIt() = runBlocking {
        val nodes = ChatRole.entries.map { Node(it) }
        nodes.forEach { it.party.start() }
        val buyer = nodes[0]
        // The seller's prepare reaches the buyer: saved (received + guard), nothing sent (the mod's is missing).
        val sellerPrepare = nodes[1].outbox.removeFirst()
        buyer.log.events.clear()
        buyer.party.onFrame(EscrowEnvelopeV1.parseFrame(EscrowEnvelopeV1.frameText(sellerPrepare)))
        assertEquals(listOf("save"), buyer.log.events.map { it.first })
        val s = stateOf(buyer)
        assertNotNull(s.received["msig.prepare:0"]?.get(ChatRole.SELLER))
        assertEquals(1L, s.guardSeen[ChatRole.SELLER])
        // The mod's prepare: saved first, then the wallet steps (make), saved with the wallet, then sent.
        buyer.log.events.clear()
        buyer.party.onFrame(EscrowEnvelopeV1.parseFrame(EscrowEnvelopeV1.frameText(nodes[2].outbox.removeFirst())))
        assertEquals(listOf("save", "save", "save", "send"), buyer.log.events.map { it.first })
        val afterReceive = PartyState.fromWire(buyer.log.events[0].second, channel)
        assertNull("not acted on yet when the receipt was saved", afterReceive.sent["msig.make:1"])
        val afterMake = PartyState.fromWire(buyer.log.events[1].second, channel)
        assertNotNull(afterMake.sent["msig.make:1"])
        assertEquals("msig.make:1", afterMake.step)
    }

    @Test
    fun aFailedSaveStopsThePartyAndNothingIsSent() = runBlocking {
        val nodes = ChatRole.entries.map { Node(it) }
        nodes.forEach { it.party.start() }
        val buyer = nodes[0]
        buyer.party.onFrame(EscrowEnvelopeV1.parseFrame(EscrowEnvelopeV1.frameText(nodes[1].outbox.removeFirst())))
        buyer.outbox.clear()
        val before = buyer.log.stored
        buyer.log.failSaves = true
        buyer.party.onFrame(EscrowEnvelopeV1.parseFrame(EscrowEnvelopeV1.frameText(nodes[2].outbox.removeFirst())))
        assertTrue(buyer.outbox.isEmpty())
        assertTrue(buyer.closed)
        assertEquals("error", buyer.refused)
        assertNotNull(buyer.party.failure)
        assertEquals(before, buyer.log.stored)
        // Dead: a tick sends nothing.
        buyer.log.failSaves = false
        buyer.party.tick()
        assertTrue(buyer.outbox.isEmpty())
    }

    @Test
    fun theJniEngineStopsThePartyBeforeAnythingIsSentOrSaved() = runBlocking {
        val n = Node(ChatRole.BUYER, NativeMoneroWalletEngine())
        n.party.start()
        assertTrue(n.outbox.isEmpty())
        assertNull(n.log.stored)
        assertEquals(EscrowEngineException.UNSUPPORTED, n.refused)
        assertTrue(n.closed)
    }

    @Test
    fun anEngineWithoutASessionRefusesByDefault() = runBlocking {
        val bare = object : EscrowWalletEngine by StagingEscrowWalletEngine() {
            override suspend fun createMultisigSession(): MultisigSession = super<EscrowWalletEngine>.createMultisigSession()
        }
        val code = try {
            bare.createMultisigSession(); "ok"
        } catch (e: EscrowEngineException) {
            e.code
        }
        assertEquals(EscrowEngineException.UNSUPPORTED, code)
    }

    @Test
    fun setupThatNeverConvergesStopsAfterTheLastKexRound() = runBlocking {
        // Wallets that always ask for another kex round: every party stops (bad-state) past round 12.
        val real = listOf(Node(ChatRole.BUYER, NeverReady("b")), Node(ChatRole.SELLER, NeverReady("s")), Node(ChatRole.MOD, NeverReady("m")))
        real.forEach { it.party.start() }
        pump(real)
        real.forEach {
            assertEquals(PartyError.BAD_STATE, it.refused)
            assertTrue(it.closed)
            assertEquals("msig.kex:12", stateOf(it).step)
        }
    }

    private class NeverReady(val label: String) : EscrowWalletEngine by StagingEscrowWalletEngine() {
        override suspend fun createMultisigSession(): MultisigSession {
            val inner = StagingEscrowWalletEngine(multisigSeed = { MessageDigest.getInstance("SHA-256").digest(label.toByteArray()) }).createMultisigSession()
            return object : MultisigSession by inner {
                override suspend fun exchange(peers: List<String>) = KexResult("again", ready = false)
            }
        }
    }

    @Test
    fun aSlowDaemonIsRetriedOnTheNextTickNeverFatal() = runBlocking {
        val nodes = ChatRole.entries.map { role ->
            val slowOnce = role == ChatRole.BUYER
            Node(role, if (slowOnce) SlowOnce("buyer") else StagingEscrowWalletEngine(multisigSeed = { sha("wallet/${role.wire}") }))
        }
        nodes.forEach { it.party.start() }
        pump(nodes)
        val buyer = nodes[0]
        assertTrue(buyer.ignored.contains("daemon-unavailable"))
        assertNull(buyer.party.failure)
        buyer.party.tick()
        pump(nodes)
        nodes.forEach { assertNotNull("${it.role} ready", it.ready) }
    }

    private class SlowOnce(val label: String) : EscrowWalletEngine by StagingEscrowWalletEngine() {
        var slow = 1
        override suspend fun createMultisigSession(): MultisigSession {
            val inner = StagingEscrowWalletEngine(multisigSeed = { MessageDigest.getInstance("SHA-256").digest("wallet/$label".toByteArray()) }).createMultisigSession()
            return object : MultisigSession by inner {
                override suspend fun exchange(peers: List<String>): KexResult {
                    if (slow > 0) {
                        slow--
                        throw EscrowEngineException(EscrowEngineException.DAEMON_UNAVAILABLE)
                    }
                    return inner.exchange(peers)
                }
            }
        }
    }

    /** An in-memory relay: every frame to the two other roles; ending it fails the parties' next read. */
    private class MemTransport(val role: ChatRole, val relay: MutableMap<ChatRole, MemTransport>) : EscrowTransport {
        val inbox = Channel<JsonElement>(Channel.UNLIMITED)
        var closed = false
        override fun send(envelope: JsonObject) {
            val text = EscrowEnvelopeV1.frameText(envelope)
            for ((r, t) in relay) if (r != role) t.inbox.trySend(EscrowEnvelopeV1.parseFrame(text))
        }
        override suspend fun next(): JsonElement = inbox.receive()
        override fun onReconnect(cb: () -> Unit) {}
        override fun close() {
            closed = true
            inbox.close(IllegalStateException("closed"))
        }
    }

    @Test
    fun theRelayDriverRunsThePartiesToReadyAndAnEndedTransportStopsOne() = runBlocking {
        val relay = mutableMapOf<ChatRole, MemTransport>()
        ChatRole.entries.forEach { relay[it] = MemTransport(it, relay) }
        val readies = mutableMapOf<ChatRole, String>()
        val channels = ChatRole.entries.map { role ->
            EscrowPartyChannel.forParty(relay.getValue(role), 50) { send, close ->
                EscrowParty(
                    role, channel, ids.getValue(role.wire), participants,
                    StagingEscrowWalletEngine(multisigSeed = { sha("wallet/${role.wire}") }),
                    object : PartyStore {
                        var s: String? = null
                        override suspend fun load() = s
                        override suspend fun save(wire: String) { s = wire }
                    },
                    send, close,
                    object : PartyListener {
                        override fun onReady(address: DerivedEscrowAddress) { synchronized(readies) { readies[role] = address.address } }
                    },
                    resendMs = 50, resendMaxMs = 200,
                )
            }
        }
        channels.forEach { it.start(this) }
        withTimeout(10_000) { while (synchronized(readies) { readies.size } < 3) delay(10) }
        assertEquals(1, readies.values.toSet().size)
        // The relay ends the buyer's connection for good: its party stops and closes the transport.
        relay.getValue(ChatRole.BUYER).inbox.close(IllegalStateException("4404"))
        withTimeout(5_000) { while (channels[0].party.failure == null) delay(10) }
        assertTrue(relay.getValue(ChatRole.BUYER).closed)
        channels.forEach { it.stop() }
    }

    /** An engine whose session creation (the start step) waits on [gate], then fails with [failWith] or goes on. */
    private class GatedEngine(val gate: CompletableDeferred<Unit>, val failWith: Exception?, val entered: CompletableDeferred<Unit>) :
        EscrowWalletEngine by StagingEscrowWalletEngine() {
        override suspend fun createMultisigSession(): MultisigSession {
            entered.complete(Unit)
            gate.await()
            failWith?.let { throw it }
            return StagingEscrowWalletEngine(multisigSeed = { MessageDigest.getInstance("SHA-256").digest("wallet/gated".toByteArray()) }).createMultisigSession()
        }
    }

    private fun stopDuringAStep(failWith: Exception?): List<String> = runBlocking(Dispatchers.Default) {
        val relay = mutableMapOf<ChatRole, MemTransport>()
        val t = MemTransport(ChatRole.BUYER, relay).also { relay[ChatRole.BUYER] = it }
        val gate = CompletableDeferred<Unit>()
        val entered = CompletableDeferred<Unit>()
        val refusals = java.util.Collections.synchronizedList(mutableListOf<String>())
        val ch = EscrowPartyChannel.forParty(t, 50) { send, close ->
            EscrowParty(
                ChatRole.BUYER, channel, ids.getValue("buyer"), participants, GatedEngine(gate, failWith, entered),
                object : PartyStore {
                    override suspend fun load(): String? = null
                    override suspend fun save(wire: String) {}
                },
                send, close,
                object : PartyListener { override fun onReadyRefused(code: String) { refusals += code } },
                resendMs = 50, resendMaxMs = 200,
            )
        }
        ch.start(this)
        withTimeout(5_000) { entered.await() }
        val stopping = launch { ch.stop() }
        delay(200)
        // The start step is still running: stop() waits for it and has not failed the party yet.
        assertTrue("stop() returned during a step", stopping.isActive)
        assertEquals(emptyList<String>(), refusals.toList())
        assertNull(ch.party.failure)
        gate.complete(Unit)
        withTimeout(5_000) { stopping.join() }
        delay(100)
        assertTrue(t.closed)
        refusals.toList()
    }

    @Test
    fun stopWaitsForAStepThatFailsAndReadyIsRefusedOnceWithItsError() {
        assertEquals(listOf("daemon-unavailable"), stopDuringAStep(EscrowEngineException(EscrowEngineException.DAEMON_UNAVAILABLE)))
    }

    @Test
    fun stopWaitsForAStepThatSucceedsThenFailsTheParty() {
        assertEquals(listOf(PartyError.STOPPED), stopDuringAStep(null))
    }

    @Test
    fun aStopWhoseCallerIsCancelledMidStepStillFailsThePartyWithStopped() = runBlocking(Dispatchers.Default) {
        val relay = mutableMapOf<ChatRole, MemTransport>()
        val t = MemTransport(ChatRole.BUYER, relay).also { relay[ChatRole.BUYER] = it }
        val gate = CompletableDeferred<Unit>()
        val entered = CompletableDeferred<Unit>()
        val refusals = java.util.Collections.synchronizedList(mutableListOf<String>())
        val ch = EscrowPartyChannel.forParty(t, 50) { send, close ->
            EscrowParty(
                ChatRole.BUYER, channel, ids.getValue("buyer"), participants, GatedEngine(gate, null, entered),
                object : PartyStore {
                    override suspend fun load(): String? = null
                    override suspend fun save(wire: String) {}
                },
                send, close,
                object : PartyListener { override fun onReadyRefused(code: String) { refusals += code } },
                resendMs = 50, resendMaxMs = 200,
            )
        }
        ch.start(this)
        withTimeout(5_000) { entered.await() }
        val stopping = launch { ch.stop() }
        delay(200)
        assertTrue("stop() returned during a step", stopping.isActive)
        // The caller goes away (a room closed mid-setup) while stop() waits for the running step.
        stopping.cancel()
        gate.complete(Unit)
        withTimeout(5_000) { while (ch.party.failure == null) delay(10) }
        withTimeout(5_000) { stopping.join() }
        delay(100)
        assertEquals(PartyError.STOPPED, (ch.party.failure as? PartyError)?.code)
        assertEquals(listOf(PartyError.STOPPED), refusals.toList())
    }

    /** Records the session calls a settlement makes; [hold], when set, holds the next sync() (a step in progress). */
    private class Recorder {
        val calls: MutableList<String> = java.util.Collections.synchronizedList(mutableListOf())
        @Volatile var hold: CompletableDeferred<Unit>? = null
        val entered = CompletableDeferred<Unit>()
        @Volatile var hangClose = false
    }

    private class RecordingSession(val inner: MultisigSession, val rec: Recorder) : MultisigSession by inner {
        override suspend fun sync(): EscrowBalance {
            rec.calls += "sync"
            rec.hold?.let { h ->
                rec.hold = null
                rec.entered.complete(Unit)
                h.await()
            }
            return inner.sync()
        }
        override suspend fun exportState(): String = inner.exportState().also { rec.calls += "exportState" }
        override suspend fun buildRelease(payouts: List<Payout>): BuiltRelease = inner.buildRelease(payouts).also { rec.calls += "buildRelease" }
        override suspend fun checkRelease(txSet: String, expected: List<Payout>, maxFee: BigInteger?): BigInteger = inner.checkRelease(txSet, expected, maxFee).also { rec.calls += "checkRelease" }
        override suspend fun signRelease(txSet: String, expected: List<Payout>, maxFee: BigInteger?): SignedRelease = inner.signRelease(txSet, expected, maxFee).also { rec.calls += "signRelease" }
        override suspend fun submit(signedHex: String): String = inner.submit(signedHex).also { rec.calls += "submit" }
        override suspend fun close() {
            if (rec.hangClose) awaitCancellation()
            inner.close()
        }
    }

    private class RecordingEngine(val inner: StagingEscrowWalletEngine, val rec: Recorder) : EscrowWalletEngine by inner {
        override suspend fun createMultisigSession(): MultisigSession = RecordingSession(inner.createMultisigSession(), rec)
    }

    @Test
    fun aSettleQueuedBehindARunningStepNeverRunsOnceStopWasCalled() = runBlocking(Dispatchers.Default) {
        val relay = mutableMapOf<ChatRole, MemTransport>()
        ChatRole.entries.forEach { relay[it] = MemTransport(it, relay) }
        val rec = Recorder()
        val saves = java.util.Collections.synchronizedList(mutableListOf<String>())
        val readies = java.util.Collections.synchronizedSet(mutableSetOf<ChatRole>())
        val channels = ChatRole.entries.associateWith { role ->
            EscrowPartyChannel.forParty(relay.getValue(role), 50) { send, close ->
                val staging = StagingEscrowWalletEngine(multisigSeed = { sha("wallet/${role.wire}") })
                EscrowParty(
                    role, channel, ids.getValue(role.wire), participants,
                    if (role == ChatRole.BUYER) RecordingEngine(staging, rec) else staging,
                    object : PartyStore {
                        var s: String? = null
                        override suspend fun load() = s
                        override suspend fun save(wire: String) {
                            s = wire
                            if (role == ChatRole.BUYER) saves += wire
                        }
                    },
                    send, close,
                    object : PartyListener {
                        override fun onReady(address: DerivedEscrowAddress) { readies += role }
                    },
                    resendMs = 50, resendMaxMs = 200,
                )
            }
        }
        channels.values.forEach { it.start(this) }
        withTimeout(10_000) { while (readies.size < 3) delay(10) }
        val buyer = channels.getValue(ChatRole.BUYER)
        // A step in progress (funds(), held inside its daemon read), a settle() queued behind it, then stop().
        rec.hold = CompletableDeferred()
        val held = rec.hold!!
        val funds = async { buyer.funds() }
        withTimeout(5_000) { rec.entered.await() }
        val settle = async { buyer.settle(Outcome(listOf(Payout("4" + "B".repeat(94), BigInteger.ONE, true)), ChatRole.SELLER, ChatRole.BUYER)) }
        delay(100)
        val stopping = launch { buyer.stop() }
        delay(100)
        val savedBefore = saves.size
        rec.calls.clear()
        held.complete(Unit)
        funds.await() // the step that was running finishes
        withTimeout(5_000) { stopping.join() }
        val result = withTimeout(5_000) { settle.await() }
        val refused = runCatching { withTimeout(5_000) { result.await() } }.exceptionOrNull()
        assertEquals(PartyError.STOPPED, (refused as? PartyError)?.code)
        // Nothing of the release ran: no wallet call past the held read, no state with a release saved.
        assertEquals(emptyList<String>(), rec.calls.filter { it != "sync" })
        assertTrue(saves.drop(savedBefore).none { it.contains("\"release\":{") })
        assertEquals(PartyError.STOPPED, (runCatching { buyer.funds() }.exceptionOrNull() as? PartyError)?.code)
        channels.values.forEach { it.stop() }
    }

    @Test
    fun settleBeforeStartIsRefusedAndThePartyLivesOn() = runBlocking {
        val party = EscrowParty(
            ChatRole.BUYER, channel, ids.getValue("buyer"), participants, StagingEscrowWalletEngine(),
            object : PartyStore {
                override suspend fun load(): String? = null
                override suspend fun save(wire: String) {}
            },
            {}, {}, object : PartyListener {}, resendMs = 50, resendMaxMs = 200,
        )
        val refused = runCatching { withTimeout(5_000) { party.settle(Outcome(listOf(Payout("4" + "B".repeat(94), BigInteger.ONE)), ChatRole.SELLER, ChatRole.BUYER)).await() } }.exceptionOrNull()
        assertEquals(PartyError.BAD_STATE, (refused as? PartyError)?.code)
        assertNull(party.failure)
    }

    @Test
    fun onceAStopIsRequestedNoSettleOrReadRunsEvenBeforeStopItself() = runBlocking {
        var saves = 0
        var sends = 0
        var now = 0L
        val party = EscrowParty(
            ChatRole.BUYER, channel, ids.getValue("buyer"), participants, StagingEscrowWalletEngine(multisigSeed = { sha("wallet/buyer") }),
            object : PartyStore {
                override suspend fun load(): String? = null
                override suspend fun save(wire: String) { saves++ }
            },
            { sends++ }, {}, object : PartyListener {}, 50, 200, { now }, { n -> ByteArray(n) },
        )
        party.start()
        party.requestStop()
        val (savedBefore, sentBefore) = saves to sends
        now += 10_000
        party.tick() // a due resend: no step runs any more
        assertEquals(savedBefore to sentBefore, saves to sends)
        val refused = runCatching { withTimeout(5_000) { party.settle(Outcome(listOf(Payout("4" + "B".repeat(94), BigInteger.ONE)), ChatRole.SELLER, ChatRole.BUYER)).await() } }.exceptionOrNull()
        assertEquals(PartyError.STOPPED, (refused as? PartyError)?.code)
        assertEquals(PartyError.STOPPED, (runCatching { party.funds() }.exceptionOrNull() as? PartyError)?.code)
        assertNull(party.failure) // stop() itself (the party's failure) has not run yet
    }

    @Test
    fun stopIsBoundedWhenTheSessionsCloseNeverReturns() = runBlocking(Dispatchers.Default) {
        val rec = Recorder().also { it.hangClose = true }
        val party = EscrowParty(
            ChatRole.BUYER, channel, ids.getValue("buyer"), participants,
            RecordingEngine(StagingEscrowWalletEngine(multisigSeed = { sha("wallet/buyer") }), rec),
            object : PartyStore {
                override suspend fun load(): String? = null
                override suspend fun save(wire: String) {}
            },
            {}, {}, object : PartyListener {}, 50, 200, { System.currentTimeMillis() }, { n -> ByteArray(n) }, daemonTimeoutMs = 200,
        )
        party.start()
        assertNull(party.failure)
        withTimeout(5_000) { party.stop() }
        assertEquals(PartyError.STOPPED, (party.failure as? PartyError)?.code)
    }
}
