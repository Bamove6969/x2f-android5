package com.x2f.demo.core.state

import com.x2f.demo.core.network.AccountMeDto
import com.x2f.demo.core.network.X2fApiEndpoints
import com.x2f.demo.core.network.X2fApiError
import com.x2f.demo.core.network.X2fApiException
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.doubleOrNull

/*
 * The live profile's other parts (web Profile.tsx): the badge chips (ui/Badges.tsx, ui/kitGlyphs.tsx), Settings → Your
 * badges (profile/BadgeSettings.tsx), "Block <name>" (settings/BlockAction.tsx), the private notes on a trader
 * (settings/TraderNotes.tsx, teamApi.ts, session/member.ts) and the signed record (profile/Record.tsx).
 */

// ── badges (ui/Badges.tsx, @x2f/reputation BADGES) ──────────────

/** Badges.tsx `BadgeTone`: reputation escrow, speed caution, security and milestones ink, New ink-muted. */
enum class BadgeTone { ESCROW, CAUTION, INK, INK_MUTED }

/** Badges.tsx `BadgeDef`: a stroke [glyph] (a [KIT_GLYPHS] name), or for milestones the number drawn in mono. */
data class BadgeDef(
    val key: String,
    val name: String,
    val tone: BadgeTone,
    val meaning: String,
    val glyph: String? = null,
    val num: String? = null,
    /** The number at the 40 px size, when it differs ("1,000" for "1k"). */
    val num40: String? = null,
)

/** @x2f/reputation `BADGES[id]`: the label and the meaning (without its full stop). */
private val REP_BADGES: Map<String, Pair<String, String>> = buildMap {
    put("new", "New" to "New to X2F, still on starter limits")
    listOf(10, 50, 100, 500, 1000).forEach { n ->
        val t = "%,d".format(java.util.Locale.US, n)
        put("trades-$n", "$t trades" to "Completed $t trades")
    }
    put("veteran-1", "Veteran" to "Trading on X2F for 1+ year")
    put("veteran-3", "Veteran · 3 years" to "Trading on X2F for 3+ years")
    put("veteran-5", "Veteran · 5 years" to "Trading on X2F for 5+ years")
    put("trusted", "Trusted" to "200+ trades and 98%+ positive")
    put("fast", "Fast" to "Paid in under half the time allowed, 30+ times")
    put("clean-record", "Clean record" to "100 trades with no lost disputes")
    put("pgp", "PGP verified" to "Signs in with a verified PGP key")
    put("security-key", "Security key verified" to "Protects the account with a hardware key")
}

private fun kit(key: String, id: String, tone: BadgeTone, glyph: String? = null, num: String? = null, num40: String? = null): BadgeDef {
    val (name, meaning) = REP_BADGES.getValue(id)
    // The kit's sentence: the catalogue meaning with a full stop.
    return BadgeDef(key, name, tone, "$meaning.", glyph, num, num40)
}

/** Badges.tsx `KIT_KEY` → `BADGE_SET`: the kit badge for each catalogue id, in the catalogue's order. */
val BADGE_SET: Map<String, BadgeDef> = linkedMapOf(
    "new" to kit("new", "new", BadgeTone.INK_MUTED, glyph = "sprout"),
    "trades-10" to kit("m10", "trades-10", BadgeTone.INK, num = "10"),
    "trades-50" to kit("m50", "trades-50", BadgeTone.INK, num = "50"),
    "trades-100" to kit("m100", "trades-100", BadgeTone.INK, num = "100"),
    "trades-500" to kit("m500", "trades-500", BadgeTone.INK, num = "500"),
    // Design ruling 8 Nov: "1k" in the 22 and 28 px seals, "1,000" at 40.
    "trades-1000" to kit("m1000", "trades-1000", BadgeTone.INK, num = "1k", num40 = "1,000"),
    "veteran-1" to kit("veteran", "veteran-1", BadgeTone.ESCROW, glyph = "veteran"),
    "veteran-3" to kit("veteran3", "veteran-3", BadgeTone.ESCROW, glyph = "veteran"),
    "veteran-5" to kit("veteran5", "veteran-5", BadgeTone.ESCROW, glyph = "veteran"),
    "trusted" to kit("trusted", "trusted", BadgeTone.ESCROW, glyph = "trusted"),
    "fast" to kit("fast", "fast", BadgeTone.CAUTION, glyph = "fast"),
    "clean-record" to kit("clean", "clean-record", BadgeTone.ESCROW, glyph = "clean"),
    "pgp" to kit("pgp", "pgp", BadgeTone.INK, glyph = "pgp"),
    "security-key" to kit("hw", "security-key", BadgeTone.INK, glyph = "hw"),
)

