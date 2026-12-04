package com.x2f.demo

import com.x2f.demo.core.network.TradeViewDto
import com.x2f.demo.core.network.X2fApiEndpoints
import com.x2f.demo.core.network.X2fJson
import com.x2f.demo.core.network.X2fSite
import com.x2f.demo.core.security.EscrowOutcome
import com.x2f.demo.core.state.ConfirmKind
import com.x2f.demo.core.state.EndedFacts
import com.x2f.demo.core.state.LocalMarksVault
import com.x2f.demo.core.state.LocalPurgeConfirm
import com.x2f.demo.core.state.ReleaseWarningCopy
import com.x2f.demo.core.state.ReleaseWarnings
import com.x2f.demo.core.state.ServerTradeAnswer
import com.x2f.demo.core.state.TradeLocalMarks
import com.x2f.demo.core.state.WarnKind
import com.x2f.demo.core.state.asLocalPurgeConfirm
import com.x2f.demo.core.state.formatUtcDate
import com.x2f.demo.core.state.selfDestructText
import io.ktor.client.engine.mock.MockEngine
import io.ktor.client.engine.mock.respond
import io.ktor.http.Headers
import io.ktor.http.HttpHeaders
import io.ktor.http.HttpStatusCode
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.Timeout

/** Gaps 10 and 11: web chat/localPurge.ts, screens/trade/{warned,confirmSkip,ReleaseWarning,SelfDestruct}. */
class TradeLocalMarksTest {
    @get:Rule val timeout: Timeout = Timeout.seconds(30)

    class FakeMarksVault : LocalMarksVault {
        val entries = LinkedHashMap<String, String>()
        var failWrites = false
        var failRemoveOf: String? = null
        var failKeys = false
        override fun keys(): Set<String> = if (failKeys) throw IllegalStateException("keys") else entries.keys.toSet()
        override fun read(key: String): String? = entries[key]
        override fun write(key: String, value: String) {
            if (failWrites) throw IllegalStateException("vault write failed")
            entries[key] = value
        }
        override fun remove(key: String) {
            if (failRemoveOf != null && key.contains(failRemoveOf!!)) throw IllegalStateException("vault write failed")
            entries.remove(key)
        }
    }

    private val vault = FakeMarksVault()
    private val marks = TradeLocalMarks(vault)
    private val code = "WXYZ-2345-6789-ABCD"
    private val norm = "WXYZ-2345-6789-ABCD"
    private val other = "ABCD-2345-6789-WXYZ"

    private fun ms(iso: String) = TradeLocalMarks.isoMs(iso)!!

    // ── warned.ts ────────────────────────────────────────────────────

    @Test fun warnedOncePerTradeAndPerDevice() {
        assertFalse(marks.warned(WarnKind.RELEASE, code))
        marks.setWarned(WarnKind.RELEASE, code)
        assertTrue(marks.warned(WarnKind.RELEASE, code))
        assertTrue(marks.warned(WarnKind.RELEASE, norm)) // the same trade, however it is written
        assertFalse(marks.warned(WarnKind.RELEASE, other))
        assertEquals("1", vault.entries["x2f.local.warned.release.$norm"])
        // A new process over the same vault still knows.
        assertTrue(TradeLocalMarks(vault).warned(WarnKind.RELEASE, code))
    }

    @Test fun warnedFallsBackToMemoryWhenTheVaultFails() {
        vault.failWrites = true
        marks.setWarned(WarnKind.RELEASE, code)
        assertTrue(marks.warned(WarnKind.RELEASE, code))
        assertFalse(TradeLocalMarks(vault).warned(WarnKind.RELEASE, code))
    }

    // ── confirmSkip.ts ───────────────────────────────────────────────

