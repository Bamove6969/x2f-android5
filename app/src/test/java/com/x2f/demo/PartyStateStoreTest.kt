package com.x2f.demo

import com.x2f.demo.core.crypto.ChatProtocolV2
import com.x2f.demo.core.escrow.LocalEscrowException
import com.x2f.demo.core.escrow.PartySchema
import com.x2f.demo.core.escrow.PartyState
import com.x2f.demo.core.escrow.PartyStateStore
import com.x2f.demo.core.escrow.SignalsVault
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.fail
import org.junit.Test

/**
 * [PartyStateStore]: the party's state (wallet keys, guard, seq, setup messages) in the vault only, with
 * [SignalsStateStore]'s fail-closed rules: missing is a fresh party; present but undecryptable, unparseable,
 * deep, not canonical, with a malformed release (an attempt out of 1..MAX_ATTEMPT + 1 too), or for another channel is
 * `bad-record`, never a fresh party.
 */
class PartyStateStoreTest {
    private class FakeVault : SignalsVault {
        val values = mutableMapOf<String, String?>()
        override fun read(key: String): String? = values[key]
        override fun contains(key: String): Boolean = values.containsKey(key)
        override fun write(key: String, value: String) {
            values[key] = value
        }
    }

    private val vectors = Json.parseToJsonElement(
        PartyStateStoreTest::class.java.classLoader!!.getResourceAsStream("party-vectors.json")!!.bufferedReader().use { it.readText() },
    ).jsonObject
    private val channel = vectors.getValue("channel").jsonPrimitive.content
    private val otherChannel = vectors.getValue("otherChannel").jsonPrimitive.content

    /** Every state the web's parties saved in the vectors (all roles, every step). */
    private val webStates: List<String> = vectors.getValue("traces").jsonArray.flatMap { t ->
        t.jsonObject.getValue("roles").jsonObject.values.flatMap { r ->
            r.jsonObject.getValue("steps").jsonArray.flatMap { s ->
                s.jsonObject.getValue("events").jsonArray.map { it.jsonObject }.filter { it.getValue("kind").jsonPrimitive.content == "save" && it.containsKey("state") }.map { it.getValue("state").jsonPrimitive.content }
            }
        }
    }

    private fun badRecord(block: suspend () -> Unit) = runBlocking {
        try {
            block()
            fail("expected bad-record")
        } catch (e: LocalEscrowException) {
            assertEquals(LocalEscrowException.BAD_RECORD, e.code)
        }
    }

    @Test
    fun everyWebStateRoundTripsByteForByte() {
        assert(webStates.size > 200)
        for (w in webStates) assertEquals(w, PartyState.fromWire(w, channel).toWire())
    }

    @Test
    fun missingIsFreshAndASavedStateLoadsBack() = runBlocking {
        val vault = FakeVault()
        val store = PartyStateStore(vault, channel)
        assertNull(store.load())
        store.save(webStates.last())
        assertEquals(webStates.last(), store.load())
        assertEquals(setOf(PartyStateStore.KEY_PREFIX + channel), vault.values.keys)
    }

    @Test
    fun presentButUndecryptableIsBadRecordNeverFresh() = badRecord {
        val vault = FakeVault()
        vault.values[PartyStateStore.KEY_PREFIX + channel] = null // read() null, contains() true: a bad GCM tag
        PartyStateStore(vault, channel).load()
    }

    private fun stored(text: String) = PartyStateStore(FakeVault().also { it.values[PartyStateStore.KEY_PREFIX + channel] = text }, channel)

    @Test
    fun garbageIsBadRecord() = badRecord { stored("not json").load() }

    @Test
    fun deepTextIsBadRecordBeforeAnyParse() = badRecord { stored("[".repeat(200_000) + "]".repeat(200_000)).load() }

    @Test
    fun nonCanonicalTextIsBadRecord() = badRecord { stored(" " + webStates.first()).load() }

    @Test
    fun aStateWithAnEmptyReleaseIsBadRecord() = badRecord { stored(webStates.first().replace("\"release\":null", "\"release\":{}")).load() }

    private val withRelease: String get() = webStates.first { it.contains("\"attempt\":1,") && it.contains("\"phase\":\"export\"") }

    @Test
    fun aReleaseAttemptOutOfRangeIsBadRecord() {
        for (n in listOf(0, PartySchema.MAX_ATTEMPT + 2)) badRecord { stored(withRelease.replaceFirst("\"attempt\":1,", "\"attempt\":$n,")).load() }
        // The last attempt the web can save (one past the cap: exhausted) still loads.
        val last = withRelease.replaceFirst("\"attempt\":1,", "\"attempt\":${PartySchema.MAX_ATTEMPT + 1},")
        assertEquals(last, runBlocking { stored(last).load() })
    }

    @Test
    fun aStateForAnotherChannelIsBadRecord() = badRecord {
        PartyStateStore(FakeVault().also { it.values[PartyStateStore.KEY_PREFIX + otherChannel] = webStates.first() }, otherChannel).load()
    }

    @Test
    fun aStateWithAnUnknownFieldIsBadRecord() = badRecord { stored(webStates.first().replace("\"release\":null", "\"release\":null,\"x\":1")).load() }

    @Test
    fun theChannelMustBeAChannel() {
        try {
            PartyStateStore(FakeVault(), "not a channel")
            fail()
        } catch (_: IllegalArgumentException) {
        }
        assert(ChatProtocolV2.isValidTrade(channel))
    }
}
