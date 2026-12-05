package com.x2f.demo.core.state

import com.x2f.demo.core.catalog.PaymentCatalog
import com.x2f.demo.core.network.DisputeViewDto
import com.x2f.demo.core.network.TradeViewDto
import java.math.BigInteger

/**
 * The live dispute room, its ruling and the appeal: Bamove6969/X2F apps/web/src/screens/dispute/DisputeScreen.tsx
 * (`disputeScreenFor`), DisputeRoom.tsx (the hourglass, the joined banner, the evidence, the chat notice),
 * DisputeRuling.tsx (the ruling card and AppealSection), FileAppeal.tsx (`appealOpen`), DoNotPay.tsx (`mustNotPay`,
 * DO_NOT_PAY), seams.tsx (`systemCardsFor`) and the pure rules and copy of rules.ts. Every "now" is the server's clock
 * ([ServerClock]), never the device's alone (web Review Focus 3).
 *
 * One rule is Android's own (CLAUDE.md security invariants): the ruling's outcome is shown only when this device
 * verified it ([rulingTrust]). The web shows the API's ruling record as it is; here the outcome the API names must
 * agree with a signed statement verified on this device against the pinned moderation key, or nothing of it is shown.
 *
 * Copy is the web's, word for word; lines the web marks COPY-UNSIGNED are marked here too.
 */
object DisputeRoomRules {
    /** rules.ts APPEAL_MIN: "Send appeal" from 10 characters (not counting spaces at the ends). */
    const val APPEAL_MIN = 10

    /** disputes/routes.ts APPEAL_MAX, and the form's maxLength. */
    const val APPEAL_MAX = 1000

    /**
     * rules.ts APPEAL_WINDOW_H (spec Revision 2026-10-29: 48 h), the fallback when the view has no `appealWindowH`.
     * The server's own `appealUntil` is the deadline; this is only the "(48 h)" in the sentence.
     */
    const val APPEAL_WINDOW_H = 48

    /** @x2f/staff ESCROW_OUTCOMES: a ruling that pays from the escrow (a signed ruling statement backs it). */
    val ESCROW_OUTCOMES: Set<String> = setOf("release-to-buyer", "refund-to-seller")

    // ----- Which screen -----------------------------------------------------------------------

    sealed interface Screen {
        val dispute: DisputeViewDto

        data class Room(override val dispute: DisputeViewDto) : Screen
        data class Ruling(override val dispute: DisputeViewDto) : Screen
    }

    /**
     * DisputeScreen.tsx `disputeScreenFor`, for a trade with a dispute (the open form is [DisputeOpenRules]'): a
     * disputed trade whose dispute record has not arrived (an older escalation, a failed first read) gets the room
     * from the trade itself, waiting for a moderator; a dispute with a ruling gets the ruling unless [chatView].
     * Null when there is no dispute at all.
     */
    fun screenFor(trade: TradeViewDto, dispute: DisputeViewDto?, chatView: Boolean): Screen? {
        if (dispute == null) {
            if (trade.state != "disputed") return null
            val by = trade.dispute?.by ?: "system"
            return Screen.Room(
                DisputeViewDto(
                    incidentId = "",
                    openedBy = by,
                    reason = if (by == "system") "escalated" else "other",
                    openedAt = trade.dispute?.at ?: trade.serverNow,
                    afterRefund = false,
                    dueAt = null,
                    goalAt = "",
                    replyDueAt = "",
                    round = 1,
                    status = "open",
                    moderator = null,
                    ruling = null,
                    appeal = null,
                    serverNow = trade.serverNow,
                ),
            )
        }
        if (dispute.ruling != null && !chatView) return Screen.Ruling(dispute)
        return Screen.Room(dispute)
    }

    // ----- The room ----------------------------------------------------------------------------

    /** DisputeRoom.tsx `hourglassShows`: Task 10's 24-hour goal, no ruling and no moderator yet. */
    fun hourglassShows(d: DisputeViewDto): Boolean = d.ruling == null && d.moderator == null && DisputeOpenRules.ms(d.goalAt) != null

