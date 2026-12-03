package com.x2f.demo

import com.x2f.demo.core.crypto.ChatIdentity
import com.x2f.demo.core.crypto.ChatParticipants
import com.x2f.demo.core.crypto.ChatProtocolException
import com.x2f.demo.core.crypto.ChatProtocolV2
import com.x2f.demo.core.crypto.ChatPublicKeys
import com.x2f.demo.core.crypto.ChatRole
import com.x2f.demo.core.crypto.ChatSodium
import com.x2f.demo.core.crypto.ChatState
import kotlinx.serialization.json.Json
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
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.BeforeClass
import org.junit.Test

/**
 * Byte-for-byte parity of the Android chat codec (ChatSodium + ChatProtocolV2) with the web's trade
 * chat, envelope v2, against `chat-v2-vectors.json`: made by the REAL web code (@x2f/protocol and
 * apps/web/src/chat/chatCrypto.ts at Bamove6969/X2F origin/main) with tools/chat-vectors/
 * android-chat-v2-vectors.mts. Every expected verdict there is the web's own.
 *
 *  - web → Android: every web-made envelope (fixed and random nonces), key record (fixed and random
 *    ephemeral keys) and sealed box opens/verifies here to the web's result, and every tampered one is
 *    refused with the web's own error code.
 *  - Android → web: with the vector's nonce / ephemeral keys, Android seals the exact same envelope
 *    JSON, key record JSON, signatures and proofs, byte for byte.
 */
class ChatV2GoldenVectorsTest {
    companion object {
        private lateinit var v: JsonObject
        private lateinit var participants: ChatParticipants
        private lateinit var ids: Map<String, ChatIdentity>
        private lateinit var channel: String
        private lateinit var tk: ByteArray
        private lateinit var otherTk: ByteArray

        @JvmStatic
        @BeforeClass
        fun load() {
            val text = ChatV2GoldenVectorsTest::class.java.classLoader!!.getResourceAsStream("chat-v2-vectors.json")!!
                .bufferedReader(Charsets.UTF_8).use { it.readText() }
            v = Json.parseToJsonElement(text).jsonObject
            ids = v.arr("identities").associate { it.jsonObject.str("label") to ChatIdentity.fromSeed(it.jsonObject.str("seed").unhex()) }
            participants = ChatParticipants(ids.getValue("buyer").publicKeys, ids.getValue("seller").publicKeys, ids.getValue("mod").publicKeys)
            val chat = v.obj("chat")
            channel = chat.str("channel")
            tk = chat.str("tk").unhex()
            otherTk = chat.str("otherTk").unhex()
        }

        private fun JsonObject.str(k: String): String = getValue(k).jsonPrimitive.content
        private fun JsonObject.obj(k: String): JsonObject = getValue(k).jsonObject
        private fun JsonObject.arr(k: String) = getValue(k).jsonArray
        private fun JsonObject.strOrNull(k: String): String? = (get(k) as? JsonPrimitive)?.takeIf { it !is JsonNull }?.content

        private fun String.unhex(): ByteArray = ByteArray(length / 2) { i -> substring(2 * i, 2 * i + 2).toInt(16).toByte() }
        private fun ByteArray.hex(): String = joinToString("") { "%02x".format(it.toInt() and 0xff) }

        private fun stateOf(o: JsonObject): ChatState {
            val guard = o.obj("guard")
            assertEquals(o.str("channel"), guard.str("trade"))
            val seen = guard.obj("seen").mapKeys { ChatRole.of(it.key)!! }.mapValues { it.value.jsonPrimitive.long }
            return ChatState(o.str("channel"), o.getValue("nextSeq").jsonPrimitive.long, seen)
        }
    }

    private fun codeOf(block: () -> Unit): String? = try {
        block()
        null
    } catch (e: ChatProtocolException) {
        e.code
    }

    // ── primitives ──────────────────────────────────────────────────────

    @Test
    fun blake2b_matchesLibsodiumGenerichash() {
        val cases = v.obj("primitives").arr("blake2b")
        assertTrue(cases.size >= 5)
        for (c in cases.map { it.jsonObject }) {
            val key = c.strOrNull("key")?.unhex()
            assertEquals(c.str("out"), ChatSodium.blake2b(c.getValue("outLen").jsonPrimitive.int, c.str("in").unhex(), key).hex())
        }
    }

