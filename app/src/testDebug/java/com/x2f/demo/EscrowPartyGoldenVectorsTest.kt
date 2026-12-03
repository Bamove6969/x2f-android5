package com.x2f.demo

import com.x2f.demo.core.crypto.ChatIdentity
import com.x2f.demo.core.crypto.ChatParticipants
import com.x2f.demo.core.crypto.ChatRole
import com.x2f.demo.core.crypto.EscrowEnvelopeV1
import com.x2f.demo.core.escrow.DerivedEscrowAddress
import com.x2f.demo.core.escrow.EscrowEngineException
import com.x2f.demo.core.escrow.EscrowParty
import com.x2f.demo.core.escrow.PartyListener
import com.x2f.demo.core.escrow.PartyStore
import com.x2f.demo.core.escrow.SavedMultisigSession
import com.x2f.demo.core.escrow.StagingEscrowWalletEngine
import com.x2f.demo.core.escrow.StagingMultisigSession
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.boolean
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.long
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.BeforeClass
import org.junit.Test
import java.security.MessageDigest

/**
 * Step-for-step parity of [EscrowParty] (core/escrow/EscrowParty.kt) with the web's runParty, against
 * `party-vectors.json`: made by the REAL web code (packages/escrow/src/party.ts, @x2f/protocol seal/open,
 * Bamove6969/X2F origin/main) with tools/party-vectors/android-party-vectors.mts, three web parties talking
 * over a scripted relay, on a fake deterministic wallet that is [StagingMultisigSession]'s algorithm.
 *
 * For every trace and every role, Android replays that role's inputs (start or resume, each frame it was
 * delivered, timer ticks, reconnects, the clock) and must produce the web's outputs in order and byte for
 * byte: each saved PartyState (canonical JSON), each sealed frame (with the web's randomness stream), each
 * ignored reason, ready / ready-rejected, and the transport closing on a fatal error.
 */
class EscrowPartyGoldenVectorsTest {
    companion object {
        private lateinit var v: JsonObject
        private lateinit var ids: Map<String, ChatIdentity>
        private lateinit var participants: ChatParticipants
        private lateinit var channel: String

        @JvmStatic
        @BeforeClass
        fun load() {
            val text = EscrowPartyGoldenVectorsTest::class.java.classLoader!!.getResourceAsStream("party-vectors.json")!!
                .bufferedReader(Charsets.UTF_8).use { it.readText() }
            v = Json.parseToJsonElement(text).jsonObject
            ids = v.obj("identities").mapValues { (_, o) -> ChatIdentity.fromSeed(seed(o.jsonObject.str("seedLabel"))) }
            participants = ChatParticipants(ids.getValue("buyer").publicKeys, ids.getValue("seller").publicKeys, ids.getValue("mod").publicKeys)
            channel = v.str("channel")
        }

        private fun JsonObject.str(k: String): String = getValue(k).jsonPrimitive.content
        private fun JsonObject.obj(k: String): JsonObject = getValue(k).jsonObject

        fun String.unhex(): ByteArray = ByteArray(length / 2) { i -> substring(2 * i, 2 * i + 2).toInt(16).toByte() }

        fun seed(label: String): ByteArray =
            MessageDigest.getInstance("SHA-256").digest("x2f-android-party-vectors/v1/$label".toByteArray(Charsets.UTF_8))

        fun bytesOf(label: String, n: Int): ByteArray {
            val out = ByteArray(n)
            var i = 0
            var c = 0
            while (i < n) {
                System.arraycopy(seed("$label/$c"), 0, out, i, minOf(32, n - i))
                i += 32
                c++
            }
            return out
        }

        class Rng(private val label: String) : (Int) -> ByteArray {
            private var calls = 0
            override fun invoke(n: Int): ByteArray = bytesOf("rng/$label/${calls++}", n)
        }
    }

    private fun ev(vararg pairs: Pair<String, String>): JsonObject = JsonObject(pairs.associate { (k, x) -> k to JsonPrimitive(x) })