/** Badges.tsx `badgeFromApi`: ids the catalogue does not have are left off (null). */
fun badgeFromApi(id: String): BadgeDef? = BADGE_SET[id]

/** Badges.tsx `badgesFromApi`. */
fun badgesFromApi(ids: List<String>): List<BadgeDef> = ids.mapNotNull(::badgeFromApi)

/** Badges.tsx `chipLabel`: "Trusted badge: 200+ trades and 98%+ positive." */
fun chipLabel(b: BadgeDef): String = "${b.name} badge: ${b.meaning}"

/** Badges.tsx `FEATURED`: featured badges on a card, the rest behind "+N". */
const val FEATURED_BADGES = 2

/** Badges.tsx "+N"'s name: "3 more badges". */
fun moreBadgesLabel(n: Int): String = "$n more ${if (n == 1) "badge" else "badges"}"

/** Badges.tsx `BadgeSheet` title. */
fun badgeSheetTitle(name: String): String = "$name's badges"

/**
 * ui/kitGlyphs.tsx `D`: the kit's stroke glyphs (24 view box, round caps and joins, stroke 1.75), as the web's path
 * data. Drawn through [svgPathData], so arcs written with packed flags read the same on Android.
 */
val KIT_GLYPHS: Map<String, String> = mapOf(
    "trusted" to "M12 3l7 3v6c0 4-3 7-7 9-4-2-7-5-7-9V6zM9 12l2 2 4-4",
    "clean" to "M3 12a9 9 0 1018 0a9 9 0 10-18 0M8 12.5l2.8 2.8L16.5 9",
    "veteran" to "M7 9a5 5 0 1010 0a5 5 0 10-10 0M9 13.5L7.5 21l4.5-2.5 4.5 2.5L15 13.5",
    "fast" to "M13 2L4 14h7l-1 8 9-12h-7z",
    "pgp" to "M4 15a4 4 0 108 0a4 4 0 10-8 0M11 12l9-9M17 6l3 3",
    "hw" to "M9.5 2.5h5A1.5 1.5 0 0116 4v5a1.5 1.5 0 01-1.5 1.5h-5A1.5 1.5 0 018 9V4a1.5 1.5 0 011.5-1.5zM6.5 10.5h11V15a5.5 5.5 0 01-11 0zM12 14v2.5",
    "sprout" to "M12 21v-8M12 13c0-4 3-6 7-6 0 4-3 6-7 6zM12 15c0-3-2.5-5-6-5 0 3 2.5 5 6 5z",
    "chevron-down" to "M6 9l6 6 6-6",
)

private val SVG_NUMBER = Regex("[-+]?(?:\\d+\\.?\\d*|\\.\\d+)(?:[eE][-+]?\\d+)?")

/**
 * SVG path data with every token spaced out. An arc's two flags are single characters and may be packed against what
 * follows ("a9 9 0 1018 0" is flags 1 and 0, then x 18), which a number-greedy parser would misread.
 */
fun svgPathData(d: String): String {
    val out = mutableListOf<String>()
    var i = 0
    var cmd = ' '
    var arg = 0
    while (i < d.length) {
        val c = d[i]
        when {
            c.isWhitespace() || c == ',' -> i++
            c.isLetter() && c != 'e' && c != 'E' -> {
                cmd = c
                arg = 0
                out += c.toString()
                i++
            }
            (cmd == 'a' || cmd == 'A') && (arg % 7 == 3 || arg % 7 == 4) -> {
                require(c == '0' || c == '1') { "bad arc flag at $i" }
                out += c.toString()
                arg++
                i++
            }
            else -> {
                val m = SVG_NUMBER.find(d, i)?.takeIf { it.range.first == i } ?: throw IllegalArgumentException("bad path at $i")
                out += m.value
                arg++
                i = m.range.last + 1
            }
        }
    }
    return out.joinToString(" ")
}

// ── Settings → Your badges (BadgeSettings.tsx, profile/api.ts) ──

