package com.x2f.demo.core.state

import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import com.x2f.demo.core.network.DisputeViewDto
import com.x2f.demo.core.network.OpenDisputeRequest
import com.x2f.demo.core.network.TradeViewDto
import com.x2f.demo.core.network.X2fApiEndpoints
import com.x2f.demo.core.network.X2fApiException
import com.x2f.demo.core.network.X2fLiveEvent
import com.x2f.demo.core.network.X2fStreamSignal
import com.x2f.demo.core.security.normalizeTradeCode
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.filterNotNull
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.serialization.json.JsonElement
import java.util.concurrent.atomic.AtomicLong

/*
 * A team member's trade room (slice 1): a port of web TradeRoom.tsx `useTradeView` + `MemberRoom` without the
 * steps. A member device holds no escrow keys (yet), so this room never opens the escrow runtime, never builds a
 * LiveTradeViewModel and never signs: it reads the trade, follows it, and shows the status card with the member's
 * settle line and the waiting notice. It also reads the member's boxes (`GET /v1/team/me`) and works out the step
 * they would allow ([MemberTradeRoomState.step]) for the step room of a later slice; nothing acts on it here.
 */

/** web TradeRoom.tsx `useTradeView` `Load`. */
sealed interface MemberTradeLoad {
    data object Loading : MemberTradeLoad
    /** A 404: the trade is gone (or was never this account's). */
    data object Missing : MemberTradeLoad
    /** The first read failed (a failed re-read keeps the last good view). */
    data object Failed : MemberTradeLoad
    data class Ready(val view: TradeViewDto) : MemberTradeLoad
}

/** What the member room shows (web TradeRoom's bare states, then MemberRoom). */
sealed interface MemberRoomScreen {
    data object Loading : MemberRoomScreen
    data object Missing : MemberRoomScreen
    data object Failed : MemberRoomScreen
    /** The API answered with another trade's view: fail closed, nothing of it is shown. */
    data object Mismatch : MemberRoomScreen
    data class Ready(val view: TradeViewDto) : MemberRoomScreen
}

/** web TradeRoom: the bare state for [load], or the view once it is [ownCode]'s (compared normalised). */
fun memberRoomScreenOf(load: MemberTradeLoad, ownCode: String): MemberRoomScreen = when (load) {
    MemberTradeLoad.Loading -> MemberRoomScreen.Loading
    MemberTradeLoad.Missing -> MemberRoomScreen.Missing
    MemberTradeLoad.Failed -> MemberRoomScreen.Failed
    is MemberTradeLoad.Ready -> {
        val own = normalizeTradeCode(ownCode)
        if (own == null || normalizeTradeCode(load.view.code) != own) MemberRoomScreen.Mismatch else MemberRoomScreen.Ready(load.view)
    }
}

data class MemberTradeRoomState(
    val load: MemberTradeLoad = MemberTradeLoad.Loading,
    /** web `useMemberBoxes`: null while `GET /v1/team/me` loads, empty when it failed (no act is shown). */
    val boxes: List<String>? = null,
    /** The seller's Withdraw and Confirm cancel (TradeCancel.kt): the error line, the return's confirmations, the server clock. */
    val cancel: LiveTradeCancelState = LiveTradeCancelState(),
    /** The step being sent (one at a time), or null. */
    val busy: LiveTradeAction? = null,
    /** web MemberKeys.tsx `useDeviceHolds`: whether this device's escrow store holds the trade's record. */
    val held: MemberHeld = MemberHeld.CHECKING,
) {
    /** web MemberRoom `acts`. */
    val acts: MemberActs get() = actsOf(boxes.orEmpty())

    /**
     * web MemberRoom `step`: null while the boxes load or the view is not this trade's; otherwise [memberStep].
     * Non-null: the room is the member's step room (MemberStepRoom), ahead of any `forMembers` screen.
     */
    fun step(ownCode: String): MemberStep? {
        if (boxes == null) return null
        val view = (memberRoomScreenOf(load, ownCode) as? MemberRoomScreen.Ready)?.view ?: return null
        return memberStep(view.role, view.state, view.settling, acts)
    }
}

/**
 * What the member room calls (a seam: tests pass a fake): the trade and its events and confirmations
 * ([TradeCancelApi]), `GET /v1/team/me`, and `POST /v1/trades/:code/dispute` ([DisputeOpenCall]).
 */
interface MemberTradeRoomApi : TradeCancelApi, DisputeOpenCall {
    /** `GET /v1/team/me`. Throws X2fApiException. */
    suspend fun teamMe(): JsonElement
}

