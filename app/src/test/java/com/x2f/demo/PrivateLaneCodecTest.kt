package com.x2f.demo

import com.x2f.demo.core.crypto.ChatIdentity
import com.x2f.demo.core.crypto.ChatParticipants
import com.x2f.demo.core.crypto.ChatPrivateLanes
import com.x2f.demo.core.crypto.ChatProtocolV2
import com.x2f.demo.core.crypto.ChatReplayGuard
import com.x2f.demo.core.crypto.ChatRole
import com.x2f.demo.core.crypto.ChatState
import com.x2f.demo.core.network.ChatEnvelopeDto
import com.x2f.demo.core.state.LiveChatOpen
import com.x2f.demo.core.state.LiveChatRecordStore
import com.x2f.demo.core.state.LiveChatSession
import com.x2f.demo.core.state.LiveChatSessionSource
import com.x2f.demo.core.state.LiveChatStateStore
import com.x2f.demo.core.state.LiveChatUnavailableException
import com.x2f.demo.core.state.LiveChatVault
import com.x2f.demo.core.state.ProtocolLiveChatCodec
import kotlinx.coroutines.test.runTest
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.long
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test

/**
 * ProtocolLiveChatCodec's private moderator lane (web engine.ts readAll's v3 branch, `reopenLane` and
 * `send`) over the web's lane vectors: what opens, the receipts, the private mode, which lane a line is
 * sealed into, and what the vault holds.
 */
class PrivateLaneCodecTest {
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

    private fun resource(name: String) = javaClass.classLoader!!.getResourceAsStream(name)!!.bufferedReader().use { it.readText() }
    private val v2 = Json.parseToJsonElement(resource("chat-v2-vectors.json")).jsonObject
    private val lanes = Json.parseToJsonElement(resource("chat-lanes-vectors.json")).jsonObject
    private val ids = v2.getValue("identities").jsonArray.associate {
        val o = it.jsonObject
        o.getValue("label").jsonPrimitive.content to ChatIdentity.fromSeed(o.getValue("seed").jsonPrimitive.content.unhex())
    }
    private val participants = ChatParticipants(ids.getValue("buyer").publicKeys, ids.getValue("seller").publicKeys, ids.getValue("mod").publicKeys)
    private val code = v2.getValue("chat").jsonObject.getValue("code").jsonPrimitive.content
    private val channel = v2.getValue("chat").jsonObject.getValue("channel").jsonPrimitive.content
    private val tk = v2.getValue("chat").jsonObject.getValue("tk").jsonPrimitive.content.unhex()
    private val pkBuyer = lanes.getValue("chat").jsonObject.getValue("pk").jsonObject.getValue("buyer").jsonPrimitive.content.unhex()
    private val pkSeller = lanes.getValue("chat").jsonObject.getValue("pk").jsonObject.getValue("seller").jsonPrimitive.content.unhex()

    private fun String.unhex(): ByteArray = ByteArray(length / 2) { i -> substring(2 * i, 2 * i + 2).toInt(16).toByte() }
    private fun ByteArray.hex(): String = joinToString("") { "%02x".format(it.toInt() and 0xff) }

    private fun openVector(name: String): String =
        lanes.getValue("v3").jsonObject.getValue("open").jsonArray.map { it.jsonObject }.first { it.getValue("name").jsonPrimitive.content == name }.getValue("envelopeJson").jsonPrimitive.content

    private val modText get() = openVector("mod-text") // mod → buyer, seq 0, "Only you can read this."
    private val modOn get() = openVector("mod-mode-on") // seq 1
    private val modOff get() = openVector("mod-mode-off") // seq 2
    private val modSeller get() = openVector("seller-reads-mod") // mod → seller lane

    private class Sessions(var s: LiveChatSession?) : LiveChatSessionSource {
        val wanted = mutableListOf<String>()
        override suspend fun session(chat: String): LiveChatSession? = s
        override fun wantLane(chat: String) {
            wanted += chat
        }
    }

