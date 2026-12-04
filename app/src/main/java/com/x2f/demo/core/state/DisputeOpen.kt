package com.x2f.demo.core.state

import com.x2f.demo.core.network.DisputeViewDto
import com.x2f.demo.core.network.OpenDisputeRequest
import com.x2f.demo.core.network.TradeDisputeMarkDto
import com.x2f.demo.core.network.TradeViewDto
import com.x2f.demo.core.network.X2fApiEndpoints
import com.x2f.demo.core.network.X2fApiException
import kotlinx.coroutines.CancellationException
import kotlinx.serialization.json.JsonObject
import java.time.Instant
import java.time.ZoneOffset
import java.time.format.DateTimeFormatter
import java.util.Locale

/**
 * Opening a dispute from the live room: Bamove6969/X2F apps/web/src/screens/dispute/rules.ts (the reasons, when a
 * dispute may be opened, the waits in words), DisputeEntry.tsx / trade/DisputeLocked.tsx (the room's entry), and
 * dispute/api.ts `openDispute` (the 400 `grant-required` retry with this trader's signed chat-key grant) and
 * `refusalText`. Every "now" here is the server's clock ([ServerClock]), never the device's alone (web Review
 * Focus 3). The API decides; these rules only keep the screen from sending what it would refuse.
 *
 * Copy is the web's, word for word; lines the web marks COPY-UNSIGNED are marked here too.
 */
object DisputeOpenRules {
    /** web rules.ts NOTE_MAX: the note to the moderator, at most this many characters. */
    const val NOTE_MAX = 1000

    /** @x2f/trade TIMERS.disputeAfterRefundHours (owner 2 Dec 2026; was 48 hours, before that 90 days). */
    const val DISPUTE_AFTER_REFUND_HOURS = 72L

    /** web DisputeScreen.tsx DEVICE_WAIT_MS: how long the buyer's paid form waits for this device's escrow record. */
    const val DEVICE_WAIT_MS = 3_000L

    /** web DisputeScreen / DisputeLocked: the screens re-render this often so a wait turns into "open" on time. */
    const val TICK_MS = 15_000L

    private const val HOUR_MS = 60L * 60_000

    /** The buyer's reasons, from the DisputeOpen board (id, label). */
    val BUYER_REASONS: List<Pair<String, String>> = listOf(
        "paid" to "I paid, but the seller hasn't released",
        "silent" to "The seller isn't replying",
        "terms" to "The seller asked for more money or a different payment",
        "other" to "Something else",
    )

    /** The seller's reasons, from Plan 4 A8 (no board). COPY-UNSIGNED */
    val SELLER_REASONS: List<Pair<String, String>> = listOf(
        "paid" to "I haven't received the payment",
        "silent" to "The buyer isn't replying",
        "terms" to "The buyer asked for something outside the terms",
        "other" to "Something else",
    )

    fun reasonsFor(role: String): List<Pair<String, String>> = if (role == "buyer") BUYER_REASONS else SELLER_REASONS

    /** Owner Q38 via design: the line under the hourglass, and on DisputeOpen before filing. COPY-UNSIGNED */
    const val HOURGLASS_LINE = "A moderator steps in within 24 h at the most. Usually it's much sooner."

    /** Owner rule 28 Nov: moderators require video evidence. A build without proof upload shows [VIDEO_KEEP_ON_DEVICE]. COPY-UNSIGNED */
    const val VIDEO_TITLE = "Video evidence is required"
    const val VIDEO_BODY = "Moderators need a video, not only photos or screenshots. Record your screen while you open your bank or payment app and show the payment, or show that it didn't arrive. Photos and screenshots alone can be faked."
    const val VIDEO_KEEP_ON_DEVICE = "Keep the recording on your device until the dispute closes."

    /** What the room shows for a dispute now: open it, wait (why, and until when), go to it, or nothing. */
    sealed interface Entry {
        data object Open : Entry
        data class Wait(val text: String, val untilMs: Long) : Entry
        data object Opened : Entry
        data object None : Entry
    }

