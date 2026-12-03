package com.x2f.demo

import com.x2f.demo.core.crypto.ChatIdentity
import com.x2f.demo.core.crypto.ChatParticipants
import com.x2f.demo.core.crypto.ChatProtocolException
import com.x2f.demo.core.crypto.ChatProtocolV2
import com.x2f.demo.core.crypto.ChatRole
import com.x2f.demo.core.crypto.EscrowEnvelopeV1
import com.x2f.demo.core.crypto.PayloadCodec
import com.x2f.demo.core.crypto.PayloadValue
import com.x2f.demo.core.escrow.ConfirmedDealRecord
import com.x2f.demo.core.escrow.EscrowTransport
import com.x2f.demo.core.escrow.LocalEscrowException
import com.x2f.demo.core.escrow.SignalsVault
import com.x2f.demo.core.escrow.PaidPayload
import com.x2f.demo.core.escrow.SignalDeal
import com.x2f.demo.core.escrow.SignalType
import com.x2f.demo.core.escrow.SignalsChannel
import com.x2f.demo.core.escrow.SignalsListener
import com.x2f.demo.core.escrow.SignalsSession
import com.x2f.demo.core.escrow.SignalsState
import com.x2f.demo.core.escrow.SignalsStateStore
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test
import java.math.BigInteger
import java.util.Collections

/**
 * The signals session and channel beyond the web's traces (EscrowSignalsGoldenVectorsTest): the paths
 * where Android is stricter than the web (a failed save accepts nothing), the loop (resend timer,
 * reconnect, user signals, stop), two Android sides plus a moderator exchanging terms end to end, and the
 * Keystore-only state store.
 */
class EscrowSignalsTest {
    private fun id(label: String) = ChatIdentity.fromSeed(EscrowSignalsGoldenVectorsTest.seed("unit/$label"))
    private val buyer = id("buyer")
    private val seller = id("seller")
    private val mod = id("mod")
    private val participants = ChatParticipants(buyer.publicKeys, seller.publicKeys, mod.publicKeys)
    private val channel = ChatProtocolV2.channelFor("ABCD-EFGH-JKMN-PQRS", "signals")
    private val deal = SignalDeal("seller", BigInteger("250000000000"), "USD", BigInteger("15234"), BigInteger("4000"))
    private val addr = mapOf(ChatRole.BUYER to "4BuyerPayout", ChatRole.SELLER to "4SellerRefund")

    private fun sealFrom(from: ChatRole, seq: Long, type: String, payload: PayloadValue, to: List<ChatRole> = ChatRole.entries, trade: String = channel): JsonObject {
        val me = when (from) {
            ChatRole.BUYER -> buyer
            ChatRole.SELLER -> seller
            ChatRole.MOD -> mod
        }
        return EscrowEnvelopeV1.seal(trade, from, seq, type, payload, to, me, participants)
    }

    private fun terms(from: ChatRole, address: String = addr.getValue(from), d: SignalDeal = deal) =
        PayloadValue.obj((if (from == ChatRole.BUYER) "payoutAddress" else "refundAddress") to PayloadValue.Str(address), "deal" to d.toPayload())

    private class Recorder : SignalsListener {
        val events: MutableList<String> = Collections.synchronizedList(mutableListOf())
        override fun absorb(type: SignalType, from: ChatRole, payload: PayloadValue.Obj) {
            events += "absorb ${type.wire}"
        }

        override fun onSignal(type: SignalType, from: ChatRole, payload: PayloadValue.Obj) {
            events += "signal ${type.wire} ${from.wire}"
        }

        override fun onIgnored(reason: String) {
            events += "ignored $reason"
        }
    }

    private fun session(
        role: ChatRole,
        save: suspend (SignalsState) -> Unit,
        sent: MutableList<JsonObject>,
        rec: Recorder = Recorder(),
        initial: SignalsState = SignalsState.new(channel),
        clock: () -> Long = { 0L },
        answerMs: Long = 5000,
    ): SignalsSession {
        val me = if (role == ChatRole.BUYER) buyer else seller
        val peer = if (role == ChatRole.BUYER) ChatRole.SELLER else ChatRole.BUYER
        return SignalsSession(channel, role, me, participants, initial, addr.getValue(role), deal, addr.getValue(peer), save, { sent += it }, rec, answerMs, clock)
    }

