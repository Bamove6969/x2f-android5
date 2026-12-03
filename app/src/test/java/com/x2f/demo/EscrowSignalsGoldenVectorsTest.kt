package com.x2f.demo

import com.x2f.demo.core.crypto.ChatIdentity
import com.x2f.demo.core.crypto.ChatParticipants
import com.x2f.demo.core.crypto.ChatProtocolException
import com.x2f.demo.core.crypto.ChatProtocolV2
import com.x2f.demo.core.crypto.ChatPublicKeys
import com.x2f.demo.core.crypto.ChatReplayGuard
import com.x2f.demo.core.crypto.ChatRole
import com.x2f.demo.core.crypto.ChatSodium
import com.x2f.demo.core.crypto.EscrowEnvelopeV1
import com.x2f.demo.core.crypto.PayloadCodec
import com.x2f.demo.core.crypto.PayloadValue
import com.x2f.demo.core.escrow.PaidPayload
import com.x2f.demo.core.escrow.SignalSchema
import com.x2f.demo.core.escrow.SignalType
import com.x2f.demo.core.escrow.SignalsListener
import com.x2f.demo.core.escrow.SignalsSession
import com.x2f.demo.core.escrow.SignalsState
import com.x2f.demo.core.security.canonicalJson
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.boolean
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.int
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.long
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.BeforeClass
import org.junit.Test
import java.math.BigInteger
import java.security.MessageDigest

/**
 * Byte-for-byte parity of the Android escrow envelope v1 (core/crypto/EscrowEnvelopeV1.kt) and the
 * signals channel (core/escrow/EscrowSignals.kt) with the web, against `signals-vectors.json`: made by
 * the REAL web code (@x2f/protocol envelope/payload/replay/join, @x2f/trade signals and channels,
 * apps/web/src/escrow/signals.ts runSignals, apps/moderation sealAck at Bamove6969/X2F origin/main) with
 * tools/signals-vectors/android-signals-vectors.mts. Every expected verdict there is the web's own.
 *
 *  - Android → web: given the web's deterministic randomness stream, Android seals the exact same frame
 *    text (`JSON.stringify(envelope)`) for every case, and draws the same number of random values.
 *  - web → Android: every frame the web accepts opens here to the same type, sender and payload, with
 *    the same replay guard after; every frame the web refuses is refused with the web's own code, and
 *    leaves the guard as it was.
 *  - The schema (signalPayloadOk / parseSignalDeal) agrees on every case, and runSignals' traces (saves,
 *    sends, absorbs, signals, ignores, rejections, in order) are reproduced step for step.
 */
class EscrowSignalsGoldenVectorsTest {
    companion object {
        private lateinit var v: JsonObject
        private lateinit var ids: Map<String, ChatIdentity>
        private lateinit var participants: ChatParticipants
        private lateinit var channel: String

        @JvmStatic
        @BeforeClass
        fun load() {
            val text = EscrowSignalsGoldenVectorsTest::class.java.classLoader!!.getResourceAsStream("signals-vectors.json")!!
                .bufferedReader(Charsets.UTF_8).use { it.readText() }
            v = Json.parseToJsonElement(text).jsonObject
            ids = v.obj("identities").mapValues { (_, o) -> ChatIdentity.fromSeed(seed(o.jsonObject.str("seedLabel"))) }
            participants = ChatParticipants(ids.getValue("buyer").publicKeys, ids.getValue("seller").publicKeys, ids.getValue("mod").publicKeys)
            channel = v.obj("channels").str("signals")
        }

        private fun JsonObject.str(k: String): String = getValue(k).jsonPrimitive.content
        private fun JsonObject.obj(k: String): JsonObject = getValue(k).jsonObject
        private fun JsonObject.arr(k: String): JsonArray = getValue(k).jsonArray

        private fun String.unhex(): ByteArray = ByteArray(length / 2) { i -> substring(2 * i, 2 * i + 2).toInt(16).toByte() }
        private fun ByteArray.hex(): String = joinToString("") { "%02x".format(it.toInt() and 0xff) }

        fun seed(label: String): ByteArray =
            MessageDigest.getInstance("SHA-256").digest("x2f-android-signals-vectors/v1/$label".toByteArray(Charsets.UTF_8))

        fun bytesOf(label: String, n: Int): ByteArray {
            val out = ByteArray(n)
            var i = 0
            var c = 0
            while (i < n) {
                val s = seed("$label/$c")
                System.arraycopy(s, 0, out, i, minOf(32, n - i))
                i += 32
                c++
            }
            return out
        }

        /** The generator's randombytes_buf: call i of [label] gives bytesOf("rng/<label>/<i>", n). */
        class Rng(private val label: String) : (Int) -> ByteArray {
            var calls = 0
                private set

            override fun invoke(n: Int): ByteArray = bytesOf("rng/$label/${calls++}", n)
        }

        fun role(wire: String): ChatRole = ChatRole.of(wire) ?: error("role $wire")

        fun payloadOf(wire: String): PayloadValue = PayloadCodec.decode(Json.parseToJsonElement(wire))

        fun codeOf(block: () -> Unit): String = try {
            block()
            "ok"
        } catch (e: ChatProtocolException) {
            e.code
        }
    }