    /**
     * web rules.ts `disputeEntry`, mirroring the state machine's `open-dispute` rules:
     * - securing or secured: the seller only (the buyer can cancel instead until "I've paid");
     * - paid: either side only from confirmBy, the payment method's full wait from "I've paid";
     * - settling: either side once the signing window has passed; the buyer at once while the seller's cancel refund
     *   settles (`auto-refund`);
     * - refunded: the buyer, until 72 hours after the refund, never for a cancel's own refund.
     */
    fun entry(t: TradeViewDto, nowMs: Long): Entry {
        if (t.state == "disputed") return Entry.Opened
        return when (t.state) {
            "securing", "secured" -> if (t.role == "buyer") Entry.None else Entry.Open
            "paid" -> {
                val by = ms(t.confirmBy)
                if (ms(t.paidAt) == null || by == null) return Entry.None
                if (nowMs >= by) return Entry.Open
                val window = waitInWords(t.confirmWindowMin)
                Entry.Wait(
                    text = if (t.role == "seller") {
                        // COPY-UNSIGNED (owner p9-4: the other side waits the method's full time too).
                        "You can open a dispute if the payment hasn't arrived within $window of the buyer marking it paid."
                    } else {
                        "You can open a dispute if the seller hasn't confirmed within $window of your payment."
                    },
                    untilMs = by,
                )
            }
            "settling" -> {
                if (t.role == "buyer" && t.settling == "auto-refund") return Entry.Open
                val by = ms(t.settleBy)
                if (by != null && nowMs > by) Entry.Open else Entry.None
            }
            "refunded" -> {
                // One dispute per trade: a refund that was already disputed offers none again.
                if (t.dispute != null) return Entry.Opened
                if (isCancelRefund(t.settling, t.dispute, t.paidAt)) return Entry.None
                val closed = ms(t.closedAt)
                if (t.role != "buyer" || closed == null) return Entry.None
                if (nowMs <= closed + DISPUTE_AFTER_REFUND_HOURS * HOUR_MS) Entry.Open else Entry.None
            }
            else -> Entry.None
        }
    }

    /**
     * web rules.ts `isCancelRefund`: the refund came from a cancel (the buyer's, or both sides'), with no dispute and
     * before "I've paid". A cancel itself can't be disputed (owner 2026-10-29, question 4).
     */
    fun isCancelRefund(settling: String?, dispute: TradeDisputeMarkDto?, paidAt: String?): Boolean =
        dispute == null && paidAt == null && (settling == "buyer-cancel" || settling == "mutual-cancel")

    /** web rules.ts `waitInWords`: "90 minutes", "3 hours", "2 days". Whole days from 2 days, whole hours from 2 hours. */
    fun waitInWords(min: Int): String {
        val day = 24 * 60
        return when {
            min >= 2 * day && min % day == 0 -> "${min / day} days"
            min >= 120 && min % 60 == 0 -> "${min / 60} hours"
            min == 1 -> "1 minute"
            else -> "$min minutes"
        }
    }

    /**
     * web trade/DisputeLocked.tsx: "Available from 15:35 UTC · in 88 min" (UTC for every viewer; a wait that ends on
     * another day names the date: "4 Dec 2026, 15:35 UTC").
     */
    fun lockedLine(untilMs: Long, nowMs: Long): String {
        val full = formatDateTime(untilMs)
        val day = formatDate(untilMs)
        val whenText = if (day == formatDate(nowMs)) full.substring(full.indexOf(", ") + 2) else full
        return "Available from $whenText · ${waitLeft(untilMs - nowMs)}"
    }

    /** DisputeLocked `waitLeft`: "in 88 min" up to two hours, then "in 23 h" (whole hours down). */
    fun waitLeft(msLeft: Long): String {
        val min = maxOf(1L, (maxOf(0L, msLeft) + 59_999) / 60_000)
        return if (min < 120) "in $min min" else "in ${min / 60} h"
    }