    @Test fun dontShowAgainBelongsToTheSignedInUser() {
        marks.skipConfirm(ConfirmKind.RELEASE) // unknown user: nothing
        assertFalse(marks.confirmSkipped(ConfirmKind.RELEASE))
        assertTrue(vault.entries.isEmpty())
        marks.setConfirmUser("alice")
        marks.skipConfirm(ConfirmKind.RELEASE)
        assertTrue(marks.confirmSkipped(ConfirmKind.RELEASE))
        assertFalse(marks.confirmSkipped(ConfirmKind.PAID))
        marks.setConfirmUser("bob")
        assertFalse(marks.confirmSkipped(ConfirmKind.RELEASE))
        marks.setConfirmUser("")
        assertFalse(marks.confirmSkipped(ConfirmKind.RELEASE))
        assertEquals("1", vault.entries["x2f.local.noconfirm.release.alice"])
    }

    // ── ReleaseWarning: when it is due ───────────────────────────────

    private fun view(json: String): TradeViewDto = X2fJson.decodeFromString(TradeViewDto.serializer(), json)

    private fun tradeView(
        role: String = "seller",
        state: String = "paid",
        settling: String? = null,
        deleteAt: String? = null,
        closedAt: String? = null,
        dispute: Boolean = false,
    ) = view(
        """{"code":"$code","role":"$role","poster":"seller","state":"$state",
        "counterparty":{"tradeTag":"sam","displayName":"Sam"},"methodId":"zelle","amountAtomic":"1250000000000",
        "fiatCents":"41250","lockedRate":{"currency":"USD","centsPerXmr":"33000"},"maxFiatCents":"41250",
        "receivedAtomic":"0","takenAt":"2026-12-01T00:00:00.000Z","serverNow":"2026-12-01T00:00:00.000Z"
        ${settling?.let { ""","settling":"$it"""" } ?: ""}${deleteAt?.let { ""","deleteAt":"$it"""" } ?: ""}
        ${closedAt?.let { ""","closedAt":"$it"""" } ?: ""}${if (dispute) ""","dispute":{"by":"buyer","at":"2026-12-01T00:00:00.000Z"}""" else ""}}""",
    )

    // The marks' own dispatcher: every vault read and write runs there (review N5), and the test drives it.
    private val scheduler = kotlinx.coroutines.test.TestCoroutineScheduler()
    private val io = kotlinx.coroutines.test.StandardTestDispatcher(scheduler)
    private val wscope = kotlinx.coroutines.CoroutineScope(io)

    private fun warnings(c: String) = ReleaseWarnings(marks, c, wscope, io).also { scheduler.advanceUntilIdle() }

    @Test fun releaseWarningIsDueOncePerTradeForTheSellersOwnRelease() {
        val w = warnings(code)
        val t = tradeView()
        assertTrue(w.due(t, EscrowOutcome.RELEASE, needsConfirmation = false))
        assertFalse(w.due(tradeView(role = "buyer"), EscrowOutcome.RELEASE, false))
        assertFalse(w.due(t, EscrowOutcome.REFUND, false))
        assertFalse(w.due(null, EscrowOutcome.RELEASE, false))
        // A release this device already started: no warning; one it did not start: the warning.
        assertFalse(w.due(tradeView(state = "settling", settling = "release"), EscrowOutcome.RELEASE, false))
        assertTrue(w.due(tradeView(state = "settling", settling = "release"), EscrowOutcome.RELEASE, true))
        assertTrue(w.due(tradeView(state = "settling", settling = "mutual-cancel"), EscrowOutcome.RELEASE, false))
        w.ack(dontShow = false)
        assertFalse(w.due(t, EscrowOutcome.RELEASE, false)) // at once, before the write lands
        assertFalse(vault.entries.containsKey("x2f.local.warned.release.$norm"))
        scheduler.advanceUntilIdle()
        assertEquals("1", vault.entries["x2f.local.warned.release.$norm"])
        assertFalse(warnings(code).due(t, EscrowOutcome.RELEASE, false)) // a new room reads it back
        assertTrue(warnings(other).due(t, EscrowOutcome.RELEASE, false))
        assertFalse(marks.confirmSkipped(ConfirmKind.RELEASE))
    }

