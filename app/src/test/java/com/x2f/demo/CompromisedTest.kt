package com.x2f.demo

import com.x2f.demo.core.network.ApiErrorBody
import com.x2f.demo.core.network.CompromisedReportRequest
import com.x2f.demo.core.network.CompromisedTicketDto
import com.x2f.demo.core.network.X2fApiEndpoints
import com.x2f.demo.core.network.X2fApiError
import com.x2f.demo.core.network.X2fApiException
import com.x2f.demo.core.network.X2fSite
import com.x2f.demo.core.state.COMPROMISED_METHODS
import com.x2f.demo.core.state.COMPROMISED_METHOD_LABEL
import com.x2f.demo.core.state.COMPROMISED_NAME_MAX
import com.x2f.demo.core.state.COMPROMISED_NOTE_MAX
import com.x2f.demo.core.state.CantDoTitle
import com.x2f.demo.core.state.CompromisedApi
import com.x2f.demo.core.state.CompromisedCopy
import com.x2f.demo.core.state.CompromisedForm
import com.x2f.demo.core.state.CompromisedStep
import com.x2f.demo.core.state.CompromisedViewModel
import com.x2f.demo.core.state.compromisedModeratorLink
import com.x2f.demo.core.state.compromisedTicketLabel
import com.x2f.demo.core.state.waitSentence
import io.ktor.client.engine.mock.MockEngine
import io.ktor.client.engine.mock.respond
import io.ktor.client.engine.mock.toByteArray
import io.ktor.http.HttpHeaders
import io.ktor.http.HttpMethod
import io.ktor.http.HttpStatusCode
import io.ktor.http.headersOf
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.cancel
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.runCurrent
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/** "My account has been compromised" (web screens/auth/Compromised.tsx, POST /v1/tickets/compromised). */
@OptIn(ExperimentalCoroutinesApi::class)
class CompromisedTest {
    private val scope = TestScope(StandardTestDispatcher())

    @After
    fun tearDown() = scope.cancel()

    // ── the words and the rules ──

    @Test
    fun theMethodsAndLabelsAreTheWebs() {
        assertEquals(listOf("passkey", "security-key", "pgp", "authenticator", "recovery-code"), COMPROMISED_METHODS)
        assertEquals(listOf("Passkey", "Security key", "PGP key", "Authenticator app", "Recovery code"), COMPROMISED_METHODS.map { COMPROMISED_METHOD_LABEL.getValue(it) })
        assertEquals("CT-42", compromisedTicketLabel(42))
        assertEquals("Freeze Aurora now?", CompromisedCopy.confirmTitle("Aurora"))
        assertEquals("Nobody can use Aurora now", CompromisedCopy.frozenTitle("Aurora"))
        assertEquals("This report can't be sent yet", CantDoTitle.COMPROMISED)
        assertEquals(2000, COMPROMISED_NOTE_MAX)
        assertEquals(256, COMPROMISED_NAME_MAX)
        assertEquals(4, CompromisedCopy.EFFECTS.size)
        assertEquals(4, CompromisedCopy.STEPS.size)
    }

    @Test
    fun theHintAsksForTheNameFirst_thenOneTick() {
        assertEquals(CompromisedCopy.NEED_NAME, CompromisedForm().hint)
        assertEquals(CompromisedCopy.NEED_NAME, CompromisedForm(name = "   ", none = true).hint)
        assertEquals(CompromisedCopy.NEED_TICK, CompromisedForm(name = "aurora").hint)
        assertNull(CompromisedForm(name = "aurora", none = true).hint)
        assertNull(CompromisedForm(name = "aurora", have = listOf("pgp")).hint)
    }

    @Test
    fun noneOfTheseAndAMethodExcludeEachOther() {
        val f = CompromisedForm(name = "aurora").toggle("pgp", true).toggle("passkey", true)
        assertEquals(listOf("pgp", "passkey"), f.have)
        // Ticked twice: once (the web moves it to the end).
        assertEquals(listOf("passkey", "pgp"), f.toggle("pgp", true).have)
        val none = f.pickNone(true)
        assertTrue(none.none)
        assertTrue(none.have.isEmpty())
        val back = none.toggle("authenticator", true)
        assertFalse(back.none)
        assertEquals(listOf("authenticator"), back.have)
        // Unticking None keeps the (empty) methods; unticking a method drops only it.
        assertFalse(none.pickNone(false).none)
        assertEquals(listOf("passkey"), f.toggle("pgp", false).have)
        // An unknown kind is never ticked.
        assertTrue(CompromisedForm().toggle("password", true).have.isEmpty())
    }

