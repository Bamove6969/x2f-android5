package com.x2f.demo.core.state

import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import com.x2f.demo.core.auth.ConfirmToken
import com.x2f.demo.core.auth.PasskeyFlowResult
import com.x2f.demo.core.auth.PasskeyServerFlow
import com.x2f.demo.core.network.AccountMeDto
import com.x2f.demo.core.network.AddWalletRequest
import com.x2f.demo.core.network.PgpChallengeDto
import com.x2f.demo.core.network.WalletAddResult
import com.x2f.demo.core.network.WalletRuleDto
import com.x2f.demo.core.network.X2fApiEndpoints
import com.x2f.demo.core.network.SessionProofResult
import com.x2f.demo.core.network.X2fApiError
import com.x2f.demo.core.network.X2fApiException
import com.x2f.demo.core.security.DeviceSessionProofSigner
import com.x2f.demo.core.security.TypedAddressRecords
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.serialization.json.JsonObject

/** What the add asks of the API (a fake in tests; [asAddWalletApi] in the app). */
interface AddWalletApi {
    suspend fun rule(): WalletRuleDto
    suspend fun me(): AccountMeDto
    suspend fun add(body: AddWalletRequest): WalletAddResult

    /** A passkey or security key's confirm for [action] (`/v1/confirm/webauthn/start|finish`). */
    suspend fun webauthnConfirm(action: JsonObject): PasskeyFlowResult<ConfirmToken?>
    suspend fun pgpStart(action: JsonObject): PgpChallengeDto

    /** The confirm token for the decrypted [code]. */
    suspend fun pgpFinish(challengeId: String, code: String): String

    /**
     * Answers 401 `session-proof-required` without a new login (LiveAuthViewModel `meWithProof`): true when
     * the session's bound cookie was renewed, false when it could not be (no device key, refused, offline).
     */
    suspend fun renewSessionProof(): Boolean
}

fun X2fApiEndpoints.asAddWalletApi(passkeys: PasskeyServerFlow, signer: DeviceSessionProofSigner?): AddWalletApi {
    val e = this
    return object : AddWalletApi {
        override suspend fun rule() = e.wallets.rule()
        override suspend fun me() = e.account.me()
        override suspend fun add(body: AddWalletRequest) = e.wallets.add(body)
        override suspend fun webauthnConfirm(action: JsonObject) = passkeys.confirm(action)
        override suspend fun pgpStart(action: JsonObject) = e.account.confirmPgpStart(action)
        override suspend fun pgpFinish(challengeId: String, code: String) = e.account.confirmPgpFinish(challengeId, code).confirmToken
        override suspend fun renewSessionProof(): Boolean =
            signer != null && e.sessionProof.renew(signer::sign) is SessionProofResult.Renewed
    }
}

/** True for a 401 `session-proof-required`: the bound cookie lapsed; renewing it answers it. */
fun isSessionProofRequired(e: Throwable): Boolean = e is X2fApiException && e.error == X2fApiError.SessionProofRequired

/**
 * [block], and once more after renewing the session proof when it was refused 401 `session-proof-required`
 * (as LiveAuthViewModel `meWithProof`): never more than one renewal, and a renewal that fails rethrows.
 */
suspend fun <T> withSessionProof(api: AddWalletApi, block: suspend () -> T): T = try {
    block()
} catch (e: X2fApiException) {
    if (!isSessionProofRequired(e) || !api.renewSessionProof()) throw e
    block()
}

/** The open confirm-it's-you (ConfirmSheet.tsx): the action, the account's methods, and its PGP step. */
data class ConfirmUi(
    val action: WalletConfirmAction,
    val methods: List<String>,
    /** The method whose answer is on its way, or null. */
    val busy: String? = null,
    val error: String? = null,
    val pgp: PgpChallengeDto? = null,
    val pgpCode: String = "",
) {
    /** Never prints the action (its address hash and ending), the PGP message or the code. */
    override fun toString(): String =
        "ConfirmUi(methods=$methods, busy=$busy, error=${error != null}, pgp=${pgp != null}, pgpCode=${if (pgpCode.isEmpty()) "" else "<redacted>"})"
}

