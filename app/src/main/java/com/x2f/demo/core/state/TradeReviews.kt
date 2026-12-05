package com.x2f.demo.core.state

import com.x2f.demo.core.network.TradeViewDto
import com.x2f.demo.core.network.X2fApiEndpoints
import com.x2f.demo.core.network.X2fApiException
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.doubleOrNull

/*
 * The rating on a finished trade's own screen (web screens/review/TradeReview.tsx, ReviewCard.tsx, FeedbackCard.tsx,
 * api.ts; Plan 5 Tasks 4 and 6, spec 5.1 and 5.2). The API alone decides whether this side may still rate
 * (`GET /v1/trades/:code/review`.reviewable): a released trade, or a disputed one once closed, and not yet rated or
 * skipped by this side. A trade is rated at most once from here: after a rating, Neutral or Skip review the card never
 * comes back, whatever a later read says.
 */

/** api.ts `TradeReviewView`, the parts the screen reads. */
data class TradeReviewView(
    /** This side may still rate or skip this trade. */
    val reviewable: Boolean,
    /** This side skipped (the other side's skip is never shown). */
    val skipped: Boolean = false,
    /** R-011: an appeal is pending, so the other side's review is withheld. */
    val held: Boolean = false,
)

/**
 * The answer of `GET /v1/trades/:code/review`. Fail closed: without a boolean `reviewable` the read counts as failed
 * (nothing is shown, as for any failed read), never as reviewable.
 */
fun tradeReviewViewOf(raw: JsonElement): TradeReviewView {
    val o = raw as? JsonObject ?: throw IllegalArgumentException("trade review: not an object")
    fun flag(k: String): Boolean? = (o[k] as? JsonPrimitive)?.takeIf { !it.isString }?.booleanOrNull
    val reviewable = flag("reviewable") ?: throw IllegalArgumentException("trade review: no reviewable")
    return TradeReviewView(reviewable, skipped = flag("skipped") == true, held = flag("held") == true)
}

/** api.ts `fetchCompletedTrades`: `GET /v1/account/me`.completedTrades when a safe whole number >= 0, else null. */
fun completedTradesOf(raw: JsonElement): Int? {
    val p = ((raw as? JsonObject)?.get("completedTrades") as? JsonPrimitive)?.takeIf { !it.isString } ?: return null
    val d = p.doubleOrNull ?: return null
    if (d.isNaN() || d < 0 || d != Math.floor(d) || d > Int.MAX_VALUE) return null
    return d.toInt()
}

/** @x2f/reputation `FEEDBACK_EVERY`. */
const val FEEDBACK_EVERY = 10

/** @x2f/reputation `shouldAskFeedback`: "How's X2F doing?" after the 1st completed trade and every 10th. */
fun shouldAskFeedback(completedTrades: Int): Boolean =
    completedTrades == 1 || (completedTrades > 0 && completedTrades % FEEDBACK_EVERY == 0)

/** What a finished trade's rating calls (a fake in tests; [asTradeReviewApi] in production). */
interface TradeReviewApi {
    suspend fun view(code: String): TradeReviewView
    suspend fun review(code: String, input: ReviewInput)
    suspend fun skip(code: String)
    /** The trader's completed trades now, read fresh; null when unknown. */
    suspend fun completedTrades(): Int?
    /** `POST /v1/feedback { mood, note }`. */
    suspend fun feedback(mood: String, note: String)
}

fun X2fApiEndpoints.asTradeReviewApi(): TradeReviewApi {
    val api = this
    return object : TradeReviewApi {
        override suspend fun view(code: String) = tradeReviewViewOf(api.reviews.tradeReview(code))
        override suspend fun review(code: String, input: ReviewInput) = api.reviews.review(code, reviewBody(input))
        override suspend fun skip(code: String) = api.reviews.skip(code)
        override suspend fun completedTrades() = completedTradesOf(api.reviews.me())
        override suspend fun feedback(mood: String, note: String) = api.reviews.feedback(mood, note)
    }
}