    @Test
    fun theReportSendsTheTrimmedNameTheMethodsInTheirOrderAndTheTrimmedComment() {
        val f = CompromisedForm(name = "  aurora ", have = listOf("recovery-code", "passkey"), note = "  lost my phone \n")
        assertEquals(CompromisedReportRequest("aurora", listOf("passkey", "recovery-code"), "lost my phone"), f.request())
        assertEquals("Passkey, Recovery code", f.stillHave)
        assertEquals(CompromisedCopy.NONE, CompromisedForm(name = "a", none = true).stillHave)
        assertEquals("lost my phone", f.commentShown)
        assertEquals(CompromisedCopy.NO_COMMENT, CompromisedForm(note = "  ").commentShown)
        assertEquals(CompromisedReportRequest("a", emptyList(), ""), CompromisedForm(name = "a", none = true).request())
    }

    @Test
    fun onlyAnHttpsModeratorLinkIsShown() {
        assertEquals("https://matrix.to/#/@mod:x2f", compromisedModeratorLink(JsonPrimitive("https://matrix.to/#/@mod:x2f")))
        assertEquals("HTTPS://t.me/x2fmod", compromisedModeratorLink(JsonPrimitive("HTTPS://t.me/x2fmod")))
        assertNull(compromisedModeratorLink(JsonPrimitive("http://t.me/x2fmod")))
        assertNull(compromisedModeratorLink(JsonPrimitive("javascript:alert(1)")))
        assertNull(compromisedModeratorLink(JsonPrimitive(5)))
        assertNull(compromisedModeratorLink(null))
    }

    @Test
    fun nothingTypedIsPrinted() {
        val r = CompromisedReportRequest("aurora-secret", listOf("pgp"), "my comment")
        val f = CompromisedForm(name = "aurora-secret", note = "my comment")
        for (text in listOf(r.toString(), f.toString())) {
            assertFalse(text, text.contains("aurora-secret"))
            assertFalse(text, text.contains("my comment"))
        }
    }

    // ── the view model ──

    private class Api : CompromisedApi {
        val sent = mutableListOf<CompromisedReportRequest>()
        val answers = ArrayDeque<Any>()
        var gate: CompletableDeferred<Unit>? = null
        override suspend fun report(body: CompromisedReportRequest): CompromisedTicketDto {
            sent += body
            gate?.await()
            val a = answers.removeFirst()
            if (a is Exception) throw a
            return a as CompromisedTicketDto
        }
    }

    private fun refusal(status: Int, code: String, retry: Long? = null): X2fApiException {
        val body = ApiErrorBody(error = code, retryAfterSeconds = retry)
        return X2fApiException(status, X2fApiError.from(body, null), body, "POST", "/v1/tickets/compromised")
    }

    private fun vm(api: Api) = CompromisedViewModel(api, scope)

    private fun CompromisedViewModel.fillIn() {
        setName(" aurora ")
        toggle("pgp", true)
    }

    @Test
    fun theFormGoesToTheCheckOnlyWhenItMaySend_andBackKeepsWhatWasTyped() {
        val m = vm(Api())
        m.next()
        assertEquals(CompromisedStep.Form, m.state.value.step)
        m.setName("aurora")
        m.next()
        assertEquals(CompromisedStep.Form, m.state.value.step)
        m.toggle("pgp", true)
        m.setNote("x".repeat(3000))
        assertEquals(COMPROMISED_NOTE_MAX, m.state.value.form.note.length)
        m.setName("n".repeat(300))
        assertEquals(COMPROMISED_NAME_MAX, m.state.value.form.name.length)
        m.setName("aurora")
        m.next()
        assertEquals(CompromisedStep.Confirm, m.state.value.step)
        m.edit()
        assertEquals(CompromisedStep.Form, m.state.value.step)
        assertEquals("aurora", m.state.value.form.name)
        assertEquals(listOf("pgp"), m.state.value.form.have)
    }

