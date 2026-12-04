package com.x2f.demo.core.state

import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import com.x2f.demo.core.escrow.ConfirmedTradeRecord
import com.x2f.demo.core.escrow.LocalEscrowException
import com.x2f.demo.core.escrow.LocalEscrowStore
import com.x2f.demo.core.network.TakeOfferDto
import com.x2f.demo.core.network.TakeOfferRequest
import com.x2f.demo.core.network.TradeViewDto
import com.x2f.demo.core.network.X2fApiEndpoints
import com.x2f.demo.core.network.X2fApiException
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import kotlinx.serialization.json.JsonObject

/*
 * The live trade start (Track 6, slice 1): Trade on a live quote → `POST /v1/offers/:id/take` → the
 * device's own record of what was confirmed → the new trade's view checked against it → handed to the
 * escrow runtime. Web: apps/web/src/screens/quote/useTake.tsx (take, lock checks, storeConfirmed) and
 * the first part of apps/web/src/escrow/runtime.ts `run()` (validConfirmed, viewMatches, take amount).
 *
 * The state machine:
 *
 *   Ready ──take──▶ Taking ──answer──▶ Recording ──stored──▶ CheckingTrade ──matches──▶ HandingOff ──▶ Started
 *     ▲                │                   │                      │                          │
 *     │                ├─ 401 ▶ SignedOut   └─ fails ▶ StoreFailed ├─ differs ▶ DealMismatch  └─ fails ▶ EscrowFailed
 *     │                ├─ price/lien/fee moved ▶ QuoteMoved         └─ unreadable ▶ TradeUnreadable
 *     │                ├─ other refusal ▶ Refused
 *     │                └─ locked rate / figures / bad answer ▶ NotRecorded
 *     └── Invalid (bad quote, nothing sent)
 *
 *   Unavailable: the device has no escrow runtime to hand a trade to, or the build has no pinned
 *   moderation key / X2F wallets. Terminal: NO take is ever sent from it.
 *
 * Why the take itself is gated: the take creates a real trade at once (the poster is told, the timers
 * run). A device that cannot then make a trade identity, verify the attestation, sign trade.terms and
 * run the multisig party would leave that trade to stall and lapse on the counterparty. So until Android
 * has that runtime ([TradeEscrowStarter]), the flow ends at Unavailable before any request. Production
 * wiring passes no starter today (see [LiveTradeStartViewModel.Companion.ESCROW_RUNTIME_MISSING]).
 *
 * What the device never does here: show or keep a deposit address. The trade view's `funding` (the
 * API's escrow address) is read only by the API client and dropped; a deposit address is shown only
 * once this device's own party derived it (`make_multisig`) and the room holds it in LocalEscrowRecord.
 *
 * Re-taking: a new take is possible only before a trade code exists in this flow (Ready, Invalid,
 * QuoteMoved, Refused, SignedOut, NotRecorded, as the web lets the person tap Trade again). Once the
 * device holds a trade it never sends another take; Retry only repeats the step that failed.
 *
 * Releasing (web quoteKept.ts / useTake `busy`: a take in flight is never dropped): [release] stops a
 * resting flow at once. A busy one ([isBusy]) is let finish the step already sent, and when the take
 * locked its record is stored first, so a trade the server made always has the device's record (the
 * escrow runtime resumes from it when the room opens). Nothing new starts afterwards: no further step,
 * no take, no retry.
 */

/** The take and the trade view, as the flow uses them (a fake in tests; [asTradeStartApi] in production). */
interface TradeStartApi {
    /** `POST /v1/offers/:id/take`. Throws X2fApiException on a refusal. */
    suspend fun take(offerId: String, body: TakeOfferRequest): TakeOfferDto

    /** `GET /v1/trades/:code`. */
    suspend fun trade(code: String): TradeViewDto
}

fun X2fApiEndpoints.asTradeStartApi(): TradeStartApi {
    val api = this
    return object : TradeStartApi {
        override suspend fun take(offerId: String, body: TakeOfferRequest): TakeOfferDto = api.offers.take(offerId, body)
        override suspend fun trade(code: String): TradeViewDto = api.trades.get(code)
    }
}

/**
 * The device's escrow runtime from a stored confirmed trade on (web runtime.ts from `newIdentity()`):
 * make and store the trade identity, register it, poll and verify the attestation against the pinned
 * moderation key, exchange signed trade.terms, run the multisig party. Android has none yet.
 */