/** profile/api.ts `Visibility`, in the screen's order. */
enum class BadgeLevel(val wire: String, val label: String) {
    FEATURED("featured", "Featured"),
    HOVER("hover", "On hover"),
    HIDDEN("hidden", "Hidden"),
    ;

    companion object {
        fun of(wire: String?): BadgeLevel? = entries.firstOrNull { it.wire == wire }
    }
}

data class EarnedBadge(val id: String, val level: BadgeLevel)
data class Milestone(val label: String, val have: Double, val need: Double)

/** profile/api.ts `BadgeSettings`, plus `notice` from a choice. */
data class BadgeSettings(
    val earned: List<EarnedBadge>,
    val featured: List<String>,
    val more: List<String>,
    val nextMilestones: List<Milestone>,
    val notice: String? = null,
)

private fun bad(what: String): Nothing = throw IllegalArgumentException("profile: bad $what")
private fun JsonObject.s(k: String): String? = (this[k] as? JsonPrimitive)?.takeIf { it.isString }?.content
private fun JsonObject.n(k: String): Double? = (this[k] as? JsonPrimitive)?.takeIf { !it.isString }?.doubleOrNull?.takeIf { it.isFinite() }
private fun JsonObject.b(k: String): Boolean? = (this[k] as? JsonPrimitive)?.takeIf { !it.isString }?.booleanOrNull
private fun strList(e: JsonElement?, what: String): List<String> =
    (e as? JsonArray)?.map { (it as? JsonPrimitive)?.takeIf { p -> p.isString }?.content ?: bad(what) } ?: bad(what)

/** profile/api.ts `parseBadgeSettings` (and `chooseBadge`'s `notice`: a string or null when [withNotice]). */
fun parseBadgeSettings(raw: JsonElement, withNotice: Boolean = false): BadgeSettings {
    val o = raw as? JsonObject ?: bad("badge settings")
    val earned = (o["earned"] as? JsonArray ?: bad("badge settings")).map { e ->
        val r = e as? JsonObject ?: bad("earned badge")
        EarnedBadge(r.s("id") ?: bad("earned badge"), BadgeLevel.of(r.s("level")) ?: bad("earned badge"))
    }
    val featured = strList(o["featured"], "badge settings")
    val more = strList(o["more"], "badge settings")
    val next = (o["nextMilestones"] as? JsonArray ?: bad("badge settings")).map { e ->
        val m = e as? JsonObject ?: bad("milestone")
        Milestone(m.s("label") ?: bad("milestone"), m.n("have") ?: bad("milestone"), m.n("need") ?: bad("milestone"))
    }
    val notice = if (!withNotice) null else when (val v = o["notice"]) {
        is JsonNull -> null
        is JsonPrimitive -> v.takeIf { it.isString }?.content ?: bad("notice")
        else -> bad("notice")
    }
    return BadgeSettings(earned, featured, more, next, notice)
}

/** profileCopy.ts `BADGE_COPY`. */
object BadgeCopy {
    const val TITLE = "Your badges"
    const val PREVIEW = "On your offers"
    fun featuredCount(k: Int) = "Featured $k of 2"
    const val EARNED = "Earned"
    const val NEXT = "Next milestones"
    fun progress(have: Double, need: Double) = "${enNumber(have)} / ${enNumber(need)}"
    const val NEW_FIXED = "The New badge always shows while you have it and can't be hidden."
    const val NONE = "No badges earned yet. They come from your trades and your account security."
    const val FAILED = "That change didn't save. Try again."
    const val LOAD_FAILED = "Your badges couldn't be loaded. Try again."
    fun levelsLabel(name: String) = "$name: where it shows"
}

interface BadgeSettingsApi {
    suspend fun load(): BadgeSettings
    suspend fun choose(id: String, level: BadgeLevel): BadgeSettings
}

fun X2fApiEndpoints.asBadgeSettingsApi(): BadgeSettingsApi {
    val api = this
    return object : BadgeSettingsApi {
        override suspend fun load() = parseBadgeSettings(api.traders.badges())
        override suspend fun choose(id: String, level: BadgeLevel) = parseBadgeSettings(api.traders.chooseBadge(id, level.wire), withNotice = true)
    }
}

data class BadgeSettingsState(
    val settings: BadgeSettings? = null,
    val notice: String? = null,
    val error: String? = null,
    /** The badge whose choice is in flight; no other choice starts meanwhile. */
    val busy: String? = null,
) {
    /** The preview: Featured then the rest, only the badges the app knows. */
    val shown: List<BadgeDef> get() = settings?.let { badgesFromApi(it.featured + it.more) }.orEmpty()
    val featuredDrawn: Int get() = settings?.let { badgesFromApi(it.featured).size } ?: 0
}

