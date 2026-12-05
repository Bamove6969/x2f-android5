package com.x2f.demo

import com.x2f.demo.core.network.ApiErrorBody
import com.x2f.demo.core.network.WalletDto
import com.x2f.demo.core.network.X2fApiError
import com.x2f.demo.core.network.X2fApiException
import com.x2f.demo.core.security.RecordCheck
import com.x2f.demo.core.security.WalletRecords
import com.x2f.demo.core.state.RenameCopy
import com.x2f.demo.core.state.WALLET_NAME_HELP
import com.x2f.demo.core.state.WalletLabelProblem
import com.x2f.demo.core.state.WalletRow
import com.x2f.demo.core.state.WalletRowStatus
import com.x2f.demo.core.state.WalletsCopy
import com.x2f.demo.core.state.WalletsScreenApi
import com.x2f.demo.core.state.WalletsViewModel
import com.x2f.demo.core.state.cleanWalletLabel
import com.x2f.demo.core.state.makeDefaultError
import com.x2f.demo.core.state.renameError
import com.x2f.demo.core.state.renameReady
import com.x2f.demo.core.state.walletRowsOf
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.cancel
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.runCurrent
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/** Settings, Your wallets (web Wallets.tsx, WalletRename.tsx, walletsCopy.ts). */
@OptIn(ExperimentalCoroutinesApi::class)
class WalletsModelTest {
    private val scope = TestScope(StandardTestDispatcher())

    @After
    fun tearDown() = scope.cancel()

    private fun wallet(
        id: String = "w1",
        label: String = "Savings",
        address: String? = A1,
        usable: Boolean = true,
        oneTime: Boolean = false,
        isDefault: Boolean = false,
        inUse: String? = null,
        usableFrom: String = "2026-12-06T15:00:00Z",
    ) = WalletDto(
        id = id, app = "cake", label = label, address = address, addressEnd = (address ?: A1).takeLast(6), usableFrom = usableFrom,
        usable = usable, oneTime = oneTime, isDefault = isDefault, inUseByTrade = inUse,
    )

    private fun refusal(status: Int, code: String, retry: Long? = null): X2fApiException {
        val body = ApiErrorBody(error = code, retryAfterSeconds = retry)
        return X2fApiException(status, X2fApiError.from(body, null), body, "PUT", "/v1/wallets/w1")
    }

    // ── rows ──

    @Test
    fun aRowSaysItsStatusAsTheWebDoes() {
        assertEquals(WalletRowStatus("Ready", waiting = false, note = null), WalletRow(wallet(), true).status)
        assertEquals(WalletRowStatus("Waiting", waiting = true, note = "Until 6 Dec 2026, 15:00 UTC"), WalletRow(wallet(usable = false), true).status)
        // In use wins over Ready and Waiting.
        assertEquals(
            WalletRowStatus(WalletsCopy.IN_USE_WORD, waiting = true, note = WalletsCopy.inUseNote("ABCD-EFGH")),
            WalletRow(wallet(usable = true, inUse = "ABCD-EFGH"), true).status,
        )
        assertEquals("…${A1.takeLast(6)}", WalletRow(wallet(), true).addressLine)
        assertEquals("…${A1.takeLast(6)} · One trade only · Default", WalletRow(wallet(oneTime = true, isDefault = true), true).addressLine)
    }

    @Test
    fun onlyASavedReadyMatchingNonDefaultWalletMayBeTheDefault_andOnlyAnOpenOneRenamed() {
        assertTrue(WalletRow(wallet(), true).canMakeDefault)
        assertFalse(WalletRow(wallet(isDefault = true), true).canMakeDefault)
        assertFalse(WalletRow(wallet(oneTime = true), true).canMakeDefault)
        assertFalse(WalletRow(wallet(usable = false), true).canMakeDefault)
        assertFalse(WalletRow(wallet(), matches = false).canMakeDefault)
        assertTrue(WalletRow(wallet(), true).canRename)
        assertFalse(WalletRow(wallet(inUse = "ABCD-EFGH"), true).canRename)
    }

    @Test
    fun rowsMatchOnlyUnderAReadableRecordAndAnAddress() {
        val list = listOf(wallet("w1", address = A1), wallet("w2", address = A2), wallet("w3", address = null))
        val swapped = RecordCheck { id, _ -> id != "w2" }
        assertEquals(listOf(true, false, false), walletRowsOf(list, swapped).map { it.matches })
        // Records unreadable: no row matches (fails closed: nothing offered as the default).
        assertEquals(listOf(false, false, false), walletRowsOf(list, null).map { it.matches })
    }

    // ── the name ──

