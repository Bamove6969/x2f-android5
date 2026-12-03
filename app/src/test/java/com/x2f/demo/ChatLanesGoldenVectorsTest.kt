package com.x2f.demo

import com.x2f.demo.core.crypto.ChatIdentity
import com.x2f.demo.core.crypto.ChatParticipants
import com.x2f.demo.core.crypto.ChatPrivateLanes
import com.x2f.demo.core.crypto.ChatProtocolException
import com.x2f.demo.core.crypto.ChatProtocolV2
import com.x2f.demo.core.crypto.ChatPublicKeys
import com.x2f.demo.core.crypto.ChatRole
import com.x2f.demo.core.crypto.ChatState
import com.x2f.demo.core.security.canonicalJson
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.boolean
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.long
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.BeforeClass
import org.junit.Test

/**
 * Byte-for-byte parity of the Android private moderator lanes (ChatPrivateLanes) and the dispute
 * statements a trader checks with the web, against `chat-lanes-vectors.json`: made by the REAL web code
 * (@x2f/protocol chatV2.ts and apps/web/src/chat/chatCrypto.ts at Bamove6969/X2F origin/main) with
 * tools/chat-vectors/android-chat-lanes-vectors.mts. Every expected verdict there is the web's own.
 *
 *  - web → Android: every web-made lane record, v3 envelope, grant, acceptance and notice (fixed and
 *    random nonces / ephemeral keys) verifies and opens here to the web's result, and every tampered one
 *    is refused with the web's own error code.
 *  - Android → web: with the vector's nonce / ephemeral key, Android seals the exact same v3 envelopes,
 *    lane records and grants, byte for byte.
 */
class ChatLanesGoldenVectorsTest {
    companion object {
        private lateinit var v: JsonObject
        private lateinit var participants: ChatParticipants
        private lateinit var ids: Map<String, ChatIdentity>
        private lateinit var channel: String
        private lateinit var tk: ByteArray
        private lateinit var pk: Map<String, ByteArray>

        @JvmStatic
        @BeforeClass
        fun load() {
            v = Json.parseToJsonElement(resource("chat-lanes-vectors.json")).jsonObject
            // The identities are the v2 vectors' (same labels): their seeds come from there.
            val v2 = Json.parseToJsonElement(resource("chat-v2-vectors.json")).jsonObject
            ids = v2.getValue("identities").jsonArray.associate { it.jsonObject.str("label") to ChatIdentity.fromSeed(it.jsonObject.str("seed").unhex()) }
            participants = ChatParticipants(ids.getValue("buyer").publicKeys, ids.getValue("seller").publicKeys, ids.getValue("mod").publicKeys)
            val p = v.obj("participants")
            for (r in listOf("buyer", "seller", "mod")) assertEquals(p.obj(r).str("signPublic"), ids.getValue(r).signPublic)
            val chat = v.obj("chat")
            channel = chat.str("channel")
            tk = chat.str("tk").unhex()
            pk = chat.obj("pk").mapValues { it.value.jsonPrimitive.content.unhex() }
        }

        private fun resource(name: String) = ChatLanesGoldenVectorsTest::class.java.classLoader!!.getResourceAsStream(name)!!
            .bufferedReader(Charsets.UTF_8).use { it.readText() }

        private fun JsonObject.str(k: String): String = getValue(k).jsonPrimitive.content
        private fun JsonObject.obj(k: String): JsonObject = getValue(k).jsonObject
        private fun JsonObject.arr(k: String) = getValue(k).jsonArray

        private fun String.unhex(): ByteArray = ByteArray(length / 2) { i -> substring(2 * i, 2 * i + 2).toInt(16).toByte() }
        private fun ByteArray.hex(): String = joinToString("") { "%02x".format(it.toInt() and 0xff) }

        /** The web's LaneState `{nextSeq, guard: {trade, seen}}` as the [ChatState] Android keeps a lane in. */
        private fun laneOf(o: JsonObject): ChatState {
            val guard = o.obj("guard")
            val seen = guard.obj("seen").mapKeys { ChatRole.of(it.key)!! }.mapValues { it.value.jsonPrimitive.long }
            return ChatState(guard.str("trade"), o.getValue("nextSeq").jsonPrimitive.long, seen)
        }

        private fun role(s: String) = ChatRole.of(s)!!
        private fun parse(s: String): JsonElement = Json.parseToJsonElement(s)
    }

