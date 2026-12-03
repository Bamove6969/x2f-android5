package com.x2f.demo

import com.x2f.demo.core.crypto.ChatIdentity
import com.x2f.demo.core.crypto.ChatParticipants
import com.x2f.demo.core.crypto.ChatProtocolV2
import com.x2f.demo.core.crypto.ChatRole
import com.x2f.demo.core.network.ChatEnvelopeDto
import com.x2f.demo.core.state.LiveChatIdentityStore
import com.x2f.demo.core.state.LiveChatSession
import com.x2f.demo.core.state.LiveChatStateStore
import com.x2f.demo.core.state.LiveChatUnavailableException
import com.x2f.demo.core.state.LiveChatVault
import com.x2f.demo.core.state.ProtocolLiveChatCodec
import com.x2f.demo.core.state.UnavailableLiveChatCodec
import kotlinx.coroutines.test.runTest
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test

/** ProtocolLiveChatCodec over the web's vectors: guard, receipts, sender checks and what the vault holds. */
class ProtocolLiveChatCodecTest {
    private class MemVault : LiveChatVault {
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

    private val v = Json.parseToJsonElement(
        javaClass.classLoader!!.getResourceAsStream("chat-v2-vectors.json")!!.bufferedReader().use { it.readText() },
    ).jsonObject
    private val ids = v.getValue("identities").jsonArray.associate {
        val o = it.jsonObject
        o.getValue("label").jsonPrimitive.content to ChatIdentity.fromSeed(o.getValue("seed").jsonPrimitive.content.unhex())
    }
    private val participants = ChatParticipants(ids.getValue("buyer").publicKeys, ids.getValue("seller").publicKeys, ids.getValue("mod").publicKeys)
    private val chat = v.getValue("chat").jsonObject
    private val code = chat.getValue("code").jsonPrimitive.content
    private val channel = chat.getValue("channel").jsonPrimitive.content
    private val tk = chat.getValue("tk").jsonPrimitive.content.unhex()

    private fun String.unhex(): ByteArray = ByteArray(length / 2) { i -> substring(2 * i, 2 * i + 2).toInt(16).toByte() }

    private fun session(role: ChatRole, dispute: Boolean = false) =
        LiveChatSession(role, channel, ids.getValue(role.wire), participants, tk, dispute)

    private fun sealVector(name: String): JsonObject = v.getValue("seal").jsonArray.map { it.jsonObject }.first { it.getValue("name").jsonPrimitive.content == name }

    private fun dto(id: String, envelopeJson: String, senderRole: String, to: String? = null) =
        ChatEnvelopeDto(id = id, senderRole = senderRole, to = to, envelope = Json.parseToJsonElement(envelopeJson), at = "2026-12-01T12:00:00.000Z")

    @Test
    fun opensTheWebsLines_andShowsThemAgainAfterAReloadOnlyForTheSameSignature() = runTest {
        val vault = MemVault()
        val codec = ProtocolLiveChatCodec({ session(ChatRole.SELLER) }, LiveChatStateStore(vault))
        val hello = sealVector("buyer-hello").getValue("envelopeJson").jsonPrimitive.content
        assertEquals("hello", codec.open(code, dto("e1", hello, "buyer")))
        // The vault holds the guard and the receipt, never the text.
        assertFalse(vault.map.values.any { it.contains("hello") })
        // A "reload": a new codec over the same vault re-reads the chat from the start.
        val again = ProtocolLiveChatCodec({ session(ChatRole.SELLER) }, LiveChatStateStore(vault))
        assertEquals("hello", again.open(code, dto("e1", hello, "buyer")))
        // Another envelope at a seq the guard already took (here: Android's, same seq 0, other nonce) is not shown.
        val (other, _) = ChatProtocolV2.sealChatMessage(ChatRole.BUYER, ids.getValue("buyer"), com.x2f.demo.core.crypto.ChatState.new(channel), "hello", tk)
        assertNull(again.open(code, dto("e9", Json.encodeToString(JsonObject.serializer(), other), "buyer")))
        // Later seqs still open.
        val next = sealVector("buyer-allowed-hidden").getValue("envelopeJson").jsonPrimitive.content
        assertTrue(again.open(code, dto("e2", next, "buyer"))!!.startsWith("tab\tline"))
    }