    @Test
    fun aFailedSaveAcceptsNothingAndTheSameFrameIsAcceptedOnceItSaves() = runBlocking {
        var failing = true
        val saved = mutableListOf<SignalsState>()
        val sent = mutableListOf<JsonObject>()
        val rec = Recorder()
        val s = session(ChatRole.BUYER, { st -> if (failing) error("disk full") else saved += st }, sent, rec)
        val frame = sealFrom(ChatRole.SELLER, 1, "trade.terms", terms(ChatRole.SELLER))
        try {
            s.onFrame(frame)
            fail("a failed save must surface")
        } catch (_: IllegalStateException) {
        }
        // Nothing accepted: the guard did not see seq 1, the terms were not adopted, nothing was signalled or sent.
        assertEquals(emptyMap<ChatRole, Long>(), s.state.seen)
        assertNull(s.state.theirAddress)
        assertTrue(sent.isEmpty())
        assertFalse(rec.events.any { it.startsWith("signal") })
        // The relay delivers it again (the peer resends the same seq after a reconnect): accepted now.
        failing = false
        s.onFrame(frame)
        assertEquals("4SellerRefund", s.state.theirAddress)
        assertEquals(mapOf(ChatRole.SELLER to 1L), s.state.seen)
        assertTrue(rec.events.contains("signal trade.terms seller"))
        assertEquals(1, sent.size) // the answer
        assertEquals(1L, saved.last().seq)
        // A failed send keeps the seq where it was: the next send uses the next free one.
        failing = true
        runCatching { s.sendUser(SignalType.PAID, PaidPayload(BigInteger.ONE, BigInteger.TWO)) }
        assertEquals(1L, s.state.seq)
        assertEquals(1, sent.size)
    }

    @Test
    fun onlyTheAttestedTermsAreAdoptedAndNeverReplaced() = runBlocking {
        val sent = mutableListOf<JsonObject>()
        val rec = Recorder()
        val s = session(ChatRole.SELLER, {}, sent, rec)
        s.onFrame(sealFrom(ChatRole.BUYER, 1, "trade.terms", terms(ChatRole.BUYER, address = "4Attacker")))
        s.onFrame(sealFrom(ChatRole.BUYER, 2, "trade.terms", terms(ChatRole.BUYER, d = deal.copy(maxFiatCents = BigInteger("4001")))))
        s.onFrame(sealFrom(ChatRole.BUYER, 3, "trade.terms", PayloadValue.obj("refundAddress" to PayloadValue.Str("4BuyerPayout"), "deal" to deal.toPayload())))
        s.onFrame(sealFrom(ChatRole.MOD, 1, "trade.terms", terms(ChatRole.SELLER)))
        assertNull(s.state.theirAddress)
        assertEquals(listOf("ignored terms-mismatch", "ignored terms-mismatch", "ignored malformed", "ignored malformed"), rec.events)
        s.onFrame(sealFrom(ChatRole.BUYER, 4, "trade.terms", terms(ChatRole.BUYER)))
        s.onFrame(sealFrom(ChatRole.BUYER, 5, "trade.terms", terms(ChatRole.BUYER, address = "4Attacker")))
        assertEquals("4BuyerPayout", s.state.theirAddress)
        assertEquals(deal, s.state.theirDeal)
        assertEquals(mapOf(ChatRole.BUYER to 5L, ChatRole.MOD to 1L), s.state.seen)
    }

