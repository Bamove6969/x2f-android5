package com.x2f.demo

import com.x2f.demo.core.auth.PasskeyAssertionPayload
import com.x2f.demo.core.auth.PasskeyAuthenticator
import com.x2f.demo.core.auth.PasskeyChallengeRequest
import com.x2f.demo.core.auth.PasskeyOutcome
import com.x2f.demo.core.auth.PasskeyRegistrationPayload
import com.x2f.demo.core.network.X2fApiEndpoints
import com.x2f.demo.core.network.X2fSite
import com.x2f.demo.core.security.DeviceKeyProvider
import com.x2f.demo.core.security.DeviceSessionProofSigner
import com.x2f.demo.core.security.SENSITIVE_ROUTES
import com.x2f.demo.core.security.SessionProofCodec
import com.x2f.demo.core.state.LiveAuthErrors
import com.x2f.demo.core.state.LiveAuthPhase
import com.x2f.demo.core.state.LiveAuthViewModel
import com.x2f.demo.core.state.LoginMethodRule
import com.x2f.demo.model.DemoRoute
import com.x2f.demo.ui.screens.liveAuthRouteFor
import io.ktor.client.engine.mock.MockEngine
import io.ktor.client.engine.mock.respond
import io.ktor.client.request.HttpRequestData
import io.ktor.http.HttpHeaders
import io.ktor.http.HttpStatusCode
import io.ktor.http.content.TextContent
import io.ktor.http.headersOf
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.security.KeyPair
import java.security.KeyPairGenerator
import java.security.spec.ECGenParameterSpec
import java.util.Collections

class LiveAuthViewModelTest {

    private val requests: MutableList<HttpRequestData> = Collections.synchronizedList(mutableListOf())
    /** "POST /v1/..." → answers in order; the last one repeats. */
    private val answers = mutableMapOf<String, ArrayDeque<Pair<Int, String>>>()

    private fun on(route: String, status: Int, body: String) {
        answers.getOrPut(route) { ArrayDeque() }.addLast(status to body)
    }

    private val engine = MockEngine { request ->
        requests += request
        val key = "${request.method.value} ${request.url.encodedPath}"
        val queue = answers[key]
        val (status, body) = when {
            queue == null -> 404 to """{"error":"not-found"}"""
            queue.size > 1 -> queue.removeFirst()
            else -> queue.first()
        }
        respond(body, HttpStatusCode.fromValue(status), headersOf(HttpHeaders.ContentType, "application/json"))
    }

    private val api = X2fApiEndpoints(trader = X2fSite(baseUrlProvider = { "https://staging.x2f.example" }), engine = engine)

    private class SoftwareKeys : DeviceKeyProvider {
        private var pair: KeyPair? = null
        override fun keyPair(): KeyPair = pair ?: KeyPairGenerator.getInstance("EC")
            .apply { initialize(ECGenParameterSpec("secp256r1")) }.generateKeyPair().also { pair = it }
        override fun delete() { pair = null }
    }

    private class FakeAuthenticator : PasskeyAuthenticator {
        var next: PasskeyOutcome = PasskeyOutcome.Success(RESPONSE)
        val getOptions = mutableListOf<String>()
        val createOptions = mutableListOf<String>()
        override suspend fun getAssertion(requestOptionsJson: String): PasskeyOutcome = next.also { getOptions += requestOptionsJson }
        override suspend fun createCredential(creationOptionsJson: String): PasskeyOutcome = next.also { createOptions += creationOptionsJson }
        override suspend fun authenticate(request: PasskeyChallengeRequest, origin: String): PasskeyAssertionPayload = error("unused")
        override suspend fun register(request: PasskeyChallengeRequest, userDisplayName: String, origin: String): PasskeyRegistrationPayload =
            error("unused")
    }

    private val signer = DeviceSessionProofSigner(SoftwareKeys())
    private val authenticator = FakeAuthenticator()
    private val vm = LiveAuthViewModel(
        api = api,
        authenticator = authenticator,
        sessionSigner = signer,
        autoPollApproval = false,
        scope = CoroutineScope(SupervisorJob() + Dispatchers.Unconfined),
    )