    @Test
    fun identitiesAndChannelsMatchTheWeb() {
        for ((label, o) in v.obj("identities")) {
            assertEquals(label, o.jsonObject.str("signPublic"), ids.getValue(label).signPublic)
            assertEquals(label, o.jsonObject.str("boxPublic"), ids.getValue(label).boxPublic)
        }
        val ch = v.obj("channels")
        assertEquals(ch.str("signals"), ChatProtocolV2.channelFor(v.str("code"), "signals"))
        assertEquals(ch.str("escrow"), ChatProtocolV2.channelFor(v.str("code"), "escrow"))
        assertEquals(ch.str("otherSignals"), ChatProtocolV2.channelFor(v.str("otherCode"), "signals"))
    }

    @Test
    fun cryptoBoxEasyMatchesLibsodium() {
        for (e in v.arr("box")) {
            val o = e.jsonObject
            val c = ChatSodium.boxEasy(o.str("m").unhex(), o.str("nonce").unhex(), o.str("recipientPublic").unhex(), o.str("senderSecret").unhex())
            assertEquals(o.str("c"), c.hex())
            assertArrayEquals(o.str("m").unhex(), ChatSodium.boxOpenEasy(c, o.str("nonce").unhex(), o.str("senderPublic").unhex(), o.str("recipientSecret").unhex()))
            val tampered = c.copyOf().also { it[it.size - 1] = (it[it.size - 1].toInt() xor 1).toByte() }
            try {
                ChatSodium.boxOpenEasy(tampered, o.str("nonce").unhex(), o.str("senderPublic").unhex(), o.str("recipientSecret").unhex())
                fail("tampered box opened")
            } catch (_: ChatSodium.ChatSodiumException) {
            }
        }
    }

    @Test
    fun payloadCodecMatchesTheWeb() {
        for (e in v.arr("payloadEncode")) {
            val wire = e.jsonObject.str("wire")
            assertEquals(e.jsonObject.str("name"), wire, PayloadCodec.canonical(payloadOf(wire)))
        }
        val bigints = payloadOf(v.arr("payloadEncode").first { it.jsonObject.str("name") == "bigints" }.jsonObject.str("wire")) as PayloadValue.Obj
        assertEquals(PayloadValue.Big(BigInteger("123456789012345678901234567890")), bigints["d"])
        val escaped = payloadOf(v.arr("payloadEncode").first { it.jsonObject.str("name") == "tag-escape" }.jsonObject.str("wire")) as PayloadValue.Obj
        assertEquals(setOf("__t", "~__t", "~~__t", "___t"), escaped.fields.keys)
        for (e in v.arr("payloadDecode")) {
            val o = e.jsonObject
            val text = o.str("text")
            val got = runCatching { PayloadCodec.decode(Json.parseToJsonElement(text)) }
            assertEquals(text, o.getValue("ok").jsonPrimitive.boolean, got.isSuccess)
            if (got.isSuccess) assertEquals(text, o.str("reencoded"), PayloadCodec.canonical(got.getOrThrow()))
        }
    }