    @Test
    fun aCopyIsAnsweredOnlyAfterTwoCopiesAndAnswerMs() = runBlocking {
        var now = 0L
        val sent = mutableListOf<JsonObject>()
        val s = session(ChatRole.BUYER, {}, sent, clock = { now }, answerMs = 5000)
        s.sendTerms()
        s.onFrame(sealFrom(ChatRole.SELLER, 1, "trade.terms", terms(ChatRole.SELLER)))
        assertEquals(2, sent.size) // the first adoption is answered at once
        s.onFrame(sealFrom(ChatRole.SELLER, 2, "trade.terms", terms(ChatRole.SELLER)))
        s.onFrame(sealFrom(ChatRole.SELLER, 3, "trade.terms", terms(ChatRole.SELLER)))
        assertEquals(2, sent.size) // two copies, but within answerMs of our last send
        now = 5000
        s.onFrame(sealFrom(ChatRole.SELLER, 4, "trade.terms", terms(ChatRole.SELLER)))
        assertEquals(3, sent.size)
        s.onFrame(sealFrom(ChatRole.SELLER, 5, "trade.terms", terms(ChatRole.SELLER)))
        assertEquals(3, sent.size) // the count starts again after our answer
    }

    @Test
    fun userSignalsFollowTheSendersTable() = runBlocking {
        val sent = mutableListOf<JsonObject>()
        val b = session(ChatRole.BUYER, {}, sent)
        val sl = session(ChatRole.SELLER, {}, sent)
        fun code(block: suspend () -> Unit): String = runBlocking {
            try {
                block()
                "ok"
            } catch (e: ChatProtocolException) {
                e.code
            }
        }
        assertEquals("ok", code { b.sendUser(SignalType.PAID, PaidPayload(BigInteger.TEN, BigInteger.ONE)) })
        assertEquals("type-error", code { b.sendUser(SignalType.PAID) })
        assertEquals("type-error", code { b.sendUser(SignalType.PAID, PaidPayload(BigInteger.ZERO, BigInteger.ONE)) })
        assertEquals("ok", code { b.sendUser(SignalType.CANCEL) })
        assertEquals("type-error", code { b.sendUser(SignalType.EXTEND) })
        assertEquals("type-error", code { b.sendUser(SignalType.TERMS) })
        assertEquals("type-error", code { b.sendUser(SignalType.ACK) })
        assertEquals("ok", code { sl.sendUser(SignalType.EXTEND) })
        assertEquals("ok", code { sl.sendUser(SignalType.REFUND_REQUEST, PaidPayload(BigInteger.TEN, BigInteger.ONE)) })
        assertEquals("type-error", code { sl.sendUser(SignalType.PAID, PaidPayload(BigInteger.TEN, BigInteger.ONE)) })
        assertEquals("type-error", code { sl.sendUser(SignalType.CANCEL) })
        assertEquals(4, sent.size)
        assertEquals(listOf(1L, 2L, 1L, 2L), sent.map { it.getValue("seq").toString().toLong() })
    }

    @Test
    fun theSessionRefusesAMixedUpSetup() {
        val sent = mutableListOf<JsonObject>()
        fun refused(block: () -> Unit) = assertTrue(runCatching(block).exceptionOrNull() is IllegalArgumentException)
        refused { SignalsSession(channel, ChatRole.MOD, mod, participants, SignalsState.new(channel), "x", deal, "y", {}, { sent += it }) }
        refused { SignalsSession(channel, ChatRole.BUYER, seller, participants, SignalsState.new(channel), "x", deal, "y", {}, { sent += it }) }
        refused { SignalsSession(channel, ChatRole.BUYER, buyer, participants, SignalsState.new("OTHER-CHANNEL"), "x", deal, "y", {}, { sent += it }) }
        refused { SignalsSession(channel, ChatRole.BUYER, buyer, participants, SignalsState.new(channel), "", deal, "y", {}, { sent += it }) }
        refused { SignalsSession(channel, ChatRole.BUYER, buyer, participants, SignalsState.new(channel), "x".repeat(257), deal, "y", {}, { sent += it }) }
        refused { SignalsSession(channel, ChatRole.BUYER, buyer, participants, SignalsState.new(channel), "x", deal.copy(currency = "usd"), "y", {}, { sent += it }) }
        refused { SignalsSession(channel, ChatRole.BUYER, buyer, participants, SignalsState.new(channel), "x", deal, "", {}, { sent += it }) }
        assertEquals(deal, SignalDeal.of(ConfirmedDealRecord("seller", "250000000000", "USD", "15234", "4000")))
        assertNull(SignalDeal.of(ConfirmedDealRecord("seller", "0", "USD", "15234", "4000")))
        assertNull(SignalDeal.of(ConfirmedDealRecord("mod", "1", "USD", "15234", "4000")))
        assertNull(SignalDeal.of(ConfirmedDealRecord("seller", "1.5", "USD", "15234", "4000")))
    }