/**
 * BadgeSettings.tsx: badges are earned, never set; the only write is a badge's visibility, one at a time, and the
 * screen shows what the server answered. New has no controls (it always shows while earned).
 */
class BadgeSettingsFlow(private val api: BadgeSettingsApi, parent: CoroutineScope) {
    private val scope = CoroutineScope(parent.coroutineContext + Job(parent.coroutineContext[Job]))
    private val _state = MutableStateFlow(BadgeSettingsState())
    val state: StateFlow<BadgeSettingsState> = _state.asStateFlow()

    fun start() {
        _state.update { it.copy(error = null) }
        scope.launch {
            try {
                val s = api.load()
                _state.update { it.copy(settings = s) }
            } catch (e: CancellationException) {
                throw e
            } catch (_: Exception) {
                _state.update { it.copy(error = BadgeCopy.LOAD_FAILED) }
            }
        }
    }

    /** Whether [id] has the level controls (BadgeSettings.tsx: none for New). */
    fun choosable(id: String): Boolean = id != "new"

    fun choose(id: String, level: BadgeLevel) {
        var go = false
        _state.update { s ->
            go = false
            val current = s.settings?.earned?.firstOrNull { it.id == id } ?: return@update s
            if (s.busy != null || current.level == level || !choosable(id)) return@update s
            go = true
            s.copy(busy = id, error = null)
        }
        if (!go) return
        scope.launch {
            try {
                val next = api.choose(id, level)
                _state.update { it.copy(settings = next, notice = next.notice, busy = null) }
            } catch (e: CancellationException) {
                throw e
            } catch (_: Exception) {
                _state.update { it.copy(error = BadgeCopy.FAILED, busy = null) }
            }
        }
    }

    fun close() {
        scope.cancel()
    }
}

// ── "Block <name>" on a profile (BlockAction.tsx) ───────────────

/**
 * BlockAction.tsx on a profile: asks once, then blocks; an optional private note is saved once the block lands (if only
 * the note fails, the block stands and the done line says so). Never while signed out (the profile is only read signed
 * in anyway). The quote's own flow lives in [LiveQuoteViewModel].
 */
class ProfileBlockFlow(private val tradeTag: String, private val api: BlockedApi, parent: CoroutineScope) {
    private val scope = CoroutineScope(parent.coroutineContext + Job(parent.coroutineContext[Job]))
    private val _state = MutableStateFlow<BlockUi>(BlockUi.Idle)
    val state: StateFlow<BlockUi> = _state.asStateFlow()

    fun ask() = _state.update { if (it is BlockUi.Busy || it is BlockUi.Done) it else BlockUi.Asking }

    /** Cancel on the question; never while the block is in flight (review I1). */
    fun cancel() = _state.update { if (it is BlockUi.Busy) it else BlockUi.Idle }

    /** The refusal popup closed. */
    fun refusedClosed() = _state.update { if (it == BlockUi.Refused) BlockUi.Idle else it }

    fun block(note: String) {
        var go = false
        _state.update { s ->
            go = s == BlockUi.Asking
            if (go) BlockUi.Busy else s
        }
        if (!go) return
        scope.launch {
            val next = try {
                api.block(tradeTag)
                var noteFailed = false
                if (note.isNotBlank()) {
                    noteFailed = try {
                        api.setNote(tradeTag, note.take(BLOCK_NOTE_MAX))
                        false
                    } catch (e: CancellationException) {
                        throw e
                    } catch (_: Exception) {
                        true
                    }
                }
                BlockUi.Done(noteFailed)
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                if (blockRefused(e)) BlockUi.Refused else BlockUi.Failed
            }
            _state.value = next
        }
    }

    fun close() {
        scope.cancel()
    }
}

// ── notes on traders (TraderNotes.tsx, teamApi.ts, member.ts) ───

/** member.ts `NotesAccess`. */
data class NotesAccess(val view: Boolean, val add: Boolean, val remove: Boolean)

val NO_NOTES = NotesAccess(view = false, add = false, remove = false)