    @Test
    fun sealProducesTheWebsExactFrames() {
        for (e in v.arr("seals")) {
            val o = e.jsonObject
            val name = o.str("name")
            val rng = Rng(o.str("rng"))
            val from = role(o.str("from"))
            val to = o.arr("to").map { role(it.jsonPrimitive.content) }
            val env = EscrowEnvelopeV1.sealWith(o.str("trade"), from, o.getValue("seq").jsonPrimitive.long, o.str("type"), payloadOf(o.str("payload")), to, ids.getValue(from.wire), participants, rng)
            assertEquals(name, o.str("frame"), EscrowEnvelopeV1.frameText(env))
            assertEquals(name, o.getValue("randomCalls").jsonPrimitive.int, rng.calls)
            // Every recipient other than the sender opens it to the same type and payload; the others cannot.
            for (r in ChatRole.entries.filter { it != from }) {
                val guard = ChatReplayGuard(o.str("trade"))
                val res = runCatching { EscrowEnvelopeV1.open(Json.parseToJsonElement(o.str("frame")), ids.getValue(r.wire), r, participants, o.str("trade"), guard) }
                if (r in to) {
                    val opened = res.getOrThrow()
                    assertEquals(name, o.str("type"), opened.type)
                    assertEquals(name, o.str("payload"), PayloadCodec.canonical(opened.payload))
                    assertEquals(from, opened.from)
                } else {
                    assertEquals(name, "not-for-me", (res.exceptionOrNull() as ChatProtocolException).code)
                }
            }
        }
    }

    @Test
    fun sealRefusesWhatTheWebRefuses() {
        val bySeed = ids
        for (e in v.arr("sealErrors")) {
            val o = e.jsonObject
            val name = o.str("name")
            val seqD = o.getValue("seq").jsonPrimitive.content.toDouble()
            val seq = if (seqD > Long.MAX_VALUE.toDouble()) Long.MAX_VALUE else seqD.toLong()
            val payload = o["payloadBytes"]?.jsonPrimitive?.int?.let { PayloadValue.obj("s" to PayloadValue.Str("a".repeat(it))) } ?: PayloadValue.EMPTY
            val type = if (o["payloadBytes"] != null) "x" else "trade.cancel"
            val trade = o.getValue("trade").jsonPrimitive.content
            var ct = -1
            val code = codeOf {
                val env = EscrowEnvelopeV1.sealWith(trade, role(o.str("from")), seq, type, payload, o.arr("to").map { role(it.jsonPrimitive.content) }, bySeed.getValue(o.str("identity")), participants, Rng("seal-error/$name"))
                ct = env.getValue("ct").jsonPrimitive.content.length
            }
            val want = o.str("code")
            if (want.startsWith("ok:")) {
                assertEquals(name, "ok", code)
                assertEquals(name, want.removePrefix("ok:").toInt(), ct)
            } else {
                assertEquals(name, want, code)
            }
        }
    }