    /** An in-memory relay: every envelope goes to the other two roles, in order. */
    private class Hub {
        val inboxes = ChatRole.entries.associateWith { Channel<JsonElement>(Channel.UNLIMITED) }
        val reconnects = mutableMapOf<ChatRole, () -> Unit>()
        val sent: MutableList<Pair<ChatRole, JsonObject>> = Collections.synchronizedList(mutableListOf())

        fun transport(role: ChatRole) = object : EscrowTransport {
            override fun send(envelope: JsonObject) {
                sent += role to envelope
                for (r in ChatRole.entries) if (r != role) inboxes.getValue(r).trySend(envelope)
            }

            override suspend fun next(): JsonElement = inboxes.getValue(role).receive()
            override fun onReconnect(cb: () -> Unit) {
                reconnects[role] = cb
            }

            override fun close() {
                inboxes.getValue(role).close()
            }
        }
    }

    private suspend fun until(what: String, cond: () -> Boolean) {
        try {
            withTimeout(5000) { while (!cond()) delay(5) }
        } catch (e: Exception) {
            throw AssertionError("timed out waiting for $what", e)
        }
    }

    @Test
    fun twoAndroidSidesExchangeTermsAndStopResendingOnceAcked() = runBlocking {
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
        try {
            val hub = Hub()
            val states = Collections.synchronizedMap(mutableMapOf<ChatRole, SignalsState>())
            val recs = mapOf(ChatRole.BUYER to Recorder(), ChatRole.SELLER to Recorder())
            val channels = listOf(ChatRole.BUYER, ChatRole.SELLER).associateWith { role ->
                val me = if (role == ChatRole.BUYER) buyer else seller
                val peer = if (role == ChatRole.BUYER) ChatRole.SELLER else ChatRole.BUYER
                val s = SignalsSession(channel, role, me, participants, SignalsState.new(channel), addr.getValue(role), deal, addr.getValue(peer), { states[role] = it }, { hub.transport(role).send(it) }, recs.getValue(role))
                SignalsChannel(s, hub.transport(role), recs.getValue(role), resendMs = 30).also { it.start(scope) }
            }
            until("both adopted") { states[ChatRole.BUYER]?.theirAddress == "4SellerRefund" && states[ChatRole.SELLER]?.theirAddress == "4BuyerPayout" }
            // The moderator acks each side's terms, sealed to that side alone.
            for ((i, role) in listOf(ChatRole.BUYER, ChatRole.SELLER).withIndex()) {
                hub.inboxes.getValue(role).trySend(sealFrom(ChatRole.MOD, i + 1L, "trade.ack", PayloadValue.obj("of" to PayloadValue.Str("trade.terms")), to = listOf(role)))
            }
            until("both acked") { states[ChatRole.BUYER]?.termsAcked == true && states[ChatRole.SELLER]?.termsAcked == true }
            delay(100)
            val n = hub.sent.size
            delay(200)
            assertEquals("no resends once done", n, hub.sent.size)
            // A reconnect when done sends nothing either; a user signal goes out and the peer sees it.
            hub.reconnects.getValue(ChatRole.BUYER)()
            channels.getValue(ChatRole.BUYER).send(SignalType.PAID, PaidPayload(BigInteger("250000000000"), BigInteger("3809")))
            until("seller saw paid") { recs.getValue(ChatRole.SELLER).events.contains("signal trade.paid buyer") }
            assertEquals(n + 1, hub.sent.size)
            channels.values.forEach { it.stop() }
            try {
                channels.getValue(ChatRole.SELLER).send(SignalType.EXTEND)
                fail("a stopped channel sends nothing")
            } catch (_: IllegalStateException) {
            }
        } finally {
            scope.cancel()
        }
    }