fun interface TradeEscrowStarter {
    /** Starts (or resumes) the escrow of [code] from [confirmed]. Throws when it cannot. */
    suspend fun start(code: String, confirmed: ConfirmedTradeRecord)
}

/** What the screen may show of a recorded trade: no address beyond its last 6 characters, never a deposit address. */
data class TradeStartSummary(
    val code: String,
    val role: String,
    val poster: String,
    val amountAtomic: String,
    val currency: String,
    val centsPerXmr: String,
    val maxFiatCents: String,
    val ownAddressEnd: String,
) {
    companion object {
        fun of(r: ConfirmedTradeRecord) = TradeStartSummary(
            code = r.code,
            role = r.role,
            poster = r.deal.poster,
            amountAtomic = r.deal.takeAmountAtomic,
            currency = r.deal.currency,
            centsPerXmr = r.deal.centsPerXmr,
            maxFiatCents = r.deal.maxFiatCents,
            ownAddressEnd = addressEnd(r.ownAddress),
        )
    }
}

sealed interface LiveTradeStartState {
    /** A take may be sent. */
    data object Ready : LiveTradeStartState

    /** No take is ever sent (see the file comment). [reason]: escrow-runtime-missing | build-unconfigured. */
    data class Unavailable(val reason: String) : LiveTradeStartState

    /** The quote cannot be taken as it stands ([takeQuoteProblem]); nothing was sent. */
    data class Invalid(val reason: String) : LiveTradeStartState

    data object Taking : LiveTradeStartState

    /** 401: the session ended; log in, then tap Trade again at the price now. */
    data object SignedOut : LiveTradeStartState

    /** 409 price-changed / lien-recovery-changed / fee-owed-changed: re-quote and ask for a fresh tap. */
    data class QuoteMoved(val errorCode: String) : LiveTradeStartState

    /**
     * Any other refusal (or no answer): [errorCode] is the API's code, or `network`; [extra] the body's fields
     * its words read (TAKE_REFUSAL_FIELDS: a stage, a cap, a trade ban's reason and end), nothing else.
     */
    data class Refused(val errorCode: String, val extra: JsonObject = JsonObject(emptyMap())) : LiveTradeStartState

    /** The take answered, but this device records nothing ([TakeLock.Refused.reason]); the trade cannot start here. */
    data class NotRecorded(val reason: String) : LiveTradeStartState

    data class Recording(val summary: TradeStartSummary) : LiveTradeStartState

    /** The confirmed record could not be stored; nothing was checked or signed. Retry stores it again. */
    data class StoreFailed(val summary: TradeStartSummary, val errorCode: String) : LiveTradeStartState

    data class CheckingTrade(val summary: TradeStartSummary) : LiveTradeStartState

    /** The trade view could not be read. Retry reads it again. */
    data class TradeUnreadable(val summary: TradeStartSummary, val errorCode: String) : LiveTradeStartState

    /** The API's trade disagrees with what was confirmed (`deal-mismatch`): nothing is made, registered or signed. Retry reads it again. */
    data class DealMismatch(val summary: TradeStartSummary) : LiveTradeStartState

    data class HandingOff(val summary: TradeStartSummary) : LiveTradeStartState

    /** The escrow runtime refused or failed to start ([errorCode] is a fixed code, never the runtime's message). Retry hands it over again. */
    data class EscrowFailed(val summary: TradeStartSummary, val errorCode: String) : LiveTradeStartState

    /** Recorded, checked and handed to the escrow runtime: open the trade room. */
    data class Started(val summary: TradeStartSummary) : LiveTradeStartState
}

/**
 * @param escrowStarter the device's escrow runtime; null (Android today) keeps the flow Unavailable.
 * @param configComplete the build's pinned moderation key and X2F wallets ([LiveTradeConfig.complete]).
 */