    /** Replays one role of one trace; returns how many steps were compared. */
    private fun replay(trace: String, roleWire: String, r: JsonObject): Int = runBlocking {
        val role = ChatRole.of(roleWire)!!
        var now = 0L
        val events = mutableListOf<JsonObject>()
        var stored: String? = null
        val store = object : PartyStore {
            override suspend fun load(): String? = stored
            override suspend fun save(wire: String) {
                stored = wire
                events += ev("kind" to "save", "state" to wire)
            }
        }
        val listener = object : PartyListener {
            override fun onIgnored(reason: String) {
                events += ev("kind" to "ignored", "reason" to reason)
            }
            override fun onReady(address: DerivedEscrowAddress) {
                events += ev("kind" to "ready", "address" to address.address)
            }
            override fun onReadyRefused(code: String) {
                events += ev("kind" to "ready-rejected", "code" to code)
            }
        }
        val walletSeed = r.str("walletSeed").unhex()
        val rng = Rng(r.str("rng"))
        var party: EscrowParty? = null
        var n = 0
        for (s in r.getValue("steps").jsonArray) {
            val step = s.jsonObject.obj("step")
            now = step.getValue("now").jsonPrimitive.long
            when (step.str("kind")) {
                "start" -> {
                    assertEquals("$trace/$roleWire: resumed", stored != null, step.getValue("resumed").jsonPrimitive.boolean)
                    party = EscrowParty(
                        role, channel, ids.getValue(roleWire), participants,
                        StagingEscrowWalletEngine(multisigSeed = { walletSeed.copyOf() }), store,
                        { e -> events += ev("kind" to "send", "frame" to EscrowEnvelopeV1.frameText(e)) },
                        { events += ev("kind" to "closed") },
                        listener, v.getValue("resendMs").jsonPrimitive.long, v.getValue("resendMaxMs").jsonPrimitive.long, { now }, rng,
                    )
                    party.start()
                }
                "frame" -> party!!.onFrame(EscrowEnvelopeV1.parseFrame(step.str("frame")))
                "tick" -> party!!.tick()
                "reconnect" -> party!!.reconnected()
                else -> error("step ${step.str("kind")}")
            }
            val want = s.jsonObject.getValue("events").jsonArray.map { it.jsonObject }
            assertEquals("$trace/$roleWire step $n (${step.str("kind")})", want, events.toList())
            events.clear()
            n++
        }
        n
    }

    @Test
    fun everyTraceEveryRoleIsTheWebs() {
        var steps = 0
        var roles = 0
        val names = mutableListOf<String>()
        for (t in v.getValue("traces").jsonArray) {
            val name = t.jsonObject.str("name")
            names += name
            for ((role, r) in t.jsonObject.obj("roles")) {
                steps += replay(name, role, r.jsonObject)
                roles++
            }
        }
        assertTrue("traces: $names", names.containsAll(listOf("honest", "lossy", "resume", "equivocation-echo", "equivocation-mine", "addr-prev", "two-versions", "address-mismatch", "ready-mismatch", "bad-multisig", "ignored", "after-ready")))
        assertTrue("roles replayed: $roles", roles >= 25)
        assertTrue("steps replayed: $steps", steps > 300)
    }

