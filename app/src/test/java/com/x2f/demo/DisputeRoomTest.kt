package com.x2f.demo

import com.x2f.demo.core.network.ApiErrorBody
import com.x2f.demo.core.network.AppealMarkDto
import com.x2f.demo.core.network.DisputeViewDto
import com.x2f.demo.core.network.ModeratorJoinDto
import com.x2f.demo.core.network.RulingDestinationDto
import com.x2f.demo.core.network.TradeViewDto
import com.x2f.demo.core.network.TraderRulingDto
import com.x2f.demo.core.network.X2fApiError
import com.x2f.demo.core.network.X2fApiException
import com.x2f.demo.core.state.DisputeOpenRules
import com.x2f.demo.core.state.DisputeRoomCalls
import com.x2f.demo.core.state.DisputeRoomRules
import com.x2f.demo.core.state.DisputeRoomRules.Appeal
import com.x2f.demo.core.state.DisputeRoomRules.Hourglass
import com.x2f.demo.core.state.DisputeRoomRules.RulingTrust
import com.x2f.demo.core.state.DisputeRoomRules.Screen
import com.x2f.demo.core.state.DisputeRoomRules.VerifiedFacts
import com.x2f.demo.core.state.EscrowRunPhase
import com.x2f.demo.core.state.EscrowRunView
import com.x2f.demo.core.state.LiveActionResult
import com.x2f.demo.core.state.LiveDisputeRoom
import com.x2f.demo.core.state.LiveTradeUiState
import com.x2f.demo.core.state.Restitution
import com.x2f.demo.core.state.RulingCheck
import com.x2f.demo.core.state.RulingSummary
import com.x2f.demo.core.state.VerifiedAfterRefund
import com.x2f.demo.core.state.verifiedFactsOf
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.async
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.yield
import kotlinx.serialization.json.Json
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.Timeout
import java.math.BigInteger
import java.time.Instant

/**
 * The live dispute room, ruling and appeal: web screens/dispute/rules.ts, DisputeScreen `disputeScreenFor`,
 * DisputeRoom (hourglass, deadline, video notice), DisputeRuling (copy, AppealSection), FileAppeal `appealOpen`,
 * DoNotPay `mustNotPay`, seams `systemCardsFor`; Android's verified-only ruling gate; and DisputeSlot's reads and the
 * appeal call ([LiveDisputeRoom]).
 */
class DisputeRoomTest {
    private val AR_AMOUNT = BigInteger("1234500000000")


    @get:Rule
    val timeout: Timeout = Timeout.seconds(30)

    private val json = Json { ignoreUnknownKeys = true }
    private fun t(iso: String): Long = Instant.parse(iso).toEpochMilli()
    private val NOW = "2026-12-04T12:00:00.000Z"

    private fun trade(
        role: String = "buyer",
        state: String = "disputed",
        poster: String = "seller",
        paidAt: String? = null,
        disputeBy: String? = "buyer",
        appealUntil: String? = null,
        amountAtomic: String = "1000000000000",
        sellerLien: String? = null,
    ): TradeViewDto {
        fun s(v: String?) = v?.let { "\"$it\"" } ?: "null"
        return json.decodeFromString(
            TradeViewDto.serializer(),
            """{"code":"ABCD-EFGH-JKMN-PQRS","role":"$role","poster":"$poster","state":"$state",
            "counterparty":{"tradeTag":"sam","displayName":"Sam"},"methodId":"REVOLUT","amountAtomic":"$amountAtomic",
            "fiatCents":"12345","lockedRate":{"currency":"CAD","centsPerXmr":"20000"},"maxFiatCents":"12345",
            "receivedAtomic":"1000","takenAt":"2026-12-01T00:00:00.000Z","paidAt":${s(paidAt)},
            "dispute":${disputeBy?.let { """{"by":"$it","at":"2026-12-04T10:00:00.000Z"}""" } ?: "null"},
            "appealUntil":${s(appealUntil)},"sellerLienRecoveryAtomic":${s(sellerLien)},"serverNow":"$NOW"}""",
        )
    }

    private fun dispute(
        status: String = "open",
        openedBy: String = "buyer",
        reason: String = "paid",
        moderator: ModeratorJoinDto? = null,
        ruling: TraderRulingDto? = null,
        appeal: AppealMarkDto? = null,
        afterRefund: Boolean = false,
        goalAt: String = "2026-12-05T10:00:00.000Z",
        queue: Int? = null,
        appealWaiting: Boolean = false,
        appealWindowH: Int = 48,
        complyBy: String? = null,
    ) = DisputeViewDto(
        incidentId = "ABCDEFGH1",
        openedBy = openedBy,
        reason = reason,
        openedAt = "2026-12-04T10:00:00.000Z",
        afterRefund = afterRefund,
        goalAt = goalAt,
        replyDueAt = "2026-12-04T14:00:00.000Z",
        queuePosition = queue,
        round = ruling?.round ?: 1,
        status = status,
        complyBy = complyBy,
        moderator = moderator,
        ruling = ruling,
        appeal = appeal,
        appealWaiting = appealWaiting,
        appealWindowH = appealWindowH,
        serverNow = NOW,
    )

    private fun ruling(
        outcome: String = "release-to-buyer",
        round: Int = 1,
        appealUntil: String? = "2026-12-06T12:00:00.000Z",
        executedAt: String? = null,
        walletApp: String? = "cake",
    ) = TraderRulingDto(
        round = round,
        outcome = outcome,
        reason = "The payment arrived.",
        evidence = listOf("Trade chat"),
        moderatorName = "Ana",
        ruledAt = "2026-12-04T11:00:00.000Z",
        appealUntil = appealUntil,
        destination = RulingDestinationDto(walletApp, "…zzzzk3Fz"),
        executedAt = executedAt,
    )

    private val mod = ModeratorJoinDto("Ana", "2026-12-04T10:38:00.000Z")

    // ----- Which screen --------------------------------------------------------------------