/**
 * member.ts `notesAccessOf`: the account owner reads, adds and deletes; a member reads with `notes-view` and adds with
 * `notes-add` (from `member.abilities`; an older API without them: none) and never deletes. Signed out or staff:
 * nothing. The API checks the same boxes on every call.
 */
fun notesAccessOf(me: AccountMeDto?): NotesAccess {
    if (me == null || me.kind != "trader") return NO_NOTES
    val m = me.member
    if (m == null || m is JsonNull) return NotesAccess(view = true, add = true, remove = true)
    val o = m as? JsonObject ?: return NO_NOTES
    val boxes = (o["abilities"] as? JsonArray)?.mapNotNull { (it as? JsonPrimitive)?.takeIf { p -> p.isString }?.content }.orEmpty()
    return NotesAccess(view = "notes-view" in boxes, add = "notes-add" in boxes, remove = false)
}

/** teamApi.ts `TraderNote`: [by] is the member who wrote it, or null for the account owner. */
data class TraderNote(val id: String, val text: String, val by: String?, val byLead: Boolean, val at: String)

/** teamApi.ts `NOTE_MAX`. */
const val NOTE_MAX = 1000

/** teamApi.ts `parseNote`. */
fun parseNote(raw: JsonElement): TraderNote {
    val r = raw as? JsonObject ?: throw IllegalArgumentException("notes: bad note")
    val by = when (val v = r["by"]) {
        is JsonNull -> null
        is JsonPrimitive -> v.takeIf { it.isString }?.content ?: throw IllegalArgumentException("notes: bad note")
        else -> throw IllegalArgumentException("notes: bad note")
    }
    return TraderNote(
        r.s("id") ?: throw IllegalArgumentException("notes: bad note"),
        r.s("text") ?: throw IllegalArgumentException("notes: bad note"),
        by,
        r.b("byLead") ?: throw IllegalArgumentException("notes: bad note"),
        r.s("at") ?: throw IllegalArgumentException("notes: bad note"),
    )
}

/** teamApi.ts `fetchNotes`'s answer: a list of notes. */
fun parseNotes(raw: JsonElement): List<TraderNote> = (raw as? JsonArray ?: throw IllegalArgumentException("notes: not a list")).map(::parseNote)

/** teamCopy.ts `NOTES_COPY`. */
object NotesCopy {
    fun summary(name: String) = "Private notes on $name"
    const val PRIVACY = "Only you and your team see these notes. The trader never does."
    const val LOADING = "Loading notes…"
    const val NONE = "No notes on this trader yet."
    const val ADD_LABEL = "Add a note"
    fun addHint(max: Int) = "Signed with your name and the time. Up to $max characters."
    const val SAVE = "Save note"
    const val SAVED = "Note saved."
    fun by(who: String?, byLead: Boolean, iso: String) = "${if (byLead) "Account owner" else (who ?: "A former member")} · ${formatDateTimeUtc(iso)}"
    const val DELETE = "Delete"
    fun deleteLabel(whenText: String) = "Delete the note from $whenText"
    const val DELETE_ASK = "Delete this note for good?"
    const val DELETE_YES = "Yes, delete it"
    const val DELETE_NO = "Keep it"
    const val DELETED = "Note deleted."
    const val LOAD_FAILED = "Could not load the notes. Try again."
    const val SAVE_FAILED = "Could not save that. Try again."
    const val EMPTY = "Write something first."
    fun tooLong(max: Int) = "Keep it to $max characters."
    const val RETRY = "Try again"
}

/** cantDoCodes.ts `notesCantDoTitle`. */
fun notesCantDoTitle(code: String): String = when (code) {
    "owner-only" -> "Only the owner can do this"
    "forbidden" -> "Your role doesn't include this"
    else -> "This note can't be saved"
}

/** cantDoCodes.ts `notesCantDoText` (and `teamCantDoText` for the codes notes do not name). */
fun notesCantDoText(code: String, max: Int? = null): String = when (code) {
    "too-many-notes" -> "Your account has ${max ?: 500} notes, the most it can keep. The account owner can delete old notes to add more."
    "owner-only" -> "Only the account owner can delete a note. Team members can add notes, as their boxes allow."
    "forbidden" -> "Your boxes don't include notes on traders. The account owner can tick them for you."
    "not-vendor" -> "Team members are only for vendor accounts. Switch to a vendor account in Settings, Account type, then invite."
    "too-many-members" -> "A team can have at most ${max ?: 3} members. Remove one before inviting someone new."
    "member-cannot-sign" -> "Starting or accepting a trade stays on the account owner's device for now. Ask the account owner to do this step."
    "release-needs-trade-keys" -> "Release coins only works together with Hold trade keys. Tick both for this member, or neither."
    "fund-needs-trade-keys" -> "Fund the escrow only works together with Hold trade keys. Tick both for this member, or neither."
    "outside-trade-band" -> "This is outside the trade sizes the account owner set for you. Ask the account owner to do this step."
    "past-working-hours" -> "Your working hours end before then, so your session cannot run that long."
    else -> "This can't be done on the team right now."
}

