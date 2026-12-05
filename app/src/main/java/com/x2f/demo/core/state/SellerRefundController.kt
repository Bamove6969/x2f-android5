package com.x2f.demo.core.state

import com.x2f.demo.core.network.NudgeRequest
import com.x2f.demo.core.network.TradeConfirmationsDto
import com.x2f.demo.core.network.TradeEventRequest
import com.x2f.demo.core.network.TradeViewDto
import com.x2f.demo.core.network.X2fApiEndpoints
import com.x2f.demo.core.network.X2fApiException
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch

/*
 * The seller's refund after the time to pay, as the trade room runs it (web screens/trade/SellerRefund.tsx's state
 * and handlers; the rules are SellerRefundRules.kt, the ordered steps SellerRefundFlow.kt).
 *
 * - Time to pay ended: Cancel and get refund ([cancelAndRefund]), Give 30 more min ([extend]), Nudge ([nudge]).
 *   Every tap asks the rules again on the server clock (and Cancel the attested timer check too) before anything is
 *   posted: a tap the rules refuse posts nothing.
 * - Refund in progress: the run this process started and did not finish is resumed when the view shows; with none
 *   (a restart, another device) the signal and the tx set are asked for again ([SellerRefundRuns.runFor]). A failure
 *   shows Retry ([retryRefund]).
 * - Refunded: the refund's confirmations from `GET /v1/trades/:code/confirmations` (web release/seams.ts
 *   `useConfirmations`), complete at 10.
 */

/** What the refund screens call on the API. */
interface SellerRefundApi {
    /** `POST /v1/trades/:code/events` (`extend` or `request-refund`). */
    suspend fun postEvent(code: String, event: RefundEvent)

    /** `POST /v1/nudges`. */
    suspend fun nudge(to: String, context: String)

    suspend fun confirmations(code: String): TradeConfirmationsDto
}

fun X2fApiEndpoints.asSellerRefundApi(): SellerRefundApi {
    val api = this
    return object : SellerRefundApi {
        override suspend fun postEvent(code: String, event: RefundEvent) {
            api.trades.postEvent(code, TradeEventRequest(type = event.wire))
        }

        override suspend fun nudge(to: String, context: String) = api.trades.nudge(NudgeRequest(to, context))

        override suspend fun confirmations(code: String): TradeConfirmationsDto = api.trades.confirmations(code)
    }
}

/** Which button runs (web `busy`). */
enum class RefundBusy { REFUND, EXTEND }

/** The refund-in-progress run (web Refunding `pending`). */
enum class RefundPending { NONE, RUNNING, FAILED }

/** A rule refusal shown in CantDoThat (web `extendRefused`, the nudge limit). */
data class RefundCantDo(val title: String, val code: String, val text: String)

data class SellerRefundState(
    val busy: RefundBusy? = null,
    /** The generic failure line ([SellerRefundCopy.TRY_AGAIN]) under the buttons. */
    val error: Boolean = false,
    /** 409 `no-extensions-left` on extend: CantDoThat, not "try again". */
    val extendRefused: RefundCantDo? = null,
    /** "Nudge sent." or the failure line. */
    val nudgeLine: String? = null,
    /** 429 `too-soon` on a nudge: CantDoThat. */
    val nudgeLimit: RefundCantDo? = null,
    val pending: RefundPending = RefundPending.NONE,
    /** The refund's confirmations (refunded view), or null before the first answer. */
    val confirmations: TradeConfirmationsDto? = null,
    /** The last refund tap was refused `busy` (another room action held the room's lock): [SellerRefundCopy.ROOM_BUSY]. */
    val busyRefused: Boolean = false,
)

