package com.x2f.demo

import com.x2f.demo.core.network.TradeViewDto
import com.x2f.demo.core.network.X2fJson
import com.x2f.demo.core.state.TradeLocalMarks
import com.x2f.demo.core.state.TradeSelfDestruct
import com.x2f.demo.core.state.WarnKind
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.asCoroutineDispatcher
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.Timeout

/** Gap 10: web SelfDestruct.tsx `useSelfDestruct`, on virtual time. */
@OptIn(ExperimentalCoroutinesApi::class)
class TradeSelfDestructTest {
    @get:Rule val timeout: Timeout = Timeout.seconds(30)

    private val vault = TradeLocalMarksTest.FakeMarksVault()
    private val marks = TradeLocalMarks(vault)
    private val code = "WXYZ-2345-6789-ABCD"
    private val warnKey = "x2f.local.warned.release.$code"
    private val closed = "2026-11-01T00:00:00.000Z"
    private val due = "2026-12-01T00:00:00.000Z" // 30 days after the close

    private fun view(serverNow: String, deleteAt: String? = due, state: String = "released", appealUntil: String? = null, absent: Boolean = false): TradeViewDto =
        X2fJson.decodeFromString(
            TradeViewDto.serializer(),
            """{"code":"$code","role":"seller","poster":"seller","state":"$state","counterparty":{"tradeTag":"sam"},
            "methodId":"zelle","amountAtomic":"1","fiatCents":"1","lockedRate":{"currency":"USD","centsPerXmr":"1"},
            "maxFiatCents":"1","receivedAtomic":"0","takenAt":"2026-10-30T00:00:00.000Z","closedAt":"$closed",
            ${if (absent) "" else deleteAt?.let { """"deleteAt":"$it",""" } ?: """"deleteAt":null,"""}${appealUntil?.let { """"appealUntil":"$it",""" } ?: ""}
            "serverNow":"$serverNow"}""",
        )

    private fun TestScope.watcher(): TradeSelfDestruct {
        val d = StandardTestDispatcher(testScheduler)
        return TradeSelfDestruct(code, marks, backgroundScope, monoMs = { testScheduler.currentTime }, io = d)
    }

    @Test fun aPassedDatePurgesAndReportsGone() = runTest {
        marks.setWarned(WarnKind.RELEASE, code)
        val sd = watcher()
        sd.onView(view(serverNow = "2026-12-02T00:00:00.000Z"), broken = false)
        runCurrent()
        assertTrue(sd.gone.value)
        assertFalse(vault.entries.containsKey(warnKey))
        assertNull(marks.deleteAtOf(code))
    }

    @Test fun aComingDateIsRememberedAndPurgedOnTheServerClock() = runTest {
        marks.setWarned(WarnKind.RELEASE, code)
        val sd = watcher()
        sd.onView(view(serverNow = "2026-11-30T23:00:00.000Z"), broken = false)
        runCurrent()
        assertEquals(due, marks.deleteAtOf(code))
        assertFalse(sd.gone.value)
        advanceTimeBy(60 * 60_000L - 1)
        runCurrent()
        assertFalse(sd.gone.value)
        assertTrue(vault.entries.containsKey(warnKey))
        advanceTimeBy(2)
        runCurrent()
        assertTrue(sd.gone.value)
        assertFalse(vault.entries.containsKey(warnKey))
    }

    @Test fun aBrokenRoomDeletesNothing() = runTest {
        marks.setWarned(WarnKind.RELEASE, code)
        val sd = watcher()
        sd.onView(view(serverNow = "2026-12-02T00:00:00.000Z"), broken = true)
        runCurrent()
        assertFalse(sd.gone.value)
        assertNull(marks.deleteAtOf(code))
        assertTrue(vault.entries.containsKey(warnKey))
    }

