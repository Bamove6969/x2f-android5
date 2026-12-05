package com.x2f.demo.core.state

import com.x2f.demo.core.network.TradeViewDto
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import java.time.Instant
import java.time.ZoneOffset

/*
 * The self-destruct line of the trade room and the room's local purge: a port of web
 * apps/web/src/screens/trade/SelfDestruct.tsx (`selfDestructText`, `useSelfDestruct`, `SelfDestructed`).
 *
 * The server deletes a trade whole on `TradeView.deleteAt` (30 days after it ended, or 90 after its last dispute
 * closed), which is also when this device's own copies go ([TradeLocalMarks.purgeTradeLocally]). The room remembers
 * the date ([TradeLocalMarks.rememberDeleteAt]) so the start-up purge can finish the job if the app was closed then.
 * Nothing is deleted in a room whose escrow integrity check failed, nor for a view that does not itself show the trade
 * ended ([TradeLocalMarks.endedForLocalPurge]); times are the server's (the view's `serverNow`, carried forward on this
 * device's monotonic clock), never the device's wall clock alone.
 */

/** Web SelfDestruct.tsx `selfDestructText`: the notice, or null while the trade has no (readable) date. COPY-UNSIGNED there too. */
fun selfDestructText(deleteAt: String?, disputed: Boolean): String? {
    val date = deleteAt?.let(::formatUtcDate) ?: return null
    return if (disputed) "Kept until $date because a dispute was opened." else "This trade self-destructs on $date."
}

/** [selfDestructText] of a view (`dispute` set: kept for the dispute). */
fun selfDestructText(view: TradeViewDto): String? = selfDestructText(view.deleteAt, view.dispute != null)

/** Web SelfDestruct.tsx `SelfDestructed`: shown in place of the trade once its date has passed on this device. */
const val SELF_DESTRUCTED_TEXT =
    "This trade has self-destructed. Its messages and details are gone from this device; the wallet keeps the escrow only while coins could still be in it."

private val MONTHS = arrayOf("Jan", "Feb", "Mar", "Apr", "May", "Jun", "Jul", "Aug", "Sep", "Oct", "Nov", "Dec")

/** Web @x2f/core dates.ts `formatDate`: "6 Nov 2026", always UTC; null for an unreadable value. */
fun formatUtcDate(iso: String): String? {
    val ms = TradeLocalMarks.isoMs(iso) ?: return null
    val d = Instant.ofEpochMilli(ms).atZone(ZoneOffset.UTC)
    return "${d.dayOfMonth} ${MONTHS[d.monthValue - 1]} ${d.year}"
}

/** Web seams.ts `integrityFailed` for the room (SellerFunding.kt [fundingIntegrityFailed]): no purge in a broken room. */
fun roomIntegrityFailed(s: LiveTradeUiState): Boolean {
    val t = s.trade ?: return s.escrowRun?.error.let { it == "participants-mismatch" || it == "deal-mismatch" }
    return fundingIntegrityFailed(s.escrowRun, t)
}

/**
 * Review N1: in run mode the purge waits for the escrow run's integrity verdict. Without a run here ([noRunHere]: the
 * source found none) there is nothing to wait for; with one, the verdict is in once the run is past verifying the
 * participants. Until then the room counts as broken for the purge.
 *
 * Review F2: an ERROR replaces the phase the run had reached (LiveEscrowRuntime `fail`), so it is a verdict only when
 * this room saw the run past verifying first ([pastVerifying], [passedVerification]). An ERROR while registering or
 * verifying, or one a stopped record shows at start, never verified anything: no purge. (The mismatch errors break the
 * room anyway, [roomIntegrityFailed].)
 */
fun integrityVerdictReady(runMode: Boolean, noRunHere: Boolean, run: EscrowRunView?, passedVerification: Boolean): Boolean = when {
    !runMode || noRunHere -> true
    run == null -> false
    run.phase == EscrowRunPhase.ERROR -> passedVerification
    else -> run.phase !in VERDICT_PENDING
}

