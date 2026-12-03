package com.x2f.demo

import com.x2f.demo.core.crypto.AttestationErrorCode
import com.x2f.demo.core.crypto.AttestationVerdict
import com.x2f.demo.core.crypto.ChatIdentity
import com.x2f.demo.core.crypto.ChatParticipants
import com.x2f.demo.core.crypto.ChatProtocolException
import com.x2f.demo.core.crypto.ChatProtocolV2
import com.x2f.demo.core.crypto.ChatRole
import com.x2f.demo.core.crypto.ChatState
import com.x2f.demo.core.crypto.ModAttestation
import com.x2f.demo.core.network.ChatEnvelopeDto
import com.x2f.demo.core.security.CANONICAL_JSON_MAX_DEPTH
import com.x2f.demo.core.security.RulingStatementCheck
import com.x2f.demo.core.security.canonicalJson
import com.x2f.demo.core.security.requireJsonTextDepth
import com.x2f.demo.core.security.verifyRulingStatement
import com.x2f.demo.core.state.LiveChatSession
import com.x2f.demo.core.state.LiveChatStateStore
import com.x2f.demo.core.state.LiveChatVault
import com.x2f.demo.core.state.ProtocolLiveChatCodec
import kotlinx.coroutines.test.runTest
import kotlinx.serialization.SerializationException
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.fail
import org.junit.Test

/**
 * Hostile nesting: kotlinx.serialization parses JSON nested 100k deep without recursion, so such a
 * value in a field the shape checks let through reaches canonicalJson. Every verifier must refuse it
 * with the web's code, and never let a StackOverflowError (an Error, which `catch (e: Exception)`
 * does not see) escape and crash the app.
 */
class JsonDepthRefusalTest {
    private companion object {
        const val HOSTILE = 100_000

        fun resource(name: String): JsonObject = Json.parseToJsonElement(
            JsonDepthRefusalTest::class.java.classLoader!!.getResourceAsStream(name)!!.bufferedReader().use { it.readText() },
        ).jsonObject

        /** `{"x":{"x":...0...}}`, [depth] objects deep, built without recursion (as a parser would). */
        fun deepObject(depth: Int): JsonElement {
            var e: JsonElement = JsonPrimitive(0)
            repeat(depth) { e = JsonObject(mapOf("x" to e)) }
            return e
        }

        /** `[[...[]...]]`, [depth] arrays deep. */
        fun deepArray(depth: Int): JsonElement {
            var e: JsonElement = JsonArray(emptyList())
            repeat(depth - 1) { e = JsonArray(listOf(e)) }
            return e
        }

        fun String.unhex(): ByteArray = ByteArray(length / 2) { i -> substring(2 * i, 2 * i + 2).toInt(16).toByte() }

        fun JsonObject.with(key: String, value: JsonElement) = JsonObject(this + (key to value))
    }

    /** Runs [block], turning any Error (a StackOverflowError above all) into a test failure that says so. */
    private inline fun <T> noError(what: String, block: () -> T): T = try {
        block()
    } catch (e: Error) {
        fail("$what: ${e.javaClass.simpleName} escaped instead of a refusal")
        throw e
    }

    private inline fun chatCode(what: String, crossinline block: () -> Unit): String? = noError(what) {
        try {
            block()
            null
        } catch (e: ChatProtocolException) {
            e.code
        }
    }

    // ── canonicalJson itself ────────────────────────────────────────────

    @Test
    fun canonicalJson_refusesHostileNestingWithAnExceptionNotAnError() {
        for (deep in listOf(deepObject(HOSTILE), deepArray(HOSTILE))) {
            val thrown = noError("canonicalJson") { runCatching { canonicalJson(deep) }.exceptionOrNull() }
            assertEquals(IllegalArgumentException::class.java, thrown?.javaClass)
        }
    }

    @Test
    fun canonicalJson_writesUpToTheCapAndRefusesOnePast() {
        val n = CANONICAL_JSON_MAX_DEPTH
        assertEquals("{\"x\":".repeat(n) + "0" + "}".repeat(n), canonicalJson(deepObject(n)))
        assertEquals("[".repeat(n) + "]".repeat(n), canonicalJson(deepArray(n)))
        for (deep in listOf(deepObject(n + 1), deepArray(n + 1))) {
            assertEquals(IllegalArgumentException::class.java, runCatching { canonicalJson(deep) }.exceptionOrNull()?.javaClass)
        }
    }

