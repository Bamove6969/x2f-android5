package com.x2f.demo

import com.x2f.demo.core.crypto.ChatIdentity
import com.x2f.demo.core.crypto.ChatParticipants
import com.x2f.demo.core.crypto.ChatRole
import com.x2f.demo.core.crypto.EscrowEnvelopeV1
import com.x2f.demo.core.escrow.DerivedEscrowAddress
import com.x2f.demo.core.escrow.EscrowEngineException
import com.x2f.demo.core.escrow.EscrowParty
import com.x2f.demo.core.escrow.Funds
import com.x2f.demo.core.escrow.Outcome
import com.x2f.demo.core.escrow.PartyError
import com.x2f.demo.core.escrow.PartyListener
import com.x2f.demo.core.escrow.PartyStore
import com.x2f.demo.core.escrow.Payout
import com.x2f.demo.core.escrow.SavedMultisigSession
import com.x2f.demo.core.escrow.StagingEscrowWalletEngine
import com.x2f.demo.core.escrow.StagingLedger
import com.x2f.demo.core.escrow.StagingMultisigSession
import kotlinx.coroutines.Deferred
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.boolean
import kotlinx.serialization.json.int
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.long
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.BeforeClass
import org.junit.Test
import java.math.BigInteger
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

    private fun obj(vararg pairs: Pair<String, JsonElement>): JsonObject = JsonObject(mapOf(*pairs))

    private fun outcomeOf(o: JsonObject): Outcome = Outcome(
        to = o.getValue("to").jsonArray.map { p ->
            val x = p.jsonObject
            Payout(x.str("address"), BigInteger(x.str("amountAtomic")), x["bearsNetworkFee"]?.jsonPrimitive?.boolean == true)
        },
        builder = ChatRole.of(o.str("builder"))!!,
        cosigner = ChatRole.of(o.str("cosigner"))!!,
        after = o["after"]?.jsonPrimitive?.content,
    )

    private fun fundsJson(f: Funds): JsonObject = JsonObject(
        buildMap {
            put("balance", JsonPrimitive(f.balance.toString()))
            put("unlocked", JsonPrimitive(f.unlocked.toString()))
            put(
                "incoming",
                JsonArray(
                    f.incoming.map {
                        obj(
                            "txHash" to JsonPrimitive(it.txHash), "amountAtomic" to JsonPrimitive(it.amountAtomic.toString()),
                            "confirmations" to JsonPrimitive(it.confirmations), "unlocked" to JsonPrimitive(it.unlocked),
                            "height" to (it.height?.let { h -> JsonPrimitive(h) } ?: JsonNull),
                        )
                    },
                ),
            )
            f.chainHeight?.let { put("chainHeight", JsonPrimitive(it)) }
            f.outgoing?.let { l ->
                put(
                    "outgoing",
                    JsonArray(
                        l.map {
                            JsonObject(
                                buildMap {
                                    put("txHash", JsonPrimitive(it.txHash))
                                    put("height", it.height?.let { h -> JsonPrimitive(h) } ?: JsonNull)
                                    put("spentAtomic", JsonPrimitive(it.spentAtomic.toString()))
                                    it.feeAtomic?.let { x -> put("feeAtomic", JsonPrimitive(x.toString())) }
                                },
                            )
                        },
                    ),
                )
            }
            f.spendClaims?.let { l -> put("spendClaims", JsonArray(l.map { JsonPrimitive(it.wire) })) }
            f.ownTxs?.let { l -> put("ownTxs", JsonArray(l.map { JsonPrimitive(it) })) }
            f.spendProofs?.let { l -> put("spendProofs", JsonArray(l.map { obj("from" to JsonPrimitive(it.from.wire), "txHash" to JsonPrimitive(it.txHash), "txKey" to JsonPrimitive(it.txKey)) })) }
        },
    )

    private fun sha256Hex(text: String): String =
        MessageDigest.getInstance("SHA-256").digest(text.toByteArray(Charsets.UTF_8)).joinToString("") { "%02x".format(it) }

    private fun code(e: Throwable?): String = (e as? Exception)?.let { EscrowParty.codeOf(it) } ?: "error"

    /** Replays one role of one trace; returns how many steps were compared. */
    private fun replay(trace: String, roleWire: String, r: JsonObject): Int = runBlocking {
        val role = ChatRole.of(roleWire)!!
        var now = 0L
        val events = mutableListOf<JsonObject>()
        val results = mutableListOf<JsonObject>()
        var stored: String? = null
        val hashSaves = r["saves"]?.jsonPrimitive?.content == "sha256"
        val store = object : PartyStore {
            override suspend fun load(): String? = stored
            override suspend fun save(wire: String) {
                stored = wire
                // A long trace records each save as the SHA-256 of its text: still byte for byte.
                events += if (hashSaves) ev("kind" to "save", "sha256" to sha256Hex(wire)) else ev("kind" to "save", "state" to wire)
            }
        }
        val listener = object : PartyListener {
            override fun onIgnored(reason: String) {
                events += ev("kind" to "ignored", "reason" to reason)
            }
            override fun onReady(address: DerivedEscrowAddress) {
                results += ev("kind" to "ready", "address" to address.address)
            }
            override fun onReadyRefused(code: String) {
                results += ev("kind" to "ready-rejected", "code" to code)
            }
        }
        val walletSeed = r.str("walletSeed").unhex()
        val rng = Rng(r.str("rng"))
        val ledger = StagingLedger()
        val settles = mutableListOf<Pair<Int, Deferred<String?>>>()
        val recorded = HashSet<Int>()
        var party: EscrowParty? = null
        var n = 0
        for (s in r.getValue("steps").jsonArray) {
            val step = s.jsonObject.obj("step")
            now = step.getValue("now").jsonPrimitive.long
            step["chain"]?.let { ledger.restore(it.jsonObject) }
            suspend fun <T> call(f: suspend () -> T, ok: (T) -> JsonObject, refused: (String) -> JsonObject) {
                results += try {
                    ok(f())
                } catch (e: Exception) {
                    refused(code(e))
                }
            }
            when (step.str("kind")) {
                "start" -> {
                    assertEquals("$trace/$roleWire: resumed", stored != null, step.getValue("resumed").jsonPrimitive.boolean)
                    settles.clear() // the web's earlier settle() promises belong to the party that restarted
                    party = EscrowParty(
                        role, channel, ids.getValue(roleWire), participants,
                        StagingEscrowWalletEngine(multisigSeed = { walletSeed.copyOf() }, ledger = ledger), store,
                        { e -> events += ev("kind" to "send", "frame" to EscrowEnvelopeV1.frameText(e)) },
                        { events += ev("kind" to "closed") },
                        listener, v.getValue("resendMs").jsonPrimitive.long, v.getValue("resendMaxMs").jsonPrimitive.long, { now }, rng,
                    )
                    party.start()
                }
                "frame" -> party!!.onFrame(EscrowEnvelopeV1.parseFrame(step.str("frame")))
                "tick" -> party!!.tick()
                "reconnect" -> party!!.reconnected()
                "settle" -> settles += step.getValue("call").jsonPrimitive.int to party!!.settle(outcomeOf(step.obj("outcome")))
                "funds" -> call({ party!!.funds() }, { obj("kind" to JsonPrimitive("funds"), "funds" to fundsJson(it)) }, { ev("kind" to "funds-rejected", "code" to it) })
                "spendInfo" -> call({ party!!.spendInfo() }, { ev("kind" to "spend-info", "hex" to it) }, { ev("kind" to "spend-info-rejected", "code" to it) })
                "importSpendInfo" -> call({ party!!.importSpendInfo(step.str("info")) }, { ev("kind" to "imported") }, { ev("kind" to "import-rejected", "code" to it) })
                "landed" -> call(
                    { party!!.landed(outcomeOf(step.obj("outcome"))) },
                    { obj("kind" to JsonPrimitive("landed"), "txHash" to (it?.let { h -> JsonPrimitive(h) } ?: JsonNull)) },
                    { ev("kind" to "landed-rejected", "code" to it) },
                )
                else -> error("step ${step.str("kind")}")
            }
            // settle() results, in the order the calls were made (the web's promise reactions run in that order).
            for ((call, d) in settles) {
                if (call in recorded || !d.isCompleted) continue
                recorded += call
                @OptIn(ExperimentalCoroutinesApi::class)
                val failure = d.getCompletionExceptionOrNull()
                results += if (failure == null) {
                    @OptIn(ExperimentalCoroutinesApi::class)
                    obj("kind" to JsonPrimitive("settled"), "call" to JsonPrimitive(call), "txHash" to (d.getCompleted()?.let { JsonPrimitive(it) } ?: JsonNull))
                } else {
                    val c = code(failure)
                    // A bad-outcome refusal carries its reason, worded exactly as the web's PartyError.
                    if (c == PartyError.BAD_OUTCOME) {
                        obj("kind" to JsonPrimitive("settle-rejected"), "call" to JsonPrimitive(call), "code" to JsonPrimitive(c), "message" to JsonPrimitive(failure.message))
                    } else {
                        obj("kind" to JsonPrimitive("settle-rejected"), "call" to JsonPrimitive(call), "code" to JsonPrimitive(c))
                    }
                }
            }
            val want = s.jsonObject.getValue("events").jsonArray.map { it.jsonObject }
            assertEquals("$trace/$roleWire step $n (${step.str("kind")})", want, events.toList())
            val wantResults = s.jsonObject.getValue("results").jsonArray.map { it.jsonObject }
            assertEquals("$trace/$roleWire step $n (${step.str("kind")}) results", wantResults, results.toList())
            s.jsonObject["probe"]?.let { probe ->
                val p = party!!
                val cur = p.currentRelease()
                val got = obj(
                    "release" to (cur?.let { obj("tag" to JsonPrimitive(it.tag), "counterpart" to JsonPrimitive(it.counterpart.wire), "committed" to JsonPrimitive(it.committed)) } ?: JsonNull),
                    "committedBuilder" to (p.committedBuilder()?.let { JsonPrimitive(it.wire) } ?: JsonNull),
                )
                assertEquals("$trace/$roleWire step $n probe", probe, got)
            }
            events.clear()
            results.clear()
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
        assertTrue(
            "traces: $names",
            names.containsAll(
                listOf(
                    "honest", "lossy", "resume", "equivocation-echo", "equivocation-mine", "addr-prev", "two-versions", "address-mismatch",
                    "ready-mismatch", "bad-multisig", "ignored", "after-ready",
                    "release-agreement", "release-ruling", "release-equivocation", "release-resume", "release-superseded", "release-switch",
                    "release-unbuildable", "release-daemon-down", "release-later", "release-later-cap", "release-done-forged",
                ),
            ),
        )
        assertTrue("roles replayed: $roles", roles >= 50)
        assertTrue("steps replayed: $steps", steps > 1000)
    }

    @Test
    fun stagingSessionIsTheGeneratorsFakeEngine() = runBlocking {
        val st = v.obj("staging")
        val seeds = st.obj("seeds")
        val roles = listOf("buyer", "seller", "mod")
        val ledger = StagingLedger()
        val s = roles.associateWith { StagingMultisigSession(seeds.str(it).unhex(), ledger) }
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

        // The generator's cases, run in its order (the settlement ones change the wallets as they go).
        val got = mutableListOf<Pair<String, String>>()
        suspend fun case(name: String, f: suspend () -> Unit) {
            got += name to try {
                f()
                "ok"
            } catch (e: EscrowEngineException) {
                e.code
            } catch (_: IllegalStateException) {
                "error" // the staging daemon's plain Error
            }
        }
        val fresh = { StagingMultisigSession(seeds.str("buyer").unhex(), ledger) }
        val buyer = s.getValue("buyer")
        val seller = s.getValue("seller")
        case("make-one-peer") { fresh().make(listOf(r1.getValue("seller"))) }
        case("make-not-round1") { fresh().make(listOf(r1.getValue("seller"), r2.getValue("mod"))) }
        case("make-own-key") { fresh().make(listOf(r1.getValue("seller"), r1.getValue("buyer"))) }
        case("make-same-peer-twice") { fresh().make(listOf(r1.getValue("seller"), r1.getValue("seller"))) }
        case("make-uppercase") { fresh().make(listOf(r1.getValue("seller"), "StagingMsigR1" + r1.getValue("mod").removePrefix("StagingMsigR1").uppercase())) }
        case("address-before-ready") { fresh().address() }
        case("exchange-before-make") { fresh().exchange(listOf(r2.getValue("seller"), r2.getValue("mod"))) }
        case("make-twice") { fresh().also { it.make(listOf(r1.getValue("seller"), r1.getValue("mod"))) }.make(listOf(r1.getValue("seller"), r1.getValue("mod"))) }
        case("exchange-wrong-round") { fresh().also { it.make(listOf(r1.getValue("seller"), r1.getValue("mod"))) }.exchange(listOf(r3.getValue("seller"), r3.getValue("mod"))) }
        case("exchange-unknown-signer") { fresh().also { it.make(listOf(r1.getValue("seller"), r1.getValue("mod"))) }.exchange(listOf(r2.getValue("seller"), "StagingMsigR2" + "77".repeat(64))) }
        case("exchange-own-message") { fresh().also { it.make(listOf(r1.getValue("seller"), r1.getValue("mod"))) }.exchange(listOf(r2.getValue("seller"), r2.getValue("buyer"))) }
        case("resume-bad-keys") { StagingMultisigSession.resume(SavedMultisigSession(1, "AAAA", ""), ledger) }
        case("resume-bad-cache") { StagingMultisigSession.resume(SavedMultisigSession(1, saved.keys, b64("1||")), ledger) }
        case("resume-wrong-address") { StagingMultisigSession.resume(SavedMultisigSession(1, saved.keys, b64("3|${signersOf(saved)}|4xyz|0|")), ledger) }
        case("resume-address-before-ready") { StagingMultisigSession.resume(SavedMultisigSession(1, saved.keys, b64("2|${signersOf(saved)}|4xyz|0|")), ledger) }
        case("resume-ok") { StagingMultisigSession.resume(saved, ledger) }
        case("resume-three-part-cache") { StagingMultisigSession.resume(SavedMultisigSession(1, saved.keys, b64("1|${signersOf(saved)}|")), ledger) }
        case("resume-exports-before-ready") { StagingMultisigSession.resume(SavedMultisigSession(1, saved.keys, b64("1|${signersOf(saved)}||1|")), ledger) }
        ledger.fund(BigInteger("1000000000000"))
        ledger.mine(10)
        val pay = listOf(Payout("4" + "P".repeat(94), BigInteger("1000000000000")))
        case("export-before-ready") { fresh().exportState() }
        case("import-garbage") { buyer.importState(listOf("ab")) }
        case("import-own") { buyer.importState(listOf(buyer.exportState())) }
        case("build-without-import") { seller.buildRelease(pay) }
        case("build-bad-payouts") { seller.buildRelease(listOf(Payout("", BigInteger.ONE))) }
        val buyerExport = buyer.exportState()
        val sellerExport = seller.exportState()
        seller.importState(listOf(buyerExport))
        buyer.importState(listOf(sellerExport))
        case("build-not-sweeping") { seller.buildRelease(listOf(Payout(pay[0].address, BigInteger.ONE))) }
        case("build-unbuildable") { seller.buildRelease(listOf(Payout(pay[0].address, BigInteger.ONE, bearsNetworkFee = true), Payout("4" + "Q".repeat(94), BigInteger("999999999999")))) }
        val built = seller.buildRelease(pay)
        case("check-garbage") { buyer.checkRelease("zz", pay) }
        case("check-other-payout") { buyer.checkRelease(built.txSet, listOf(Payout("4" + "R".repeat(94), BigInteger("1000000000000")))) }
        case("check-ok") { buyer.checkRelease(built.txSet, pay) }
        case("check-by-builder") { seller.checkRelease(built.txSet, pay) }
        case("check-fee-over-bound") { buyer.checkRelease(built.txSet, pay, BigInteger.valueOf(7_000_000)) }
        val signed = buyer.signRelease(built.txSet, pay)
        case("sign-after-new-export") {
            val b = StagingMultisigSession.resume(buyer.save(), ledger)
            b.exportState()
            b.signRelease(built.txSet, pay)
        }
        case("submit-garbage") { buyer.submit("00") }
        case("submit-ok") { buyer.submit(signed.signedHex) }
        case("submit-again") { buyer.submit(signed.signedHex) }
        val refusals = st.getValue("refusals").jsonArray.map { it.jsonObject }
        assertEquals(refusals.map { it.str("case") to it.str("code") }, got)

        val set = st.obj("settlement")
        assertEquals(set.str("buyerExport"), buyerExport)
        assertEquals(set.str("sellerExport"), sellerExport)
        assertEquals(set.obj("built").str("txSet"), built.txSet)
        assertEquals(set.obj("built").str("txKey"), built.txKey)
        assertEquals(set.obj("built").str("feeAtomic"), built.feeAtomic.toString())
        assertEquals(set.obj("signed").str("signedHex"), signed.signedHex)
        assertEquals(set.obj("signed").str("txHash"), signed.txHash)
        assertEquals(set.obj("savedSeller").str("cache"), seller.save().cache)
        assertEquals(set.obj("chain"), ledger.toJson())
    }

    private fun b64(s: String) = java.util.Base64.getEncoder().encodeToString(s.toByteArray())
    private fun signersOf(saved: SavedMultisigSession) = String(java.util.Base64.getDecoder().decode(saved.cache)).split('|')[1]}
