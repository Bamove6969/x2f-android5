package com.x2f.demo

import com.x2f.demo.core.network.AccountMeDto
import com.x2f.demo.core.network.ApiErrorBody
import com.x2f.demo.core.network.X2fApiEndpoints
import com.x2f.demo.core.network.X2fApiError
import com.x2f.demo.core.network.X2fApiException
import com.x2f.demo.core.network.X2fCookieJar
import com.x2f.demo.core.network.X2fSite
import com.x2f.demo.core.state.BADGE_SET
import com.x2f.demo.core.state.BadgeCopy
import com.x2f.demo.core.state.BadgeLevel
import com.x2f.demo.core.state.BadgeSettings
import com.x2f.demo.core.state.BadgeSettingsApi
import com.x2f.demo.core.state.BadgeSettingsFlow
import com.x2f.demo.core.state.BadgeTone
import com.x2f.demo.core.state.BlockUi
import com.x2f.demo.core.state.BlockedApi
import com.x2f.demo.core.state.BlockedEntry
import com.x2f.demo.core.state.EarnedBadge
import com.x2f.demo.core.state.KIT_GLYPHS
import com.x2f.demo.core.state.NOTE_MAX
import com.x2f.demo.core.state.NO_NOTES
import com.x2f.demo.core.state.NotesAccess
import com.x2f.demo.core.state.NotesCantDo
import com.x2f.demo.core.state.NotesCopy
import com.x2f.demo.core.state.NotesLoad
import com.x2f.demo.core.state.ProfileBlockFlow
import com.x2f.demo.core.state.PublicRecordFlow
import com.x2f.demo.core.state.PublicRecordLoad
import com.x2f.demo.core.state.RecordApi
import com.x2f.demo.core.state.RecordCopy
import com.x2f.demo.core.state.RecordExportFlow
import com.x2f.demo.core.state.TraderNote
import com.x2f.demo.core.state.TraderNotesApi
import com.x2f.demo.core.state.TraderNotesFlow
import com.x2f.demo.core.state.asBadgeSettingsApi
import com.x2f.demo.core.state.asRecordApi
import com.x2f.demo.core.state.asTraderNotesApi
import com.x2f.demo.core.state.badgeFromApi
import com.x2f.demo.core.state.badgesFromApi
import com.x2f.demo.core.state.chipLabel
import com.x2f.demo.core.state.moreBadgesLabel
import com.x2f.demo.core.state.notesAccessOf
import com.x2f.demo.core.state.notesCantDoOf
import com.x2f.demo.core.state.notesCantDoText
import com.x2f.demo.core.state.notesCantDoTitle
import com.x2f.demo.core.state.parseBadgeSettings
import com.x2f.demo.core.state.parseNote
import com.x2f.demo.core.state.parseNotes
import com.x2f.demo.core.state.svgPathData
import io.ktor.client.engine.mock.MockEngine
import io.ktor.client.engine.mock.respond
import io.ktor.http.HttpHeaders
import io.ktor.http.HttpStatusCode
import io.ktor.http.headersOf
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test
import java.util.Collections