    private fun session(role: ChatRole = ChatRole.BUYER, dispute: Boolean = true, pk: ByteArray? = pkBuyer) =
        LiveChatSession(role, channel, ids.getValue(role.wire), participants, tk, dispute, pk)

    private fun dto(id: String, json: String, sender: String, to: String? = null) =
        ChatEnvelopeDto(id = id, senderRole = sender, to = to, envelope = Json.parseToJsonElement(json), at = "2026-12-01T12:00:00.000Z")

    private fun codec(vault: MemVault, sessions: Sessions): ProtocolLiveChatCodec {
        val states = LiveChatStateStore(vault)
        // A state that already knows this device's seqs (resynced), so seals are allowed.
        if (vault.map.isEmpty()) states.save(LiveChatStateStore.Stored(ChatState.new(channel), emptyMap()))
        return ProtocolLiveChatCodec(sessions, states)
    }

    @Test
    fun opensTheModeratorsLaneLines_privately_andItsSignedModeSwitch() = runTest {
        val vault = MemVault()
        val c = codec(vault, Sessions(session()))
        assertEquals(LiveChatOpen.Line("Only you can read this.", privateLane = true), c.openLine(code, dto("1", modText, "mod", "buyer")))
        assertFalse(c.privateMode(code))
        assertEquals(LiveChatOpen.Line("", privateLane = true, mode = true), c.openLine(code, dto("2", modOn, "mod", "buyer")))
        assertTrue(c.privateMode(code))
        assertEquals(LiveChatOpen.Line("", privateLane = true, mode = false), c.openLine(code, dto("3", modOff, "mod", "buyer")))
        assertFalse(c.privateMode(code))
        // The vault keeps receipts with their lane and the lane guard; never the text, never the lane key.
        val saved = vault.map.values.joinToString()
        assertFalse(saved.contains("Only you can read this."))
        assertFalse(saved.contains(pkBuyer.hex()))
        assertTrue(saved.contains("\"to\":\"buyer\""))
    }

    @Test
    fun aReload_reopensLaneLinesOnlyUnderTheirOwnReceipt() = runTest {
        val vault = MemVault()
        val first = codec(vault, Sessions(session()))
        assertTrue(first.openLine(code, dto("1", modText, "mod")) is LiveChatOpen.Line)
        val again = codec(vault, Sessions(session()))
        assertEquals(LiveChatOpen.Line("Only you can read this.", privateLane = true), again.openLine(code, dto("1", modText, "mod")))
        // The same signed envelope under another id: refused (and the lane guard would refuse its seq).
        assertNull(again.openLine(code, dto("9", modText, "mod")))
        // A shared envelope served under a lane line's id, and a lane envelope under a shared one: refused.
        val hello = v2.getValue("seal").jsonArray.map { it.jsonObject }.first { it.getValue("name").jsonPrimitive.content == "buyer-hello" }.getValue("envelopeJson").jsonPrimitive.content
        assertNull(again.openLine(code, dto("1", hello, "buyer")))
        assertEquals(LiveChatOpen.Line("hello"), again.openLine(code, dto("5", hello, "buyer")))
        assertNull(again.openLine(code, dto("5", modOn, "mod")))
        // Seq is per lane: the shared buyer seq 0 never hides the buyer's own lane seq 0 (and the other way).
        val lane0 = ChatPrivateLanes.sealLaneMessage(ChatRole.BUYER, ids.getValue("buyer"), channel, ChatState.new(channel), "mine, privately", pkBuyer).first
        assertEquals(LiveChatOpen.Line("mine, privately", privateLane = true), again.openLine(code, dto("6", lane0.toString(), "buyer")))
    }