    @Test fun neverInADisputedTrade() {
        val w = warnings(code)
        assertFalse(w.due(tradeView(dispute = true), EscrowOutcome.RELEASE, false))
        assertFalse(w.due(tradeView(state = "disputed"), EscrowOutcome.RELEASE, false))
        assertFalse(w.due(tradeView(state = "disputed"), EscrowOutcome.RELEASE, true))
    }

    @Test fun dontShowAgainSkipsTheWarningOnEveryTradeForThatUser() {
        val w = warnings(code)
        w.setConfirmUser("alice")
        scheduler.advanceUntilIdle()
        w.ack(dontShow = true)
        scheduler.advanceUntilIdle()
        val o = warnings(other)
        o.setConfirmUser("alice")
        scheduler.advanceUntilIdle()
        assertFalse(o.due(tradeView(), EscrowOutcome.RELEASE, false))
        o.setConfirmUser("bob")
        assertFalse(o.passed.value) // the tick is the account's: cleared at once for another one
        scheduler.advanceUntilIdle()
        assertTrue(o.due(tradeView(), EscrowOutcome.RELEASE, false))
    }

    @Test fun theMarksAreReadOnlyOnTheirDispatcherAndShowTheWarningUntilLoaded() {
        marks.setWarned(WarnKind.RELEASE, code)
        val fresh = TradeLocalMarks(vault) // a new process: only the vault knows
        // The scope runs on a dispatcher of its own that never advances: only [io] may do the reads.
        val elsewhere = kotlinx.coroutines.CoroutineScope(kotlinx.coroutines.test.StandardTestDispatcher(kotlinx.coroutines.test.TestCoroutineScheduler()))
        val w = ReleaseWarnings(fresh, code, elsewhere, io)
        // Nothing read yet on the caller's thread: the warning still counts as due (the safe side).
        assertTrue(w.due(tradeView(), EscrowOutcome.RELEASE, false))
        scheduler.advanceUntilIdle()
        assertFalse(w.due(tradeView(), EscrowOutcome.RELEASE, false))
    }

    @Test fun theCardsOkReleasesOnlyWhileEnabledAndStillDue() {
        val w = warnings(code)
        val t = tradeView()
        val hook = com.x2f.demo.ui.screens.ReleaseWarningHook(
            due = { o, n -> w.due(t, o, n) },
            copy = ReleaseWarnings.copyOf(t, null, null),
            ack = w::ack,
        )
        assertFalse(hook.confirm(false, releaseEnabled = false, EscrowOutcome.RELEASE, false))
        assertTrue(w.due(t, EscrowOutcome.RELEASE, false)) // nothing kept for a refused OK
        assertFalse(hook.confirm(false, true, EscrowOutcome.REFUND, false))
        assertTrue(hook.confirm(false, true, EscrowOutcome.RELEASE, false))
        assertFalse(hook.confirm(false, true, EscrowOutcome.RELEASE, false)) // no longer due: a second OK does nothing
    }

    @Test fun releaseWarningCopyIsTheWebs() {
        val c = ReleaseWarnings.copyOf(tradeView(), "1.2500", "412.50 USD")
        assertEquals("Is the 412.50 USD really in your account?", c.title)
        assertEquals("Once released, the 1.2500 XMR (about 412.50 USD) goes to sam and can't be taken back.", c.finality)
        assertEquals("Check your own bank or Zelle app, not a screenshot. Screenshots can be faked.", c.check)
        val none = ReleaseWarningCopy(null, null, "sam", "Zelle")
        assertEquals("Is the payment really in your account?", none.title)
        assertEquals("Once released, the XMR goes to sam and can't be taken back.", none.finality)
    }

    // ── SelfDestruct.tsx text ────────────────────────────────────────

