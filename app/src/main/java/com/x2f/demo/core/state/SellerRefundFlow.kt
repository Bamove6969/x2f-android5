package com.x2f.demo.core.state

import com.x2f.demo.core.escrow.SignalType
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred

/*
 * The seller's two actions on the refund screen as ordered steps (web screens/trade/refundFlow.ts, Task 25):
 *
 * - Cancel and get refund: `request-refund` to the API (the server clock decides; the refund starts at once), then
 *   the `trade.refund-request` signal, then the run's build-refund (it settles `auto-refund`: builder seller,
 *   co-signer mod).
 * - Give 30 more min: `extend`, then the `trade.extend` signal.
 *
 * Nothing after a refused step runs, so no signal and no refund leave the device unless the API accepted the event.
 * A retry resumes at the step that failed (an event the API accepted is never posted twice, a signal that went out
 * is never sent twice), and a second tap while running shares the run in flight.
 *
 * The Cancel and get refund run outlives the room that started it ([SellerRefundRuns], kept for the life of the
 * process, as the web keeps it for the life of the page): once the API accepted request-refund the trade is
 * `settling` as `auto-refund` and the room shows "refund in progress", which must still finish the signal and the
 * tx set. After a process restart the refund view sends the signal and asks for the tx set again
 * ([SellerRefundRuns.refundResume]): both are safe to repeat.
 */

/** One step; it throws to stop the run there. */
typealias RefundStep = suspend () -> Unit

/** A run that its first caller left (cancelled) while others shared it. They see this, not their own cancellation. */
class RefundRunInterrupted : Exception("refund-run-interrupted")

/** Web `steps`: runs the list in order, each step once; a failed step is retried by the next call. */
class RefundSteps(private val list: List<RefundStep>) {
    private val lock = Any()
    private var next = 0
    private var started = false
    private var running: CompletableDeferred<Unit>? = null

    /** True once the run was called at all (even if its first step failed). */
    fun started(): Boolean = synchronized(lock) { started }

    fun done(): Boolean = synchronized(lock) { next >= list.size }

    /** Not running now and no step done yet: a started run whose caller left (or that failed) before its first step finished. */
    fun stalledAtStart(): Boolean = synchronized(lock) { running == null && next == 0 }

    /** Runs the remaining steps; a call while a run is in flight waits for that run and shares its outcome. */
    suspend operator fun invoke() {
        val (mine, d) = synchronized(lock) {
            started = true
            val r = running
            if (r != null) {
                false to r
            } else {
                val n = CompletableDeferred<Unit>()
                running = n
                true to n
            }
        }
        if (!mine) return d.await()
        var failure: Throwable? = null
        try {
            while (true) {
                val step = synchronized(lock) { if (next < list.size) list[next] else null } ?: break
                step()
                synchronized(lock) { next += 1 }
            }
        } catch (e: Throwable) {
            failure = e
        }
        // Cleared before the waiters hear the outcome: one that calls again at once starts a new run.
        synchronized(lock) { if (running === d) running = null }
        when (failure) {
            null -> d.complete(Unit)
            is CancellationException -> {
                d.completeExceptionally(RefundRunInterrupted())
                throw failure
            }
            else -> {
                d.completeExceptionally(failure)
                throw failure
            }
        }
    }
}

/** What the steps call (web `RefundFlowDeps`). */
interface RefundFlowDeps {
    /** `POST /v1/trades/:code/events` with this event (`extend` or `request-refund`). */
    suspend fun post(event: RefundEvent)

    /** The run's `signal` action (`trade.extend`, `trade.refund-request`). */
    suspend fun signal(type: SignalType)

    /** The run's `build-refund` action. */
    suspend fun buildRefund()
}

object SellerRefundFlow {
    fun cancelAndRefundSteps(d: RefundFlowDeps): RefundSteps =
        RefundSteps(listOf({ d.post(RefundEvent.RequestRefund) }, { d.signal(SignalType.REFUND_REQUEST) }, { d.buildRefund() }))

    fun extendSteps(d: RefundFlowDeps): RefundSteps = RefundSteps(listOf({ d.post(RefundEvent.Extend) }, { d.signal(SignalType.EXTEND) }))
}

/** The process's Cancel and get refund runs, one per trade code (web refundFlow.ts `refundRuns` / `resumeRuns`). */
object SellerRefundRuns {
    private class Entry(@Volatile var deps: RefundFlowDeps) {
        lateinit var steps: RefundSteps
    }

    /** Each step goes to the latest deps recorded for the run (a resume calls the room's current escrow, not a stale one). */
    private class Latest(private val e: Entry) : RefundFlowDeps {
        override suspend fun post(event: RefundEvent) = e.deps.post(event)
        override suspend fun signal(type: SignalType) = e.deps.signal(type)
        override suspend fun buildRefund() = e.deps.buildRefund()
    }

    private val refundRuns = HashMap<String, Entry>()
    private val resumeRuns = HashMap<String, Entry>()

    /**
     * Web `refundRun`: the one Cancel and get refund run for [code], created on the first call and returned again for
     * the life of the process, done or not (a done run is a no-op: a trade is refunded once). Each call records
     * [deps]. Call it at the tap, never at render: a run that was created but never started is not pending.
     */
    fun refundRun(code: String, deps: RefundFlowDeps): RefundSteps = synchronized(this) {
        val e = refundRuns.getOrPut(code) { Entry(deps).also { it.steps = SellerRefundFlow.cancelAndRefundSteps(Latest(it)) } }
        e.deps = deps
        e.steps
    }

    /** Web `pendingRefundRun`: the run for [code] if it was started here and has not finished. */
    fun pendingRefundRun(code: String, deps: RefundFlowDeps? = null): RefundSteps? = synchronized(this) {
        val e = refundRuns[code] ?: return null
        if (!e.steps.started() || e.steps.done()) return null
        if (deps != null) e.deps = deps
        e.steps
    }

    /** Web `startedRefundRun`: the run for [code] if it was started here, done or not. */
    fun startedRefundRun(code: String, deps: RefundFlowDeps? = null): RefundSteps? = synchronized(this) {
        val e = refundRuns[code] ?: return null
        if (!e.steps.started()) return null
        if (deps != null) e.deps = deps
        e.steps
    }

    /**
     * Web `refundResume`: the refund view's own run when this process did not start the cancel (a restart, another
     * device): the `trade.refund-request` signal, then build-refund, once per process per trade. Never posts
     * `request-refund`: the API already took the cancel.
     */
    fun refundResume(code: String, deps: RefundFlowDeps): RefundSteps = synchronized(this) {
        val e = resumeRuns.getOrPut(code) {
            Entry(deps).also { x ->
                val d = Latest(x)
                x.steps = RefundSteps(listOf({ d.signal(SignalType.REFUND_REQUEST) }, { d.buildRefund() }))
            }
        }
        e.deps = deps
        e.steps
    }

    /**
     * The refund view's run (only the refund view calls it: the trade already settles the auto-refund). This process's
     * own Cancel run (running, failed or done), else the resume run. An own run stalled before its first step (the
     * seller left the room while `request-refund` was posting) is also the resume run: the API took the cancel, so
     * posting it again only answers 409 `wrong-state`, on every retry.
     */
    fun runFor(code: String, deps: RefundFlowDeps): RefundSteps {
        val own = startedRefundRun(code, deps)
        return if (own == null || own.stalledAtStart()) refundResume(code, deps) else own
    }

    /** Drops every run (tests). */
    fun forget() = synchronized(this) {
        refundRuns.clear()
        resumeRuns.clear()
    }
}
