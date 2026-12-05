package com.x2f.demo

import com.x2f.demo.core.network.AccountMeDto
import com.x2f.demo.core.network.LockedRateDto
import com.x2f.demo.core.network.TradeViewDto
import com.x2f.demo.core.network.TraderSummaryDto
import com.x2f.demo.core.state.LiveAuthError
import com.x2f.demo.core.state.LiveAuthPhase
import com.x2f.demo.core.state.LiveAuthUiState
import com.x2f.demo.core.state.LiveRoomKind
import com.x2f.demo.core.state.MEMBER_KEYS_BOX
import com.x2f.demo.core.state.MemberActs
import com.x2f.demo.core.state.MemberRoomScreen
import com.x2f.demo.core.state.MemberStep
import com.x2f.demo.core.state.MemberTradeLoad
import com.x2f.demo.core.state.MemberTradeRoomState
import com.x2f.demo.core.state.TeamMemberSession
import com.x2f.demo.core.state.actsOf
import com.x2f.demo.core.state.boxesOf
import com.x2f.demo.core.state.liveRoomKindOf
import com.x2f.demo.core.state.liveRoomWaitFailed
import com.x2f.demo.core.state.memberOf
import com.x2f.demo.core.state.memberRoomScreenOf
import com.x2f.demo.core.state.memberStep
import com.x2f.demo.ui.screens.memberSettleLine
import com.x2f.demo.ui.screens.memberStateLine
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonNull
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Assert.assertNull
import org.junit.Test
import java.time.Instant

/** web apps/web/test/memberTradeRoom.test.tsx (the pure parts) and session/member.ts. */
class MemberActsTest {
    private val keys = MEMBER_KEYS_BOX

    private fun json(s: String): JsonElement = Json.parseToJsonElement(s)

    private fun access(vararg ids: String): JsonElement =
        json("""{"name":"Sam","groups":[{"id":"trades","boxes":[${ids.joinToString(",") { """{"id":"$it","ready":true}""" }}]}]}""")

    @Test
    fun eachActNeedsItsOwnBoxAndHoldTradeKeys() {
        assertEquals(MemberActs.NONE, actsOf(listOf("trades-release", "trades-fund", "trades-mark-paid", "trades-upload-proof")))
        assertEquals(MemberActs(fund = false, release = true, uploadProof = false, markPaid = false, keys = true), actsOf(listOf(keys, "trades-release")))
        assertEquals(MemberActs(fund = true, release = false, uploadProof = false, markPaid = false, keys = true), actsOf(listOf(keys, "trades-fund")))
        assertEquals(MemberActs(fund = false, release = false, uploadProof = true, markPaid = false, keys = true), actsOf(listOf(keys, "trades-upload-proof")))
        assertEquals(MemberActs(fund = false, release = false, uploadProof = false, markPaid = true, keys = true), actsOf(listOf(keys, "trades-mark-paid")))
        assertEquals(MemberActs(keys = true), actsOf(listOf(keys)))
        assertEquals(MemberActs.NONE, actsOf(emptyList()))
    }

    @Test
    fun boxesAreReadDefensively() {
        assertEquals(listOf(keys, "trades-fund"), boxesOf(access(keys, "trades-fund")))
        assertEquals(emptyList<String>(), boxesOf(json("""{"groups":[{"boxes":[{"id":"trades-fund","ready":false}]}]}""")))
        assertEquals(emptyList<String>(), boxesOf(null))
        assertEquals(emptyList<String>(), boxesOf(JsonNull))
        assertEquals(emptyList<String>(), boxesOf(json("""[]""")))
        assertEquals(emptyList<String>(), boxesOf(json("""{"groups":{}}""")))
        // Any group counts; a group or box of the wrong shape, an id that is not text, is skipped.
        assertEquals(
            listOf("a", "b", "c", "d"),
            boxesOf(
                json(
                    """{"groups":[{"boxes":[{"id":"a"}]},5,{"boxes":"x"},{"boxes":[null,{"id":7},{"id":"b","ready":true},""" +
                        """{"id":"c","ready":"false"},{"id":"d","ready":null},{"id":"e","ready":false}]}]}""",
                ),
            ),
        )
    }