    /** The hourglass: running ([msLeft] until the goal) or over ("Taking longer than usual"). */
    sealed interface Hourglass {
        data class Running(val msLeft: Long) : Hourglass
        data object Over : Hourglass
    }

    /** DisputeHourglass: null when it does not show. */
    fun hourglass(d: DisputeViewDto, nowMs: Long): Hourglass? {
        if (!hourglassShows(d)) return null
        val goal = DisputeOpenRules.ms(d.goalAt) ?: return null
        return if (nowMs >= goal) Hourglass.Over else Hourglass.Running(goal - nowMs)
    }

    /** DisputeRoom.tsx `heroParts`: "23 h 12 min" as (number, unit) pairs, minutes rounded up. */
    fun heroParts(msLeft: Long): List<Pair<String, String>> {
        val min = if (msLeft <= 0) 0L else (msLeft + 59_999) / 60_000
        val h = min / 60
        val m = min % 60
        if (h == 0L) return listOf("$m" to "min")
        return if (m == 0L) listOf("$h" to "h") else listOf("$h" to "h", "$m" to "min")
    }

    /** "You're number 3 in the queue", while no moderator has taken the case. */
    fun queueLine(d: DisputeViewDto): String? =
        d.queuePosition?.takeIf { d.moderator == null && it >= 1 }?.let { "You're number $it in the queue" }

    /** DisputeRoom.tsx: the escrow amount shows, but not after a refund nor on a system escalation (nothing is locked). */
    fun amountShows(d: DisputeViewDto): Boolean = !d.afterRefund && d.openedBy != "system"

    /**
     * DisputeRoom.tsx `DeadlineLine`: "Replied in 38 min." once a moderator joined; nothing while the hourglass runs;
     * otherwise the hourglass line. Traders never see the 48-hour hard deadline (owner Q38).
     */
    fun deadlineLine(d: DisputeViewDto): String? {
        repliedIn(d)?.let { return "Replied in $it." }
        if (hourglassShows(d)) return null
        return DisputeOpenRules.HOURGLASS_LINE
    }

    /** rules.ts `repliedIn`: from the dispute opening to the moderator joining, as Countdown's 'minutes' format. */
    fun repliedIn(d: DisputeViewDto): String? {
        val m = d.moderator ?: return null
        val joined = DisputeOpenRules.ms(m.joinedAt) ?: return null
        val opened = DisputeOpenRules.ms(d.openedAt) ?: return null
        return durationText(joined - opened)
    }

    /** ui/Countdown.tsx `formatRemaining(ms, 'minutes')`: "38 min", "1 h 52 min", over 48 h "3 d 23 h". */
    fun durationText(ms: Long): String {
        val min = (maxOf(0L, ms) + 59_999) / 60_000
        val h = min / 60
        val m = min % 60
        if (h == 0L) return "$m min"
        if (h > 48 || (h == 48L && m > 0)) {
            val d = h / 24
            return if (h % 24 == 0L) "$d d" else "$d d ${h % 24} h"
        }
        return if (m == 0L) "$h h" else "$h h $m min"
    }

    /**
     * DisputeRoom.tsx `videoEvidenceShows`: the "keep the recording" notice while the dispute is open, while round 1's
     * appeal window is open, or while an appeal is in progress; hidden once final or closed.
     */
    fun videoEvidenceShows(d: DisputeViewDto, nowMs: Long): Boolean {
        if (d.status == "final" || d.status == "closed") return false
        if (d.status == "appealed") return d.ruling?.round != 2
        return !rulingFinal(d, nowMs)
    }