    @Test
    fun aDisputedTradeWithNoRecordGetsTheRoomFromTheTradeNeverNothing() {
        val s = DisputeRoomRules.screenFor(trade(disputeBy = "seller"), null, chatView = false)
        assertTrue(s is Screen.Room)
        assertEquals("seller", s!!.dispute.openedBy)
        assertEquals("other", s.dispute.reason)
        assertEquals("2026-12-04T10:00:00.000Z", s.dispute.openedAt)
        assertFalse(DisputeRoomRules.hourglassShows(s.dispute))
        val sys = DisputeRoomRules.screenFor(trade(disputeBy = null), null, chatView = false)!!.dispute
        assertEquals("system", sys.openedBy)
        assertEquals("escalated", sys.reason)
        assertEquals(NOW, sys.openedAt)
        assertNull(DisputeRoomRules.screenFor(trade(state = "released", disputeBy = null), null, false))
    }

    @Test
    fun aRulingShowsTheRulingUnlessTheChatViewIsAsked() {
        val d = dispute(status = "ruled", ruling = ruling())
        assertTrue(DisputeRoomRules.screenFor(trade(), d, chatView = false) is Screen.Ruling)
        assertTrue(DisputeRoomRules.screenFor(trade(), d, chatView = true) is Screen.Room)
        assertTrue(DisputeRoomRules.screenFor(trade(), dispute(), chatView = false) is Screen.Room)
    }

    // ----- The room ------------------------------------------------------------------------

    @Test
    fun theHourglassRunsToTheGoalThenSaysItIsTakingLonger() {
        val d = dispute(queue = 3)
        assertEquals(Hourglass.Running(22 * 3_600_000L), DisputeRoomRules.hourglass(d, t(NOW)))
        assertEquals(Hourglass.Over, DisputeRoomRules.hourglass(d, t("2026-12-05T10:00:00.000Z")))
        assertEquals(Hourglass.Running(1), DisputeRoomRules.hourglass(d, t("2026-12-05T10:00:00.000Z") - 1))
        assertEquals("You're number 3 in the queue", DisputeRoomRules.queueLine(d))
        assertNull(DisputeRoomRules.queueLine(d.copy(moderator = mod)))
        assertNull(DisputeRoomRules.hourglass(d.copy(moderator = mod), t(NOW)))
        assertNull(DisputeRoomRules.hourglass(d.copy(ruling = ruling()), t(NOW)))
        assertNull(DisputeRoomRules.hourglass(d.copy(goalAt = ""), t(NOW)))
    }

    @Test
    fun heroPartsRoundUpToTheMinuteAndDropZeroMinutes() {
        assertEquals(listOf("23" to "h", "12" to "min"), DisputeRoomRules.heroParts(23 * 3_600_000L + 11 * 60_000 + 1))
        assertEquals(listOf("2" to "h"), DisputeRoomRules.heroParts(2 * 3_600_000L))
        assertEquals(listOf("1" to "min"), DisputeRoomRules.heroParts(1))
        assertEquals(listOf("0" to "min"), DisputeRoomRules.heroParts(0))
        assertEquals(listOf("0" to "min"), DisputeRoomRules.heroParts(-5_000))
    }

    @Test
    fun durationsReadAsTheCountdownsMinutesFormat() {
        assertEquals("38 min", DisputeRoomRules.durationText(38 * 60_000L))
        assertEquals("1 h 52 min", DisputeRoomRules.durationText(111 * 60_000L + 1))
        assertEquals("48 h", DisputeRoomRules.durationText(48 * 3_600_000L))
        assertEquals("2 d", DisputeRoomRules.durationText(48 * 3_600_000L + 1))
        assertEquals("3 d 23 h", DisputeRoomRules.durationText((95 * 60 + 1) * 60_000L))
        assertEquals("0 min", DisputeRoomRules.durationText(-1))
    }

    @Test
    fun theDeadlineLineIsRepliedInOnceAModeratorJoinedAndNothingWhileTheHourglassRuns() {
        assertEquals("Replied in 38 min.", DisputeRoomRules.deadlineLine(dispute(moderator = mod)))
        assertNull(DisputeRoomRules.deadlineLine(dispute()))
        assertEquals(DisputeOpenRules.HOURGLASS_LINE, DisputeRoomRules.deadlineLine(dispute(goalAt = "")))
    }

    @Test
    fun theAmountIsLockedOnlyOnATradersEscrowDispute() {
        assertTrue(DisputeRoomRules.amountShows(dispute()))
        assertFalse(DisputeRoomRules.amountShows(dispute(afterRefund = true)))
        assertFalse(DisputeRoomRules.amountShows(dispute(openedBy = "system")))
    }

    @Test
    fun theVideoNoticeShowsUntilTheAppealWindowClosesOrTheDisputeIsFinal() {
        val now = t(NOW)
        assertTrue(DisputeRoomRules.videoEvidenceShows(dispute(), now))
        val ruled = dispute(status = "ruled", ruling = ruling())
        assertTrue(DisputeRoomRules.videoEvidenceShows(ruled, now))
        assertFalse(DisputeRoomRules.videoEvidenceShows(ruled, t("2026-12-06T12:00:00.000Z")))
        assertTrue(DisputeRoomRules.videoEvidenceShows(dispute(status = "appealed", ruling = ruling()), t("2026-12-07T12:00:00.000Z")))
        assertFalse(DisputeRoomRules.videoEvidenceShows(dispute(status = "appealed", ruling = ruling(round = 2)), now))
        assertFalse(DisputeRoomRules.videoEvidenceShows(dispute(status = "final", ruling = ruling()), now))
        assertFalse(DisputeRoomRules.videoEvidenceShows(dispute(status = "closed"), now))
    }

    @Test
    fun systemCardsComeFromTheServersRecordsForThisSide() {
        assertEquals(
            listOf("2026-12-04T10:00:00.000Z" to "You opened a dispute: I paid, but the seller hasn't released", mod.joinedAt to "Moderator Ana joined this dispute"),
            DisputeRoomRules.systemCards(trade(), dispute(moderator = mod)),
        )
        assertEquals("sam opened a dispute", DisputeRoomRules.systemCards(trade(role = "seller"), dispute()).single().second)
        assertEquals("You opened a dispute: I haven't received the payment", DisputeRoomRules.systemCards(trade(role = "seller"), dispute(openedBy = "seller")).single().second)
        assertEquals("This trade went to a moderator automatically.", DisputeRoomRules.systemCards(trade(), dispute(reason = "escalated")).single().second)
        assertEquals("This trade went to a moderator automatically.", DisputeRoomRules.systemCards(trade(), dispute(openedBy = "system")).single().second)
    }