    @Test
    fun theStepFollowsTheRoleTheStateAndTheBox() {
        val all = actsOf(listOf(keys, "trades-fund", "trades-release", "trades-mark-paid", "trades-upload-proof"))
        for (s in listOf("setup", "funding", "securing")) assertEquals(MemberStep.FUND, memberStep("seller", s, null, all))
        assertEquals(MemberStep.RELEASE, memberStep("seller", "paid", null, all))
        assertEquals(MemberStep.RELEASE, memberStep("seller", "settling", "release", all))
        assertNull(memberStep("seller", "settling", "buyer-cancel", all))
        assertNull(memberStep("seller", "settling", null, all))
        assertNull(memberStep("seller", "secured", null, all))
        for (s in listOf("securing", "secured", "paid")) assertEquals(MemberStep.PAY, memberStep("buyer", s, null, all))
        for (s in listOf("setup", "funding", "settling", "released", "disputed")) assertNull(memberStep("buyer", s, "release", all))
        assertNull(memberStep("seller", "paid", null, actsOf(listOf(keys, "trades-fund"))))
        assertNull(memberStep("seller", "funding", null, actsOf(listOf(keys, "trades-release"))))
        assertNull(memberStep("buyer", "secured", null, actsOf(listOf(keys, "trades-release"))))
        assertEquals(MemberStep.PAY, memberStep("buyer", "secured", null, actsOf(listOf(keys, "trades-upload-proof"))))
        assertEquals(MemberStep.PAY, memberStep("buyer", "paid", null, actsOf(listOf(keys, "trades-mark-paid"))))
        // Without Hold trade keys there is no step at all, whatever the act flags say.
        assertNull(memberStep("seller", "funding", null, MemberActs(fund = true, release = true, uploadProof = true, markPaid = true, keys = false)))
        assertNull(memberStep("buyer", "secured", null, MemberActs(fund = true, release = true, uploadProof = true, markPaid = true, keys = false)))
    }

    @Test
    fun memberOfReadsTheSessionAsTheWebDoes() {
        fun me(member: String?) = AccountMeDto(tradeTag = "acct", member = member?.let(::json))
        assertNull(memberOf(me(null)))
        assertNull(memberOf(me("null")))
        assertNull(memberOf(me("\"sam\"")))
        assertNull(memberOf(me("5")))
        assertNull(memberOf(me("true")))
        assertEquals(TeamMemberSession("Sam", listOf("trades", "offers")), memberOf(me("""{"name":"Sam","roles":["trades",3,"offers",null]}""")))
        assertEquals(TeamMemberSession("", emptyList()), memberOf(me("""{"name":7,"roles":"trades"}""")))
        assertEquals(TeamMemberSession("", emptyList()), memberOf(me("{}")))
        // typeof [] === 'object' on the web: a member all the same.
        assertEquals(TeamMemberSession("", emptyList()), memberOf(me("[]")))
    }

    @Test
    fun aMemberSessionGetsTheMemberRoomAndAnUnknownOneWaits() {
        assertEquals(LiveRoomKind.WAIT, liveRoomKindOf(LiveAuthPhase.Unknown))
        assertEquals(LiveRoomKind.OWNER, liveRoomKindOf(LiveAuthPhase.SignedIn(AccountMeDto(tradeTag = "acct"))))
        assertEquals(LiveRoomKind.OWNER, liveRoomKindOf(LiveAuthPhase.SignedIn(AccountMeDto(tradeTag = "acct", member = JsonNull))))
        assertEquals(LiveRoomKind.MEMBER, liveRoomKindOf(LiveAuthPhase.SignedIn(AccountMeDto(tradeTag = "acct", member = json("""{"name":"Sam"}""")))))
        // Without a full session there is no room at all: a member's session passes through these too.
        assertEquals(LiveRoomKind.NONE, liveRoomKindOf(LiveAuthPhase.LoggedOut))
        assertEquals(LiveRoomKind.NONE, liveRoomKindOf(LiveAuthPhase.SecondMethodRequired))
    }

    @Test
    fun everyPhaseButAFullOwnerSessionKeepsTheOwnersRoomShut() {
        for (phase in NO_SESSION_PHASES) assertEquals("$phase", LiveRoomKind.NONE, liveRoomKindOf(phase))
    }

    @Test
    fun theWaitPaneOffersARetryOnlyWhenTheOneSessionReadFailedAndNothingRuns() {
        val failed = LiveAuthUiState(error = LiveAuthError("network"))
        assertTrue(liveRoomWaitFailed(failed))
        assertFalse(liveRoomWaitFailed(failed.copy(busy = true)))
        assertFalse(liveRoomWaitFailed(LiveAuthUiState()))
        assertFalse(liveRoomWaitFailed(failed.copy(phase = LiveAuthPhase.LoggedOut)))
    }

    // ── the room's view ──

    private fun view(
        code: String = CODE,
        role: String = "seller",
        state: String = "funding",
        settling: String? = null,
        settleBy: String? = null,
        releaseClaimedAt: String? = null,
    ) = TradeViewDto(
        code = code, role = role, poster = "seller", state = state, counterparty = TraderSummaryDto(displayName = "bob"),
        methodId = "sepa", amountAtomic = "1", fiatCents = "1", lockedRate = LockedRateDto(currency = "EUR", centsPerXmr = "1"),
        maxFiatCents = "1", receivedAtomic = "0", settling = settling, settleBy = settleBy, releaseClaimedAt = releaseClaimedAt,
        takenAt = "2026-12-01T00:00:00Z", serverNow = "2026-12-01T00:00:00Z",
    )

