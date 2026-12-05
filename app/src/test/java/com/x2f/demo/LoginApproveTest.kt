package com.x2f.demo

import com.x2f.demo.core.network.ApiErrorBody
import com.x2f.demo.core.network.X2fApiEndpoints
import com.x2f.demo.core.network.X2fApiError
import com.x2f.demo.core.network.X2fApiException
import com.x2f.demo.core.network.X2fCookieJar
import com.x2f.demo.core.network.X2fSite
import com.x2f.demo.core.state.ApprovalAnswer
import com.x2f.demo.core.state.ApprovalSession
import com.x2f.demo.core.state.ApproveStage
import com.x2f.demo.core.state.LoginApproval
import com.x2f.demo.core.state.LoginApprovalsModel
import com.x2f.demo.core.state.LoginApproveApi
import com.x2f.demo.core.state.LoginApproveCopy
import com.x2f.demo.core.state.LoginApproveModel
import com.x2f.demo.core.state.asLoginApproveApi
import com.x2f.demo.core.state.decisionBody
import com.x2f.demo.core.state.lastActive
import com.x2f.demo.core.state.parseApproval
import com.x2f.demo.core.state.parseApprovalSessions
import com.x2f.demo.core.state.parseApprovals
import com.x2f.demo.core.state.parseOutcome
import com.x2f.demo.core.state.remainingClock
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
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.jsonObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.time.Instant
import java.util.Collections