    private val phase get() = vm.state.value.phase
    private fun req(route: String): List<HttpRequestData> = requests.filter { "${it.method.value} ${it.url.encodedPath}" == route }
    private fun body(r: HttpRequestData): JsonObject = Json.parseToJsonElement((r.body as TextContent).text).jsonObject
    private fun JsonObject.str(k: String) = getValue(k).jsonPrimitive.content

    private fun me(methods: String, termsCurrent: Boolean = true, setupOnly: Boolean = false, reveal: Boolean = false) =
        """{"tradeTag":"Aurora","kind":"trader","level":"full","methods":[$methods],"hasBackup":false,"suggestions":[],""" +
            """"termsCurrent":$termsCurrent,"setupOnly":$setupOnly,"recoveryCodeToShow":$reveal,"needsLoginName":false,"member":null}"""

    private fun startPasskeyRoutes() {
        on("POST /v1/login/webauthn/start", 200, """{"challengeId":"c-login","options":{"challenge":"AAAA","rpId":"x2f.example"}}""")
        on("POST /v1/register/webauthn/start", 200, """{"challengeId":"c-reg","options":{"challenge":"BBBB","rp":{"id":"x2f.example","name":"X2F"},"user":{"id":"dXNlcg","name":"Aurora","displayName":"Aurora"}}}""")
    }

    // ------------------------------------------------------------------ sign-up

