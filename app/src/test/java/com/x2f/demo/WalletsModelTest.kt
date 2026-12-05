package com.x2f.demo

import com.x2f.demo.core.auth.ConfirmToken
import com.x2f.demo.core.auth.PasskeyFlowResult
import com.x2f.demo.core.network.AccountMeDto
import com.x2f.demo.core.network.AddWalletRequest
import com.x2f.demo.core.network.AddWalletsRequest
import com.x2f.demo.core.network.ApiErrorBody
import com.x2f.demo.core.network.PgpChallengeDto
import com.x2f.demo.core.network.StagedChangeDto
import com.x2f.demo.core.network.WalletAddResult
import com.x2f.demo.core.network.WalletDto
import com.x2f.demo.core.network.WalletItemRequest
import com.x2f.demo.core.network.WalletRuleDto
import com.x2f.demo.core.network.X2fApiError
import com.x2f.demo.core.network.X2fApiException
import com.x2f.demo.core.security.RecordCheck
import com.x2f.demo.core.security.TypedAddressRecords
import com.x2f.demo.core.security.WalletRecords
import com.x2f.demo.core.state.ADD_FAILED
import com.x2f.demo.core.state.APP_LABELS
import com.x2f.demo.core.state.AddWalletApi
import com.x2f.demo.core.state.CantDoTitle
import com.x2f.demo.core.state.MAX_WALLET_BATCH
import com.x2f.demo.core.state.RenameCopy
import com.x2f.demo.core.state.WALLET_APPS
import com.x2f.demo.core.state.WalletConfirmAction
import com.x2f.demo.core.state.WalletsAddCopy
import com.x2f.demo.core.state.WalletsState
import com.x2f.demo.core.state.appPromptName
import com.x2f.demo.core.state.nameSuggestions
import com.x2f.demo.core.state.nextWalletName
import com.x2f.demo.core.state.popupLines
import com.x2f.demo.core.state.ruleLines
import com.x2f.demo.core.state.walletsAction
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
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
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

    private fun refusal(status: Int, code: String, retry: Long? = null, raw: JsonObject = JsonObject(emptyMap())): X2fApiException {
        val body = ApiErrorBody(error = code, retryAfterSeconds = retry, raw = raw)
        return X2fApiException(status, X2fApiError.from(body, null), body, "PUT", "/v1/wallets/w1")
    }

    private fun confirmRequired(kind: String = "add-wallets") =
        refusal(403, "confirm-required", raw = JsonObject(mapOf("error" to JsonPrimitive("confirm-required"), "action" to JsonPrimitive(kind))))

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

        var rule: WalletRuleDto? = WalletRuleDto(firstWallet = false, strongMethods = listOf("passkey"))
        var ruleReads = 0
        override suspend fun rule(): WalletRuleDto {
            ruleReads++
            return rule ?: throw IllegalStateException("offline")
        }

        val adds = mutableListOf<AddWalletsRequest>()

        /** Each add's answer in turn: a result, or a refusal to throw. */
        val answers = ArrayDeque<Any>()
        var addGate: CompletableDeferred<Unit>? = null
        override suspend fun addBatch(body: AddWalletsRequest): WalletAddResult {
            adds += body
            addGate?.await()
            val a = answers.removeFirst()
            if (a is Exception) throw a
            return a as WalletAddResult
        }
    }

    private class Confirm : AddWalletApi {
        var methods = listOf("passkey", "totp")
        val actions = mutableListOf<JsonObject>()
        var renews = 0
        override suspend fun rule(): WalletRuleDto = error("not this one")
        override suspend fun me(): AccountMeDto = AccountMeDto(tradeTag = "Aurora", methods = methods)
        override suspend fun add(body: AddWalletRequest): WalletAddResult = error("not this one")
        override suspend fun webauthnConfirm(action: JsonObject): PasskeyFlowResult<ConfirmToken?> {
            actions += action
            return PasskeyFlowResult.Done(ConfirmToken("tok-key"))
        }
        override suspend fun pgpStart(action: JsonObject): PgpChallengeDto = PgpChallengeDto("ch-1", "-----BEGIN PGP MESSAGE-----")
        override suspend fun pgpFinish(challengeId: String, code: String): String = "tok-pgp"
        override suspend fun renewSessionProof(): Boolean {
            renews++
            return true
        }
    }

    private class Typed : TypedAddressRecords {
        val typed = mutableListOf<Pair<String, String>>()
        val staged = mutableListOf<String>()
        var fail = false
        override suspend fun recordTypedAddress(id: String, address: String) {
            if (fail) throw IllegalStateException("keystore")
            typed += id to address
        }

        override suspend fun recordStagedAddress(address: String) {
            if (fail) throw IllegalStateException("keystore")
            staged += address
        }
    }

    private class Records(var check: () -> RecordCheck) : WalletRecords {
        override suspend fun check(): RecordCheck = check.invoke()
        override suspend fun resetUnreadable(): Boolean = false
    }

    private val all = RecordCheck { _, _ -> true }

    private fun vm(
        api: Api,
        records: Records = Records { all },
        typed: Typed = Typed(),
        confirm: Confirm = Confirm(),
        addMode: Boolean = false,
    ) = WalletsViewModel(api, records, typed, confirm, scope, addMode).also { scope.runCurrent() }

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


    // ── add a wallet: the words ──

    @Test
    fun thePopupSaysTheRuleAsTheWebDoes() {
        assertEquals(
            listOf("This is your first wallet, so it works at once, however you confirm.", "You can add several at once, and they all work at once."),
            ruleLines(WalletRuleDto(firstWallet = true, strongMethods = listOf("pgp"))),
        )
        assertEquals(
            listOf("You use a passkey: confirm with it and your new wallets work at once.", "One confirm covers several wallets."),
            ruleLines(WalletRuleDto(firstWallet = false, strongMethods = listOf("passkey"))),
        )
        assertEquals(
            "You use a passkey, a PGP key and a security key: confirm with one of them and your new wallets work at once.",
            ruleLines(WalletRuleDto(firstWallet = false, strongMethods = listOf("passkey", "pgp", "security-key"))).first(),
        )
        assertEquals(listOf("Saving asks you to confirm it's you.", "One confirm covers several wallets."), ruleLines(WalletRuleDto(firstWallet = false)))
        assertEquals(listOf("Saving asks you to confirm it's you. New wallets work at once."), popupLines(null))
    }

    @Test
    fun theFormsWordsAreTheWebs() {
        assertEquals(listOf("cake", "edge", "feather", "monerujo", "stack", "monero-gui-cli", "ledger-trezor", "other"), WALLET_APPS)
        assertEquals(WALLET_APPS.toSet(), APP_LABELS.keys)
        assertEquals("Cake Wallet", APP_LABELS["cake"])
        assertEquals("your wallet", appPromptName("other"))
        assertEquals("Receive address from Ledger or Trezor", WalletsAddCopy.addressField("ledger-trezor"))
        assertEquals("Wallet 3", nextWalletName(2))
        assertEquals(listOf("Wallet 1", "Savings", "Spending"), nameSuggestions(0))
        assertEquals("Save wallet", WalletsAddCopy.save(1))
        assertEquals("Save 3 wallets", WalletsAddCopy.save(3))
        assertEquals("Your new wallet can be paid from 6 Dec 2026, 15:00 UTC.", WalletsAddCopy.waits(1, "2026-12-06T15:00:00Z"))
        assertEquals(
            "Your 2 new wallets can be paid from 6 Dec 2026, 15:00 UTC: one wait for all of them.",
            WalletsAddCopy.waits(2, "2026-12-06T15:00:00Z"),
        )
        assertEquals("Your wallet can be paid from 6 Dec 2026, 15:00 UTC.", WalletsAddCopy.arrivedWaiting(1, "2026-12-06T15:00:00Z"))
        assertEquals("Your wallets can be paid from 6 Dec 2026, 15:00 UTC.", WalletsAddCopy.arrivedWaiting(2, "2026-12-06T15:00:00Z"))
        assertEquals("Wallets can't be added", CantDoTitle.WALLETS)
        assertEquals(10, MAX_WALLET_BATCH)
    }

    // ── add a wallet: the form ──

    @Test
    fun theFormBlocksARepeatedAddressOrARefusedName_andCountsTheBatch() {
        val listed = WalletsState(rows = listOf(WalletRow(wallet("w1", address = A1), true)), adding = true)
        assertEquals(0, listed.count)
        assertFalse(listed.canSave)
        val typed = listed.copy(address = " $A2 ")
        assertTrue(typed.canSave)
        assertTrue(typed.canAddAnother)
        assertEquals(WalletItemRequest("cake", "Wallet 2", A2, null), typed.current())
        assertEquals(WalletItemRequest("edge", "Savings", A2, true), typed.copy(app = "edge", label = " Savings ", oneTime = true).current())
        // Not open: no Save.
        assertFalse(typed.copy(adding = false).canSave)
        // An address already listed, or already in the batch.
        assertTrue(listed.copy(address = A1).repeated)
        assertFalse(listed.copy(address = A1).canSave)
        val batched = listed.copy(batch = listOf(WalletItemRequest("cake", "Wallet 2", A2)), address = A2)
        assertTrue(batched.repeated)
        assertFalse(batched.canAddAnother)
        assertEquals(2, batched.known)
        assertEquals("Wallet 3", batched.nextName)
        // A name spelling the end of a batched address (not only the listed ones).
        val spoof = listed.copy(batch = listOf(WalletItemRequest("cake", "Wallet 2", A2)), label = "x" + A2.takeLast(6))
        assertEquals(WALLET_NAME_HELP.getValue(WalletLabelProblem.ADDRESS), spoof.nameHelp)
        assertFalse(spoof.canSave)
        assertEquals(1, spoof.count)
        assertTrue(spoof.copy(label = "").canSave)
        // A plain word only a batched address ends with: refused for that batch alone.
        val ends = "4" + "E".repeat(89) + "kotlin"
        assertNull(listed.copy(label = "kotlin").nameHelp)
        assertEquals(WALLET_NAME_HELP.getValue(WalletLabelProblem.ADDRESS), listed.copy(batch = listOf(WalletItemRequest("cake", "W", ends)), label = "kotlin").nameHelp)
        // At most MAX_WALLET_BATCH in one add: Add another stops one short.
        val nine = listed.copy(batch = (1..MAX_WALLET_BATCH - 1).map { WalletItemRequest("cake", "W", "4$it" + "C".repeat(93)) }, address = A2)
        assertFalse(nine.canAddAnother)
        assertTrue(nine.copy(batch = nine.batch.drop(1)).canAddAnother)
        assertTrue(nine.canSave)
    }

    @Test
    fun theStateNeverPrintsAnAddressOrAName() {
        val st = WalletsState(rows = listOf(WalletRow(wallet(), true)), label = "Savings", address = A2, batch = listOf(WalletItemRequest("cake", "Spending", A1)))
        val text = st.toString() + AddWalletsRequest(st.batch, "tok-secret").toString() + st.batch.single().toString()
        for (secret in listOf(A1, A2, A1.takeLast(6), "Savings", "Spending", "tok-secret")) assertFalse(secret, text.contains(secret))
    }

    @Test
    fun addAnotherMovesTheFormIntoTheBatch_andAnItemCanBeTakenOut() {
        val api = Api { listOf(wallet("w1")) }
        val m = vm(api)
        assertFalse(m.state.value.popup)
        m.openAdd()
        assertTrue(m.state.value.popup)
        assertFalse(m.state.value.adding)
        m.continueAdd()
        assertFalse(m.state.value.popup)
        assertTrue(m.state.value.adding)
        m.setApp("nope")
        assertEquals("cake", m.state.value.app)
        m.setApp("feather")
        m.setLabel("x".repeat(100))
        assertEquals(40, m.state.value.label.length)
        m.setLabel("")
        m.setAddress(A2)
        m.setOneTime(true)
        m.addAnother()
        val s = m.state.value
        assertEquals(listOf(WalletItemRequest("feather", "Wallet 2", A2, true)), s.batch)
        assertEquals("", s.address)
        assertEquals("", s.label)
        // Nothing typed: nothing added.
        m.addAnother()
        assertEquals(1, m.state.value.batch.size)
        m.removeFromBatch(A2)
        assertTrue(m.state.value.batch.isEmpty())
        m.closePopup()
        assertTrue(m.state.value.adding)
    }

    private fun Api.ready(id: String, address: String, usable: Boolean = true, usableFrom: String = "2026-12-06T15:00:00Z") =
        wallet(id, label = "Wallet", address = address, usable = usable, usableFrom = usableFrom)

    private fun WalletsViewModel.fill(vararg addresses: String) {
        openAdd()
        continueAdd()
        addresses.forEachIndexed { i, a ->
            setAddress(a)
            if (i < addresses.size - 1) addAnother()
        }
    }

    @Test
    fun saveSendsTheBatchOnce_recordsEachTypedAddress_andListsThem() {
        val api = Api { listOf(wallet("w1")) }
        val typed = Typed()
        val m = vm(api, typed = typed)
        val rules = api.ruleReads
        m.fill(A2, A3)
        assertEquals(2, m.state.value.count)
        api.answers += WalletAddResult.Added(listOf(api.ready("w2", A2), api.ready("w3", A3)))
        m.save()
        scope.runCurrent()
        val sent = api.adds.single()
        assertNull(sent.confirmToken)
        assertEquals(listOf(A2, A3), sent.wallets.map { it.address })
        assertEquals(listOf("Wallet 2", "Wallet 3"), sent.wallets.map { it.label })
        assertEquals(listOf("w2" to A2, "w3" to A3), typed.typed)
        val s = m.state.value
        assertEquals(listOf("w1", "w2", "w3"), s.rows!!.map { it.wallet.id })
        assertFalse(s.adding)
        assertTrue(s.batch.isEmpty())
        assertEquals("", s.address)
        assertNull(s.notice)
        assertNull(s.error)
        assertFalse(s.saving)
        assertEquals(rules + 1, api.ruleReads)
        assertFalse(s.done)
    }

    @Test
    fun oneConfirmCoversTheBatch_boundToTheExactListInOrder() {
        val api = Api { emptyList() }
        val confirm = Confirm()
        val m = vm(api, confirm = confirm)
        m.fill(A2, A3)
        api.answers += confirmRequired("add-wallets")
        api.answers += WalletAddResult.Added(listOf(api.ready("w2", A2), api.ready("w3", A3)))
        m.save()
        scope.runCurrent()
        val c = m.state.value.confirm!!
        assertEquals(walletsAction(listOf(A2, A3)), c.action)
        assertTrue(c.action is WalletConfirmAction.AddWallets)
        assertEquals(listOf("passkey"), c.methods)
        assertTrue(m.state.value.saving)
        m.confirmWithKey("passkey")
        scope.runCurrent()
        assertEquals(walletsAction(listOf(A2, A3)).json(), confirm.actions.single())
        assertEquals(listOf(null, "tok-key"), api.adds.map { it.confirmToken })
        assertEquals(api.adds[0].wallets, api.adds[1].wallets)
        assertNull(m.state.value.confirm)
        assertEquals(2, m.state.value.rows!!.size)
    }

    @Test
    fun aConfirmForAnotherActionIsNeverProved_andACancelReportsNothing() {
        val api = Api { emptyList() }
        val confirm = Confirm()
        val m = vm(api, confirm = confirm)
        m.fill(A2)
        api.answers += confirmRequired("add-wallet")
        m.save()
        scope.runCurrent()
        assertNull(m.state.value.confirm)
        assertEquals(ADD_FAILED, m.state.value.error)
        assertEquals(1, api.adds.size)

        api.answers += confirmRequired("add-wallets")
        m.save()
        scope.runCurrent()
        assertTrue(m.state.value.confirm != null)
        m.cancelConfirm()
        scope.runCurrent()
        assertNull(m.state.value.confirm)
        assertNull(m.state.value.error)
        assertFalse(m.state.value.saving)
        assertTrue(m.state.value.adding)
        assertEquals(2, api.adds.size)
        assertTrue(confirm.actions.isEmpty())
    }

    @Test
    fun anAnswerNamingAnotherAddressIsNotShownAsSaved() {
        val api = Api { emptyList() }
        val typed = Typed()
        val m = vm(api, typed = typed, addMode = true)
        m.continueAdd()
        m.setAddress(A2)
        api.answers += WalletAddResult.Added(listOf(api.ready("w2", A1)))
        m.save()
        scope.runCurrent()
        assertEquals(WalletsAddCopy.ADD_SWAPPED, m.state.value.error)
        // Recorded with the address typed (so the list marks the swap), the form kept, never back to the quote.
        assertEquals(listOf("w2" to A2), typed.typed)
        assertTrue(m.state.value.adding)
        assertEquals(A2, m.state.value.address)
        assertTrue(m.state.value.rows!!.isEmpty())
        assertFalse(m.state.value.done)
        // Fewer wallets than sent: the same.
        api.answers += WalletAddResult.Added(emptyList())
        m.save()
        scope.runCurrent()
        assertEquals(WalletsAddCopy.ADD_SWAPPED, m.state.value.error)
        assertFalse(m.state.value.done)
    }

    @Test
    fun aRecordThatCouldNotBeKeptFailsClosed() {
        var listed = emptyList<WalletDto>()
        val api = Api { listed }
        val typed = Typed().apply { fail = true }
        val m = vm(api, typed = typed, addMode = true)
        val reads = api.reads
        m.continueAdd()
        m.setAddress(A2)
        api.answers += WalletAddResult.Added(listOf(api.ready("w2", A2)))
        listed = listOf(api.ready("w2", A2))
        m.save()
        scope.runCurrent()
        assertEquals(WalletsAddCopy.NOT_RECORDED, m.state.value.error)
        assertFalse(m.state.value.done)
        assertFalse(m.state.value.adding)
        assertEquals(reads + 1, api.reads)
        assertEquals(listOf("w2"), m.state.value.rows!!.map { it.wallet.id })
    }

    @Test
    fun aStagedAddRecordsTheAddressesAndSaysSo() {
        val api = Api { emptyList() }
        val typed = Typed()
        val m = vm(api, typed = typed, addMode = true)
        m.fill(A2, A3)
        api.answers += WalletAddResult.Staged(StagedChangeDto("staged", "chg-1"))
        m.save()
        scope.runCurrent()
        assertEquals(listOf(A2, A3), typed.staged)
        assertTrue(typed.typed.isEmpty())
        assertEquals(WalletsAddCopy.STAGED, m.state.value.notice)
        assertFalse(m.state.value.adding)
        assertTrue(m.state.value.rows!!.isEmpty())
        assertFalse(m.state.value.done)
    }

    @Test
    fun waitingWalletsSayWhenTheyCanBePaid() {
        val api = Api { emptyList() }
        val m = vm(api)
        m.fill(A2)
        api.answers += WalletAddResult.Added(listOf(api.ready("w2", A2, usable = false)))
        m.save()
        scope.runCurrent()
        assertEquals(WalletsAddCopy.waits(1, "2026-12-06T15:00:00Z"), m.state.value.notice)
        m.fill(A3, A1)
        api.answers += WalletAddResult.Added(listOf(api.ready("w3", A3, usable = false), api.ready("w4", A1, usable = false)))
        m.save()
        scope.runCurrent()
        assertEquals(WalletsAddCopy.waits(2, "2026-12-06T15:00:00Z"), m.state.value.notice)
        // A new save clears the notice first, even one that fails.
        m.fill(A4)
        api.answers += refusal(500, "internal")
        m.save()
        scope.runCurrent()
        assertNull(m.state.value.notice)
        assertEquals(ADD_FAILED, m.state.value.error)
        api.answers += WalletAddResult.Added(listOf(api.ready("w5", A4)))
        m.save()
        scope.runCurrent()
        assertNull(m.state.value.notice)
    }

    @Test
    fun aRuleRefusalOpensCantDo_andClosingItLeavesTheLine_otherRefusalsSayAddError() {
        val api = Api { emptyList() }
        val m = vm(api)
        m.fill(A2)
        api.answers += refusal(403, "account-disabled")
        m.save()
        scope.runCurrent()
        val sheet = m.state.value.cantDo!!
        assertEquals(CantDoTitle.WALLETS, sheet.title)
        assertEquals(ADD_FAILED, sheet.body)
        assertEquals("account-disabled", sheet.from)
        assertNull(m.state.value.error)
        m.closeCantDo()
        assertNull(m.state.value.cantDo)
        assertEquals(ADD_FAILED, m.state.value.error)

        api.answers += refusal(409, "wallet-exists")
        m.save()
        scope.runCurrent()
        assertEquals("One of those wallets is already linked.", m.state.value.error)
        assertNull(m.state.value.cantDo)
        assertTrue(m.state.value.adding)
    }

    @Test
    fun aBlockedFormSendsNothing() {
        val api = Api { listOf(wallet("w1", address = A1)) }
        val m = vm(api)
        m.save() // not open
        m.openAdd()
        m.continueAdd()
        m.save() // nothing typed
        m.setAddress(A1)
        m.save() // already listed
        m.setAddress(A2)
        m.setLabel("Default")
        m.save() // a refused name
        scope.runCurrent()
        assertTrue(api.adds.isEmpty())
    }

    @Test
    fun aSessionProofRefusalIsRenewedOnce() {
        val api = Api { emptyList() }
        val confirm = Confirm()
        val m = vm(api, confirm = confirm)
        m.fill(A2)
        api.answers += X2fApiException(401, X2fApiError.SessionProofRequired, null, "POST", "/v1/wallets")
        api.answers += WalletAddResult.Added(listOf(api.ready("w2", A2)))
        m.save()
        scope.runCurrent()
        assertEquals(1, confirm.renews)
        assertEquals(2, api.adds.size)
        assertEquals(listOf("w2"), m.state.value.rows!!.map { it.wallet.id })
    }

    // ── ?add=1 ──

    @Test
    fun addMode_opensThePopupOnArrival_unlessEveryOpenWalletIsStillWaiting() {
        assertTrue(vm(Api { emptyList() }, addMode = true).state.value.popup)
        assertTrue(vm(Api { throw IllegalStateException("offline") }, addMode = true).state.value.popup)
        assertTrue(vm(Api { listOf(wallet("w1", usable = false), wallet("w2", address = A2)) }, addMode = true).state.value.popup)
        assertFalse(vm(Api { emptyList() }).state.value.popup)

        val waiting = vm(
            Api {
                listOf(
                    wallet("w1", usable = false, usableFrom = "2026-12-07T10:00:00Z"),
                    wallet("w2", address = A2, usable = false, usableFrom = "2026-12-06T15:00:00Z"),
                    // A wallet a trade is using is not counted.
                    wallet("w3", address = A3, usable = true, inUse = "ABCD-EFGH"),
                )
            },
            addMode = true,
        ).state.value
        assertFalse(waiting.popup)
        assertEquals(WalletsAddCopy.arrivedWaiting(2, "2026-12-06T15:00:00Z"), waiting.notice)

        // Only once: reading the list again opens nothing.
        val api = Api { emptyList() }
        val m = vm(api, addMode = true)
        m.closePopup()
        m.load()
        scope.runCurrent()
        assertFalse(m.state.value.popup)
    }

    @Test
    fun addMode_isDoneOnlyWhenEveryNewWalletWorksNow() {
        val api = Api { emptyList() }
        val m = vm(api, addMode = true)
        m.continueAdd()
        m.fill(A2, A3)
        api.answers += WalletAddResult.Added(listOf(api.ready("w2", A2), api.ready("w3", A3, usable = false)))
        m.save()
        scope.runCurrent()
        assertFalse(m.state.value.done)
        assertEquals(WalletsAddCopy.waits(2, "2026-12-06T15:00:00Z"), m.state.value.notice)

        val api2 = Api { emptyList() }
        val m2 = vm(api2, addMode = true)
        m2.fill(A2)
        api2.answers += WalletAddResult.Added(listOf(api2.ready("w2", A2)))
        m2.save()
        scope.runCurrent()
        assertTrue(m2.state.value.done)
    }

    private companion object {
        val A1 = "4" + "A".repeat(88) + "Rk3Fz1"
        val A2 = "8" + "B".repeat(88) + "Qw7Hy2"
        val A3 = "8" + "C".repeat(88) + "Tp4Lm9"
        val A4 = "4" + "D".repeat(88) + "Zx5Vn8"
    }
}