    @Test fun aViewThatDoesNotShowTheTradeEndedDeletesNothing() = runTest {
        marks.setWarned(WarnKind.RELEASE, code)
        val sd = watcher()
        sd.onView(view(serverNow = "2026-12-02T00:00:00.000Z", state = "disputed"), broken = false)
        sd.onView(view(serverNow = "2026-12-02T00:00:00.000Z", deleteAt = "2026-11-15T00:00:00.000Z"), broken = false)
        sd.onView(view(serverNow = "2026-12-02T00:00:00.000Z", appealUntil = "2026-12-03T00:00:00.000Z"), broken = false)
        runCurrent()
        assertFalse(sd.gone.value)
        assertNull(marks.deleteAtOf(code))
        assertTrue(vault.entries.containsKey(warnKey))
    }

    @Test fun aViewWithNoDateForgetsTheStoredOneAndCancelsTheTimer() = runTest {
        marks.setWarned(WarnKind.RELEASE, code)
        val sd = watcher()
        sd.onView(view(serverNow = "2026-11-30T23:00:00.000Z"), broken = false)
        runCurrent()
        assertEquals(due, marks.deleteAtOf(code))
        sd.onView(view(serverNow = "2026-11-30T23:30:00.000Z", deleteAt = null), broken = false)
        advanceTimeBy(2 * 60 * 60_000L)
        runCurrent()
        assertFalse(sd.gone.value)
        assertNull(marks.deleteAtOf(code))
        assertTrue(vault.entries.containsKey(warnKey))
    }

    @Test fun aFailedPurgeIsNotGoneAndIsTriedAgainOnTheNextView() = runTest {
        marks.setWarned(WarnKind.RELEASE, code)
        vault.failRemoveOf = "warned"
        val sd = watcher()
        sd.onView(view(serverNow = "2026-12-02T00:00:00.000Z"), broken = false)
        runCurrent()
        assertFalse(sd.gone.value)
        assertEquals(due, marks.deleteAtOf(code))
        vault.failRemoveOf = null
        sd.onView(view(serverNow = "2026-12-02T00:00:05.000Z"), broken = false)
        runCurrent()
        assertTrue(sd.gone.value)
        assertNull(marks.deleteAtOf(code))
    }

    @Test fun aViewFromAnOlderApiWithNoDeleteAtFieldChangesNothing() = runTest {
        marks.rememberDeleteAt(code, due)
        marks.setWarned(WarnKind.RELEASE, code)
        val sd = watcher()
        sd.onView(view(serverNow = "2026-12-02T00:00:00.000Z", absent = true), broken = false)
        runCurrent()
        assertFalse(sd.gone.value)
        assertEquals(due, marks.deleteAtOf(code)) // kept: only an explicit null forgets it
        assertTrue(vault.entries.containsKey(warnKey))
    }

    @Test fun theFieldTellsAbsentFromNull() {
        assertFalse(view(serverNow = "2026-12-02T00:00:00.000Z", absent = true).deleteAtKnown)
        val n = view(serverNow = "2026-12-02T00:00:00.000Z", deleteAt = null)
        assertTrue(n.deleteAtKnown)
        assertNull(n.deleteAt)
        assertEquals(due, view(serverNow = "2026-12-02T00:00:00.000Z").deleteAt)
    }

    @Test fun inRunModeTheVerdictIsInOnlyOnceTheRunIsPastVerifying() {
        fun run(p: com.x2f.demo.core.state.EscrowRunPhase) = com.x2f.demo.core.state.EscrowRunView(
            phase = p, error = null, retryable = false, refusal = null, escrowAddress = null, receivedAtomic = null,
            confirmedAtomic = null, amountAtomic = null, fiatCents = null, paidRecorded = false, intentKind = null,
            handedOff = false, rulingWinner = null,
        )
        val ready: (Boolean, Boolean, com.x2f.demo.core.state.EscrowRunView?) -> Boolean = { a, b, c -> com.x2f.demo.core.state.integrityVerdictReady(a, b, c, false) }
        assertTrue(ready(false, false, null)) // no run source: nothing to wait for
        assertTrue(ready(true, true, null)) // the source found no run here
        assertFalse(ready(true, false, null)) // the run's status has not loaded
        for (p in com.x2f.demo.core.state.EscrowRunPhase.entries) {
            val pending = p == com.x2f.demo.core.state.EscrowRunPhase.IDLE || p == com.x2f.demo.core.state.EscrowRunPhase.ERROR ||
                p == com.x2f.demo.core.state.EscrowRunPhase.REGISTERING || p == com.x2f.demo.core.state.EscrowRunPhase.VERIFYING
            assertEquals(p.name, !pending, ready(true, false, run(p)))
            assertEquals(p.name, !pending, com.x2f.demo.core.state.pastVerifying(p))
        }
    }