    // ----- The ruling ----------------------------------------------------------------------

    @Test
    fun whatARulingPaysOut() {
        val a = BigInteger("1000000000000")
        assertEquals(BigInteger("990000000000"), DisputeRoomRules.paidOutAtomic("release-to-buyer", a, "buyer"))
        assertEquals(a, DisputeRoomRules.paidOutAtomic("release-to-buyer", a, "seller"))
        assertEquals(BigInteger("1010000000000"), DisputeRoomRules.paidOutAtomic("refund-to-seller", a, "seller"))
        assertEquals(a, DisputeRoomRules.paidOutAtomic("refund-to-seller", a, "buyer"))
        assertEquals(BigInteger("1000000000005"), DisputeRoomRules.paidOutAtomic("refund-to-seller", a, "buyer", BigInteger.valueOf(5)))
        assertEquals(a, DisputeRoomRules.paidOutAtomic("seller-sends-xmr", a, "seller"))
    }

    @Test
    fun rulingCopyForEachOutcomeAndSide() {
        fun copy(outcome: String, role: String, poster: String = "seller", lien: String? = null) =
            DisputeRoomRules.rulingCopy(dispute(status = "ruled", ruling = ruling(outcome)), trade(role = role, poster = poster, sellerLien = lien))
        assertEquals("Ruling: release to the buyer", copy("release-to-buyer", "buyer").label)
        assertEquals("1.000000 XMR goes to you", copy("release-to-buyer", "buyer").title)
        assertEquals("0.990000 XMR goes to sam", copy("release-to-buyer", "seller", poster = "buyer").title)
        assertEquals("1.010000 XMR goes to you", copy("refund-to-seller", "seller").title)
        // The seller's own lien extra comes back to the seller and only the seller is told.
        assertEquals("1.010000 XMR goes to sam", copy("refund-to-seller", "buyer", lien = "7000000000").title)
        assertEquals("1.010007 XMR goes to you", copy("refund-to-seller", "seller", lien = "7000000").title)
        // seller-sends-xmr names only the verified statement's amount; the API's amount (1 XMR here) never shows.
        fun sends(role: String, verified: BigInteger?) =
            DisputeRoomRules.rulingCopy(dispute(status = "ruled", afterRefund = true, ruling = ruling("seller-sends-xmr")), trade(role = role), verified).title
        assertEquals("You must send sam 0.250000 XMR", sends("seller", BigInteger("250000000000")))
        assertEquals("sam must send you 0.250000 XMR", sends("buyer", BigInteger("250000000000")))
        assertEquals("You must send sam the XMR", sends("seller", null))
        assertEquals("sam must send you the XMR", sends("buyer", null))
        assertFalse(sends("buyer", null).contains("1.000000"))
        assertEquals("You must return sam's payment", copy("seller-returns-fiat", "seller").title)
        assertEquals("sam must return your payment", copy("seller-returns-fiat", "buyer").title)
        assertEquals("Nothing more happens in this trade", copy("no-action", "buyer").title)
        assertEquals("This ruling and its evidence are kept with the trade.", copy("no-action", "buyer").footer)
        assertEquals("This ruling and its evidence are kept with the trade. It appears on your profile as a lost dispute.", copy("release-to-buyer", "seller").footer)
        assertEquals("This ruling and its evidence are kept with the trade. It appears on sam's profile as a lost dispute.", copy("release-to-buyer", "buyer").footer)
        assertEquals("This ruling and its evidence are kept with the trade. It appears on your profile as a lost dispute.", copy("refund-to-seller", "buyer").footer)
        assertFalse(copy("release-to-buyer", "buyer").sent)
        assertTrue(DisputeRoomRules.rulingCopy(dispute(ruling = ruling(executedAt = NOW)), trade()).sent)
    }

    @Test
    fun theOtherTraderWaitsForTheWinnerOnlyOnAPayingRoundOneWhileDisputed() {
        val d = dispute(status = "ruled", ruling = ruling("release-to-buyer"))
        assertEquals("Waiting for sam to open X2F. The payout completes when they do.", DisputeRoomRules.waitingForWinner(d, trade(role = "seller")))
        assertNull(DisputeRoomRules.waitingForWinner(d, trade(role = "buyer")))
        assertNull(DisputeRoomRules.waitingForWinner(d, trade(role = "seller", state = "released")))
        assertNull(DisputeRoomRules.waitingForWinner(d.copy(afterRefund = true), trade(role = "seller")))
        assertNull(DisputeRoomRules.waitingForWinner(dispute(ruling = ruling(round = 2)), trade(role = "seller")))
        assertNull(DisputeRoomRules.waitingForWinner(dispute(ruling = ruling("no-action")), trade(role = "seller")))
    }

    @Test
    fun complyAndFeeLines() {
        val d = dispute(ruling = ruling("seller-sends-xmr"), complyBy = "2026-12-06T15:00:00.000Z", afterRefund = true)
        assertEquals("Send it by 6 Dec 2026, 15:00 UTC.", DisputeRoomRules.complyLine(d, trade(role = "seller")))
        assertEquals("sam has until 6 Dec 2026, 15:00 UTC to send it.", DisputeRoomRules.complyLine(d, trade(role = "buyer")))
        assertNull(DisputeRoomRules.complyLine(d.copy(ruling = ruling("no-action")), trade()))
        assertEquals(
            "This also means you still owe the 1% fee for this trade, equal to 0.010000 XMR, which will be deducted automatically from your future trades.",
            DisputeRoomRules.feeOwedLine("10000000000"),
        )
        assertNull(DisputeRoomRules.feeOwedLine("-1"))
    }

    // ----- Verified rulings only -------------------------------------------------------------