    @Test
    fun openAcceptsAndRefusesExactlyAsTheWeb() {
        var accepted = 0
        var refused = 0
        for (e in v.arr("opens")) {
            val o = e.jsonObject
            val name = o.str("name")
            val seen = o.obj("guardSeen").entries.associate { role(it.key) to it.value.jsonPrimitive.long }
            val guard = ChatReplayGuard(o.str("guardTrade"), seen)
            val asRole = role(o.str("as"))
            val result = runCatching {
                EscrowEnvelopeV1.open(Json.parseToJsonElement(o.str("frame")), ids.getValue(asRole.wire), asRole, participants, o.str("trade"), guard, o.getValue("allowSelf").jsonPrimitive.boolean)
            }
            if (o.getValue("ok").jsonPrimitive.boolean) {
                val opened = result.getOrElse { throw AssertionError("$name: refused (${(it as? ChatProtocolException)?.code}) what the web accepts", it) }
                assertEquals(name, o.str("type"), opened.type)
                assertEquals(name, role(o.str("from")), opened.from)
                assertEquals(name, o.str("payload"), PayloadCodec.canonical(opened.payload))
                accepted++
            } else {
                val err = result.exceptionOrNull() ?: throw AssertionError("$name: accepted what the web refuses (${o.str("code")})")
                assertEquals(name, o.str("code"), (err as? ChatProtocolException)?.code ?: throw AssertionError("$name: unexpected ${err::class.simpleName}", err))
                refused++
            }
            val after = o.obj("guardAfter").entries.associate { role(it.key) to it.value.jsonPrimitive.long }
            assertEquals(name, after, guard.seen)
        }
        assertTrue(accepted >= 10 && refused >= 50)
    }

    @Test
    fun openRefusesParticipantsThatShareAKey() {
        val frame = Json.parseToJsonElement(v.arr("seals").first { it.jsonObject.str("name") == "seller-terms" }.jsonObject.str("frame"))
        for (e in v.arr("openArgErrors")) {
            val o = e.jsonObject
            val p = o.obj("participants")
            fun keys(r: String) = p.obj(r).let { ChatPublicKeys(it.str("signPublic"), it.str("boxPublic")) }
            val parts = ChatParticipants(keys("buyer"), keys("seller"), keys("mod"))
            val code = codeOf { EscrowEnvelopeV1.open(frame, ids.getValue("buyer"), ChatRole.BUYER, parts, channel, ChatReplayGuard(channel)) }
            assertEquals(o.str("name"), o.str("code"), code)
        }
    }

    @Test
    fun relayJoinMatchesTheWeb() {
        for (e in v.arr("joins")) {
            val o = e.jsonObject
            val r = role(o.str("role"))
            assertEquals(o.str("message"), EscrowEnvelopeV1.joinMessage(o.str("code"), r, o.str("challenge")).hex())
            assertEquals(o.str("frame"), EscrowEnvelopeV1.joinFrame(o.str("code"), r, o.str("challenge"), ids.getValue(r.wire)))
        }
        for (e in v.arr("joinErrors")) {
            val o = e.jsonObject
            assertFalse(o.getValue("ok").jsonPrimitive.boolean)
            val r = ChatRole.of(o.str("role"))
            if (r == null) continue // an unknown role is not representable here (the web's TypeError)
            assertEquals(o.str("name"), "type-error", codeOf { EscrowEnvelopeV1.joinMessage(o.str("code"), r, o.str("challenge")) })
        }
    }

    @Test
    fun signalSchemaAgreesWithTheWeb() {
        var oks = 0
        for (e in v.arr("schema")) {
            val o = e.jsonObject
            val label = "${o.str("type")} from ${o.str("from")}: ${o.str("payload")}"
            val type = SignalType.of(o.str("type"))
            val p = payloadOf(o.str("payload"))
            val ok = type != null && SignalSchema.payloadOk(type, role(o.str("from")), p)
            assertEquals(label, o.getValue("ok").jsonPrimitive.boolean, ok)
            if (ok) oks++
            val dealOk = o.getValue("dealOk").jsonPrimitive.booleanOrNull
            if (dealOk != null) assertEquals(label, dealOk, SignalSchema.parseDeal((p as PayloadValue.Obj)["deal"]) != null)
        }
        assertTrue(oks >= 10)
    }