    private fun code(block: () -> Unit): String = try {
        block()
        "ok"
    } catch (e: ChatProtocolException) {
        e.code
    }

    @Test
    fun pkh_matchesTheWeb_andIsNeverTheTkhOfTheSameBytes() {
        for (c in v.arr("pkh").map { it.jsonObject }) {
            assertEquals(c.str("pkh"), ChatPrivateLanes.privateKeyHash(c.str("pk").unhex()))
            assertNotEquals(c.str("pkh"), ChatProtocolV2.chatKeyHash(c.str("pk").unhex()))
        }
        assertEquals(v.obj("chat").obj("pkh").str("buyer"), ChatPrivateLanes.privateKeyHash(pk.getValue("buyer")))
    }

    @Test
    fun laneRecord_fixedEphemeral_isTheWebsExactBytes() {
        for (f in v.obj("laneRecord").arr("fixed").map { it.jsonObject }) {
            val to = role(f.str("to"))
            val mine = ChatPrivateLanes.makePrivateLaneRecordPinned(channel, to, pk.getValue(to.wire), ids.getValue("mod"), participants, f.str("esk").unhex())
            assertEquals(f.str("recordJson"), mine.toString())
            val body = JsonObject(mine.filterKeys { it != "sig" })
            assertEquals(f.str("signedMessage"), "x2f/chat-private-lane/v1\u0000" + canonicalJson(body))
        }
        assertEquals(v.obj("laneRecord").arr("keys").map { it.jsonPrimitive.content }, ChatPrivateLanes.LANE_RECORD_KEYS)
    }

    @Test
    fun laneRecord_everyVerdictIsTheWebs() {
        val cases = v.obj("laneRecord").arr("cases").map { it.jsonObject }
        assertTrue(cases.size >= 25)
        for (c in cases) {
            val name = c.str("name")
            val reader = role(c.str("reader"))
            val expect = c.obj("expect")
            val raw = parse(c.str("recordJson"))
            if (expect.getValue("ok").jsonPrimitive.boolean) {
                val got = ChatPrivateLanes.laneKeyOf(raw, channel, reader, ids.getValue(reader.wire), participants)
                assertEquals(name, expect.str("pk"), got.pk.hex())
                assertEquals(name, expect.str("pkh"), got.pkh)
            } else {
                assertEquals(name, expect.str("code"), code { ChatPrivateLanes.laneKeyOf(raw, channel, reader, ids.getValue(reader.wire), participants) })
            }
        }
    }

    @Test
    fun v3_laneSeal_fixedNonce_isTheWebsExactEnvelope_andLaneState() {
        val cases = v.obj("v3").arr("laneSeal").map { it.jsonObject }
        assertEquals(5, cases.size)
        for (c in cases) {
            val r = role(c.str("role"))
            val (env, after) = ChatPrivateLanes.sealLaneMessageWithNonce(r, ids.getValue(r.wire), channel, laneOf(c.obj("laneBefore")), c.str("text"), pk.getValue(r.wire), c.str("nonce").unhex())
            assertEquals(c.str("name"), c.str("envelopeJson"), env.toString())
            assertEquals(c.str("name"), laneOf(c.obj("laneAfter")), after)
        }
        assertEquals(v.obj("v3").arr("keys").map { it.jsonPrimitive.content }, ChatPrivateLanes.ENVELOPE_V3_KEYS)
    }

    @Test
    fun v3_laneSealRefusals_areTheWebsCodes_andNothingIsSealed() {
        for (c in v.obj("v3").arr("laneSealRefusals").map { it.jsonObject }) {
            assertEquals(
                c.str("name"),
                c.str("code"),
                code { ChatPrivateLanes.sealLaneMessage(ChatRole.BUYER, ids.getValue("buyer"), channel, laneOf(c.obj("laneBefore")), c.str("text"), pk.getValue("buyer")) },
            )
        }
        // A trader never seals in the other trader's lane, nor as the moderator.
        assertEquals("type-error", code { ChatPrivateLanes.sealLaneMessage(ChatRole.MOD, ids.getValue("mod"), channel, ChatState.new(channel), "x", pk.getValue("buyer")) })
        assertEquals(
            "type-error",
            code { ChatPrivateLanes.sealPrivate(channel, ChatRole.BUYER, ChatRole.SELLER, 0, "chat.msg", JsonObject(mapOf("text" to JsonPrimitive("x"))), pk.getValue("seller"), ids.getValue("buyer")) },
        )
    }