    @Test
    fun jsonTextDepth_refusesHostileTextBeforeTheParserRecurses() {
        val n = CANONICAL_JSON_MAX_DEPTH
        for (text in listOf("[".repeat(HOSTILE) + "]".repeat(HOSTILE), "{\"x\":".repeat(HOSTILE) + "0" + "}".repeat(HOSTILE))) {
            val thrown = noError("requireJsonTextDepth") { runCatching { requireJsonTextDepth(text) }.exceptionOrNull() }
            assertEquals(true, thrown is SerializationException)
        }
        requireJsonTextDepth("[".repeat(n) + "]".repeat(n))
        assertEquals(true, runCatching { requireJsonTextDepth("[".repeat(n + 1) + "]".repeat(n + 1)) }.exceptionOrNull() is SerializationException)
        // Brackets inside strings (escaped quotes too) are text, not nesting.
        requireJsonTextDepth("[\"" + "[{".repeat(HOSTILE) + "\\\"\\\\\"]")
        assertEquals(true, runCatching { requireJsonTextDepth("[\"\\\"\"" + "[".repeat(n) + "]".repeat(n) + "]") }.exceptionOrNull() is SerializationException)
    }

    // ── moderation attestation ──────────────────────────────────────────

    @Test
    fun attestation_hostileNestingInAParticipantSlot_isBadSignature() {
        val c = resource("attestation-vectors.json").getValue("cases").jsonArray
            .first { it.jsonObject.getValue("name").jsonPrimitive.content == "valid-buyer" }.jsonObject
        val me = ModAttestationVectorsTest.selfOf(c.getValue("me").jsonObject)
        val keys = ModAttestationVectorsTest.keysOf(c.getValue("keys"))
        val a = ModAttestationVectorsTest.attestationOf(c)!!.jsonObject
        // A slot's extra keys pass the shape check (as on the web), so this reaches the signature check.
        val parts = a.getValue("participants").jsonObject
        val seller = parts.getValue("seller").jsonObject
        for (deep in listOf(deepObject(HOSTILE), deepArray(HOSTILE))) {
            val hostile = a.with("participants", parts.with("seller", seller.with("x", deep)))
            assertEquals(
                AttestationVerdict.Refused(AttestationErrorCode.BAD_SIGNATURE),
                noError("verifyAttestation") { ModAttestation.verifyAttestation(hostile, c["sig"], keys, me) },
            )
            assertFalse(noError("verifyAttestationSignature") { ModAttestation.verifyAttestationSignature(hostile, c["sig"]!!.jsonPrimitive.content, keys) })
        }
        // The same attestation without the extra still verifies (the case is a valid one).
        assertEquals(true, ModAttestation.verifyAttestation(a, c["sig"], keys, me) is AttestationVerdict.Verified)
    }

    // ── ruling statement ────────────────────────────────────────────────

    @Test
    fun rulingStatement_hostileNestingAnywhere_isBadSignature() {
        val s = resource("android-crypto-vectors.json").getValue("rulingStatement").jsonObject
        val statement = s.getValue("statement").jsonObject
        val pub = s.getValue("modSigningPublic").jsonPrimitive.content
        val trade = statement.getValue("trade").jsonPrimitive.content
        val escrow = statement.getValue("escrowAddress").jsonPrimitive.content
        val bad = RulingStatementCheck.Refused("bad-signature")
        val deep = deepObject(HOSTILE)
        val firstPayout = statement.getValue("payouts").jsonArray[0].jsonObject
        val hostile = listOf(
            deep,
            statement.with("issuedAt", deep),
            statement.with("extra", deep),
            statement.with("payouts", JsonArray(listOf(firstPayout.with("address", deep)))),
        )
        for (h in hostile) {
            assertEquals(bad, noError("verifyRulingStatement") { verifyRulingStatement(h, s["signature"], pub, trade, escrow) })
        }
        assertEquals(bad, noError("verifyRulingStatement sig") { verifyRulingStatement(statement, deep, pub, trade, escrow) })
        // The genuine statement still verifies.
        assertEquals(true, verifyRulingStatement(statement, s["signature"], pub, trade, escrow) is RulingStatementCheck.Ok)
    }

    // ── chat: envelope v2, key record, plaintext, live codec ────────────

    private val chatV = resource("chat-v2-vectors.json")
    private val ids = chatV.getValue("identities").jsonArray.associate {
        val o = it.jsonObject
        o.getValue("label").jsonPrimitive.content to ChatIdentity.fromSeed(o.getValue("seed").jsonPrimitive.content.unhex())
    }
    private val participants = ChatParticipants(ids.getValue("buyer").publicKeys, ids.getValue("seller").publicKeys, ids.getValue("mod").publicKeys)
    private val chat = chatV.getValue("chat").jsonObject
    private val code = chat.getValue("code").jsonPrimitive.content
    private val channel = chat.getValue("channel").jsonPrimitive.content
    private val tk = chat.getValue("tk").jsonPrimitive.content.unhex()
    private val hello: JsonObject = Json.parseToJsonElement(
        chatV.getValue("seal").jsonArray.map { it.jsonObject }.first { it.getValue("name").jsonPrimitive.content == "buyer-hello" }
            .getValue("envelopeJson").jsonPrimitive.content,
    ).jsonObject

