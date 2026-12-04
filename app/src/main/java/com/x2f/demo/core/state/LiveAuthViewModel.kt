package com.x2f.demo.core.state

import androidx.lifecycle.ViewModel
import androidx.lifecycle.ViewModelProvider
import androidx.lifecycle.viewModelScope
import com.x2f.demo.core.auth.PasskeyAuthenticator
import com.x2f.demo.core.auth.PasskeyFlowResult
import com.x2f.demo.core.auth.PasskeyOutcome
import com.x2f.demo.core.auth.PasskeyServerFlow
import com.x2f.demo.core.network.AccountMeDto
import com.x2f.demo.core.network.SessionProofResult
import com.x2f.demo.core.network.WebAuthnLoginResultDto
import com.x2f.demo.core.network.X2fApiEndpoints
import com.x2f.demo.core.network.X2fApiError
import com.x2f.demo.core.network.X2fApiException
import com.x2f.demo.core.network.retryAfterSeconds
import com.x2f.demo.core.security.DeviceSessionProofSigner
import com.x2f.demo.model.TermsText
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.contentOrNull
import java.time.Instant

/*
 * Live trader sign-up and sign-in against the server URL from Settings. Server truth
 * (Bamove6969/X2F origin/main): docs/android-auth.md, docs/android-api-contract.md "Auth", and the
 * routes in apps/api/src/auth/{webauthn,approval,recovery,totp,confirm,deviceBound,setupOnly}.ts and
 * apps/api/src/routes/account.ts.
 *
 * Sign-up follows the web's SetupFlow order (apps/web/src/screens/setup/SetupFlow.tsx): the Terms text
 * for the server's version (apps/web/src/screens/setup/Terms.tsx) → passkey registration (makes the
 * account and the session) → a second kind of login method (an authenticator app; a second passkey is
 * the same kind and never counts, setupOnly.ts) → the recovery code, shown once →
 * `POST /v1/account/onboarding/end`.
 *
 * Every step after a session exists is read from the server ([afterSession]: `GET /v1/account/me`),
 * never from memory, so process death or Back cannot skip the recovery code or onboarding/end: each
 * time the account is read, a missing recovery code is offered and onboarding is ended (idempotent).
 *
 * Terms: only the text bundled in [TermsText] is ever shown, and only its version is ever accepted.
 * A server version that differs from it is refused here ("update the app"); a version that changes
 * between display and submit is refused and shown again (never sent silently).
 *
 * Secrets: the recovery code and the TOTP secret live only in [LiveAuthUiState.phase] (memory), whose
 * `toString()` redacts them, and are dropped as soon as the person moves on. Nothing here writes to
 * disk; the session itself is the `__Host-x2f_session` cookie in the shared, Keystore-encrypted
 * [com.x2f.demo.core.network.X2fCookieJar].
 */

/** Where the live auth flow stands. */
sealed interface LiveAuthPhase {
    /** Nothing asked of the server yet. */
    data object Unknown : LiveAuthPhase

    /** No session (never had one, logged out, ended, approval refused). */
    data object LoggedOut : LiveAuthPhase

    /** A login from a new device waits for approval on a logged-in device (approval.ts). */
    data class AwaitingApproval(val approvalId: String, val number: Int?, val expiresAt: String?) : LiveAuthPhase

    /** 403 `terms-required` / `termsCurrent: false`: the server's current [version], to show and accept. */
    data class TermsRequired(val version: String) : LiveAuthPhase

    /** The account holds fewer than two kinds of login method (or the session is setup-only). */
    data object SecondMethodRequired : LiveAuthPhase

    /** An authenticator-app enrolment in progress. Shown only on a FLAG_SECURE route. */
    class TotpEnrol(val challengeId: String, val otpauthUri: String, val secret: String) : LiveAuthPhase {
        override fun toString(): String = "TotpEnrol(challengeId=$challengeId, <secret redacted>)"
    }

    /** The account has no recovery code: offer to make one (the backup login). */
    data object RecoveryCodeMissing : LiveAuthPhase

    /** A recovery code to show exactly once. Shown only on a FLAG_SECURE route; never persisted. */
    class RecoveryCode(val code: String) : LiveAuthPhase {
        override fun toString(): String = "RecoveryCode(<redacted>)"
    }

