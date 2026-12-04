package com.x2f.demo

import com.x2f.demo.core.network.ApiErrorBody
import com.x2f.demo.core.network.X2fApiEndpoints
import com.x2f.demo.core.network.X2fApiError
import com.x2f.demo.core.network.X2fApiException
import com.x2f.demo.core.network.X2fCookieJar
import com.x2f.demo.core.network.X2fSite
import com.x2f.demo.core.state.BlockCopy
import com.x2f.demo.core.state.BlockedApi
import com.x2f.demo.core.state.BlockedCopy
import com.x2f.demo.core.state.BlockedEntry
import com.x2f.demo.core.state.BlockedRow
import com.x2f.demo.core.state.BlockedUsersViewModel
import com.x2f.demo.core.state.asBlockedApi
import com.x2f.demo.core.state.parseBlocked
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
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.util.Collections

/** Blocked.tsx and blockApi.ts, ported (BlockedUsers.kt). */
class BlockedUsersTest {
    /** A hang (a mutant that loops) fails the test instead of holding the build. */
    @get:org.junit.Rule
    val timeout: org.junit.rules.Timeout = org.junit.rules.Timeout.seconds(30)

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Unconfined)

    private class Fake : BlockedApi {
        var list: () -> List<BlockedEntry> = { listOf(BlockedEntry("alice", "2026-11-01T10:00:00.000Z", "spam"), BlockedEntry("bob", "2026-11-02T10:00:00.000Z", null)) }
        var onUnblock: (String) -> Unit = {}
        var onBlock: (String) -> Unit = {}
        var onNote: (String, String) -> String? = { _, t -> t.ifBlank { null } }
        var gate: CompletableDeferred<Unit>? = null
        val calls: MutableList<String> = Collections.synchronizedList(mutableListOf())
        override suspend fun list(): List<BlockedEntry> = list.invoke().also { calls += "list" }
        override suspend fun block(tradeTag: String) {
            calls += "block $tradeTag"
            onBlock(tradeTag)
        }
        override suspend fun unblock(tradeTag: String) {
            calls += "unblock $tradeTag"
            gate?.await()
            onUnblock(tradeTag)
        }
        override suspend fun setNote(tradeTag: String, text: String): String? {
            calls += "note $tradeTag $text"
            return onNote(tradeTag, text)
        }
    }

    private fun refusal(status: Int, code: String) =
        X2fApiException(status, X2fApiError.from(ApiErrorBody(error = code), null), ApiErrorBody(error = code), "DELETE", "/v1/account/blocks/x")

    @Test
    fun signedIn_listsWhoIBlocked_signedOut_readsNothing() {
        val api = Fake()
        val vm = BlockedUsersViewModel(api, signedIn = true, scope = scope)
        assertEquals(
            listOf(BlockedRow("alice", "2026-11-01T10:00:00.000Z", "spam"), BlockedRow("bob", "2026-11-02T10:00:00.000Z", null)),
            vm.state.value.rows,
        )
        assertEquals(2, vm.state.value.still)
        val out = Fake()
        val vm2 = BlockedUsersViewModel(out, signedIn = false, scope = scope)
        vm2.load()
        assertNull(vm2.state.value.rows)
        assertTrue(out.calls.isEmpty())
        assertEquals("Blocked 1 Nov 2026, 10:00 UTC", BlockedCopy.blockedOn("2026-11-01T10:00:00.000Z"))
        assertEquals("1 blocked user", BlockedCopy.count(1))
        assertEquals("0 blocked users", BlockedCopy.count(0))
    }

    @Test
    fun aFailedRead_saysSo_andTryAgainReadsAgain() {
        val api = Fake()
        api.list = { error("500") }
        val vm = BlockedUsersViewModel(api, signedIn = true, scope = scope)
        assertTrue(vm.state.value.loadFailed)
        assertNull(vm.state.value.rows)
        api.list = { emptyList() }
        vm.load()
        assertFalse(vm.state.value.loadFailed)
        assertEquals(emptyList<BlockedRow>(), vm.state.value.rows)
    }

    @Test
    fun unblock_keepsTheRowWithUndo_andUndoShowsTheServersNewBlockWithNoNote() {
        val api = Fake()
        val vm = BlockedUsersViewModel(api, signedIn = true, scope = scope)
        vm.toggle("alice")
        assertTrue(api.calls.contains("unblock alice"))
        val r = vm.state.value.rows!!.first()
        assertTrue(r.unblocked)
        assertEquals("spam", r.note)
        assertEquals(BlockedCopy.unblocked("alice"), vm.state.value.said)
        assertEquals(1, vm.state.value.still)
        assertNull(vm.state.value.busy)
        api.list = { listOf(BlockedEntry("alice", "2026-12-04T09:00:00.000Z", null), BlockedEntry("bob", "2026-11-02T10:00:00.000Z", null)) }
        vm.toggle("alice")
        assertTrue(api.calls.contains("block alice"))
        assertEquals(BlockedRow("alice", "2026-12-04T09:00:00.000Z", null), vm.state.value.rows!!.first())
        assertEquals(BlockedCopy.reblocked("alice"), vm.state.value.said)
        assertEquals(2, vm.state.value.still)
    }

    @Test
    fun undo_whenTheListCannotBeRead_stillDropsTheDeletedNote() {
        val api = Fake()
        val vm = BlockedUsersViewModel(api, signedIn = true, scope = scope)
        vm.toggle("alice")
        api.list = { error("500") }
        vm.toggle("alice")
        assertEquals(BlockedRow("alice", "2026-11-01T10:00:00.000Z", null), vm.state.value.rows!!.first())
    }

    @Test
    fun aFailedUndo_saysSo_andTheRowStaysUnblocked() {
        val api = Fake()
        val vm = BlockedUsersViewModel(api, signedIn = true, scope = scope)
        vm.toggle("alice")
        api.onBlock = { throw refusal(500, "internal") }
        vm.toggle("alice")
        assertEquals(BlockCopy.failed("alice"), vm.state.value.error)
        assertTrue(vm.state.value.rows!!.first().unblocked)
        assertEquals("", vm.state.value.said)
    }

    @Test
    fun a404_dropsTheRowOnlyWhenTheServersListAgrees() {
        val api = Fake()
        api.onUnblock = { throw refusal(404, "not-found") }
        val vm = BlockedUsersViewModel(api, signedIn = true, scope = scope)
        // The list still has alice: the row stays, and the failure is said.
        vm.toggle("alice")
        assertEquals(BlockedCopy.unblockFailed("alice"), vm.state.value.error)
        assertEquals(2, vm.state.value.rows!!.size)
        api.list = { listOf(BlockedEntry("bob", "2026-11-02T10:00:00.000Z", null)) }
        vm.toggle("alice")
        assertEquals(listOf("bob"), vm.state.value.rows!!.map { it.tradeTag })
        assertNull(vm.state.value.error)
        // Any other failure keeps the row.
        api.onUnblock = { throw refusal(500, "internal") }
        vm.toggle("bob")
        assertEquals(BlockedCopy.unblockFailed("bob"), vm.state.value.error)
        assertFalse(vm.state.value.rows!!.single().unblocked)
        // A 404 whose list cannot be read keeps the row too.
        api.onUnblock = { throw refusal(404, "not-found") }
        api.list = { error("500") }
        vm.toggle("bob")
        assertEquals(1, vm.state.value.rows!!.size)
    }

    @Test
    fun oneRowAtATime() = runBlocking {
        val api = Fake()
        api.gate = CompletableDeferred()
        val vm = BlockedUsersViewModel(api, signedIn = true, scope = scope)
        vm.toggle("alice")
        assertEquals("alice", vm.state.value.busy)
        vm.toggle("bob")
        vm.toggle("alice")
        assertEquals(1, api.calls.count { it.startsWith("unblock") })
        api.gate!!.complete(Unit)
        assertNull(vm.state.value.busy)
        vm.toggle("nobody")
        assertNull(vm.state.value.busy)
    }

    @Test
    fun notes_saveChangeAndClear_andAFailureKeepsTheEditorOpen() {
        val api = Fake()
        val vm = BlockedUsersViewModel(api, signedIn = true, scope = scope)
        val done = mutableListOf<Boolean>()
        vm.saveNote("bob", "rude", done::add)
        assertEquals("rude", vm.state.value.rows!![1].note)
        assertEquals(BlockedCopy.noteSaved("bob"), vm.state.value.said)
        vm.saveNote("bob", "  ", done::add)
        assertNull(vm.state.value.rows!![1].note)
        assertEquals(BlockedCopy.noteRemoved("bob"), vm.state.value.said)
        vm.saveNote("bob", "x".repeat(600), done::add)
        assertTrue(api.calls.contains("note bob ${"x".repeat(500)}"))
        api.onNote = { _, _ -> throw refusal(500, "internal") }
        vm.saveNote("bob", "again", done::add)
        assertEquals(BlockedCopy.noteFailed("bob"), vm.state.value.error)
        assertEquals("", vm.state.value.said)
        assertEquals(listOf(true, true, true, false), done)
    }

    @Test
    fun parse_isStrict() {
        fun p(s: String) = parseBlocked(Json.parseToJsonElement(s))
        assertEquals(listOf(BlockedEntry("a", "t", null), BlockedEntry("b", "t", "n")), p("""[{"tradeTag":"a","blockedAt":"t"},{"tradeTag":"b","blockedAt":"t","note":"n"}]"""))
        assertEquals(listOf(BlockedEntry("a", "t", null)), p("""[{"tradeTag":"a","blockedAt":"t","note":null}]"""))
        listOf("""{}""", """[{"tradeTag":"a"}]""", """[{"tradeTag":1,"blockedAt":"t"}]""", """[{"tradeTag":"a","blockedAt":"t","note":5}]""", """[{"tradeTag":"a","blockedAt":"t","note":{}}]""", """["a"]""")
            .forEach { assertTrue(it, runCatching { p(it) }.isFailure) }
    }

    @Test
    fun endpoints_callTheWebsRoutes() = runBlocking {
        val requests = Collections.synchronizedList(mutableListOf<String>())
        val api = X2fApiEndpoints(
            trader = X2fSite(baseUrlProvider = { "https://x2f.example" }),
            engine = MockEngine { req ->
                val body = (req.body as? io.ktor.http.content.TextContent)?.text ?: ""
                requests += "${req.method.value} ${req.url.encodedPath} $body"
                val (status, text) = when ("${req.method.value} ${req.url.encodedPath}") {
                    "GET /v1/account/blocks" -> HttpStatusCode.OK to """[{"tradeTag":"a b","blockedAt":"t","note":null}]"""
                    "POST /v1/account/blocks" -> HttpStatusCode.Created to """{"ok":true}"""
                    "DELETE /v1/account/blocks/a%20b" -> HttpStatusCode.NoContent to ""
                    "PUT /v1/account/blocks/a%20b/note" -> HttpStatusCode.OK to (if (body.contains("null")) """{"note":null}""" else """{"note":"kept"}""")
                    else -> HttpStatusCode.NotFound to """{"error":"not-found"}"""
                }
                respond(text, status, headersOf(HttpHeaders.ContentType, "application/json"))
            },
            cookies = X2fCookieJar(),
        ).asBlockedApi()
        assertEquals(listOf(BlockedEntry("a b", "t", null)), api.list())
        api.unblock("a b")
        assertEquals("kept", api.setNote("a b", "why"))
        assertNull(api.setNote("a b", " "))
        api.block("a b")
        assertTrue(requests.toString(), requests.contains("DELETE /v1/account/blocks/a%20b "))
        assertTrue(requests.toString(), requests.contains("""PUT /v1/account/blocks/a%20b/note {"note":"why"}"""))
        assertTrue(requests.toString(), requests.contains("""PUT /v1/account/blocks/a%20b/note {"note":null}"""))
        assertTrue(requests.toString(), requests.contains("""POST /v1/account/blocks {"tradeTag":"a b"}"""))
    }
}