/**
 * Where the room shows the rating, and what it is read again on. [watch] changes when the room's own re-read changed
 * what decides `reviewable` (web TradeReview `watch`, review 18 Nov m5): the review state is then read again.
 */
data class TradeReviewMount(
    /** The other trader's public Trade Tag. */
    val counterparty: String,
    /** The side being rated: the other trader's role. */
    val rated: String,
    val watch: String,
)

/**
 * The room's rating slot for [trade] (web release/slots.tsx under Released once `released`, and DisputeRuling once
 * the trade has a dispute), or null: nothing is read or shown. The API still decides whether this side may rate.
 * [dispute] is the room's latest read of the dispute (its status, round and ruling outcome, web DisputeRuling's
 * `watch`): an appeal or a later round changes what decides `reviewable`, so it reads the review state again.
 */
fun tradeReviewMountOf(trade: TradeViewDto, dispute: DisputeWatch? = null): TradeReviewMount? {
    if (trade.state != "released" && trade.dispute == null) return null
    val rated = when (trade.role) {
        "buyer" -> "seller"
        "seller" -> "buyer"
        else -> return null
    }
    // web `publicName`: the public Trade Tag only, never the display name.
    val name = trade.counterparty.tradeTag
    val watch = listOf(
        trade.state, trade.dispute?.by.orEmpty(), trade.dispute?.at.orEmpty(),
        dispute?.status.orEmpty(), dispute?.round?.toString().orEmpty(), dispute?.outcome.orEmpty(),
        trade.closedAt.orEmpty(), trade.settling.orEmpty(),
    ).joinToString("|")
    return TradeReviewMount(name, rated, watch)
}

/** What the room last read of the trade's dispute (`GET /v1/trades/:code/dispute`) that decides `reviewable`. */
data class DisputeWatch(val status: String, val round: Int, val outcome: String?)

data class TradeReviewState(
    val mount: TradeReviewMount? = null,
    /** The last review state read (kept on a failed re-read). */
    val view: TradeReviewView? = null,
    /** How the card finished here; null while it has not. */
    val outcome: ReviewOutcome? = null,
    /** Ask "How's X2F doing?" (after a saved rating, and only when [shouldAskFeedback]). */
    val ask: Boolean = false,
    val card: ReviewCardState? = null,
) {
    /** The card shown: mounted, not finished here, and the API says this side may still rate. */
    val shownCard: ReviewCardState?
        get() = if (mount != null && outcome == null && view?.reviewable == true) card else null

    /** "Rating saved" shows in the card's place (a star or Neutral rating went through). */
    val saved: Boolean get() = mount != null && (outcome == ReviewOutcome.Rated || outcome == ReviewOutcome.Neutral)
}

/**
 * TradeReview.tsx as a state holder for one trade. Nothing shows while it loads, when a read fails (the rate-first
 * gate still asks before the next trade), or once this side is done. After a star or Neutral rating: "Rating saved",
 * then "How's X2F doing?" when [shouldAskFeedback] says so for the completed trades read after the save. After Skip
 * review: nothing. A 409 `review-exists` / `not-reviewable`: nothing was saved, so the neutral line, no feedback, and
 * the review state is read again; read again as reviewable, a fresh card shows.
 */