    @Test fun anErrorIsAVerdictOnlyOnceTheRunWasSeenPastVerifying() {
        val error = com.x2f.demo.core.state.EscrowRunView(
            phase = com.x2f.demo.core.state.EscrowRunPhase.ERROR, error = "escrow-failed", retryable = true, refusal = null,
            escrowAddress = null, receivedAtomic = null, confirmedAtomic = null, amountAtomic = null, fiatCents = null,
            paidRecorded = false, intentKind = null, handedOff = false, rulingWinner = null,
        )
        assertFalse(com.x2f.demo.core.state.integrityVerdictReady(true, false, error, passedVerification = false))
        assertTrue(com.x2f.demo.core.state.integrityVerdictReady(true, false, error, passedVerification = true))
        // Without a run (or without run mode) the flag changes nothing.
        assertTrue(com.x2f.demo.core.state.integrityVerdictReady(true, true, error, passedVerification = false))
        assertTrue(com.x2f.demo.core.state.integrityVerdictReady(false, false, error, passedVerification = false))
    }

    @Test fun noVaultWorkOnTheCallersThread() = runTest {
        val threads = java.util.Collections.synchronizedSet(mutableSetOf<String>())
        val spy = object : com.x2f.demo.core.state.LocalMarksVault {
            override fun keys(): Set<String> = vault.keys().also { threads += Thread.currentThread().name.substringBefore(" @") }
            override fun read(key: String): String? = vault.read(key).also { threads += Thread.currentThread().name.substringBefore(" @") }
            override fun write(key: String, value: String) = vault.write(key, value).also { threads += Thread.currentThread().name.substringBefore(" @") }
            override fun remove(key: String) = vault.remove(key).also { threads += Thread.currentThread().name.substringBefore(" @") }
        }
        val caller = Thread.currentThread().name.substringBefore(" @")
        // The IO thread starts nothing until the gate opens, so the check right after onView is not a race with it:
        // whatever the vault saw by then, onView did on the caller's thread.
        val gate = java.util.concurrent.CountDownLatch(1)
        val exec = java.util.concurrent.Executors.newSingleThreadExecutor { r ->
            Thread({ gate.await(); r.run() }, "marks-io")
        }
        try {
            val io = exec.asCoroutineDispatcher()
            val sd = TradeSelfDestruct(code, TradeLocalMarks(spy), backgroundScope, monoMs = { 0L }, io = io)
            sd.onView(view(serverNow = "2026-12-02T00:00:00.000Z"), broken = false)
            assertTrue(threads.isEmpty()) // onView itself touched nothing
            gate.countDown()
            kotlinx.coroutines.withContext(kotlinx.coroutines.Dispatchers.Default) {
                kotlinx.coroutines.withTimeout(10_000) { sd.gone.first { it } }
            }
            assertFalse(caller in threads) // never on the caller's thread
            assertEquals(setOf("marks-io"), threads.toSet()) // only ever on the IO dispatcher
        } finally {
            gate.countDown()
            exec.shutdownNow()
        }
    }

    @Test fun noReadableServerClockDeletesNothing() = runTest {
        marks.setWarned(WarnKind.RELEASE, code)
        val sd = watcher()
        sd.onView(view(serverNow = "whenever"), broken = false)
        runCurrent()
        assertFalse(sd.gone.value)
        assertTrue(vault.entries.containsKey(warnKey))
    }
}