    @Test
    fun theServersSenderRoleMustBeTheSigner_andOnlyTheOwnLaneOpens() = runTest {
        val c = codec(MemVault(), Sessions(session()))
        assertNull(c.openLine(code, dto("1", modText, "seller")))
        // The seller's lane, even with the server saying it is ours: never opened (not our lane, not our key).
        assertNull(c.openLine(code, dto("2", modSeller, "mod", "buyer")))
        // A seller's device holding its own lane key reads its own lane and never the buyer's.
        val s = codec(MemVault(), Sessions(session(ChatRole.SELLER, pk = pkSeller)))
        assertNull(s.openLine(code, dto("1", modText, "mod")))
        assertEquals(LiveChatOpen.Line("For the seller only.", privateLane = true), s.openLine(code, dto("2", modSeller, "mod")))
        // A v2 envelope the server files in a lane is not read; a v3 one is never opened under TK.
        val hello = v2.getValue("seal").jsonArray.map { it.jsonObject }.first { it.getValue("name").jsonPrimitive.content == "buyer-hello" }.getValue("envelopeJson").jsonPrimitive.content
        assertNull(c.openLine(code, dto("3", hello, "buyer", "buyer")))
    }

    @Test
    fun withoutTheLaneKey_aLaneLineIsNotYet_andTheLaneIsAskedFor() = runTest {
        val sessions = Sessions(session(pk = null))
        val c = codec(MemVault(), sessions)
        assertEquals(LiveChatOpen.NotYet, c.openLine(code, dto("1", modText, "mod")))
        assertEquals(listOf(code), sessions.wanted)
        sessions.s = session()
        assertEquals(LiveChatOpen.Line("Only you can read this.", privateLane = true), c.openLine(code, dto("1", modText, "mod")))
    }

    @Test
    fun aModeratorLaneLineOutsideADispute_isNotShown_andTheGuardDoesNotMove() = runTest {
        val sessions = Sessions(session(dispute = false))
        val c = codec(MemVault(), sessions)
        assertNull(c.openLine(code, dto("1", modOn, "mod")))
        assertFalse(c.privateMode(code))
        sessions.s = session(dispute = true)
        assertEquals(LiveChatOpen.Line("", privateLane = true, mode = true), c.openLine(code, dto("1", modOn, "mod")))
        // The mode holds only while a dispute is open with the lane key held.
        assertTrue(c.privateMode(code))
        sessions.s = session(dispute = false)
        assertFalse(c.privateMode(code))
        sessions.s = session(dispute = true, pk = null)
        assertFalse(c.privateMode(code))
    }

    private fun mod(): ChatIdentity = ids.getValue("mod")

    /** What the moderator reads in the buyer's lane (staff-web opens each lane with its own guard). */
    private fun modReads(e: JsonElement): String {
        val o = ChatPrivateLanes.openPrivate(e, pkBuyer, channel, ChatRole.BUYER, participants, ChatReplayGuard(channel))
        return o.payload.jsonObject.getValue("text").jsonPrimitive.content
    }