    @Test fun selfDestructLine() {
        assertNull(selfDestructText(tradeView()))
        assertEquals("This trade self-destructs on 6 Jan 2027.", selfDestructText(tradeView(deleteAt = "2027-01-06T23:59:00.000Z")))
        assertEquals("Kept until 6 Jan 2027 because a dispute was opened.", selfDestructText(tradeView(deleteAt = "2027-01-06T00:00:00.000Z", dispute = true)))
        assertNull(selfDestructText("not a date", false))
        assertEquals("28 Feb 2027", formatUtcDate("2027-03-01T00:30:00+01:00"))
    }

    // ── localPurge.ts: endedForLocalPurge ────────────────────────────

    @Test fun endedOnlyForAViewThatShowsTheTradeEnded() {
        val closed = "2026-11-01T00:00:00.000Z"
        val at30 = "2026-12-01T00:00:00.000Z"
        val now = ms("2026-12-02T00:00:00.000Z")
        assertTrue(TradeLocalMarks.endedForLocalPurge(EndedFacts("released", closed, at30, null), now))
        for (s in listOf("refunded", "cancelled", "lapsed")) assertTrue(TradeLocalMarks.endedForLocalPurge(EndedFacts(s, closed, at30, null), now))
        assertFalse(TradeLocalMarks.endedForLocalPurge(EndedFacts("disputed", closed, at30, null), now))
        assertFalse(TradeLocalMarks.endedForLocalPurge(EndedFacts("released", null, at30, null), now))
        assertFalse(TradeLocalMarks.endedForLocalPurge(EndedFacts("released", closed, null, null), now))
        // A date sooner than 30 days after the close is never trusted.
        assertFalse(TradeLocalMarks.endedForLocalPurge(EndedFacts("released", closed, "2026-11-30T23:59:59.999Z", null), now))
        // A ruling still open to appeal keeps everything; one whose window passed does not.
        assertFalse(TradeLocalMarks.endedForLocalPurge(EndedFacts("released", closed, at30, "2026-12-03T00:00:00.000Z"), now))
        assertTrue(TradeLocalMarks.endedForLocalPurge(EndedFacts("released", closed, at30, "2026-12-02T00:00:00.000Z"), now))
    }

    // ── localPurge.ts: the date map and the purge ────────────────────

    @Test fun rememberAndForgetTheDate() {
        marks.rememberDeleteAt(code, "2026-12-01T00:00:00.000Z")
        marks.rememberDeleteAt(other, "nonsense")
        assertEquals("2026-12-01T00:00:00.000Z", marks.deleteAtOf(code))
        assertNull(marks.deleteAtOf(other))
        assertEquals(listOf(norm), marks.localPurgeDue(ms("2026-12-01T00:00:00.000Z")))
        assertEquals(emptyList<String>(), marks.localPurgeDue(ms("2026-11-30T23:59:59.999Z")))
        marks.rememberDeleteAt(code, null)
        assertNull(marks.deleteAtOf(code))
        assertFalse(vault.entries.containsKey(TradeLocalMarks.DELETE_AT_KEY))
    }

    @Test fun aCorruptDateMapIsDroppedNotTrusted() {
        vault.entries[TradeLocalMarks.DELETE_AT_KEY] = """{"$norm":"2026-12-01T00:00:00.000Z","X":"junk","Y":5}"""
        assertEquals(listOf(norm), marks.localPurgeDue(Long.MAX_VALUE))
        vault.entries[TradeLocalMarks.DELETE_AT_KEY] = "[1,2]"
        assertEquals(emptyList<String>(), marks.localPurgeDue(Long.MAX_VALUE))
    }

