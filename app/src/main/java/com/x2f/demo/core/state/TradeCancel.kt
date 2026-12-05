package com.x2f.demo.core.state

import com.x2f.demo.core.network.TradeConfirmationsDto
import com.x2f.demo.core.network.TradeEventRequest
import com.x2f.demo.core.network.TradeViewDto
import com.x2f.demo.core.network.X2fApiEndpoints
import com.x2f.demo.core.network.X2fApiException
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import java.math.BigInteger
import java.time.Instant

/*
 * The buyer's cancel and the mutual cancel (gaps 3 and 4), ported from the web:
 *  - apps/web/src/screens/trade/payModel.ts `buyerCancelMode`, `sellerCancelMode`, `showProposal`;
 *  - CancelFinalSheet.tsx ("Cancelling is likely final": `nothingHeld`, `heldXmr`);
 *  - CancelSheet.tsx (CancelProposalCard: Accept / Decline; SellerCancelControls: Withdraw);
 *  - BuyerPay.tsx (`onCancel`: a fresh read first, then `buyer-cancel` and the escrow's `buyerCancel()`; Accept as the
 *    one escrow-first step, `escrow.proposeCancelSign()` then `accept-cancel`; BuyerCancelling's Try again, which calls
 *    only the escrow; `escrowStepText`, `apiRefusalText`);
 *  - TradeFund.tsx BuyerWaitFund `onCancel` (setup and funding: `buyer-cancel`, and the escrow step only when the
 *    trade went to settling) and `fundTimeOver`;
 *  - SellerCancelConfirm.tsx (`confirmCancelReady`, `confirm-cancel`, the 48-hour close) with release/seams.ts
 *    `useConfirmations`' polling;
 *  - Refunded.tsx `refundStory`'s "Cancelling" variant (the buyer's cancel before the seller confirms it).
 *
 * The escrow's side is LiveEscrowRuntime's ([EscrowRunAction.BuyerCancel], [EscrowRunAction.ProposeCancelSign]). This
 * file decides nothing about money: what may be built and signed stays with the run and its policy.
 */

/** Web payModel.ts and the cancel sheets' rules, pure. */
object TradeCancelRules {
    /** @x2f/trade CANCEL_STATES: where a mutual cancel can be proposed or accepted (never `paid`). */
    val CANCEL_STATES = setOf("funding", "securing", "secured")

    /** Web SELLER_CONFIRM_CANCEL_TIMEOUT_H: an unconfirmed buyer's cancel closes by itself this long after it became confirmable. */
    const val SELLER_CONFIRM_CANCEL_TIMEOUT_H = 48L

    /** Web release/seams.ts CONFIRMATIONS_POLL_MS. */
    const val CONFIRMATIONS_POLL_MS = 15_000L

    /** Web NO_COUNT_BEFORE_BACKOFF. */
    const val NO_COUNT_BEFORE_BACKOFF = 3

    /** Web CONFIRMATIONS_MAX_POLL_MS. */
    const val CONFIRMATIONS_MAX_POLL_MS = 240_000L

    /** The target SellerCancelConfirm assumes before the API named one. */
    const val DEFAULT_TARGET = 10

    private val POSITIVE = Regex("^[1-9][0-9]*$")

    /** Web `buyerCancelMode`: one tap in securing or secured before "I've paid"; none otherwise. */
    fun buyerCancelOneTap(state: String, paidAt: String?): Boolean = (state == "securing" || state == "secured") && paidAt == null

    /** Web TradeFund.tsx `fundTimeOver`: the time to fund is over and the server has not cancelled the trade yet. */
    fun fundTimeOver(t: TradeViewDto, nowMs: Long): Boolean {
        if (t.state != "funding" || t.fundBy == null || t.pausedAt != null) return false
        val by = parseMs(t.fundBy) ?: return false
        return nowMs >= by
    }

    /** The buyer's waiting room before funding (BuyerWaitFund: setup and funding). */
    fun buyerWaitsForFunding(t: TradeViewDto): Boolean = t.role == "buyer" && (t.state == "setup" || t.state == "funding")