    @Test
    fun sealsIntoTheLaneOnlyWhileThePrivateModeIsOn_andNeverAcrossAModeChange() = runTest {
        val vault = MemVault()
        val sessions = Sessions(session())
        val c = codec(vault, sessions)
        // Mode off: a shared line (v2), which the other trader reads.
        val shared = c.sealLine(code, "to both", expectPrivate = false)
        assertEquals(2.0, ChatProtocolV2.jsonNumber(shared["v"]))
        // A draft started in the private lane while the mode is off: nothing sealed.
        val before = vault.map.toMap()
        assertRefused(ProtocolLiveChatCodec.MODE_CHANGED) { c.sealLine(code, "secret", expectPrivate = true) }
        assertEquals(before, vault.map)
        // The moderator turns private mode on.
        c.openLine(code, dto("2", modOn, "mod"))
        val private = c.sealLine(code, "only for the moderator", expectPrivate = true)
        assertEquals(3.0, ChatProtocolV2.jsonNumber(private["v"]))
        assertEquals("buyer", private["to"]!!.jsonPrimitive.content)
        assertEquals("only for the moderator", modReads(private))
        // Never readable under TK (what the seller holds).
        try {
            ChatProtocolV2.openChatMessage(private, ChatState.new(channel), participants, tk, modMayPost = true)
            fail("a lane line opened under TK")
        } catch (_: Exception) {
        }
        // The lane's own seq goes on; the shared seq is untouched by it.
        val next = c.sealLine(code, "again", expectPrivate = null)
        assertEquals(1L, next["seq"]!!.jsonPrimitive.long)
        // A shared draft while the mode is on: refused, never sent to the moderator alone.
        assertRefused(ProtocolLiveChatCodec.MODE_CHANGED) { c.sealLine(code, "to both?", expectPrivate = false) }
        // No draft lane given: whichever is current (here the lane), with the lane's next seq.
        val third = c.sealLine(code, "third", expectPrivate = null)
        assertEquals(3.0, ChatProtocolV2.jsonNumber(third["v"]))
        assertEquals(2L, third["seq"]!!.jsonPrimitive.long)
        // The moderator ends it: the shared chat again, its seq where it was.
        c.openLine(code, dto("3", modOff, "mod"))
        assertEquals(1L, c.sealLine(code, "to both again", expectPrivate = false)["seq"]!!.jsonPrimitive.long)
    }

    @Test
    fun theDisputeClosing_orNoLaneKey_sealsShared_andAPrivateDraftIsRefused() = runTest {
        val vault = MemVault()
        val sessions = Sessions(session())
        val c = codec(vault, sessions)
        c.openLine(code, dto("2", modOn, "mod"))
        sessions.s = session(dispute = false)
        assertRefused(ProtocolLiveChatCodec.MODE_CHANGED) { c.sealLine(code, "secret", expectPrivate = true) }
        assertEquals(2.0, ChatProtocolV2.jsonNumber(c.sealLine(code, "shared", expectPrivate = null)["v"]))
        sessions.s = session(pk = null)
        assertRefused(ProtocolLiveChatCodec.MODE_CHANGED) { c.sealLine(code, "secret", expectPrivate = true) }
        // Plain seal (no draft lane): the current one, here shared.
        assertEquals(2.0, ChatProtocolV2.jsonNumber(c.seal(code, "shared")["v"]))
    }

    @Test
    fun resynced_givesTheLaneItsOwnFloor() = runTest {
        val vault = MemVault()
        val sessions = Sessions(session())
        val states = LiveChatStateStore(vault)
        val c = ProtocolLiveChatCodec(sessions, states)
        assertRefused(ProtocolLiveChatCodec.RESYNC_REQUIRED) { c.seal(code, "x") }
        c.resynced(code, highestOwnSeq = 4, highestOwnLaneSeq = 9)
        val stored = states.load(channel)
        assertEquals(5L, stored.state.nextSeq)
        assertEquals(10L, stored.lane.nextSeq)
        c.openLine(code, dto("2", modOn, "mod"))
        assertEquals(10L, c.sealLine(code, "after", expectPrivate = true)["seq"]!!.jsonPrimitive.long)
    }

    private suspend fun assertRefused(reason: String, block: suspend () -> Unit) {
        try {
            block()
            fail("expected $reason")
        } catch (e: LiveChatUnavailableException) {
            assertEquals(reason, e.reason)
        }
    }

