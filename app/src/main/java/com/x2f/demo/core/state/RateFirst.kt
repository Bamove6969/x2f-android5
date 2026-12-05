package com.x2f.demo.core.state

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
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import kotlinx.serialization.json.putJsonArray

/*
 * The rate-first gate (web screens/review/RateFirstSheet.tsx `RateFirst`, ReviewCard.tsx, api.ts,
 * usePendingReviews.tsx; Plan 5 Task 6, spec 5.1): when a take meets 409 `review-pending`, the sheet shows
 * the rating card for the oldest trade the gate counts, one at a time, and says once the list is empty how
 * it emptied ([RateFirstCleared]), so the quote decides whether to take again.
 */

/** @x2f/reputation `STAR_MAX`. */
const val STAR_MAX = 5

/** @x2f/reputation `REVIEW_NOTE_MAX`: the one-line note's most characters. */
const val REVIEW_NOTE_MAX = 120

/** @x2f/reputation `GOOD_PHRASES(rated)` (P5-A7: "Fast payment" rating a buyer, "Fast release" rating a seller). */
fun goodPhrases(rated: String): List<String> =
    listOf(if (rated == "buyer") "Fast payment" else "Fast release", "Friendly", "Clear instructions", "Would trade again")

/** @x2f/reputation `BAD_PHRASES`. */
val BAD_PHRASES: List<String> = listOf("Slow", "Went quiet", "Asked for ID", "Payment didn’t match")

/** review/copy.ts `REVIEW_COPY` (the lines the rating card and the sheet show). */
object ReviewCopy {
    const val SHOWN = "Shown on their profile as soon as you submit it."
    const val NOTE = "One-line note (optional)"
    const val NOTE_PLACEHOLDER = "Smooth trade, would do again"
    const val SUBMIT = "Submit rating"
    const val NEUTRAL = "Neutral, skip details"
    const val SKIP = "Skip review"
    const val PERSONAL_DETAILS = "Remove personal details from the note."
    const val FAILED = "That did not work. Try again."
    const val RETRY = "Try again"
    const val STARS_LABEL = "Stars"
    const val PHRASES_LABEL = "What stood out"
    /** Review m2: a 409 review-exists or not-reviewable; nothing was saved by this tap. */
    const val GONE = "There is nothing left to rate on this trade."
    const val SAVED_LABEL = "Rating saved"
    fun saved(name: String): String = "Rating saved. $name can see it now."
    fun title(name: String): String = "How was trading with $name?"
    fun rateLabel(name: String): String = "Rate $name"
    fun star(n: Int): String = "$n ${if (n == 1) "star" else "stars"}"
}

/** api.ts `PendingReview`: a trade this trader must rate or skip first. */
data class PendingReview(val code: String, val counterparty: String, val reviewableSince: String?)

/** api.ts `fetchPendingReviews`'s filter: entries with a string code and counterparty; anything else is dropped. */
fun pendingReviewsOf(raw: JsonElement): List<PendingReview> {
    val list = ((raw as? JsonObject)?.get("trades") as? JsonArray).orEmpty()
    return list.mapNotNull { e ->
        val o = e as? JsonObject ?: return@mapNotNull null
        fun str(k: String) = (o[k] as? JsonPrimitive)?.takeIf { it.isString }?.content
        val code = str("code") ?: return@mapNotNull null
        val who = str("counterparty") ?: return@mapNotNull null
        PendingReview(code, who, str("reviewableSince"))
    }
}

/** api.ts `fetchRatedSide`: the side this trader rates (the other trader's role) from the trade view's `role`. */
fun ratedSideOf(raw: JsonElement): String? = when (((raw as? JsonObject)?.get("role") as? JsonPrimitive)?.takeIf { it.isString }?.content) {
    "buyer" -> "seller"
    "seller" -> "buyer"
    else -> null
}

/** api.ts `nothingToRate`: 409 `review-exists` or `not-reviewable` (done elsewhere, or not a rated trade). */
fun nothingToRate(e: Throwable): Boolean =
    e is X2fApiException && e.status == 409 && (e.error.code == "review-exists" || e.error.code == "not-reviewable")

/** @x2f/reputation `ReviewInput`: `{neutral:true}`, or stars with the phrases in the board's order and the note. */
sealed interface ReviewInput {
    data object Neutral : ReviewInput
    data class Rated(val stars: Int, val phrases: List<String>, val note: String?) : ReviewInput
}

/** The body sent for [input] (ReviewCard.tsx: `tradeBadges: []`, the note only when not blank). */
fun reviewBody(input: ReviewInput): JsonObject = when (input) {
    ReviewInput.Neutral -> buildJsonObject { put("neutral", true) }
    is ReviewInput.Rated -> buildJsonObject {
        put("neutral", false)
        put("stars", input.stars)
        putJsonArray("phrases") { input.phrases.forEach { add(JsonPrimitive(it)) } }
        putJsonArray("tradeBadges") {}
        if (input.note != null) put("note", input.note)
    }
}