/** The live profile's badges, Block, private notes and signed record (ProfileExtras.kt), against the web. */
class ProfileExtrasTest {
    @get:org.junit.Rule
    val timeout: org.junit.rules.Timeout = org.junit.rules.Timeout.seconds(30)

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Unconfined)

    private fun refusal(status: Int, code: String, extra: Map<String, Int> = emptyMap()): X2fApiException {
        val raw = JsonObject(mapOf("error" to JsonPrimitive(code)) + extra.mapValues { JsonPrimitive(it.value) })
        val body = ApiErrorBody(error = code, raw = raw)
        return X2fApiException(status, X2fApiError.from(body, null), body, "POST", "/v1/x")
    }

    private fun slowDown(s: Long): X2fApiException {
        val body = ApiErrorBody(error = "slow-down", retryAfterSeconds = s)
        return X2fApiException(429, X2fApiError.from(body, null), body, "GET", "/v1/account/record")
    }

    private fun <T> expectFailure(block: () -> T) {
        try {
            block()
        } catch (_: IllegalArgumentException) {
            return
        }
        fail("expected a parse failure")
    }

    // ── badges ────────────────────────────────────────────────

    @Test
    fun theCatalogueIdsMapToTheKit_withTheCatalogueWordsAndAFullStop() {
        assertEquals("Trusted badge: 200+ trades and 98%+ positive.", chipLabel(badgeFromApi("trusted")!!))
        assertEquals("veteran3", badgeFromApi("veteran-3")!!.key)
        assertEquals("Veteran · 3 years", badgeFromApi("veteran-3")!!.name)
        assertEquals("veteran", badgeFromApi("veteran-1")!!.glyph)
        assertEquals("hw", badgeFromApi("security-key")!!.key)
        assertEquals("clean", badgeFromApi("clean-record")!!.key)
        assertEquals(BadgeTone.CAUTION, badgeFromApi("fast")!!.tone)
        assertEquals(BadgeTone.INK_MUTED, badgeFromApi("new")!!.tone)
        val k = badgeFromApi("trades-1000")!!
        assertEquals("1k", k.num)
        assertEquals("1,000", k.num40)
        assertEquals("1,000 trades", k.name)
        assertNull(k.glyph)
        assertNull("the kit key is not an API id", badgeFromApi("m10"))
        assertNull(badgeFromApi("hw"))
        assertEquals(listOf("trusted", "m50"), badgesFromApi(listOf("trusted", "nope", "trades-50")).map { it.key })
        assertEquals("1 more badge", moreBadgesLabel(1))
        assertEquals("3 more badges", moreBadgesLabel(3))
        // Every glyph a badge names exists.
        BADGE_SET.values.mapNotNull { it.glyph }.forEach { assertTrue(it, it in KIT_GLYPHS) }
    }

    @Test
    fun packedArcFlagsAreSpacedOut_soTheGlyphsDrawAsOnTheWeb() {
        assertEquals("M 3 12 a 9 9 0 1 0 18 0 a 9 9 0 1 0 -18 0", svgPathData("M3 12a9 9 0 1018 0a9 9 0 10-18 0"))
        assertEquals("A 1.5 1.5 0 0 1 16 4", svgPathData("A1.5 1.5 0 0116 4"))
        assertEquals("M 6 9 l 6 6 6 -6", svgPathData("M6 9l6 6 6-6"))
        assertEquals("h .5 v -1.5", svgPathData("h.5v-1.5"))
        // Every kit glyph reads through.
        KIT_GLYPHS.values.forEach { svgPathData(it) }
        expectFailure { svgPathData("a9 9 0 2 0 1 1") }
    }

    private val settingsJson = """{"earned":[{"id":"trusted","level":"featured"},{"id":"new","level":"featured"},{"id":"fast","level":"hover"}],
        "featured":["new","trusted"],"more":["fast","weird"],"nextMilestones":[{"label":"100 trades","have":62,"need":100}]}"""

    @Test
    fun badgeSettingsParseStrictly() {
        val s = parseBadgeSettings(Json.parseToJsonElement(settingsJson))
        assertEquals(EarnedBadge("fast", BadgeLevel.HOVER), s.earned[2])
        assertEquals(100.0, s.nextMilestones.single().need, 0.0)
        assertNull(s.notice)
        assertEquals("62 / 100", BadgeCopy.progress(62.0, 100.0))
        listOf(
            """{"earned":[{"id":"x","level":"shown"}],"featured":[],"more":[],"nextMilestones":[]}""",
            """{"earned":[],"featured":[1],"more":[],"nextMilestones":[]}""",
            """{"earned":[],"featured":[],"more":[],"nextMilestones":[{"label":"a","have":"1","need":2}]}""",
            """{"earned":[],"featured":[],"more":[]}""",
            """[]""",
        ).forEach { j -> expectFailure { parseBadgeSettings(Json.parseToJsonElement(j)) } }
        val withNotice = """{"earned":[],"featured":[],"more":[],"nextMilestones":[],"notice":"Only 2 featured."}"""
        assertEquals("Only 2 featured.", parseBadgeSettings(Json.parseToJsonElement(withNotice), withNotice = true).notice)
        expectFailure { parseBadgeSettings(Json.parseToJsonElement(withNotice.replace("\"Only 2 featured.\"", "3")), withNotice = true) }
    }

    private class FakeBadges(val first: BadgeSettings) : BadgeSettingsApi {
        val chosen = Collections.synchronizedList(mutableListOf<String>())
        var gate: CompletableDeferred<Unit>? = null
        var fail = false
        override suspend fun load() = first
        override suspend fun choose(id: String, level: BadgeLevel): BadgeSettings {
            synchronized(chosen) { chosen += "$id=${level.wire}" }
            gate?.await()
            if (fail) throw refusalOf()
            return first.copy(earned = first.earned.map { if (it.id == id) it.copy(level = level) else it }, notice = "moved")
        }
        private fun refusalOf() = IllegalStateException("boom")
    }

    @Test
    fun aBadgeChoiceIsOneAtATime_neverForNew_andNeverToTheSameLevel() {
        val api = FakeBadges(parseBadgeSettings(Json.parseToJsonElement(settingsJson)))
        val flow = BadgeSettingsFlow(api, scope)
        flow.choose("trusted", BadgeLevel.HIDDEN)
        assertTrue("nothing before the settings load", synchronized(api.chosen) { api.chosen.isEmpty() })
        flow.start()
        assertEquals(listOf("new", "trusted", "fast"), flow.state.value.shown.map { it.key })
        assertEquals(2, flow.state.value.featuredDrawn)
        assertFalse(flow.choosable("new"))
        flow.choose("new", BadgeLevel.HIDDEN)
        flow.choose("trusted", BadgeLevel.FEATURED)
        flow.choose("nope", BadgeLevel.HIDDEN)
        assertTrue(synchronized(api.chosen) { api.chosen.isEmpty() })
        val gate = CompletableDeferred<Unit>()
        api.gate = gate
        flow.choose("trusted", BadgeLevel.HIDDEN)
        assertEquals("trusted", flow.state.value.busy)
        flow.choose("fast", BadgeLevel.FEATURED)
        gate.complete(Unit)
        assertEquals(listOf("trusted=hidden"), synchronized(api.chosen) { api.chosen.toList() })
        assertNull(flow.state.value.busy)
        assertEquals("moved", flow.state.value.notice)
        assertEquals(BadgeLevel.HIDDEN, flow.state.value.settings!!.earned.first { it.id == "trusted" }.level)
        api.gate = null
        api.fail = true
        flow.choose("fast", BadgeLevel.FEATURED)
        assertEquals(BadgeCopy.FAILED, flow.state.value.error)
        assertNull(flow.state.value.busy)
    }

    @Test
    fun aFailedBadgeLoadSaysSo() {
        val flow = BadgeSettingsFlow(
            object : BadgeSettingsApi {
                override suspend fun load(): BadgeSettings = throw refusal(500, "server")
                override suspend fun choose(id: String, level: BadgeLevel): BadgeSettings = throw AssertionError("no choice")
            },
            scope,
        )
        flow.start()
        assertEquals(BadgeCopy.LOAD_FAILED, flow.state.value.error)
        assertNull(flow.state.value.settings)
    }

    // ── Block on a profile ───────────────────────────────────

    private class FakeBlocked : BlockedApi {
        val calls = Collections.synchronizedList(mutableListOf<String>())
        var gate: CompletableDeferred<Unit>? = null
        var blockFails: Throwable? = null
        var noteFails = false
        override suspend fun list(): List<BlockedEntry> = emptyList()
        override suspend fun block(tradeTag: String) {
            synchronized(calls) { calls += "block $tradeTag" }
            gate?.await()
            blockFails?.let { throw it }
        }
        override suspend fun unblock(tradeTag: String) = Unit
        override suspend fun setNote(tradeTag: String, text: String): String? {
            synchronized(calls) { calls += "note $tradeTag $text" }
            if (noteFails) throw IllegalStateException("note")
            return text
        }
    }

    @Test
    fun blockAsksFirst_blocksOnce_andSavesTheNoteAfter() {
        val api = FakeBlocked()
        val flow = ProfileBlockFlow("sam", api, scope)
        flow.block("x")
        assertTrue("no block before the question", synchronized(api.calls) { api.calls.isEmpty() })
        flow.ask()
        val gate = CompletableDeferred<Unit>()
        api.gate = gate
        flow.block("rude")
        assertEquals(BlockUi.Busy, flow.state.value)
        flow.cancel()
        flow.block("rude")
        assertEquals(BlockUi.Busy, flow.state.value)
        gate.complete(Unit)
        assertEquals(listOf("block sam", "note sam rude"), synchronized(api.calls) { api.calls.toList() })
        assertEquals(BlockUi.Done(false), flow.state.value)
        flow.ask()
        assertEquals(BlockUi.Done(false), flow.state.value)
    }

    @Test
    fun aBlankNoteIsNotSent_aFailedNoteLeavesTheBlock_andRefusalsOpenCantDo() {
        val api = FakeBlocked()
        ProfileBlockFlow("sam", api, scope).apply { ask(); block("  ") }
        assertEquals(listOf("block sam"), synchronized(api.calls) { api.calls.toList() })
        api.noteFails = true
        val f = ProfileBlockFlow("sam", api, scope).apply { ask(); block("n") }
        assertEquals(BlockUi.Done(true), f.state.value)
        api.blockFails = refusal(404, "not-found")
        val r = ProfileBlockFlow("gone", api, scope).apply { ask(); block("") }
        assertEquals(BlockUi.Refused, r.state.value)
        r.refusedClosed()
        assertEquals(BlockUi.Idle, r.state.value)
        api.blockFails = IllegalStateException("network")
        val n = ProfileBlockFlow("sam", api, scope).apply { ask(); block("") }
        assertEquals(BlockUi.Failed, n.state.value)
    }

    // ── notes ────────────────────────────────────────────────

    @Test
    fun notesAccessFollowsTheSession() {
        assertEquals(NO_NOTES, notesAccessOf(null))
        assertEquals(NO_NOTES, notesAccessOf(AccountMeDto(tradeTag = "staff", kind = "staff")))
        assertEquals(NotesAccess(view = true, add = true, remove = true), notesAccessOf(AccountMeDto(tradeTag = "me")))
        assertEquals(NotesAccess(view = true, add = true, remove = true), notesAccessOf(AccountMeDto(tradeTag = "me", member = JsonNull)))
        val member = buildJsonObject { put("abilities", buildJsonArray { add(JsonPrimitive("notes-view")) }) }
        assertEquals(NotesAccess(view = true, add = false, remove = false), notesAccessOf(AccountMeDto(tradeTag = "me", member = member)))
        val adder = buildJsonObject { put("abilities", buildJsonArray { add(JsonPrimitive("notes-add")); add(JsonPrimitive("notes-view")) }) }
        assertEquals("a member never deletes", NotesAccess(view = true, add = true, remove = false), notesAccessOf(AccountMeDto(tradeTag = "me", member = adder)))
        assertEquals("an older API without boxes: none", NotesAccess(false, false, false), notesAccessOf(AccountMeDto(tradeTag = "me", member = buildJsonObject { put("role", "x") })))
        assertEquals(NO_NOTES, notesAccessOf(AccountMeDto(tradeTag = "me", member = JsonPrimitive("odd"))))
    }

    private val noteJson = """{"id":"n1","text":"pays fast","by":"ana","byLead":false,"at":"2026-11-02T10:00:00Z"}"""

    @Test
    fun notesParseStrictly() {
        assertEquals(TraderNote("n1", "pays fast", "ana", false, "2026-11-02T10:00:00Z"), parseNote(Json.parseToJsonElement(noteJson)))
        assertNull(parseNote(Json.parseToJsonElement(noteJson.replace("\"ana\"", "null"))).by)
        expectFailure { parseNote(Json.parseToJsonElement(noteJson.replace("\"ana\"", "3"))) }
        expectFailure { parseNote(Json.parseToJsonElement(noteJson.replace("false", "\"no\""))) }
        expectFailure { parseNotes(Json.parseToJsonElement("""{"notes":[]}""")) }
        assertEquals(2, parseNotes(Json.parseToJsonElement("[$noteJson,$noteJson]")).size)
        assertTrue(NotesCopy.by(null, true, "2026-11-02T10:00:00Z").startsWith("Account owner · "))
        assertTrue(NotesCopy.by(null, false, "2026-11-02T10:00:00Z").startsWith("A former member · "))
    }

    @Test
    fun notesCantDoCarriesTheCap() {
        assertEquals(NotesCantDo("too-many-notes", 200), notesCantDoOf(refusal(409, "too-many-notes", mapOf("max" to 200))))
        assertEquals(NotesCantDo("owner-only", null), notesCantDoOf(refusal(403, "owner-only")))
        assertNull(notesCantDoOf(refusal(500, "server")))
        assertNull(notesCantDoOf(IllegalStateException()))
        assertTrue(notesCantDoText("too-many-notes", 200).startsWith("Your account has 200 notes"))
        assertEquals("Only the owner can do this", notesCantDoTitle("owner-only"))
        assertEquals("This note can't be saved", notesCantDoTitle("too-many-notes"))
    }

    private class FakeNotes(var notes: List<TraderNote> = emptyList()) : TraderNotesApi {
        val calls = Collections.synchronizedList(mutableListOf<String>())
        var gate: CompletableDeferred<Unit>? = null
        var fail: Throwable? = null
        override suspend fun list(tradeTag: String): List<TraderNote> {
            synchronized(calls) { calls += "list $tradeTag" }
            fail?.let { throw it }
            return notes
        }
        override suspend fun add(about: String, text: String): TraderNote {
            synchronized(calls) { calls += "add $about $text" }
            gate?.await()
            fail?.let { throw it }
            return TraderNote("n${calls.size}", text, null, true, "2026-11-02T10:00:00Z")
        }
        override suspend fun delete(id: String) {
            synchronized(calls) { calls += "delete $id" }
            gate?.await()
            fail?.let { throw it }
        }
    }

    private val owner = NotesAccess(view = true, add = true, remove = true)
    private val old = TraderNote("n0", "old", "ana", false, "2026-10-01T10:00:00Z")

    @Test
    fun nothingIsReadUntilThePanelOpens_andEachOpenReadsAgain() {
        val api = FakeNotes(listOf(old))
        val flow = TraderNotesFlow("sam", owner, api, scope)
        assertTrue(synchronized(api.calls) { api.calls.isEmpty() })
        flow.toggle()
        assertEquals(NotesLoad.Ok(listOf(old)), flow.state.value.load)
        flow.toggle()
        assertFalse(flow.state.value.open)
        flow.toggle()
        assertEquals(listOf("list sam", "list sam"), synchronized(api.calls) { api.calls.toList() })
        val addOnly = TraderNotesFlow("sam", NotesAccess(view = false, add = true, remove = false), api, scope)
        addOnly.toggle()
        addOnly.reload()
        assertEquals("add-only never reads", 2, synchronized(api.calls) { api.calls.size })
        assertTrue(addOnly.shown)
        assertFalse(TraderNotesFlow("sam", NO_NOTES, api, scope).shown)
    }

    @Test
    fun aFailedReadOffersRetry_andACantDoReadOpensThePopup() {
        val api = FakeNotes(listOf(old))
        api.fail = refusal(500, "server")
        val flow = TraderNotesFlow("sam", owner, api, scope)
        flow.toggle()
        assertEquals(NotesLoad.Failed, flow.state.value.load)
        assertNull(flow.state.value.cantDo)
        api.fail = null
        flow.reload()
        assertEquals(NotesLoad.Ok(listOf(old)), flow.state.value.load)
        api.fail = refusal(403, "forbidden")
        flow.reload()
        assertEquals(NotesCantDo("forbidden"), flow.state.value.cantDo)
        flow.cantDoClosed()
        assertNull(flow.state.value.cantDo)
    }

    @Test
    fun saveChecksTheText_writesOnce_andPutsTheNoteFirst() {
        val api = FakeNotes(listOf(old))
        val flow = TraderNotesFlow("sam", owner, api, scope)
        flow.toggle()
        flow.setText("   ")
        flow.save()
        assertEquals(NotesCopy.EMPTY, flow.state.value.error)
        flow.setText("x".repeat(NOTE_MAX + 5))
        assertEquals(NOTE_MAX, flow.state.value.text.length)
        // The box caps UTF-16 units like the web's maxLength (an even cap never splits a pair).
        flow.setText("😀".repeat(NOTE_MAX + 1))
        assertEquals(NOTE_MAX, flow.state.value.text.length)
        val gate = CompletableDeferred<Unit>()
        api.gate = gate
        flow.setText("  pays fast ")
        flow.save()
        assertTrue(flow.state.value.busy)
        flow.save()
        gate.complete(Unit)
        assertEquals(listOf("list sam", "add sam pays fast"), synchronized(api.calls) { api.calls.toList() })
        val s = flow.state.value
        assertEquals(NotesCopy.SAVED, s.said)
        assertEquals("", s.text)
        assertEquals(listOf("pays fast", "old"), (s.load as NotesLoad.Ok).notes.map { it.text })
        assertFalse(s.busy)
    }

    @Test
    fun aRefusedSaveOpensCantDo_andAFailedOneSaysSo() {
        val api = FakeNotes()
        val flow = TraderNotesFlow("sam", owner, api, scope)
        flow.toggle()
        api.fail = refusal(409, "too-many-notes", mapOf("max" to 500))
        flow.setText("a")
        flow.save()
        assertEquals(NotesCantDo("too-many-notes", 500), flow.state.value.cantDo)
        assertNull(flow.state.value.error)
        assertFalse(flow.state.value.busy)
        api.fail = IllegalStateException("network")
        flow.save()
        assertEquals(NotesCopy.SAVE_FAILED, flow.state.value.error)
        val viewOnly = TraderNotesFlow("sam", NotesAccess(view = true, add = false, remove = false), api, scope)
        viewOnly.setText("b")
        viewOnly.save()
        assertEquals("view-only never adds", 2, synchronized(api.calls) { api.calls.count { it.startsWith("add") } })
    }

    @Test
    fun onlyTheOwnerDeletes_andOnlyTheNoteAskedAbout() {
        val api = FakeNotes(listOf(old, old.copy(id = "n9")))
        val member = TraderNotesFlow("sam", NotesAccess(view = true, add = true, remove = false), api, scope)
        member.toggle()
        member.askDelete("n0")
        assertNull(member.state.value.asking)
        member.delete("n0")
        val flow = TraderNotesFlow("sam", owner, api, scope)
        flow.toggle()
        flow.delete("n0")
        assertTrue("no delete without asking", synchronized(api.calls) { api.calls.none { it.startsWith("delete") } })
        flow.askDelete("n0")
        flow.delete("n9")
        assertTrue(synchronized(api.calls) { api.calls.none { it.startsWith("delete") } })
        flow.keep()
        assertNull(flow.state.value.asking)
        flow.askDelete("n0")
        val gate = CompletableDeferred<Unit>()
        api.gate = gate
        flow.delete("n0")
        flow.delete("n0")
        gate.complete(Unit)
        assertEquals(listOf("delete n0"), synchronized(api.calls) { api.calls.filter { it.startsWith("delete") } })
        val s = flow.state.value
        assertEquals(NotesCopy.DELETED, s.said)
        assertNull(s.asking)
        assertEquals(listOf("n9"), (s.load as NotesLoad.Ok).notes.map { it.id })
        api.gate = null
        api.fail = refusal(403, "owner-only")
        flow.askDelete("n9")
        flow.delete("n9")
        assertEquals(NotesCantDo("owner-only"), flow.state.value.cantDo)
        assertEquals("the question stays after a refusal", "n9", flow.state.value.asking)
    }

    @Test
    fun deleteRefusesWithoutRemove_evenWithTheQuestionOpen() {
        // #72 review: askDelete also guards this, so check delete's own gate with the question already open.
        val api = FakeNotes(listOf(old))
        val member = TraderNotesFlow("sam", NotesAccess(view = true, add = true, remove = false), api, scope)
        member.toggle()
        member.seed(member.state.value.copy(asking = "n0"))
        member.delete("n0")
        assertTrue(synchronized(api.calls) { api.calls.none { it.startsWith("delete") } })
        assertFalse(member.state.value.busy)
        assertEquals(listOf("n0"), (member.state.value.load as NotesLoad.Ok).notes.map { it.id })
    }

    // ── the signed record ───────────────────────────────────

    private class FakeRecord : RecordApi {
        val calls = Collections.synchronizedList(mutableListOf<String>())
        var gate: CompletableDeferred<Unit>? = null
        var fail: Throwable? = null
        var public = false
        override suspend fun myRecord(withPgp: Boolean): String {
            synchronized(calls) { calls += "record pgp=$withPgp" }
            gate?.await()
            fail?.let { throw it }
            return "-----BEGIN PGP SIGNED MESSAGE-----"
        }
        override suspend fun setPublic(on: Boolean): Boolean {
            synchronized(calls) { calls += "public $on" }
            fail?.let { throw it }
            public = on
            return on
        }
        override suspend fun publicRecord(name: String): String {
            fail?.let { throw it }
            return "signed $name"
        }
        override suspend fun isPublic(myName: String): Boolean {
            synchronized(calls) { calls += "is $myName" }
            return public
        }
    }

    @Test
    fun theRecordIsMadeOnce_atATime_withPgpOnlyWhenTicked() {
        val api = FakeRecord()
        val flow = RecordExportFlow("me", api, scope)
        flow.start()
        assertEquals(false, flow.state.value.shown)
        val gate = CompletableDeferred<Unit>()
        api.gate = gate
        flow.make()
        flow.make()
        gate.complete(Unit)
        flow.setWithPgp(true)
        api.gate = null
        flow.make()
        assertEquals(listOf("is me", "record pgp=false", "record pgp=true"), synchronized(api.calls) { api.calls.toList() })
        assertEquals("-----BEGIN PGP SIGNED MESSAGE-----", flow.state.value.text)
        api.fail = slowDown(42)
        flow.make()
        assertEquals("You can make a new record in 42 s.", flow.state.value.error)
        assertFalse(flow.state.value.busy)
        api.fail = refusal(500, "server")
        flow.make()
        assertEquals(RecordCopy.FAILED, flow.state.value.error)
    }

    @Test
    fun showOnProfileWaitsForTheRead_andFlipsWhatTheServerHas() {
        val api = FakeRecord()
        val unread = RecordExportFlow(null, api, scope)
        unread.start()
        unread.toggleShown()
        assertTrue("unknown: the switch does nothing", synchronized(api.calls) { api.calls.isEmpty() })
        val flow = RecordExportFlow("me", api, scope)
        flow.start()
        flow.toggleShown()
        assertEquals(true, flow.state.value.shown)
        flow.toggleShown()
        assertEquals(false, flow.state.value.shown)
        assertEquals(listOf("is me", "public true", "public false"), synchronized(api.calls) { api.calls.toList() })
        api.fail = IllegalStateException()
        flow.toggleShown()
        assertEquals(false, flow.state.value.shown)
        assertEquals(RecordCopy.FAILED, flow.state.value.error)
    }

    @Test
    fun aPublicRecordIsShownAsSigned_andAnyFailureIsMissing() {
        val api = FakeRecord()
        val ok = PublicRecordFlow("sam", api, scope).apply { start() }
        assertEquals(PublicRecordLoad.Ok("signed sam"), ok.state.value)
        api.fail = refusal(404, "not-found")
        val gone = PublicRecordFlow("sam", api, scope).apply { start() }
        assertEquals(PublicRecordLoad.Missing, gone.state.value)
        assertEquals("sam’s signed record", RecordCopy.publicTitle("sam"))
        assertEquals("x2f-reputation-2026-12-04.txt", RecordCopy.fileName("2026-12-04"))
    }

    // ── the wire ────────────────────────────────────────────

    @Test
    fun theEndpointsSendWhatTheWebSends() = runBlocking {
        val posts = Collections.synchronizedList(mutableListOf<String>())
        val endpoints = X2fApiEndpoints(
            trader = X2fSite(baseUrlProvider = { "https://x2f.example" }),
            engine = MockEngine { req ->
                val body = (req.body as? io.ktor.http.content.TextContent)?.text ?: ""
                posts += "${req.method.value} ${req.url.encodedPath}${req.url.encodedQuery.let { if (it.isEmpty()) "" else "?$it" }} $body"
                val (status, text) = when (req.url.encodedPath) {
                    "/v1/account/badges" -> HttpStatusCode.OK to """{"earned":[],"featured":[],"more":[],"nextMilestones":[],"notice":null}"""
                    "/v1/account/notes/sam%20x" -> HttpStatusCode.OK to "[$noteJson]"
                    "/v1/account/notes" -> HttpStatusCode.Created to noteJson
                    "/v1/account/notes/n1" -> HttpStatusCode.NoContent to ""
                    "/v1/account/record" -> HttpStatusCode.OK to """{"text":"signed"}"""
                    "/v1/account/record/public" -> HttpStatusCode.OK to """{"on":true}"""
                    "/v1/traders/sam/record" -> HttpStatusCode.OK to """{"text":"theirs"}"""
                    else -> HttpStatusCode.NotFound to """{"error":"not-found"}"""
                }
                respond(text, status, headersOf(HttpHeaders.ContentType, "application/json"))
            },
            cookies = X2fCookieJar(),
        )
        val badges = endpoints.asBadgeSettingsApi()
        badges.load()
        assertNull(badges.choose("trusted", BadgeLevel.HOVER).notice)
        val notes = endpoints.asTraderNotesApi()
        assertEquals("n1", notes.list("sam x").single().id)
        assertEquals("pays fast", notes.add("sam", "pays fast").text)
        notes.delete("n1")
        val record = endpoints.asRecordApi()
        assertEquals("signed", record.myRecord(false))
        assertEquals("signed", record.myRecord(true))
        assertTrue(record.setPublic(true))
        assertEquals("theirs", record.publicRecord("sam"))
        val lines = synchronized(posts) { posts.toList() }
        assertEquals("GET /v1/account/badges ", lines[0])
        assertTrue(lines[1], lines[1].startsWith("PUT /v1/account/badges "))
        assertEquals(Json.parseToJsonElement("""{"id":"trusted","level":"hover"}"""), Json.parseToJsonElement(lines[1].removePrefix("PUT /v1/account/badges ")))
        assertEquals("GET /v1/account/notes/sam%20x ", lines[2])
        assertEquals(Json.parseToJsonElement("""{"about":"sam","text":"pays fast"}"""), Json.parseToJsonElement(lines[3].removePrefix("POST /v1/account/notes ")))
        assertEquals("DELETE /v1/account/notes/n1 ", lines[4])
        assertEquals("GET /v1/account/record ", lines[5])
        assertEquals("GET /v1/account/record?pgp=1 ", lines[6])
        assertEquals(Json.parseToJsonElement("""{"on":true}"""), Json.parseToJsonElement(lines[7].removePrefix("PUT /v1/account/record/public ")))
        assertEquals("GET /v1/traders/sam/record ", lines[8])
    }
}
