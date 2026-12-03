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

/*
 * Live trader sign-up and sign-in against the server URL from Settings. Server truth
 * (Bamove6969/X2F origin/main): docs/android-auth.md, docs/android-api-contract.md "Auth", and the
 * routes in apps/api/src/auth/{webauthn,approval,recovery,totp,confirm,deviceBound,setupOnly}.ts and
 * apps/api/src/routes/account.ts.
 *
 * Sign-up follows the web's SetupFlow order (apps/web/src/screens/setup/SetupFlow.tsx): Terms version
 * (`GET /v1/terms`) → passkey registration (makes the account and the session) → a second kind of login
 * method (an authenticator app; a second passkey is the same kind and never counts, setupOnly.ts) →
 * the recovery code, shown once → `POST /v1/account/onboarding/end`.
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

    /** 403 `terms-required` / `termsCurrent: false`: accept [version] with `POST /v1/account/terms`. */
    data class TermsRequired(val version: String) : LiveAuthPhase

    /**
     * The account holds fewer than two kinds of login method (403 `second-method-required`, or a
     * sign-up that has not added one yet). [signup]: inside the creating session's sign-up window.
     */
    data class SecondMethodRequired(val signup: Boolean) : LiveAuthPhase

    /** An authenticator-app enrolment in progress. Shown only on a FLAG_SECURE route. */
    class TotpEnrol(val challengeId: String, val otpauthUri: String, val secret: String, val signup: Boolean) : LiveAuthPhase {
        override fun toString(): String = "TotpEnrol(challengeId=$challengeId, <secret redacted>, signup=$signup)"
    }

    /** A recovery code to show exactly once. Shown only on a FLAG_SECURE route; never persisted. */
    class RecoveryCode(val code: String, val signup: Boolean) : LiveAuthPhase {
        override fun toString(): String = "RecoveryCode(<redacted>, signup=$signup)"
    }

    /** A full session. */
    data class SignedIn(val me: AccountMeDto) : LiveAuthPhase

    /** Phases that display a secret: the UI must render them only on a route in SENSITIVE_ROUTES. */
    val showsSecret: Boolean get() = this is TotpEnrol || this is RecoveryCode
}

/** A refusal to show: the server's error code (or a local one), with its retry delay when sent. */
data class LiveAuthError(val code: String, val retryAfterSeconds: Long? = null)