fun X2fApiEndpoints.asMemberTradeRoomApi(): MemberTradeRoomApi {
    val api = this
    val cancel = asTradeCancelApi()
    val dispute = asDisputeOpenCall()
    return object : MemberTradeRoomApi, TradeCancelApi by cancel {
        override suspend fun teamMe(): JsonElement = api.account.teamMe()
        override suspend fun open(code: String, body: OpenDisputeRequest): DisputeViewDto = dispute.open(code, body)
    }
}

/** The member screens a slot gives (web `forMembers`): the rest of the trade gets the plain status card. */
enum class MemberSlot {
    /** web BuyerPay.tsx `SellerWaitingMember`: the seller in `secured` while the buyer pays, with Withdraw. */
    SELLER_WAITING,

    /** web SellerCancelConfirm.tsx: the seller after a buyer's cancel before "I've paid" (never touches the escrow). */
    SELLER_CANCEL_CONFIRM,
}

/**
 * web refundRules.ts `sellerRefundOpen` (the machine's `request-refund` dry run): the seller in `secured`, not paused,
 * with no "I've paid", strictly past `payBy` by the server clock [nowMs]. An unreadable `payBy` allows nothing.
 */
fun sellerRefundOpen(v: TradeViewDto, nowMs: Long): Boolean {
    if (v.role != "seller" || v.state != "secured" || v.pausedAt != null || v.paidAt != null) return false
    val by = v.payBy?.let(DisputeOpenRules::ms) ?: return false
    return nowMs > by
}

/**
 * web TradeRoom.tsx `memberScreenFor` over the slots that have a `forMembers` (and the guarded ones that win over
 * them): seller × `secured` is Task 25's SellerRefund once [sellerRefundOpen] (no member screen), else Task 23's
 * SellerWaitingMember; seller × `settling`/`refunded` after a buyer's cancel before "I've paid" is Task 39's
 * SellerCancelConfirm. Anything else: null (the plain status card).
 */
fun memberSlotOf(v: TradeViewDto, nowMs: Long): MemberSlot? = when {
    v.role == "seller" && v.state == "secured" -> if (sellerRefundOpen(v, nowMs)) null else MemberSlot.SELLER_WAITING
    TradeCancelRules.sellerConfirms(v) -> MemberSlot.SELLER_CANCEL_CONFIRM
    else -> null
}

/**
 * The member room's state holder. [scope]: where the reads run; null uses [viewModelScope]. Reads the trade at
 * once, every [pollMs] (web POLL_MS), on every live `trade` event for this code (web `useTradeLive`) and after
 * every stream (re)connect ([X2fStreamSignal.Resync]: events are hints with no replay, as in LiveTradeViewModel).
 */