    /**
     * web api.ts `refusalText`: the line for a refused open (codes from the API), and for this device's own refusals
     * before anything is sent (the view model's checks; no web words for those, COPY-UNSIGNED). COPY-UNSIGNED
     */
    fun refusalText(code: String?): String = when (code) {
        "too-early" -> "It's too early to open a dispute on this trade."
        "too-late" -> "The time for this has passed."
        "dispute-exists" -> "A dispute is already open on this trade."
        "wrong-state", "wrong-party" -> "This trade can't take that right now."
        // The trade no longer allows a dispute now, by the server's clock (as the API would answer).
        "dispute-not-open" -> "This trade can't take that right now."
        "bad-reason" -> "Pick what went wrong."
        "note-too-long" -> "Keep the note to $NOTE_MAX characters."
        // web DisputeScreen: "This trade couldn't be loaded."
        "not-loaded" -> "This trade couldn't be loaded. Try again in a moment."
        "busy" -> "Another step on this trade is still running. Try again when it's done."
        // This device holds no chat session yet, so it cannot grant the chat key to the moderator.
        GRANT_CHAT_NOT_READY -> "The trade chat isn't ready on this device yet. Open the chat, then try again."
        // This device could not make the grant for another reason (a chat security problem, a purged chat, a refused
        // attestation). The API's own `grant-required` (a retry that already carried a grant) falls to the default.
        GRANT_UNAVAILABLE -> "Your device couldn't share the trade chat with the moderator. Try again in a moment."
        else -> "Something went wrong. Try again in a moment."
    }

    /** The DisputeOpen lead: what the moderator decides. [amountAtomic] as in the view. */
    fun lead(t: TradeViewDto): String = if (t.state == "refunded") {
        "A moderator looks at what happened and decides what the seller must do. The escrow was already refunded." // COPY-UNSIGNED
    } else {
        "A moderator looks at what happened and decides where the ${xmrInText(t.amountAtomic)} XMR goes. It stays locked in escrow until then."
    }

    /**
     * A refunded trade whose 72-hour dispute window has closed for its buyer (by the server's clock): the open is
     * refused as the API would refuse it, `too-late` ("The time for this has passed."), not as a trade that can't.
     */
    fun refundWindowClosed(t: TradeViewDto, nowMs: Long): Boolean {
        if (t.state != "refunded" || t.role != "buyer" || t.dispute != null || isCancelRefund(t.settling, t.dispute, t.paidAt)) return false
        val closed = ms(t.closedAt) ?: return false
        return nowMs > closed + DISPUTE_AFTER_REFUND_HOURS * HOUR_MS
    }

    /** DisputeOpen's flag: the buyer of a paid trade whose seller's confirm window ran out (server time). */
    fun sellerTimedOut(t: TradeViewDto, nowMs: Long): Boolean {
        if (t.state != "paid" || t.role != "buyer" || entry(t, nowMs) != Entry.Open) return false
        val by = ms(t.confirmBy) ?: return false
        return nowMs >= by
    }

    /** The note's placeholder. The seller's is COPY-UNSIGNED. */
    fun notePlaceholder(role: String): String =
        if (role == "buyer") "When you paid, from which account, and anything the seller said" else "What you checked, and anything the buyer said"

    /** rules.ts `xmrInText`: 6 places, trailing zeros kept, cut (never rounded up). */
    fun xmrInText(atomic: String): String {
        val a = atomic.toBigIntegerOrNull() ?: return atomic
        return formatXmr(a)
    }

    internal fun ms(iso: String?): Long? = iso?.let { runCatching { Instant.parse(it).toEpochMilli() }.getOrNull() }

    private val MONTHS = listOf("Jan", "Feb", "Mar", "Apr", "May", "Jun", "Jul", "Aug", "Sep", "Oct", "Nov", "Dec")

    /** @x2f/core formatDate: "6 Nov 2026" (UTC). */
    fun formatDate(at: Long): String {
        val d = Instant.ofEpochMilli(at).atOffset(ZoneOffset.UTC)
        return "${d.dayOfMonth} ${MONTHS[d.monthValue - 1]} ${d.year}"
    }