/** A refusal TraderNotes shows in CantDoThat: a CantDoThat code, with the note cap the API sent (`max`). */
data class NotesCantDo(val code: String, val max: Int? = null)

fun notesCantDoOf(e: Throwable): NotesCantDo? {
    val x = e as? X2fApiException ?: return null
    if (!isCantDoCode(x.error.code)) return null
    val max = (x.body?.raw?.get("max") as? JsonPrimitive)?.takeIf { !it.isString }?.doubleOrNull?.takeIf { it == Math.floor(it) && it in 0.0..1e9 }?.toInt()
    return NotesCantDo(x.error.code, max)
}

interface TraderNotesApi {
    suspend fun list(tradeTag: String): List<TraderNote>
    suspend fun add(about: String, text: String): TraderNote
    suspend fun delete(id: String)
}

fun X2fApiEndpoints.asTraderNotesApi(): TraderNotesApi {
    val api = this
    return object : TraderNotesApi {
        override suspend fun list(tradeTag: String) = parseNotes(api.notes.list(tradeTag))
        override suspend fun add(about: String, text: String) = parseNote(api.notes.add(about, text))
        override suspend fun delete(id: String) = api.notes.delete(id)
    }
}

sealed interface NotesLoad {
    data object Loading : NotesLoad
    data class Ok(val notes: List<TraderNote>) : NotesLoad
    data object Failed : NotesLoad
}

data class TraderNotesState(
    /** The Disclosure: closed at first, and nothing is asked of the API until it opens. */
    val open: Boolean = false,
    val load: NotesLoad = NotesLoad.Loading,
    val text: String = "",
    val busy: Boolean = false,
    val error: String? = null,
    val said: String = "",
    /** The note whose delete is being asked. */
    val asking: String? = null,
    val cantDo: NotesCantDo? = null,
)

/**
 * TraderNotes.tsx for [tradeTag], as [access] allows ([shown] false: nothing at all). A note is never edited, so there
 * is no Edit; only the account owner deletes. One write at a time.
 */