    @Test fun thePurgeErasesExactlyThisTradesMarks() = runBlocking {
        marks.setWarned(WarnKind.RELEASE, code)
        marks.setWarned(WarnKind.RELEASE, other)
        marks.rememberDeleteAt(code, "2026-12-01T00:00:00.000Z")
        marks.rememberDeleteAt(other, "2026-12-02T00:00:00.000Z")
        marks.setConfirmUser("alice")
        marks.skipConfirm(ConfirmKind.RELEASE)
        // What the web's purge never touches: the chat and escrow stores (they share the Keystore vault here).
        vault.entries["x2f.chat.record.v1.$norm"] = "chat"
        vault.entries["escrow_run_v1_$norm"] = "escrow"
        vault.entries["x2f.localx.$norm"] = "not ours"
        val seen = mutableListOf<String>()
        marks.registerLocalPurge("fund") { seen += it }
        assertTrue(marks.purgeTradeLocally(code))
        assertEquals(listOf(norm), seen)
        assertFalse(vault.entries.containsKey("x2f.local.warned.release.$norm"))
        assertNull(marks.deleteAtOf(code))
        assertEquals("2026-12-02T00:00:00.000Z", marks.deleteAtOf(other))
        assertTrue(vault.entries.containsKey("x2f.local.warned.release.$other"))
        assertEquals("1", vault.entries["x2f.local.noconfirm.release.alice"])
        assertEquals("chat", vault.entries["x2f.chat.record.v1.$norm"])
        assertEquals("escrow", vault.entries["escrow_run_v1_$norm"])
        assertEquals("not ours", vault.entries["x2f.localx.$norm"])
    }

    @Test fun aFailedRemovalIsNeverReportedDoneAndKeepsTheDate() = runBlocking {
        marks.setWarned(WarnKind.RELEASE, code)
        marks.rememberDeleteAt(code, "2026-12-01T00:00:00.000Z")
        vault.failRemoveOf = "warned"
        assertFalse(marks.purgeTradeLocally(code))
        assertEquals("2026-12-01T00:00:00.000Z", marks.deleteAtOf(code))
        vault.failRemoveOf = null
        assertTrue(marks.purgeTradeLocally(code))
        assertNull(marks.deleteAtOf(code))
    }

    @Test fun aFailedDeleterOrListingIsNeverReportedDone() = runBlocking {
        marks.setWarned(WarnKind.RELEASE, code)
        marks.rememberDeleteAt(code, "2026-12-01T00:00:00.000Z")
        val unregister = marks.registerLocalPurge("broken") { throw IllegalStateException("store") }
        assertFalse(marks.purgeTradeLocally(code))
        // The others still went; the date stays for the retry.
        assertFalse(vault.entries.containsKey("x2f.local.warned.release.$norm"))
        assertEquals("2026-12-01T00:00:00.000Z", marks.deleteAtOf(code))
        unregister()
        vault.failKeys = true
        assertFalse(marks.purgeTradeLocally(code))
        vault.failKeys = false
        marks.rememberDeleteAt(other, "2026-12-02T00:00:00.000Z")
        vault.failWrites = true // the date map cannot be rewritten
        assertFalse(marks.purgeTradeLocally(code))
        assertEquals("2026-12-01T00:00:00.000Z", marks.deleteAtOf(code))
        vault.failWrites = false
        assertTrue(marks.purgeTradeLocally(code))
    }

    private class PartyVault(val forgets: Boolean = true) : com.x2f.demo.core.escrow.SignalsVault {
        val values = LinkedHashMap<String, String>()
        override fun read(key: String): String? = values[key]
        override fun contains(key: String): Boolean = values.containsKey(key)
        override fun write(key: String, value: String) { values[key] = value }
        override fun erase(key: String): Boolean = forgets.also { if (it) values.remove(key) }
    }

