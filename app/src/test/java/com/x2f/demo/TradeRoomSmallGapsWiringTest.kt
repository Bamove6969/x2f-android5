package com.x2f.demo

import com.x2f.demo.core.escrow.ConfirmedDealRecord
import com.x2f.demo.core.escrow.ConfirmedTradeRecord
import com.x2f.demo.core.escrow.LocalEscrowStore
import com.x2f.demo.core.escrow.LocalEscrowVault
import com.x2f.demo.core.escrow.WalletEngineMode
import com.x2f.demo.core.escrow.selectEscrowWalletEngine
import com.x2f.demo.core.network.X2fApiEndpoints
import com.x2f.demo.core.network.X2fSite
import com.x2f.demo.core.network.X2fStreamSignal
import com.x2f.demo.core.network.X2fStreamState
import com.x2f.demo.core.state.DeviceLiveTradeEscrowSource
import com.x2f.demo.core.state.EscrowRunAction
import com.x2f.demo.core.state.EscrowRunHandle
import com.x2f.demo.core.state.EscrowRunPhase
import com.x2f.demo.core.state.EscrowRunSource
import com.x2f.demo.core.state.EscrowRunStatus
import com.x2f.demo.core.state.FailedEscrowRuns
import com.x2f.demo.core.state.FeeWallets
import com.x2f.demo.core.state.LiveTradeEventSource
import com.x2f.demo.core.state.LiveTradeViewModel
import com.x2f.demo.core.state.TradeLocalMarks
import com.x2f.demo.core.state.UnavailableLiveChatCodec
import com.x2f.demo.core.state.WarnKind
import io.ktor.client.engine.mock.MockEngine
import io.ktor.client.engine.mock.respond
import io.ktor.http.Headers
import io.ktor.http.HttpHeaders
import io.ktor.http.HttpStatusCode
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.emptyFlow
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.Timeout

/** Gaps 10 and 11 in the live room: the view model feeds every trade view to the self-destruct watch and holds the warnings. */
class TradeRoomSmallGapsWiringTest {
    @get:Rule val timeout: Timeout = Timeout.seconds(30)

