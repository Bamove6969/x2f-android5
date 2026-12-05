package com.x2f.demo.core.state

import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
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
) {
    /** web MemberRoom `acts`. */
    val acts: MemberActs get() = actsOf(boxes.orEmpty())

    /**
     * web MemberRoom `step`: null while the boxes load or the view is not this trade's; otherwise [memberStep].
     * Slice 1 shows no step room: this is for the step room to come.
     */
    fun step(ownCode: String): MemberStep? {
        if (boxes == null) return null
        val view = (memberRoomScreenOf(load, ownCode) as? MemberRoomScreen.Ready)?.view ?: return null
        return memberStep(view.role, view.state, view.settling, acts)
    }
}

/** The two reads the member room makes (a seam: tests pass a fake). */
interface MemberTradeRoomApi {
    /** `GET /v1/trades/:code`. Throws X2fApiException. */
    suspend fun trade(code: String): TradeViewDto

    /** `GET /v1/team/me`. Throws X2fApiException. */
    suspend fun teamMe(): JsonElement
}

fun X2fApiEndpoints.asMemberTradeRoomApi(): MemberTradeRoomApi {
    val api = this
    return object : MemberTradeRoomApi {
        override suspend fun trade(code: String): TradeViewDto = api.trades.get(code)
        override suspend fun teamMe(): JsonElement = api.account.teamMe()
    }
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
) : ViewModel() {
    private val scope: CoroutineScope = scope ?: viewModelScope
    private val _state = MutableStateFlow(MemberTradeRoomState())
    val state: StateFlow<MemberTradeRoomState> = _state.asStateFlow()

    /** web `useTradeView` `seq`: only the latest read may set the load. */
    private val seq = AtomicLong(0)
    private var handledResync: Long = events.resync.value?.connection ?: Long.MIN_VALUE

    init {
        this.scope.launch { pull() }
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

    /** What to show now. */
    val screen: MemberRoomScreen get() = memberRoomScreenOf(_state.value.load, tradeCode)

    fun refresh() {
        scope.launch { pull() }
    }

    /** web `useTradeView` `pull`: one read. A 404 is an answer (gone); another failure keeps the last good view. */
    private suspend fun pull() {
        val mine = seq.incrementAndGet()
        try {
            val view = api.trade(tradeCode)
            if (mine == seq.get()) _state.update { it.copy(load = MemberTradeLoad.Ready(view)) }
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
 * web TradeRoom: `session.status === 'loading'` waits, `memberOf(session) !== null` is the member room.
 * OWNER only for a full session that is not a member's; every other phase is named here (no `else`), so
 * a new phase must be placed on purpose and never falls into the owner's room.
 */
fun liveRoomKindOf(phase: LiveAuthPhase): LiveRoomKind = when (phase) {
    LiveAuthPhase.Unknown -> LiveRoomKind.WAIT
    is LiveAuthPhase.SignedIn -> if (memberOf(phase.me) != null) LiveRoomKind.MEMBER else LiveRoomKind.OWNER
    LiveAuthPhase.LoggedOut,
    is LiveAuthPhase.AwaitingApproval,
    is LiveAuthPhase.TermsRequired,
    LiveAuthPhase.SecondMethodRequired,
    is LiveAuthPhase.TotpEnrol,
    LiveAuthPhase.RecoveryCodeMissing,
    is LiveAuthPhase.RecoveryCode,
    -> LiveRoomKind.NONE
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