    @Test
    fun anEscrowOutcomeShowsOnlyWhenThisDeviceVerifiedTheSameWinner() {
        val d = dispute(status = "ruled", ruling = ruling("release-to-buyer"))
        assertEquals(RulingTrust.Pending, DisputeRoomRules.rulingTrust(d, "buyer", VerifiedFacts()))
        assertEquals(RulingTrust.Shown("k3Fz"), DisputeRoomRules.rulingTrust(d, "buyer", VerifiedFacts("buyer", paysThisDevice = true, ownAddressEnd = "k3Fz")))
        // Not this device's address: no destination line.
        assertEquals(RulingTrust.Shown(null), DisputeRoomRules.rulingTrust(d, "buyer", VerifiedFacts("buyer", ownAddressEnd = "k3Fz")))
        // The loser sees the outcome but never a destination.
        assertEquals(RulingTrust.Shown(null), DisputeRoomRules.rulingTrust(d, "seller", VerifiedFacts("buyer", paysThisDevice = true, ownAddressEnd = "abcd")))
        assertEquals(RulingTrust.Refused("outcome-differs"), DisputeRoomRules.rulingTrust(d, "buyer", VerifiedFacts("seller")))
        assertEquals(RulingTrust.Refused("bad-signature"), DisputeRoomRules.rulingTrust(d, "buyer", VerifiedFacts(escrowRefusal = "bad-signature")))
        assertEquals(RulingTrust.Refused("ruling-winner-flip"), DisputeRoomRules.rulingTrust(d, "buyer", VerifiedFacts("buyer", escrowRefusal = "ruling-winner-flip")))
        // A round-2 ruling that upholds the verified winner shows; one that overturns it does not.
        assertEquals(RulingTrust.Shown(null), DisputeRoomRules.rulingTrust(dispute(status = "final", ruling = ruling("release-to-buyer", round = 2)), "seller", VerifiedFacts("buyer")))
        assertEquals(RulingTrust.Refused("outcome-differs"), DisputeRoomRules.rulingTrust(dispute(status = "final", ruling = ruling("refund-to-seller", round = 2)), "seller", VerifiedFacts("buyer")))
        // A non-escrow outcome on an escrow dispute is the wrong kind.
        assertEquals(RulingTrust.Refused("wrong-kind"), DisputeRoomRules.rulingTrust(dispute(ruling = ruling("no-action")), "buyer", VerifiedFacts("buyer")))
        assertEquals(RulingTrust.Pending, DisputeRoomRules.rulingTrust(dispute(), "buyer", VerifiedFacts("buyer")))
    }

    @Test
    fun anAfterRefundOutcomeShowsOnlyWhenThisDeviceVerifiedItsRoundAndOutcome() {
        val sends = dispute(status = "ruled", afterRefund = true, ruling = ruling("seller-sends-xmr"))
        for (role in listOf("seller", "buyer")) {
            for (outcome in listOf("seller-sends-xmr", "seller-returns-fiat", "no-action")) {
                val d = sends.copy(ruling = ruling(outcome))
                assertEquals(RulingTrust.Shown(null, AR_AMOUNT), DisputeRoomRules.rulingTrust(d, role, VerifiedFacts(afterRefund = VerifiedAfterRefund(outcome, 1, AR_AMOUNT))))
            }
            // Nothing verified yet: pending.
            assertEquals(RulingTrust.Pending, DisputeRoomRules.rulingTrust(sends, role, VerifiedFacts()))
            // The same round, another outcome: refused.
            assertEquals(RulingTrust.Refused("outcome-differs"), DisputeRoomRules.rulingTrust(sends, role, VerifiedFacts(afterRefund = VerifiedAfterRefund("no-action", 1, AR_AMOUNT))))
            // An escrow winner verified for another dispute never stands in for an after-refund statement.
            assertEquals(RulingTrust.Pending, DisputeRoomRules.rulingTrust(sends, role, VerifiedFacts("buyer", paysThisDevice = true)))
        }
        // Round 2 overrules round 1: shown only once round 2 itself verified here.
        val r2 = dispute(status = "final", afterRefund = true, ruling = ruling("no-action", round = 2))
        assertEquals(RulingTrust.Shown(null, AR_AMOUNT), DisputeRoomRules.rulingTrust(r2, "buyer", VerifiedFacts(afterRefund = VerifiedAfterRefund("no-action", 2, AR_AMOUNT))))
        assertEquals(RulingTrust.Pending, DisputeRoomRules.rulingTrust(r2, "buyer", VerifiedFacts(afterRefund = VerifiedAfterRefund("no-action", 1, AR_AMOUNT))))
        assertEquals(RulingTrust.Pending, DisputeRoomRules.rulingTrust(r2, "seller", VerifiedFacts(afterRefund = VerifiedAfterRefund("seller-sends-xmr", 1, AR_AMOUNT))))
        // A round-1 ruling the API still shows after this device verified round 2: refused.
        assertEquals(RulingTrust.Refused("outcome-differs"), DisputeRoomRules.rulingTrust(sends, "seller", VerifiedFacts(afterRefund = VerifiedAfterRefund("seller-sends-xmr", 2, AR_AMOUNT))))
        assertEquals(RulingTrust.Refused("wrong-kind"), DisputeRoomRules.rulingTrust(sends.copy(ruling = ruling("release-to-buyer")), "buyer", VerifiedFacts("buyer")))
        assertEquals(RulingTrust.Refused("wrong-kind"), DisputeRoomRules.rulingTrust(sends.copy(ruling = ruling("refund-to-seller")), "seller", VerifiedFacts(afterRefund = VerifiedAfterRefund("no-action", 1, AR_AMOUNT))))
        assertNull(DisputeRoomRules.trustText(RulingTrust.Shown(null)))
        // The card's amount is the verified statement's, whatever the API's trade says.
        val shown = DisputeRoomRules.rulingTrust(sends, "buyer", VerifiedFacts(afterRefund = VerifiedAfterRefund("seller-sends-xmr", 1, AR_AMOUNT))) as RulingTrust.Shown
        val lying = trade(role = "buyer").copy(amountAtomic = "999000000000000")
        assertEquals("sam must send you 1.234500 XMR", DisputeRoomRules.rulingCopy(sends, lying, shown.verifiedAmountAtomic).title)
    }