/** What the rate-first sheet calls (a fake in tests; [asReviewApi] in production). */
interface ReviewApi {
    suspend fun pending(): List<PendingReview>
    suspend fun ratedSide(code: String): String?
    suspend fun review(code: String, input: ReviewInput)
    suspend fun skip(code: String)
}

fun X2fApiEndpoints.asReviewApi(): ReviewApi {
    val api = this
    return object : ReviewApi {
        override suspend fun pending() = pendingReviewsOf(api.reviews.pending())
        override suspend fun ratedSide(code: String) = ratedSideOf(api.reviews.tradeView(code))
        override suspend fun review(code: String, input: ReviewInput) = api.reviews.review(code, reviewBody(input))
        override suspend fun skip(code: String) = api.reviews.skip(code)
    }
}

/** No review API (a quote made without one): every read fails, so the sheet offers Try again. */
object NoReviews : ReviewApi {
    override suspend fun pending(): List<PendingReview> = error("no review api")
    override suspend fun ratedSide(code: String): String? = error("no review api")
    override suspend fun review(code: String, input: ReviewInput) = error("no review api")
    override suspend fun skip(code: String) = error("no review api")
}

/**
 * RateFirstSheet.tsx `RateFirstCleared`: [Rated] once at least one trade got a star or Neutral rating here;
 * [Skipped] when it emptied by Skip review alone (or by trades done elsewhere); [Empty] when it was empty from
 * the start. The quote takes again by itself only after [Rated].
 */
enum class RateFirstCleared { Rated, Skipped, Empty }

/** ReviewCard.tsx `ReviewOutcome`: [Gone] is a 409 nothing-to-rate (nothing saved by this tap). */
enum class ReviewOutcome { Rated, Neutral, Skipped, Gone }

/** usePendingReviews.tsx `PendingState`. */
sealed interface PendingLoad {
    data object Loading : PendingLoad
    data class Ready(val trades: List<PendingReview>) : PendingLoad
    data object Error : PendingLoad
}

/** One rating card (ReviewCard.tsx's own state), for the trade [code]. */
data class ReviewCardState(
    val code: String,
    val counterparty: String,
    /** The side being rated (the other trader's role). */
    val rated: String,
    val stars: Int? = null,
    val picked: Set<String> = emptySet(),
    val note: String = "",
    val busy: Boolean = false,
    val error: String? = null,
) {
    /** ReviewCard.tsx `phrases`: the good ones for [rated], then the bad ones (board order). */
    val phrases: List<String> get() = goodPhrases(rated) + BAD_PHRASES
    val canSubmit: Boolean get() = stars != null && !busy

    fun withStars(n: Int): ReviewCardState = copy(stars = n.coerceIn(1, STAR_MAX))

    /** A phrase of this card's side toggled; any other phrase changes nothing. */
    fun toggled(p: String): ReviewCardState = if (p !in phrases) this else copy(picked = if (p in picked) picked - p else picked + p)

    /** One line (P5-A6): a pasted line break becomes a space; at most [REVIEW_NOTE_MAX] characters. */
    fun withNote(text: String): ReviewCardState = copy(note = text.replace(Regex("[\\r\\n]+"), " ").take(REVIEW_NOTE_MAX))

    /** Submit rating's body: the stars, the phrases in the board's order, the trimmed note when not blank; null without a star. */
    fun ratedInput(): ReviewInput.Rated? = stars?.let { n -> ReviewInput.Rated(n, phrases.filter { it in picked }, note.trim().ifEmpty { null }) }
}

/** ReviewCard `send`'s refusal line: the server's personal-details check, else the plain failure. */
fun reviewErrorWords(e: Throwable): String =
    if (e is X2fApiException && e.error.code == "note-personal-details") ReviewCopy.PERSONAL_DETAILS else ReviewCopy.FAILED

/** What the rating card's controls call (the rate-first sheet's flow and a finished trade's [TradeReviewFlow]). */
interface ReviewCardActions {
    fun setStars(n: Int)
    fun togglePhrase(p: String)
    fun setNote(text: String)
    /** Submit rating. */
    fun submit()
    /** Neutral, skip details: `{neutral:true}` and nothing else. */
    fun neutral()
    /** Skip review on the card. */
    fun skipCard()
}

data class RateFirstState(
    val pending: PendingLoad = PendingLoad.Loading,
    /** The side read for a trade code (null side: the read failed). */
    val rated: Pair<String, String?>? = null,
    val skipping: Boolean = false,
    /** The card for the trade shown now, or null. */
    val card: ReviewCardState? = null,
) {
    val current: PendingReview? get() = (pending as? PendingLoad.Ready)?.trades?.firstOrNull()

    /** RATE_FIRST.count shows while more than one trade waits. */
    val count: Int get() = (pending as? PendingLoad.Ready)?.trades?.size ?: 0

    /** RateFirst's `failed`: the list could not be read, or the current trade's side could not. */
    val failed: Boolean get() = pending == PendingLoad.Error || (current != null && rated?.first == current?.code && rated?.second == null)
}

/**
 * RateFirstSheet.tsx `RateFirst`, as a state holder: opened once per sheet, it reads the pending list, then the
 * side for the oldest trade, and shows its card. [onCleared] is called once, when the list reads empty, with
 * how it emptied. [close] cancels everything in flight (the sheet was closed).
 */