class TraderNotesFlow(
    private val tradeTag: String,
    val access: NotesAccess,
    private val api: TraderNotesApi,
    parent: CoroutineScope,
) {
    private val scope = CoroutineScope(parent.coroutineContext + Job(parent.coroutineContext[Job]))
    private val _state = MutableStateFlow(TraderNotesState(load = if (access.view) NotesLoad.Loading else NotesLoad.Ok(emptyList())))
    val state: StateFlow<TraderNotesState> = _state.asStateFlow()
    private var loadJob: Job? = null

    /** TraderNotes: nothing for a session that may neither read nor add. */
    val shown: Boolean get() = access.view || access.add

    /**
     * Opens or closes the panel. The web's Disclosure mounts the body anew on each open, so each open starts fresh and
     * reads the notes again (only with `view`); a write still in flight keeps the panel busy.
     */
    fun toggle() {
        var opening = false
        _state.update { s ->
            opening = !s.open
            if (opening) TraderNotesState(open = true, load = initialLoad(), busy = s.busy) else s.copy(open = false)
        }
        if (opening) reload() else loadJob?.cancel()
    }

    private fun initialLoad(): NotesLoad = if (access.view) NotesLoad.Loading else NotesLoad.Ok(emptyList())

    /** Try again after a failed read. */
    fun reload() {
        if (!access.view || !_state.value.open) return
        loadJob?.cancel()
        _state.update { it.copy(load = NotesLoad.Loading) }
        loadJob = scope.launch {
            val next = try {
                NotesLoad.Ok(api.list(tradeTag))
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                notesCantDoOf(e)?.let { c -> _state.update { it.copy(cantDo = c) } }
                NotesLoad.Failed
            }
            _state.update { it.copy(load = next) }
        }
    }

    fun setText(t: String) = _state.update { it.copy(text = t.take(NOTE_MAX)) }

    private fun failed(e: Throwable) {
        val c = notesCantDoOf(e)
        _state.update { if (c != null) it.copy(cantDo = c, busy = false) else it.copy(error = NotesCopy.SAVE_FAILED, busy = false) }
    }

    fun save() {
        if (!access.add) return
        var text: String? = null
        _state.update { s ->
            text = null
            if (s.busy) return@update s
            val t = s.text.trim()
            when {
                t.isEmpty() -> s.copy(said = "", error = NotesCopy.EMPTY)
                t.codePointCount(0, t.length) > NOTE_MAX -> s.copy(said = "", error = NotesCopy.tooLong(NOTE_MAX))
                else -> {
                    text = t
                    s.copy(said = "", error = null, busy = true)
                }
            }
        }
        val t = text ?: return
        scope.launch {
            try {
                val note = api.add(tradeTag, t)
                _state.update { s ->
                    val load = if (access.view && s.load is NotesLoad.Ok) NotesLoad.Ok(listOf(note) + s.load.notes) else s.load
                    s.copy(text = "", said = NotesCopy.SAVED, load = load, busy = false)
                }
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                failed(e)
            }
        }
    }

    fun askDelete(id: String) {
        if (access.remove) _state.update { it.copy(asking = id) }
    }

    fun keep() = _state.update { it.copy(asking = null) }

    fun delete(id: String) {
        if (!access.remove) return
        var go = false
        _state.update { s ->
            go = !s.busy && s.asking == id
            if (go) s.copy(busy = true, error = null, said = "") else s
        }
        if (!go) return
        scope.launch {
            try {
                api.delete(id)
                _state.update { s ->
                    val load = (s.load as? NotesLoad.Ok)?.let { NotesLoad.Ok(it.notes.filter { n -> n.id != id }) } ?: s.load
                    s.copy(asking = null, said = NotesCopy.DELETED, load = load, busy = false)
                }
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                failed(e)
            }
        }
    }

    fun cantDoClosed() = _state.update { it.copy(cantDo = null) }

    /** Tests only: a state no public step reaches (a delete question open on a session without `remove`). */
    @androidx.annotation.VisibleForTesting
    internal fun seed(state: TraderNotesState) {
        _state.value = state
    }

    fun close() {
        scope.cancel()
    }
}

// ── the signed record (Record.tsx) ───────────────────────────────

/** profileCopy.ts `RECORD_COPY` and the profile's record lines. */
object RecordCopy {
    const val TITLE = "Signed record"
    const val INTRO =
        "A copy of your X2F reputation signed with X2F’s official PGP key: your completed trades, % positive and one line per review (month, your role, the rating and phrases). It never lists amounts, payment methods, notes or who you traded with."
    const val INCLUDE_PGP = "Include my PGP fingerprint"
    const val INCLUDE_PGP_NOTE = "Your fingerprint can link this record to your PGP key and anything published with it. Off unless you tick it."
    const val MAKE_RECORD = "Download signed record"
    const val READY = "Your record is ready."
    const val SAVE = "Save the file"
    fun slowDown(s: Long) = "You can make a new record in $s s."
    const val FAILED = "The record couldn't be made. Try again."
    const val SHOW = "Show on my profile"
    const val SHOW_NOTE = "Anyone signed in to X2F can then read it from your profile. The copy on your profile never lists a PGP fingerprint."
    const val PGP_HINT =
        "Using PGP? Add your own signature as a separate file with your PGP app (for example gpg --armor --detach-sign), so others can check it came from your key too. Leave the downloaded file as it is, so it can still be checked on X2F."
    fun publicTitle(name: String) = "$name’s signed record"
    const val PUBLIC_NOTE = "Signed by X2F. Check the signature with X2F’s public key in your PGP app."
    const val PUBLIC_MISSING = "This trader hasn't shared a signed record."
    fun fileName(isoDate: String) = "x2f-reputation-$isoDate.txt"

    /** Profile.tsx: "Signed trade history available · Verify" (only while the record is public). */
    const val PROFILE_LINE = "Signed trade history available ·"
    const val VERIFY = "Verify"
    const val CHOOSE_BADGES = "Choose badges"
}

/** profile/api.ts `textOf`: `{ text }`. */
fun recordTextOf(raw: JsonElement): String = (raw as? JsonObject)?.s("text") ?: bad("record")