    @Test
    fun aViewOfAnotherTradeFailsClosed() {
        assertEquals(MemberRoomScreen.Loading, memberRoomScreenOf(MemberTradeLoad.Loading, CODE))
        assertEquals(MemberRoomScreen.Missing, memberRoomScreenOf(MemberTradeLoad.Missing, CODE))
        assertEquals(MemberRoomScreen.Failed, memberRoomScreenOf(MemberTradeLoad.Failed, CODE))
        val v = view()
        assertEquals(MemberRoomScreen.Ready(v), memberRoomScreenOf(MemberTradeLoad.Ready(v), CODE))
        // Compared normalised: case and dashes do not matter.
        assertEquals(MemberRoomScreen.Ready(v), memberRoomScreenOf(MemberTradeLoad.Ready(v), "abcdefghjkmnpqrs"))
        assertEquals(MemberRoomScreen.Mismatch, memberRoomScreenOf(MemberTradeLoad.Ready(view(code = OTHER)), CODE))
        assertEquals(MemberRoomScreen.Mismatch, memberRoomScreenOf(MemberTradeLoad.Ready(view(code = "nonsense")), CODE))
        assertEquals(MemberRoomScreen.Mismatch, memberRoomScreenOf(MemberTradeLoad.Ready(v), "nonsense"))
    }

    @Test
    fun theStateGivesAStepOnlyOnceTheBoxesAndThisTradesViewAreIn() {
        val all = listOf(keys, "trades-fund")
        assertNull(MemberTradeRoomState(MemberTradeLoad.Ready(view()), boxes = null).step(CODE))
        assertEquals(MemberStep.FUND, MemberTradeRoomState(MemberTradeLoad.Ready(view()), boxes = all).step(CODE))
        assertNull(MemberTradeRoomState(MemberTradeLoad.Ready(view(code = OTHER)), boxes = all).step(CODE))
        assertNull(MemberTradeRoomState(MemberTradeLoad.Loading, boxes = all).step(CODE))
        assertNull(MemberTradeRoomState(MemberTradeLoad.Ready(view()), boxes = emptyList()).step(CODE))
        assertEquals(MemberActs.NONE, MemberTradeRoomState(boxes = null).acts)
    }

    @Test
    fun theStatusLineAndTheMembersNeutralSettleLine() {
        assertEquals("State: setup", memberStateLine("setup"))
        assertEquals("State: a b_c", memberStateLine("a_b_c"))
        val now = Instant.parse("2026-12-01T00:00:00Z").toEpochMilli()
        assertNull(memberSettleLine(view(state = "paid", settleBy = "2026-12-01T01:00:00Z"), now))
        assertEquals(
            "Release sent, waiting for the network",
            memberSettleLine(view(state = "settling", settling = "release", releaseClaimedAt = "2026-11-30T00:00:00Z"), now),
        )
        // A claim shows no countdown even past settleBy.
        assertEquals(
            "Refund sent, waiting for the network",
            memberSettleLine(view(state = "settling", settling = "buyer-cancel", settleBy = "2026-11-30T00:00:00Z", releaseClaimedAt = "x"), now),
        )
        assertEquals("Refund sent, waiting for the network", memberSettleLine(view(state = "settling", settling = null, releaseClaimedAt = "x"), now))
        // The neutral line for every role and kind: a member never signs.
        for (role in listOf("seller", "buyer")) {
            for (kind in listOf("release", "mutual-cancel", "auto-refund")) {
                assertEquals(
                    "Being signed, 52 min left",
                    memberSettleLine(view(role = role, state = "settling", settling = kind, settleBy = "2026-12-01T00:52:00Z"), now),
                )
            }
        }
        assertEquals("Being signed, 1 min left", memberSettleLine(view(state = "settling", settling = "release", settleBy = "2026-12-01T00:00:00.001Z"), now))
        assertNull(memberSettleLine(view(state = "settling", settling = "release", settleBy = "2026-12-01T00:00:00Z"), now))
        assertNull(memberSettleLine(view(state = "settling", settling = "release", settleBy = "not a date"), now))
        assertNull(memberSettleLine(view(state = "settling", settling = "release"), now))
    }

    companion object {
        const val CODE = "ABCD-EFGH-JKMN-PQRS"
        const val OTHER = "WXYZ-2345-6789-ABCD"
    }
}

/** Every phase short of a full session: a member's session can be in any of them (afterSession, 403 terms-required, 401). */
internal val NO_SESSION_PHASES: List<LiveAuthPhase> = listOf(
    LiveAuthPhase.LoggedOut,
    LiveAuthPhase.TermsRequired("2026-01"),
    LiveAuthPhase.SecondMethodRequired,
    LiveAuthPhase.RecoveryCodeMissing,
    LiveAuthPhase.AwaitingApproval("ap1", 42, null),
    LiveAuthPhase.TotpEnrol("ch1", "otpauth://totp/x", "SECRET"),
    LiveAuthPhase.RecoveryCode("code"),
)