class LiveTradeStartViewModel(
    private val api: TradeStartApi,
    private val store: LocalEscrowStore,
    private val escrowStarter: TradeEscrowStarter?,
    configComplete: Boolean,
    scope: CoroutineScope? = null,
) : ViewModel() {

    private val scope: CoroutineScope = scope ?: viewModelScope

    private val _state = MutableStateFlow(
        when {
            escrowStarter == null -> LiveTradeStartState.Unavailable(ESCROW_RUNTIME_MISSING)
            !configComplete -> LiveTradeStartState.Unavailable(BUILD_UNCONFIGURED)
            else -> LiveTradeStartState.Ready
        },
    )
    val state: StateFlow<LiveTradeStartState> = _state.asStateFlow()

    /** The record this flow holds once a take locked (never replaced: one trade per flow). */
    @Volatile private var record: ConfirmedTradeRecord? = null

    /** Set by [release]: the step in flight finishes (its record stored), nothing else starts. */
    @Volatile private var released = false

    /** The step in flight, if any. Guarded by [lock] with [released]. */
    private var job: Job? = null
    private val lock = Any()

    /**
     * True while this flow must not be replaced or dropped from view by a new Trade: a step is in flight
     * ([isBusy]), or the take locked but its record is not stored yet ([LiveTradeStartState.StoreFailed]).
     */
    val mustKeep: Boolean get() = _state.value.let { isBusy(it) || it is LiveTradeStartState.StoreFailed }

    /** The locked take's record while it is not stored ([LiveTradeStartState.StoreFailed]): the only copy, never dropped. */
    val unstoredRecord: ConfirmedTradeRecord? get() = record?.takeIf { _state.value is LiveTradeStartState.StoreFailed }

    /**
     * Ends this flow. Resting: [onStopped] runs now. Busy: the step in flight finishes (a locked take's
     * record is stored), no later step starts, then [onStopped] runs (its scope may be cancelled there).
     */
    fun release(onStopped: () -> Unit) {
        val running = synchronized(lock) {
            released = true
            job?.takeIf { it.isActive }
        }
        if (running == null) onStopped() else running.invokeOnCompletion { onStopped() }
    }

    private fun launchStep(block: suspend () -> Unit): Boolean = synchronized(lock) {
        if (released) return false
        job = scope.launch { block() }
        true
    }

    /*
     * One step at a time (web quoteKept `busy`): the state itself is the lock. A tap moves the state from
     * a resting state to a busy one (Taking, Recording, CheckingTrade) with compareAndSet, synchronously,
     * before anything runs; the step's coroutine publishes a resting state only as its very last write.
     * So a tap is accepted exactly when the screen shows a resting state, two taps never both run, and
     * after an accepted tap the state is the busy one or the step's own result, never the one before.
     * (A separate busy flag released after the last write left a window in which the screen showed a
     * resting state but a tap was dropped.)
     */

    /**
     * Taps Trade on [quote]. Ignored unless a take may be sent now. True when the tap was accepted: the
     * state then is Taking or whatever the take ended in (never the state from before the tap), or
     * Invalid when the quote was refused without sending anything.
     */
    fun take(quote: TakeQuote): Boolean {
        val from = _state.value
        if (released || record != null || !takeable(from)) return false
        takeQuoteProblem(quote)?.let {
            return _state.compareAndSet(from, LiveTradeStartState.Invalid(it))
        }
        if (!_state.compareAndSet(from, LiveTradeStartState.Taking)) return false
        if (!launchStep { runTake(quote) }) {
            _state.compareAndSet(LiveTradeStartState.Taking, from) // released meanwhile: nothing was sent
            return false
        }
        return true
    }

    /**
     * Repeats the step that failed after a trade was recorded (store, view read, view check, hand-off).
     * Never takes again. True when accepted (as [take]).
     */
    fun retry(): Boolean {
        val r = record ?: return false
        if (released) return false
        val from = _state.value
        val summary = TradeStartSummary.of(r)
        val next = when (from) {
            is LiveTradeStartState.StoreFailed -> LiveTradeStartState.Recording(summary)
            is LiveTradeStartState.TradeUnreadable, is LiveTradeStartState.DealMismatch,
            is LiveTradeStartState.EscrowFailed -> LiveTradeStartState.CheckingTrade(summary)
            else -> return false
        }
        if (!_state.compareAndSet(from, next)) return false
        if (!launchStep { continueFrom(r, stored = next !is LiveTradeStartState.Recording) }) {
            _state.compareAndSet(next, from)
            return false
        }
        return true
    }

    /** The states a take may be sent from: none once a trade exists, none while Unavailable or in flight. */
    private fun takeable(s: LiveTradeStartState): Boolean = when (s) {
        LiveTradeStartState.Ready, LiveTradeStartState.SignedOut,
        is LiveTradeStartState.Invalid, is LiveTradeStartState.QuoteMoved,
        is LiveTradeStartState.Refused, is LiveTradeStartState.NotRecorded -> true
        else -> false
    }

    private suspend fun runTake(q: TakeQuote) {
        val taken = try {
            api.take(q.offerId, takeRequestOf(q))
        } catch (e: CancellationException) {
            throw e
        } catch (e: X2fApiException) {
            _state.value = refusalOf(e)
            return
        } catch (_: Exception) {
            _state.value = LiveTradeStartState.Refused(NETWORK)
            return
        }
        when (val lock = lockTaken(q, taken)) {
            is TakeLock.Refused -> _state.value = LiveTradeStartState.NotRecorded(lock.reason)
            is TakeLock.Locked -> {
                record = lock.record
                continueFrom(lock.record, stored = false)
            }
        }
    }

    private suspend fun continueFrom(r: ConfirmedTradeRecord, stored: Boolean) {
        val summary = TradeStartSummary.of(r)
        if (!stored) {
            _state.value = LiveTradeStartState.Recording(summary)
            try {
                store.putConfirmed(r)
            } catch (e: CancellationException) {
                throw e
            } catch (e: LocalEscrowException) {
                _state.value = LiveTradeStartState.StoreFailed(summary, e.code)
                return
            } catch (_: Exception) {
                _state.value = LiveTradeStartState.StoreFailed(summary, LocalEscrowException.UNAVAILABLE)
                return
            }
        }
        if (released) return // the record is stored; the room resumes from it
        _state.value = LiveTradeStartState.CheckingTrade(summary)
        val view = try {
            api.trade(r.code)
        } catch (e: CancellationException) {
            throw e
        } catch (e: X2fApiException) {
            _state.value = LiveTradeStartState.TradeUnreadable(summary, e.error.code)
            return
        } catch (_: Exception) {
            _state.value = LiveTradeStartState.TradeUnreadable(summary, NETWORK)
            return
        }
        if (!tradeViewMatches(view, r)) {
            _state.value = LiveTradeStartState.DealMismatch(summary)
            return
        }
        if (released) return
        val starter = escrowStarter ?: run {
            // Unreachable while take() is gated on a starter; kept so no path hands off without one.
            _state.value = LiveTradeStartState.EscrowFailed(summary, ESCROW_RUNTIME_MISSING)
            return
        }
        _state.value = LiveTradeStartState.HandingOff(summary)
        try {
            starter.start(r.code, r)
        } catch (e: CancellationException) {
            throw e
        } catch (_: Exception) {
            // A fixed code, never the starter's message: an escrow runtime's error may carry an address,
            // a key or other secret text, and the state is shown on screen. Nothing is logged.
            _state.value = LiveTradeStartState.EscrowFailed(summary, ESCROW_FAILED)
            return
        }
        _state.value = LiveTradeStartState.Started(summary)
    }

    companion object {
        /** A step is in flight: a take sent, a record being stored, the trade view read, or the hand-off. */
        fun isBusy(s: LiveTradeStartState): Boolean = s == LiveTradeStartState.Taking ||
            s is LiveTradeStartState.Recording || s is LiveTradeStartState.CheckingTrade || s is LiveTradeStartState.HandingOff

        /** Android has no escrow runtime (trade identity, attestation, signed terms, multisig party) yet. */
        const val ESCROW_RUNTIME_MISSING = "escrow-runtime-missing"
        const val BUILD_UNCONFIGURED = "build-unconfigured"
        const val NETWORK = "network"

        /** [LiveTradeStartState.EscrowFailed]'s code whatever the starter threw (its message is never shown). */
        const val ESCROW_FAILED = "escrow-failed"

        private val QUOTE_MOVED = setOf("price-changed", "lien-recovery-changed", "fee-owed-changed")

        /** useTake.tsx's error branch: 401 to log in, a moved quote to re-quote, anything else shown. */
        fun refusalOf(e: X2fApiException): LiveTradeStartState = when {
            e.status == 401 -> LiveTradeStartState.SignedOut
            e.status == 409 && e.error.code in QUOTE_MOVED -> LiveTradeStartState.QuoteMoved(e.error.code)
            else -> LiveTradeStartState.Refused(e.error.code, takeRefusalExtra(e.body?.raw))
        }
    }
}