    @Test
    fun xchacha20poly1305_encryptsExactlyAndDecryptsTheWebsCiphertext() {
        for (c in v.obj("primitives").arr("xchacha20poly1305").map { it.jsonObject }) {
            val key = c.str("key").unhex()
            val nonce = c.str("nonce").unhex()
            val ad = c.str("ad").unhex()
            val ct = c.str("ct").unhex()
            assertEquals(c.str("ct"), ChatSodium.xchacha20poly1305Encrypt(c.str("msg").unhex(), ad, nonce, key).hex())
            assertEquals(c.str("msg"), ChatSodium.xchacha20poly1305Decrypt(ct, ad, nonce, key).hex())
            val tampered = ct.copyOf().also { it[it.size - 1] = (it[it.size - 1].toInt() xor 1).toByte() }
            try {
                ChatSodium.xchacha20poly1305Decrypt(tampered, ad, nonce, key)
                fail("tampered tag opened")
            } catch (_: ChatSodium.ChatSodiumException) {
            }
            try {
                ChatSodium.xchacha20poly1305Decrypt(ct, ad + byteArrayOf(1), nonce, key)
                fail("other AD opened")
            } catch (_: ChatSodium.ChatSodiumException) {
            }
        }
    }

    @Test
    fun hchacha20_matchesTheXChaChaDraftVector() {
        // draft-irtf-cfrg-xchacha-03 section 2.2.1.
        val key = (0 until 32).map { it.toByte() }.toByteArray()
        val input = "000000090000004a0000000031415927".unhex()
        assertEquals("82413b4227b27bfed30e42508a877d73a0f9e4d58a74a853c12ec41326d3ecdc", ChatSodium.hchacha20(key, input).hex())
    }

    @Test
    fun hsalsa20_beforenm_andSecretbox_matchLibsodium() {
        val p = v.obj("primitives")
        for (c in p.arr("hsalsa20").map { it.jsonObject }) {
            assertEquals(c.str("out"), ChatSodium.hsalsa20(c.str("key").unhex(), c.str("input").unhex()).hex())
        }
        val b = p.obj("beforenm")
        assertEquals(b.str("shared"), ChatSodium.x25519(b.str("secret").unhex(), b.str("public").unhex()).hex())
        assertEquals(b.str("k"), ChatSodium.boxBeforeNm(b.str("public").unhex(), b.str("secret").unhex()).hex())
        for (c in p.arr("secretbox").map { it.jsonObject }) {
            val key = c.str("key").unhex()
            val nonce = c.str("nonce").unhex()
            assertEquals(c.str("ct"), ChatSodium.secretboxEasy(c.str("msg").unhex(), nonce, key).hex())
            assertEquals(c.str("msg"), ChatSodium.secretboxOpenEasy(c.str("ct").unhex(), nonce, key).hex())
        }
    }

    @Test
    fun identities_ed25519AndX25519Conversions_matchLibsodium() {
        for (c in v.arr("identities").map { it.jsonObject }) {
            val id = ChatIdentity.fromSeed(c.str("seed").unhex())
            assertEquals(c.str("signPublic"), id.signPublic)
            assertEquals(c.str("signSecret"), id.signSecret.hex())
            assertEquals(c.str("boxPublic"), id.boxPublic)
            assertEquals(c.str("boxSecret"), id.boxSecret.hex())
            assertTrue(id.keysMatch())
            val msg = c.str("msg").unhex()
            assertEquals(c.str("sig"), ChatSodium.ed25519Sign(id.signSecret, msg).hex())
            assertTrue(ChatSodium.ed25519Verify(c.str("sig").unhex(), msg, c.str("signPublic").unhex()))
            val flipped = c.str("sig").unhex().also { it[3] = (it[3].toInt() xor 1).toByte() }
            assertFalse(ChatSodium.ed25519Verify(flipped, msg, c.str("signPublic").unhex()))
            assertFalse(ChatSodium.ed25519Verify(c.str("sig").unhex(), msg + byteArrayOf(0), c.str("signPublic").unhex()))
        }
        // Small-order public keys are refused, as libsodium does (the identity point, and 0).
        val identityPoint = ByteArray(32).also { it[0] = 1 }
        assertFalse(ChatSodium.ed25519Verify(ByteArray(64), ByteArray(0), identityPoint))
        assertFalse(ChatSodium.ed25519Verify(ByteArray(64), ByteArray(0), ByteArray(32)))
    }