    @Test fun thePurgeDropsThisTradesFundingMarksAndNothingElseOfTheParty() = runBlocking {
        val party = PartyVault()
        val fund = com.x2f.demo.core.state.FundMarkStore(party)
        fund.set(code, com.x2f.demo.core.state.FundMark.OPENED)
        fund.set(code, com.x2f.demo.core.state.FundMark.FUNDED)
        fund.set(other, com.x2f.demo.core.state.FundMark.OPENED)
        party.values["escrow_run_v1_$norm"] = "escrow"
        marks.registerLocalPurge("fund", com.x2f.demo.core.state.fundMarksDeleter(party))
        assertTrue(marks.purgeTradeLocally(code))
        assertEquals(setOf("x2f.fund.opened.$other", "escrow_run_v1_$norm"), party.values.keys)
    }

    @Test fun aFundingMarkThatCannotBeErasedFailsThePurge() = runBlocking {
        val party = PartyVault(forgets = false)
        com.x2f.demo.core.state.FundMarkStore(party).set(code, com.x2f.demo.core.state.FundMark.OPENED)
        marks.rememberDeleteAt(code, "2026-12-01T00:00:00.000Z")
        marks.registerLocalPurge("fund", com.x2f.demo.core.state.fundMarksDeleter(party))
        assertFalse(marks.purgeTradeLocally(code))
        assertEquals("2026-12-01T00:00:00.000Z", marks.deleteAtOf(code))
    }

    // ── localPurge.ts: the start-up purge ────────────────────────────

    private class Confirm(val now: Long?, val answers: Map<String, ServerTradeAnswer>) : LocalPurgeConfirm {
        val asked = mutableListOf<String>()
        var nowAsked = 0
        override suspend fun serverNow(): Long? = now.also { nowAsked++ }
        override suspend fun trade(code: String): ServerTradeAnswer = answers[code].also { asked += code } ?: ServerTradeAnswer.Unknown
    }

    private fun ended(deleteAt: String?, serverNow: String, state: String = "released", appealUntil: String? = null) =
        ServerTradeAnswer.View(deleteAt, serverNow, EndedFacts(state, "2026-11-01T00:00:00.000Z", deleteAt, appealUntil))

    @Test fun nothingStoredMeansNoRequest() = runBlocking {
        val c = Confirm(0, emptyMap())
        assertEquals(emptyList<String>(), marks.runConfirmedLocalPurge(c))
        assertEquals(0, c.nowAsked)
    }

    @Test fun noServerClockKeepsEverything() = runBlocking {
        marks.rememberDeleteAt(code, "2026-12-01T00:00:00.000Z")
        val c = Confirm(null, mapOf(norm to ServerTradeAnswer.Gone))
        assertEquals(emptyList<String>(), marks.runConfirmedLocalPurge(c))
        assertTrue(c.asked.isEmpty())
        assertEquals("2026-12-01T00:00:00.000Z", marks.deleteAtOf(code))
    }

    @Test fun startUpPurgeGoesOnlyOnTheServersWord() = runBlocking {
        val a = "AAAA-2345-6789-ABCD"
        val b = "BBBB-2345-6789-ABCD"
        val c = "CCCC-2345-6789-ABCD"
        val d = "DDDD-2345-6789-ABCD"
        val e = "EEEE-2345-6789-ABCD"
        val f = "FFFF-2345-6789-ABCD"
        val past = "2026-12-01T00:00:00.000Z"
        val srv = "2026-12-05T00:00:00.000Z"
        for (x in listOf(a, b, c, d, e, f)) {
            marks.rememberDeleteAt(x, past)
            marks.setWarned(WarnKind.RELEASE, x)
        }
        marks.rememberDeleteAt(code, "2027-01-01T00:00:00.000Z") // not due by the server clock: not even asked
        val n = { x: String -> x }
        val conf = Confirm(
            ms(srv),
            mapOf(
                n(a) to ServerTradeAnswer.Gone,
                n(b) to ended(past, srv),
                n(c) to ended(past, srv, state = "disputed"), // a past date on a view that does not show it ended
                n(d) to ended(null, srv), // escalated again: forgotten, kept
                n(e) to ended("2027-02-01T00:00:00.000Z", srv), // a later date: remembered
                n(f) to ServerTradeAnswer.Unknown,
            ),
        )
        assertEquals(listOf(n(a), n(b)), marks.runConfirmedLocalPurge(conf))
        assertFalse(conf.asked.contains(norm))
        assertFalse(vault.entries.containsKey("x2f.local.warned.release.${n(a)}"))
        assertFalse(vault.entries.containsKey("x2f.local.warned.release.${n(b)}"))
        for (x in listOf(c, d, e, f)) assertTrue(vault.entries.containsKey("x2f.local.warned.release.${n(x)}"))
        assertEquals(past, marks.deleteAtOf(c))
        assertNull(marks.deleteAtOf(d))
        assertEquals("2027-02-01T00:00:00.000Z", marks.deleteAtOf(e))
        assertEquals(past, marks.deleteAtOf(f))
    }