    /** seams.tsx `systemCardsFor` (no unblurred copy on Android): the server-recorded events, as (at, text). */
    fun systemCards(trade: TradeViewDto, d: DisputeViewDto): List<Pair<String, String>> {
        val cards = mutableListOf<Pair<String, String>>()
        val opened = when {
            d.openedBy == "system" || d.reason == "escalated" -> "This trade went to a moderator automatically." // COPY-UNSIGNED
            d.openedBy == trade.role -> "You opened a dispute: ${reasonLabel(d.openedBy, d.reason)}"
            else -> "${nameOf(trade)} opened a dispute"
        }
        cards += d.openedAt to opened
        d.moderator?.let { cards += it.joinedAt to "Moderator ${it.name} joined this dispute" }
        return cards
    }

    /** rules.ts `reasonLabel`: a reason as the side that chose it wrote it. */
    fun reasonLabel(by: String, reason: String): String =
        DisputeOpenRules.reasonsFor(by).firstOrNull { it.first == reason }?.second ?: "Something else"

    /** The other trader's public Trade Tag (web `publicName`), the older name field when an answer has none. */
    fun nameOf(trade: TradeViewDto): String = trade.counterparty.tradeTag.ifEmpty { trade.counterparty.displayName }

    // ----- The ruling --------------------------------------------------------------------------

    /** rules.ts `paidSide`: the side an outcome pays XMR to from the escrow. */
    fun paidSide(outcome: String): String? = when (outcome) {
        "release-to-buyer" -> "buyer"
        "refund-to-seller" -> "seller"
        else -> null
    }

    /** rules.ts `loserOf`: whose profile shows a lost dispute; none for no-action. */
    fun loserOf(outcome: String): String? = when (outcome) {
        "release-to-buyer", "seller-sends-xmr", "seller-returns-fiat" -> "seller"
        "refund-to-seller" -> "buyer"
        else -> null
    }

    /** rules.ts `rulingFinal`: the appeal round, or round 1 past its window with no appeal. */
    fun rulingFinal(d: DisputeViewDto, nowMs: Long): Boolean {
        val r = d.ruling ?: return false
        if (r.round == 2 || r.appealUntil == null) return true
        val until = DisputeOpenRules.ms(r.appealUntil) ?: return true
        return d.appeal == null && nowMs >= until
    }

    /**
     * rules.ts `waitingForWinner`: a round-1 escrow ruling completes once the winner's app co-signs, so while the trade
     * is still disputed the other trader reads whom it waits for. COPY-UNSIGNED
     */
    fun waitingForWinner(d: DisputeViewDto, trade: TradeViewDto): String? {
        val r = d.ruling ?: return null
        if (r.round != 1 || d.afterRefund || trade.state != "disputed") return null
        val winner = paidSide(r.outcome) ?: return null
        if (winner == trade.role) return null
        return "Waiting for ${nameOf(trade)} to open X2F. The payout completes when they do."
    }

    /**
     * rules.ts `paidOutAtomic`: what a ruling pays the side it favours (the escrow fully funded). A release on a buyer's
     * ad pays the amount less the 1% fee; a refund is a full reversal (no fee, owner g63): all the seller funded, its
     * own lien extra ([sellerExtraAtomic], the seller's own copy only) included.
     */
    fun paidOutAtomic(outcome: String, amountAtomic: BigInteger, poster: String, sellerExtraAtomic: BigInteger = BigInteger.ZERO): BigInteger {
        require(amountAtomic.signum() > 0) { "amount must be positive" }
        val fee = feeFor(amountAtomic)
        if (outcome == "release-to-buyer" && poster == "buyer") return amountAtomic - fee
        if (outcome == "refund-to-seller") return sellerFundsAtomic(amountAtomic, poster) + sellerExtraAtomic
        return amountAtomic
    }

    /** The ruling card's words for this side (rules.ts `RulingCopy`). */
    data class RulingCopy(val label: String, val title: String, val sent: Boolean, val footer: String)