class MemberTradeRoomModel(
    val tradeCode: String,
    private val api: MemberTradeRoomApi,
    private val events: LiveTradeEventSource,
    scope: CoroutineScope? = null,
    private val pollMs: Long = POLL_MS,
    /** The device clock under the server's ([serverNowMs]). */
    private val clockMs: () -> Long = System::currentTimeMillis,
    /**
     * web memberKey.ts `deviceHolds`: whether this device's escrow store holds [tradeCode]'s record. A read of
     * the store only: no escrow runs here. Any failure is a no.
     */
    private val holds: suspend (String) -> Boolean = { false },
) : ViewModel() {
    private val scope: CoroutineScope = scope ?: viewModelScope
    private val _state = MutableStateFlow(MemberTradeRoomState())
    val state: StateFlow<MemberTradeRoomState> = _state.asStateFlow()

    /** web `useTradeView` `seq`: only the latest read may set the load. */
    private val seq = AtomicLong(0)
    private var handledResync: Long = events.resync.value?.connection ?: Long.MIN_VALUE

    /** One step at a time (web: each screen's own `busy`). */
    private val actionLock = Mutex()

    /** The seller's Withdraw and Confirm cancel, over the API only: a member room has no escrow run. */
    private val cancelFlow = LiveTradeCancelFlow(
        tradeCode,
        api,
        object : LiveTradeCancelFlow.Host {
            override fun trade(): TradeViewDto? = readyView()
            override fun run(): EscrowRunHandle? = null
            override fun runView(): EscrowRunView? = null
            override suspend fun applyTrade(trade: TradeViewDto) = apply(trade)
            override suspend fun reload() = pull()
            override fun update(f: (LiveTradeCancelState) -> LiveTradeCancelState) = _state.update { it.copy(cancel = f(it.cancel)) }
            override fun cancelState(): LiveTradeCancelState = _state.value.cancel
            override fun apiFailed(e: X2fApiException) = Unit
        },
        this.scope,
        clockMs,
    )

    init {
        this.scope.launch { pull() }
        recheckHeld()
        this.scope.launch {
            // web useMemberBoxes: read once on opening; a failure is no box (fail closed).
            val boxes = try {
                boxesOf(api.teamMe())
            } catch (e: CancellationException) {
                throw e
            } catch (_: Exception) {
                emptyList()
            }
            _state.update { it.copy(boxes = boxes) }
        }
        this.scope.launch {
            while (true) {
                delay(pollMs)
                pull()
            }
        }
        this.scope.launch {
            events.resync.filterNotNull().collect { r ->
                if (r.connection != handledResync) {
                    handledResync = r.connection
                    pull()
                }
            }
        }
        this.scope.launch {
            val want = liveNorm(tradeCode)
            events.signals.collect { signal ->
                val e = (signal as? X2fStreamSignal.Event)?.event as? X2fLiveEvent.Trade ?: return@collect
                if (liveNorm(e.code) == want) pull()
            }
        }
    }

    /** web `useDeviceHolds` `recheck`: read the store again (after the keys were loaded). */
    fun recheckHeld() {
        _state.update { it.copy(held = MemberHeld.CHECKING) }
        scope.launch {
            val held = try {
                holds(tradeCode)
            } catch (e: CancellationException) {
                throw e
            } catch (_: Exception) {
                false
            }
            _state.update { it.copy(held = if (held) MemberHeld.YES else MemberHeld.NO) }
        }
    }

    /** What to show now. */
    val screen: MemberRoomScreen get() = memberRoomScreenOf(_state.value.load, tradeCode)

    fun refresh() {
        scope.launch { pull() }
    }

    /** This trade's view, once read and checked to be this trade's (a mismatched view is never acted on). */
    private fun readyView(): TradeViewDto? = (screen as? MemberRoomScreen.Ready)?.view

    /** The server's clock now (web serverClock): the device clock plus the offset at the last read. */
    fun serverNowMs(): Long = cancelFlow.serverNowMs()

    /** The member screen for the view now, or null (the plain status card). */
    fun slot(): MemberSlot? = readyView()?.let { memberSlotOf(it, serverNowMs()) }

    /** An answer of the API's (a read or a step): the new load, and the cancel's clock and confirmations poll. */
    private fun apply(view: TradeViewDto) {
        _state.update { it.copy(load = MemberTradeLoad.Ready(view)) }
        if (memberRoomScreenOf(MemberTradeLoad.Ready(view), tradeCode) is MemberRoomScreen.Ready) cancelFlow.onTrade(view) else cancelFlow.stop()
    }

    private suspend fun step(action: LiveTradeAction, block: suspend () -> LiveActionResult): LiveActionResult {
        if (!actionLock.tryLock()) return LiveActionResult.Refused("busy")
        try {
            _state.update { it.copy(busy = action) }
            return block()
        } finally {
            _state.update { it.copy(busy = null) }
            actionLock.unlock()
        }
    }

    fun onWithdraw() {
        scope.launch { withdrawCancel() }
    }

    fun onConfirmCancel() {
        scope.launch { confirmCancel() }
    }

    fun onOpenDispute(reason: String, note: String, done: (LiveActionResult) -> Unit) {
        scope.launch { done(openDispute(reason, note)) }
    }

    /** SellerWaitingMember's Withdraw of the seller's standing proposal (`withdraw-cancel`); only on that screen. */
    suspend fun withdrawCancel(): LiveActionResult = step(LiveTradeAction.CANCEL) {
        if (slot() != MemberSlot.SELLER_WAITING) return@step LiveActionResult.Refused("wrong-state")
        cancelFlow.withdrawCancel()
    }

    /** SellerCancelConfirm's Confirm cancel (`confirm-cancel`); only on that screen and once ready. */
    suspend fun confirmCancel(): LiveActionResult = step(LiveTradeAction.CANCEL) {
        if (slot() != MemberSlot.SELLER_CANCEL_CONFIRM) return@step LiveActionResult.Refused("wrong-state")
        cancelFlow.confirmCancel()
    }

    /**
     * web MemberRoom's DisputeEntry, then DisputeScreen's open: only while the trade allows a dispute now by the server
     * clock, with one of this side's reasons and a note of at most [DisputeOpenRules.NOTE_MAX] characters. A member's
     * device holds no chat key, so it makes no grant: a `grant-required` stays refused (as [GRANT_UNAVAILABLE]). The API keeps opening a dispute
     * to the account owner (403 `owner-only`), which the form shows as its refusal. Then the trade is read again.
     */
    suspend fun openDispute(reason: String, note: String): LiveActionResult = step(LiveTradeAction.OPEN_DISPUTE) {
        val trade = readyView() ?: return@step LiveActionResult.Refused("not-loaded")
        if (DisputeOpenRules.entry(trade, serverNowMs()) != DisputeOpenRules.Entry.Open) return@step LiveActionResult.Refused("dispute-not-open")
        if (DisputeOpenRules.reasonsFor(trade.role).none { it.first == reason }) return@step LiveActionResult.Refused("bad-reason")
        if (note.length > DisputeOpenRules.NOTE_MAX) return@step LiveActionResult.Refused("note-too-long")
        try {
            openDispute(api, tradeCode, reason, note, chatOf = { "" }, grant = null, disputeAt = { isoMsOf(clockMs()) })
        } catch (e: CancellationException) {
            throw e
        } catch (e: X2fApiException) {
            if (e.status == 409) pull()
            return@step LiveActionResult.Failed(e.error.code)
        } catch (e: DisputeOpenRefused) {
            return@step LiveActionResult.Failed(e.code)
        } catch (_: Exception) {
            return@step LiveActionResult.Failed("network")
        }
        pull()
        LiveActionResult.Done
    }

    /** web `useTradeView` `pull`: one read. A 404 is an answer (gone); another failure keeps the last good view. */
    private suspend fun pull() {
        val mine = seq.incrementAndGet()
        try {
            val view = api.trade(tradeCode)
            if (mine == seq.get()) apply(view)
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            if (mine != seq.get()) return
            val gone = e is X2fApiException && e.status == 404
            _state.update {
                when {
                    gone -> it.copy(load = MemberTradeLoad.Missing)
                    it.load is MemberTradeLoad.Ready -> it
                    else -> it.copy(load = MemberTradeLoad.Failed)
                }
            }
        }
    }

    companion object {
        /** web seams.ts `POLL_MS`. */
        const val POLL_MS = 15_000L

        /** web seams.ts `norm`: codes compare without dashes and case. */
        internal fun liveNorm(code: String): String = code.replace("-", "").uppercase()
    }
}