    @Test
    fun chatChannel_andChatKeyHash_match() {
        val c = v.obj("chat")
        assertEquals(c.str("channel"), ChatProtocolV2.chatChannel(c.str("code")))
        assertEquals(c.str("otherChannel"), ChatProtocolV2.chatChannel(c.str("otherCode")))
        assertEquals(c.str("tkh"), ChatProtocolV2.chatKeyHash(tk))
    }

    @Test
    fun identityProofs_matchByteForByte() {
        for (c in v.arr("identityProofs").map { it.jsonObject }) {
            val role = ChatRole.of(c.str("role"))!!
            val me = ids.getValue(c.str("role"))
            assertEquals(c.str("bytes"), ChatProtocolV2.chatIdentityProofBytes(c.str("chat"), role, c.str("signPublic"), c.str("boxPublic")).hex())
            assertEquals(c.str("proof"), ChatProtocolV2.signChatIdentity(me, c.str("chat"), role))
        }
    }

    // ── padding and text ────────────────────────────────────────────────

    @Test
    fun padding_bucketsAndUnpadVerdicts_match() {
        for (c in v.obj("padding").arr("lengths").map { it.jsonObject }) {
            val n = c.getValue("len").jsonPrimitive.int
            val padded = ChatProtocolV2.pad(ByteArray(n) { 0x41 })
            assertEquals("len $n", c.getValue("padded").jsonPrimitive.int, padded.size)
            assertEquals(0x80.toByte(), padded[n])
            assertTrue(padded.copyOfRange(n + 1, padded.size).all { it.toInt() == 0 })
        }
        assertEquals("too-large", codeOf { ChatProtocolV2.pad(ByteArray(65536)) })
        val cases = v.obj("padding").arr("unpad").map { it.jsonObject }
        assertTrue(cases.size >= 12)
        for (c in cases) {
            val name = c.str("name")
            if (c.getValue("ok").jsonPrimitive.boolean) {
                assertEquals(name, c.str("data"), ChatProtocolV2.unpad(c.str("padded").unhex()).hex())
            } else {
                assertEquals(name, c.str("code"), codeOf { ChatProtocolV2.unpad(c.str("padded").unhex()) })
            }
        }
    }

    @Test
    fun chatText_verdictsMatchTheWeb() {
        val cases = v.arr("chatText").map { it.jsonObject }
        assertTrue(cases.size >= 30)
        for (c in cases) {
            val text = c.str("text")
            val got = codeOf { ChatProtocolV2.checkChatText(text) } ?: "ok"
            assertEquals("text ${text.take(16).map { "%04x".format(it.code) }}", c.str("verdict"), got)
        }
    }

    // ── envelope v2 ─────────────────────────────────────────────────────

    @Test
    fun seal_androidSealsTheWebsExactEnvelopes() {
        val cases = v.arr("seal").map { it.jsonObject }
        assertTrue(cases.size >= 9)
        for (c in cases) {
            val name = c.str("name")
            val role = ChatRole.of(c.str("role"))!!
            val state = stateOf(c.obj("stateBefore"))
            val nonce = c.str("nonce").unhex()
            val notice = c.strOrNull("notice")
            val (env, next) = if (notice != null) {
                ChatProtocolV2.sealChatNoticeWithNonce(role, ids.getValue(role.wire), state, notice, tk, nonce)
            } else {
                ChatProtocolV2.sealChatMessageWithNonce(role, ids.getValue(role.wire), state, c.str("text"), tk, nonce)
            }
            assertEquals(name, c.str("envelopeJson"), Json.encodeToString(JsonObject.serializer(), env))
            assertEquals(name, c.getValue("nextSeqAfter").jsonPrimitive.long, next.nextSeq)
            val seq = env.getValue("seq").jsonPrimitive.long
            assertEquals(name, c.str("ad"), String(ChatProtocolV2.additionalData(channel, role, seq), Charsets.UTF_8))
            assertEquals(
                name,
                c.str("signedMessage"),
                String(ChatProtocolV2.envelopeMessage(channel, role, seq, env.getValue("nonce").jsonPrimitive.content, env.getValue("ct").jsonPrimitive.content), Charsets.UTF_8),
            )
            // The padded plaintext is the web's canonical text in the web's bucket.
            val padded = ChatSodium.xchacha20poly1305Decrypt(
                java.util.Base64.getDecoder().decode(env.getValue("ct").jsonPrimitive.content),
                ChatProtocolV2.additionalData(channel, role, seq),
                nonce,
                tk,
            )
            assertEquals(name, c.getValue("paddedLen").jsonPrimitive.int, padded.size)
            assertEquals(name, c.str("plaintext"), String(ChatProtocolV2.unpad(padded), Charsets.UTF_8))
        }
    }