    @Test
    fun theRenameTakesAnAllowedChangedName() {
        assertEquals("Spending", cleanWalletLabel("  Spending "))
        assertNull(cleanWalletLabel("Default"))
        assertNull(cleanWalletLabel(""))
        assertTrue(renameReady("Spending", "Savings"))
        assertFalse(renameReady(" Savings ", "Savings"))
        assertFalse(renameReady("Ready", "Savings"))
        // Not the end of one of the account's addresses.
        assertFalse(renameReady("x${A1.takeLast(6)}", "Savings", listOf(A1)))
    }

    @Test
    fun theWritesSayTheWebsSentences() {
        assertEquals(RenameCopy.GONE, renameError(refusal(404, "not-found"), "Spending", emptyList()))
        assertEquals(WALLET_NAME_HELP.getValue(WalletLabelProblem.STATUS), renameError(refusal(400, "bad-request"), "Ready", emptyList()))
        assertEquals(RenameCopy.FAILED, renameError(refusal(400, "bad-request"), "Spending", emptyList()))
        assertEquals(RenameCopy.CAPPED, renameError(refusal(429, "slow-down", 60), "Spending", emptyList()))
        assertEquals("That step has expired. Start again.", renameError(refusal(400, "challenge-expired"), "Spending", emptyList()))
        assertEquals(RenameCopy.FAILED, renameError(IllegalStateException("offline"), "Spending", emptyList()))
        assertEquals(WalletsCopy.MAKE_DEFAULT_WAITING, makeDefaultError(refusal(409, "wallet-not-ready")))
        assertEquals(WalletsCopy.MAKE_DEFAULT_FAILED, makeDefaultError(refusal(500, "internal")))
    }

    // ── the view model ──

    private class Api(var list: () -> List<WalletDto>) : WalletsScreenApi {
        var reads = 0
        val calls = mutableListOf<String>()
        var fail: Throwable? = null
        var gate: CompletableDeferred<Unit>? = null
        override suspend fun list(): List<WalletDto> {
            reads++
            return list.invoke()
        }

        private suspend fun write(what: String) {
            calls += what
            gate?.await()
            fail?.let { throw it }
        }

        override suspend fun remove(id: String) = write("remove $id")
        override suspend fun setDefault(id: String) = write("default $id")
        override suspend fun rename(id: String, label: String) = write("rename $id $label")
    }

    private class Records(var check: () -> RecordCheck) : WalletRecords {
        override suspend fun check(): RecordCheck = check.invoke()
        override suspend fun resetUnreadable(): Boolean = false
    }

    private val all = RecordCheck { _, _ -> true }

    private fun vm(api: Api, records: Records = Records { all }) = WalletsViewModel(api, records, scope).also { scope.runCurrent() }

    @Test
    fun theListIsReadWithOneRecordCheck_andAFailedReadSaysSo() {
        val api = Api { listOf(wallet("w1"), wallet("w2", address = A2)) }
        val m = vm(api, Records { RecordCheck { id, _ -> id == "w1" } })
        assertEquals(listOf("w1", "w2"), m.state.value.rows!!.map { it.wallet.id })
        assertEquals(listOf(true, false), m.state.value.rows!!.map { it.matches })
        assertFalse(m.state.value.loadFailed)

        val failing = Api { throw IllegalStateException("offline") }
        val f = vm(failing)
        assertTrue(f.state.value.loadFailed)
        assertNull(f.state.value.rows)
        failing.list = { listOf(wallet()) }
        f.load()
        scope.runCurrent()
        assertFalse(f.state.value.loadFailed)
        assertEquals(1, f.state.value.rows!!.size)
    }

    @Test
    fun unreadableRecordsMatchNoRow() {
        val m = vm(Api { listOf(wallet()) }, Records { throw IllegalStateException("vault") })
        assertEquals(listOf(false), m.state.value.rows!!.map { it.matches })
        assertFalse(m.state.value.rows!!.single().canMakeDefault)
    }

    @Test
    fun removeDropsTheRowOnlyWhenTheApiTookIt() {
        val api = Api { listOf(wallet("w1"), wallet("w2", address = A2)) }
        val m = vm(api)
        api.fail = IllegalStateException("offline")
        m.remove("w1")
        scope.runCurrent()
        assertEquals(WalletsCopy.REMOVE_FAILED, m.state.value.error)
        assertEquals(2, m.state.value.rows!!.size)
        api.fail = null
        m.remove("w1")
        scope.runCurrent()
        assertNull(m.state.value.error)
        assertEquals(listOf("w2"), m.state.value.rows!!.map { it.wallet.id })
        assertEquals(listOf("remove w1", "remove w1"), api.calls)
    }