/** Which room a live trade opens for the signed-in session (web TradeRoom: the session is read before the room). */
enum class LiveRoomKind {
    /** The session is not known yet: neither room starts, so the owner's escrow never boots on a member's device. */
    WAIT,

    /**
     * No full session (logged out, Terms, a second method, a recovery code, an approval, an enrolment):
     * no room starts and the session is not read again from here. A member's session passes through these
     * (afterSession, a 403 `terms-required`, a 401), so the owner's room must never be the default.
     */
    NONE,

    /** A team member's session (`member` in `GET /v1/account/me`): [MemberTradeRoomModel], never the escrow. */
    MEMBER,

    /** The account owner's full session (SignedIn, not a member): the owner's LiveTradeViewModel. */
    OWNER,
}

/**
 * web TradeRoom: `session.status === 'loading'` waits, `memberOf(session) !== null` is the member room. [wasMember]:
 * this live session was seen as a member's ([LiveTradeGraph.roomKind] keeps it until the session changes). Then the
 * member room stays whatever the phase passes through (Unknown on a re-read, a signed-out or owner phase for the one
 * frame before the session change drops the trade): the owner's room is never built for a member's session.
 * Otherwise OWNER only for a full session that is not a member's; every other phase is named (no `else`), so a
 * new phase must be placed on purpose and never falls into the owner's room.
 */
fun liveRoomKindOf(phase: LiveAuthPhase, wasMember: Boolean = false): LiveRoomKind = when {
    phase is LiveAuthPhase.SignedIn && memberOf(phase.me) != null -> LiveRoomKind.MEMBER
    wasMember -> LiveRoomKind.MEMBER
    else -> when (phase) {
        LiveAuthPhase.Unknown -> LiveRoomKind.WAIT
        is LiveAuthPhase.SignedIn -> LiveRoomKind.OWNER
        LiveAuthPhase.LoggedOut,
        is LiveAuthPhase.AwaitingApproval,
        is LiveAuthPhase.TermsRequired,
        LiveAuthPhase.SecondMethodRequired,
        is LiveAuthPhase.TotpEnrol,
        LiveAuthPhase.RecoveryCodeMissing,
        is LiveAuthPhase.RecoveryCode,
        -> LiveRoomKind.NONE
    }
}

/** What [LiveTradeGraph.openRoom] opened for a live trade: at most one room, and none without a full session. */
sealed interface LiveRoomOpen {
    data object Wait : LiveRoomOpen
    data object None : LiveRoomOpen
    class Member(val vm: MemberTradeRoomModel) : LiveRoomOpen
    class Owner(val vm: LiveTradeViewModel) : LiveRoomOpen
}

/**
 * The WAIT pane's state: the one session read failed and nothing is running, so a retry is offered
 * instead of a spinner that never ends.
 */
fun liveRoomWaitFailed(state: LiveAuthUiState): Boolean =
    state.phase == LiveAuthPhase.Unknown && !state.busy && state.error != null