    @Test
    fun verifiedFactsComeFromTheRoomsOwnChecks() {
        val base = LiveTradeUiState(tradeCode = "c", trade = trade(role = "seller"))
        assertEquals(VerifiedFacts(), verifiedFactsOf(base, null))
        val v = verifiedFactsOf(base.copy(ruling = RulingCheck.Verified(RulingSummary("seller", 1, true))), "abcd")
        assertEquals(VerifiedFacts("seller", null, true, "abcd", null), v)
        assertEquals("bad-signature", verifiedFactsOf(base.copy(ruling = RulingCheck.Refused("bad-signature")), null).escrowRefusal)
        val run = EscrowRunView(
            EscrowRunPhase.READY, null, false, null, null, null, null, null, null, false, null, false, "buyer",
            restitution = Restitution("addr", BigInteger.ONE),
            afterRefundRuling = VerifiedAfterRefund("seller-returns-fiat", 2, AR_AMOUNT),
        )
        val r = verifiedFactsOf(base.copy(escrowRun = run), null)
        assertEquals("buyer", r.escrowWinner)
        assertEquals(VerifiedAfterRefund("seller-returns-fiat", 2, AR_AMOUNT), r.afterRefund)
        assertEquals(VerifiedAfterRefund("seller-returns-fiat", 2, AR_AMOUNT), verifiedFactsOf(base.copy(trade = trade(role = "buyer"), escrowRun = run), null).afterRefund)
        assertNull(verifiedFactsOf(base.copy(escrowRun = run.copy(afterRefundRuling = null)), null).afterRefund)
        // The run's status carries it through to the view unchanged.
        val status = com.x2f.demo.core.state.EscrowRunStatus(afterRefundRuling = VerifiedAfterRefund("no-action", 1, AR_AMOUNT))
        assertEquals(VerifiedAfterRefund("no-action", 1, AR_AMOUNT), EscrowRunView.of(status).afterRefundRuling)
        // Run mode: the run's verified statement pays this device's own confirmed address, so its ending shows.
        val buyerRoom = base.copy(trade = trade(role = "buyer"), escrowRun = run.copy(rulingPaysOwnEnd = "w9Qa"))
        val f = verifiedFactsOf(buyerRoom, "abcd")
        assertTrue(f.paysThisDevice)
        assertEquals("w9Qa", f.ownAddressEnd)
        assertEquals(RulingTrust.Shown("w9Qa"), DisputeRoomRules.rulingTrust(dispute(ruling = ruling("release-to-buyer")), "buyer", f))
        assertEquals("w9Qa", EscrowRunView.of(com.x2f.demo.core.state.EscrowRunStatus(rulingPaysOwnEnd = "w9Qa")).rulingPaysOwnEnd)
        // A run whose statement pays elsewhere: no destination.
        assertFalse(verifiedFactsOf(base.copy(trade = trade(role = "buyer"), escrowRun = run), "abcd").paysThisDevice)
        assertEquals(RulingTrust.Shown(null), DisputeRoomRules.rulingTrust(dispute(ruling = ruling("release-to-buyer")), "buyer", verifiedFactsOf(base.copy(trade = trade(role = "buyer"), escrowRun = run), "abcd")))
        // The room's own check, when it ran, decides (not the run).
        val own = verifiedFactsOf(buyerRoom.copy(ruling = RulingCheck.Verified(RulingSummary("buyer", 1, false))), "abcd")
        assertFalse(own.paysThisDevice)
        assertEquals("abcd", own.ownAddressEnd)
    }

    @Test
    fun theDestinationNeverNamesTheApisWalletAppAndSaysSentOnceExecuted() {
        // The API's walletApp ("cake") is not verified on this device: always "your wallet".
        assertEquals("Goes to your wallet, address ending …k3Fz.", DisputeRoomRules.destinationLine(false, "k3Fz"))
        assertEquals("Sent to your wallet, address ending …k3Fz.", DisputeRoomRules.destinationLine(true, "k3Fz"))
    }

    // ----- The appeal --------------------------------------------------------------------------

    @Test
    fun theAppealWindowIsOpenStrictlyBeforeItsDeadlineOnTheServerClock() {
        val until = t("2026-12-06T12:00:00.000Z")
        val d = dispute(status = "ruled", ruling = ruling())
        assertEquals(Appeal.Open(until, 48), DisputeRoomRules.appeal(d, "buyer", "sam", until - 1, null))
        assertEquals(Appeal.Closed("6 Dec 2026, 12:00 UTC"), DisputeRoomRules.appeal(d, "buyer", "sam", until, null))
        assertEquals(Appeal.Open(until, 72), DisputeRoomRules.appeal(d.copy(appealWindowH = 72), "seller", "sam", until - 1, null))
        assertEquals(Appeal.Open(until, DisputeRoomRules.APPEAL_WINDOW_H), DisputeRoomRules.appeal(d.copy(appealWindowH = 0), "seller", "sam", 0, null))
        assertEquals(Appeal.Final, DisputeRoomRules.appeal(d.copy(status = "final"), "buyer", "sam", 0, null))
        assertEquals(Appeal.Final, DisputeRoomRules.appeal(dispute(status = "ruled", ruling = ruling(appealUntil = null)), "buyer", "sam", 0, null))
        assertEquals(Appeal.Final, DisputeRoomRules.appeal(dispute(status = "final", ruling = ruling(round = 2, appealUntil = null)), "buyer", "sam", 0, null))
        assertEquals(Appeal.Final, DisputeRoomRules.appeal(dispute(), "buyer", "sam", 0, null))
        assertEquals(Appeal.Final, DisputeRoomRules.appeal(dispute(status = "ruled", ruling = ruling(appealUntil = "nonsense")), "buyer", "sam", 0, null))
    }