    /** Where the buyer's "Cancel trade" shows: BuyerWaitFund (until the time to fund is over) or BuyerPay's one tap. */
    fun buyerMayCancel(t: TradeViewDto, nowMs: Long): Boolean = t.role == "buyer" &&
        (if (buyerWaitsForFunding(t)) !fundTimeOver(t, nowMs) else buyerCancelOneTap(t.state, t.paidAt))

    /** Web `sellerCancelMode`: `propose`, `proposed` (the seller's own proposal stands) or `none`. */
    fun sellerCancelMode(state: String, cancelProposedBy: String?): String = when {
        state !in CANCEL_STATES -> "none"
        cancelProposedBy == null -> "propose"
        cancelProposedBy == "seller" -> "proposed"
        else -> "none"
    }

    /** SellerWaiting's Withdraw (the seller in `secured`), for the seller's own standing proposal. */
    fun sellerMayWithdraw(t: TradeViewDto): Boolean =
        t.role == "seller" && t.state == "secured" && sellerCancelMode(t.state, t.cancelProposedBy) == "proposed"

    /** Web `showProposal`: the buyer's accept/decline card for the seller's standing proposal. */
    fun showProposal(t: TradeViewDto): Boolean = t.role == "buyer" && t.cancelProposedBy == "seller" && t.state in CANCEL_STATES

    /** BuyerPay's Accept waits for the escrow to be ready (or signing this very cancel, an earlier Accept saved but not posted). */
    fun acceptReady(run: EscrowRunView?): Boolean = run != null &&
        (run.phase == EscrowRunPhase.READY || (run.phase == EscrowRunPhase.SIGNING && run.intentKind == "mutual-cancel"))

    /** CancelFinalSheet `nothingHeld`: still set up or funded and no coins seen. */
    fun nothingHeld(t: TradeViewDto): Boolean = (t.state == "setup" || t.state == "funding") && !POSITIVE.matches(t.receivedAtomic)

    /** CancelFinalSheet `heldXmr`: what the escrow holds (all of it returned), the trade amount if unreadable, else 0. */
    fun heldXmr(t: TradeViewDto): String {
        for (s in listOf(t.receivedAtomic, t.amountAtomic)) if (POSITIVE.matches(s)) return formatXmr(BigInteger(s))
        return formatXmr(BigInteger.ZERO)
    }

    /** The buyer while the cancel's refund is built (BuyerPay.tsx BuyerCancelling's slot). */
    fun buyerCancelling(t: TradeViewDto): Boolean =
        t.role == "buyer" && t.state == "settling" && (t.settling == "buyer-cancel" || t.settling == "mutual-cancel")

    /** SellerCancelConfirm's slot: the seller after a buyer's cancel before "I've paid", settling or refunded. */
    fun sellerConfirms(t: TradeViewDto): Boolean =
        t.role == "seller" && (t.state == "settling" || t.state == "refunded") && t.settling == "buyer-cancel" && t.paidAt == null

    /** Web `confirmCancelReady`: the return is complete and the seller may confirm it. */
    fun confirmCancelReady(state: String, confirmations: Int?, target: Int): Boolean =
        state == "refunded" && confirmations != null && confirmations >= target

    /** SellerCancelConfirm `ready`: the device's own count, or the server's word ([TradeViewDto.cancelConfirmableAt]). */
    fun sellerConfirmReady(t: TradeViewDto, got: TradeConfirmationsDto?): Boolean =
        confirmCancelReady(t.state, got?.confirmations, got?.target ?: DEFAULT_TARGET) || (t.state == "refunded" && t.cancelConfirmableAt != null)

    /** When an unconfirmed cancel closes by itself, or null before it became confirmable (or unreadable). */
    fun closesAtMs(t: TradeViewDto): Long? = t.cancelConfirmableAt?.let(::parseMs)?.let { it + SELLER_CONFIRM_CANCEL_TIMEOUT_H * 3_600_000L }

    /** Refunded.tsx `refundStory` "Cancelling": the buyer's cancel is official only once the seller confirms the XMR is back. */
    fun buyerRefundCancelling(t: TradeViewDto): Boolean = t.role == "buyer" && t.state == "refunded" &&
        t.settling == "buyer-cancel" && t.dispute == null && t.cancelConfirmedAt == null && t.paidAt == null