    /** A full session. */
    data class SignedIn(val me: AccountMeDto) : LiveAuthPhase

    /** Phases that display a secret: the UI must render them only on a route in SENSITIVE_ROUTES. */
    val showsSecret: Boolean get() = this is TotpEnrol || this is RecoveryCode
}

/**
 * The Terms version the sign-up screen shows, from `GET /v1/terms`. [bundled]: the app carries this
 * version's text ([TermsText]); when false the screen must not take an accept ("update the app").
 */
data class TermsOffer(val version: String, val bundled: Boolean)

/** A refusal to show: the server's error code (or a local one), with its retry delay when sent. */
data class LiveAuthError(val code: String, val retryAfterSeconds: Long? = null)

data class LiveAuthUiState(
    val phase: LiveAuthPhase = LiveAuthPhase.Unknown,
    val busy: Boolean = false,
    val error: LiveAuthError? = null,
    /** The Trade Tag of the account signed up in this run (for the welcome line). */
    val tradeTag: String? = null,
    /** The Terms version loaded for the sign-up screen ([LiveAuthViewModel.loadSignupTerms]). */
    val signupTerms: TermsOffer? = null,
    /**
     * How many sign-in or sign-up actions this process has begun (passkey, recovery code, sign-up). A
     * session's account that was never resolved (Unknown) may later resolve to the same account by a
     * refresh, but never across one of these: whoever signs in may be someone else (LiveSessionKey).
     */
    val signInAttempts: Int = 0,
)

/** The trader login-method rule (packages/accounts/src/loginRule.ts `enoughMethods`). */
object LoginMethodRule {
    private val LOGIN_KEYS = setOf("pgp", "passkey", "security-key")
    private val COUNTED = setOf("pgp", "passkey", "security-key", "totp")

    fun enough(methods: Collection<String>): Boolean {
        val kinds = methods.filter { it in COUNTED }.toSet()
        return kinds.size >= 2 && kinds.any { it in LOGIN_KEYS }
    }
}

/** Local error codes (not the server's). */
object LiveAuthErrors {
    const val NETWORK = "network"
    const val TERMS_NOT_TICKED = "terms-not-ticked"
    /** The Terms changed between display and submit: shown again, nothing sent. */
    const val TERMS_CHANGED = "terms-changed"
    /** The server's Terms version is not the one this app carries: update the app. */
    const val TERMS_APP_OUTDATED = "terms-app-outdated"
    const val NAMES_MISSING = "names-missing"
    const val APPROVAL_BLOCKED = "approval-blocked"
    const val APPROVAL_EXPIRED = "approval-expired"
    const val SESSION_PROOF_FAILED = "session-proof-failed"
    const val UNSUPPORTED_LOGIN = "unsupported-login-step"
    const val PASSKEY_PREFIX = "passkey-"
}