    @Test
    fun theChannelResendsUntilDoneAndReportsAFailedStepAsError() = runBlocking {
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
        try {
            val hub = Hub()
            val rec = Recorder()
            var fail = false
            val s = SignalsSession(channel, ChatRole.BUYER, buyer, participants, SignalsState.new(channel), "4BuyerPayout", deal, "4SellerRefund", { if (fail) error("save failed") }, { hub.transport(ChatRole.BUYER).send(it) }, rec)
            val ch = SignalsChannel(s, hub.transport(ChatRole.BUYER), rec, resendMs = 20)
            ch.start(scope)
            until("resends") { hub.sent.size >= 3 }
            fail = true
            until("error reported") { rec.events.contains("ignored error") }
            fail = false
            val before = hub.sent.size
            until("resends again") { hub.sent.size > before }
            ch.stop()
        } finally {
            scope.cancel()
        }
    }

    /**
     * Shaped like [com.x2f.demo.core.security.KeystoreVault] behind asSignalsVault(): entries are stored
     * sealed (here XOR-ed with a key and tagged), `read` is getSecretOrThrow (null for an absent entry AND
     * for one that can never be decrypted: a bad tag, bad Base64, too short, a regenerated key), `contains`
     * is prefs.contains, and a transient Keystore failure throws.
     */
    private class SealedVault : SignalsVault {
        val prefs = mutableMapOf<String, String>()
        var keyByte = 0x5a
        var keystoreDown = false

        private fun seal(v: String): String =
            java.util.Base64.getEncoder().encodeToString(byteArrayOf(0x7f, keyByte.toByte()) + v.toByteArray().map { (it.toInt() xor keyByte).toByte() })

        override fun read(key: String): String? {
            val encoded = prefs[key] ?: return null
            if (keystoreDown) throw java.security.KeyStoreException("keystore locked")
            val raw = runCatching { java.util.Base64.getDecoder().decode(encoded) }.getOrNull() ?: return null // bad Base64: permanent
            if (raw.size <= 2 || raw[0] != 0x7f.toByte() || raw[1] != keyByte.toByte()) return null // too short, bad tag or another key: permanent
            return String(raw.copyOfRange(2, raw.size).map { (it.toInt() xor keyByte).toByte() }.toByteArray())
        }

        override fun contains(key: String): Boolean = prefs.containsKey(key)

        override fun write(key: String, value: String) {
            prefs[key] = seal(value)
        }
    }

    private fun badRecord(block: () -> Unit) =
        assertEquals(LocalEscrowException.BAD_RECORD, (runCatching(block).exceptionOrNull() as? LocalEscrowException)?.code)

    @Test
    fun theStateStoreKeepsOnlyTheCanonicalStateAndNeverResetsSilently() {
        val vault = SealedVault()
        val store = SignalsStateStore(vault)
        val key = SignalsStateStore.KEY_PREFIX + channel
        assertEquals(SignalsState.new(channel), store.load(channel)) // absent: a fresh state
        val st = SignalsState(channel, mapOf(ChatRole.SELLER to 3L, ChatRole.MOD to 1L), 4, "4SellerRefund", deal, true)
        store.save(st)
        assertEquals(st, store.load(channel))
        assertEquals(setOf(key), vault.prefs.keys)
        assertFalse(vault.prefs.getValue(key).contains("4SellerRefund"))
        assertFalse(st.toString().contains("4SellerRefund"))
        // Decryptable but not the canonical state, or another channel's: bad-record.
        vault.write(key, st.toWire().replace("\"seq\":4", "\"seq\":4.5"))
        badRecord { store.load(channel) }
        vault.write(key, SignalsState.new("ZZZZ-ZZZZ-ZZZZ-ZZZZ").toWire())
        badRecord { store.load(channel) }
        // A transient Keystore failure propagates as itself.
        store.save(st)
        vault.keystoreDown = true
        assertTrue(runCatching { store.load(channel) }.exceptionOrNull() is java.security.KeyStoreException)
        vault.keystoreDown = false
    }