    /**
     * rules.ts `rulingCopy`, without the destination (Android takes it from this device: [RulingTrust.Shown]). A
     * `seller-sends-xmr` names [verifiedAmountAtomic] (the verified after-refund statement's), never the API's
     * `amountAtomic`; with none, no amount at all.
     */
    fun rulingCopy(d: DisputeViewDto, trade: TradeViewDto, verifiedAmountAtomic: BigInteger? = null): RulingCopy {
        val r = d.ruling ?: throw IllegalArgumentException("no ruling")
        val me = trade.role
        val other = nameOf(trade)
        val amount = BigInteger(trade.amountAtomic)
        val extra = if (me == "seller") sellerExtraOf(trade) else BigInteger.ZERO
        val exact = verifiedAmountAtomic?.let { "${formatXmrExact(it)} XMR" } ?: "the XMR" // COPY-UNSIGNED (none verified)
        val paidOut = "${formatXmr(paidOutAtomic(r.outcome, amount, trade.poster, extra))} XMR"
        val (label, title) = when (r.outcome) {
            "release-to-buyer" -> "Ruling: release to the buyer" to (if (me == "buyer") "$paidOut goes to you" else "$paidOut goes to $other")
            // COPY-UNSIGNED
            "refund-to-seller" -> "Ruling: refund to the seller" to (if (me == "seller") "$paidOut goes to you" else "$paidOut goes to $other")
            // COPY-UNSIGNED
            "seller-sends-xmr" -> "Ruling: the seller sends the XMR" to (if (me == "seller") "You must send $other $exact" else "$other must send you $exact")
            // COPY-UNSIGNED
            "seller-returns-fiat" -> "Ruling: the seller returns the payment" to
                (if (me == "seller") "You must return $other's payment" else "$other must return your payment")
            // COPY-UNSIGNED
            else -> "Ruling: no action" to "Nothing more happens in this trade"
        }
        var footer = "This ruling and its evidence are kept with the trade."
        val loser = loserOf(r.outcome)
        if (loser != null) {
            footer += if (loser == me) " It appears on your profile as a lost dispute." else " It appears on $other's profile as a lost dispute."
        }
        return RulingCopy(label, title, sent = r.executedAt != null, footer = footer)
    }

    /** DisputeRuling.tsx `extra`: the seller's own lien extra, only a well-formed positive figure. */
    private fun sellerExtraOf(trade: TradeViewDto): BigInteger =
        trade.sellerLienRecoveryAtomic?.takeIf { Regex("^[1-9][0-9]{0,29}$").matches(it) }?.let(::BigInteger) ?: BigInteger.ZERO

    /** DisputeRuling.tsx: "Send it by …" (seller) or "<name> has until … to send it." on a `seller-sends-xmr`. */
    fun complyLine(d: DisputeViewDto, trade: TradeViewDto): String? {
        if (d.ruling?.outcome != "seller-sends-xmr") return null
        val by = DisputeOpenRules.ms(d.complyBy) ?: return null
        val at = DisputeOpenRules.formatDateTime(by)
        return if (trade.role == "seller") "Send it by $at." else "${nameOf(trade)} has until $at to send it." // COPY-UNSIGNED
    }

    /** rules.ts `feeOwedLine`: only for the side the server says owes the 1%. */
    fun feeOwedLine(atomic: String): String? {
        val a = atomic.takeIf { Regex("^[0-9]{1,30}$").matches(it) }?.let(::BigInteger) ?: return null
        return "This also means you still owe the 1% fee for this trade, equal to ${formatXmr(a)} XMR, which will be deducted automatically from your future trades."
    }

    // ----- Verified rulings only (Android) -----------------------------------------------------

    /** What this device verified of the ruling, from its own checks only (never an API field). */
    data class VerifiedFacts(
        /** The winner of the escrow ruling statement this device verified (RulingCheck or the run's `rulingWinner`). */
        val escrowWinner: String? = null,
        /** The verifier's refusal of the escrow statement, if it refused one. */
        val escrowRefusal: String? = null,
        /** Whether that verified statement pays this device's own address (RulingSummary.paysThisDevice). */
        val paysThisDevice: Boolean = false,
        /** The last 4 characters of this device's own payout or refund address, when known. */
        val ownAddressEnd: String? = null,
        /** The after-refund ruling in force as this device verified it (the run's `afterRefundRuling`), either role. */
        val afterRefund: VerifiedAfterRefund? = null,
    )

