package com.x2f.demo

import com.x2f.demo.core.network.LockedRateDto
import com.x2f.demo.core.network.TradeViewDto
import com.x2f.demo.core.network.TraderSummaryDto
import com.x2f.demo.core.network.X2fStreamState
import com.x2f.demo.core.security.EscrowOutcome
import com.x2f.demo.core.security.SENSITIVE_ROUTES
import com.x2f.demo.core.state.LiveChatMessage
import com.x2f.demo.core.state.LiveChatProblem
import com.x2f.demo.core.state.LiveSessionProblem
import com.x2f.demo.core.state.LiveTradeAction
import com.x2f.demo.core.state.LiveTradeUiState
import com.x2f.demo.core.state.ReleaseGate
import com.x2f.demo.core.state.RulingCheck
import com.x2f.demo.core.state.RulingSummary
import com.x2f.demo.model.DemoRoute
import com.x2f.demo.ui.screens.HoldToSignState
import com.x2f.demo.ui.screens.TradeRoomReleaseUi
import com.x2f.demo.ui.screens.TradeRoomRulingUi
import com.x2f.demo.ui.screens.TradeRoomStep
import com.x2f.demo.ui.screens.chatNoticeOf
import com.x2f.demo.ui.screens.formatFiat
import com.x2f.demo.ui.screens.formatXmr
import com.x2f.demo.ui.screens.previewLiveTradeState
import com.x2f.demo.ui.screens.restoredDraft
import com.x2f.demo.ui.screens.tradeRoomUiOf
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class TradeRoomLiveModelTest {

    private fun trade(role: String = "buyer", state: String = "secured") = TradeViewDto(
        code = "ABC-123",
        role = role,
        poster = "seller",
        state = state,
        counterparty = TraderSummaryDto(displayName = "bob"),
        methodId = "sepa",
        amountAtomic = "1500000000000",
        fiatCents = "25000",
        lockedRate = LockedRateDto(currency = "EUR", centsPerXmr = "16666"),
        maxFiatCents = "25000",
        receivedAtomic = "1500000000000",
        takenAt = "2026-01-01T00:00:00Z",
        serverNow = "2026-01-01T00:00:00Z",
    )

    private fun state(
        role: String = "buyer",
        tradeState: String = "secured",
        block: (LiveTradeUiState) -> LiveTradeUiState = { it },
    ) = block(LiveTradeUiState(tradeCode = "ABC-123", loading = false, trade = trade(role, tradeState), stream = X2fStreamState.Connected))

    private fun sellerRuling(round: Int, paysThisDevice: Boolean) =
        RulingCheck.Verified(RulingSummary(winner = "seller", round = round, paysThisDevice = paysThisDevice))

    @Test fun trade_room_route_is_flag_secure() {
        assertTrue(DemoRoute.TRADE_ROOM in SENSITIVE_ROUTES)
    }

    @Test fun loading_state_before_trade() {
        val ui = tradeRoomUiOf(LiveTradeUiState(tradeCode = "abc-123"))
        assertTrue(ui.loading)
        assertEquals("abc-123", ui.code)
        assertNull(ui.counterparty)
        assertEquals("Loading", ui.stateLabel)
        assertEquals(TradeRoomReleaseUi.Hidden, ui.release)
        assertFalse(ui.showMarkPaid)
        assertFalse(ui.canSendChat)
    }

    @Test fun renders_status_and_amounts() {
        val ui = tradeRoomUiOf(state())
        assertFalse(ui.loading)
        assertEquals("bob", ui.counterparty)
        assertEquals("Secured", ui.stateLabel)
        assertEquals(TradeRoomStep.SECURED, ui.step)
        assertEquals("1.5000", ui.xmrAmount)
        assertEquals("250.00 EUR", ui.fiatAmount)
        assertNull(ui.connectionNotice)
        assertFalse(ui.closed)
    }

    @Test fun steps_follow_trade_state() {
        assertEquals(TradeRoomStep.FUNDING, tradeRoomUiOf(state(tradeState = "funding")).step)
        assertEquals(TradeRoomStep.PAID, tradeRoomUiOf(state(tradeState = "paid")).step)
        assertEquals(TradeRoomStep.SETTLING, tradeRoomUiOf(state(tradeState = "settling")).step)
        val released = tradeRoomUiOf(state(tradeState = "released"))
        assertEquals(TradeRoomStep.CLOSED, released.step)
        assertTrue(released.closed)
        assertNull(tradeRoomUiOf(state(tradeState = "disputed")).step)
    }

    @Test fun mark_paid_enabled_only_when_view_model_allows() {
        val open = tradeRoomUiOf(state { it.copy(markPaidBlock = null) })
        assertTrue(open.showMarkPaid)
        assertTrue(open.markPaidEnabled)
        assertNull(open.markPaidBlockedText)

        val locked = tradeRoomUiOf(state { it.copy(markPaidBlock = "payout-not-confirmed") })
        assertTrue(locked.showMarkPaid)
        assertFalse(locked.markPaidEnabled)
        assertEquals("Confirm your payout wallet on this device first. Don't send any money until you have.", locked.markPaidBlockedText)

        val busy = tradeRoomUiOf(state { it.copy(markPaidBlock = null, busy = LiveTradeAction.RELEASE) })
        assertFalse(busy.markPaidEnabled)
        assertEquals("Signing on this device…", busy.busyLabel)

        assertFalse(tradeRoomUiOf(state(role = "seller") { it.copy(markPaidBlock = null) }).showMarkPaid)
        assertFalse(tradeRoomUiOf(state(tradeState = "paid") { it.copy(markPaidBlock = null) }).showMarkPaid)
    }

    @Test fun session_problem_locks_actions() {
        val ui = tradeRoomUiOf(state { it.copy(markPaidBlock = null, sessionProblem = LiveSessionProblem.LoggedOut("not-authenticated", false)) })
        assertTrue(ui.sessionBlocked)
        assertFalse(ui.markPaidEnabled)
        assertFalse(ui.canSendChat)
        assertEquals("Signed out. Sign in again to continue.", ui.connectionNotice)
    }

    @Test fun stream_reconnect_notice() {
        val ui = tradeRoomUiOf(state { it.copy(stream = X2fStreamState.Waiting(2, 1000, X2fStreamState.Reason.NETWORK)) })
        assertEquals("Live updates paused, reconnecting…", ui.connectionNotice)
        assertFalse(ui.sessionBlocked)
    }

    @Test fun release_ready_maps_to_action() {
        val ui = tradeRoomUiOf(state(role = "seller", tradeState = "paid") { it.copy(releaseGate = ReleaseGate.Ready(EscrowOutcome.RELEASE)) })
        val r = ui.release as TradeRoomReleaseUi.Ready
        assertEquals(EscrowOutcome.RELEASE, r.outcome)
        assertFalse(r.needsConfirmation)
        assertEquals("Hold to sign release", r.actionLabel)
    }

    @Test fun foreign_release_needs_explicit_confirmation() {
        val ui = tradeRoomUiOf(state(role = "seller", tradeState = "settling") { it.copy(releaseGate = ReleaseGate.Ready(EscrowOutcome.RELEASE, needsConfirmation = true)) })
        val r = ui.release as TradeRoomReleaseUi.Ready
        assertTrue(r.needsConfirmation)
        assertEquals("Hold to confirm and finish release", r.actionLabel)
    }

    @Test fun ruling_payout_ready_label() {
        val ui = tradeRoomUiOf(state(tradeState = "disputed") { it.copy(releaseGate = ReleaseGate.Ready(EscrowOutcome.DISPUTE_BUYER)) })
        assertEquals("Hold to co-sign ruling payout", (ui.release as TradeRoomReleaseUi.Ready).actionLabel)
    }

    @Test fun payout_set_mismatch_is_shown_blocked() {
        val ui = tradeRoomUiOf(state(role = "seller", tradeState = "paid") { it.copy(releaseGate = ReleaseGate.Blocked("settlement-mismatch")) })
        val b = ui.release as TradeRoomReleaseUi.Blocked
        assertEquals("settlement-mismatch", b.reason)
        assertTrue(b.detail.contains("payout set this device computed"))
    }

    @Test fun quiet_gate_reasons_hide_release() {
        assertEquals(TradeRoomReleaseUi.Hidden, tradeRoomUiOf(state(tradeState = "funding") { it.copy(releaseGate = ReleaseGate.Blocked("wrong-state")) }).release)
        assertEquals(TradeRoomReleaseUi.Hidden, tradeRoomUiOf(state { it.copy(releaseGate = ReleaseGate.Blocked("not-releasable")) }).release)
        assertTrue(tradeRoomUiOf(state(role = "seller") { it.copy(releaseGate = ReleaseGate.Blocked("not-releasable")) }).release is TradeRoomReleaseUi.Blocked)
    }

    @Test fun closed_trade_hides_release_even_if_gate_ready() {
        val ui = tradeRoomUiOf(state(tradeState = "released") { it.copy(releaseGate = ReleaseGate.Ready(EscrowOutcome.RELEASE)) })
        assertEquals(TradeRoomReleaseUi.Hidden, ui.release)
    }

    @Test fun verified_ruling_is_shown_verified() {
        val ui = tradeRoomUiOf(state(tradeState = "disputed") { it.copy(ruling = RulingCheck.Verified(RulingSummary("buyer", 1, paysThisDevice = true))) })
        val r = ui.ruling as TradeRoomRulingUi.Verified
        assertEquals("buyer", r.winner)
        assertEquals(1, r.round)
        assertTrue(r.paysYou)
    }

    @Test fun refused_ruling_is_shown_unverified() {
        val ui = tradeRoomUiOf(state(tradeState = "disputed") { it.copy(ruling = RulingCheck.Refused("bad-signature")) })
        val r = ui.ruling as TradeRoomRulingUi.Unverified
        assertEquals("bad-signature", r.reason)
        assertEquals(TradeRoomRulingUi.Unverifiable, tradeRoomUiOf(state { it.copy(ruling = RulingCheck.NoLocalEscrow) }).ruling)
        assertEquals(TradeRoomRulingUi.Hidden, tradeRoomUiOf(state()).ruling)
    }

    @Test fun payout_prompt_follows_view_model_flag() {
        assertTrue(tradeRoomUiOf(state { it.copy(promptPayoutConfirmation = true) }).payoutPrompt)
        assertFalse(tradeRoomUiOf(state { it.copy(promptPayoutConfirmation = false) }).payoutPrompt)
        // Never widened to the seller.
        assertFalse(tradeRoomUiOf(state(role = "seller") { it.copy(promptPayoutConfirmation = true) }).payoutPrompt)
    }

    @Test fun payout_prompt_shows_glance_and_enables_confirm_only_when_idle() {
        val ui = tradeRoomUiOf(state { it.copy(promptPayoutConfirmation = true, payoutToConfirmGlance = "8BBBBB…BBBBBBBB", payoutPromptToken = "t1") })
        assertEquals("8BBBBB…BBBBBBBB", ui.payoutGlance)
        assertEquals("t1", ui.payoutPromptToken)
        assertTrue(ui.confirmPayoutEnabled)
        assertFalse(tradeRoomUiOf(state { it.copy(promptPayoutConfirmation = true, payoutToConfirmGlance = "8BBBBB…BBBBBBBB", payoutPromptToken = "t1", busy = LiveTradeAction.CONFIRM_PAYOUT) }).confirmPayoutEnabled)
        assertFalse(tradeRoomUiOf(state { it.copy(promptPayoutConfirmation = true, payoutToConfirmGlance = "8BBBBB…BBBBBBBB") }).confirmPayoutEnabled)
        // Nothing to confirm without the address the prompt shows.
        assertFalse(tradeRoomUiOf(state { it.copy(promptPayoutConfirmation = true) }).confirmPayoutEnabled)
        // No prompt: no glance even if one was left over.
        assertNull(tradeRoomUiOf(state(tradeState = "disputed") { it.copy(promptPayoutConfirmation = true, payoutToConfirmGlance = "x", ruling = sellerRuling(1, paysThisDevice = false), payoutPromptToken = "t1") }).payoutGlance)
    }

    @Test fun no_payout_prompt_under_verified_seller_ruling_not_paying_buyer() {
        for (round in 1..2) {
            val ui = tradeRoomUiOf(state(tradeState = "disputed") { it.copy(promptPayoutConfirmation = true, ruling = sellerRuling(round, paysThisDevice = false)) })
            assertFalse("round $round", ui.payoutPrompt)
        }
        // A seller ruling that does pay this device keeps the ViewModel's prompt.
        assertTrue(tradeRoomUiOf(state(tradeState = "disputed") { it.copy(promptPayoutConfirmation = true, ruling = sellerRuling(1, paysThisDevice = true)) }).payoutPrompt)
        // An unverified ruling never suppresses (fail closed).
        assertTrue(tradeRoomUiOf(state(tradeState = "disputed") { it.copy(promptPayoutConfirmation = true, ruling = RulingCheck.Refused("bad-signature")) }).payoutPrompt)
    }

    @Test fun chat_lines_mark_unreadable_messages() {
        val ui = tradeRoomUiOf(
            state {
                it.copy(
                    messages = listOf(
                        LiveChatMessage("1", "seller", mine = false, at = "t1", text = "hi", privateLane = false),
                        LiveChatMessage("2", "buyer", mine = true, at = "t2", text = null, privateLane = true),
                    ),
                )
            },
        )
        assertEquals(2, ui.messages.size)
        assertEquals("seller · t1", ui.messages[0].header)
        assertEquals("hi", ui.messages[0].body)
        assertFalse(ui.messages[0].unreadable)
        // The server's `to` alone never marks a line private: only a verified lane line is (see the lane tests).
        assertEquals("you · t2", ui.messages[1].header)
        assertFalse(ui.messages[1].privateLane)
        assertTrue(ui.messages[1].unreadable)
        assertTrue(ui.messages[1].mine)
    }

    @Test fun formats_amounts() {
        assertEquals("0.2500", formatXmr("250000000000"))
        assertEquals("0.000000000001", formatXmr("1"))
        assertEquals("12.3456789", formatXmr("12345678900000"))
        assertNull(formatXmr("1.5"))
        assertNull(formatXmr("abc"))
        assertEquals("0.05 USD", formatFiat("5", "USD"))
        assertNull(formatFiat("x", "USD"))
    }

    @Test fun preview_state_maps_without_payout_prompt() {
        val ui = tradeRoomUiOf(previewLiveTradeState())
        assertFalse(ui.payoutPrompt)
        assertTrue(ui.ruling is TradeRoomRulingUi.Verified)
    }

    @Test fun verified_buyer_ruling_not_paying_device_keeps_prompt() {
        val ui = tradeRoomUiOf(
            state(tradeState = "disputed") {
                it.copy(promptPayoutConfirmation = true, ruling = RulingCheck.Verified(RulingSummary("buyer", 1, paysThisDevice = false)))
            },
        )
        assertTrue(ui.payoutPrompt)
    }

    @Test fun release_enabled_only_when_ready_idle_and_session_ok() {
        val ready = state(role = "seller", tradeState = "paid") { it.copy(releaseGate = ReleaseGate.Ready(EscrowOutcome.RELEASE)) }
        assertTrue(tradeRoomUiOf(ready).releaseEnabled)
        assertFalse(tradeRoomUiOf(ready.copy(busy = LiveTradeAction.SEND_CHAT)).releaseEnabled)
        assertFalse(tradeRoomUiOf(state(role = "seller", tradeState = "paid") { it.copy(releaseGate = ReleaseGate.Blocked("no-balance")) }).releaseEnabled)

        val blocked = tradeRoomUiOf(ready.copy(sessionProblem = LiveSessionProblem.Blocked(403, "banned")))
        assertFalse(blocked.releaseEnabled)
        // The "matches" card is replaced by the session text.
        val b = blocked.release as TradeRoomReleaseUi.Blocked
        assertEquals("session", b.reason)
        assertEquals("Sign in again before signing anything.", b.detail)
    }

    @Test fun no_settlement_hidden_for_side_that_does_not_start_it() {
        val gate = ReleaseGate.Blocked("no-settlement")
        // Release: the seller starts it.
        assertEquals(TradeRoomReleaseUi.Hidden, tradeRoomUiOf(state(role = "buyer", tradeState = "paid") { it.copy(releaseGate = gate) }).release)
        assertTrue(tradeRoomUiOf(state(role = "seller", tradeState = "paid") { it.copy(releaseGate = gate) }).release is TradeRoomReleaseUi.Blocked)
        // Ruling payout: the verified winner starts it.
        val buyerWins = RulingCheck.Verified(RulingSummary("buyer", 1, paysThisDevice = true))
        assertTrue(tradeRoomUiOf(state(role = "buyer", tradeState = "disputed") { it.copy(releaseGate = gate, ruling = buyerWins) }).release is TradeRoomReleaseUi.Blocked)
        assertEquals(TradeRoomReleaseUi.Hidden, tradeRoomUiOf(state(role = "seller", tradeState = "disputed") { it.copy(releaseGate = gate, ruling = buyerWins) }).release)
    }

    @Test fun hold_completes_only_when_unbroken_and_enabled() {
        val (_, confirm) = HoldToSignState().press(enabled = true).countdownFinished(enabled = true)
        assertTrue(confirm)
    }

    @Test fun hold_never_confirms_without_a_press_or_after_lift() {
        assertFalse(HoldToSignState().countdownFinished(enabled = true).second)
        assertFalse(HoldToSignState().press(enabled = false).countdownFinished(enabled = true).second)
        assertFalse(HoldToSignState().press(enabled = true).lift().countdownFinished(enabled = true).second)
    }

    @Test fun disable_or_reenable_during_hold_never_confirms() {
        // Disabled mid-hold.
        val disabled = HoldToSignState().press(enabled = true).enabledChanged(false)
        assertFalse(disabled.holding)
        assertFalse(disabled.countdownFinished(enabled = false).second)
        // Disabled then re-enabled with no new press: the old hold is gone.
        val reenabled = disabled.enabledChanged(true)
        assertFalse(reenabled.holding)
        assertFalse(reenabled.countdownFinished(enabled = true).second)
        // The gesture was cancelled by the restart (lift from finally), then re-enabled.
        assertFalse(HoldToSignState().press(true).enabledChanged(false).lift().enabledChanged(true).countdownFinished(true).second)
        // Countdown finishing while disabled never confirms, even if the state still says holding.
        assertFalse(HoldToSignState().press(enabled = true).countdownFinished(enabled = false).second)
        // A fresh press after re-enable is a new, valid hold.
        assertTrue(reenabled.press(enabled = true).countdownFinished(enabled = true).second)
    }

    @Test fun verified_ruling_detail_does_not_claim_pinning() {
        val r = tradeRoomUiOf(state(tradeState = "disputed") { it.copy(ruling = RulingCheck.Verified(RulingSummary("buyer", 1, paysThisDevice = true))) }).ruling
        assertEquals("The signed payout set pays your address.", (r as TradeRoomRulingUi.Verified).detail)
    }

    @Test fun chat_problem_is_shown_as_one_plain_line_and_hides_the_composer() {
        val ready = tradeRoomUiOf(state())
        assertNull(ready.chatNotice)
        assertTrue(ready.canSendChat)
        val expected = mapOf(
            // Web ChatPanel's wording.
            LiveChatProblem.SECURITY to ("Security check failed. Don't share payment details in this chat." to true),
            LiveChatProblem.REFUSED to ("This chat couldn't be secured." to true),
            LiveChatProblem.PENDING to ("Securing this chat…" to false),
            LiveChatProblem.OTHER_DEVICE to ("This conversation is open on another device" to false),
            LiveChatProblem.PURGED to ("This chat has been closed." to false),
            "not-found" to ("This chat has been closed." to false),
            LiveChatProblem.NETWORK to ("Couldn't open the chat. Check your connection and try again." to false),
            LiveChatProblem.UNCONFIGURED to ("Chat isn't available in this version of the app." to false),
            "rate-limited" to ("Couldn't open the chat. Check your connection and try again." to false),
        )
        for ((code, want) in expected) {
            val ui = tradeRoomUiOf(state { it.copy(chatProblem = code) })
            val notice = ui.chatNotice!!
            assertEquals(code, notice.code)
            assertEquals(code, want.first, notice.text)
            assertEquals(code, want.second, notice.danger)
            assertFalse(code, ui.canSendChat)
            assertEquals(notice, chatNoticeOf(code))
            // Web ChatPanel: waiting and another device are its plain status line; the rest are alerts.
            assertEquals(code, code == LiveChatProblem.PENDING || code == LiveChatProblem.OTHER_DEVICE, notice.status)
        }
    }

    @Test fun only_a_load_failure_is_kept_off_screen_once_the_chat_has_loaded() {
        for (code in listOf(LiveChatProblem.NETWORK, "rate-limited", "server-error")) assertTrue(code, LiveChatProblem.isLoadFailure(code))
        for (code in listOf(null, LiveChatProblem.SECURITY, LiveChatProblem.REFUSED, LiveChatProblem.PENDING, LiveChatProblem.OTHER_DEVICE, LiveChatProblem.PURGED, LiveChatProblem.NOT_FOUND, LiveChatProblem.UNCONFIGURED)) {
            assertFalse("$code", LiveChatProblem.isLoadFailure(code))
        }
    }

    @Test fun a_purged_chat_keeps_its_lines_on_screen() {
        val ui = tradeRoomUiOf(
            state {
                it.copy(
                    chatProblem = LiveChatProblem.PURGED,
                    messages = listOf(LiveChatMessage("1", "seller", mine = false, at = "t1", text = "hi", privateLane = false)),
                )
            },
        )
        assertEquals(listOf("hi"), ui.messages.map { it.body })
        assertEquals("This chat has been closed.", ui.chatNotice!!.text)
    }

    @Test
    fun aReturnedDraft_comesBackFirst_andWhatWasTypedSinceIsKeptAfterIt() {
        assertEquals("secret", restoredDraft("secret", ""))
        assertEquals("secret and more", restoredDraft("secret", "and more"))
        assertEquals("secret and more", restoredDraft("secret ", "and more"))
        assertEquals("secret and more", restoredDraft("secret", " and more"))
        assertEquals("more", restoredDraft("", "more"))
    }
}
