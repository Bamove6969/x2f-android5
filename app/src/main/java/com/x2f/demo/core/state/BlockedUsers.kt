package com.x2f.demo.core.state

import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import com.x2f.demo.core.network.X2fApiEndpoints
import com.x2f.demo.core.network.X2fApiException
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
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

/*
 * Settings, Blocked users (web screens/settings/Blocked.tsx and blockApi.ts, Plan 3 Task 37, S-093): what
 * blocking does, then the people I blocked. Unblock keeps the row ("Unblocked. They can see your offers
 * again.") with Undo (block again); a row leaves only when the server confirms it is gone (a 404 is checked
 * by reading the list again). Each row shows when, and my own private note, added, changed or cleared in place.
 */

/** blockApi.ts `BlockedEntry`: one person I blocked. */
data class BlockedEntry(val tradeTag: String, val blockedAt: String, val note: String?)

/** blockApi.ts `parseBlocked`: strict, so a renamed field fails loudly (the list reads as failed). */
fun parseBlocked(raw: JsonElement): List<BlockedEntry> {
    val list = raw as? JsonArray ?: throw IllegalArgumentException("blocks: not a list")
    return list.map { e ->
        val r = e as? JsonObject ?: throw IllegalArgumentException("blocks: bad entry")
        fun str(k: String) = (r[k] as? JsonPrimitive)?.takeIf { it.isString }?.content
        val tag = str("tradeTag") ?: throw IllegalArgumentException("blocks: bad entry")
        val at = str("blockedAt") ?: throw IllegalArgumentException("blocks: bad entry")
        val note = when (val n = r["note"]) {
            null, JsonNull -> null
            is JsonPrimitive -> if (n.isString) n.content else throw IllegalArgumentException("blocks: bad note")
            else -> throw IllegalArgumentException("blocks: bad note")
        }
        BlockedEntry(tag, at, note)
    }
}

/** What the screen calls (a fake in tests; [asBlockedApi] in production). */
interface BlockedApi {
    suspend fun list(): List<BlockedEntry>
    suspend fun block(tradeTag: String)
    suspend fun unblock(tradeTag: String)

    /** Sets or clears (blank) my note; answers the stored note. */
    suspend fun setNote(tradeTag: String, text: String): String?
}

fun X2fApiEndpoints.asBlockedApi(): BlockedApi {
    val api = this
    return object : BlockedApi {
        override suspend fun list() = parseBlocked(api.blocks.list())
        override suspend fun block(tradeTag: String) = api.blocks.block(tradeTag)
        override suspend fun unblock(tradeTag: String) = api.blocks.unblock(tradeTag)
        override suspend fun setNote(tradeTag: String, text: String) = api.blocks.setNote(tradeTag, text)
    }
}

/** blockCopy.ts `BLOCK_COPY`, the settings view's lines. COPY-UNSIGNED */
object BlockedCopy {
    const val TITLE = "Blocked users"
    const val WHAT_TITLE = "What blocking does"
    val WHAT = listOf("They can't see or take your offers.", "They can't message you or nudge you.", "They can't see when you're online.")
    const val WHAT_NOTE = "This applies while they're signed in. To block someone, open one of their offers and tap Block."
    fun count(n: Int): String = if (n == 1) "1 blocked user" else "$n blocked users"
    fun blockedOn(iso: String): String = "Blocked ${formatDateTimeUtc(iso)}"
    const val NOTE_ADD = "Add a note"
    const val NOTE_EDIT = "Edit note"
    fun noteLabel(name: String): String = "Your note on $name"
    const val NOTE_PRIVATE = "Only you can see this note."
    const val NOTE_GOES_ON_UNBLOCK = "Unblocking deletes your note."
    const val NOTE_SAVE = "Save"
    fun noteSaveFor(name: String): String = "Save note for $name"
    const val NOTE_CANCEL = "Cancel"
    fun noteSaved(name: String): String = "Note saved for $name."
    fun noteRemoved(name: String): String = "Note removed for $name."
    fun noteFailed(name: String): String = "Could not save the note for $name. Try again."
    const val UNBLOCKED_ROW = "Unblocked. They can see your offers again."
    const val UNBLOCK_BUTTON = "Unblock"
    fun unblock(name: String): String = "Unblock $name"
    const val UNDO_BUTTON = "Undo"
    fun undo(name: String): String = "Undo: block $name again"
    fun unblocked(name: String): String = "Unblocked $name."
    fun reblocked(name: String): String = "Blocked $name again."
    const val EMPTY = "You haven't blocked anyone."
    const val LOAD_FAILED = "Could not load your blocked users. Reload the page to try again."
    fun unblockFailed(name: String): String = "Could not unblock $name. Try again."
    const val SIGNED_OUT = "Log in to see the people you blocked."
}

/** Blocked.tsx `Row`. */
data class BlockedRow(val tradeTag: String, val blockedAt: String, val note: String?, val unblocked: Boolean = false)