    @Test
    fun v3_moderatorSeal_fixedNonce_isTheWebsExactEnvelope() {
        for (c in v.obj("v3").arr("modSealExact").map { it.jsonObject }) {
            val to = role(c.str("to"))
            val env = ChatPrivateLanes.sealPrivateWithNonce(
                channel, ChatRole.MOD, to, c.getValue("seq").jsonPrimitive.long, c.str("type"), c.getValue("payload"),
                pk.getValue(to.wire), ids.getValue("mod"), c.str("nonce").unhex(),
            )
            assertEquals(c.str("name"), c.str("envelopeJson"), env.toString())
        }
    }

    @Test
    fun v3_open_everyVerdictIsTheWebs() {
        val cases = v.obj("v3").arr("open").map { it.jsonObject }
        assertTrue(cases.size >= 40)
        for (c in cases) {
            val name = c.str("name")
            val reader = role(c.str("reader"))
            val lane = laneOf(c.obj("laneBefore"))
            val expect = c.obj("expect")
            val env = parse(c.str("envelopeJson"))
            val open = {
                ChatPrivateLanes.openLaneMessage(env, reader, channel, participants, lane, c.str("pk").unhex(), c.getValue("modMayPost").jsonPrimitive.boolean)
            }
            if (expect.getValue("ok").jsonPrimitive.boolean) {
                val (line, after) = open()
                assertEquals(name, expect.str("from"), line.from.wire)
                assertEquals(name, expect.getValue("seq").jsonPrimitive.long, line.seq)
                assertEquals(name, expect.str("to"), line.to.wire)
                assertEquals(name, expect.str("text"), line.text)
                val mode = expect.getValue("mode")
                assertEquals(name, if (mode is JsonNull) null else mode.jsonPrimitive.boolean, line.mode)
                assertEquals(name, laneOf(expect.obj("laneAfter")), after)
            } else {
                assertEquals(name, expect.str("code"), code { open() })
            }
        }
    }

    @Test
    fun v3_neverOpensUnderTheChatKey_andAV2NeverOpensInALane() {
        val modText = parse(v.obj("v3").arr("open").map { it.jsonObject }.first { it.str("name") == "mod-text" }.str("envelopeJson"))
        // A lane message is not a v2 envelope: the shared chat's open refuses it before any key is tried.
        assertEquals("bad-signature", code { ChatProtocolV2.openChat(modText, tk, channel, participants, ChatState.new(channel).guard()) })
        assertEquals("bad-envelope", code { ChatProtocolV2.checkChatEnvelopeV2(modText, channel) })
    }

    @Test
    fun grant_fixedEphemeral_isTheWebsExactBytes_andEveryVerdictIsTheWebs() {
        val g = v.obj("grant")
        val f = g.obj("fixed")
        val mine = ChatPrivateLanes.makeChatGrantPinned(channel, role(f.str("by")), tk, f.str("disputeAt"), ids.getValue("seller"), participants, f.str("esk").unhex())
        assertEquals(f.str("json"), mine.toString())
        assertEquals(g.arr("keys").map { it.jsonPrimitive.content }, ChatPrivateLanes.GRANT_KEYS)
        // A trader grants only as itself.
        assertEquals("type-error", code { ChatPrivateLanes.makeChatGrant(channel, ChatRole.BUYER, tk, f.str("disputeAt"), ids.getValue("seller"), participants) })
        assertEquals("type-error", code { ChatPrivateLanes.makeChatGrant(channel, ChatRole.SELLER, tk, "yesterday", ids.getValue("seller"), participants) })
        for (c in g.arr("cases").map { it.jsonObject }) {
            val expect = c.obj("expect")
            val raw = parse(c.str("json"))
            if (expect.getValue("ok").jsonPrimitive.boolean) {
                val got = ChatPrivateLanes.verifyChatGrant(raw, channel, participants)
                val body = expect.obj("body")
                assertEquals(c.str("name"), ChatPrivateLanes.Grant(role(body.str("by")), body.str("tkh"), body.str("disputeAt"), body.str("sig")), got)
            } else {
                assertEquals(c.str("name"), expect.str("code"), code { ChatPrivateLanes.verifyChatGrant(raw, channel, participants) })
            }
        }
    }