    /** useConfirmations `ready`: the API answers once the trade is released or refunded with a tx. */
    fun confirmationsAskable(t: TradeViewDto): Boolean = (t.state == "released" || t.state == "refunded") && t.txHash != null

    /** useConfirmations' wait after [noCount] answers in a row with no count. */
    fun confirmationsWaitMs(noCount: Int): Long {
        val over = noCount - NO_COUNT_BEFORE_BACKOFF
        if (over <= 0) return CONFIRMATIONS_POLL_MS
        val factor = if (over >= 20) Long.MAX_VALUE else 1L shl over
        return if (factor > CONFIRMATIONS_MAX_POLL_MS / CONFIRMATIONS_POLL_MS) CONFIRMATIONS_MAX_POLL_MS else minOf(CONFIRMATIONS_POLL_MS * factor, CONFIRMATIONS_MAX_POLL_MS)
    }

    /** Web BuyerPay REFUSALS + `apiRefusalText`: a refused post as one plain sentence (never the raw code). */
    fun apiRefusalText(apiCode: String?): String = when (apiCode) {
        null -> "That didn't go through. Check your connection and try again."
        "too-late" -> "It's too late for that now."
        "wrong-state" -> WRONG_STATE_TEXT
        "trading-paused" -> "Trading is paused for maintenance. Try again soon."
        "not-releasable" -> "The escrow is not unlocked yet. Try again in a few minutes."
        else -> "That didn't go through. Try again."
    }

    const val WRONG_STATE_TEXT = "The trade has moved on. It can't do that now."

    /**
     * Web `escrowStepText`: the run's refusal ([EscrowRunRefused.reason]) as one plain sentence. `escrow-not-running`
     * is the web's "escrow not running" (still starting); `not-loaded` and `wrong-state` are its "the trade does not
     * allow" (this device's own check of the view). [what] is `cancel` or `refund`.
     */
    fun escrowStepText(reason: String?, what: String): String = when (reason) {
        "escrow-not-running" -> "Your device is still starting the escrow. Wait a moment, then try again."
        "not-loaded", "wrong-state" -> WRONG_STATE_TEXT
        else -> if (what == "cancel") "Your device couldn't sign the cancel, so nothing was sent. Try again." else "Couldn't start the refund. Try again."
    }

    const val CHECK_FAILED_TEXT = "Couldn't check the trade. Check your connection and try again."
    const val FUND_CANCEL_FAILED_TEXT = "Couldn't cancel the trade. Try again."
    const val REFUND_START_FAILED_TEXT = "Couldn't start the refund. Try again."
    const val CONFIRM_TOO_EARLY_TEXT = "The returned XMR doesn't have all its confirmations yet. Try again in a few minutes."
    const val CONFIRM_FAILED_TEXT = "Couldn't confirm the cancel. Try again."

    internal fun parseMs(iso: String): Long? = try {
        Instant.parse(iso).toEpochMilli()
    } catch (_: Exception) {
        null
    }
}

/** The three routes the cancel steps use (a seam: the owner's room passes the endpoints, the member's room its own). */
interface TradeCancelApi {
    /** `GET /v1/trades/:code`. Throws X2fApiException. */
    suspend fun trade(code: String): TradeViewDto

    /** `POST /v1/trades/:code/events`. Throws X2fApiException. */
    suspend fun postEvent(code: String, event: TradeEventRequest): TradeViewDto

    /** `GET /v1/trades/:code/confirmations`. Throws X2fApiException. */
    suspend fun confirmations(code: String): TradeConfirmationsDto
}

fun X2fApiEndpoints.asTradeCancelApi(): TradeCancelApi {
    val api = this
    return object : TradeCancelApi {
        override suspend fun trade(code: String): TradeViewDto = api.trades.get(code)
        override suspend fun postEvent(code: String, event: TradeEventRequest): TradeViewDto = api.trades.postEvent(code, event)
        override suspend fun confirmations(code: String): TradeConfirmationsDto = api.trades.confirmations(code)
    }
}

/**
 * The cancel's part of the room's state. [error] is the last cancel step's sentence (web: the screen's own error line),
 * [declined] the buyer dismissed the seller's proposal on this screen (web CancelProposalCard's local state),
 * [confirmations] the return's count from X2F's node (SellerCancelConfirm), [serverOffsetMs] the server clock minus
 * this device's at the last trade read (the web's serverClock).
 */