/**
 * The run reached a phase that LiveEscrowRuntime sets only after the attestation verified (SETTING_UP onward: READY,
 * SIGNING, DONE and SETTLED_WITHOUT_DEVICE all need the derived escrow address).
 */
fun pastVerifying(phase: EscrowRunPhase): Boolean = phase != EscrowRunPhase.ERROR && phase !in VERDICT_PENDING

private val VERDICT_PENDING = setOf(EscrowRunPhase.IDLE, EscrowRunPhase.REGISTERING, EscrowRunPhase.VERIFYING)

/**
 * Web `useSelfDestruct` for one room: [onView] with every trade view it shows. Remembers the date, and once it has
 * passed by the server clock deletes this device's copies and sets [gone]. [gone] is set only when the purge was done
 * in full; a purge that failed is tried again on the next view.
 */
class TradeSelfDestruct(
    private val code: String,
    private val marks: TradeLocalMarks,
    private val scope: CoroutineScope,
    /** This device's monotonic clock (ms): carries the view's `serverNow` forward. */
    private val monoMs: () -> Long = { System.nanoTime() / 1_000_000 },
    private val io: CoroutineDispatcher = Dispatchers.IO,
) {
    private val _gone = MutableStateFlow(false)
    val gone: StateFlow<Boolean> = _gone.asStateFlow()

    private data class Key(val broken: Boolean, val known: Boolean, val deleteAt: String?, val state: String, val closedAt: String?, val appealUntil: String?)

    private val lock = Any()
    private var key: Key? = null
    private var job: Job? = null
    @Volatile private var failed = false
    @Volatile private var anchor: Pair<Long, Long>? = null

    /** The server's time now (ms), or null before any view carried a readable `serverNow`. */
    fun serverNowMs(): Long? = anchor?.let { (server, mono) -> server + (monoMs() - mono) }

    /**
     * One trade view of the room; [broken]: the room's integrity check failed, or its verdict is not in yet
     * ([integrityVerdictReady]). Every vault read and write, the wait and the purge run on [io], never the caller's thread.
     */
    fun onView(view: TradeViewDto, broken: Boolean) = synchronized(lock) {
        TradeLocalMarks.isoMs(view.serverNow)?.let { anchor = it to monoMs() }
        val k = Key(broken, view.deleteAtKnown, view.deleteAt, view.state, view.closedAt, view.appealUntil)
        if (k == key && !failed) return@synchronized
        key = k
        failed = false
        job?.cancel()
        job = null
        // Web `if (!known || broken) return`: a view from an older API (no `deleteAt` field) changes nothing.
        if (broken || !view.deleteAtKnown) return@synchronized
        val at = view.deleteAt
        val facts = EndedFacts(view.state, view.closedAt, at, view.appealUntil)
        job = scope.launch(io) {
            if (at == null) {
                marks.rememberDeleteAt(code, null)
                return@launch
            }
            val now = serverNowMs() ?: return@launch
            if (!TradeLocalMarks.endedForLocalPurge(facts, now)) return@launch
            val atMs = TradeLocalMarks.isoMs(at) ?: return@launch
            marks.rememberDeleteAt(code, at)
            val wait = atMs - (serverNowMs() ?: return@launch)
            // Web: setTimeout cannot wait longer than 2^31-1 ms (about 24 days); the room is reopened before then.
            if (wait > MAX_WAIT_MS) return@launch
            if (wait > 0) delay(wait)
            val t = serverNowMs() ?: return@launch
            if (atMs > t || !TradeLocalMarks.endedForLocalPurge(facts, t)) return@launch
            if (marks.purgeTradeLocally(code)) _gone.value = true else failed = true
        }
    }

    override fun toString(): String = "TradeSelfDestruct"

    companion object {
        const val MAX_WAIT_MS = Int.MAX_VALUE.toLong()
    }
}