    @Test
    fun acceptances_andNotices_everyVerdictIsTheWebs() {
        for (c in v.obj("accepted").arr("cases").map { it.jsonObject }) {
            val expect = c.obj("expect")
            val raw = parse(c.str("json"))
            if (expect.getValue("ok").jsonPrimitive.boolean) {
                val got = ChatPrivateLanes.verifyGrantAccepted(raw, channel, participants)
                assertEquals(expect.obj("body").str("grantSig"), got.grantSig)
            } else {
                assertEquals(c.str("name"), expect.str("code"), code { ChatPrivateLanes.verifyGrantAccepted(raw, channel, participants) })
            }
        }
        for (c in v.obj("notice").arr("cases").map { it.jsonObject }) {
            val expect = c.obj("expect")
            val raw = parse(c.str("json"))
            if (expect.getValue("ok").jsonPrimitive.boolean) {
                val got = ChatPrivateLanes.verifyDisputeNotice(raw, channel, participants)
                assertEquals(c.str("name"), expect.obj("body").str("openedBy"), got.openedBy)
                assertEquals(c.str("name"), expect.obj("body").getValue("disputeSeq").jsonPrimitive.long, got.disputeSeq)
            } else {
                assertEquals(c.str("name"), expect.str("code"), code { ChatPrivateLanes.verifyDisputeNotice(raw, channel, participants) })
            }
        }
    }

    @Test
    fun isoTimes_areTheOnesTheWebTakes() {
        val cases = v.obj("notice").arr("iso").map { it.jsonObject }
        assertTrue(cases.size >= 25)
        for (c in cases) {
            val t = c.str("text")
            assertEquals(t, c.getValue("iso").jsonPrimitive.boolean, ChatPrivateLanes.isoMs(t) != null)
        }
        // As JS Date.parse: a day past the month's end rolls over; 24:00 is the next midnight.
        assertEquals(ChatPrivateLanes.isoMs("2026-03-02T00:00:00Z"), ChatPrivateLanes.isoMs("2026-02-30T00:00:00Z"))
        assertEquals(ChatPrivateLanes.isoMs("2026-12-02T00:00:00.000Z"), ChatPrivateLanes.isoMs("2026-12-01T24:00:00Z"))
        assertEquals(1764590400000L, ChatPrivateLanes.isoMs("2025-12-01T12:00:00.000Z"))
        assertNull(ChatPrivateLanes.isoMs(null))
        assertFalse(ChatPrivateLanes.isoMs("2026-12-01T12:00:00.000Z") == null)
    }

    @Test
    fun aMadeLaneRecordVerifies_andOnlyItsTraderOpensIt() {
        val rec = ChatPrivateLanes.makePrivateLaneRecordPinned(channel, ChatRole.SELLER, pk.getValue("seller"), ids.getValue("mod"), participants, ByteArray(32) { 3 })
        assertArrayEquals(pk.getValue("seller"), ChatPrivateLanes.laneKeyOf(rec, channel, ChatRole.SELLER, ids.getValue("seller"), participants).pk)
        assertEquals("bad-signature", code { ChatPrivateLanes.laneKeyOf(rec, channel, ChatRole.BUYER, ids.getValue("buyer"), participants) })
        // Only the attested moderator makes one.
        assertEquals("type-error", code { ChatPrivateLanes.makePrivateLaneRecordPinned(channel, ChatRole.SELLER, pk.getValue("seller"), ids.getValue("buyer"), participants, ByteArray(32) { 3 }) })
        val stranger = ChatParticipants(participants.buyer, participants.seller, ChatPublicKeys(ids.getValue("stranger").signPublic, ids.getValue("stranger").boxPublic))
        assertEquals("bad-signature", code { ChatPrivateLanes.laneKeyOf(rec, channel, ChatRole.SELLER, ids.getValue("seller"), stranger) })
        try {
            ChatPrivateLanes.verifyPrivateLaneRecord(rec, "OTHER-CHAN", participants)
            fail("another chat")
        } catch (_: ChatProtocolException) {
        }
    }
}