    @Test
    fun aLineServedAgainUnderANewId_isRefused_whileItsOwnIdStillShowsAfterAReload() = runTest {
        val vault = MemVault()
        val codec = ProtocolLiveChatCodec({ session(ChatRole.SELLER) }, LiveChatStateStore(vault))
        val e1 = sealVector("buyer-hello").getValue("envelopeJson").jsonPrimitive.content
        val e2 = sealVector("buyer-allowed-hidden").getValue("envelopeJson").jsonPrimitive.content
        assertEquals("hello", codec.open(code, dto("e1", e1, "buyer")))
        assertTrue(codec.open(code, dto("e2", e2, "buyer"))!!.startsWith("tab\tline"))
        // The untrusted API serves e1's envelope again under a new id (and a new time): never a new line.
        assertNull(codec.open(code, dto("e3", e1, "buyer").copy(at = "2026-12-02T09:00:00.000Z")))
        // Other content under a known id is refused too: another line, and the same sender and seq signed
        // over another envelope (here Android's own seal of seq 0, so another nonce and signature).
        assertNull(codec.open(code, dto("e1", e2, "buyer")))
        val (sameSeqOtherSig, _) = ChatProtocolV2.sealChatMessage(ChatRole.BUYER, ids.getValue("buyer"), com.x2f.demo.core.crypto.ChatState.new(channel), "hello", tk)
        assertEquals(0L, sameSeqOtherSig.getValue("seq").jsonPrimitive.content.toLong())
        assertNull(codec.open(code, dto("e1", Json.encodeToString(JsonObject.serializer(), sameSeqOtherSig), "buyer")))
        // A reload re-reads the chat: each line under its own id is shown again, the replay still is not.
        val reloaded = ProtocolLiveChatCodec({ session(ChatRole.SELLER) }, LiveChatStateStore(vault))
        assertEquals("hello", reloaded.open(code, dto("e1", e1, "buyer")))
        assertTrue(reloaded.open(code, dto("e2", e2, "buyer"))!!.startsWith("tab\tline"))
        assertNull(reloaded.open(code, dto("e3", e1, "buyer")))
        // The receipt names the sender too: the same id and envelope from another claimed role is refused.
        assertNull(reloaded.open(code, dto("e1", e1, "seller")))
    }

    private fun seqOf(e: JsonObject): Long = e.getValue("seq").jsonPrimitive.content.toLong()

    private suspend fun assertRefusesResync(codec: ProtocolLiveChatCodec) {
        try {
            codec.seal(code, "must not be sealed")
            fail("sealed before a resync")
        } catch (e: LiveChatUnavailableException) {
            assertEquals(ProtocolLiveChatCodec.RESYNC_REQUIRED, e.reason)
        }
    }

    @Test
    fun aCorruptSavedState_isResetAndNeverSealsAgainUntilAColdReRead_soNoSeqIsReused() = runTest {
        val vault = MemVault()
        val key = "x2f.chat.state.v2.$channel"
        // This device had sent seqs 0, 1 and 2 (the web vectors' buyer lines), then its record went bad.
        vault.map[key] = "{not json"
        val codec = ProtocolLiveChatCodec({ session(ChatRole.BUYER) }, LiveChatStateStore(vault))
        val own = listOf("buyer-hello", "buyer-allowed-hidden", "buyer-bucket-edge-255").map { sealVector(it).getValue("envelopeJson").jsonPrimitive.content }
        // The line at hand fails closed; the reset is persisted (not just erased).
        assertNull(codec.open(code, dto("e0", own[0], "buyer")))
        assertTrue(vault.map.getValue(key).contains("\"resync\":true"))
        // However often the user presses Send, nothing is sealed: not on this codec, not after a restart.
        repeat(3) { assertRefusesResync(codec) }
        val restarted = ProtocolLiveChatCodec({ session(ChatRole.BUYER) }, LiveChatStateStore(vault))
        repeat(2) { assertRefusesResync(restarted) }
        // Opening lines (a partial read) is not enough either.
        assertEquals("hello", restarted.open(code, dto("e0", own[0], "buyer")))
        assertRefusesResync(restarted)
        // A cold re-read from the start, then resynced: the next seals go past every seq it sent before.
        own.forEachIndexed { i, e -> assertTrue(restarted.open(code, dto("e$i", e, "buyer")) != null) }
        restarted.resynced(code, 2)
        val sent = (1..3).map { seqOf(restarted.seal(code, "after resync $it")) }
        assertEquals(listOf(3L, 4L, 5L), sent)
    }

    @Test
    fun aChatWithNoRecord_sealsOnlyAfterResync_andTheGivenHighestOwnSeqIsAFloor() = runTest {
        val vault = MemVault()
        val codec = ProtocolLiveChatCodec({ session(ChatRole.BUYER) }, LiveChatStateStore(vault))
        assertRefusesResync(codec)
        assertTrue(vault.map.isEmpty())
        // The re-read saw own seq 7 (its envelope may have been one this device cannot open).
        codec.resynced(code, 7)
        assertEquals(8L, seqOf(codec.seal(code, "after the floor")))
        assertEquals(9L, seqOf(codec.seal(code, "next")))
    }