    /** Whether the ruling card may show the API's outcome. */
    sealed interface RulingTrust {
        /**
         * Verified: the outcome shows; [destinationEnd] is this device's own address ending, for the side it pays;
         * [verifiedAmountAtomic] the XMR a verified after-refund statement names (the card shows it, never the API's).
         */
        data class Shown(val destinationEnd: String?, val verifiedAmountAtomic: BigInteger? = null) : RulingTrust

        /** No statement verified yet (none served, or this device cannot check it): the outcome is not shown. */
        data object Pending : RulingTrust

        /** This device verified a different outcome, or refused the statement: the outcome is not shown. */
        data class Refused(val reason: String) : RulingTrust
    }

    /**
     * Fail closed: the API's ruling outcome shows only when a statement verified on this device names it.
     * - An escrow outcome (not after a refund): the verified winner must be the side the outcome pays. Rounds 1 and 2
     *   (an appeal that upholds keeps the winner; one that overturns cannot be verified, since the moderation service
     *   signs only the ruling that pays).
     * - An after-refund outcome (any of the three, either role): the escrow run's verified after-refund statement must
     *   be of the API ruling's round and name its outcome. Every after-refund round is signed, so a round 2 that
     *   overrules round 1 is verified too. A verified statement of a later round than the API's ruling, or of the same
     *   round with another outcome, refuses it; none yet, or only an earlier round, stays [RulingTrust.Pending].
     * An outcome of the wrong kind for the dispute is refused.
     */
    fun rulingTrust(d: DisputeViewDto, role: String, v: VerifiedFacts): RulingTrust {
        val r = d.ruling ?: return RulingTrust.Pending
        if (d.afterRefund) {
            if (r.outcome in ESCROW_OUTCOMES) return RulingTrust.Refused("wrong-kind")
            val a = v.afterRefund ?: return RulingTrust.Pending
            if (a.round < r.round) return RulingTrust.Pending
            if (a.round > r.round || a.outcome != r.outcome) return RulingTrust.Refused("outcome-differs")
            return RulingTrust.Shown(null, a.amountAtomic)
        }
        val pays = paidSide(r.outcome) ?: return RulingTrust.Refused("wrong-kind")
        // A refusal by this device's own check wins over any winner recorded before it.
        v.escrowRefusal?.let { return RulingTrust.Refused(it) }
        val winner = v.escrowWinner ?: return RulingTrust.Pending
        if (winner != pays) return RulingTrust.Refused("outcome-differs")
        val end = if (pays == role && v.paysThisDevice) v.ownAddressEnd else null
        return RulingTrust.Shown(end)
    }

    /** The ruling's outcome only when [trust] lets it show; null otherwise (then no line may name or imply it). */
    fun verifiedOutcome(d: DisputeViewDto, trust: RulingTrust): String? = d.ruling?.outcome?.takeIf { trust is RulingTrust.Shown }

    /** The line in place of an outcome this device did not verify. COPY-UNSIGNED (Android) */
    fun trustText(t: RulingTrust): String? = when (t) {
        is RulingTrust.Shown -> null
        RulingTrust.Pending -> "A moderator published a ruling. It shows here once this device has verified the moderator's signature on it."
        is RulingTrust.Refused -> "The ruling the server shows doesn't match what this device verified. It isn't shown or acted on. Ask in the chat, or appeal."
    }

    /**
     * The destination line for the side a verified ruling pays: "Goes to your wallet, address ending …k3Fz." The web
     * names the API's `destination.walletApp` ("Goes to Cake Wallet"); no statement this device verifies carries the
     * wallet app, so Android always says "your wallet". [end] is this device's own address ending, and the line shows
     * only under a verified ruling ([RulingTrust.Shown]), so "Sent to" (the API's `executedAt`) never shows alone.
     */
    fun destinationLine(sent: Boolean, end: String): String = "${if (sent) "Sent to" else "Goes to"} your wallet, address ending …$end."