    @Test
    fun makeDefaultReadsTheListAgain_orSaysWhyNot() {
        var defaultId: String? = null
        val api = Api { listOf(wallet("w1", isDefault = defaultId == "w1"), wallet("w2", address = A2, isDefault = defaultId == "w2")) }
        val m = vm(api)
        assertEquals(1, api.reads)
        defaultId = "w2"
        m.makeDefault("w2")
        scope.runCurrent()
        assertEquals(listOf("default w2"), api.calls)
        assertEquals(2, api.reads)
        assertTrue(m.state.value.rows!!.single { it.wallet.id == "w2" }.wallet.isDefault)
        // Already the default: nothing is sent.
        m.makeDefault("w2")
        scope.runCurrent()
        assertEquals(listOf("default w2"), api.calls)
        api.fail = refusal(409, "wallet-not-ready")
        m.makeDefault("w1")
        scope.runCurrent()
        assertEquals(WalletsCopy.MAKE_DEFAULT_WAITING, m.state.value.error)
        assertEquals(2, api.reads)
    }

    @Test
    fun aWaitingOrSwappedWalletIsNeverSentAsTheDefault() {
        val api = Api { listOf(wallet("w1", usable = false), wallet("w2", address = A2)) }
        val m = vm(api, Records { RecordCheck { id, _ -> id != "w2" } })
        m.makeDefault("w1")
        m.makeDefault("w2")
        m.makeDefault("nope")
        scope.runCurrent()
        assertEquals(emptyList<String>(), api.calls)
    }

    @Test
    fun renameSendsTheCleanNameAndTheRowTakesIt() {
        val api = Api { listOf(wallet("w1"), wallet("w2", address = A2, inUse = "ABCD-EFGH")) }
        val m = vm(api)
        m.openRename("w2") // in use: no sheet
        assertNull(m.state.value.rename)
        m.openRename("w1")
        assertEquals("Savings", m.state.value.rename!!.name)
        assertFalse(m.state.value.canSaveRename) // unchanged
        m.saveRename()
        scope.runCurrent()
        assertEquals(emptyList<String>(), api.calls)
        m.typeRename("Ready")
        assertEquals(WALLET_NAME_HELP.getValue(WalletLabelProblem.STATUS), m.state.value.renameHelp)
        assertFalse(m.state.value.canSaveRename)
        m.saveRename()
        scope.runCurrent()
        assertEquals(emptyList<String>(), api.calls)
        m.typeRename("  Spending ")
        assertTrue(m.state.value.canSaveRename)
        m.saveRename()
        scope.runCurrent()
        assertEquals(listOf("rename w1 Spending"), api.calls)
        assertNull(m.state.value.rename)
        assertEquals("Spending", m.state.value.rows!!.first().wallet.label)
    }

    @Test
    fun aFailedRenameKeepsTheSheetWithItsSentence() {
        val api = Api { listOf(wallet("w1")) }
        val m = vm(api)
        m.openRename("w1")
        m.typeRename("Spending")
        api.fail = refusal(404, "not-found")
        m.saveRename()
        scope.runCurrent()
        assertEquals(RenameCopy.GONE, m.state.value.rename!!.error)
        assertFalse(m.state.value.rename!!.saving)
        assertEquals("Savings", m.state.value.rows!!.single().wallet.label)
        // Typing clears the sentence; Cancel closes.
        m.typeRename("Spending 2")
        assertNull(m.state.value.rename!!.error)
        m.closeRename()
        assertNull(m.state.value.rename)
    }

    @Test
    fun oneWriteAtATime_andTheSheetStaysWhileItsSaveRuns() {
        val api = Api { listOf(wallet("w1"), wallet("w2", address = A2)) }
        val m = vm(api)
        val gate = CompletableDeferred<Unit>()
        api.gate = gate
        m.openRename("w1")
        m.typeRename("Spending")
        m.saveRename()
        scope.runCurrent()
        assertTrue(m.state.value.rename!!.saving)
        assertFalse(m.state.value.canSaveRename)
        m.closeRename()
        m.remove("w2")
        scope.runCurrent()
        assertTrue(m.state.value.rename != null)
        assertEquals(listOf("rename w1 Spending"), api.calls)
        gate.complete(Unit)
        scope.runCurrent()
        assertNull(m.state.value.rename)
        m.remove("w2")
        scope.runCurrent()
        assertEquals(listOf("rename w1 Spending", "remove w2"), api.calls)
    }

    private companion object {
        val A1 = "4" + "A".repeat(88) + "Rk3Fz1"
        val A2 = "8" + "B".repeat(88) + "Qw7Hy2"
    }
}