    @Test
    fun anAppealInIsSaidForEachSide() {
        val mine = dispute(status = "appealed", ruling = ruling(), appeal = AppealMarkDto("buyer", NOW), appealWaiting = true)
        assertEquals(
            Appeal.Sent(
                "Appeal sent. A second moderator will look at it. If they overturn the ruling, you get a lien until you pay the trade's XMR back.",
                "Your appeal is waiting for an independent reviewer.",
            ),
            DisputeRoomRules.appeal(mine, "buyer", "sam", 0, "release-to-buyer"),
        )
        assertEquals(
            Appeal.Sent(
                "sam appealed. A second moderator will look at it. If they overturn the ruling, the other trader gets a lien until they pay the trade's XMR back.",
                "The appeal is waiting for an independent reviewer.",
            ),
            DisputeRoomRules.appeal(mine, "seller", "sam", 0, "release-to-buyer"),
        )
        assertEquals(
            "Appeal sent. A second moderator will look at it. The XMR has already moved; if they overturn the ruling, the other trader gets a lien until they pay it back.",
            DisputeRoomRules.appealSentText(dispute(ruling = ruling(executedAt = NOW), appeal = AppealMarkDto("seller", NOW)), "seller", "sam", "release-to-buyer"),
        )
        assertEquals(
            "sam appealed. A second moderator will look at it. The XMR has already moved; if they overturn the ruling, you get a lien until you pay it back.",
            DisputeRoomRules.appealSentText(dispute(ruling = ruling(executedAt = NOW), appeal = AppealMarkDto("seller", NOW)), "buyer", "sam", "release-to-buyer"),
        )
        assertEquals("Appeal sent. A second moderator will decide.", DisputeRoomRules.appealSentText(dispute(afterRefund = true, ruling = ruling("no-action"), appeal = AppealMarkDto("buyer", NOW)), "buyer", "sam", "no-action"))
        assertEquals("Appeal sent. A second moderator will look at it.", DisputeRoomRules.appealSentText(dispute(ruling = ruling("no-action"), appeal = AppealMarkDto("buyer", NOW)), "buyer", "sam", "no-action"))
        assertNull((DisputeRoomRules.appeal(mine.copy(appealWaiting = false), "buyer", "sam", 0, null) as Appeal.Sent).waiting)
    }

    @Test
    fun anAppealInSaysNothingOfAnOutcomeThisDeviceDidNotVerify() {
        // The API says the XMR moved to the buyer; this device verified nothing (Pending) or another winner (Refused).
        val d = dispute(status = "appealed", ruling = ruling(executedAt = NOW), appeal = AppealMarkDto("seller", NOW))
        for (trust in listOf(RulingTrust.Pending, RulingTrust.Refused("outcome-differs"), RulingTrust.Refused("bad-signature"))) {
            val outcome = DisputeRoomRules.verifiedOutcome(d, trust)
            assertNull(outcome)
            for (role in listOf("buyer", "seller")) {
                val text = (DisputeRoomRules.appeal(d, role, "sam", 0, outcome) as Appeal.Sent).text
                assertEquals(if (role == "seller") "Appeal sent. A second moderator will look at it." else "sam appealed. A second moderator will look at it.", text)
                assertFalse(text, text.contains("already moved") || text.contains("lien"))
            }
        }
        // Verified: the API's outcome is the one shown, with its receiver and lien.
        assertEquals("release-to-buyer", DisputeRoomRules.verifiedOutcome(d, RulingTrust.Shown(null)))
        assertTrue((DisputeRoomRules.appeal(d, "buyer", "sam", 0, "release-to-buyer") as Appeal.Sent).text.contains("you get a lien"))
        assertNull(DisputeRoomRules.verifiedOutcome(dispute(), RulingTrust.Shown(null)))
    }

    @Test
    fun theAppealReasonNeedsTenCharactersOnceTrimmed() {
        assertFalse(DisputeRoomRules.appealReady("  123456789  "))
        assertTrue(DisputeRoomRules.appealReady(" 1234567890 "))
        assertTrue(DisputeRoomRules.appealReady("x".repeat(1000)))
        assertFalse(DisputeRoomRules.appealReady("x".repeat(1001)))
    }

    @Test
    fun theWindowSentenceCarriesTheLienOnlyForAVerifiedPayingOutcome() {
        val until = t("2026-12-06T12:00:00.000Z")
        val base = "Either of you can appeal until 6 Dec 2026, 12:00 UTC (48 h). An appeal goes to a senior moderator or the owner who hasn't seen this case."
        val end = " There is one appeal per dispute, and its decision is final."
        assertEquals(base + end, DisputeRoomRules.appealWindowText(until, 48, null, "buyer", "sam"))
        assertEquals(base + end, DisputeRoomRules.appealWindowText(until, 48, "no-action", "buyer", "sam"))
        assertEquals(base + " If an appeal overturns the ruling, you get a lien. You can't trade until you pay the trade's XMR back." + end, DisputeRoomRules.appealWindowText(until, 48, "release-to-buyer", "buyer", "sam"))
        assertEquals(base + " If an appeal overturns the ruling, sam gets a lien until they pay the trade's XMR back." + end, DisputeRoomRules.appealWindowText(until, 48, "refund-to-seller", "buyer", "sam"))
    }

    @Test
    fun fileAppealShowsStrictlyBeforeTheTradeViewsDeadline() {
        val until = "2026-12-06T12:00:00.000Z"
        assertTrue(DisputeRoomRules.appealOpen(until, t(until) - 1))
        assertFalse(DisputeRoomRules.appealOpen(until, t(until)))
        assertFalse(DisputeRoomRules.appealOpen(null, 0))
        assertFalse(DisputeRoomRules.appealOpen("soon", 0))
        assertEquals("Don't agree with the moderator's decision? You can appeal until 6 Dec 2026, 12:00 UTC.", DisputeRoomRules.fileAppealLine(until))
    }

    // ----- Do not pay ----------------------------------------------------------------------------

    @Test
    fun theBuyerWhoHasNotPaidMustNotPayWhoeverOpenedIt() {
        assertTrue(DisputeRoomRules.mustNotPay(trade(role = "buyer", disputeBy = "seller")))
        assertTrue(DisputeRoomRules.mustNotPay(trade(role = "buyer", disputeBy = "buyer")))
        assertFalse(DisputeRoomRules.mustNotPay(trade(role = "seller")))
        assertFalse(DisputeRoomRules.mustNotPay(trade(role = "buyer", paidAt = NOW)))
        assertFalse(DisputeRoomRules.mustNotPay(trade(role = "buyer", state = "secured")))
        assertFalse(DisputeRoomRules.mustNotPay(trade(role = "buyer", disputeBy = null)))
        assertEquals("X2F", DisputeRoomRules.openerOf(trade(disputeBy = "system")))
        assertEquals("You", DisputeRoomRules.openerOf(trade(disputeBy = "buyer")))
        assertEquals("sam", DisputeRoomRules.openerOf(trade(disputeBy = "seller")))
        assertEquals("Paused: sam opened a dispute. Don't send any payment.", DisputeRoomRules.DoNotPay.paused("sam"))
        assertEquals(
            "sam opened a dispute and a moderator has been called in. Don't send money to sam by Revolut or any other way. \"I've paid\" is paused until the moderator tells you what happens next.",
            DisputeRoomRules.DoNotPay.body("sam", "sam", DisputeRoomRules.methodName("REVOLUT")),
        )
        assertEquals("not-a-method", DisputeRoomRules.methodName("not-a-method"))
    }