class TradeReviewFlow(
    private val code: String,
    private val api: TradeReviewApi,
    parent: CoroutineScope,
) : ReviewCardActions {
    private val scope = CoroutineScope(parent.coroutineContext + Job(parent.coroutineContext[Job]))
    private val _state = MutableStateFlow(TradeReviewState())
    val state: StateFlow<TradeReviewState> = _state.asStateFlow()

    /** The card's follow-up, shown only while [TradeReviewState.ask]. */
    val feedback = FeedbackFlow(api::feedback, scope)

    private var watched: String? = null
    private var readJob: Job? = null

    /** The room's slot now: null hides it (nothing read); a new [TradeReviewMount.watch] reads the review state again. */
    fun mount(m: TradeReviewMount?) {
        _state.update { it.copy(mount = m) }
        if (m == null) {
            readJob?.cancel()
            watched = null
            return
        }
        if (m.watch != watched) {
            watched = m.watch
            read()
        }
    }

    /** One read at a time: a newer one replaces one in flight (web: the effect's abort). A failed read keeps what was shown. */
    private fun read() {
        readJob?.cancel()
        readJob = scope.launch {
            val v = try {
                api.view(code)
            } catch (e: CancellationException) {
                throw e
            } catch (_: Exception) {
                return@launch
            }
            _state.update { s ->
                val m = s.mount ?: return@update s
                // Read again after Gone (or a changed watch): reviewable here, so the card comes back, fresh.
                val outcome = if (v.reviewable && s.outcome == ReviewOutcome.Gone) null else s.outcome
                val card = if (v.reviewable && outcome == null) {
                    s.card?.takeIf { it.rated == m.rated && it.counterparty == m.counterparty } ?: ReviewCardState(code, m.counterparty, m.rated)
                } else {
                    s.card
                }
                s.copy(view = v, outcome = outcome, card = card)
            }
        }
    }

    private fun editCard(f: (ReviewCardState) -> ReviewCardState) {
        _state.update { s -> s.shownCard?.let { s.copy(card = f(it)) } ?: s }
    }

    override fun setStars(n: Int) = editCard { it.withStars(n) }

    override fun togglePhrase(p: String) = editCard { it.toggled(p) }

    override fun setNote(text: String) = editCard { it.withNote(text) }

    override fun submit() = send(ReviewOutcome.Rated) { c -> c.ratedInput()?.let { input -> suspend { api.review(code, input) } } }

    override fun neutral() = send(ReviewOutcome.Neutral) { suspend { api.review(code, ReviewInput.Neutral) } }

    override fun skipCard() = send(ReviewOutcome.Skipped) { suspend { api.skip(code) } }

    /**
     * ReviewCard `send`: only from the shown card, one call at a time (the busy mark is taken atomically). [callOf] gives
     * the call for that card, or null when the card cannot send it (Submit without a star).
     */
    private fun send(outcome: ReviewOutcome, callOf: (ReviewCardState) -> (suspend () -> Unit)?) {
        var call: (suspend () -> Unit)? = null
        _state.update { s ->
            call = null
            val c = s.shownCard
            if (c == null || c.busy) return@update s
            val made = callOf(c) ?: return@update s
            call = made
            s.copy(card = c.copy(busy = true, error = null))
        }
        val go = call ?: return
        scope.launch {
            try {
                go()
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                if (nothingToRate(e)) {
                    finished(ReviewOutcome.Gone)
                    return@launch
                }
                _state.update { s -> s.card?.let { s.copy(card = it.copy(busy = false, error = reviewErrorWords(e))) } ?: s }
                return@launch
            }
            finished(outcome)
        }
    }

    private fun finished(o: ReviewOutcome) {
        // Gone drops the card: a later reviewable read shows a fresh one (web: the card is mounted anew).
        _state.update { it.copy(outcome = o, card = if (o == ReviewOutcome.Gone) null else it.card?.copy(busy = false)) }
        when (o) {
            ReviewOutcome.Gone -> read()
            ReviewOutcome.Rated, ReviewOutcome.Neutral -> scope.launch {
                // Never before the rating is saved; the count is read fresh (it was read before this trade completed).
                val n = try {
                    api.completedTrades()
                } catch (e: CancellationException) {
                    throw e
                } catch (_: Exception) {
                    null
                }
                if (n != null && shouldAskFeedback(n)) _state.update { it.copy(ask = true) }
            }
            ReviewOutcome.Skipped -> Unit
        }
    }

    /** The room closed: nothing in flight lands. */
    fun close() {
        scope.cancel()
    }
}