/** How the add ended for the quote (NewAddressSheet.tsx `NewAddressResult`). */
sealed interface AddWalletDone {
    /** Saved and usable now: the quote picks [walletId] for this trade. */
    data class Usable(val walletId: String) : AddWalletDone

    /** Saved, usable from [usableFrom]: the quote reads its list again; nothing is picked. */
    data class Waits(val usableFrom: String) : AddWalletDone
}

data class AddWalletState(
    val label: String = "",
    val address: String = "",
    /** NewAddressSheet.tsx: "This trade only" first. */
    val oneTime: Boolean = true,
    val rule: WalletRuleDto? = null,
    /** False for a team member (wallets are the lead's: the form is not offered); null until known. */
    val owner: Boolean? = null,
    /** The rule and owner reads answered (owner null after this: it could not be checked; Save stays off). */
    val loaded: Boolean = false,
    val saving: Boolean = false,
    val error: String? = null,
    val confirm: ConfirmUi? = null,
    val done: AddWalletDone? = null,
    /** The opening ([AddWalletViewModel.open]) this form belongs to: a screen for another opening shows none of it. */
    val session: Int? = null,
    /** [done] was handed to the quote ([AddWalletViewModel.consumeDone]): never handed again. */
    val handedOff: Boolean = false,
) {
    val trimmed: String get() = address.trim()

    /** The name's sentence (walletNameHelp), or null. */
    val nameHelp: String? get() = walletNameHelp(label, if (trimmed.isEmpty()) emptyList() else listOf(trimmed))

    /** Save address is enabled (NewAddressSheet.tsx). */
    val canSave: Boolean get() = trimmed.isNotEmpty() && !saving && nameHelp == null && done == null && owner == true

    override fun toString(): String = "AddWalletState(saving=$saving, done=$done, confirm=${confirm != null}, session=$session)"
}

/** ConfirmSheet.tsx's sentence for a failed key. */
const val CONFIRM_KEY_FAILED = "That did not work. Try again, or use another method."

/** ConfirmSheet.tsx's sentence for a refused PGP code. */
const val CONFIRM_PGP_FAILED = "That code did not work. It may have expired: get a new message and try again."

/** ConfirmSheet.tsx's sentence when the PGP check could not start. */
const val CONFIRM_PGP_START_FAILED = "Could not start the PGP check. Try again."

/**
 * Add a new address (NewAddressSheet.tsx) on the live quote: one `POST /v1/wallets` under one
 * confirm-it's-you bound to the exact address ([withConfirm], [walletAction]). The API's answer must
 * carry exactly the address typed here; this device records it under the id the API gave
 * ([TypedAddressRecords.recordTypedAddress], which also pins it as the payout) before that check, as
 * the web does. A record that could not be kept fails closed: nothing is picked ([ADD_NOT_RECORDED]).
 *
 * Nothing typed here goes in a Bundle: the state lives in this view model only.
 */