    @Test fun startUpPurgeNeverReportsAFailedPurge() = runBlocking {
        marks.rememberDeleteAt(code, "2026-12-01T00:00:00.000Z")
        marks.setWarned(WarnKind.RELEASE, code)
        vault.failRemoveOf = "warned"
        val conf = Confirm(ms("2026-12-05T00:00:00.000Z"), mapOf(norm to ServerTradeAnswer.Gone))
        assertEquals(emptyList<String>(), marks.runConfirmedLocalPurge(conf))
        assertEquals("2026-12-01T00:00:00.000Z", marks.deleteAtOf(code))
    }

    // ── the API seam ─────────────────────────────────────────────────

    @Test fun apiConfirmReadsTheServerClockAndOnlyA404IsGone() = runBlocking {
        val json = Headers.build { append(HttpHeaders.ContentType, "application/json") }
        val engine = MockEngine { req ->
            when (req.url.encodedPath) {
                "/v1/news" -> respond("""{"items":[],"serverNow":"2026-12-05T00:00:00.000Z"}""", HttpStatusCode.OK, json)
                "/v1/trades/GONE" -> respond("""{"error":"not-found"}""", HttpStatusCode.NotFound, json)
                "/v1/trades/DOWN" -> respond("""{"error":"internal"}""", HttpStatusCode.InternalServerError, json)
                "/v1/trades/AUTH" -> respond("""{"error":"unauthorized"}""", HttpStatusCode.Unauthorized, json)
                else -> respond(
                    """{"code":"$code","role":"seller","poster":"seller","state":"released","counterparty":{"tradeTag":"sam"},
                    "methodId":"zelle","amountAtomic":"1","fiatCents":"1","lockedRate":{"currency":"USD","centsPerXmr":"1"},
                    "maxFiatCents":"1","receivedAtomic":"0","takenAt":"2026-11-01T00:00:00.000Z","closedAt":"2026-11-01T00:00:00.000Z",
                    "deleteAt":"2026-12-01T00:00:00.000Z","serverNow":"2026-12-05T00:00:00.000Z"}""",
                    HttpStatusCode.OK, json,
                )
            }
        }
        val api = X2fApiEndpoints(trader = X2fSite(baseUrlProvider = { "https://x2f.example" }), engine = engine)
        val c = api.asLocalPurgeConfirm()
        assertEquals(ms("2026-12-05T00:00:00.000Z"), c.serverNow())
        assertEquals(ServerTradeAnswer.Gone, c.trade("GONE"))
        assertEquals(ServerTradeAnswer.Unknown, c.trade("DOWN"))
        assertEquals(ServerTradeAnswer.Unknown, c.trade("AUTH"))
        val v = c.trade(norm) as ServerTradeAnswer.View
        assertEquals("2026-12-01T00:00:00.000Z", v.deleteAt)
        assertEquals(EndedFacts("released", "2026-11-01T00:00:00.000Z", "2026-12-01T00:00:00.000Z", null), v.facts)
        api.close()
    }
}