// ── "How's X2F doing?" (FeedbackCard.tsx) ───────────────────────────────

/** FeedbackCard.tsx `FEEDBACK_NOTE_MAX` (the API's apps/api/src/feedback/mood.ts). */
const val FEEDBACK_NOTE_MAX = 500

/** FeedbackCard.tsx `FEEDBACK_HIDDEN`: the characters the API refuses in a note (apps/api/src/feedback/form.ts HIDDEN). */
val FEEDBACK_HIDDEN = Regex("(?![\\n\\t\\u200c\\u200d])[\\p{Cc}\\p{Cf}]")

/** api.ts `Mood`, in the card's order. */
enum class Mood(val wire: String, val label: String) {
    GREAT("great", "Great"),
    OK("ok", "OK"),
    NEEDS_WORK("needs-work", "Needs work"),
}

/** review/copy.ts `FEEDBACK_COPY`. */
object FeedbackCopy {
    const val HEADING = "How's X2F doing?"
    const val SUB = "Optional. Your feedback helps shape this community."
    const val MOODS_LABEL = "How was X2F this time"
    const val NOTE = "Anything we could do better?"
    const val NOTE_PLACEHOLDER = "Ideas, bugs, payment methods you want…"
    const val PRIVACY = "Sent without your username or trade details."
    const val SEND = "Send feedback"
    const val LATER = "Not now"
    const val SENT = "Thanks. Your feedback was sent."
    const val FAILED = "Your feedback could not be sent."
    const val HIDDEN = "The note has a hidden character. Remove it, then send again."
    const val RETRY = "Try again"
}

enum class FeedbackPhase { Open, Sending, Sent, Closed }

data class FeedbackState(
    val mood: Mood? = null,
    val note: String = "",
    val phase: FeedbackPhase = FeedbackPhase.Open,
    val error: String? = null,
) {
    val canSend: Boolean get() = mood != null && phase == FeedbackPhase.Open
    val sendLabel: String get() = if (error == null) FeedbackCopy.SEND else FeedbackCopy.RETRY
}

/**
 * FeedbackCard.tsx: Great / OK / Needs work, an optional note, Send feedback and Not now. The body is exactly
 * `{ mood, note }` (the card is given nothing about the trade). A failed send keeps the card, with what was picked,
 * and says so; a 400 for a note holding a hidden character says what to fix.
 */
class FeedbackFlow(private val send: suspend (mood: String, note: String) -> Unit, private val scope: CoroutineScope) {
    private val _state = MutableStateFlow(FeedbackState())
    val state: StateFlow<FeedbackState> = _state.asStateFlow()

    fun setMood(m: Mood) = _state.update { if (it.phase == FeedbackPhase.Open) it.copy(mood = m) else it }

    fun setNote(text: String) = _state.update { if (it.phase == FeedbackPhase.Open) it.copy(note = text.take(FEEDBACK_NOTE_MAX)) else it }

    /** Not now: the card closes. */
    fun later() = _state.update { it.copy(phase = FeedbackPhase.Closed) }

    fun submit() {
        var picked: FeedbackState? = null
        _state.update { s ->
            picked = null
            if (!s.canSend) return@update s
            picked = s
            s.copy(phase = FeedbackPhase.Sending, error = null)
        }
        val s = picked ?: return
        val mood = s.mood ?: return
        val line = s.note.trim()
        scope.launch {
            try {
                send(mood.wire, line)
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                val hidden = e is X2fApiException && e.status == 400 && FEEDBACK_HIDDEN.containsMatchIn(line)
                _state.update { it.copy(phase = FeedbackPhase.Open, error = if (hidden) FeedbackCopy.HIDDEN else FeedbackCopy.FAILED) }
                return@launch
            }
            _state.update { it.copy(phase = FeedbackPhase.Sent) }
        }
    }
}