    @Test
    fun anEntryThatIsPresentButUndecryptableIsABadRecordNeverAFreshState() {
        val vault = SealedVault()
        val store = SignalsStateStore(vault)
        val key = SignalsStateStore.KEY_PREFIX + channel
        val st = SignalsState(channel, mapOf(ChatRole.SELLER to 7L), 9, "4SellerRefund", deal, true)
        store.save(st)
        // The Keystore key was regenerated (e.g. after a backup restore): the entry no longer decrypts.
        vault.keyByte = 0x33
        badRecord { store.load(channel) }
        vault.keyByte = 0x5a
        assertEquals(st, store.load(channel))
        // A corrupt entry: bad Base64, a bad tag, too short.
        for (corrupt in listOf("!!not base64!!", java.util.Base64.getEncoder().encodeToString(byteArrayOf(1, 2, 3, 4)), java.util.Base64.getEncoder().encodeToString(byteArrayOf(0x7f)), "")) {
            vault.prefs[key] = corrupt
            badRecord { store.load(channel) }
        }
        // A hostile or corrupt entry nested 100k deep: bad-record, never a StackOverflowError.
        for (deep in listOf("[".repeat(100_000) + "]".repeat(100_000), "{\"guard\":".repeat(100_000) + "1" + "}".repeat(100_000))) {
            vault.write(key, deep)
            badRecord { store.load(channel) }
            assertTrue(runCatching { SignalsState.fromWire(deep) }.exceptionOrNull() is IllegalArgumentException)
        }
        // Only a truly absent entry starts fresh.
        vault.prefs.remove(key)
        assertEquals(SignalsState.new(channel), store.load(channel))
    }

    @Test
    fun storedTermsThatAreNotTheAttestedOnesAreDroppedAtStart() = runBlocking {
        val saved = mutableListOf<SignalsState>()
        val sent = mutableListOf<JsonObject>()
        val acked = SignalsState(channel, mapOf(ChatRole.SELLER to 2L), 3, "4Attacker", deal, true)
        val s = session(ChatRole.BUYER, { saved += it }, sent, initial = acked)
        assertNull(s.state.theirAddress)
        assertNull(s.state.theirDeal)
        assertEquals(mapOf(ChatRole.SELLER to 2L), s.state.seen)
        assertFalse(s.termsDone)
        s.sendTerms()
        assertNull(saved.single().theirAddress)
        val otherDeal = session(ChatRole.BUYER, {}, sent, initial = acked.copy(theirAddress = "4SellerRefund", theirDeal = deal.copy(centsPerXmr = BigInteger.ONE)))
        assertNull(otherDeal.state.theirAddress)
        val good = acked.copy(theirAddress = "4SellerRefund")
        assertEquals(good, session(ChatRole.BUYER, {}, sent, initial = good).state)
    }