class LiveAuthViewModel(
    private val api: X2fApiEndpoints,
    authenticator: PasskeyAuthenticator,
    /** The device key for `X2F-Session-Key` and session proofs; null leaves sessions unbound. */
    private val sessionSigner: DeviceSessionProofSigner?,
    private val deviceLabel: String = DEFAULT_DEVICE_LABEL,
    /** Poll the approval in the background after `approve-on-device` (tests call [pollApprovalOnce]). */
    private val autoPollApproval: Boolean = true,
    private val pollIntervalMs: Long = 2_000L,
    /** The Terms version whose text the app carries ([TermsText.VERSION]). */
    private val bundledTermsVersion: String = TermsText.VERSION,
    private val nowMs: () -> Long = System::currentTimeMillis,
    scope: CoroutineScope? = null,
) : ViewModel() {

    private val scope: CoroutineScope = scope ?: viewModelScope
    private val passkeys = PasskeyServerFlow(api.webauthn, authenticator)
    private val actionLock = Mutex()
    private var pollJob: Job? = null

    private val _state = MutableStateFlow(LiveAuthUiState())
    val state: StateFlow<LiveAuthUiState> = _state.asStateFlow()

    /** Runs [block] in the holder's scope (UI entry point). */
    fun launch(block: suspend LiveAuthViewModel.() -> Unit): Job = scope.launch { block() }

    fun dismissError() = _state.update { it.copy(error = null) }

    /** True when the app carries the text of [version] and may take an accept for it. */
    fun termsBundled(version: String): Boolean = version == bundledTermsVersion

    // ------------------------------------------------------------------ public flows

    /** Reads the session (`GET /v1/account/me`) and moves to the phase it calls for. */
    suspend fun refresh() = action { afterSession() }

    /** `GET /v1/terms` for the sign-up screen: the version whose text it shows. */
    suspend fun loadSignupTerms() = action { offerSignupTerms(api.account.terms().version) }

    /**
     * Sign-up with a passkey for the Terms [shownVersion] the person read and ticked. The server's
     * version is read again first: if it moved, nothing is sent and the new version is shown.
     * Then `POST /v1/register/webauthn/start|finish` with `acceptedTerms = shownVersion` and
     * `X2F-Session-Key` on `finish`.
     */
    suspend fun signUp(tradeTag: String, loginName: String, termsTicked: Boolean, shownVersion: String?) = action {
        beginSignIn()
        if (!termsTicked || shownVersion == null) return@action fail(LiveAuthErrors.TERMS_NOT_TICKED)
        if (!termsBundled(shownVersion)) return@action fail(LiveAuthErrors.TERMS_APP_OUTDATED)
        val tag = tradeTag.trim()
        val name = loginName.trim()
        if (tag.isEmpty() || name.isEmpty()) return@action fail(LiveAuthErrors.NAMES_MISSING)
        val current = api.account.terms().version
        if (current != shownVersion) return@action termsMoved(current)
        when (val r = passkeys.register(tag, name, shownVersion, deviceLabel, sessionKey = sessionKey())) {
            is PasskeyFlowResult.Done -> {
                _state.update { it.copy(tradeTag = r.value.tradeTag, signupTerms = null) }
                afterSession()
            }
            is PasskeyFlowResult.Ceremony -> ceremonyFailed(r.outcome)
            is PasskeyFlowResult.Api ->
                // 400 `terms-not-accepted { version }`: the Terms moved after the check above.
                if (r.error.code == "terms-not-accepted") termsMoved(versionOf(r.error) ?: api.account.terms().version)
                else apiFailed(r.status, r.error)
        }
    }

    /** Passkey sign-in: discoverable (`start {}`) when [loginName] is blank. */
    suspend fun signInWithPasskey(loginName: String? = null) = action {
        beginSignIn()
        when (val r = passkeys.login(loginName?.trim()?.takeIf { it.isNotEmpty() }, deviceLabel, sessionKey = sessionKey())) {
            is PasskeyFlowResult.Done -> loginResult(r.value)
            is PasskeyFlowResult.Ceremony -> ceremonyFailed(r.outcome)
            is PasskeyFlowResult.Api -> apiFailed(r.status, r.error)
        }
    }

    /** `POST /v1/login/backup { loginName, kind: 'recovery-code', code, deviceLabel }`. */
    suspend fun signInWithRecoveryCode(loginName: String, code: String) = action {
        beginSignIn()
        if (loginName.isBlank() || code.isBlank()) return@action fail(LiveAuthErrors.NAMES_MISSING)
        api.account.backupLogin(loginName.trim(), code.trim(), deviceLabel, sessionKey())
        afterSession()
    }

    /**
     * Accepts the changed Terms the person was shown ([shownVersion]). Refused unless it is the
     * version the server asked for and the app carries its text; a server that moved on in between
     * (400 `terms-not-accepted`) shows the new version instead.
     */
    suspend fun acceptTerms(shownVersion: String) = action {
        val phase = _state.value.phase as? LiveAuthPhase.TermsRequired ?: return@action
        if (shownVersion != phase.version) return@action fail(LiveAuthErrors.TERMS_CHANGED)
        if (!termsBundled(shownVersion)) return@action fail(LiveAuthErrors.TERMS_APP_OUTDATED)
        try {
            api.account.acceptTerms(shownVersion)
        } catch (e: X2fApiException) {
            if (e.error.code != "terms-not-accepted") throw e
            val now = versionOf(e.error, e.body?.version) ?: api.account.terms().version
            _state.update { it.copy(phase = LiveAuthPhase.TermsRequired(now)) }
            return@action fail(if (termsBundled(now)) LiveAuthErrors.TERMS_CHANGED else LiveAuthErrors.TERMS_APP_OUTDATED)
        }
        afterSession()
    }

    /**
     * `POST /v1/account/totp/start`: no confirm token inside the sign-up window; outside it the
     * server answers 403 `confirm-required` and a passkey confirm for `add-method:totp` gets one.
     */
    suspend fun startTotp() = action {
        val enrol = confirmIfNeeded(TOTP_ACTION) { t -> api.account.totpStart(t) } ?: return@action
        _state.update { it.copy(phase = LiveAuthPhase.TotpEnrol(enrol.challengeId, enrol.otpauthUri, enrol.secret)) }
    }

    /** `POST /v1/account/totp/finish { challengeId, code }`; a wrong code stays on the enrolment. */
    suspend fun finishTotp(code: String) = action {
        val phase = _state.value.phase as? LiveAuthPhase.TotpEnrol ?: return@action
        api.account.totpFinish(phase.challengeId, code.trim())
        // The secret leaves memory here.
        _state.update { it.copy(phase = LiveAuthPhase.SecondMethodRequired) }
        afterSession()
    }

    /** Leaves the TOTP enrolment without finishing it (the secret leaves memory). */
    fun cancelTotp() = _state.update { s ->
        if (s.phase !is LiveAuthPhase.TotpEnrol) s else s.copy(phase = LiveAuthPhase.SecondMethodRequired)
    }

    /**
     * `POST /v1/account/recovery-codes`: no confirm inside the sign-up window, a passkey confirm for
     * `new-recovery-codes` outside it. The code is shown once.
     */
    suspend fun createRecoveryCode() = action {
        val codes = confirmIfNeeded(RECOVERY_ACTION) { t -> api.account.newRecoveryCodes(t) } ?: return@action
        val code = codes.codes.firstOrNull() ?: return@action fail(LiveAuthErrors.NETWORK)
        _state.update { it.copy(phase = LiveAuthPhase.RecoveryCode(code)) }
    }

    /** The person wrote the code down: it leaves memory, and the account is read again. */
    suspend fun recoveryCodeSaved() = action {
        if (_state.value.phase !is LiveAuthPhase.RecoveryCode) return@action
        _state.update { it.copy(phase = LiveAuthPhase.Unknown) }
        afterSession()
    }

    /** `POST /v1/login/approval/:id/cancel`. */
    suspend fun cancelApproval() = action {
        val phase = _state.value.phase as? LiveAuthPhase.AwaitingApproval ?: return@action
        pollJob?.cancel()
        try {
            api.account.cancelApproval(phase.approvalId)
        } catch (_: X2fApiException) {
            // 404: it already ended. Nothing else to do either way.
        }
        _state.update { it.copy(phase = LiveAuthPhase.LoggedOut) }
    }

    /** `POST /v1/logout` (never 401); the server clears the session and bound cookies. */
    suspend fun logout() = action {
        pollJob?.cancel()
        try {
            api.account.logout()
        } finally {
            _state.update { it.copy(phase = LiveAuthPhase.LoggedOut, tradeTag = null) }
        }
    }

    /**
     * One approval poll. True when the wait is over (signed in, blocked or expired, including the
     * approval's own `expiresAt` passing). Sends `X2F-Session-Key`: the `ok` answer opens the session.
     */
    suspend fun pollApprovalOnce(): Boolean {
        val phase = _state.value.phase as? LiveAuthPhase.AwaitingApproval ?: return true
        val answer = try {
            api.account.pollApproval(phase.approvalId, sessionKey())
        } catch (e: CancellationException) {
            throw e
        } catch (e: X2fApiException) {
            if (e.status == 404) {
                endApproval(phase, LiveAuthErrors.APPROVAL_EXPIRED)
                return true
            }
            if (e.status == 429 || e.status >= 500) return expiredNow(phase, phase.expiresAt)
            endApproval(phase, e.error.code)
            return true
        } catch (_: Exception) {
            return expiredNow(phase, phase.expiresAt)
        }
        if (_state.value.phase != phase) return true
        return when (answer.status) {
            "waiting" -> {
                val until = answer.expiresAt ?: phase.expiresAt
                if (until != phase.expiresAt) _state.update { if (it.phase == phase) it.copy(phase = phase.copy(expiresAt = until)) else it }
                expiredNow(_state.value.phase as? LiveAuthPhase.AwaitingApproval ?: return true, until)
            }
            // The session is open: never dropped, even while a user action holds the lock.
            "ok" -> {
                action(wait = true) { afterSession() }
                true
            }
            "blocked" -> { endApproval(phase, LiveAuthErrors.APPROVAL_BLOCKED); true }
            else -> { endApproval(phase, LiveAuthErrors.APPROVAL_EXPIRED); true }
        }
    }

    // ------------------------------------------------------------------ internals

    /** True (and the wait ended) once [expiresAt] has passed. */
    private fun expiredNow(phase: LiveAuthPhase.AwaitingApproval, expiresAt: String?): Boolean {
        val until = expiresAt?.let { runCatching { Instant.parse(it).toEpochMilli() }.getOrNull() } ?: return false
        if (nowMs() < until) return false
        endApproval(phase, LiveAuthErrors.APPROVAL_EXPIRED)
        return true
    }

    private fun sessionKey(): String? = try {
        sessionSigner?.sessionKeyHeader()
    } catch (_: Exception) {
        // No key (Keystore refused): the session is unbound, as on a browser without WebCrypto.
        null
    }

    private fun fail(code: String, retryAfter: Long? = null) =
        _state.update { it.copy(error = LiveAuthError(code, retryAfter)) }

    private fun offerSignupTerms(version: String) =
        _state.update { it.copy(signupTerms = TermsOffer(version, termsBundled(version))) }

    /** The Terms moved between display and submit: show the new version, send nothing. */
    private fun termsMoved(current: String) {
        offerSignupTerms(current)
        fail(if (termsBundled(current)) LiveAuthErrors.TERMS_CHANGED else LiveAuthErrors.TERMS_APP_OUTDATED)
    }

    private fun versionOf(error: X2fApiError, fallback: kotlinx.serialization.json.JsonElement? = null): String? {
        val v = (error as? X2fApiError.TermsRequired)?.version ?: fallback
        return (v as? JsonPrimitive)?.takeIf { it.isString }?.contentOrNull
    }

    private fun endApproval(phase: LiveAuthPhase.AwaitingApproval, code: String) = _state.update {
        if (it.phase != phase) it else it.copy(phase = LiveAuthPhase.LoggedOut, error = LiveAuthError(code))
    }

    /**
     * A sign-in or sign-up begins: whoever finishes it may be another account than the one whose cookie
     * was held. An unresolved session (Unknown: the session check failed with a network error, a 5xx, a
     * 429 or a proof retry) is not signed in from here on (LoggedOut), and the attempt is counted, so the
     * account it ends in never inherits the unresolved session's room or trade start (sameLiveSession).
     *
     * Deliberately one way: a sign-in that then fails, is refused or is cancelled (the passkey sheet
     * closed, a wrong recovery code, a blank field) leaves the phase at LoggedOut, not back at Unknown.
     * The held cookie may still be valid; the next refresh (opening Sign in again) reads it and moves
     * on from there. Going back to Unknown would let a later SignedIn match the released session again.
     */
    private fun beginSignIn() = _state.update {
        it.copy(
            phase = if (it.phase == LiveAuthPhase.Unknown) LiveAuthPhase.LoggedOut else it.phase,
            signInAttempts = it.signInAttempts + 1,
        )
    }

    /**
     * Serialises user actions, marks busy, and maps every failure to [LiveAuthUiState.error]. A tap
     * while another action runs is dropped; [wait] queues instead (the approval's session).
     */
    private suspend fun action(wait: Boolean = false, block: suspend () -> Unit) {
        if (wait) actionLock.lock() else if (!actionLock.tryLock()) return
        _state.update { it.copy(busy = true, error = null) }
        try {
            block()
        } catch (e: CancellationException) {
            throw e
        } catch (e: X2fApiException) {
            apiFailed(e.status, e.error, retryAfter = e.retryAfterSeconds, body = e.body?.version)
        } catch (_: Exception) {
            fail(LiveAuthErrors.NETWORK)
        } finally {
            _state.update { it.copy(busy = false) }
            actionLock.unlock()
        }
    }

    private suspend fun loginResult(r: WebAuthnLoginResultDto) {
        when (r.status) {
            "ok" -> afterSession()
            "approve-on-device" -> {
                val id = r.approvalId ?: return fail(LiveAuthErrors.UNSUPPORTED_LOGIN)
                _state.update { it.copy(phase = LiveAuthPhase.AwaitingApproval(id, r.number, r.expiresAt)) }
                if (autoPollApproval) startPolling()
            }
            // `second-factor` is for staff and owner accounts only (auth/login.ts); never a trader's.
            else -> fail(LiveAuthErrors.UNSUPPORTED_LOGIN)
        }
    }

    private fun startPolling() {
        pollJob?.cancel()
        pollJob = scope.launch {
            while (isActive) {
                delay(pollIntervalMs)
                if (pollApprovalOnce()) break
            }
        }
    }

    /**
     * After a session opened (or to read one): the first thing the server still wants, in the web's
     * order, read from `GET /v1/account/me` every time: Terms, a replaced recovery code to show, a
     * second kind of login method, a recovery code, then `onboarding/end` (idempotent: it closes the
     * creating session's confirm-free sign-up window; a no-op for any other session).
     */
    private suspend fun afterSession() {
        val me = meWithProof() ?: return
        if (!me.termsCurrent) {
            _state.update { it.copy(phase = LiveAuthPhase.TermsRequired(api.account.terms().version)) }
            return
        }
        if (me.recoveryCodeToShow) {
            val code = api.account.revealRecoveryCode().code
            _state.update { it.copy(phase = LiveAuthPhase.RecoveryCode(code)) }
            return
        }
        if (me.setupOnly || !LoginMethodRule.enough(me.methods)) {
            _state.update { it.copy(phase = LiveAuthPhase.SecondMethodRequired) }
            return
        }
        if (RECOVERY_CODES !in me.methods) {
            _state.update { it.copy(phase = LiveAuthPhase.RecoveryCodeMissing) }
            return
        }
        endOnboarding()
        _state.update { it.copy(phase = LiveAuthPhase.SignedIn(me)) }
    }

    /** `POST /v1/account/onboarding/end`; a team member's session (403 `owner-only`) has no window to close. */
    private suspend fun endOnboarding() {
        try {
            api.account.endOnboarding()
        } catch (e: X2fApiException) {
            if (e.error != X2fApiError.OwnerOnly) throw e
        }
    }

    /**
     * `GET /v1/account/me`; a bound session without a fresh `__Host-x2f_bound` (401
     * `session-proof-required`) renews it once with the device key, then reads again, once. Null when
     * there is no usable session ([LiveAuthPhase.LoggedOut]) or nothing is known yet (network, 5xx,
     * 429 on the renewal: the phase is kept and the error says to try again).
     */
    private suspend fun meWithProof(): AccountMeDto? {
        try {
            return api.account.me()
        } catch (e: X2fApiException) {
            when (e.error) {
                X2fApiError.NotAuthenticated -> {
                    _state.update { it.copy(phase = LiveAuthPhase.LoggedOut) }
                    return null
                }
                X2fApiError.SessionProofRequired -> Unit
                else -> throw e
            }
        }
        val signer = sessionSigner
        when (if (signer == null) SessionProofResult.NotBound else api.sessionProof.renew(signer::sign)) {
            is SessionProofResult.Renewed -> Unit
            SessionProofResult.RetryLater -> {
                fail(LiveAuthErrors.NETWORK)
                return null
            }
            else -> return proofFailed()
        }
        return try {
            api.account.me()
        } catch (e: X2fApiException) {
            // Renewed, yet still refused: never loop on it.
            if (e.error == X2fApiError.SessionProofRequired) proofFailed() else throw e
        }
    }

    private fun proofFailed(): AccountMeDto? {
        _state.update { it.copy(phase = LiveAuthPhase.LoggedOut, error = LiveAuthError(LiveAuthErrors.SESSION_PROOF_FAILED)) }
        return null
    }

    /**
     * Calls [call] without a confirm token (the sign-up window); on 403 `confirm-required` gets one
     * with a passkey confirm for [action] and calls again. Null when the confirm did not finish
     * (its failure is already in the state).
     */
    private suspend fun <T> confirmIfNeeded(action: JsonObject, call: suspend (String?) -> T): T? {
        try {
            return call(null)
        } catch (e: X2fApiException) {
            if (e.error != X2fApiError.ConfirmRequired) throw e
        }
        return when (val r = passkeys.confirm(action)) {
            is PasskeyFlowResult.Done -> call(r.value?.value)
            is PasskeyFlowResult.Ceremony -> { ceremonyFailed(r.outcome); null }
            is PasskeyFlowResult.Api -> { apiFailed(r.status, r.error); null }
        }
    }

    private fun ceremonyFailed(outcome: PasskeyOutcome) {
        val code = when (outcome) {
            // The person closed the sheet: not an error.
            PasskeyOutcome.Cancelled -> return
            PasskeyOutcome.NoCredential -> "no-credential"
            PasskeyOutcome.Interrupted -> "interrupted"
            PasskeyOutcome.InvalidOptions -> "invalid-options"
            is PasskeyOutcome.Unavailable -> "unavailable"
            is PasskeyOutcome.DomError -> if (outcome.alreadyRegistered) "already-registered" else "dom-${outcome.name}"
            is PasskeyOutcome.InvalidResponse -> "invalid-response"
            is PasskeyOutcome.Failed -> "failed"
            is PasskeyOutcome.Success -> return
        }
        fail(LiveAuthErrors.PASSKEY_PREFIX + code)
    }

    private suspend fun apiFailed(
        status: Int,
        error: X2fApiError,
        retryAfter: Long? = null,
        body: kotlinx.serialization.json.JsonElement? = null,
    ) {
        when (error) {
            is X2fApiError.TermsRequired -> {
                val version = versionOf(error, body) ?: runCatching { api.account.terms().version }.getOrNull()
                if (version != null) {
                    _state.update { it.copy(phase = LiveAuthPhase.TermsRequired(version)) }
                    return
                }
            }
            X2fApiError.SecondMethodRequired -> {
                _state.update { it.copy(phase = LiveAuthPhase.SecondMethodRequired) }
                return
            }
            else -> Unit
        }
        fail(error.code, retryAfter ?: retryOf(error))
        if (status == 401 && error == X2fApiError.NotAuthenticated) _state.update { it.copy(phase = LiveAuthPhase.LoggedOut) }
    }

    private fun retryOf(e: X2fApiError): Long? = when (e) {
        is X2fApiError.SlowDown -> e.retryAfterSeconds
        is X2fApiError.Locked -> e.retryAfterSeconds
        is X2fApiError.Busy -> e.retryAfterSeconds
        else -> null
    }

    override fun onCleared() {
        pollJob?.cancel()
        super.onCleared()
    }

    companion object {
        /** Sent as `deviceLabel` (60 characters at most server-side); never a device identifier. */
        const val DEFAULT_DEVICE_LABEL = "X2F app on Android"

        private const val RECOVERY_CODES = "recovery-codes"

        /** confirm.ts / totp.ts: `{ kind: 'add-method', method: 'totp' }`. */
        val TOTP_ACTION = JsonObject(mapOf("kind" to JsonPrimitive("add-method"), "method" to JsonPrimitive("totp")))

        /** recovery.ts: `{ kind: 'new-recovery-codes' }`. */
        val RECOVERY_ACTION = JsonObject(mapOf("kind" to JsonPrimitive("new-recovery-codes")))

        fun factory(
            api: X2fApiEndpoints,
            authenticator: PasskeyAuthenticator,
            sessionSigner: DeviceSessionProofSigner?,
        ): ViewModelProvider.Factory = object : ViewModelProvider.Factory {
            @Suppress("UNCHECKED_CAST")
            override fun <T : ViewModel> create(modelClass: Class<T>): T =
                LiveAuthViewModel(api, authenticator, sessionSigner) as T
        }
    }
}