    @Test
    fun signUpRunsTermsPasskeyAuthenticatorRecoveryCodeAndOnboardingEnd() = runBlocking {
        startPasskeyRoutes()
        on("GET /v1/terms", 200, """{"version":"2026-11-25"}""")
        on("POST /v1/register/webauthn/finish", 201, """{"tradeTag":"Aurora"}""")
        on("GET /v1/account/me", 200, me(""""passkey""""))
        on("GET /v1/account/me", 200, me(""""passkey","totp""""))
        on("GET /v1/account/me", 200, me(""""passkey","totp","recovery-codes""""))
        on("POST /v1/account/totp/start", 200, """{"challengeId":"t-1","otpauthUri":"otpauth://totp/X2F:Aurora?secret=JBSWY3DPEHPK3PXP","secret":"JBSWY3DPEHPK3PXP"}""")
        on("POST /v1/account/totp/finish", 200, """{"ok":true}""")
        on("POST /v1/account/recovery-codes", 200, """{"codes":["abandon ability able about above absent absorb abstract absurd abuse access accident account accuse achieve acid"]}""")
        on("POST /v1/account/onboarding/end", 200, """{"ok":true}""")

        vm.signUp(" Aurora ", "aurora-login", termsTicked = true)

        val finish = req("POST /v1/register/webauthn/finish").single()
        val fb = body(finish)
        assertEquals("c-reg", fb.str("challengeId"))
        assertEquals("2026-11-25", fb.str("acceptedTerms"))
        assertEquals(LiveAuthViewModel.DEFAULT_DEVICE_LABEL, fb.str("deviceLabel"))
        assertEquals(signer.sessionKeyHeader(), finish.headers[SessionProofCodec.SESSION_KEY_HEADER])
        assertEquals("https://staging.x2f.example", finish.headers[HttpHeaders.Origin])
        val start = body(req("POST /v1/register/webauthn/start").single())
        assertEquals("Aurora", start.str("tradeTag"))
        assertEquals("aurora-login", start.str("loginName"))
        assertEquals("passkey", start.str("kind"))
        assertEquals(LiveAuthPhase.SecondMethodRequired(signup = true), phase)
        assertEquals("Aurora", vm.state.value.tradeTag)

        vm.startTotp()
        val totp = phase as LiveAuthPhase.TotpEnrol
        assertTrue(totp.signup)
        assertFalse(totp.toString().contains("JBSWY3DPEHPK3PXP"))
        assertEquals(DemoRoute.SETUP_AUTHENTICATOR, liveAuthRouteFor(totp))
        // Inside the sign-up window: no confirm token.
        assertFalse(body(req("POST /v1/account/totp/start").single()).containsKey("confirmToken"))

        vm.finishTotp(" 123456 ")
        val tf = body(req("POST /v1/account/totp/finish").single())
        assertEquals("t-1", tf.str("challengeId"))
        assertEquals("123456", tf.str("code"))
        val rc = phase as LiveAuthPhase.RecoveryCode
        assertTrue(rc.signup)
        assertEquals(16, rc.code.split(" ").size)
        assertFalse(rc.toString().contains("abandon"))
        assertEquals(DemoRoute.RECOVERY_CODE, liveAuthRouteFor(rc))
        assertTrue(req("POST /v1/account/onboarding/end").isEmpty())

        vm.recoveryCodeSaved()
        assertEquals(1, req("POST /v1/account/onboarding/end").size)
        assertTrue(phase is LiveAuthPhase.SignedIn)
        assertNull(vm.state.value.error)
        assertFalse(vm.state.value.busy)
    }

    @Test
    fun signUpWithoutTheTermsTickSendsNothing() = runBlocking {
        vm.signUp("Aurora", "aurora-login", termsTicked = false)
        assertTrue(requests.isEmpty())
        assertEquals(LiveAuthErrors.TERMS_NOT_TICKED, vm.state.value.error?.code)
    }

    @Test
    fun signUpRefusalShowsTheServerCode() = runBlocking {
        startPasskeyRoutes()
        on("GET /v1/terms", 200, """{"version":"v1"}""")
        on("POST /v1/register/webauthn/finish", 409, """{"error":"names-unavailable"}""")
        vm.signUp("Aurora", "aurora-login", termsTicked = true)
        assertEquals("names-unavailable", vm.state.value.error?.code)
        assertTrue(req("GET /v1/account/me").isEmpty())
    }

    @Test
    fun onboardingEndRefusedForSecondMethodGoesBackToSecondMethod() = runBlocking {
        on("GET /v1/account/me", 200, me(""""passkey","totp","recovery-codes""""))
        on("POST /v1/account/onboarding/end", 409, """{"error":"second-method-required"}""")
        // A recovery-code phase from a sign-up, continued.
        startPasskeyRoutes()
        on("GET /v1/terms", 200, """{"version":"v1"}""")
        on("POST /v1/register/webauthn/finish", 201, """{"tradeTag":"Aurora"}""")
        vm.signUp("Aurora", "aurora-login", termsTicked = true)
        assertEquals(LiveAuthPhase.SecondMethodRequired(signup = true), phase)
    }

    // ------------------------------------------------------------------ sign-in

    @Test
    fun passkeyLoginSendsSessionKeyAndSignsIn() = runBlocking {
        startPasskeyRoutes()
        on("POST /v1/login/webauthn/finish", 200, """{"status":"ok"}""")
        on("GET /v1/account/me", 200, me(""""passkey","totp","recovery-codes""""))

        vm.signInWithPasskey("")

        // Discoverable: `start {}`.
        assertEquals(JsonObject(emptyMap()), body(req("POST /v1/login/webauthn/start").single()))
        val finish = req("POST /v1/login/webauthn/finish").single()
        assertEquals(signer.sessionKeyHeader(), finish.headers[SessionProofCodec.SESSION_KEY_HEADER])
        assertEquals("c-login", body(finish).str("challengeId"))
        assertEquals("AAAA", Json.parseToJsonElement(authenticator.getOptions.single()).jsonObject.str("challenge"))
        assertEquals("Aurora", (phase as LiveAuthPhase.SignedIn).me.tradeTag)
    }

    @Test
    fun loginWithoutDeviceKeySendsNoSessionKeyHeader() = runBlocking {
        val unbound = LiveAuthViewModel(api, authenticator, sessionSigner = null, autoPollApproval = false,
            scope = CoroutineScope(SupervisorJob() + Dispatchers.Unconfined))
        startPasskeyRoutes()
        on("POST /v1/login/webauthn/finish", 200, """{"status":"ok"}""")
        on("GET /v1/account/me", 200, me(""""passkey","totp""""))
        unbound.signInWithPasskey("aurora-login")
        assertEquals("aurora-login", body(req("POST /v1/login/webauthn/start").single()).str("loginName"))
        assertNull(req("POST /v1/login/webauthn/finish").single().headers[SessionProofCodec.SESSION_KEY_HEADER])
        assertTrue(unbound.state.value.phase is LiveAuthPhase.SignedIn)
    }

    @Test
    fun cancelledCeremonyIsNotAnErrorAndSendsNoFinish() = runBlocking {
        startPasskeyRoutes()
        authenticator.next = PasskeyOutcome.Cancelled
        vm.signInWithPasskey(null)
        assertTrue(req("POST /v1/login/webauthn/finish").isEmpty())
        assertNull(vm.state.value.error)
    }

    @Test
    fun androidRefusalAndServerRefusalAreReported() = runBlocking {
        startPasskeyRoutes()
        authenticator.next = PasskeyOutcome.DomError("NotAllowedError")
        vm.signInWithPasskey(null)
        assertEquals("passkey-dom-NotAllowedError", vm.state.value.error?.code)

        authenticator.next = PasskeyOutcome.Success(RESPONSE)
        on("POST /v1/login/webauthn/finish", 401, """{"error":"webauthn-failed"}""")
        vm.signInWithPasskey(null)
        assertEquals("webauthn-failed", vm.state.value.error?.code)
    }

    @Test
    fun staleTermsAreAcceptedWithTheServersVersion() = runBlocking {
        startPasskeyRoutes()
        on("POST /v1/login/webauthn/finish", 200, """{"status":"ok"}""")
        on("GET /v1/account/me", 200, me(""""passkey","totp"""", termsCurrent = false))
        on("GET /v1/account/me", 200, me(""""passkey","totp""""))
        on("GET /v1/terms", 200, """{"version":"2026-12-01"}""")
        on("POST /v1/account/terms", 204, "")

        vm.signInWithPasskey(null)
        assertEquals(LiveAuthPhase.TermsRequired("2026-12-01"), phase)
        vm.acceptTerms()
        assertEquals("2026-12-01", body(req("POST /v1/account/terms").single()).str("version"))
        assertTrue(phase is LiveAuthPhase.SignedIn)
    }

    @Test
    fun terms403FromAnyCallCarriesItsVersion() = runBlocking {
        on("GET /v1/account/me", 403, """{"error":"terms-required","version":"v9"}""")
        vm.refresh()
        assertEquals(LiveAuthPhase.TermsRequired("v9"), phase)
    }

    @Test
    fun setupOnlySessionNeedsASecondMethodWithAConfirm() = runBlocking {
        on("GET /v1/account/me", 200, me(""""passkey"""", setupOnly = true))
        vm.refresh()
        assertEquals(LiveAuthPhase.SecondMethodRequired(signup = false), phase)

        // Outside the sign-up window the server wants a confirm token for add-method:totp.
        on("POST /v1/account/totp/start", 403, """{"error":"confirm-required"}""")
        on("POST /v1/account/totp/start", 200, """{"challengeId":"t-2","otpauthUri":"otpauth://totp/x","secret":"ABCD"}""")
        on("POST /v1/confirm/webauthn/start", 200, """{"challengeId":"c-conf","options":{"challenge":"CCCC"}}""")
        on("POST /v1/confirm/webauthn/finish", 200, """{"confirmToken":"tok-1"}""")
        vm.startTotp()
        val action = body(req("POST /v1/confirm/webauthn/start").single()).getValue("action").jsonObject
        assertEquals("add-method", action.str("kind"))
        assertEquals("totp", action.str("method"))
        val starts = req("POST /v1/account/totp/start")
        assertEquals(2, starts.size)
        assertEquals("tok-1", body(starts[1]).str("confirmToken"))
        assertEquals("t-2", (phase as LiveAuthPhase.TotpEnrol).challengeId)

        vm.cancelTotp()
        assertEquals(LiveAuthPhase.SecondMethodRequired(signup = false), phase)
    }

    @Test
    fun wrongTotpCodeStaysOnTheEnrolment() = runBlocking {
        on("GET /v1/account/me", 200, me(""""passkey"""", setupOnly = true))
        on("POST /v1/account/totp/start", 200, """{"challengeId":"t-3","otpauthUri":"otpauth://totp/x","secret":"ABCD"}""")
        on("POST /v1/account/totp/finish", 401, """{"error":"code-invalid"}""")
        vm.refresh()
        vm.startTotp()
        vm.finishTotp("000000")
        assertEquals("code-invalid", vm.state.value.error?.code)
        assertTrue(phase is LiveAuthPhase.TotpEnrol)
    }

    @Test
    fun newDeviceWaitsForApprovalThenSignsIn() = runBlocking {
        startPasskeyRoutes()
        on("POST /v1/login/webauthn/finish", 200, """{"status":"approve-on-device","approvalId":"ap-1","number":42,"expiresAt":"2026-12-03T10:05:00.000Z"}""")
        on("POST /v1/login/approval/ap-1/poll", 200, """{"status":"waiting","expiresAt":"2026-12-03T10:05:00.000Z"}""")
        on("POST /v1/login/approval/ap-1/poll", 200, """{"status":"ok","loggedOut":[]}""")
        on("GET /v1/account/me", 200, me(""""passkey","totp""""))

        vm.signInWithPasskey(null)
        assertEquals(LiveAuthPhase.AwaitingApproval("ap-1", 42, "2026-12-03T10:05:00.000Z"), phase)
        assertFalse(vm.pollApprovalOnce())
        assertTrue(vm.pollApprovalOnce())
        assertTrue(phase is LiveAuthPhase.SignedIn)
        // The poll that opens the session carries the device key too.
        req("POST /v1/login/approval/ap-1/poll").forEach {
            assertEquals(signer.sessionKeyHeader(), it.headers[SessionProofCodec.SESSION_KEY_HEADER])
        }
    }

    @Test
    fun blockedApprovalLogsOut() = runBlocking {
        startPasskeyRoutes()
        on("POST /v1/login/webauthn/finish", 200, """{"status":"approve-on-device","approvalId":"ap-2","number":17,"expiresAt":"x"}""")
        on("POST /v1/login/approval/ap-2/poll", 200, """{"status":"blocked"}""")
        vm.signInWithPasskey(null)
        assertTrue(vm.pollApprovalOnce())
        assertEquals(LiveAuthPhase.LoggedOut, phase)
        assertEquals(LiveAuthErrors.APPROVAL_BLOCKED, vm.state.value.error?.code)
    }

    @Test
    fun cancelledApprovalTellsTheServer() = runBlocking {
        startPasskeyRoutes()
        on("POST /v1/login/webauthn/finish", 200, """{"status":"approve-on-device","approvalId":"ap-3","number":11,"expiresAt":"x"}""")
        on("POST /v1/login/approval/ap-3/cancel", 200, """{"ok":true}""")
        vm.signInWithPasskey(null)
        vm.cancelApproval()
        assertEquals(1, req("POST /v1/login/approval/ap-3/cancel").size)
        assertEquals(LiveAuthPhase.LoggedOut, phase)
    }

    @Test
    fun recoveryCodeLoginShowsTheReplacementCodeOnce() = runBlocking {
        on("POST /v1/login/backup", 200, """{"status":"ok"}""")
        on("GET /v1/account/me", 200, me(""""passkey","totp","recovery-codes"""", reveal = true))
        on("GET /v1/account/me", 200, me(""""passkey","totp","recovery-codes""""))
        on("POST /v1/account/recovery-code/reveal", 200, """{"code":"one two three"}""")

        vm.signInWithRecoveryCode(" aurora-login ", " my old code ")
        val b = req("POST /v1/login/backup").single()
        val json = body(b)
        assertEquals("aurora-login", json.str("loginName"))
        assertEquals("recovery-code", json.str("kind"))
        assertEquals("my old code", json.str("code"))
        assertEquals(LiveAuthViewModel.DEFAULT_DEVICE_LABEL, json.str("deviceLabel"))
        assertEquals(signer.sessionKeyHeader(), b.headers[SessionProofCodec.SESSION_KEY_HEADER])
        val rc = phase as LiveAuthPhase.RecoveryCode
        assertFalse(rc.signup)
        assertEquals("one two three", rc.code)

        vm.recoveryCodeSaved()
        assertTrue(phase is LiveAuthPhase.SignedIn)
        assertEquals(1, req("POST /v1/account/recovery-code/reveal").size)
        // Not a sign-up: no onboarding end.
        assertTrue(req("POST /v1/account/onboarding/end").isEmpty())
    }

    @Test
    fun wrongRecoveryCodeIsReported() = runBlocking {
        on("POST /v1/login/backup", 401, """{"error":"credentials-invalid"}""")
        vm.signInWithRecoveryCode("aurora-login", "nope")
        assertEquals("credentials-invalid", vm.state.value.error?.code)
        assertTrue(req("GET /v1/account/me").isEmpty())
    }

    // ------------------------------------------------------------------ session state

    @Test
    fun noSessionIsLoggedOut() = runBlocking {
        on("GET /v1/account/me", 401, """{"error":"not-authenticated"}""")
        vm.refresh()
        assertEquals(LiveAuthPhase.LoggedOut, phase)
        assertNull(vm.state.value.error)
    }

    @Test
    fun boundSessionRenewsItsProofThenReads() = runBlocking {
        val challenge = "A".repeat(75)
        val session = "0b9f2a64-8c39-4a52-9d55-1f6f0c2b7e10"
        on("GET /v1/account/me", 401, """{"error":"session-proof-required"}""")
        on("GET /v1/account/me", 200, me(""""passkey","totp""""))
        on("POST /v1/account/session/proof/challenge", 200, """{"challenge":"$challenge","session":"$session"}""")
        on("POST /v1/account/session/proof", 200, """{"boundUntil":"2026-12-03T10:10:00.000Z"}""")

        vm.refresh()
        assertTrue(phase is LiveAuthPhase.SignedIn)
        val proof = body(req("POST /v1/account/session/proof").single())
        assertEquals(challenge, proof.str("challenge"))
        val spki = signer.publicKeySpki()
        val msg = SessionProofCodec.message("https://staging.x2f.example", session, challenge)
        assertTrue(SessionProofCodec.verify(spki, msg, proof.str("signature")))
    }

    @Test
    fun deviceBoundFlagOffMeansNoRenewalPossible() = runBlocking {
        // Flag off, the proof routes are 404; a session-proof-required answer can then only mean the session is unusable.
        on("GET /v1/account/me", 401, """{"error":"session-proof-required"}""")
        vm.refresh()
        assertEquals(LiveAuthPhase.LoggedOut, phase)
        assertEquals(LiveAuthErrors.SESSION_PROOF_FAILED, vm.state.value.error?.code)
        assertEquals(1, req("POST /v1/account/session/proof/challenge").size)
        assertTrue(req("POST /v1/account/session/proof").isEmpty())
    }

    @Test
    fun logoutPostsAndEndsLoggedOut() = runBlocking {
        on("GET /v1/account/me", 200, me(""""passkey","totp""""))
        on("POST /v1/logout", 200, """{"ok":true}""")
        vm.refresh()
        vm.logout()
        val r = req("POST /v1/logout").single()
        assertEquals("https://staging.x2f.example", r.headers[HttpHeaders.Origin])
        assertEquals(LiveAuthPhase.LoggedOut, phase)
    }

    @Test
    fun networkFailureIsAnErrorNotACrash() = runBlocking {
        val broken = X2fApiEndpoints(trader = X2fSite(baseUrlProvider = { "https://staging.x2f.example" }), engine = MockEngine { error("offline") })
        val v = LiveAuthViewModel(broken, authenticator, signer, autoPollApproval = false, scope = CoroutineScope(SupervisorJob() + Dispatchers.Unconfined))
        v.refresh()
        assertEquals(LiveAuthErrors.NETWORK, v.state.value.error?.code)
        assertFalse(v.state.value.busy)
    }

    // ------------------------------------------------------------------ pure rules

    @Test
    fun loginMethodRuleMatchesTheServer() {
        assertFalse(LoginMethodRule.enough(listOf("passkey")))
        assertFalse(LoginMethodRule.enough(listOf("passkey", "recovery-codes")))
        assertFalse(LoginMethodRule.enough(listOf("totp", "recovery-codes")))
        assertTrue(LoginMethodRule.enough(listOf("passkey", "totp")))
        assertTrue(LoginMethodRule.enough(listOf("pgp", "security-key")))
    }

    @Test
    fun secretPhasesHaveSecureRoutes() {
        val totp = LiveAuthPhase.TotpEnrol("c", "otpauth://x", "S", signup = true)
        val code = LiveAuthPhase.RecoveryCode("a b c", signup = false)
        for (p in listOf(totp, code)) {
            assertTrue(p.showsSecret)
            assertTrue(liveAuthRouteFor(p)!! in SENSITIVE_ROUTES)
        }
        assertNull(liveAuthRouteFor(LiveAuthPhase.LoggedOut))
        assertNull(liveAuthRouteFor(LiveAuthPhase.SecondMethodRequired(true)))
    }

    private companion object {
        const val RESPONSE = """{"id":"Y3JlZA","rawId":"Y3JlZA","type":"public-key","response":{"clientDataJSON":"e30","authenticatorData":"AA","signature":"AA"},"clientExtensionResults":{}}"""
    }
}