    @Test
    fun stagingSessionIsTheGeneratorsFakeEngine() = runBlocking {
        val st = v.obj("staging")
        val seeds = st.obj("seeds")
        val roles = listOf("buyer", "seller", "mod")
        val s = roles.associateWith { StagingMultisigSession(seeds.str(it).unhex()) }
        fun others(r: String, m: Map<String, String>) = roles.filter { it != r }.map { m.getValue(it) }
        val r1 = roles.associateWith { s.getValue(it).prepare() }
        assertEquals(st.obj("round1").mapValues { it.value.jsonPrimitive.content }, r1)
        val r2 = roles.associateWith { s.getValue(it).make(others(it, r1)) }
        assertEquals(st.obj("round2").mapValues { it.value.jsonPrimitive.content }, r2)
        val saved = s.getValue("buyer").save()
        assertEquals(st.obj("savedAfterMake").str("keys"), saved.keys)
        assertEquals(st.obj("savedAfterMake").str("cache"), saved.cache)
        val r3 = roles.associateWith { s.getValue(it).exchange(others(it, r2)).hex }
        assertEquals(st.obj("round3").mapValues { it.value.jsonPrimitive.content }, r3)
        for (r in roles) {
            val x = s.getValue(r).exchange(others(r, r3))
            assertEquals(st.obj("final").obj(r).str("hex"), x.hex)
            assertTrue(x.ready)
            assertEquals(st.obj("address").str(r), s.getValue(r).address())
        }
        assertEquals(st.obj("savedReady").str("cache"), s.getValue("buyer").save().cache)

        val fresh = { StagingMultisigSession(seeds.str("buyer").unhex()) }
        val cases: Map<String, suspend () -> Unit> = mapOf(
            "make-one-peer" to { fresh().make(listOf(r1.getValue("seller"))) },
            "make-not-round1" to { fresh().make(listOf(r1.getValue("seller"), r2.getValue("mod"))) },
            "make-own-key" to { fresh().make(listOf(r1.getValue("seller"), r1.getValue("buyer"))) },
            "make-same-peer-twice" to { fresh().make(listOf(r1.getValue("seller"), r1.getValue("seller"))) },
            "make-uppercase" to { fresh().make(listOf(r1.getValue("seller"), "StagingMsigR1" + r1.getValue("mod").removePrefix("StagingMsigR1").uppercase())) },
            "address-before-ready" to { fresh().address() },
            "exchange-before-make" to { fresh().exchange(listOf(r2.getValue("seller"), r2.getValue("mod"))) },
            "make-twice" to { fresh().also { it.make(listOf(r1.getValue("seller"), r1.getValue("mod"))) }.make(listOf(r1.getValue("seller"), r1.getValue("mod"))) },
            "exchange-wrong-round" to { fresh().also { it.make(listOf(r1.getValue("seller"), r1.getValue("mod"))) }.exchange(listOf(r3.getValue("seller"), r3.getValue("mod"))) },
            "exchange-unknown-signer" to { fresh().also { it.make(listOf(r1.getValue("seller"), r1.getValue("mod"))) }.exchange(listOf(r2.getValue("seller"), "StagingMsigR2" + "77".repeat(64))) },
            "exchange-own-message" to { fresh().also { it.make(listOf(r1.getValue("seller"), r1.getValue("mod"))) }.exchange(listOf(r2.getValue("seller"), r2.getValue("buyer"))) },
            "resume-bad-keys" to { StagingMultisigSession.resume(SavedMultisigSession(1, "AAAA", "")) },
            "resume-bad-cache" to { StagingMultisigSession.resume(SavedMultisigSession(1, saved.keys, b64("1||"))) },
            "resume-wrong-address" to { StagingMultisigSession.resume(SavedMultisigSession(1, saved.keys, b64("3|${signersOf(saved)}|4xyz"))) },
            "resume-address-before-ready" to { StagingMultisigSession.resume(SavedMultisigSession(1, saved.keys, b64("2|${signersOf(saved)}|4xyz"))) },
            "resume-ok" to { StagingMultisigSession.resume(saved) },
        )
        val refusals = st.getValue("refusals").jsonArray.map { it.jsonObject }
        assertEquals(cases.keys.toList(), refusals.map { it.str("case") })
        for (c in refusals) {
            val got = try {
                cases.getValue(c.str("case"))()
                "ok"
            } catch (e: EscrowEngineException) {
                e.code
            }
            assertEquals(c.str("case"), c.str("code"), got)
        }
    }

    private fun b64(s: String) = java.util.Base64.getEncoder().encodeToString(s.toByteArray())
    private fun signersOf(saved: SavedMultisigSession) = String(java.util.Base64.getDecoder().decode(saved.cache)).split('|')[1]}
