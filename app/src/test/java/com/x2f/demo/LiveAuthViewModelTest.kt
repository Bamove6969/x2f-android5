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
import com.x2f.demo.core.state.LiveSessionKey
import com.x2f.demo.core.state.liveAccountOf
import com.x2f.demo.core.state.sameLiveSession
import com.x2f.demo.core.state.LoginMethodRule
import com.x2f.demo.core.state.TermsOffer
import com.x2f.demo.model.DemoRoute
import com.x2f.demo.model.TermsText
import com.x2f.demo.ui.screens.liveAuthRouteFor
import io.ktor.client.engine.mock.MockEngine
import io.ktor.client.engine.mock.respond
import io.ktor.client.request.HttpRequestData
import io.ktor.http.HttpHeaders
import io.ktor.http.HttpStatusCode
import io.ktor.http.content.TextContent
import io.ktor.http.headersOf
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.async
import kotlinx.coroutines.launch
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
import java.time.Instant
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
        /** When set, the next assertion waits for it (an open passkey sheet). */
        var suspendNext: CompletableDeferred<PasskeyOutcome>? = null
        val getOptions = mutableListOf<String>()
        val createOptions = mutableListOf<String>()
        override suspend fun getAssertion(requestOptionsJson: String): PasskeyOutcome {
            getOptions += requestOptionsJson
            val gate = suspendNext ?: return next
            suspendNext = null
            return gate.await()
        }
        override suspend fun createCredential(creationOptionsJson: String): PasskeyOutcome = next.also { createOptions += creationOptionsJson }
        override suspend fun authenticate(request: PasskeyChallengeRequest, origin: String): PasskeyAssertionPayload = error("unused")
        override suspend fun register(request: PasskeyChallengeRequest, userDisplayName: String, origin: String): PasskeyRegistrationPayload =
            error("unused")
    }

    private val signer = DeviceSessionProofSigner(SoftwareKeys())
    private val authenticator = FakeAuthenticator()
    private var clock = 0L
    private fun newVm(
        bundled: String = TermsText.VERSION,
        sessionSigner: DeviceSessionProofSigner? = signer,
        endpoints: X2fApiEndpoints = api,
    ) = LiveAuthViewModel(
        api = endpoints,
        authenticator = authenticator,
        sessionSigner = sessionSigner,
        autoPollApproval = false,
        bundledTermsVersion = bundled,
        nowMs = { clock },
        scope = CoroutineScope(SupervisorJob() + Dispatchers.Unconfined),
    )
    private val vm = newVm()

    init {
        // Idempotent on the server: answered for every test that reaches a full session.
        on("POST /v1/account/onboarding/end", 200, """{"ok":true}""")
    }

    private val v = TermsText.VERSION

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

    private val code16 = "abandon ability able about above absent absorb abstract absurd abuse access accident account accuse achieve acid"

    @Test
    fun signUpRunsTermsPasskeyAuthenticatorRecoveryCodeAndOnboardingEnd() = runBlocking {
        startPasskeyRoutes()
        on("GET /v1/terms", 200, """{"version":"$v"}""")
        on("POST /v1/register/webauthn/finish", 201, """{"tradeTag":"Aurora"}""")
        on("GET /v1/account/me", 200, me(""""passkey""""))
        on("GET /v1/account/me", 200, me(""""passkey","totp""""))
        on("GET /v1/account/me", 200, me(""""passkey","totp","recovery-codes""""))
        on("POST /v1/account/totp/start", 200, """{"challengeId":"t-1","otpauthUri":"otpauth://totp/X2F:Aurora?secret=JBSWY3DPEHPK3PXP","secret":"JBSWY3DPEHPK3PXP"}""")
        on("POST /v1/account/totp/finish", 200, """{"ok":true}""")
        on("POST /v1/account/recovery-codes", 200, """{"codes":["$code16"]}""")

        vm.loadSignupTerms()
        val offer = vm.state.value.signupTerms!!
        assertEquals(v, offer.version)
        assertTrue(offer.bundled)
        vm.signUp(" Aurora ", "aurora-login", termsTicked = true, shownVersion = offer.version)

        val finish = req("POST /v1/register/webauthn/finish").single()
        val fb = body(finish)
        assertEquals("c-reg", fb.str("challengeId"))
        assertEquals(v, fb.str("acceptedTerms"))
        assertEquals(LiveAuthViewModel.DEFAULT_DEVICE_LABEL, fb.str("deviceLabel"))
        assertEquals(signer.sessionKeyHeader(), finish.headers[SessionProofCodec.SESSION_KEY_HEADER])
        assertEquals("https://staging.x2f.example", finish.headers[HttpHeaders.Origin])
        val start = body(req("POST /v1/register/webauthn/start").single())
        assertEquals("Aurora", start.str("tradeTag"))
        assertEquals("aurora-login", start.str("loginName"))
        assertEquals("passkey", start.str("kind"))
        assertEquals(LiveAuthPhase.SecondMethodRequired, phase)
        assertEquals("Aurora", vm.state.value.tradeTag)
        // The version was checked again right before the register call.
        assertEquals(2, req("GET /v1/terms").size)

        vm.startTotp()
        val totp = phase as LiveAuthPhase.TotpEnrol
        assertFalse(totp.toString().contains("JBSWY3DPEHPK3PXP"))
        assertEquals(DemoRoute.SETUP_AUTHENTICATOR, liveAuthRouteFor(totp))
        // Inside the sign-up window: no confirm token.
        assertFalse(body(req("POST /v1/account/totp/start").single()).containsKey("confirmToken"))

        vm.finishTotp(" 123456 ")
        val tf = body(req("POST /v1/account/totp/finish").single())
        assertEquals("t-1", tf.str("challengeId"))
        assertEquals("123456", tf.str("code"))
        assertEquals(LiveAuthPhase.RecoveryCodeMissing, phase)
        assertTrue(req("POST /v1/account/onboarding/end").isEmpty())

        vm.createRecoveryCode()
        assertFalse(body(req("POST /v1/account/recovery-codes").single()).containsKey("confirmToken"))
        val rc = phase as LiveAuthPhase.RecoveryCode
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
        vm.signUp("Aurora", "aurora-login", termsTicked = false, shownVersion = v)
        vm.signUp("Aurora", "aurora-login", termsTicked = true, shownVersion = null)
        assertTrue(requests.isEmpty())
        assertEquals(LiveAuthErrors.TERMS_NOT_TICKED, vm.state.value.error?.code)
    }

    @Test
    fun serverTermsTheAppDoesNotCarryCannotBeAccepted() = runBlocking {
        on("GET /v1/terms", 200, """{"version":"2099-01-01"}""")
        vm.loadSignupTerms()
        assertEquals(TermsOffer("2099-01-01", bundled = false), vm.state.value.signupTerms)
        vm.signUp("Aurora", "aurora-login", termsTicked = true, shownVersion = "2099-01-01")
        assertEquals(LiveAuthErrors.TERMS_APP_OUTDATED, vm.state.value.error?.code)
        assertEquals(1, requests.size)
        assertTrue(req("POST /v1/register/webauthn/start").isEmpty())
    }

    @Test
    fun termsThatMoveBetweenDisplayAndSubmitAreShownAgainNotSent() = runBlocking {
        startPasskeyRoutes()
        val app = newVm(bundled = "v1")
        on("GET /v1/terms", 200, """{"version":"v1"}""")
        on("GET /v1/terms", 200, """{"version":"v2"}""")
        app.loadSignupTerms()
        assertEquals(TermsOffer("v1", bundled = true), app.state.value.signupTerms)
        app.signUp("Aurora", "aurora-login", termsTicked = true, shownVersion = "v1")
        // Never sent with a version nobody was shown: refused, and the new one is offered instead.
        assertTrue(req("POST /v1/register/webauthn/start").isEmpty())
        assertEquals(TermsOffer("v2", bundled = false), app.state.value.signupTerms)
        assertEquals(LiveAuthErrors.TERMS_APP_OUTDATED, app.state.value.error?.code)
    }

    @Test
    fun registerRefusedForTermsShowsTheNewVersion() = runBlocking {
        startPasskeyRoutes()
        // Checked right before register, then read again after the refusal.
        on("GET /v1/terms", 200, """{"version":"$v"}""")
        on("GET /v1/terms", 200, """{"version":"2099-03-03"}""")
        on("POST /v1/register/webauthn/finish", 400, """{"error":"terms-not-accepted","version":"2099-03-03"}""")
        vm.signUp("Aurora", "aurora-login", termsTicked = true, shownVersion = v)
        assertEquals(TermsOffer("2099-03-03", bundled = false), vm.state.value.signupTerms)
        assertEquals(LiveAuthErrors.TERMS_APP_OUTDATED, vm.state.value.error?.code)
        assertTrue(req("GET /v1/account/me").isEmpty())
    }

    @Test
    fun signUpRefusalShowsTheServerCode() = runBlocking {
        startPasskeyRoutes()
        on("GET /v1/terms", 200, """{"version":"$v"}""")
        on("POST /v1/register/webauthn/finish", 409, """{"error":"names-unavailable"}""")
        vm.signUp("Aurora", "aurora-login", termsTicked = true, shownVersion = v)
        assertEquals("names-unavailable", vm.state.value.error?.code)
        assertTrue(req("GET /v1/account/me").isEmpty())
    }

    @Test
    fun aRestartedAppStillOffersTheRecoveryCodeAndEndsOnboarding() = runBlocking {
        // Process death after the second method: a new holder reads the server, not memory.
        on("GET /v1/account/me", 200, me(""""passkey","totp""""))
        on("GET /v1/account/me", 200, me(""""passkey","totp","recovery-codes""""))
        on("POST /v1/account/recovery-codes", 403, """{"error":"confirm-required"}""")
        on("POST /v1/account/recovery-codes", 200, """{"codes":["$code16"]}""")
        on("POST /v1/confirm/webauthn/start", 200, """{"challengeId":"c-conf","options":{"challenge":"CCCC"}}""")
        on("POST /v1/confirm/webauthn/finish", 200, """{"confirmToken":"tok-r"}""")
        val restarted = newVm()
        restarted.refresh()
        assertEquals(LiveAuthPhase.RecoveryCodeMissing, restarted.state.value.phase)
        assertTrue(req("POST /v1/account/onboarding/end").isEmpty())

        restarted.createRecoveryCode()
        assertEquals("new-recovery-codes", body(req("POST /v1/confirm/webauthn/start").single()).getValue("action").jsonObject.str("kind"))
        assertEquals("tok-r", body(req("POST /v1/account/recovery-codes")[1]).str("confirmToken"))
        assertTrue(restarted.state.value.phase is LiveAuthPhase.RecoveryCode)
        restarted.recoveryCodeSaved()
        assertEquals(1, req("POST /v1/account/onboarding/end").size)
        assertTrue(restarted.state.value.phase is LiveAuthPhase.SignedIn)
    }

    @Test
    fun onboardingEndRefusedForSecondMethodGoesBackToSecondMethod() = runBlocking {
        answers.remove("POST /v1/account/onboarding/end")
        on("POST /v1/account/onboarding/end", 409, """{"error":"second-method-required"}""")
        on("GET /v1/account/me", 200, me(""""passkey","totp","recovery-codes""""))
        vm.refresh()
        assertEquals(LiveAuthPhase.SecondMethodRequired, phase)
    }

    @Test
    fun aTeamMembersSessionHasNoOnboardingToEnd() = runBlocking {
        answers.remove("POST /v1/account/onboarding/end")
        on("POST /v1/account/onboarding/end", 403, """{"error":"owner-only"}""")
        on("GET /v1/account/me", 200, me(""""passkey","totp","recovery-codes""""))
        vm.refresh()
        assertTrue(phase is LiveAuthPhase.SignedIn)
        assertNull(vm.state.value.error)
    }

    // ------------------------------------------------------------------ sign-in

    private val full = """"passkey","totp","recovery-codes""""

    @Test
    fun passkeyLoginSendsSessionKeyAndSignsIn() = runBlocking {
        startPasskeyRoutes()
        on("POST /v1/login/webauthn/finish", 200, """{"status":"ok"}""")
        on("GET /v1/account/me", 200, me(full))

        vm.signInWithPasskey("")

        // Discoverable: `start {}`.
        assertEquals(JsonObject(emptyMap()), body(req("POST /v1/login/webauthn/start").single()))
        val finish = req("POST /v1/login/webauthn/finish").single()
        assertEquals(signer.sessionKeyHeader(), finish.headers[SessionProofCodec.SESSION_KEY_HEADER])
        assertEquals("c-login", body(finish).str("challengeId"))
        assertEquals("AAAA", Json.parseToJsonElement(authenticator.getOptions.single()).jsonObject.str("challenge"))
        assertEquals("Aurora", (phase as LiveAuthPhase.SignedIn).me.tradeTag)
        // Idempotent onboarding end on every full read.
        assertEquals(1, req("POST /v1/account/onboarding/end").size)
    }

    @Test
    fun loginWithoutDeviceKeySendsNoSessionKeyHeader() = runBlocking {
        val unbound = newVm(sessionSigner = null)
        startPasskeyRoutes()
        on("POST /v1/login/webauthn/finish", 200, """{"status":"ok"}""")
        on("GET /v1/account/me", 200, me(full))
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
    fun staleTermsAreAcceptedWithTheShownVersion() = runBlocking {
        startPasskeyRoutes()
        on("POST /v1/login/webauthn/finish", 200, """{"status":"ok"}""")
        on("GET /v1/account/me", 200, me(full, termsCurrent = false))
        on("GET /v1/account/me", 200, me(full))
        on("GET /v1/terms", 200, """{"version":"$v"}""")
        on("POST /v1/account/terms", 204, "")

        vm.signInWithPasskey(null)
        assertEquals(LiveAuthPhase.TermsRequired(v), phase)
        assertTrue(vm.termsBundled(v))
        vm.acceptTerms(v)
        assertEquals(v, body(req("POST /v1/account/terms").single()).str("version"))
        assertTrue(phase is LiveAuthPhase.SignedIn)
    }

    @Test
    fun termsAcceptIsRefusedForAnotherOrUnbundledVersion() = runBlocking {
        on("GET /v1/account/me", 403, """{"error":"terms-required","version":"2099-04-04"}""")
        vm.refresh()
        assertEquals(LiveAuthPhase.TermsRequired("2099-04-04"), phase)
        assertFalse(vm.termsBundled("2099-04-04"))
        vm.acceptTerms("2099-04-04")
        assertEquals(LiveAuthErrors.TERMS_APP_OUTDATED, vm.state.value.error?.code)
        vm.acceptTerms(v)
        assertEquals(LiveAuthErrors.TERMS_CHANGED, vm.state.value.error?.code)
        assertTrue(req("POST /v1/account/terms").isEmpty())
    }

    @Test
    fun termsThatMoveBeforeAcceptAreShownAgain() = runBlocking {
        on("GET /v1/account/me", 403, """{"error":"terms-required","version":"$v"}""")
        on("POST /v1/account/terms", 400, """{"error":"terms-not-accepted","version":"2099-05-05"}""")
        vm.refresh()
        vm.acceptTerms(v)
        assertEquals(LiveAuthPhase.TermsRequired("2099-05-05"), phase)
        assertEquals(LiveAuthErrors.TERMS_APP_OUTDATED, vm.state.value.error?.code)
        assertEquals(1, req("POST /v1/account/terms").size)
    }

    @Test
    fun setupOnlySessionNeedsASecondMethodWithAConfirm() = runBlocking {
        on("GET /v1/account/me", 200, me(""""passkey"""", setupOnly = true))
        vm.refresh()
        assertEquals(LiveAuthPhase.SecondMethodRequired, phase)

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
        assertEquals(LiveAuthPhase.SecondMethodRequired, phase)
    }

    @Test
    fun setupOnlyWinsEvenWhenTheMethodsLookEnough() = runBlocking {
        on("GET /v1/account/me", 200, me(full, setupOnly = true))
        vm.refresh()
        assertEquals(LiveAuthPhase.SecondMethodRequired, phase)
        assertTrue(req("POST /v1/account/onboarding/end").isEmpty())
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

    private fun approvalRoutes(id: String, expiresAt: String = "2026-12-03T10:05:00.000Z") {
        startPasskeyRoutes()
        on("POST /v1/login/webauthn/finish", 200, """{"status":"approve-on-device","approvalId":"$id","number":42,"expiresAt":"$expiresAt"}""")
    }

    @Test
    fun newDeviceWaitsForApprovalThenSignsIn() = runBlocking {
        approvalRoutes("ap-1")
        on("POST /v1/login/approval/ap-1/poll", 200, """{"status":"waiting","expiresAt":"2026-12-03T10:05:00.000Z"}""")
        on("POST /v1/login/approval/ap-1/poll", 200, """{"status":"ok","loggedOut":[]}""")
        on("GET /v1/account/me", 200, me(full))
        clock = Instant.parse("2026-12-03T10:00:00Z").toEpochMilli()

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
    fun approvalPollStopsAtExpiresAt() = runBlocking {
        approvalRoutes("ap-4")
        on("POST /v1/login/approval/ap-4/poll", 200, """{"status":"waiting","expiresAt":"2026-12-03T10:05:00.000Z"}""")
        clock = Instant.parse("2026-12-03T10:04:59Z").toEpochMilli()
        vm.signInWithPasskey(null)
        assertFalse(vm.pollApprovalOnce())
        clock = Instant.parse("2026-12-03T10:05:00Z").toEpochMilli()
        assertTrue(vm.pollApprovalOnce())
        assertEquals(LiveAuthPhase.LoggedOut, phase)
        assertEquals(LiveAuthErrors.APPROVAL_EXPIRED, vm.state.value.error?.code)
    }

    @Test
    fun approvalOkIsNotDroppedWhileAnotherActionRuns() = runBlocking {
        approvalRoutes("ap-5")
        on("POST /v1/login/approval/ap-5/poll", 200, """{"status":"ok","loggedOut":[]}""")
        on("GET /v1/account/me", 200, me(full))
        clock = Instant.parse("2026-12-03T10:00:00Z").toEpochMilli()
        vm.signInWithPasskey(null)
        assertTrue(phase is LiveAuthPhase.AwaitingApproval)

        // Another tap holds the action lock, suspended in its passkey sheet.
        val gate = CompletableDeferred<PasskeyOutcome>()
        authenticator.suspendNext = gate
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Unconfined)
        val tap = scope.launch { vm.signInWithPasskey(null) }
        assertTrue(vm.state.value.busy)
        val poll = scope.async { vm.pollApprovalOnce() }
        assertFalse(poll.isCompleted)
        gate.complete(PasskeyOutcome.Cancelled)
        tap.join()
        assertTrue(poll.await())
        assertTrue(phase is LiveAuthPhase.SignedIn)
    }

    @Test
    fun blockedApprovalLogsOut() = runBlocking {
        approvalRoutes("ap-2")
        on("POST /v1/login/approval/ap-2/poll", 200, """{"status":"blocked"}""")
        vm.signInWithPasskey(null)
        assertTrue(vm.pollApprovalOnce())
        assertEquals(LiveAuthPhase.LoggedOut, phase)
        assertEquals(LiveAuthErrors.APPROVAL_BLOCKED, vm.state.value.error?.code)
    }

    @Test
    fun cancelledApprovalTellsTheServer() = runBlocking {
        approvalRoutes("ap-3")
        on("POST /v1/login/approval/ap-3/cancel", 200, """{"ok":true}""")
        vm.signInWithPasskey(null)
        vm.cancelApproval()
        assertEquals(1, req("POST /v1/login/approval/ap-3/cancel").size)
        assertEquals(LiveAuthPhase.LoggedOut, phase)
    }

    @Test
    fun recoveryCodeLoginShowsTheReplacementCodeOnce() = runBlocking {
        on("POST /v1/login/backup", 200, """{"status":"ok"}""")
        on("GET /v1/account/me", 200, me(full, reveal = true))
        on("GET /v1/account/me", 200, me(full))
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
        assertEquals("one two three", rc.code)

        vm.recoveryCodeSaved()
        assertTrue(phase is LiveAuthPhase.SignedIn)
        assertEquals(1, req("POST /v1/account/recovery-code/reveal").size)
    }

    /** The session key MainActivity binds for this VM's state now (A's cookie held throughout). */
    private fun sessionKey(of: LiveAuthViewModel = vm) =
        of.state.value.let { LiveSessionKey(true, "https://staging.x2f.example", true, liveAccountOf(it.phase), it.signInAttempts) }

    /** Every phase [of] passes through while [block] runs. */
    private suspend fun phasesDuring(of: LiveAuthViewModel = vm, block: suspend () -> Unit): List<LiveAuthPhase> {
        val seen = Collections.synchronizedList(mutableListOf<LiveAuthPhase>())
        val watch = CoroutineScope(Dispatchers.Unconfined).launch { of.state.collect { seen += it.phase } }
        block()
        watch.cancel()
        return seen.distinct()
    }

    @Test
    fun unknownThenAPasskeySignInAsBob_isASessionChange_atItsStart() = runBlocking {
        // The sign-in screen's session check fails (503): the phase stays Unknown with A's cookie held.
        on("GET /v1/account/me", 503, """{"error":"unavailable"}""")
        vm.refresh()
        assertEquals(LiveAuthPhase.Unknown, phase)
        val before = sessionKey()
        // B signs in with a passkey.
        startPasskeyRoutes()
        on("POST /v1/login/webauthn/finish", 200, """{"status":"ok"}""")
        answers.remove("GET /v1/account/me")
        on("GET /v1/account/me", 200, me(full))
        val phases = phasesDuring { vm.signInWithPasskey(null) }
        assertEquals(LiveAuthPhase.LoggedOut, phases[1])
        assertTrue(phase is LiveAuthPhase.SignedIn)
        assertEquals(1, vm.state.value.signInAttempts)
        // Even if the LoggedOut was never seen, Unknown → SignedIn(B) across a sign-in is a change.
        assertFalse(sameLiveSession(before, sessionKey()))
    }

    @Test
    fun unknownThenARecoveryCodeSignInAsBob_isASessionChange_atItsStart() = runBlocking {
        on("GET /v1/account/me", 503, """{"error":"unavailable"}""")
        vm.refresh()
        assertEquals(LiveAuthPhase.Unknown, phase)
        val before = sessionKey()
        on("POST /v1/login/backup", 200, """{"status":"ok"}""")
        answers.remove("GET /v1/account/me")
        on("GET /v1/account/me", 200, me(full))
        val phases = phasesDuring { vm.signInWithRecoveryCode("bob-login", "bob code") }
        assertEquals(LiveAuthPhase.LoggedOut, phases[1])
        assertTrue(phase is LiveAuthPhase.SignedIn)
        assertFalse(sameLiveSession(before, sessionKey()))
        // A refused attempt (blank) still begins one: from Unknown it is not signed in, never A's session.
        val fresh = newVm()
        assertEquals(LiveAuthPhase.Unknown, fresh.state.value.phase)
        val fresh0 = sessionKey(fresh)
        fresh.signInWithRecoveryCode("", "")
        assertEquals(LiveAuthPhase.LoggedOut, fresh.state.value.phase)
        assertFalse(sameLiveSession(fresh0, sessionKey(fresh)))
    }

    @Test
    fun unknownThenASignUp_isASessionChange_atItsStart() = runBlocking {
        on("GET /v1/account/me", 503, """{"error":"unavailable"}""")
        vm.refresh()
        assertEquals(LiveAuthPhase.Unknown, phase)
        val before = sessionKey()
        // A new account is made and signed in on this device (Aurora, not whoever held the cookie).
        startPasskeyRoutes()
        on("GET /v1/terms", 200, """{"version":"$v"}""")
        on("POST /v1/register/webauthn/finish", 201, """{"tradeTag":"Aurora"}""")
        answers.remove("GET /v1/account/me")
        on("GET /v1/account/me", 200, me(full))
        val phases = phasesDuring { vm.signUp("Aurora", "aurora-login", termsTicked = true, shownVersion = v) }
        assertEquals(LiveAuthPhase.LoggedOut, phases[1])
        assertTrue(phase is LiveAuthPhase.SignedIn)
        assertEquals(1, vm.state.value.signInAttempts)
        assertFalse(sameLiveSession(before, sessionKey()))
        // A sign-up refused before anything is sent (Terms not ticked) has still begun: from Unknown it is
        // not signed in, and stays so (a failed or cancelled attempt never goes back to Unknown).
        val fresh = newVm()
        val fresh0 = sessionKey(fresh)
        fresh.signUp("Aurora", "aurora-login", termsTicked = false, shownVersion = v)
        assertEquals(LiveAuthPhase.LoggedOut, fresh.state.value.phase)
        assertFalse(sameLiveSession(fresh0, sessionKey(fresh)))
    }

    @Test
    fun aCancelledSignInFromUnknown_staysLoggedOut_neverBackToUnknown() = runBlocking {
        on("GET /v1/account/me", 503, """{"error":"unavailable"}""")
        vm.refresh()
        val before = sessionKey()
        startPasskeyRoutes()
        authenticator.next = PasskeyOutcome.Cancelled
        vm.signInWithPasskey(null)
        assertEquals(LiveAuthPhase.LoggedOut, phase)
        assertFalse(sameLiveSession(before, sessionKey()))
    }

    @Test
    fun unknownThenARefreshIntoTheSameAccount_isNoChange() = runBlocking {
        // SF1: no sign-in action, only the session check succeeding later: the same session.
        on("GET /v1/account/me", 503, """{"error":"unavailable"}""")
        vm.refresh()
        assertEquals(LiveAuthPhase.Unknown, phase)
        val before = sessionKey()
        answers.remove("GET /v1/account/me")
        on("GET /v1/account/me", 200, me(full))
        val phases = phasesDuring { vm.refresh() }
        assertFalse(LiveAuthPhase.LoggedOut in phases)
        assertTrue(phase is LiveAuthPhase.SignedIn)
        assertEquals(0, vm.state.value.signInAttempts)
        assertTrue(sameLiveSession(before, sessionKey()))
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

    private val proofChallenge = "A".repeat(75)
    private val proofSession = "0b9f2a64-8c39-4a52-9d55-1f6f0c2b7e10"

    private fun proofRoutes() {
        on("POST /v1/account/session/proof/challenge", 200, """{"challenge":"$proofChallenge","session":"$proofSession"}""")
        on("POST /v1/account/session/proof", 200, """{"boundUntil":"2026-12-03T10:10:00.000Z"}""")
    }

    @Test
    fun boundSessionRenewsItsProofThenReads() = runBlocking {
        on("GET /v1/account/me", 401, """{"error":"session-proof-required"}""")
        on("GET /v1/account/me", 200, me(full))
        proofRoutes()

        vm.refresh()
        assertTrue(phase is LiveAuthPhase.SignedIn)
        val proof = body(req("POST /v1/account/session/proof").single())
        assertEquals(proofChallenge, proof.str("challenge"))
        val msg = SessionProofCodec.message("https://staging.x2f.example", proofSession, proofChallenge)
        assertTrue(SessionProofCodec.verify(signer.publicKeySpki(), msg, proof.str("signature")))
    }

    @Test
    fun stillRefusedAfterARenewalDoesNotLoop() = runBlocking {
        on("GET /v1/account/me", 401, """{"error":"session-proof-required"}""")
        proofRoutes()
        vm.refresh()
        assertEquals(LiveAuthPhase.LoggedOut, phase)
        assertEquals(LiveAuthErrors.SESSION_PROOF_FAILED, vm.state.value.error?.code)
        assertEquals(1, req("POST /v1/account/session/proof/challenge").size)
        assertEquals(1, req("POST /v1/account/session/proof").size)
        assertEquals(2, req("GET /v1/account/me").size)
    }

    @Test
    fun deviceBoundFlagOffMeansNoRenewalPossible() = runBlocking {
        // Flag off, the proof routes are 404 (NotBound); a session-proof-required answer can then only mean the session is unusable.
        on("GET /v1/account/me", 401, """{"error":"session-proof-required"}""")
        vm.refresh()
        assertEquals(LiveAuthPhase.LoggedOut, phase)
        assertEquals(LiveAuthErrors.SESSION_PROOF_FAILED, vm.state.value.error?.code)
        assertEquals(1, req("POST /v1/account/session/proof/challenge").size)
        assertTrue(req("POST /v1/account/session/proof").isEmpty())
    }

    @Test
    fun renewalThatMustBeRetriedLaterKeepsTheSession() = runBlocking {
        on("GET /v1/account/me", 200, me(full))
        vm.refresh()
        assertTrue(phase is LiveAuthPhase.SignedIn)
        answers.remove("GET /v1/account/me")
        on("GET /v1/account/me", 401, """{"error":"session-proof-required"}""")
        on("POST /v1/account/session/proof/challenge", 503, """{"error":"busy","retryAfterSeconds":5}""")
        vm.refresh()
        assertTrue(phase is LiveAuthPhase.SignedIn)
        assertEquals(LiveAuthErrors.NETWORK, vm.state.value.error?.code)
    }

    @Test
    fun logoutPostsAndEndsLoggedOut() = runBlocking {
        on("GET /v1/account/me", 200, me(full))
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
        val v2 = newVm(endpoints = broken)
        v2.refresh()
        assertEquals(LiveAuthErrors.NETWORK, v2.state.value.error?.code)
        assertFalse(v2.state.value.busy)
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
    fun secretScreensAreSecure() {
        val totp = LiveAuthPhase.TotpEnrol("c", "otpauth://x", "S")
        val code = LiveAuthPhase.RecoveryCode("a b c")
        for (p in listOf(totp, code)) {
            assertTrue(p.showsSecret)
            assertTrue(liveAuthRouteFor(p)!! in SENSITIVE_ROUTES)
        }
        assertNull(liveAuthRouteFor(LiveAuthPhase.LoggedOut))
        assertNull(liveAuthRouteFor(LiveAuthPhase.RecoveryCodeMissing))
        // The recovery-code login's field lives on LOGIN_BACKUP, never on LOGIN.
        assertTrue(DemoRoute.LOGIN_BACKUP in SENSITIVE_ROUTES)
        assertFalse(DemoRoute.LOGIN in SENSITIVE_ROUTES)
    }

    @Test
    fun bundledTermsAreTheWebsText() {
        assertEquals("2026-11-26b", TermsText.VERSION)
        assertEquals(6, TermsText.KEY_POINTS.size)
        assertEquals(9, TermsText.SECTIONS.size)
        assertEquals("1. What X2F is", TermsText.SECTIONS.first().heading)
        assertEquals("Full Terms of Service (Version 2026-11-26b)", TermsText.fullHeading(TermsText.VERSION))
    }

    private companion object {
        const val RESPONSE = """{"id":"Y3JlZA","rawId":"Y3JlZA","type":"public-key","response":{"clientDataJSON":"e30","authenticatorData":"AA","signature":"AA"},"clientExtensionResults":{}}"""
    }
}