    private val code = "WXYZ-2345-6789-ABCD"
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Unconfined)
    @Volatile private var funding = ""
    @Volatile private var received = "0"

    @After fun tearDown() = scope.cancel()

    private object Events : LiveTradeEventSource {
        override val state: StateFlow<X2fStreamState> = MutableStateFlow(X2fStreamState.Idle)
        override val signals: Flow<X2fStreamSignal> = emptyFlow()
        override val resync: StateFlow<X2fStreamSignal.Resync?> = MutableStateFlow(null)
    }

    private class EscrowVault : LocalEscrowVault {
        val values = java.util.concurrent.ConcurrentHashMap<String, String>()
        override fun read(key: String): String? = values[key]
        override fun contains(key: String): Boolean = values.containsKey(key)
        override fun write(key: String, value: String) { values[key] = value }
    }

    private fun api(): X2fApiEndpoints {
        val json = Headers.build { append(HttpHeaders.ContentType, "application/json") }
        val engine = MockEngine { req ->
            if (req.url.encodedPath == "/v1/trades/$code") {
                respond(
                    """{"code":"$code","role":"seller","poster":"seller","state":"released","counterparty":{"tradeTag":"sam"},
                    "methodId":"zelle","amountAtomic":"1","fiatCents":"1","lockedRate":{"currency":"USD","centsPerXmr":"1"},
                    "maxFiatCents":"1","receivedAtomic":"$received","takenAt":"2026-10-30T00:00:00.000Z","closedAt":"2026-11-01T00:00:00.000Z",
                    "deleteAt":"2026-12-01T00:00:00.000Z"$funding,"serverNow":"2026-12-04T00:00:00.000Z"}""",
                    HttpStatusCode.OK, json,
                )
            } else {
                respond("""{"error":"not-found"}""", HttpStatusCode.NotFound, json)
            }
        }
        return X2fApiEndpoints(trader = X2fSite(baseUrlProvider = { "https://x2f.example" }), engine = engine)
    }

    private fun vm(marks: TradeLocalMarks?, runs: EscrowRunSource? = null) = LiveTradeViewModel(
        code, api(), Events, selectEscrowWalletEngine(WalletEngineMode.NATIVE_MONERO_JNI), DeviceLiveTradeEscrowSource(LocalEscrowStore(EscrowVault())),
        UnavailableLiveChatCodec, "11".repeat(32), FeeWallets("fee", "payroll"), scope = scope, escrowRuns = runs, localMarks = marks,
        escrowOpenRetryMs = 10,
    )

    /** A run source whose run for the trade reports [status]; a null [status]: the device holds no run for it. */
    private class Runs(val status: MutableStateFlow<EscrowRunStatus>?) : EscrowRunSource {
        override suspend fun open(code: String): EscrowRunHandle? = status?.let { s ->
            object : EscrowRunHandle {
                override val status: StateFlow<EscrowRunStatus> = s
                override suspend fun act(action: EscrowRunAction) = Unit
            }
        }
        override fun close(code: String) = Unit
    }

    /** A run source whose open fails [failures] times (then answers like [then]); counts the asks. */
    private class FailingRuns(val failures: Int, val then: EscrowRunSource) : EscrowRunSource {
        val asks = java.util.concurrent.atomic.AtomicInteger()
        override suspend fun open(code: String): EscrowRunHandle? =
            if (asks.incrementAndGet() <= failures) throw IllegalStateException("store unavailable") else then.open(code)
        override fun close(code: String) = Unit
    }

    @Test fun anOpenThatKeepsFailingPurgesNothing() = runBlocking {
        val (vault, marks) = markedVault()
        val runs = FailingRuns(Int.MAX_VALUE, Runs(null))
        val vm = vm(marks, runs)
        withTimeout(10_000) { while (vm.state.value.trade == null || runs.asks.get() < 5) delay(10) }
        delay(300)
        assertFalse(vm.selfDestruct!!.gone.value) // a failed open is no verdict
        assertTrue(vault.entries.keys.any { it.contains("warned") })
    }

    @Test fun anOpenThatFailsThenAnswersIsAskedAgain() = runBlocking {
        val (vault, marks) = markedVault()
        val runs = FailingRuns(3, Runs(null))
        val vm = vm(marks, runs)
        withTimeout(10_000) { while (vm.selfDestruct?.gone?.value != true) delay(10) }
        assertEquals(4, runs.asks.get())
        assertFalse(vault.entries.keys.any { it.contains("warned") })
    }

    /** A vault whose every read throws while [broken] (a locked or failing keystore). */
    private class FlakyVault : LocalEscrowVault {
        val values = java.util.concurrent.ConcurrentHashMap<String, String>()
        @Volatile var broken = false
        val reads = java.util.concurrent.atomic.AtomicInteger()
        override fun read(key: String): String? {
            reads.incrementAndGet()
            if (broken) throw IllegalStateException("vault read failed")
            return values[key]
        }
        override fun contains(key: String): Boolean {
            if (broken) throw IllegalStateException("vault read failed")
            return values.containsKey(key)
        }
        override fun write(key: String, value: String) { values[key] = value }
    }

    @Test fun failedRunsOverAVaultThatCannotBeReadPurgeNothingUntilTheVaultAnswers() = runBlocking {
        // PR #67 review B1: `unavailable` from the confirmed-trade read is no answer, never "no run here".
        val store = FlakyVault().also { it.broken = true }
        val (vault, marks) = markedVault()
        val vm = vm(marks, FailedEscrowRuns(LocalEscrowStore(store)))
        withTimeout(10_000) { while (vm.state.value.trade == null || store.reads.get() < 5) delay(10) }
        delay(300)
        assertFalse(vm.selfDestruct!!.gone.value)
        assertTrue(vault.entries.keys.any { it.contains("warned") })
        // The vault reads again and holds no confirmed trade: now that is the answer, and the purge goes on.
        store.broken = false
        withTimeout(10_000) { while (vm.selfDestruct?.gone?.value != true) delay(10) }
    }

    @Test fun failedRunsOverAVaultThatCannotBeReadOpenTheRunOnceItReadsAgain() = runBlocking {
        val store = FlakyVault()
        runBlocking {
            LocalEscrowStore(store).putConfirmed(
                ConfirmedTradeRecord(code = code, role = "seller", ownAddress = "4OwnAddress", deal = ConfirmedDealRecord("seller", "1000", "USD", "15000", "15000")),
            )
        }
        store.broken = true
        val (_, marks) = markedVault()
        val vm = vm(marks, FailedEscrowRuns(LocalEscrowStore(store)))
        withTimeout(10_000) { while (vm.state.value.trade == null || store.reads.get() < 5) delay(10) }
        delay(100)
        assertNull(vm.state.value.escrowRun)
        assertFalse(vm.selfDestruct!!.gone.value)
        store.broken = false
        withTimeout(10_000) { while (vm.state.value.escrowRun?.error != "escrow-failed") delay(10) }
    }

    @Test fun anErrorBeforeVerifyingPurgesNothing() = runBlocking {
        val status = MutableStateFlow(EscrowRunStatus(phase = EscrowRunPhase.REGISTERING, role = "seller"))
        val (vault, marks) = markedVault()
        val vm = vm(marks, Runs(status))
        withTimeout(10_000) { while (vm.state.value.trade == null || vm.state.value.escrowRun == null) delay(10) }
        status.value = EscrowRunStatus(phase = EscrowRunPhase.ERROR, error = "escrow-failed", retryable = true, role = "seller")
        withTimeout(10_000) { while (vm.state.value.escrowRun?.phase != EscrowRunPhase.ERROR) delay(10) }
        delay(300)
        assertFalse(vm.selfDestruct!!.gone.value)
        assertTrue(vault.entries.keys.any { it.contains("warned") })
    }

    @Test fun anErrorAfterVerifyingIsAVerdict() = runBlocking {
        // While setting up, the run's address differs from the view's: the room is broken (no purge) until the error
        // clears it, so whatever purges, purges on the error alone.
        funding = ""","funding":{"sellerFundsAtomic":"1","escrowAddress":"8Theirs"}"""
        val status = MutableStateFlow(EscrowRunStatus(phase = EscrowRunPhase.VERIFYING, role = "seller"))
        val (vault, marks) = markedVault()
        val vm = vm(marks, Runs(status))
        withTimeout(10_000) { while (vm.state.value.trade == null || vm.state.value.escrowRun == null) delay(10) }
        status.value = EscrowRunStatus(phase = EscrowRunPhase.SETTING_UP, role = "seller", escrowAddress = "8Mine")
        withTimeout(10_000) { while (vm.state.value.escrowRun?.phase != EscrowRunPhase.SETTING_UP) delay(10) }
        delay(300)
        assertFalse(vm.selfDestruct!!.gone.value)
        status.value = EscrowRunStatus(phase = EscrowRunPhase.ERROR, error = "escrow-failed", retryable = true, role = "seller")
        withTimeout(10_000) { while (vm.selfDestruct?.gone?.value != true) delay(10) }
        assertFalse(vault.entries.keys.any { it.contains("warned") })
    }

    private fun markedVault(): Pair<TradeLocalMarksTest.FakeMarksVault, TradeLocalMarks> {
        val vault = TradeLocalMarksTest.FakeMarksVault()
        val marks = TradeLocalMarks(vault)
        marks.setWarned(WarnKind.RELEASE, code)
        return vault to marks
    }

    @Test fun aRunWhoseVerdictArrivesLaterAsAMismatchPurgesNothing() = runBlocking {
        val status = MutableStateFlow(EscrowRunStatus(phase = EscrowRunPhase.IDLE, role = "seller"))
        val (vault, marks) = markedVault()
        val vm = vm(marks, Runs(status))
        withTimeout(10_000) { while (vm.state.value.trade == null || vm.state.value.escrowRun == null) delay(10) }
        delay(300) // the first view, with its past deleteAt, has been seen while the run is still verifying
        assertFalse(vm.selfDestruct!!.gone.value)
        assertTrue(vault.entries.keys.any { it.contains("warned") })
        status.value = EscrowRunStatus(phase = EscrowRunPhase.ERROR, error = "participants-mismatch", role = "seller")
        withTimeout(10_000) { while (vm.state.value.escrowRun?.error != "participants-mismatch") delay(10) }
        delay(300)
        assertFalse(vm.selfDestruct!!.gone.value)
        assertTrue(vault.entries.keys.any { it.contains("warned") })
    }

    @Test fun aRunWhoseVerdictIsInPurges() = runBlocking {
        val status = MutableStateFlow(EscrowRunStatus(phase = EscrowRunPhase.VERIFYING, role = "seller"))
        val (vault, marks) = markedVault()
        val vm = vm(marks, Runs(status))
        withTimeout(10_000) { while (vm.state.value.trade == null || vm.state.value.escrowRun == null) delay(10) }
        delay(300)
        assertFalse(vm.selfDestruct!!.gone.value)
        status.value = EscrowRunStatus(phase = EscrowRunPhase.DONE, role = "seller")
        withTimeout(10_000) { while (vm.selfDestruct?.gone?.value != true) delay(10) }
        assertFalse(vault.entries.keys.any { it.contains("warned") })
    }

    @Test fun noRunOnThisDeviceIsAVerdict() = runBlocking {
        val (vault, marks) = markedVault()
        val vm = vm(marks, Runs(null))
        withTimeout(10_000) { while (vm.selfDestruct?.gone?.value != true) delay(10) }
        assertFalse(vault.entries.keys.any { it.contains("warned") })
    }

    @Test fun aRoomWhoseTradeSelfDestructedPurgesThisDevicesMarks() = runBlocking {
        val vault = TradeLocalMarksTest.FakeMarksVault()
        val marks = TradeLocalMarks(vault)
        marks.setWarned(WarnKind.RELEASE, code)
        val vm = vm(marks)
        withTimeout(10_000) { while (vm.selfDestruct?.gone?.value != true) delay(10) }
        assertFalse(vault.entries.keys.any { it.contains("warned") })
        assertTrue(vm.releaseWarnings != null)
    }

    @Test fun aRoomWhoseIntegrityCheckFailedDeletesNothing() = runBlocking {
        received = "not-a-number" // seams.ts integrityFailed (SellerFunding.kt fundingIntegrityFailed)
        val vault = TradeLocalMarksTest.FakeMarksVault()
        val marks = TradeLocalMarks(vault)
        marks.setWarned(WarnKind.RELEASE, code)
        val vm = vm(marks)
        withTimeout(10_000) { while (vm.state.value.trade == null) delay(10) }
        delay(200)
        assertFalse(vm.selfDestruct!!.gone.value)
        assertTrue(vault.entries.keys.any { it.contains("warned") })
    }

    @Test fun aRoomWithoutMarksHasNeither() {
        val vm = vm(null)
        assertNull(vm.selfDestruct)
        assertNull(vm.releaseWarnings)
    }
}