data class LiveAuthUiState(
    val phase: LiveAuthPhase = LiveAuthPhase.Unknown,
    val busy: Boolean = false,
    val error: LiveAuthError? = null,
    /** The Trade Tag of the account signed up in this run (for the welcome line). */
    val tradeTag: String? = null,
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
    scope: CoroutineScope? = null,
) : ViewModel() {

    private val scope: CoroutineScope = scope ?: viewModelScope
    private val passkeys = PasskeyServerFlow(api.webauthn, authenticator)
    private val actionLock = Mutex()
    private var pollJob: Job? = null

    /** A sign-up made the account in this run and has not reached onboarding/end yet. */
    @Volatile private var signupInProgress = false

    private val _state = MutableStateFlow(LiveAuthUiState())
    val state: StateFlow<LiveAuthUiState> = _state.asStateFlow()

    /** Runs [block] in the holder's scope (UI entry point). */
    fun launch(block: suspend LiveAuthViewModel.() -> Unit): Job = scope.launch { block() }

    fun dismissError() = _state.update { it.copy(error = null) }

    // ------------------------------------------------------------------ public flows

    /** Reads the session (`GET /v1/account/me`) and moves to the phase it calls for. */
    suspend fun refresh() = action { afterSession(signupStep = false) }

    /**
     * Sign-up with a passkey: `GET /v1/terms`, then `POST /v1/register/webauthn/start|finish` with
     * `acceptedTerms` equal to that version and `X2F-Session-Key` on `finish`.
     */
    suspend fun signUp(tradeTag: String, loginName: String, termsTicked: Boolean) = action {
        if (!termsTicked) return@action fail(LiveAuthErrors.TERMS_NOT_TICKED)
        val tag = tradeTag.trim()
        val name = loginName.trim()
        if (tag.isEmpty() || name.isEmpty()) return@action fail(LiveAuthErrors.NAMES_MISSING)
        val version = api.account.terms().version
        when (val r = passkeys.register(tag, name, version, deviceLabel, sessionKey = sessionKey())) {
            is PasskeyFlowResult.Done -> {
                signupInProgress = true
                _state.update { it.copy(tradeTag = r.value.tradeTag) }
                afterSession(signupStep = true)
            }
            is PasskeyFlowResult.Ceremony -> ceremonyFailed(r.outcome)
            is PasskeyFlowResult.Api -> apiFailed(r.status, r.error, signup = true)
        }
    }

    /** Passkey sign-in: discoverable (`start {}`) when [loginName] is blank. */
    suspend fun signInWithPasskey(loginName: String? = null) = action {
        when (val r = passkeys.login(loginName?.trim()?.takeIf { it.isNotEmpty() }, deviceLabel, sessionKey = sessionKey())) {
            is PasskeyFlowResult.Done -> loginResult(r.value)
            is PasskeyFlowResult.Ceremony -> ceremonyFailed(r.outcome)
            is PasskeyFlowResult.Api -> apiFailed(r.status, r.error, signup = false)
        }
    }

    /** `POST /v1/login/backup { loginName, kind: 'recovery-code', code, deviceLabel }`. */
    suspend fun signInWithRecoveryCode(loginName: String, code: String) = action {
        if (loginName.isBlank() || code.isBlank()) return@action fail(LiveAuthErrors.NAMES_MISSING)
        api.account.backupLogin(loginName.trim(), code.trim(), deviceLabel, sessionKey())
        afterSession(signupStep = false)
    }

    /** Accepts the version the server asked for, then continues. */
    suspend fun acceptTerms() = action {
        val phase = _state.value.phase as? LiveAuthPhase.TermsRequired ?: return@action
        api.account.acceptTerms(phase.version)
        afterSession(signupStep = false)
    }

    /**
     * `POST /v1/account/totp/start`: no confirm token inside the sign-up window; outside it the
     * server answers 403 `confirm-required` and a passkey confirm for `add-method:totp` gets one.
     */
    suspend fun startTotp() = action {
        val signup = (_state.value.phase as? LiveAuthPhase.SecondMethodRequired)?.signup ?: false
        val enrol = confirmIfNeeded(TOTP_ACTION) { t -> api.account.totpStart(t) } ?: return@action
        _state.update { it.copy(phase = LiveAuthPhase.TotpEnrol(enrol.challengeId, enrol.otpauthUri, enrol.secret, signup)) }
    }

    /** `POST /v1/account/totp/finish { challengeId, code }`; a wrong code stays on the enrolment. */
    suspend fun finishTotp(code: String) = action {
        val phase = _state.value.phase as? LiveAuthPhase.TotpEnrol ?: return@action
        api.account.totpFinish(phase.challengeId, code.trim())
        // The secret leaves memory here.
        _state.update { it.copy(phase = LiveAuthPhase.SecondMethodRequired(phase.signup)) }
        afterSession(signupStep = phase.signup)
    }

    /** Leaves the TOTP enrolment without finishing it. */
    fun cancelTotp() = _state.update { s ->
        val p = s.phase as? LiveAuthPhase.TotpEnrol ?: return@update s
        s.copy(phase = LiveAuthPhase.SecondMethodRequired(p.signup))
    }

    /** The person wrote the code down: it leaves memory, and a sign-up ends. */
    suspend fun recoveryCodeSaved() = action {
        val phase = _state.value.phase as? LiveAuthPhase.RecoveryCode ?: return@action
        _state.update { it.copy(phase = LiveAuthPhase.Unknown) }
        afterSession(signupStep = phase.signup)
    }

    /** `POST /v1/login/approval/:id/cancel`. */
    suspend fun cancelApproval() = action {
        val phase = _state.value.phase as? LiveAuthPhase.AwaitingApproval ?: return@action
        pollJob?.cancel()
        try {
            api.account.cancelApproval(phase.approvalId)
        } catch (e: X2fApiException) {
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
            signupInProgress = false
            _state.update { it.copy(phase = LiveAuthPhase.LoggedOut, tradeTag = null) }
        }
    }

    /**
     * One approval poll. True when the wait is over (signed in, blocked or expired). Sends
     * `X2F-Session-Key`: the `ok` answer opens the session.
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
            if (e.status == 429 || e.status >= 500) return false
            endApproval(phase, e.error.code)
            return true
        } catch (_: Exception) {
            return false
        }
        if (_state.value.phase != phase) return true
        return when (answer.status) {
            "waiting" -> false
            "ok" -> {
                action { afterSession(signupStep = false) }
                true
            }
            "blocked" -> { endApproval(phase, LiveAuthErrors.APPROVAL_BLOCKED); true }
            else -> { endApproval(phase, LiveAuthErrors.APPROVAL_EXPIRED); true }
        }
    }

    // ------------------------------------------------------------------ internals

    private fun sessionKey(): String? = try {
        sessionSigner?.sessionKeyHeader()
    } catch (_: Exception) {
        // No key (Keystore refused): the session is unbound, as on a browser without WebCrypto.
        null
    }

    private fun fail(code: String, retryAfter: Long? = null) =
        _state.update { it.copy(error = LiveAuthError(code, retryAfter)) }

    private fun endApproval(phase: LiveAuthPhase.AwaitingApproval, code: String) = _state.update {
        if (it.phase != phase) it else it.copy(phase = LiveAuthPhase.LoggedOut, error = LiveAuthError(code))
    }

    /** Serialises user actions, marks busy, and maps every failure to [LiveAuthUiState.error]. */
    private suspend fun action(block: suspend () -> Unit) {
        if (!actionLock.tryLock()) return
        _state.update { it.copy(busy = true, error = null) }
        try {
            block()
        } catch (e: CancellationException) {
            throw e
        } catch (e: X2fApiException) {
            apiFailed(e.status, e.error, signup = signupContext(), retryAfter = e.retryAfterSeconds)
        } catch (_: Exception) {
            fail(LiveAuthErrors.NETWORK)
        } finally {
            _state.update { it.copy(busy = false) }
            actionLock.unlock()
        }
    }

    private fun signupContext(): Boolean = signupInProgress || when (val p = _state.value.phase) {
        is LiveAuthPhase.SecondMethodRequired -> p.signup
        is LiveAuthPhase.TotpEnrol -> p.signup
        is LiveAuthPhase.RecoveryCode -> p.signup
        else -> false
    }

    private suspend fun loginResult(r: WebAuthnLoginResultDto) {
        when (r.status) {
            "ok" -> afterSession(signupStep = false)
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
     * order. Sign-up only: an authenticator app until two kinds are held, then a new recovery code,
     * then `onboarding/end`.
     */
    private suspend fun afterSession(signupStep: Boolean) {
        val signup = signupStep || signupInProgress
        val me = meWithProof() ?: return
        if (!me.termsCurrent) {
            _state.update { it.copy(phase = LiveAuthPhase.TermsRequired(api.account.terms().version)) }
            return
        }
        if (me.recoveryCodeToShow) {
            val code = api.account.revealRecoveryCode().code
            _state.update { it.copy(phase = LiveAuthPhase.RecoveryCode(code, signup)) }
            return
        }
        if (!LoginMethodRule.enough(me.methods) || me.setupOnly) {
            _state.update { it.copy(phase = LiveAuthPhase.SecondMethodRequired(signup)) }
            return
        }
        if (signup) {
            if ("recovery-codes" !in me.methods) {
                val codes = confirmIfNeeded(RECOVERY_ACTION) { t -> api.account.newRecoveryCodes(t) } ?: return
                val code = codes.codes.firstOrNull() ?: return fail(LiveAuthErrors.NETWORK)
                _state.update { it.copy(phase = LiveAuthPhase.RecoveryCode(code, signup = true)) }
                return
            }
            api.account.endOnboarding()
        }
        signupInProgress = false
        _state.update { it.copy(phase = LiveAuthPhase.SignedIn(me)) }
    }

    /**
     * `GET /v1/account/me`; a bound session without a fresh `__Host-x2f_bound` (401
     * `session-proof-required`) renews it once with the device key, then reads again. Null (and
     * [LiveAuthPhase.LoggedOut]) when there is no session.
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
        val renewed = signer != null && api.sessionProof.renew(signer::sign) is SessionProofResult.Renewed
        if (!renewed) {
            _state.update { it.copy(phase = LiveAuthPhase.LoggedOut, error = LiveAuthError(LiveAuthErrors.SESSION_PROOF_FAILED)) }
            return null
        }
        return api.account.me()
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
            is PasskeyFlowResult.Api -> { apiFailed(r.status, r.error, signupContext()); null }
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

    private suspend fun apiFailed(status: Int, error: X2fApiError, signup: Boolean, retryAfter: Long? = null) {
        when (error) {
            is X2fApiError.TermsRequired -> {
                val version = (error.version as? JsonPrimitive)?.contentOrNull ?: runCatching { api.account.terms().version }.getOrNull()
                if (version != null) {
                    _state.update { it.copy(phase = LiveAuthPhase.TermsRequired(version)) }
                    return
                }
            }
            X2fApiError.SecondMethodRequired -> {
                _state.update { it.copy(phase = LiveAuthPhase.SecondMethodRequired(signup)) }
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