    @Test
    fun seal_moderatorEnvelopeMatches() {
        val m = v.obj("modEnvelope")
        val env = ChatProtocolV2.sealChatWithNonce(
            channel, ChatRole.MOD, 0, ChatProtocolV2.CHAT_MSG_TYPE,
            JsonObject(mapOf("text" to JsonPrimitive(m.str("text")))), tk, ids.getValue("mod"), m.str("nonce").unhex(),
        )
        assertEquals(m.str("envelopeJson"), Json.encodeToString(JsonObject.serializer(), env))
    }

    @Test
    fun open_everyWebEnvelopeGetsTheWebsVerdict() {
        val cases = v.arr("open").map { it.jsonObject }
        assertTrue(cases.size >= 60)
        var oks = 0
        for (c in cases) {
            val name = c.str("name")
            val state = stateOf(c.obj("stateBefore"))
            val key = if (c.str("key") == "other") otherTk else tk
            val body = Json.parseToJsonElement(c.str("envelopeJson"))
            val expect = c.obj("expect")
            if (expect.getValue("ok").jsonPrimitive.boolean) {
                val (line, guard) = try {
                    ChatProtocolV2.openChatMessage(body, state, participants, key, c.getValue("modMayPost").jsonPrimitive.boolean)
                } catch (e: ChatProtocolException) {
                    throw AssertionError("$name: refused with ${e.code}: ${e.message}")
                }
                assertEquals(name, expect.str("from"), line.from.wire)
                assertEquals(name, expect.getValue("seq").jsonPrimitive.long, line.seq)
                assertEquals(name, expect.str("text"), line.text)
                assertEquals(name, expect.strOrNull("notice"), line.notice)
                val want = expect.obj("guardAfter").obj("seen").mapValues { it.value.jsonPrimitive.long }
                assertEquals(name, want, guard.seen.mapKeys { it.key.wire })
                oks++
            } else {
                val got = codeOf { ChatProtocolV2.openChatMessage(body, state, participants, key, c.getValue("modMayPost").jsonPrimitive.boolean) }
                assertEquals(name, expect.str("code"), got)
            }
        }
        assertTrue(oks >= 14)
    }

    @Test
    fun open_androidSealedLinesRoundTrip_andAReaderNeverAcceptsAReplay() {
        val buyer = ids.getValue("buyer")
        val (env, _) = ChatProtocolV2.sealChatMessage(ChatRole.BUYER, buyer, ChatState.new(channel), "android \uD83D\uDC4B", tk)
        val (line, guard) = ChatProtocolV2.openChatMessage(env, ChatState.new(channel), participants, tk, false)
        assertEquals("android \uD83D\uDC4B", line.text)
        assertEquals("replay", codeOf { ChatProtocolV2.openChatMessage(env, ChatState(channel, 0, guard.seen), participants, tk, false) })
    }

    // ── key record ──────────────────────────────────────────────────────

    @Test
    fun keyRecord_androidMakesTheExactRecord_withPinnedEphemeralKeys() {
        val f = v.obj("keyRecord").obj("fixed")
        val esk = f.obj("esk")
        val rec = ChatProtocolV2.makeChatKeyRecordPinned(
            channel, ChatRole.SELLER, tk, ids.getValue("seller"), participants,
            ephemeralBuyer = esk.str("buyer").unhex(), ephemeralSeller = esk.str("seller").unhex(),
        )
        assertEquals(f.str("recordJson"), Json.encodeToString(JsonObject.serializer(), rec))
    }