/** LoginApprove.tsx and approval.ts's decision route, ported (LoginApprove.kt). */
class LoginApproveTest {
    @get:org.junit.Rule
    val timeout: org.junit.rules.Timeout = org.junit.rules.Timeout.seconds(30)

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Unconfined)

    private val id = "0b6f1c1e-3d4a-4b5c-8d9e-0f1a2b3c4d5e"
    private val meId = "1b6f1c1e-3d4a-4b5c-8d9e-0f1a2b3c4d5e"
    private val otherId = "2b6f1c1e-3d4a-4b5c-8d9e-0f1a2b3c4d5e"
    private val t0 = Instant.parse("2026-12-05T10:00:00Z").toEpochMilli()

    private fun approval(oneDevice: Boolean = false, atLimit: Boolean = false) =
        LoginApproval(id, "Firefox on Linux", listOf(17, 42, 88), "2026-12-05T10:00:00.000Z", t0 + 5 * 60_000, atLimit, oneDevice)

    private val sessionsJson = """{"error":"too-many-devices","sessions":[
        {"id":"$meId","deviceLabel":"Pixel 8","lastSeenAt":"2026-12-05T09:59:00.000Z","current":true},
        {"id":"$otherId","deviceLabel":"Old laptop","lastSeenAt":"2026-12-01T09:00:00.000Z","current":false}]}"""

    private fun refusal(status: Int, code: String, raw: String = """{"error":"$code"}""", reason: String? = null): X2fApiException {
        val o = Json.parseToJsonElement(raw).jsonObject
        val body = ApiErrorBody(error = code, reason = reason?.let(::JsonPrimitive), raw = o)
        return X2fApiException(status, X2fApiError.from(body, null), body, "POST", "/v1/account/approvals/$id")
    }

    private class Fake : LoginApproveApi {
        val sent: MutableList<ApprovalAnswer> = Collections.synchronizedList(mutableListOf())
        var answer: (ApprovalAnswer) -> String = { a -> if (a is ApprovalAnswer.Choice) "approved" else "blocked" }
        var gate: CompletableDeferred<Unit>? = null
        var list: () -> List<LoginApproval> = { emptyList() }
        var max: Int? = 3
        override suspend fun list() = list.invoke()
        override suspend fun decide(id: String, answer: ApprovalAnswer): String {
            sent += answer
            gate?.await()
            return answer(answer)
        }
        override suspend fun maxDevices() = max
    }

    private fun model(api: Fake, a: LoginApproval = approval(), now: () -> Long = { t0 + 60_000 }) = LoginApproveModel(a, api, scope, now)

    // ------------------------------------------------------------------------------------------ parsing

    private fun approvalJson(
        id: String = this.id,
        label: String = "\"Firefox on Linux\"",
        choices: String = "[17,42,88]",
        created: String = "\"2026-12-05T10:00:00.000Z\"",
        expires: String = "\"2026-12-05T10:05:00.000Z\"",
        atLimit: String = "false",
        oneDevice: String = "false",
    ) = Json.parseToJsonElement(
        """{"id":"$id","deviceLabel":$label,"choices":$choices,"createdAt":$created,"expiresAt":$expires,"atLimit":$atLimit,"oneDevice":$oneDevice,"keysOffered":false}""",
    )

    @Test
    fun parseApproval_readsTheView() {
        assertEquals(approval(), parseApproval(approvalJson()))
        assertEquals(id, parseApproval(approvalJson(id = id.uppercase()))?.id)
    }

    @Test
    fun parseApproval_dropsAnythingOff() {
        listOf(
            approvalJson(id = "not-a-uuid"),
            approvalJson(label = "\"  \""),
            approvalJson(label = "null"),
            approvalJson(label = "\"${"x".repeat(201)}\""),
            approvalJson(choices = "[17,42]"),
            approvalJson(choices = "[17,42,88,90]"),
            approvalJson(choices = "[17,17,88]"),
            approvalJson(choices = "[9,42,88]"),
            approvalJson(choices = "[17,42,100]"),
            approvalJson(choices = "[17,\"42\",88]"),
            approvalJson(choices = "[17,42.5,88]"),
            approvalJson(created = "\"yesterday\""),
            approvalJson(expires = "\"soon\""),
            approvalJson(expires = "null"),
            approvalJson(atLimit = "\"false\""),
            approvalJson(oneDevice = "null"),
        ).forEach { assertNull(it.toString(), parseApproval(it)) }
        assertNull(parseApproval(JsonPrimitive("x")))
    }

    @Test
    fun parseApprovals_dropsBadItems_throwsOnNoList() {
        val raw = Json.parseToJsonElement("[${approvalJson()},${approvalJson(choices = "[1,2,3]")}]")
        assertEquals(listOf(approval()), parseApprovals(raw))
        assertTrue(runCatching { parseApprovals(Json.parseToJsonElement("""{"approvals":[]}""")) }.isFailure)
    }

    @Test
    fun parseSessions_wholeOrNothing() {
        val ok = parseApprovalSessions(Json.parseToJsonElement(sessionsJson).jsonObject)
        assertEquals(
            listOf(
                ApprovalSession(meId, "Pixel 8", "2026-12-05T09:59:00.000Z", true),
                ApprovalSession(otherId, "Old laptop", "2026-12-01T09:00:00.000Z", false),
            ),
            ok,
        )
        listOf(
            """{"sessions":[]}""",
            """{}""",
            """{"sessions":[{"id":"x","deviceLabel":"a","lastSeenAt":"2026-12-05T09:59:00.000Z","current":true}]}""",
            """{"sessions":[{"id":"$meId","deviceLabel":"a","lastSeenAt":"2026-12-05T09:59:00.000Z"}]}""",
            """{"sessions":[{"id":"$meId","deviceLabel":"a","lastSeenAt":"2026-12-05T09:59:00.000Z","current":true},{"id":"$meId","deviceLabel":"b","lastSeenAt":"2026-12-05T09:59:00.000Z","current":false}]}""",
        ).forEach { assertNull(it, parseApprovalSessions(Json.parseToJsonElement(it).jsonObject)) }
        assertNull(parseApprovalSessions(null))
    }

    @Test
    fun decisionBody_exactKeys() {
        assertEquals("""{"choice":42}""", decisionBody(ApprovalAnswer.Choice(42)).toString())
        assertEquals("""{"choice":42,"logOut":"$otherId"}""", decisionBody(ApprovalAnswer.Choice(42, otherId)).toString())
        assertEquals("""{"block":true}""", decisionBody(ApprovalAnswer.Block).toString())
    }

    @Test
    fun parseOutcome_onlyApprovedOrBlocked() {
        assertEquals("approved", parseOutcome(Json.parseToJsonElement("""{"outcome":"approved"}""")))
        assertEquals("blocked", parseOutcome(Json.parseToJsonElement("""{"outcome":"blocked"}""")))
        listOf("""{"outcome":"ok"}""", """{"outcome":true}""", """{}""", """"approved"""", """{"outcome":"APPROVED"}""")
            .forEach { assertTrue(it, runCatching { parseOutcome(Json.parseToJsonElement(it)) }.isFailure) }
    }

    @Test
    fun clocks() {
        assertEquals("4 min 12 s", remainingClock(252_000))
        assertEquals("12 s", remainingClock(11_200))
        assertEquals("1 h 5 min", remainingClock(3_900_000))
        assertEquals("0 s", remainingClock(-5))
        val now = Instant.parse("2026-12-05T10:00:00Z").toEpochMilli()
        assertEquals("Active now", lastActive("2026-12-05T09:59:30.000Z", now))
        assertEquals("Last active 25 min ago", lastActive("2026-12-05T09:35:00.000Z", now))
        assertEquals("Last active 2 h ago", lastActive("2026-12-05T08:00:00.000Z", now))
        assertEquals("Last active 3 days ago", lastActive("2026-12-02T10:00:00.000Z", now))
    }

    // ------------------------------------------------------------------------------------------ the sheet

    @Test
    fun nothingLeavesWithoutAPick_orWithANumberNotOffered() {
        val api = Fake()
        val m = model(api)
        m.approve()
        assertTrue(api.sent.isEmpty())
        m.pick(43)
        assertNull(m.state.value.pick)
        m.approve()
        assertTrue(api.sent.isEmpty())
        m.pick(42)
        m.approve()
        assertEquals(listOf<ApprovalAnswer>(ApprovalAnswer.Choice(42)), api.sent)
        assertEquals(ApproveStage.Approved(null), m.state.value.stage)
        assertFalse(m.loggedThisDeviceOut)
    }

    @Test
    fun nothingLeavesAfterTheRequestEnded() {
        var now = t0 + 60_000
        val api = Fake()
        val m = model(api, now = { now })
        m.pick(42)
        now = t0 + 5 * 60_000
        m.approve()
        assertTrue(api.sent.isEmpty())
        assertEquals(ApproveStage.Ended, m.state.value.stage)
        m.block()
        m.approve()
        assertTrue(api.sent.isEmpty())
    }

    @Test
    fun tickEndsTheRequestAtExpiry() {
        var now = t0 + 60_000
        val m = model(Fake(), now = { now })
        m.tick()
        assertEquals(ApproveStage.Ask, m.state.value.stage)
        assertEquals(4 * 60_000L, m.state.value.leftMs)
        now = t0 + 5 * 60_000 + 1
        m.tick()
        assertEquals(ApproveStage.Ended, m.state.value.stage)
        m.pick(42)
        assertNull(m.state.value.pick)
    }

    @Test
    fun aDoubleTapSendsOneAnswer() {
        val api = Fake().apply { gate = CompletableDeferred() }
        val m = model(api)
        m.pick(42)
        m.approve()
        m.approve()
        m.block()
        assertTrue(m.state.value.busy)
        assertEquals(1, api.sent.size)
        api.gate!!.complete(Unit)
        assertEquals(ApproveStage.Approved(null), m.state.value.stage)
    }

    @Test
    fun aWrongNumberIsBlocked_andABlockIsABlock() {
        val api = Fake().apply { answer = { "blocked" } }
        val m = model(api)
        m.pick(17)
        m.approve()
        assertEquals(ApproveStage.Blocked(wrong = true), m.state.value.stage)
        val m2 = model(Fake())
        m2.block()
        assertEquals(ApproveStage.Blocked(wrong = false), m2.state.value.stage)
    }

    @Test
    fun approvedForABlockIsNeverShownAsApproved() {
        val api = Fake().apply { answer = { "approved" } }
        val m = model(api)
        m.block()
        assertEquals(ApproveStage.Ask, m.state.value.stage)
        assertEquals(LoginApproveCopy.SEND_FAILED, m.state.value.error)
    }

    @Test
    fun anUnreadableOutcomeIsAnErrorNotApproved() {
        val api = Fake().apply { answer = { throw IllegalArgumentException("approval: outcome") } }
        val m = model(api)
        m.pick(42)
        m.approve()
        assertEquals(ApproveStage.Ask, m.state.value.stage)
        assertEquals(LoginApproveCopy.SEND_FAILED, m.state.value.error)
        assertFalse(m.state.value.busy)
    }

    @Test
    fun atTheLimit_theChooser_thenTheChosenDevice() {
        val api = Fake()
        var first = true
        api.answer = { a ->
            if (first) {
                first = false
                throw refusal(409, "too-many-devices", sessionsJson)
            }
            if (a is ApprovalAnswer.Choice) "approved" else "blocked"
        }
        val m = model(api, approval(atLimit = true))
        m.pick(42)
        m.approve()
        val choose = m.state.value.stage as ApproveStage.Choose
        assertEquals(listOf(meId, otherId), choose.sessions.map { it.id })
        assertEquals(3, choose.max)
        // No device chosen, or one the server did not list: nothing leaves.
        m.confirmLogOut()
        m.chooseOut("3b6f1c1e-3d4a-4b5c-8d9e-0f1a2b3c4d5e")
        assertNull(m.state.value.out)
        m.confirmLogOut()
        assertEquals(1, api.sent.size)
        // "Yes" again from the chooser is not an answer without a device.
        m.approve()
        assertEquals(1, api.sent.size)
        m.chooseOut(otherId)
        m.confirmLogOut()
        assertEquals(ApprovalAnswer.Choice(42, otherId), api.sent.last())
        val done = m.state.value.stage as ApproveStage.Approved
        assertEquals(otherId, done.out?.id)
        assertFalse(m.loggedThisDeviceOut)
    }

    @Test
    fun choosingThisDeviceLogsItOut_andOneDeviceDoesToo() {
        val api = Fake()
        var first = true
        api.answer = { a ->
            if (first) {
                first = false
                throw refusal(409, "too-many-devices", sessionsJson)
            }
            if (a is ApprovalAnswer.Choice) "approved" else "blocked"
        }
        val m = model(api)
        m.pick(88)
        m.approve()
        m.chooseOut(meId)
        m.confirmLogOut()
        assertTrue(m.loggedThisDeviceOut)
        val one = model(Fake(), approval(oneDevice = true))
        one.pick(17)
        one.approve()
        assertTrue(one.loggedThisDeviceOut)
    }

    @Test
    fun aSessionListThatDoesNotReadIsNoChooser() {
        val api = Fake().apply { answer = { throw refusal(409, "too-many-devices", """{"error":"too-many-devices","sessions":[]}""") } }
        val m = model(api)
        m.pick(42)
        m.approve()
        assertEquals(ApproveStage.Ask, m.state.value.stage)
        assertEquals(LoginApproveCopy.SEND_FAILED, m.state.value.error)
    }

    @Test
    fun refusals() {
        val ended = model(Fake().apply { answer = { throw refusal(409, "approval-ended", """{"error":"approval-ended","outcome":"expired"}""") } })
        ended.pick(42)
        ended.approve()
        assertEquals(ApproveStage.Ended, ended.state.value.stage)

        val capped = model(Fake().apply { answer = { throw refusal(429, "slow-down", reason = "approvals") } })
        capped.pick(42)
        capped.approve()
        assertEquals(LoginApproveCopy.TOO_MANY_APPROVALS, capped.state.value.cantDo)
        assertEquals(ApproveStage.Ask, capped.state.value.stage)
        capped.closeCantDo()
        assertNull(capped.state.value.cantDo)

        val slow = model(Fake().apply { answer = { throw refusal(429, "slow-down", reason = "login") } })
        slow.pick(42)
        slow.approve()
        assertNull(slow.state.value.cantDo)
        assertEquals(LoginApproveCopy.SEND_FAILED, slow.state.value.error)

        val net = model(Fake().apply { answer = { throw java.io.IOException("down") } })
        net.block()
        assertEquals(ApproveStage.Ask, net.state.value.stage)
        assertEquals(LoginApproveCopy.SEND_FAILED, net.state.value.error)
    }

    // ------------------------------------------------------------------------------------------ the list

    @Test
    fun approvals_newestNotClosed_failureKeepsTheList() {
        val second = approval().copy(id = otherId)
        val api = Fake().apply { list = { listOf(approval(), second) } }
        val h = LoginApprovalsModel(api, scope)
        assertNull(h.current.value)
        h.refresh()
        assertEquals(id, h.current.value?.id)
        h.dismiss(id)
        assertEquals(otherId, h.current.value?.id)
        api.list = { throw java.io.IOException("down") }
        h.refresh()
        assertEquals(otherId, h.current.value?.id)
        api.list = { listOf(approval(), second) }
        h.refresh()
        assertEquals(otherId, h.current.value?.id)
        h.dismiss(otherId)
        assertNull(h.current.value)
    }

    // ------------------------------------------------------------------------------------------ the routes

    @Test
    fun endpoints_callTheWebsRoutes() = runBlocking {
        val requests = Collections.synchronizedList(mutableListOf<String>())
        var decide: Pair<HttpStatusCode, String> = HttpStatusCode.OK to """{"outcome":"approved"}"""
        val api = X2fApiEndpoints(
            trader = X2fSite(baseUrlProvider = { "https://x2f.example" }),
            engine = MockEngine { req ->
                val body = (req.body as? io.ktor.http.content.TextContent)?.text ?: ""
                requests += "${req.method.value} ${req.url.encodedPath} $body"
                val (status, text) = when ("${req.method.value} ${req.url.encodedPath}") {
                    "GET /v1/account/approvals" -> HttpStatusCode.OK to "[${approvalJson()}]"
                    "POST /v1/account/approvals/$id" -> decide
                    "GET /v1/account/security/devices" -> HttpStatusCode.OK to """{"oneDevice":false,"maxDevices":5}"""
                    else -> HttpStatusCode.NotFound to """{"error":"not-found"}"""
                }
                respond(text, status, headersOf(HttpHeaders.ContentType, "application/json"))
            },
            cookies = X2fCookieJar(),
        ).asLoginApproveApi()
        assertEquals(listOf(approval()), api.list())
        assertEquals("approved", api.decide(id, ApprovalAnswer.Choice(42)))
        decide = HttpStatusCode.OK to """{"outcome":"blocked"}"""
        assertEquals("blocked", api.decide(id, ApprovalAnswer.Block))
        assertEquals(5, api.maxDevices())
        assertTrue(requests.toString(), requests.contains("""POST /v1/account/approvals/$id {"choice":42}"""))
        assertTrue(requests.toString(), requests.contains("""POST /v1/account/approvals/$id {"block":true}"""))
        // The real refusal reaches the model with its sessions (the chooser reads the raw body).
        decide = HttpStatusCode.Conflict to sessionsJson
        val e = runCatching { api.decide(id, ApprovalAnswer.Choice(42)) }.exceptionOrNull() as X2fApiException
        assertEquals("too-many-devices", e.error.code)
        assertNotNull(parseApprovalSessions(e.body?.raw))
        decide = HttpStatusCode.TooManyRequests to """{"error":"slow-down","reason":"approvals"}"""
        val slow = runCatching { api.decide(id, ApprovalAnswer.Choice(42)) }.exceptionOrNull() as X2fApiException
        assertEquals(429, slow.status)
        assertEquals("approvals", (slow.body?.reason as? JsonPrimitive)?.content)
        decide = HttpStatusCode.OK to """{"outcome":"ok"}"""
        assertTrue(runCatching { api.decide(id, ApprovalAnswer.Choice(42)) }.isFailure)
    }
}