    // ----- The room's reads and the appeal call (LiveDisputeRoom) -----------------------------

    private class FakeCalls : DisputeRoomCalls {
        val posts = mutableListOf<String>()
        var reads = ArrayDeque<() -> DisputeViewDto?>()
        var appealAnswer: () -> DisputeViewDto? = { null }
        var appealGate: CompletableDeferred<Unit>? = null
        /** The next read waits for this (once). */
        var readGate: CompletableDeferred<Unit>? = null

        override suspend fun read(code: String): DisputeViewDto? {
            synchronized(posts) { posts += "read" }
            readGate?.let { g ->
                readGate = null
                g.await()
            }
            return reads.removeFirstOrNull()?.invoke() ?: throw IllegalStateException("no read queued")
        }

        override suspend fun appeal(code: String, why: String): DisputeViewDto? {
            synchronized(posts) { posts += "appeal:$why" }
            appealGate?.await()
            return appealAnswer()
        }
    }

    private fun apiError(status: Int, code: String) =
        X2fApiException(status, X2fApiError.from(ApiErrorBody(error = code), null), ApiErrorBody(error = code), "POST", "/v1/trades/c/appeal")

    private class Clock(var ms: Long) {
        fun advance(by: Long) {
            ms += by
        }
    }

    private fun room(calls: FakeCalls, tradeView: TradeViewDto, clock: Clock, refreshed: MutableList<Int> = mutableListOf()) = LiveDisputeRoom(
        code = tradeView.code,
        calls = calls,
        trade = { tradeView },
        serverNow = { clock.ms },
        refresh = { synchronized(refreshed) { refreshed += 1 } },
        ownAddressEnd = { "k3Fz" },
    )

    private fun postsOf(c: FakeCalls): List<String> = synchronized(c.posts) { c.posts.toList() }

    @Test
    fun aFailedFirstReadShowsTheRoomFromTheTradeAndAFailedReReadKeepsTheLast() = runBlocking {
        val calls = FakeCalls()
        val tv = trade()
        val r = room(calls, tv, Clock(t(NOW)))
        assertFalse(r.state.value.read)
        calls.reads.addLast { throw apiError(500, "server") }
        r.onTrade(tv)
        assertTrue(r.state.value.read)
        assertNull(r.state.value.dispute)
        assertTrue(DisputeRoomRules.screenFor(tv, r.state.value.dispute, false) is Screen.Room)
        val d = dispute(moderator = mod)
        calls.reads.addLast { d }
        r.onTrade(tv)
        assertEquals(d, r.state.value.dispute)
        assertEquals("k3Fz", r.state.value.ownAddressEnd)
        calls.reads.addLast { throw apiError(503, "down") }
        r.onTrade(tv)
        assertEquals(d, r.state.value.dispute)
    }

    @Test
    fun theDisputeIsReadAgainAtMostOncePerIntervalWhileTheTradeStaysTheSameAndAtOnceWhenItChanges() = runBlocking {
        val calls = FakeCalls()
        val clock = Clock(1_000_000)
        val tv = trade()
        val r = LiveDisputeRoom(tv.code, calls, { tv }, { clock.ms }, minReadMs = 15_000, clockMs = { clock.ms })
        repeat(4) { calls.reads.addLast { dispute() } }
        r.onTrade(tv)
        clock.advance(14_999)
        r.onTrade(tv)
        assertEquals(1, postsOf(calls).size)
        clock.advance(1)
        r.onTrade(tv)
        assertEquals(2, postsOf(calls).size)
        // A changed state or dispute mark reads at once.
        r.onTrade(tv.copy(state = "released"))
        assertEquals(3, postsOf(calls).size)
        // A failed read does not count as one: the next view reads again.
        calls.reads.clear()
        calls.reads.addLast { throw apiError(503, "down") }
        clock.advance(15_000)
        r.onTrade(tv)
        calls.reads.addLast { dispute(moderator = mod) }
        r.onTrade(tv)
        assertEquals(5, postsOf(calls).size)
        assertEquals(mod, r.state.value.dispute?.moderator)
    }

    @Test
    fun aTradeWithNoDisputeIsNeverReadAndForgetsTheLast() = runBlocking {
        val calls = FakeCalls()
        val r = room(calls, trade(), Clock(t(NOW)))
        calls.reads.addLast { dispute() }
        r.onTrade(trade())
        r.onTrade(trade(state = "released", disputeBy = null))
        assertNull(r.state.value.dispute)
        assertEquals(listOf("read"), postsOf(calls))
        // A closed trade with a dispute mark is read (its ruling and appeal).
        calls.reads.addLast { dispute(status = "ruled", ruling = ruling()) }
        r.onTrade(trade(state = "released"))
        assertEquals("ruled", r.state.value.dispute?.status)
    }