class RateFirstFlow(
    private val api: ReviewApi,
    parent: CoroutineScope,
    private val onCleared: (RateFirstCleared) -> Unit,
) : ReviewCardActions {
    private val scope = CoroutineScope(parent.coroutineContext + Job(parent.coroutineContext[Job]))
    private val _state = MutableStateFlow(RateFirstState())
    val state: StateFlow<RateFirstState> = _state.asStateFlow()

    /** What was done here: `empty` retries nothing, so a gate with nothing on the list never loops. */
    private var did = RateFirstCleared.Empty
    private var cleared = false
    private var loadJob: Job? = null

    /** Reads the list for the first time (after the quote holds this sheet, so a quick answer finds it there). */
    fun start() = reload()

    /** usePendingReviews `reload`: reads the list again (after a rating, or Try again), then the side. */
    fun reload() {
        loadJob?.cancel()
        _state.update { it.copy(pending = PendingLoad.Loading) }
        loadJob = scope.launch {
            val list = try {
                PendingLoad.Ready(api.pending())
            } catch (e: CancellationException) {
                throw e
            } catch (_: Exception) {
                PendingLoad.Error
            }
            _state.update { it.copy(pending = list) }
            if (list is PendingLoad.Ready && list.trades.isEmpty()) {
                if (!cleared) {
                    cleared = true
                    onCleared(did)
                }
                return@launch
            }
            val current = (list as? PendingLoad.Ready)?.trades?.firstOrNull() ?: return@launch
            // Read again on every fresh pending list (a Try again after a failed read included).
            val side = try {
                api.ratedSide(current.code)
            } catch (e: CancellationException) {
                throw e
            } catch (_: Exception) {
                null
            }
            _state.update { s ->
                // The card is keyed by the trade: a new trade gets a fresh card, the same one keeps what was typed.
                val card = when {
                    side == null -> null
                    s.card?.code == current.code && s.card.rated == side -> s.card.copy(busy = false)
                    else -> ReviewCardState(current.code, current.counterparty, side)
                }
                s.copy(rated = current.code to side, card = card)
            }
        }
    }

    /** RateFirst `finished`. */
    private fun finished(o: ReviewOutcome) {
        if (o == ReviewOutcome.Rated || o == ReviewOutcome.Neutral) {
            did = RateFirstCleared.Rated
        } else if (did == RateFirstCleared.Empty) {
            did = RateFirstCleared.Skipped
        }
        reload()
    }

    /** The card shown: the trade the side was read for, while it is still the oldest on the list. */
    fun shownCard(s: RateFirstState = _state.value): ReviewCardState? {
        val current = s.current ?: return null
        return s.card?.takeIf { it.code == current.code && s.rated?.first == current.code && s.rated.second != null }
    }

    override fun setStars(n: Int) = editCard { it.withStars(n) }

    override fun togglePhrase(p: String) = editCard { it.toggled(p) }

    override fun setNote(text: String) = editCard { it.withNote(text) }

    private fun editCard(f: (ReviewCardState) -> ReviewCardState) {
        _state.update { s -> s.card?.let { s.copy(card = f(it)) } ?: s }
    }

    /** Submit rating: the stars, the phrases in the board's order, the trimmed note when not blank. */
    override fun submit() {
        val c = shownCard() ?: return
        val input = c.ratedInput() ?: return
        send(c, ReviewOutcome.Rated) { api.review(c.code, input) }
    }

    override fun neutral() {
        val c = shownCard() ?: return
        send(c, ReviewOutcome.Neutral) { api.review(c.code, ReviewInput.Neutral) }
    }

    override fun skipCard() {
        val c = shownCard() ?: return
        send(c, ReviewOutcome.Skipped) { api.skip(c.code) }
    }

    /** ReviewCard `send`: one call at a time; a 409 nothing-to-rate finishes as [ReviewOutcome.Gone]. */
    private fun send(c: ReviewCardState, outcome: ReviewOutcome, call: suspend () -> Unit) {
        if (c.busy) return
        editCard { it.copy(busy = true, error = null) }
        scope.launch {
            try {
                call()
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                if (nothingToRate(e)) {
                    finished(ReviewOutcome.Gone)
                    return@launch
                }
                editCard { it.copy(busy = false, error = reviewErrorWords(e)) }
                return@launch
            }
            finished(outcome)
        }
    }

    /** Skip review beside Try again, when the side could not be read (review m3: a skip needs no side). */
    fun skipFailed() {
        val s = _state.value
        val code = s.current?.code ?: return
        if (s.skipping) return
        _state.update { it.copy(skipping = true) }
        scope.launch {
            try {
                api.skip(code)
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                _state.update { it.copy(skipping = false) }
                // Done elsewhere meanwhile: the list read again shows what is left.
                if (nothingToRate(e)) finished(ReviewOutcome.Gone)
                return@launch
            }
            _state.update { it.copy(skipping = false) }
            finished(ReviewOutcome.Skipped)
        }
    }

    /** The sheet closed: nothing in flight lands. */
    fun close() {
        scope.cancel()
    }
}