data class LiveTradeCancelState(
    val error: String? = null,
    val declined: Boolean = false,
    val confirmations: TradeConfirmationsDto? = null,
    val serverOffsetMs: Long = 0,
)

/**
 * The cancel steps over the API and the run, one at a time (the room's action lock is the caller's). [host] is the
 * room: its trade, its run, its reload and state.
 */
internal class LiveTradeCancelFlow(
    private val code: String,
    private val api: TradeCancelApi,
    private val host: Host,
    private val scope: CoroutineScope,
    private val clockMs: () -> Long,
    /** The confirmations poll's wait (tests pass a gate). */
    private val sleep: suspend (Long) -> Unit = { delay(it) },
) {
    constructor(
        code: String,
        api: X2fApiEndpoints,
        host: Host,
        scope: CoroutineScope,
        clockMs: () -> Long,
        sleep: suspend (Long) -> Unit = { delay(it) },
    ) : this(code, api.asTradeCancelApi(), host, scope, clockMs, sleep)

    interface Host {
        fun trade(): TradeViewDto?
        fun run(): EscrowRunHandle?
        fun runView(): EscrowRunView?
        suspend fun applyTrade(trade: TradeViewDto)
        suspend fun reload()
        fun update(f: (LiveTradeCancelState) -> LiveTradeCancelState)
        fun cancelState(): LiveTradeCancelState

        /** A refused or failed request: the room notes a signed-out or blocked session. */
        fun apiFailed(e: X2fApiException)
    }

    /** Guards [pollKey] and [pollJob]: one poll per key, even when trades are applied from two coroutines at once. */
    private val pollLock = Any()
    private var pollKey: String? = null
    private var pollJob: Job? = null

    /** Tests only: runs (blocking) in [onTrade] between the key check and the new key, while [pollLock] is held. */
    @Volatile internal var pollStartGate: (() -> Unit)? = null

    /** Tests only: runs (blocking, so not cancellable) once a poll has an answer, before it is checked against the key. */
    @Volatile internal var pollAnswerGate: (() -> Unit)? = null

    private fun error(text: String?) = host.update { it.copy(error = text) }

    /** The server's clock now (web serverClock). */
    fun serverNowMs(): Long = clockMs() + host.cancelState().serverOffsetMs

    /** Called with every trade the room applies: the server clock, and SellerCancelConfirm's confirmations poll. */
    fun onTrade(t: TradeViewDto) {
        TradeCancelRules.parseMs(t.serverNow)?.let { s -> host.update { it.copy(serverOffsetMs = s - clockMs()) } }
        val key = if (TradeCancelRules.sellerConfirms(t) && TradeCancelRules.confirmationsAskable(t)) "${t.code}|${t.txHash}" else null
        synchronized(pollLock) {
            if (key == pollKey) return
            pollStartGate?.invoke()
            pollKey = key
            pollJob?.cancel()
            // Another refund (or none): an earlier tx's count must never make Confirm cancel look ready.
            host.update { it.copy(confirmations = null) }
            pollJob = key?.let { k -> scope.launch { pollConfirmations(k) } }
        }
    }

    fun stop() {
        synchronized(pollLock) {
            pollKey = null
            pollJob?.cancel()
            pollJob = null
        }
    }

    /** Web useConfirmations: until the count reaches its target; a 4xx other than 409 stops; backs off with no count. */
    private suspend fun pollConfirmations(key: String) {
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
                // Not reachable: asked again.
            }
            if (next != null) pollAnswerGate?.invoke()
            // Only while this poll's key is still the current one (a cancelled poll's late answer is dropped).
            if (next != null) synchronized(pollLock) { if (pollKey == key) host.update { it.copy(confirmations = next) } else return }
            if (next?.confirmations != null && next.confirmations >= next.target) return
            noCount = if (next != null && next.confirmations == null) noCount + 1 else 0
            sleep(TradeCancelRules.confirmationsWaitMs(noCount))
        }
    }

    private suspend fun post(type: String): TradeViewDto = api.postEvent(code, TradeEventRequest(type = type))

    /** The escrow step; null when it went through, else the run's refusal reason. */
    private suspend fun escrowStep(action: EscrowRunAction): String? {
        val h = host.run() ?: return "escrow-not-running"
        return try {
            h.act(action)
            null
        } catch (e: EscrowRunRefused) {
            e.reason
        }
    }

    /**
     * The buyer's "Cancel trade" after "Cancelling is likely final". Before funding (BuyerWaitFund): `buyer-cancel`,
     * then the escrow's cancel only when the trade went to settling (coins held). From securing on (BuyerPay): a fresh
     * read first ("I've paid" may have landed meanwhile: then no cancel, only a refresh), `buyer-cancel`, then the
     * escrow's cancel. A refused post stops there.
     */
    suspend fun buyerCancel(): LiveActionResult {
        val shown = host.trade() ?: return LiveActionResult.Refused("not-loaded")
        if (shown.role != "buyer") return LiveActionResult.Refused("not-buyer")
        error(null)
        if (TradeCancelRules.buyerWaitsForFunding(shown)) {
            val next = try {
                post("buyer-cancel")
            } catch (e: X2fApiException) {
                host.apiFailed(e)
                error(TradeCancelRules.FUND_CANCEL_FAILED_TEXT)
                return LiveActionResult.Failed(e.error.code)
            } catch (e: CancellationException) {
                throw e
            } catch (_: Exception) {
                error(TradeCancelRules.FUND_CANCEL_FAILED_TEXT)
                return LiveActionResult.Failed("network")
            }
            host.applyTrade(next)
            if (next.state == "settling") escrowStep(EscrowRunAction.BuyerCancel)?.let { error(TradeCancelRules.REFUND_START_FAILED_TEXT) }
            host.reload()
            return LiveActionResult.Done
        }
        val fresh = try {
            api.trade(code)
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            (e as? X2fApiException)?.let(host::apiFailed)
            error(TradeCancelRules.CHECK_FAILED_TEXT)
            return LiveActionResult.Failed((e as? X2fApiException)?.error?.code ?: "network")
        }
        host.applyTrade(fresh)
        if (!TradeCancelRules.buyerCancelOneTap(fresh.state, fresh.paidAt)) {
            host.reload()
            return LiveActionResult.Refused("wrong-state")
        }
        val next = try {
            post("buyer-cancel")
        } catch (e: X2fApiException) {
            host.apiFailed(e)
            error(TradeCancelRules.apiRefusalText(e.error.code))
            return LiveActionResult.Failed(e.error.code)
        } catch (e: CancellationException) {
            throw e
        } catch (_: Exception) {
            error(TradeCancelRules.apiRefusalText(null))
            return LiveActionResult.Failed("network")
        }
        host.applyTrade(next)
        escrowStep(EscrowRunAction.BuyerCancel)?.let { error(TradeCancelRules.REFUND_START_FAILED_TEXT) }
        host.reload()
        return LiveActionResult.Done
    }

    /**
     * Accept on the seller's proposal (gap 3, the one exception to the order): the run saves the tap first
     * (`propose-cancel-sign`), and only then is `accept-cancel` posted. A run that cannot take it posts nothing.
     */
    suspend fun acceptCancel(): LiveActionResult {
        val t = host.trade() ?: return LiveActionResult.Refused("not-loaded")
        if (!TradeCancelRules.showProposal(t) || host.cancelState().declined) return LiveActionResult.Refused("no-proposal")
        if (!TradeCancelRules.acceptReady(host.runView())) {
            error(TradeCancelRules.escrowStepText("escrow-not-running", "cancel"))
            return LiveActionResult.Refused("escrow-not-ready")
        }
        error(null)
        escrowStep(EscrowRunAction.ProposeCancelSign)?.let { reason ->
            error(TradeCancelRules.escrowStepText(reason, "cancel"))
            return LiveActionResult.Refused(reason)
        }
        val next = try {
            post("accept-cancel")
        } catch (e: X2fApiException) {
            host.apiFailed(e)
            error(TradeCancelRules.apiRefusalText(e.error.code))
            return LiveActionResult.Failed(e.error.code)
        } catch (e: CancellationException) {
            throw e
        } catch (_: Exception) {
            error(TradeCancelRules.apiRefusalText(null))
            return LiveActionResult.Failed("network")
        }
        host.applyTrade(next)
        host.reload()
        return LiveActionResult.Done
    }

    /** CancelProposalCard's Decline: only hides the card on this screen (nothing is posted, as on the web). */
    fun decline() = host.update { it.copy(declined = true) }

    /**
     * BuyerCancelling's Try again: the escrow only (the API already moved the trade on), never a second post; offered
     * only while nothing is being signed and the tap this refund needs is not saved here.
     */
    suspend fun retryCancel(): LiveActionResult {
        val t = host.trade() ?: return LiveActionResult.Refused("not-loaded")
        if (!TradeCancelRules.buyerCancelling(t) || !canRetry(t, host.runView())) return LiveActionResult.Refused("nothing-to-retry")
        error(null)
        val action = if (t.settling == "mutual-cancel") EscrowRunAction.ProposeCancelSign else EscrowRunAction.BuyerCancel
        escrowStep(action)?.let { reason ->
            error(TradeCancelRules.escrowStepText(reason, "refund"))
            return LiveActionResult.Refused(reason)
        }
        return LiveActionResult.Done
    }

    /** The seller's Withdraw of its own standing proposal (`withdraw-cancel`). */
    suspend fun withdrawCancel(): LiveActionResult {
        val t = host.trade() ?: return LiveActionResult.Refused("not-loaded")
        if (!TradeCancelRules.sellerMayWithdraw(t)) return LiveActionResult.Refused("no-proposal")
        error(null)
        val next = try {
            post("withdraw-cancel")
        } catch (e: X2fApiException) {
            host.apiFailed(e)
            error(TradeCancelRules.apiRefusalText(e.error.code))
            return LiveActionResult.Failed(e.error.code)
        } catch (e: CancellationException) {
            throw e
        } catch (_: Exception) {
            error(TradeCancelRules.apiRefusalText(null))
            return LiveActionResult.Failed("network")
        }
        host.applyTrade(next)
        host.reload()
        return LiveActionResult.Done
    }

    /** SellerCancelConfirm's Confirm cancel: only once ready (`too-early` from the API says so in words). */
    suspend fun confirmCancel(): LiveActionResult {
        val t = host.trade() ?: return LiveActionResult.Refused("not-loaded")
        if (!TradeCancelRules.sellerConfirms(t) || t.cancelConfirmedAt != null) return LiveActionResult.Refused("wrong-state")
        if (!TradeCancelRules.sellerConfirmReady(t, host.cancelState().confirmations)) return LiveActionResult.Refused("not-ready")
        error(null)
        val next = try {
            post("confirm-cancel")
        } catch (e: X2fApiException) {
            host.apiFailed(e)
            error(if (e.error.code == "too-early") TradeCancelRules.CONFIRM_TOO_EARLY_TEXT else TradeCancelRules.CONFIRM_FAILED_TEXT)
            return LiveActionResult.Failed(e.error.code)
        } catch (e: CancellationException) {
            throw e
        } catch (_: Exception) {
            error(TradeCancelRules.CONFIRM_FAILED_TEXT)
            return LiveActionResult.Failed("network")
        }
        host.applyTrade(next)
        host.reload()
        return LiveActionResult.Done
    }

    companion object {
        /** BuyerCancelling: done once this device's settle is done (or the trade settled without it). */
        fun cancelDone(run: EscrowRunView?): Boolean = run?.phase == EscrowRunPhase.DONE || run?.phase == EscrowRunPhase.SETTLED_WITHOUT_DEVICE

        /**
         * BuyerCancelling `canRetry`, without the web's stopped-escrow branch (Android reopens a stopped run with the
         * room): only while ready and the tap this refund needs is not saved here (a saved one only waits).
         */
        fun canRetry(t: TradeViewDto, run: EscrowRunView?): Boolean {
            if (run == null || cancelDone(run) || run.error != null || run.phase == EscrowRunPhase.ERROR) return false
            val saved = run.intentKind != null && run.intentKind == t.settling
            return run.phase == EscrowRunPhase.READY && !saved
        }
    }
}