    // ----- The appeal ---------------------------------------------------------------------------

    /** DisputeRuling.tsx AppealSection: which of its four forms shows. */
    sealed interface Appeal {
        /** An appeal is in: [text] (appealSentText), [waiting] the line while no independent reviewer is free. */
        data class Sent(val text: String, val waiting: String?) : Appeal

        /** No appeal can be filed (round 2, no window, or not `ruled`). */
        data object Final : Appeal

        /** The window closed at [closedAt] ("4 Dec 2026, 15:00 UTC"). */
        data class Closed(val closedAt: String) : Appeal

        /** The window is open until [untilMs]; [hours] is the window's length for the sentence. */
        data class Open(val untilMs: Long, val hours: Int) : Appeal
    }

    /**
     * AppealSection: either side may appeal ONCE, only a published round-1 ruling (`ruled`), strictly before its
     * `appealUntil` by the server's clock (disputes/routes.ts; the server decides, this only keeps the form from
     * sending what it would refuse).
     */
    fun appeal(d: DisputeViewDto, role: String, other: String, nowMs: Long, verifiedOutcome: String?): Appeal {
        val r = d.ruling ?: return Appeal.Final
        val a = d.appeal
        if (a != null) {
            val waiting = if (d.appealWaiting) {
                if (a.by == role) "Your appeal is waiting for an independent reviewer." else "The appeal is waiting for an independent reviewer." // COPY-UNSIGNED
            } else {
                null
            }
            return Appeal.Sent(appealSentText(d, role, other, verifiedOutcome), waiting)
        }
        if (r.appealUntil == null || d.status != "ruled") return Appeal.Final
        val until = DisputeOpenRules.ms(r.appealUntil) ?: return Appeal.Final
        if (rulingFinal(d, nowMs)) return Appeal.Closed(DisputeOpenRules.formatDateTime(until))
        return Appeal.Open(until, d.appealWindowH.takeIf { it > 0 } ?: APPEAL_WINDOW_H)
    }

    /** AppealSection `ready`: at least [APPEAL_MIN] characters once trimmed, at most [APPEAL_MAX]. */
    fun appealReady(why: String): Boolean = why.trim().length >= APPEAL_MIN && why.length <= APPEAL_MAX

    /** The open window's sentence (the lien sentence only for a verified outcome: [outcome] null leaves it out). */
    fun appealWindowText(untilMs: Long, hours: Int, outcome: String?, role: String, other: String): String =
        "Either of you can appeal until ${DisputeOpenRules.formatDateTime(untilMs)} ($hours h). An appeal goes to a senior moderator or the owner who hasn't seen this case." +
            (outcome?.let { overturnLien(it, role, other) } ?: "") +
            " There is one appeal per dispute, and its decision is final." // COPY-UNSIGNED

    /** rules.ts `overturnLien`: who an overturned ruling puts a lien on; '' for a ruling that moves no XMR. */
    fun overturnLien(outcome: String, me: String, other: String): String {
        val receiver = paidSide(outcome) ?: return ""
        if (receiver == me) return " If an appeal overturns the ruling, you get a lien. You can't trade until you pay the trade's XMR back."
        return " If an appeal overturns the ruling, $other gets a lien until they pay the trade's XMR back." // COPY-UNSIGNED
    }