    @Test
    fun anAppealIsSentOnlyWhileTheWindowIsOpenByTheServerClock() = runBlocking {
        val calls = FakeCalls()
        val clock = Clock(t(NOW))
        val tv = trade()
        val refreshed = mutableListOf<Int>()
        val r = room(calls, tv, clock, refreshed)
        assertEquals(LiveActionResult.Refused("not-loaded"), r.appeal("a good long reason"))
        assertEquals("This trade couldn't be loaded. Try again in a moment.", r.state.value.appealError)
        calls.reads.addLast { dispute(status = "ruled", ruling = ruling()) }
        r.onTrade(tv)
        assertEquals(LiveActionResult.Refused("bad-why"), r.appeal(" too short "))
        assertEquals("Say why in 10 to 1000 characters.", r.state.value.appealError)
        clock.advance(t("2026-12-06T12:00:00.000Z") - clock.ms)
        assertEquals(LiveActionResult.Refused("appeal-not-open"), r.appeal("a good long reason"))
        assertEquals("The time for this has passed.", r.state.value.appealError)
        clock.advance(-1)
        val answered = dispute(status = "appealed", ruling = ruling(), appeal = AppealMarkDto("buyer", NOW))
        calls.appealAnswer = { answered }
        assertEquals(LiveActionResult.Done, r.appeal("a good long reason"))
        assertEquals(answered, r.state.value.dispute)
        assertFalse(r.state.value.appealing)
        assertNull(r.state.value.appealError)
        assertEquals(listOf("read", "appeal:a good long reason"), postsOf(calls))
        assertEquals(1, synchronized(refreshed) { refreshed.size })
        // One appeal per dispute: the answer shows it, so no second one is sent.
        assertEquals(LiveActionResult.Refused("appeal-not-open"), r.appeal("another good reason"))
        assertEquals("This trade can't take that right now.", r.state.value.appealError)
        assertEquals(2, postsOf(calls).size)
    }

    @Test
    fun aRefusedAppealKeepsTheFormWithItsLineAndA409ReadsTheDisputeAgain() = runBlocking {
        val calls = FakeCalls()
        val tv = trade()
        val refreshed = mutableListOf<Int>()
        val r = room(calls, tv, Clock(t(NOW)), refreshed)
        calls.reads.addLast { dispute(status = "ruled", ruling = ruling()) }
        r.onTrade(tv)
        calls.appealAnswer = { throw apiError(409, "too-late") }
        val closed = dispute(status = "final", ruling = ruling())
        calls.reads.addLast { closed }
        assertEquals(LiveActionResult.Failed("too-late"), r.appeal("a good long reason"))
        assertEquals("The time for this has passed.", r.state.value.appealError)
        assertEquals(closed, r.state.value.dispute)
        assertFalse(r.state.value.appealing)
        assertTrue(synchronized(refreshed) { refreshed.isEmpty() })
        // A network failure: the generic line, no re-read; then a retry clears the line.
        calls.reads.addLast { dispute(status = "ruled", ruling = ruling()) }
        r.onTrade(tv)
        calls.appealAnswer = { throw java.io.IOException("offline") }
        assertEquals(LiveActionResult.Failed("network"), r.appeal("a good long reason"))
        assertEquals("Something went wrong. Try again in a moment.", r.state.value.appealError)
        val n = postsOf(calls).count { it == "read" }
        calls.appealAnswer = { dispute(status = "appealed", ruling = ruling(), appeal = AppealMarkDto("buyer", NOW)) }
        assertEquals(LiveActionResult.Done, r.appeal("a good long reason"))
        assertNull(r.state.value.appealError)
        assertEquals(n, postsOf(calls).count { it == "read" })
    }

    @Test
    fun a204AppealReadsTheDisputeAgain() = runBlocking {
        val calls = FakeCalls()
        val tv = trade()
        val r = room(calls, tv, Clock(t(NOW)))
        calls.reads.addLast { dispute(status = "ruled", ruling = ruling()) }
        r.onTrade(tv)
        calls.appealAnswer = { null }
        val after = dispute(status = "appealed", ruling = ruling(), appeal = AppealMarkDto("buyer", NOW))
        calls.reads.addLast { after }
        assertEquals(LiveActionResult.Done, r.appeal("a good long reason"))
        assertEquals(after, r.state.value.dispute)
    }

    @Test
    fun oneAppealAtATime() = runBlocking {
        val calls = FakeCalls()
        val tv = trade()
        val r = room(calls, tv, Clock(t(NOW)))
        calls.reads.addLast { dispute(status = "ruled", ruling = ruling()) }
        r.onTrade(tv)
        val gate = CompletableDeferred<Unit>()
        calls.appealGate = gate
        calls.appealAnswer = { dispute(status = "appealed", ruling = ruling(), appeal = AppealMarkDto("buyer", NOW)) }
        val first = async { r.appeal("a good long reason") }
        while (!r.state.value.appealing) yield()
        assertEquals(LiveActionResult.Refused("busy"), r.appeal("a good long reason"))
        assertEquals("Another step on this trade is still running. Try again when it's done.", r.state.value.appealError)
        gate.complete(Unit)
        assertEquals(LiveActionResult.Done, first.await())
        assertNull(r.state.value.appealError)
        assertEquals(1, postsOf(calls).count { it.startsWith("appeal:") })
    }

    @Test
    fun aReadThatStartedBeforeTheAppealsAnswerNeverBringsTheFormBack() = runBlocking {
        val calls = FakeCalls()
        val tv = trade()
        val r = room(calls, tv, Clock(t(NOW)))
        calls.reads.addLast { dispute(status = "ruled", ruling = ruling()) }
        r.onTrade(tv)
        // A re-read is on its way; the server answers it with the dispute from before the appeal.
        val gate = CompletableDeferred<Unit>()
        calls.readGate = gate
        calls.reads.addLast { dispute(status = "ruled", ruling = ruling()) }
        val stale = async { r.onTrade(tv, force = true) }
        while (postsOf(calls).count { it == "read" } < 2) yield()
        val answered = dispute(status = "appealed", ruling = ruling(), appeal = AppealMarkDto("buyer", NOW))
        calls.appealAnswer = { answered }
        // The answer waits for the read under way (its epoch check and update are one step under the read lock).
        val sent = async { r.appeal("a good long reason") }
        while (postsOf(calls).none { it.startsWith("appeal:") }) yield()
        repeat(20) { yield() }
        assertTrue("the answer is not applied while a read is under way", r.state.value.appealing)
        assertEquals("ruled", r.state.value.dispute?.status)
        gate.complete(Unit)
        stale.await()
        assertEquals(LiveActionResult.Done, sent.await())
        assertEquals(answered, r.state.value.dispute)
        assertFalse(r.state.value.appealing)
        // A read that starts after the answer is taken as usual.
        val later = answered.copy(status = "final")
        calls.reads.addLast { later }
        r.onTrade(tv, force = true)
        assertEquals(later, r.state.value.dispute)
    }
}