    @Test
    fun runSignalsTracesAreReproducedStepForStep() = runBlocking {
        val addrs = v.obj("addresses")
        val deal = SignalSchema.parseDeal(payloadOf(v.str("deal")))!!
        for (t in v.arr("traces")) {
            val tr = t.jsonObject
            val name = tr.str("name")
            val me = role(tr.str("role"))
            val peer = if (me == ChatRole.BUYER) ChatRole.SELLER else ChatRole.BUYER
            val events = mutableListOf<String>()
            val listener = object : SignalsListener {
                override fun absorb(type: SignalType, from: ChatRole, payload: PayloadValue.Obj) {
                    events += "absorb ${type.wire} ${from.wire} ${PayloadCodec.canonical(payload)}"
                }

                override fun onSignal(type: SignalType, from: ChatRole, payload: PayloadValue.Obj) {
                    events += "signal ${type.wire} ${from.wire} ${PayloadCodec.canonical(payload)}"
                }

                override fun onIgnored(reason: String) {
                    events += "ignored $reason"
                }
            }
            val session = SignalsSession(
                channel = channel,
                role = me,
                me = ids.getValue(me.wire),
                participants = participants,
                initial = SignalsState.fromWire(tr.str("initialState")),
                ownAddress = addrs.str(me.wire),
                deal = deal,
                attestedTheirAddress = addrs.str(peer.wire),
                save = { s -> events += "save ${s.toWire()}" },
                sendFrame = { env -> events += "send ${EscrowEnvelopeV1.frameText(env)}" },
                listener = listener,
                answerMs = tr.getValue("answerMs").jsonPrimitive.content.toDouble().toLong(),
                clock = { 0L },
                random = Rng(tr.str("rng")),
            )
            for ((i, s) in tr.arr("steps").withIndex()) {
                val step = s.jsonObject.obj("step")
                when (step.str("kind")) {
                    "start" -> session.sendTerms()
                    "frame" -> session.onFrame(Json.parseToJsonElement(step.str("frame")))
                    "reconnect" -> session.resendIfNeeded()
                    "send" -> {
                        val type = SignalType.of(step.str("type"))!!
                        val paid = step["amountAtomic"]?.let { PaidPayload(BigInteger(it.jsonPrimitive.content), BigInteger(step.str("fiatCents"))) }
                        try {
                            session.sendUser(type, paid)
                        } catch (e: ChatProtocolException) {
                            events += "rejected ${e.code}"
                        }
                    }
                    else -> fail("unknown step")
                }
                val want = s.jsonObject.arr("events").map { ev ->
                    val o = ev.jsonObject
                    when (o.str("kind")) {
                        "save" -> "save ${o.str("state")}"
                        "send" -> "send ${o.str("frame")}"
                        "ignored" -> "ignored ${o.str("reason")}"
                        "absorb" -> "absorb ${o.str("type")} ${o.str("from")} ${o.str("payload")}"
                        "signal" -> "signal ${o.str("type")} ${o.str("from")} ${o.str("payload")}"
                        "rejected" -> "rejected ${o.str("code")}"
                        else -> error("event ${o.str("kind")}")
                    }
                }
                assertEquals("$name step $i (${step.str("kind")})", want, events.toList())
                events.clear()
            }
        }
    }

    @Test
    fun stateWireRoundTripsAndRefusesOtherText() {
        for (t in v.arr("traces")) {
            for (s in t.jsonObject.arr("steps")) {
                for (ev in s.jsonObject.arr("events")) {
                    val o = ev.jsonObject
                    if (o.str("kind") != "save") continue
                    val text = o.str("state")
                    assertEquals(text, SignalsState.fromWire(text).toWire())
                }
            }
        }
        val any = SignalsState.fromWire(v.arr("traces")[2].jsonObject.str("initialState"))
        assertTrue(any.theirAddress != null && !any.toString().contains(any.theirAddress!!))
        for (bad in listOf(any.toWire().replace("\"seq\":4", "\"seq\": 4"), any.toWire().replace("\"seq\":4", "\"seq\":-4"), "{}", "[]")) {
            assertTrue(bad, runCatching { SignalsState.fromWire(bad) }.isFailure)
        }
        assertNull(SignalSchema.parseDeal(PayloadValue.EMPTY))
        assertEquals(canonicalJson(Json.parseToJsonElement(v.str("deal"))), v.str("deal"))
    }
}