    @Test
    fun aReceiptReopensOnlyInItsOwnLane_andALaneSignatureAlreadyTakenIsRefused_evenWithAFreshLaneGuard() = runTest {
        // A genuine shared (v2) line whose receipt names a lane: not reopened as a shared line.
        val (shared, _) = ChatProtocolV2.sealChatMessage(ChatRole.SELLER, ids.getValue("seller"), ChatState.new(channel), "hi", tk)
        val sharedSig = shared.getValue("sig").jsonPrimitive.content
        val sharedSeq = shared.getValue("seq").jsonPrimitive.long
        for ((to, want) in listOf("buyer" to null, null to LiveChatOpen.Line("hi"))) {
            val vault = MemVault()
            LiveChatStateStore(vault).save(LiveChatStateStore.Stored(ChatState.new(channel), mapOf("1" to LiveChatStateStore.Receipt("seller", sharedSeq, sharedSig, to = to))))
            assertEquals(want, codec(vault, Sessions(session())).openLine(code, dto("1", shared.toString(), "seller")))
        }
        // A lane envelope whose signature is already a receipt, served under another id: refused even
        // when the lane guard does not hold its seq.
        val laneSig = Json.parseToJsonElement(modText).jsonObject.getValue("sig").jsonPrimitive.content
        val vault = MemVault()
        LiveChatStateStore(vault).save(LiveChatStateStore.Stored(ChatState.new(channel), mapOf("1" to LiveChatStateStore.Receipt("mod", 0, laneSig, to = "buyer"))))
        val c = codec(vault, Sessions(session()))
        assertNull(c.openLine(code, dto("9", modText, "mod", "buyer")))
        assertEquals(LiveChatOpen.Line("Only you can read this.", privateLane = true), c.openLine(code, dto("1", modText, "mod", "buyer")))
    }

    @Test
    fun aStateAndRecordSavedBeforeTheLanes_loadAsTheyWere_withNoLaneAndNoPrivateMode() = runTest {
        // Exactly what the build before the lanes wrote (defaults left out; no lane, privateMode, `to` or pkh).
        val sig = "ab".repeat(64)
        val vault = MemVault()
        vault.map["x2f.chat.state.v2.$channel"] =
            """{"channel":"$channel","nextSeq":3,"seen":{"buyer":2,"seller":0},"receipts":{"7":{"from":"seller","seq":0,"sig":"$sig"}}}"""
        val states = LiveChatStateStore(vault)
        val stored = states.load(channel)
        assertFalse(stored.resetNow)
        assertFalse(stored.resyncRequired)
        assertEquals(ChatState(channel, 3, mapOf(ChatRole.BUYER to 2L, ChatRole.SELLER to 0L)), stored.state)
        assertEquals(mapOf("7" to LiveChatStateStore.Receipt("seller", 0, sig)), stored.receipts)
        assertNull(stored.receipts.getValue("7").to)
        assertEquals(ChatState.new(channel), stored.lane)
        assertFalse(stored.privateMode)
        // The codec goes on from it: a lane line opens into a fresh lane guard, and the shared state is kept.
        val c = ProtocolLiveChatCodec(Sessions(session()), states)
        assertEquals(LiveChatOpen.Line("Only you can read this.", privateLane = true), c.openLine(code, dto("8", modText, "mod", "buyer")))
        val after = states.load(channel)
        assertEquals(stored.state, after.state)
        assertEquals(setOf("7", "8"), after.receipts.keys)
        assertEquals("buyer", after.receipts.getValue("8").to)

        val records = LiveChatRecordStore(vault)
        val tkh = "cd".repeat(32)
        vault.map["x2f.chat.record.v1." + com.x2f.demo.core.security.normalizeTradeCode(code)!!] = """{"role":"buyer","identityCreatedAtMs":1700000000000,"registered":true,"tkh":"$tkh"}"""
        val rec = records.load(code)!!
        assertEquals(LiveChatRecordStore.Record(role = "buyer", identityCreatedAtMs = 1700000000000, registered = true, tkh = tkh), rec)
        assertNull(rec.pkh)
        // Pinning a pkh later keeps everything else.
        records.save(code, rec.copy(pkh = "ef".repeat(32)))
        assertEquals(rec.copy(pkh = "ef".repeat(32)), records.load(code))
    }
}