data class BlockedState(
    /** Null until the list is read. */
    val rows: List<BlockedRow>? = null,
    val loadFailed: Boolean = false,
    /** The row whose Unblock / Undo is in flight; every row button waits meanwhile. */
    val busy: String? = null,
    val error: String? = null,
    /** The polite announcement (role="status"). */
    val said: String = "",
) {
    /** The count line: rows still blocked. */
    val still: Int get() = rows.orEmpty().count { !it.unblocked }
}

/**
 * Blocked.tsx as a state holder. [signedIn] false: nothing is read (the screen asks to log in). The VM owns
 * [scope] when one is passed (tests); else viewModelScope.
 */
class BlockedUsersViewModel(
    private val api: BlockedApi,
    private val signedIn: Boolean,
    scope: CoroutineScope? = null,
) : ViewModel() {
    private val scope: CoroutineScope = scope ?: viewModelScope
    private val _state = MutableStateFlow(BlockedState())
    val state: StateFlow<BlockedState> = _state.asStateFlow()

    init {
        load()
    }

    /** Reads the list (also the retry after a failed read). */
    fun load() {
        if (!signedIn) return
        _state.update { it.copy(loadFailed = false) }
        scope.launch {
            try {
                val list = api.list()
                _state.update { it.copy(rows = list.map { e -> BlockedRow(e.tradeTag, e.blockedAt, e.note) }) }
            } catch (e: CancellationException) {
                throw e
            } catch (_: Exception) {
                _state.update { it.copy(loadFailed = true) }
            }
        }
    }

    private suspend fun listOrNull(): List<BlockedEntry>? = try {
        api.list()
    } catch (e: CancellationException) {
        throw e
    } catch (_: Exception) {
        null
    }

    private fun rows(f: (List<BlockedRow>) -> List<BlockedRow>) = _state.update { it.copy(rows = f(it.rows.orEmpty())) }

    /** The row's one button: Unblock, or Undo (block again) once unblocked. One at a time. */
    fun toggle(tradeTag: String) {
        val s = _state.value
        if (s.busy != null) return
        val row = s.rows?.firstOrNull { it.tradeTag == tradeTag } ?: return
        _state.update { it.copy(busy = tradeTag, error = null, said = "") }
        scope.launch {
            try {
                if (row.unblocked) reblock(tradeTag) else unblock(tradeTag)
            } finally {
                _state.update { it.copy(busy = null) }
            }
        }
    }

    private suspend fun unblock(name: String) {
        try {
            api.unblock(name)
            rows { l -> l.map { if (it.tradeTag == name) it.copy(unblocked = true) else it } }
            _state.update { it.copy(said = BlockedCopy.unblocked(name)) }
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            // A 404 means no account has that name now: drop the row only if the server's list agrees.
            if (e is X2fApiException && e.status == 404) {
                val now = listOrNull()
                if (now != null && now.none { it.tradeTag == name }) {
                    rows { l -> l.filter { it.tradeTag != name } }
                    return
                }
            }
            _state.update { it.copy(error = BlockedCopy.unblockFailed(name)) }
        }
    }

    private suspend fun reblock(name: String) {
        try {
            api.block(name)
        } catch (e: CancellationException) {
            throw e
        } catch (_: Exception) {
            _state.update { it.copy(error = BlockCopy.failed(name)) }
            return
        }
        // Review M1: the unblock deleted the row and its note; this block is a new row (no note, a new time).
        val fresh = listOrNull()?.firstOrNull { it.tradeTag == name }
        rows { l ->
            l.map {
                if (it.tradeTag != name) it
                else if (fresh != null) it.copy(blockedAt = fresh.blockedAt, note = fresh.note, unblocked = false)
                else it.copy(note = null, unblocked = false)
            }
        }
        _state.update { it.copy(said = BlockedCopy.reblocked(name)) }
    }

    /** Stops every read and write in flight (the screen left): its scope is cancelled. */
    fun close() {
        scope.cancel()
    }

    override fun onCleared() {
        close()
        super.onCleared()
    }

    /** Save on a row's note: [done] says whether it was stored (the editor closes) or not (it stays). */
    fun saveNote(name: String, text: String, done: (Boolean) -> Unit) {
        _state.update { it.copy(error = null, said = "") }
        scope.launch {
            val ok = try {
                val note = api.setNote(name, text.take(BLOCK_NOTE_MAX))
                rows { l -> l.map { if (it.tradeTag == name) it.copy(note = note) else it } }
                _state.update { it.copy(said = if (note == null) BlockedCopy.noteRemoved(name) else BlockedCopy.noteSaved(name)) }
                true
            } catch (e: CancellationException) {
                throw e
            } catch (_: Exception) {
                _state.update { it.copy(error = BlockedCopy.noteFailed(name)) }
                false
            }
            done(ok)
        }
    }
}