/** profile/api.ts `setRecordPublic`'s answer: `{ on }`. */
fun recordOnOf(raw: JsonElement): Boolean = (raw as? JsonObject)?.b("on") ?: bad("record setting")

interface RecordApi {
    suspend fun myRecord(withPgp: Boolean): String
    suspend fun setPublic(on: Boolean): Boolean
    suspend fun publicRecord(name: String): String
    /** Whether my record is public now (my own profile's `recordPublic`). */
    suspend fun isPublic(myName: String): Boolean
}

fun X2fApiEndpoints.asRecordApi(): RecordApi {
    val api = this
    return object : RecordApi {
        override suspend fun myRecord(withPgp: Boolean) = recordTextOf(api.traders.myRecord(withPgp))
        override suspend fun setPublic(on: Boolean) = recordOnOf(api.traders.setRecordPublic(on))
        override suspend fun publicRecord(name: String) = recordTextOf(api.traders.publicRecord(name))
        override suspend fun isPublic(myName: String) = parseProfile(api.traders.profile(myName)).recordPublic
    }
}

data class RecordExportState(
    val withPgp: Boolean = false,
    val text: String? = null,
    val busy: Boolean = false,
    val error: String? = null,
    /** Shown on my profile; null until read (the switch is off and disabled meanwhile). */
    val shown: Boolean? = null,
)

/** Record.tsx `RecordExport`: make the record (at most once a minute; PGP fingerprint only when ticked), Show on my profile. */
class RecordExportFlow(private val myName: String?, private val api: RecordApi, parent: CoroutineScope) {
    private val scope = CoroutineScope(parent.coroutineContext + Job(parent.coroutineContext[Job]))
    private val _state = MutableStateFlow(RecordExportState())
    val state: StateFlow<RecordExportState> = _state.asStateFlow()

    fun start() {
        if (myName.isNullOrEmpty()) return
        scope.launch {
            try {
                val on = api.isPublic(myName)
                _state.update { it.copy(shown = on) }
            } catch (e: CancellationException) {
                throw e
            } catch (_: Exception) {
                // Unknown: the switch stays disabled.
            }
        }
    }

    fun setWithPgp(on: Boolean) = _state.update { it.copy(withPgp = on) }

    fun make() {
        var pgp: Boolean? = null
        _state.update { s ->
            pgp = null
            if (s.busy) return@update s
            pgp = s.withPgp
            s.copy(busy = true, error = null)
        }
        val withPgp = pgp ?: return
        scope.launch {
            try {
                val text = api.myRecord(withPgp)
                _state.update { it.copy(text = text, busy = false) }
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                val wait = ((e as? X2fApiException)?.error as? X2fApiError.SlowDown)?.retryAfterSeconds
                _state.update { it.copy(error = if (wait != null) RecordCopy.slowDown(wait) else RecordCopy.FAILED, busy = false) }
            }
        }
    }

    fun toggleShown() {
        val shown = _state.value.shown ?: return
        scope.launch {
            try {
                val on = api.setPublic(!shown)
                _state.update { it.copy(shown = on) }
            } catch (e: CancellationException) {
                throw e
            } catch (_: Exception) {
                _state.update { it.copy(error = RecordCopy.FAILED) }
            }
        }
    }

    fun close() {
        scope.cancel()
    }
}

sealed interface PublicRecordLoad {
    data object Loading : PublicRecordLoad
    data class Ok(val text: String) : PublicRecordLoad
    data object Missing : PublicRecordLoad
}

/** Record.tsx `PublicRecord`: a trader's public copy, as X2F signed it; any failure is "hasn't shared". */
class PublicRecordFlow(private val name: String, private val api: RecordApi, parent: CoroutineScope) {
    private val scope = CoroutineScope(parent.coroutineContext + Job(parent.coroutineContext[Job]))
    private val _state = MutableStateFlow<PublicRecordLoad>(PublicRecordLoad.Loading)
    val state: StateFlow<PublicRecordLoad> = _state.asStateFlow()

    fun start() {
        scope.launch {
            _state.value = try {
                PublicRecordLoad.Ok(api.publicRecord(name))
            } catch (e: CancellationException) {
                throw e
            } catch (_: Exception) {
                PublicRecordLoad.Missing
            }
        }
    }

    fun close() {
        scope.cancel()
    }
}