    /**
     * rules.ts `appealSentText`: the line once an appeal is in. [verifiedOutcome] is the ruling's outcome only when
     * this device verified it ([RulingTrust.Shown]), else null: then no receiver, no "already moved" and no lien
     * clause, since each would repeat an unverified API claim.
     */
    fun appealSentText(d: DisputeViewDto, me: String, other: String, verifiedOutcome: String?): String {
        val a = d.appeal ?: return ""
        val r = d.ruling ?: return ""
        val who = if (a.by == me) "Appeal sent." else "$other appealed."
        if (d.afterRefund) return "$who A second moderator will decide." // COPY-UNSIGNED
        val outcome = verifiedOutcome ?: return "$who A second moderator will look at it."
        val receiver = paidSide(outcome)
        if (receiver != null && r.executedAt != null) {
            return if (receiver == me) {
                "$who A second moderator will look at it. The XMR has already moved; if they overturn the ruling, you get a lien until you pay it back."
            } else {
                "$who A second moderator will look at it. The XMR has already moved; if they overturn the ruling, the other trader gets a lien until they pay it back."
            }
        }
        val lien = when (receiver) {
            null -> ""
            me -> " If they overturn the ruling, you get a lien until you pay the trade's XMR back." // COPY-UNSIGNED
            else -> " If they overturn the ruling, the other trader gets a lien until they pay the trade's XMR back." // COPY-UNSIGNED
        }
        return "$who A second moderator will look at it.$lien"
    }

    /**
     * api.ts `refusalText` for a refused appeal (the same codes as an open), and this device's own `bad-why` (a reason
     * the API would refuse as `bad-request`). COPY-UNSIGNED
     */
    fun appealRefusalText(code: String?): String = when (code) {
        "bad-why" -> "Say why in $APPEAL_MIN to $APPEAL_MAX characters."
        else -> DisputeOpenRules.refusalText(code)
    }

    /** FileAppeal.tsx `appealOpen`: strictly before a valid deadline, by the server's clock. */
    fun appealOpen(appealUntil: String?, nowMs: Long): Boolean {
        val until = DisputeOpenRules.ms(appealUntil) ?: return false
        return nowMs < until
    }

    /** FileAppeal.tsx (page layout): the line above "File appeal". COPY-UNSIGNED */
    fun fileAppealLine(appealUntil: String): String? {
        val until = DisputeOpenRules.ms(appealUntil) ?: return null
        return "Don't agree with the moderator's decision? You can appeal until ${DisputeOpenRules.formatDateTime(until)}."
    }

    // ----- Do not pay --------------------------------------------------------------------------

    /** DoNotPay.tsx `mustNotPay`: the payer (the buyer), on a disputed trade, before "I've paid", whoever opened it. */
    fun mustNotPay(t: TradeViewDto): Boolean = t.role == "buyer" && t.state == "disputed" && t.paidAt == null && t.dispute != null

    /** DoNotPay.tsx `openerOf`: the other trader, X2F for its own escalation, or You. */
    fun openerOf(t: TradeViewDto): String = when (t.dispute?.by) {
        "system" -> "X2F"
        "buyer" -> "You"
        else -> nameOf(t)
    }

    /** DoNotPay.tsx DO_NOT_PAY. COPY-UNSIGNED (design's words). */
    object DoNotPay {
        const val EYEBROW = "DISPUTE OPENED"
        const val TITLE = "Don't send any payment"
        const val TO_DISPUTE = "Go to the dispute"
        const val GOT_IT = "Got it, I won't pay"
        fun paused(opener: String) = "Paused: $opener opened a dispute. Don't send any payment."
        fun body(opener: String, seller: String, method: String) =
            "$opener opened a dispute and a moderator has been called in. Don't send money to $seller by $method or any other way. \"I've paid\" is paused until the moderator tells you what happens next."
    }

    /** The method's name from the bundled catalog by id (web `catalogMethodName`), never the API's; the id otherwise. */
    fun methodName(methodId: String): String =
        PaymentCatalog.methods.firstOrNull { it.code.equals(methodId, ignoreCase = true) }?.label ?: methodId

    /** Whether the room reads the dispute at all: a dispute mark, or the disputed state. */
    fun hasDispute(t: TradeViewDto): Boolean = t.dispute != null || t.state == "disputed"
}