    /** @x2f/core formatDateTime: "6 Nov 2026, 15:00 UTC". */
    fun formatDateTime(at: Long): String =
        "${formatDate(at)}, ${DateTimeFormatter.ofPattern("HH:mm", Locale.US).withZone(ZoneOffset.UTC).format(Instant.ofEpochMilli(at))} UTC"
}

/**
 * web api/client.ts `serverClock`: [serverNowIso] is the server's time as it sent a response; the clock adds the device
 * time elapsed since. Deadlines and what buttons allow use this, never the device clock alone. Null when the server's
 * time is unreadable (the web throws; nothing time-bound is then offered).
 */
class ServerClock private constructor(private val offsetMs: Long, private val deviceNow: () -> Long) {
    fun now(): Long = deviceNow() + offsetMs

    companion object {
        fun of(serverNowIso: String, deviceNow: () -> Long): ServerClock? {
            val server = DisputeOpenRules.ms(serverNowIso) ?: return null
            return ServerClock(server - deviceNow(), deviceNow)
        }
    }
}

/** `POST /v1/trades/:code/dispute` (a seam: tests pass a fake). */
fun interface DisputeOpenCall {
    suspend fun open(code: String, body: OpenDisputeRequest): DisputeViewDto
}

fun X2fApiEndpoints.asDisputeOpenCall(): DisputeOpenCall = DisputeOpenCall { code, body -> disputes.open(code, body) }

/** The open could not be sent as the API asked: [code] is the reason (as an API error code). */
class DisputeOpenRefused(val code: String) : Exception(code, null, false, false)

/**
 * web dispute/api.ts `openDispute`: opens the dispute. Once the trade's chat has a key, the API needs this trader's
 * signed grant of it to the moderator (400 `grant-required`); the grant is made on this device ([grant], the chat
 * codec's, over the attested participants) and the request is sent once more with it. A chat with no key needs none.
 * Any other refusal is thrown as it came ([X2fApiException]), the retry's own `grant-required` too. This device's own
 * refusals are [DisputeOpenRefused]: [GRANT_CHAT_NOT_READY] while the chat has no session here
 * ([LiveChatUnavailableException] `not-ready`), [GRANT_UNAVAILABLE] for no grant maker or any other failure to make it.
 *
 * [disputeAt] is the device's time (web `new Date().toISOString()`), with milliseconds.
 */
suspend fun openDispute(
    call: DisputeOpenCall,
    code: String,
    reason: String,
    note: String,
    chatOf: suspend () -> String,
    grant: (suspend (chat: String, disputeAt: String) -> JsonObject)?,
    disputeAt: () -> String,
): DisputeViewDto {
    try {
        return call.open(code, OpenDisputeRequest(reason, note))
    } catch (e: X2fApiException) {
        if (e.status != 400 || e.error.code != GRANT_REQUIRED) throw e
    }
    val make = grant ?: throw DisputeOpenRefused(GRANT_UNAVAILABLE)
    val chat = chatOf()
    val g = try {
        make(chat, disputeAt())
    } catch (e: CancellationException) {
        throw e
    } catch (e: LiveChatUnavailableException) {
        throw DisputeOpenRefused(if (e.reason == GRANT_NOT_READY) GRANT_CHAT_NOT_READY else GRANT_UNAVAILABLE)
    } catch (_: Exception) {
        throw DisputeOpenRefused(GRANT_UNAVAILABLE)
    }
    return call.open(code, OpenDisputeRequest(reason, note, g))
}

/** The API's code for a dispute that needs this trader's chat-key grant. */
const val GRANT_REQUIRED = "grant-required"

/** This device's refusal while the trade chat has no session here (the grant cannot be made yet). */
const val GRANT_CHAT_NOT_READY = "grant-chat-not-ready"

/** This device's refusal when it cannot make the grant for any other reason. */
const val GRANT_UNAVAILABLE = "grant-unavailable"

/** `new Date(ms).toISOString()`: always with milliseconds, always UTC. */
fun isoMsOf(ms: Long): String = DateTimeFormatter.ofPattern("yyyy-MM-dd'T'HH:mm:ss.SSS'Z'").withZone(ZoneOffset.UTC).format(Instant.ofEpochMilli(ms))
