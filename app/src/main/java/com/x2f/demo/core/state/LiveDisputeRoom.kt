package com.x2f.demo.core.state

import com.x2f.demo.core.network.DisputeViewDto
import com.x2f.demo.core.network.TradeViewDto
import com.x2f.demo.core.network.X2fApiEndpoints
import com.x2f.demo.core.network.X2fApiException
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock

/** `GET /v1/trades/:code/dispute` (null on 404) and `POST /v1/trades/:code/appeal` (null on 204): a seam for tests. */
interface DisputeRoomCalls {
    suspend fun read(code: String): DisputeViewDto?
    suspend fun appeal(code: String, why: String): DisputeViewDto?
}

fun X2fApiEndpoints.asDisputeRoomCalls(): DisputeRoomCalls = object : DisputeRoomCalls {
    override suspend fun read(code: String): DisputeViewDto? = try {
        disputes.get(code)
    } catch (e: X2fApiException) {
        if (e.status == 404) null else throw e
    }

    override suspend fun appeal(code: String, why: String): DisputeViewDto? = disputes.appeal(code, why)
}

/** What the dispute room shows: the dispute record (server's), and the appeal form's state. */
data class DisputeRoomState(
    /** The last dispute read (web DisputeSlot's `dispute`); null with [read]: none, or the first read failed. */
    val dispute: DisputeViewDto? = null,
    /** The first read settled (web: `undefined` until then, the room busy). */
    val read: Boolean = false,
    /** The last ending of this device's own payout or refund address (for the verified ruling's destination). */
    val ownAddressEnd: String? = null,
    val appealing: Boolean = false,
    /** The refused appeal's line (api.ts `refusalText`); cleared when an appeal is sent again. */
    val appealError: String? = null,
)

/**
 * The trade room's dispute (web DisputeSlot.tsx): reads `GET /v1/trades/:code/dispute` again whenever the room hands
 * it a fresh trade view ([onTrade]; a moderator's join and ruling have no live event of their own), keeps the last
 * dispute on a failed re-read and, when the first read fails, shows the room from the trade itself
 * ([DisputeRoomRules.screenFor]). [appeal] is AppealSection's "Send appeal" over `POST /v1/trades/:code/appeal`.
 *
 * [trade] and [serverNow] are the room's (the server's clock); [refresh] re-reads the trade after an appeal (web
 * `await refresh()`); [ownAddressEnd] reads this device's own address ending (never the API's).
 */
class LiveDisputeRoom(
    private val code: String,
    private val calls: DisputeRoomCalls,
    private val trade: () -> TradeViewDto?,
    private val serverNow: () -> Long?,
    private val refresh: suspend () -> Unit = {},
    private val ownAddressEnd: suspend (role: String) -> String? = { null },
    /** At most one read per this while the trade's dispute mark and state stay the same (0: every view). */
    private val minReadMs: Long = 0,
    /** The clock of that interval (the device's: only intervals are measured). */
    private val clockMs: () -> Long = System::currentTimeMillis,
) {
    private val _state = MutableStateFlow(DisputeRoomState())
    val state: StateFlow<DisputeRoomState> = _state.asStateFlow()

    private val readLock = Mutex()
    private val appealLock = Mutex()
    private var readFor: String? = null
    private var readAt: Long? = null

    /**
     * The room read [t]: read the dispute again while the trade has one (any change of its state or dispute mark at
     * once, otherwise at most once per [minReadMs]; [force] always); forget it when it has none.
     */
    suspend fun onTrade(t: TradeViewDto, force: Boolean = false) = readLock.withLock {
        if (!DisputeRoomRules.hasDispute(t)) {
            readFor = null
            _state.update { it.copy(dispute = null, read = true) }
            return@withLock
        }
        val mark = "${t.state}|${t.dispute}"
        val now = clockMs()
        val last = readAt
        if (!force && mark == readFor && last != null && now - last in 0 until minReadMs) return@withLock
        val end = try {
            ownAddressEnd(t.role)
        } catch (e: CancellationException) {
            throw e
        } catch (_: Exception) {
            null
        }
        val got = try {
            Result.success(calls.read(code)).also {
                readFor = mark
                readAt = now
            }
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            Result.failure(e)
        }
        _state.update { cur ->
            // A failed re-read keeps the last dispute on screen; a failed first read shows the room from the trade.
            val d = if (got.isSuccess) got.getOrNull() else cur.dispute
            cur.copy(dispute = d, read = true, ownAddressEnd = end)
        }
    }

    /**
     * AppealSection `send`: only while the API's dispute shows a round-1 ruling whose window is open by the server's
     * clock, with no appeal yet, and a reason of [DisputeRoomRules.APPEAL_MIN] to [DisputeRoomRules.APPEAL_MAX]
     * characters. One at a time. A refusal is kept as [DisputeRoomState.appealError] (the form stays, to try again);
     * a 409 reads the dispute again (it may have moved on). A 204 (a member without the Answer the moderator box) has
     * no view: the dispute is read again.
     */
    suspend fun appeal(why: String): LiveActionResult {
        if (!appealLock.tryLock()) return LiveActionResult.Refused("busy")
        try {
            val t = trade() ?: return LiveActionResult.Refused("not-loaded")
            val now = serverNow() ?: return LiveActionResult.Refused("not-loaded")
            val d = _state.value.dispute ?: return LiveActionResult.Refused("not-loaded")
            if (DisputeRoomRules.appeal(d, t.role, DisputeRoomRules.nameOf(t), now) !is DisputeRoomRules.Appeal.Open) {
                return LiveActionResult.Refused("appeal-not-open")
            }
            if (!DisputeRoomRules.appealReady(why)) return LiveActionResult.Refused("bad-why")
            _state.update { it.copy(appealing = true, appealError = null) }
            val answer = try {
                calls.appeal(code, why)
            } catch (e: CancellationException) {
                _state.update { it.copy(appealing = false) }
                throw e
            } catch (e: Exception) {
                val c = (e as? X2fApiException)?.error?.code ?: "network"
                _state.update { it.copy(appealing = false, appealError = DisputeRoomRules.appealRefusalText(c)) }
                if ((e as? X2fApiException)?.status == 409) onTrade(t, force = true)
                return LiveActionResult.Failed(c)
            }
            if (answer != null) _state.update { it.copy(dispute = answer, appealing = false) } else _state.update { it.copy(appealing = false) }
            try {
                refresh()
            } catch (e: CancellationException) {
                throw e
            } catch (_: Exception) {
                // The appeal is in; the trade is read again on the room's next load.
            }
            if (answer == null) trade()?.let { onTrade(it, force = true) }
            return LiveActionResult.Done
        } finally {
            appealLock.unlock()
        }
    }
}

/** What this device verified of the ruling, from the room's own checks ([LiveTradeUiState]), never the API's fields. */
fun verifiedFactsOf(s: LiveTradeUiState, ownAddressEnd: String?): DisputeRoomRules.VerifiedFacts {
    val check = s.ruling
    val verified = (check as? RulingCheck.Verified)?.summary
    return DisputeRoomRules.VerifiedFacts(
        escrowWinner = verified?.winner ?: s.escrowRun?.rulingWinner,
        escrowRefusal = (check as? RulingCheck.Refused)?.reason,
        paysThisDevice = verified?.paysThisDevice == true,
        ownAddressEnd = ownAddressEnd,
        sellerRestitution = s.trade?.role == "seller" && s.escrowRun?.restitution != null,
    )
}