    @Test
    fun refusesWhenTheServersSenderRoleIsNotTheSigner_aPrivateLane_orAModLineOutsideADispute() = runTest {
        val codec = ProtocolLiveChatCodec({ session(ChatRole.SELLER) }, LiveChatStateStore(MemVault()))
        val hello = sealVector("buyer-hello").getValue("envelopeJson").jsonPrimitive.content
        assertNull(codec.open(code, dto("e1", hello, "seller")))
        assertNull(codec.open(code, dto("e1", hello, "buyer", to = "buyer")))
        val mod = v.getValue("modEnvelope").jsonObject.getValue("envelopeJson").jsonPrimitive.content
        assertNull(codec.open(code, dto("m1", mod, "mod")))
        val inDispute = ProtocolLiveChatCodec({ session(ChatRole.SELLER, dispute = true) }, LiveChatStateStore(MemVault()))
        assertEquals("A moderator has joined.", inDispute.open(code, dto("m1", mod, "mod")))
        // The buyer's line still opens: the refusals above did not move the guard.
        assertEquals("hello", codec.open(code, dto("e1", hello, "buyer")))
    }

    @Test
    fun sealsWhatTheOtherSideOpens_savesTheSeqFirst_andNeverReusesIt() = runTest {
        val buyerVault = MemVault()
        val buyer = ProtocolLiveChatCodec({ session(ChatRole.BUYER) }, LiveChatStateStore(buyerVault))
        val seller = ProtocolLiveChatCodec({ session(ChatRole.SELLER) }, LiveChatStateStore(MemVault()))
        buyer.resynced(code, null)
        val e1 = buyer.seal(code, "first")
        assertTrue(buyerVault.map.values.single().contains("\"nextSeq\":1"))
        val e2 = buyer.seal(code, "second")
        assertEquals(0L, e1.getValue("seq").jsonPrimitive.content.toLong())
        assertEquals(1L, e2.getValue("seq").jsonPrimitive.content.toLong())
        val j1 = Json.encodeToString(JsonObject.serializer(), e1)
        val j2 = Json.encodeToString(JsonObject.serializer(), e2)
        assertEquals("first", seller.open(code, dto("a", j1, "buyer")))
        assertEquals("second", seller.open(code, dto("b", j2, "buyer")))
        // The sender reads its own lines back too (TK is shared), and its next seal goes past them.
        assertEquals("first", buyer.open(code, dto("a", j1, "buyer")))
        assertEquals(2L, buyer.seal(code, "third").getValue("seq").jsonPrimitive.content.toLong())
    }

    @Test
    fun withoutASession_itIsTheUnavailableCodec_andBadTextIsRefusedBeforeSealing() = runTest {
        val none = ProtocolLiveChatCodec({ null }, LiveChatStateStore(MemVault()))
        try {
            none.seal(code, "hi")
            fail("sealed without a session")
        } catch (e: LiveChatUnavailableException) {
            assertEquals(UnavailableLiveChatCodec.REASON, e.reason)
        }
        assertNull(none.open(code, dto("e1", sealVector("buyer-hello").getValue("envelopeJson").jsonPrimitive.content, "buyer")))
        val vault = MemVault()
        val codec = ProtocolLiveChatCodec({ session(ChatRole.BUYER) }, LiveChatStateStore(vault))
        codec.resynced(code, null)
        val before = vault.map.toMap()
        for ((text, reason) in listOf("​" to "bad-text", "x".repeat(2001) to "too-large")) {
            try {
                codec.seal(code, text)
                fail("sealed $reason")
            } catch (e: LiveChatUnavailableException) {
                assertEquals(reason, e.reason)
            }
        }
        assertEquals(before, vault.map)
    }

    @Test
    fun aSessionMustCarryTheAttestedIdentityForItsRole() {
        try {
            LiveChatSession(ChatRole.BUYER, channel, ids.getValue("seller"), participants, tk, false)
            fail("a seller identity as the buyer")
        } catch (_: IllegalArgumentException) {
        }
    }

    @Test
    fun identityStore_keepsOnlyTheSeedInTheVault_andKeepsTheFirstIdentity() {
        val vault = MemVault()
        val store = LiveChatIdentityStore(vault)
        val seed = v.getValue("identities").jsonArray[0].jsonObject.getValue("seed").jsonPrimitive.content
        val id = store.getOrCreate(code) { seed.unhex() }
        assertEquals(ids.getValue("buyer").signPublic, id.signPublic)
        assertEquals(seed, vault.map.values.single())
        assertEquals(id.signPublic, store.getOrCreate(code) { ByteArray(32) { 7 } }.signPublic)
        // The same chat under another spelling of its code is the same record.
        assertEquals(id.signPublic, store.get(code.lowercase().replace("-", ""))!!.signPublic)
        store.erase(code)
        assertTrue(vault.map.isEmpty())
        assertFalse(id.toString().contains(seed))
    }
}