    @Test
    fun keyRecord_everyCaseGetsTheWebsVerdict() {
        val cases = v.obj("keyRecord").arr("cases").map { it.jsonObject }
        assertTrue(cases.size >= 17)
        for (c in cases) {
            val name = c.str("name")
            val role = ChatRole.of(c.str("reader"))!!
            val raw: JsonElement = Json.parseToJsonElement(c.str("recordJson"))
            val expect = c.obj("expect")
            if (expect.getValue("ok").jsonPrimitive.boolean) {
                assertEquals(name, expect.str("tk"), ChatProtocolV2.chatKeyOf(raw, channel, role, ids.getValue(role.wire), participants).hex())
            } else {
                assertEquals(name, expect.str("code"), codeOf { ChatProtocolV2.chatKeyOf(raw, channel, role, ids.getValue(role.wire), participants) })
            }
        }
    }

    @Test
    fun sealedBox_opensTheWebsBox_andRefusesAnotherKey() {
        val sb = v.obj("sealedBox")
        val seller = ids.getValue("seller")
        val sealed = sb.str("sealed").unhex()
        assertEquals(sb.str("plaintext"), ChatProtocolV2.openSealed(seller.boxPublic, seller.boxSecret, sealed).hex())
        val buyer = ids.getValue("buyer")
        assertEquals("not-for-me", codeOf { ChatProtocolV2.openSealed(buyer.boxPublic, buyer.boxSecret, sealed) })
        assertEquals("not-for-me", codeOf { ChatProtocolV2.openSealed(seller.boxPublic, seller.boxSecret, sealed.copyOf(47)) })
        assertEquals("type-error", codeOf { ChatProtocolV2.openSealed(seller.boxPublic, buyer.boxSecret, sealed) })
        // Android's own wraps (random ephemeral keys) open for their holder only.
        val wrap = ChatProtocolV2.wrapChatKey(seller.boxPublic, tk)
        assertArrayEquals(tk, ChatProtocolV2.unwrapChatKey(seller, JsonPrimitive(wrap), ChatProtocolV2.chatKeyHash(tk)))
        assertEquals("not-for-me", codeOf { ChatProtocolV2.unwrapChatKey(buyer, JsonPrimitive(wrap), ChatProtocolV2.chatKeyHash(tk)) })
        assertNull(codeOf { ChatProtocolV2.verifyChatKeyRecord(ChatProtocolV2.makeChatKeyRecord(channel, ChatRole.BUYER, tk, buyer, participants), channel, participants) })
    }

    @Test
    fun aNumberJsonCannotWrite_isABadEnvelope_notAnUncheckedThrow() {
        val base = v.arr("seal")[0].jsonObject.str("envelopeJson")
        for (bad in listOf("1e400", "-1e400")) {
            val body = Json.parseToJsonElement(base.replace("\"seq\":0", "\"seq\":$bad"))
            assertEquals(bad, "bad-envelope", codeOf { ChatProtocolV2.checkChatEnvelopeV2(body, channel) })
            assertEquals(bad, "bad-envelope", codeOf { ChatProtocolV2.openChatMessage(body, ChatState.new(channel), participants, tk, false) })
        }
    }

    @Test
    fun participants_mustBeDistinctAndConsistent() {
        val dup = ChatParticipants(participants.buyer, participants.buyer, participants.mod)
        val env = Json.parseToJsonElement(v.arr("seal")[0].jsonObject.str("envelopeJson"))
        assertEquals("type-error", codeOf { ChatProtocolV2.openChatMessage(env, ChatState.new(channel), dup, tk, false) })
        // A buyer whose boxPublic is not its signPublic's conversion is refused before any signature check.
        val mixed = ChatParticipants(ChatPublicKeys(participants.buyer.signPublic, participants.seller.boxPublic), participants.seller.copy(boxPublic = participants.buyer.boxPublic), participants.mod)
        assertEquals("bad-signature", codeOf { ChatProtocolV2.openChatMessage(env, ChatState.new(channel), mixed, tk, false) })
    }
}