class AddWalletViewModel(
    private val api: AddWalletApi,
    private val records: TypedAddressRecords,
    scope: CoroutineScope? = null,
) : ViewModel() {

    private val scope: CoroutineScope = scope ?: viewModelScope
    private val _state = MutableStateFlow(AddWalletState())
    val state: StateFlow<AddWalletState> = _state.asStateFlow()

    private var pending: CompletableDeferred<String>? = null
    private var loadJob: Job? = null
    private var saveJob: Job? = null
    /** The confirm method's call in flight (a key ceremony, a PGP start or finish). */
    private var confirmJob: Job? = null
    private var session: Int? = null

    /**
     * The screen was opened as [session] (a number the caller bumps each time it opens it): a new one
     * starts a fresh form; the same one again (a rotation) keeps what is on screen.
     */
    fun open(session: Int) {
        if (this.session == session) return
        this.session = session
        reset()
    }

    /** A fresh form: anything typed before is dropped. */
    fun reset() {
        saveJob?.cancel()
        confirmJob?.cancel()
        pending?.completeExceptionally(ConfirmAbort(busy = false))
        pending = null
        _state.value = AddWalletState(session = session)
        load()
    }

    /**
     * The quote takes the usable wallet of this opening, once: true only the first time for [session]'s
     * [AddWalletDone.Usable] of [walletId]. A re-opened screen never replays an earlier opening's wallet.
     */
    fun consumeDone(session: Int, walletId: String): Boolean {
        val s = _state.value
        if (s.session != session || s.handedOff || s.done != AddWalletDone.Usable(walletId)) return false
        _state.value = s.copy(handedOff = true)
        return true
    }

    /** Reads the rule and the account again after they could not be read. */
    fun retryLoad() {
        if (_state.value.loaded && _state.value.owner == null) load()
    }

    private fun load() {
        loadJob?.cancel()
        loadJob = scope.launch {
            val rule = try {
                withSessionProof(api) { api.rule() }
            } catch (e: CancellationException) {
                throw e
            } catch (_: Exception) {
                null
            }
            val owner = try {
                withSessionProof(api) { api.me() }.isOwner
            } catch (e: CancellationException) {
                throw e
            } catch (_: Exception) {
                null // unknown: Save stays off until it is known (a team member is refused anyway)
            }
            _state.update { it.copy(rule = rule, owner = owner, loaded = true) }
        }
    }

    fun setLabel(v: String) = _state.update { if (it.done != null) it else it.copy(label = v.take(WALLET_LABEL_MAX * 4), error = null) }
    fun setAddress(v: String) = _state.update { if (it.done != null) it else it.copy(address = v, error = null) }
    fun setOneTime(v: Boolean) = _state.update { if (it.done != null) it else it.copy(oneTime = v) }

    /** Save address (NewAddressSheet.tsx `save`). */
    fun save() {
        val s = _state.value
        if (!s.canSave) return
        val typed = s.trimmed
        _state.update { it.copy(saving = true, error = null) }
        saveJob = scope.launch {
            try {
                val body = { token: String? -> AddWalletRequest("other", newAddressLabel(s.label), typed, oneTime = s.oneTime, confirmToken = token) }
                val result = withConfirm(walletAction(typed), { token -> withSessionProof(api) { api.add(body(token)) } }, ::prove)
                answered(result, typed)
            } catch (e: CancellationException) {
                throw e
            } catch (_: ConfirmAbort) {
                // Closed or already open: nothing to report.
            } catch (e: Exception) {
                _state.update { it.copy(error = addError(e)) }
            } finally {
                _state.update { it.copy(saving = false) }
            }
        }
    }

    private suspend fun answered(result: WalletAddResult, typed: String) {
        when (result) {
            is WalletAddResult.Added -> {
                val w = result.wallets.singleOrNull()
                if (w == null) {
                    _state.update { it.copy(error = NewAddressCopy.MISMATCH) }
                    return
                }
                // Review 17 Nov M4: recorded under the id the API gave, before the answer is checked (web order).
                val recorded = keep { records.recordTypedAddress(w.id, typed) }
                when {
                    w.address != typed -> _state.update { it.copy(error = NewAddressCopy.MISMATCH) }
                    !recorded -> _state.update { it.copy(error = ADD_NOT_RECORDED) }
                    w.usable -> _state.update { it.copy(done = AddWalletDone.Usable(w.id)) }
                    else -> _state.update { it.copy(done = AddWalletDone.Waits(w.usableFrom)) }
                }
            }
            is WalletAddResult.Staged -> {
                keep { records.recordStagedAddress(typed) }
                _state.update { it.copy(error = ADD_STAGED) }
            }
        }
    }

    /** Runs a record; false when it threw (it is never retried silently, and the person is told). */
    private suspend fun keep(block: suspend () -> Unit): Boolean = try {
        block()
        true
    } catch (e: CancellationException) {
        throw e
    } catch (_: Exception) {
        false
    }

    // ------------------------------------------------------------------------ confirm-it's-you

    /** ConfirmSheet.tsx `useConfirm().prove`: opens the confirm once; a second one while open is refused. */
    internal suspend fun prove(action: WalletConfirmAction): String {
        if (pending != null) throw ConfirmAbort(busy = true)
        val deferred = CompletableDeferred<String>()
        pending = deferred
        try {
            val methods = withSessionProof(api) { api.me() }.methods
            _state.update { it.copy(confirm = ConfirmUi(action, confirmMethods(methods))) }
            return deferred.await()
        } finally {
            if (pending === deferred) {
                pending = null
                confirmJob?.cancel()
            }
            _state.update { it.copy(confirm = null) }
        }
    }

    /** Closes the confirm: the save ends with nothing to report, and any method's call in flight is dropped. */
    fun cancelConfirm() {
        confirmJob?.cancel()
        pending?.completeExceptionally(ConfirmAbort(busy = false))
    }

    /**
     * A method's call starts for the confirm open now: the deferred and the action it answers, captured, so a
     * late answer can never complete a later confirm (for another address).
     */
    private fun confirmStart(method: String): Pair<CompletableDeferred<String>, ConfirmUi>? {
        val d = pending ?: return null
        val c = confirmBusy(method) ?: return null
        return d to c
    }

    /** The confirm [d] for [c]'s action is still the one open. */
    private fun stillOpen(d: CompletableDeferred<String>, c: ConfirmUi): Boolean =
        pending === d && !d.isCompleted && _state.value.confirm?.action == c.action

    private fun confirmBusy(method: String): ConfirmUi? {
        val c = _state.value.confirm ?: return null
        if (c.busy != null) return null
        _state.update { it.copy(confirm = c.copy(busy = method, error = null)) }
        return c
    }

    private fun confirmFailed(d: CompletableDeferred<String>, c: ConfirmUi, error: String) {
        if (!stillOpen(d, c)) return
        _state.update { s -> s.copy(confirm = s.confirm?.copy(busy = null, error = error)) }
    }

    /** "Use your passkey" / "Use your security key" ([method] `passkey` or `security-key`). */
    fun confirmWithKey(method: String) {
        val (d, c) = confirmStart(method) ?: return
        confirmJob = scope.launch {
            val token = try {
                when (val r = api.webauthnConfirm(c.action.json())) {
                    is PasskeyFlowResult.Done -> r.value?.value
                    is PasskeyFlowResult.Ceremony -> null
                    is PasskeyFlowResult.Api -> {
                        confirmFailed(d, c, refusalText(X2fApiException(r.status, r.error, null, "POST", "/v1/confirm/webauthn"), CONFIRM_KEY_FAILED))
                        return@launch
                    }
                }
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                confirmFailed(d, c, refusalText(e, CONFIRM_KEY_FAILED))
                return@launch
            }
            if (token == null) confirmFailed(d, c, CONFIRM_KEY_FAILED) else if (stillOpen(d, c)) d.complete(token)
        }
    }

    /** "Use your PGP key" and "Get a new message": the challenge to decrypt. */
    fun startPgp() {
        val (d, c) = confirmStart("pgp") ?: return
        confirmJob = scope.launch {
            try {
                val challenge = api.pgpStart(c.action.json())
                if (stillOpen(d, c)) _state.update { s -> s.copy(confirm = s.confirm?.copy(busy = null, pgp = challenge, pgpCode = "")) }
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                confirmFailed(d, c, refusalText(e, CONFIRM_PGP_START_FAILED))
            }
        }
    }

    fun setPgpCode(v: String) = _state.update { s -> s.copy(confirm = s.confirm?.copy(pgpCode = v)) }

    /** "Confirm" with the decrypted code. */
    fun finishPgp() {
        val challenge = _state.value.confirm?.pgp ?: return
        val code = _state.value.confirm?.pgpCode?.trim().orEmpty()
        if (code.isEmpty()) return
        val (d, c) = confirmStart("pgp") ?: return
        confirmJob = scope.launch {
            try {
                val token = api.pgpFinish(challenge.challengeId, code)
                if (stillOpen(d, c)) d.complete(token)
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                confirmFailed(d, c, refusalText(e, CONFIRM_PGP_FAILED))
            }
        }
    }

    override fun onCleared() {
        confirmJob?.cancel()
        saveJob?.cancel()
        loadJob?.cancel()
        pending?.completeExceptionally(ConfirmAbort(busy = false))
        super.onCleared()
    }
}