    @Test
    fun aFatalCloseIsSurfacedAndStopsTheResends() = runBlocking {
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
        try {
            val sent = Collections.synchronizedList(mutableListOf<JsonObject>())
            val gate = Channel<JsonElement>(Channel.UNLIMITED)
            val transport = object : EscrowTransport {
                override fun send(envelope: JsonObject) {
                    sent += envelope
                }

                override suspend fun next(): JsonElement = gate.receive()
                override fun onReconnect(cb: () -> Unit) {}
                override fun close() {}
            }
            val closed = Collections.synchronizedList(mutableListOf<Exception>())
            val rec = object : SignalsListener {
                override fun onClosed(cause: Exception) {
                    closed += cause
                }
            }
            val s = SignalsSession(channel, ChatRole.BUYER, buyer, participants, SignalsState.new(channel), "4BuyerPayout", deal, "4SellerRefund", {}, { transport.send(it) }, rec)
            val ch = SignalsChannel(s, transport, rec, resendMs = 20)
            ch.start(scope)
            until("resending") { sent.size >= 2 }
            gate.close(com.x2f.demo.core.network.RelayClosedException(4404))
            until("closed surfaced") { closed.isNotEmpty() }
            assertEquals(4404, (closed.single() as com.x2f.demo.core.network.RelayClosedException).closeCode)
            assertEquals(closed.single(), ch.closedBy)
            delay(50)
            val n = sent.size
            delay(150)
            assertEquals("no resends after a fatal close", n, sent.size)
            assertTrue(runCatching { ch.send(SignalType.CANCEL) }.exceptionOrNull() is IllegalStateException)
            ch.stop()
            assertEquals(1, closed.size)
        } finally {
            scope.cancel()
        }
    }

    @OptIn(kotlinx.serialization.ExperimentalSerializationApi::class)
    @Test
    fun numbersOutsideJsonSyntaxAreRefusedAsTheWebsJsonParseRefusesThem() {
        val frame = EscrowEnvelopeV1.frameText(sealFrom(ChatRole.SELLER, 5, "trade.extend", PayloadValue.EMPTY))
        fun open(text: String) = runCatching {
            EscrowEnvelopeV1.open(kotlinx.serialization.json.Json.parseToJsonElement(text), buyer, ChatRole.BUYER, participants, channel, com.x2f.demo.core.crypto.ChatReplayGuard(channel))
        }
        assertTrue(open(frame).isSuccess)
        assertTrue(open(frame.replace("\"seq\":5,", "\"seq\":5.0,")).isSuccess) // JSON syntax: the web reads 5
        for (seq in listOf("5d", "5D", "5.0D", "5f", "0x5p0", "0x5", "+5", "05", "5.", ".5e1", "Infinity", "NaN")) {
            val text = frame.replace("\"seq\":5,", "\"seq\":$seq,")
            // Kotlin's parser keeps such a token as a number literal (so the check is what refuses it) ...
            val parsed = runCatching { kotlinx.serialization.json.Json.parseToJsonElement(text) }
            if (parsed.isSuccess) assertEquals(seq, "bad-signature", (open(text).exceptionOrNull() as ChatProtocolException).code)
            assertNull(seq, ChatProtocolV2.seqOf(kotlinx.serialization.json.JsonUnquotedLiteral(seq)))
        }
        for (v in listOf("1.0D", "1d", "0x1p0", "1f", "01")) {
            val text = frame.replace("{\"v\":1,", "{\"v\":$v,")
            if (runCatching { kotlinx.serialization.json.Json.parseToJsonElement(text) }.isSuccess) {
                assertEquals(v, "bad-signature", (open(text).exceptionOrNull() as ChatProtocolException).code)
            }
            assertNull(v, ChatProtocolV2.jsonNumber(kotlinx.serialization.json.JsonUnquotedLiteral(v)))
        }
        // ... and the token really does reach the check: kotlinx accepts `5d` as a literal.
        assertTrue(runCatching { kotlinx.serialization.json.Json.parseToJsonElement(frame.replace("\"seq\":5,", "\"seq\":5d,")) }.isSuccess)
        for (ok in listOf("0", "5", "-1", "1.5", "1e3", "1E+3", "2.5e-3")) assertTrue(ok, ChatProtocolV2.jsonNumber(kotlinx.serialization.json.JsonUnquotedLiteral(ok)) != null)
        // The chat's v2 checks share it.
        assertNull(ChatProtocolV2.seqOf(kotlinx.serialization.json.JsonUnquotedLiteral("1d")))
        assertTrue(runCatching { PayloadCodec.decode(kotlinx.serialization.json.JsonUnquotedLiteral("1d")) }.isFailure)
    }
}