    @Test
    fun chatEnvelope_hostileNestingInAnyField_isBadEnvelope_andOpenRefuses() {
        for (field in ChatProtocolV2.ENVELOPE_V2_KEYS) {
            for (deep in listOf(deepObject(HOSTILE), deepArray(HOSTILE))) {
                val hostile = hello.with(field, deep)
                assertEquals(field, "bad-envelope", chatCode("checkChatEnvelopeV2 $field") { ChatProtocolV2.checkChatEnvelopeV2(hostile, channel) })
                assertEquals(
                    field,
                    "bad-envelope",
                    chatCode("openChatMessage $field") {
                        ChatProtocolV2.openChatMessage(hostile, ChatState.new(channel), participants, tk, modMayPost = false)
                    },
                )
                assertEquals(
                    field,
                    "bad-signature",
                    chatCode("openChat $field") { ChatProtocolV2.openChat(hostile, tk, channel, participants, ChatState.new(channel).guard()) },
                )
            }
        }
        // The genuine envelope still passes the API's check.
        ChatProtocolV2.checkChatEnvelopeV2(hello, channel)
    }

    @Test
    fun chatKeyRecord_hostileNestingInAnyField_isBadSignature() {
        val record = ChatProtocolV2.makeChatKeyRecord(channel, ChatRole.BUYER, tk, ids.getValue("buyer"), participants)
        for (field in ChatProtocolV2.KEY_RECORD_KEYS) {
            val hostile = record.with(field, deepObject(HOSTILE))
            assertEquals(field, "bad-signature", chatCode("verifyChatKeyRecord $field") { ChatProtocolV2.verifyChatKeyRecord(hostile, channel, participants) })
            assertEquals(
                field,
                "bad-signature",
                chatCode("chatKeyOf $field") { ChatProtocolV2.chatKeyOf(hostile, channel, ChatRole.SELLER, ids.getValue("seller"), participants) },
            )
        }
        ChatProtocolV2.verifyChatKeyRecord(record, channel, participants)
    }

    @Test
    fun chatPlaintext_hostileNestingIsRefused_whileThePayloadDepthTheWebAllowsStillOpens() {
        // As deep as fits in the largest padding bucket (64 KiB), well past the payload codec's 64.
        val deep = 30_000
        val text = "{\"payload\":" + "[".repeat(deep) + "]".repeat(deep) + ",\"type\":\"chat.msg\"}"
        val thrown = noError("parsePlaintext") { runCatching { ChatProtocolV2.parsePlaintext(ChatProtocolV2.pad(text.toByteArray())) }.exceptionOrNull() }
        // An IllegalArgumentException (SerializationException), which openChat maps to bad-signature.
        assertEquals(true, thrown is IllegalArgumentException)

        // A payload at payload.ts MAX_DEPTH (64) inside {type, payload} is 65 deep: sealed and opened end to end.
        val payload = deepArray(64)
        val env = ChatProtocolV2.sealChat(channel, ChatRole.BUYER, 0, "x.test", payload, tk, ids.getValue("buyer"))
        val opened = ChatProtocolV2.openChat(env, tk, channel, participants, ChatState.new(channel).guard())
        assertEquals(payload, opened.payload)
        // One deeper is the web's "nested too deeply": refused, as bad-signature on open.
        val tooDeep = ChatProtocolV2.sealChat(channel, ChatRole.BUYER, 1, "x.test", deepArray(65), tk, ids.getValue("buyer"))
        assertEquals("bad-signature", chatCode("openChat 65") { ChatProtocolV2.openChat(tooDeep, tk, channel, participants, ChatState.new(channel).guard()) })
    }

    @Test
    fun liveChatCodec_hostileEnvelopeFromTheRelay_isNotShown_andDoesNotCrash() = runTest {
        val vault = object : LiveChatVault {
            val map = HashMap<String, String>()
            override fun read(key: String): String? = map[key]
            override fun contains(key: String): Boolean = map.containsKey(key)
            override fun write(key: String, value: String) {
                map[key] = value
            }
            override fun remove(key: String) {
                map.remove(key)
            }
        }
        val codec = ProtocolLiveChatCodec(
            { LiveChatSession(ChatRole.SELLER, channel, ids.getValue("seller"), participants, tk, false) },
            LiveChatStateStore(vault),
        )
        for (field in ChatProtocolV2.ENVELOPE_V2_KEYS) {
            val dto = ChatEnvelopeDto(id = "h-$field", senderRole = "buyer", envelope = hello.with(field, deepObject(HOSTILE)), at = "2026-12-01T12:00:00.000Z")
            assertNull(field, noError("codec.open $field") { codec.open(code, dto) })
        }
        // The genuine line still opens afterwards.
        assertEquals("hello", codec.open(code, ChatEnvelopeDto(id = "e1", senderRole = "buyer", envelope = hello, at = "2026-12-01T12:00:00.000Z")))
    }
}
