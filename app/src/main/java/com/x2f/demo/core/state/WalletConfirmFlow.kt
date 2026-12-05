package com.x2f.demo.core.state

import com.x2f.demo.core.auth.PasskeyFlowResult
import com.x2f.demo.core.network.X2fApiException
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.launch

/** What the confirm card's buttons call ([com.x2f.demo.ui.screens.WalletConfirmCard]). */
interface WalletConfirmControls {
    /** "Use your passkey" / "Use your security key" ([method] `passkey` or `security-key`). */
    fun confirmWithKey(method: String)

    /** "Use your PGP key" and "Get a new message". */
    fun startPgp()
    fun setPgpCode(v: String)

    /** "Confirm" with the decrypted code. */
    fun finishPgp()

    /** "Cancel": the save ends with nothing to report. */
    fun cancelConfirm()
}

/**
 * The confirm-it's-you a wallet add opens (web screens/auth/ConfirmSheet.tsx `useConfirm`): [prove] is
 * [withConfirm]'s prover. It shows the action with the account's own login methods, and answers with the
 * token of the one the person used (a passkey, a security key, or a decrypted PGP code). Shared by the
 * quote's Add a new address ([AddWalletViewModel]) and Settings, Your wallets ([WalletsViewModel]); each
 * keeps the open confirm in its own state through [read] and [write].
 */
class WalletConfirmFlow(
    private val api: AddWalletApi,
    private val scope: CoroutineScope,
    private val read: () -> ConfirmUi?,
    private val write: ((ConfirmUi?) -> ConfirmUi?) -> Unit,
) {
    private var pending: CompletableDeferred<String>? = null

    /** The confirm method's call in flight (a key ceremony, a PGP start or finish). */
    private var confirmJob: Job? = null

    /** ConfirmSheet.tsx `useConfirm().prove`: opens the confirm once; a second one while open is refused. */
    suspend fun prove(action: WalletConfirmAction): String {
        if (pending != null) throw ConfirmAbort(busy = true)
        val deferred = CompletableDeferred<String>()
        pending = deferred
        try {
            val methods = withSessionProof(api) { api.me() }.methods
            write { ConfirmUi(action, confirmMethods(methods)) }
            return deferred.await()
        } finally {
            if (pending === deferred) {
                pending = null
                confirmJob?.cancel()
            }
            write { null }
        }
    }

    /** Closes the confirm: the save ends with nothing to report, and any method's call in flight is dropped. */
    fun cancel() {
        confirmJob?.cancel()
        pending?.completeExceptionally(ConfirmAbort(busy = false))
    }

    /** Drops everything (a reset form, a cleared view model). */
    fun close() {
        confirmJob?.cancel()
        pending?.completeExceptionally(ConfirmAbort(busy = false))
        pending = null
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
        pending === d && !d.isCompleted && read()?.action == c.action

    private fun confirmBusy(method: String): ConfirmUi? {
        val c = read() ?: return null
        if (c.busy != null) return null
        write { c.copy(busy = method, error = null) }
        return c
    }

    private fun confirmFailed(d: CompletableDeferred<String>, c: ConfirmUi, error: String) {
        if (!stillOpen(d, c)) return
        write { it?.copy(busy = null, error = error) }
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
                if (stillOpen(d, c)) write { it?.copy(busy = null, pgp = challenge, pgpCode = "") }
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                confirmFailed(d, c, refusalText(e, CONFIRM_PGP_START_FAILED))
            }
        }
    }

    fun setPgpCode(v: String) = write { it?.copy(pgpCode = v) }

    /** "Confirm" with the decrypted code. */
    fun finishPgp() {
        val challenge = read()?.pgp ?: return
        val code = read()?.pgpCode?.trim().orEmpty()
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
}