/** The screens' words (web SellerRefund.tsx, refundUi.ts, ui/cantDoCodes.ts). */
object SellerRefundCopy {
    const val TRY_AGAIN = "That did not work. Try again."
    /** The room's own line for a `busy` refusal (TradeRoomLiveModel errorTextOf). */
    const val ROOM_BUSY = "Another action is still running."
    const val NUDGE_SENT = "Nudge sent."
    const val EXTEND_TITLE = "You can't give more time"
    const val NUDGE_TITLE = "You can't nudge yet"
    const val NO_EXTENSIONS_LEFT = "This trade has had all the extra time it can get. Cancel and get your refund, or keep waiting for the payment."
    const val NUDGE_TOO_SOON = "You can nudge once every 15 minutes."
    const val NUDGE_TOO_SOON_CODE = "too-soon"

    /** Web `extendCantDoText`: the codes with their own words, else null. */
    fun extendCantDoText(code: String): String? = if (code == TradeRuleCode.NO_EXTENSIONS_LEFT) NO_EXTENSIONS_LEFT else null
}

class SellerRefundController(
    private val code: String,
    private val api: SellerRefundApi,
    private val scope: CoroutineScope,
    trades: Flow<TradeViewDto?>,
    /** This trade's escrow run on this device, or null (none here, or not open yet). */
    private val escrow: () -> EscrowRunHandle?,
    /** Re-reads the trade (web `refresh()` after a tap). */
    private val refresh: suspend () -> Unit,
    private val deviceNowMs: () -> Long = System::currentTimeMillis,
    private val confirmationsPollMs: Long = CONFIRMATIONS_POLL_MS,
    private val confirmationsMaxPollMs: Long = CONFIRMATIONS_MAX_POLL_MS,
    /**
     * The room's one-action-at-a-time lock (LiveTradeViewModel `actionLock`): each refund tap (Cancel and get refund,
     * Give 30 more min, Retry) runs inside it, or is refused `busy` while another room action (a cancel, I've paid,
     * Release) runs. Default: no room lock.
     */
    private val exclusive: suspend (suspend () -> LiveActionResult) -> LiveActionResult = { it() },
    /** The room found that this device holds no escrow run for the trade (none was set up here). */
    val escrowNotHere: StateFlow<Boolean> = MutableStateFlow(false),
) {
    private val _state = MutableStateFlow(SellerRefundState())
    val state: StateFlow<SellerRefundState> = _state.asStateFlow()

    @Volatile private var view: TradeViewDto? = null
    @Volatile private var clock: ServerClock? = null

    /** The extend run is kept until it is done (web `extendRun`): a new one only once the last one finished. */
    private var extendRun: RefundSteps? = null
    private val busyLock = Any()

    /** The refund-in-progress view was entered and its run resumed for that entry. */
    private var refundingEntered = false
    private var confirmationsJob: Job? = null
    private var confirmationsFor: String? = null

    /** The flow's deps: each call goes to the room's current escrow run, never a stale one. */
    val deps: RefundFlowDeps = object : RefundFlowDeps {
        override suspend fun post(event: RefundEvent) = api.postEvent(code, event)
        override suspend fun signal(type: com.x2f.demo.core.escrow.SignalType) = runOrThrow().act(EscrowRunAction.Signal(type))
        override suspend fun buildRefund() = runOrThrow().act(EscrowRunAction.BuildRefund)
    }

    private fun runOrThrow(): EscrowRunHandle = escrow() ?: throw EscrowRunRefused("escrow-not-running")

    init {
        scope.launch { trades.collect { onTrade(it) } }
    }

    /** The server's time now (web `useServerNow`), or null before a view with a readable `serverNow`. */
    fun serverNowMs(): Long? = clock?.now()

    fun deviceNowMs(): Long = deviceNowMs.invoke()

    /** The attested time to pay from this device's escrow run, or null. */
    fun attestedPayWindowMin(): Int? = escrow()?.status?.value?.attestedPayWindowMin

    internal fun onTrade(t: TradeViewDto?) {
        if (t == null) return
        view = t
        clock = ServerClock.of(t.serverNow, deviceNowMs)
        val now = clock?.now()
        val slot = now?.let { SellerRefundRules.slotOf(t, it) }
        if (slot == SellerRefundSlot.REFUNDING) {
            if (!refundingEntered) {
                refundingEntered = true
                scope.launch { resume() }
            }
        } else {
            refundingEntered = false
        }
        val confirmKey = if (slot == SellerRefundSlot.REFUNDED) t.txHash else null
        if (confirmKey != confirmationsFor) {
            confirmationsJob?.cancel()
            confirmationsFor = confirmKey
            confirmationsJob = confirmKey?.let { scope.launch { pollConfirmations() } }
        }
    }

    // ----- taps -------------------------------------------------------------------------------

    fun onCancelAndRefund() {
        scope.launch { cancelAndRefund() }
    }

    fun onExtend() {
        scope.launch { extend() }
    }

    fun onNudge() {
        scope.launch { nudge() }
    }

    fun onRetryRefund() {
        scope.launch { retryRefund() }
    }

    fun dismissExtendRefused() = _state.update { it.copy(extendRefused = null) }

    fun dismissNudgeLimit() = _state.update { it.copy(nudgeLimit = null) }

    /** Cancel and get refund: only while the rules (server clock) and the attested timer check allow it. */
    suspend fun cancelAndRefund(): LiveActionResult = tap {
        val v = view ?: return@tap LiveActionResult.Refused("not-loaded")
        val now = serverNowMs() ?: return@tap LiveActionResult.Refused("no-clock")
        if (!SellerRefundRules.canRequestRefund(v, now)) return@tap LiveActionResult.Refused("not-allowed")
        SellerRefundRules.refundTimerCheck(v, attestedPayWindowMin(), deviceNowMs())?.let { return@tap LiveActionResult.Refused(it) }
        go(RefundBusy.REFUND) { SellerRefundRuns.refundRun(code, deps) }
    }

    /** A refund tap under the room's lock ([exclusive]); a `busy` refusal is shown ([SellerRefundState.busyRefused]). */
    private suspend fun tap(block: suspend () -> LiveActionResult): LiveActionResult {
        val r = exclusive(block)
        _state.update { it.copy(busyRefused = r == LiveActionResult.Refused("busy")) }
        return r
    }

    /** Give 30 more min: only while the rules (server clock) allow it. */
    suspend fun extend(): LiveActionResult = tap {
        val v = view ?: return@tap LiveActionResult.Refused("not-loaded")
        val now = serverNowMs() ?: return@tap LiveActionResult.Refused("no-clock")
        if (!SellerRefundRules.canExtend(v, now)) return@tap LiveActionResult.Refused("not-allowed")
        go(RefundBusy.EXTEND) {
            val r = extendRun
            if (r == null || r.done()) SellerRefundFlow.extendSteps(deps).also { extendRun = it } else r
        }
    }

    private suspend fun go(which: RefundBusy, runOf: () -> RefundSteps): LiveActionResult {
        val run = synchronized(busyLock) {
            if (_state.value.busy != null) return LiveActionResult.Refused("busy")
            _state.update { it.copy(busy = which, error = false) }
            runOf()
        }
        var result: LiveActionResult = LiveActionResult.Done
        try {
            run()
        } catch (e: CancellationException) {
            _state.update { it.copy(busy = null) }
            throw e
        } catch (e: Exception) {
            val api = e as? X2fApiException
            val cantDo = api?.error?.code?.takeIf { which == RefundBusy.EXTEND && isCantDoCode(it) }
            val text = cantDo?.let(SellerRefundCopy::extendCantDoText)
            if (cantDo != null && text != null) {
                _state.update { it.copy(extendRefused = RefundCantDo(SellerRefundCopy.EXTEND_TITLE, cantDo, text)) }
            } else {
                _state.update { it.copy(error = true) }
            }
            result = if (api != null) LiveActionResult.Failed(api.error.code) else LiveActionResult.Failed((e as? EscrowRunRefused)?.reason ?: "failed")
        }
        _state.update { it.copy(busy = null) }
        try {
            refresh()
        } catch (e: CancellationException) {
            throw e
        } catch (_: Exception) {
        }
        return result
    }

    /** Nudge the buyer by public name with the trade as the shared context; it unlocks nothing, so no re-read. */
    suspend fun nudge(): LiveActionResult {
        val v = view ?: return LiveActionResult.Refused("not-loaded")
        if (v.role != "seller") return LiveActionResult.Refused("not-seller")
        return try {
            api.nudge(v.counterparty.tradeTag, v.code)
            _state.update { it.copy(nudgeLine = SellerRefundCopy.NUDGE_SENT) }
            LiveActionResult.Done
        } catch (e: CancellationException) {
            throw e
        } catch (e: X2fApiException) {
            if (e.error.code == SellerRefundCopy.NUDGE_TOO_SOON_CODE) {
                _state.update {
                    it.copy(nudgeLine = null, nudgeLimit = RefundCantDo(SellerRefundCopy.NUDGE_TITLE, SellerRefundCopy.NUDGE_TOO_SOON_CODE, SellerRefundCopy.NUDGE_TOO_SOON))
                }
            } else {
                _state.update { it.copy(nudgeLine = SellerRefundCopy.TRY_AGAIN) }
            }
            LiveActionResult.Failed(e.error.code)
        } catch (_: Exception) {
            _state.update { it.copy(nudgeLine = SellerRefundCopy.TRY_AGAIN) }
            LiveActionResult.Failed("network")
        }
    }

    /** Retry on the refund-in-progress view (web Refunding's Retry). */
    suspend fun retryRefund(): LiveActionResult = tap {
        val v = view ?: return@tap LiveActionResult.Refused("not-loaded")
        val now = serverNowMs() ?: return@tap LiveActionResult.Refused("no-clock")
        if (SellerRefundRules.slotOf(v, now) != SellerRefundSlot.REFUNDING) return@tap LiveActionResult.Refused("not-refunding")
        resume()
    }

    /** Web Refunding `resume(runFor())`. */
    private suspend fun resume(): LiveActionResult {
        _state.update { it.copy(pending = RefundPending.RUNNING) }
        return try {
            SellerRefundRuns.runFor(code, deps).invoke()
            _state.update { it.copy(pending = RefundPending.NONE) }
            LiveActionResult.Done
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            _state.update { it.copy(pending = RefundPending.FAILED) }
            LiveActionResult.Failed((e as? EscrowRunRefused)?.reason ?: (e as? X2fApiException)?.error?.code ?: "failed")
        }
    }

    /** Web useConfirmations: every 15 s until complete; a 4xx (not 409) stops; repeated "no count" answers back off. */
    private suspend fun pollConfirmations() {
        var noCount = 0
        while (true) {
            var next: TradeConfirmationsDto? = null
            try {
                next = api.confirmations(code)
            } catch (e: CancellationException) {
                throw e
            } catch (e: X2fApiException) {
                if (e.status in 400..499 && e.status != 409) return
            } catch (_: Exception) {
            }
            if (next != null) _state.update { it.copy(confirmations = next) }
            val c = next?.confirmations
            if (next != null && c != null && c >= next.target) return
            noCount = if (next != null && c == null) noCount + 1 else 0
            val over = noCount - NO_COUNT_BEFORE_BACKOFF
            val wait = if (over > 0) minOf(confirmationsPollMs shl minOf(over, 20), confirmationsMaxPollMs) else confirmationsPollMs
            delay(wait)
        }
    }

    companion object {
        const val CONFIRMATIONS_POLL_MS = 15_000L
        const val CONFIRMATIONS_MAX_POLL_MS = 240_000L
        const val NO_COUNT_BEFORE_BACKOFF = 3
    }
}