    @Test
    fun freezeSendsOnce_andTheTicketIsShown() {
        val api = Api()
        val m = vm(api)
        m.fillIn()
        // Not from the form: nothing is sent.
        m.freeze()
        scope.runCurrent()
        assertTrue(api.sent.isEmpty())
        m.next()
        api.gate = CompletableDeferred()
        api.answers += CompromisedTicketDto(7, JsonPrimitive("https://matrix.to/#/@mod:x2f"))
        m.freeze()
        m.freeze()
        scope.runCurrent()
        assertTrue(m.state.value.busy)
        m.edit() // held while sending
        assertEquals(CompromisedStep.Confirm, m.state.value.step)
        api.gate!!.complete(Unit)
        scope.runCurrent()
        assertEquals(listOf(CompromisedReportRequest("aurora", listOf("pgp"), "")), api.sent)
        assertEquals(CompromisedStep.Frozen(7, "https://matrix.to/#/@mod:x2f"), m.state.value.step)
        assertFalse(m.state.value.busy)
    }

    @Test
    fun aWaitOpensCantDo_anyOtherFailureSaysTryAgain() {
        val api = Api()
        val m = vm(api)
        m.fillIn()
        m.next()
        api.answers += refusal(429, "slow-down", 120)
        m.freeze()
        scope.runCurrent()
        val sheet = m.state.value.refusal!!
        assertEquals(CantDoTitle.COMPROMISED, sheet.title)
        assertEquals(waitSentence(120), sheet.body)
        assertEquals("slow-down", sheet.from)
        assertNull(m.state.value.fault)
        assertEquals(CompromisedStep.Confirm, m.state.value.step)
        m.closeRefusal()
        assertNull(m.state.value.refusal)
        assertNull(m.state.value.fault)

        api.answers += refusal(503, "busy", 30)
        m.freeze()
        scope.runCurrent()
        assertEquals("busy", m.state.value.refusal!!.from)
        m.closeRefusal()

        api.answers += refusal(400, "bad-request")
        m.freeze()
        scope.runCurrent()
        assertNull(m.state.value.refusal)
        assertEquals(CompromisedCopy.FAILED, m.state.value.fault)

        api.answers += IllegalStateException("offline")
        m.freeze()
        scope.runCurrent()
        assertEquals(CompromisedCopy.FAILED, m.state.value.fault)

        // A new try clears the line first.
        api.answers += CompromisedTicketDto(8, null)
        m.freeze()
        scope.runCurrent()
        assertNull(m.state.value.fault)
        assertEquals(CompromisedStep.Frozen(8, null), m.state.value.step)
    }

    // ── the wire ──

    @Test
    fun theRouteIsPublicPost_withTheWebsBody() = runBlocking {
        var seen: Pair<HttpMethod, String>? = null
        var body = ""
        val engine = MockEngine { req ->
            seen = req.method to req.url.encodedPath
            body = String(req.body.toByteArray())
            respond("""{"number":12,"moderatorUrl":null}""", HttpStatusCode.Accepted, headersOf(HttpHeaders.ContentType, "application/json"))
        }
        val e = X2fApiEndpoints(X2fSite(baseUrlProvider = { "https://api.example" }), engine = engine)
        val r = e.tickets.compromised(CompromisedReportRequest("aurora", listOf("pgp"), ""))
        assertEquals(HttpMethod.Post to "/v1/tickets/compromised", seen)
        val j = Json.parseToJsonElement(body).jsonObject
        assertEquals(setOf("loginName", "methodsLeft", "comment"), j.keys)
        assertEquals(JsonPrimitive("aurora"), j["loginName"])
        assertEquals(listOf(JsonPrimitive("pgp")), j["methodsLeft"]!!.jsonArray.toList())
        assertEquals(12L, r.number)
        assertNull(compromisedModeratorLink(r.moderatorUrl))
        e.close()
    }
}
