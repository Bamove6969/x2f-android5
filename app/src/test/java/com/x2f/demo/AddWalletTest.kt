package com.x2f.demo

import com.x2f.demo.core.auth.ConfirmToken
import com.x2f.demo.core.auth.PasskeyFlowResult
import com.x2f.demo.core.auth.PasskeyOutcome
import com.x2f.demo.core.network.AccountMeDto
import com.x2f.demo.core.network.AddWalletRequest
import com.x2f.demo.core.network.ApiErrorBody
import com.x2f.demo.core.network.PgpChallengeDto
import com.x2f.demo.core.network.StagedChangeDto
import com.x2f.demo.core.network.WalletAddResult
import com.x2f.demo.core.network.WalletDto
import com.x2f.demo.core.network.WalletRuleDto
import com.x2f.demo.core.network.X2fApiError
import com.x2f.demo.core.network.X2fApiException
import com.x2f.demo.core.network.X2fJson
import com.x2f.demo.core.security.PayoutPinStore
import com.x2f.demo.core.security.SENSITIVE_ROUTES
import com.x2f.demo.core.security.WalletRecordStore
import com.x2f.demo.core.security.WalletRecordVault
import com.x2f.demo.core.state.ADDRESS_NOT_YOURS
import com.x2f.demo.core.state.ADD_FAILED
import com.x2f.demo.core.state.ADD_NOT_RECORDED
import com.x2f.demo.core.state.ADD_STAGED
import com.x2f.demo.core.state.AddWalletApi
import com.x2f.demo.core.state.AddWalletDone
import com.x2f.demo.core.state.AddWalletViewModel
import com.x2f.demo.core.state.CONFIRM_INVALID_WALLETS
import com.x2f.demo.core.state.CONFIRM_KEY_FAILED
import com.x2f.demo.core.state.ConfirmActionMismatch
import com.x2f.demo.core.state.DEFAULT_NEW_NAME
import com.x2f.demo.core.state.LiveAuthPhase
import com.x2f.demo.core.state.LiveQuoteTarget
import com.x2f.demo.core.state.NewAddressCopy
import com.x2f.demo.core.state.QuoteDraft
import com.x2f.demo.core.state.WalletLabelProblem
import com.x2f.demo.core.state.addError
import com.x2f.demo.core.state.describeAction
import com.x2f.demo.core.state.formatDateTimeUtc
import com.x2f.demo.core.state.isAddressShape
import com.x2f.demo.core.state.liveAddWalletOffered
import com.x2f.demo.core.state.quoteDraftPicking
import com.x2f.demo.core.state.ruleNote
import com.x2f.demo.core.state.walletAction
import com.x2f.demo.core.state.walletLabelProblem
import com.x2f.demo.core.state.walletWaitNote
import com.x2f.demo.core.state.walletsAction
import com.x2f.demo.core.state.withConfirm
import com.x2f.demo.model.DemoRoute
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import kotlinx.coroutines.asCoroutineDispatcher
import kotlinx.coroutines.cancel
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.jsonObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test
import java.security.MessageDigest

class AddWalletTest {

    private val typed = "4" + "A".repeat(88) + "Rk3Fz1"
    private val other = "4" + "B".repeat(88) + "Rk3Fz1"

    private fun sha(s: String) = MessageDigest.getInstance("SHA-256").digest(s.toByteArray()).joinToString("") { "%02x".format(it) }


    private fun confirmRequired(kind: String = "add-wallet") =
        refusal(403, "confirm-required", JsonObject(mapOf("error" to JsonPrimitive("confirm-required"), "action" to JsonPrimitive(kind))))

    private fun wallet(id: String = "w-new", address: String? = typed, usable: Boolean = true, usableFrom: String = "2026-12-04T15:00:00Z") =
        WalletDto(id = id, app = "other", label = "Savings", address = address, addressEnd = (address ?: typed).takeLast(6), usableFrom = usableFrom, usable = usable)

    // --------------------------------------------------------------------------------- fakes

    private class Api : AddWalletApi {
        val adds = mutableListOf<AddWalletRequest>()
        /** Each add's answer in turn: a result, or a refusal to throw. */
        val answers = ArrayDeque<Any>()
        var methods = listOf("passkey", "totp", "pgp")
        var member: kotlinx.serialization.json.JsonElement? = null
        var key: PasskeyFlowResult<ConfirmToken?> = PasskeyFlowResult.Done(ConfirmToken("tok-key"))
        val confirmActions = mutableListOf<JsonObject>()
        var pgpCodes = mutableListOf<String>()
        /** When set, the key's answer waits for it (NonCancellable: a late answer still arrives). */
        var keyGate: kotlinx.coroutines.CompletableDeferred<PasskeyFlowResult<ConfirmToken?>>? = null
        var pgpGate: kotlinx.coroutines.CompletableDeferred<String>? = null
        var pgpStartGate: kotlinx.coroutines.CompletableDeferred<PgpChallengeDto>? = null
        @Volatile var keyCancelled = false
        var cancellableKey = false
        /** Each me() / rule() first throws these in turn. */
        val meFailures = ArrayDeque<Exception>()
        val ruleFailures = ArrayDeque<Exception>()
        var renewOk = true
        var renews = 0
        override suspend fun rule(): WalletRuleDto {
            ruleFailures.removeFirstOrNull()?.let { throw it }
            return WalletRuleDto(firstWallet = false, strongMethods = listOf("passkey"))
        }
        override suspend fun me(): AccountMeDto {
            meFailures.removeFirstOrNull()?.let { throw it }
            return AccountMeDto(tradeTag = "Aurora", methods = methods, member = member)
        }
        override suspend fun renewSessionProof(): Boolean {
            renews++
            return renewOk
        }
        override suspend fun add(body: AddWalletRequest): WalletAddResult {
            adds += body
            val a = answers.removeFirst()
            if (a is Exception) throw a
            return a as WalletAddResult
        }
        override suspend fun webauthnConfirm(action: JsonObject): PasskeyFlowResult<ConfirmToken?> {
            confirmActions += action
            val gate = keyGate ?: return key
            if (cancellableKey) {
                try {
                    return gate.await()
                } catch (e: kotlinx.coroutines.CancellationException) {
                    keyCancelled = true
                    throw e
                }
            }
            return kotlinx.coroutines.withContext(kotlinx.coroutines.NonCancellable) { gate.await() }
        }
        override suspend fun pgpStart(action: JsonObject): PgpChallengeDto {
            confirmActions += action
            pgpStartGate?.let { g -> return kotlinx.coroutines.withContext(kotlinx.coroutines.NonCancellable) { g.await() } }
            return PgpChallengeDto("ch-1", "-----BEGIN PGP MESSAGE-----")
        }
        override suspend fun pgpFinish(challengeId: String, code: String): String {
            pgpCodes += code
            pgpGate?.let { g -> return kotlinx.coroutines.withContext(kotlinx.coroutines.NonCancellable) { g.await() } }
            if (code != "right") throw refusal(401, "code-invalid")
            return "tok-pgp"
        }
    }

    private class MemVault : WalletRecordVault {
        val map = java.util.concurrent.ConcurrentHashMap<String, String>()
        @Volatile var failReads = false
        override fun read(key: String): String? = if (failReads) error("keystore") else map[key]
        override fun write(key: String, value: String) { map[key] = value }
        override fun remove(key: String) { map.remove(key) }
    }

    private class Rig(val api: Api = Api()) {
        val vault = MemVault()
        val pins = PayoutPinStore(PayoutPinStoreTest.FakePinVault(), Dispatchers.Unconfined) { 1L }
        val store = WalletRecordStore(vault, pins, Dispatchers.Unconfined)
        val vm = AddWalletViewModel(api, store, CoroutineScope(SupervisorJob() + Dispatchers.Unconfined)).also { it.open(1) }
    }

    private fun awaitTrue(what: String, ok: () -> Boolean) = runBlocking {
        try {
            withTimeout(5_000) { while (!ok()) delay(5) }
        } catch (e: Exception) {
            throw AssertionError("timed out waiting for $what", e)
        }
    }

    private fun Rig.fill(label: String = "Savings", address: String = " $typed ") {
        vm.setLabel(label)
        vm.setAddress(address)
    }

    // ------------------------------------------------------------------------- the action

    @Test
    fun walletAction_bindsTheHashAndEndOfTheTrimmedAddress_asTheWebDoes() {
        val a = walletAction("  $typed\n")
        assertEquals(sha(typed), a.addressHash)
        assertEquals("Rk3Fz1", a.addressEnd)
        assertEquals("add payout wallet ending …Rk3Fz1", describeAction(a))
        assertEquals(setOf("kind", "addressHash", "addressEnd"), a.json().keys)
        assertEquals(JsonPrimitive("add-wallet"), a.json()["kind"])
        val b = walletsAction(listOf(" $typed", other))
        assertEquals(sha("$typed\n$other"), b.addressesHash)
        assertEquals("Rk3Fz1,Rk3Fz1", b.addressEnds)
        assertEquals("add 2 payout wallets ending …Rk3Fz1, …Rk3Fz1", describeAction(b))
    }

    @Test
    fun withConfirm_provesOnceForItsOwnAction_neverForAnother_andNeverLoops() = runBlocking {
        val action = walletAction(typed)
        // No confirm asked: one run, no token.
        val tokens = mutableListOf<String?>()
        assertEquals("ok", withConfirm(action, { t -> tokens += t; "ok" }, { error("never") }))
        assertEquals(listOf<String?>(null), tokens)
        // Asked for this action: one proof, one retry with the token.
        tokens.clear()
        var proofs = 0
        val r = withConfirm(action, { t -> tokens += t; if (t == null) throw confirmRequired() else "saved" }, { proofs++; "tok" })
        assertEquals("saved", r)
        assertEquals(listOf(null, "tok"), tokens)
        assertEquals(1, proofs)
        // Asked for another action: refused before any proof.
        proofs = 0
        assertThrows(ConfirmActionMismatch::class.java) {
            runBlocking { withConfirm(action, { throw confirmRequired("add-wallets") }, { proofs++; "tok" }) }
        }
        assertEquals(0, proofs)
        // A second refusal propagates (never a second proof).
        val e = runCatching { withConfirm(action, { throw confirmRequired() }, { proofs++; "tok" }) }.exceptionOrNull()
        assertTrue(e is X2fApiException)
        assertEquals(1, proofs)
        // Any other refusal propagates as is.
        assertEquals("address-invalid", (runCatching { withConfirm(action, { throw refusal(400, "address-invalid") }, { "tok" }) }.exceptionOrNull() as X2fApiException).error.code)
    }

    // --------------------------------------------------------------------------- the add

    @Test
    fun save_confirmsWithAKey_recordsAndPinsTheTypedAddress_andHandsTheWalletToTheQuote() = runBlocking {
        val rig = Rig()
        rig.api.answers += confirmRequired()
        rig.api.answers += WalletAddResult.Added(listOf(wallet()))
        rig.fill()
        rig.vm.save()
        awaitTrue("confirm open") { rig.vm.state.value.confirm != null }
        val c = rig.vm.state.value.confirm!!
        // The account's methods that may confirm (an authenticator code never does), for exactly this address.
        assertEquals(listOf("passkey", "pgp"), c.methods)
        assertEquals(walletAction(typed), c.action)
        rig.vm.confirmWithKey("passkey")
        awaitTrue("done") { rig.vm.state.value.done != null }
        assertEquals(AddWalletDone.Usable("w-new"), rig.vm.state.value.done)
        assertNull(rig.vm.state.value.confirm)
        assertEquals(listOf(null, "tok-key"), rig.api.adds.map { it.confirmToken })
        assertEquals(walletAction(typed).json(), rig.api.confirmActions.single())
        val sent = rig.api.adds.last()
        assertEquals(typed, sent.address)
        assertEquals("other", sent.app)
        assertEquals("Savings", sent.label)
        assertEquals(true, sent.oneTime)
        // Recorded on this device under the id the API gave, and pinned as the person's payout.
        assertFalse(rig.store.check().matchesRecord("w-new", other))
        assertTrue(rig.store.check().matchesRecord("w-new", typed))
        assertTrue(rig.pins.isPinned(typed))
        Unit
    }

    @Test
    fun save_anEmptyName_isTradeAddress_andFutureTradesSendsOneTimeFalse() = runBlocking {
        val rig = Rig()
        rig.api.answers += WalletAddResult.Added(listOf(wallet()))
        rig.fill(label = "   ")
        rig.vm.setOneTime(false)
        rig.vm.save()
        awaitTrue("done") { rig.vm.state.value.done != null }
        assertEquals(DEFAULT_NEW_NAME, rig.api.adds.single().label)
        assertEquals(false, rig.api.adds.single().oneTime)
        // Sent as `oneTime: false`, never left out (left out is "saved" on the API too, but the web sends it).
        assertTrue(X2fJson.encodeToString(AddWalletRequest.serializer(), rig.api.adds.single()).contains("\"oneTime\":false"))
    }

    @Test
    fun save_anAnswerNamingAnotherAddress_isNeverPicked_butTheTypedOneIsRecordedForThatId() = runBlocking {
        val rig = Rig()
        rig.api.answers += WalletAddResult.Added(listOf(wallet(address = other)))
        rig.fill()
        rig.vm.save()
        awaitTrue("error") { rig.vm.state.value.error != null }
        assertEquals(NewAddressCopy.MISMATCH, rig.vm.state.value.error)
        assertNull(rig.vm.state.value.done)
        // The device keeps the address it typed for that id: the list's other address is caught as a swap.
        assertFalse(rig.store.check().matchesRecord("w-new", other))
        // No address at all in the answer is the same.
        val rig2 = Rig()
        rig2.api.answers += WalletAddResult.Added(listOf(wallet(address = null)))
        rig2.fill()
        rig2.vm.save()
        awaitTrue("error") { rig2.vm.state.value.error != null }
        assertEquals(NewAddressCopy.MISMATCH, rig2.vm.state.value.error)
        assertNull(rig2.vm.state.value.done)
    }

    @Test
    fun save_aRecordThatCannotBeKept_failsClosed_withAnHonestLine_andThePinStillMade() = runBlocking {
        val rig = Rig()
        rig.api.answers += WalletAddResult.Added(listOf(wallet()))
        rig.fill()
        rig.vault.failReads = true
        rig.vm.save()
        awaitTrue("error") { rig.vm.state.value.error != null }
        assertEquals(ADD_NOT_RECORDED, rig.vm.state.value.error)
        assertNull(rig.vm.state.value.done)
        assertFalse(rig.vm.state.value.saving)
        assertTrue(rig.pins.isPinned(typed))
    }

    @Test
    fun save_aStagedAdd_isRecordedByAddress_andNotPicked() = runBlocking {
        val rig = Rig()
        rig.api.answers += WalletAddResult.Staged(X2fJson.decodeFromString(StagedChangeDto.serializer(), STAGED))
        rig.fill()
        rig.vm.save()
        awaitTrue("error") { rig.vm.state.value.error != null }
        assertEquals(ADD_STAGED, rig.vm.state.value.error)
        assertNull(rig.vm.state.value.done)
        // Recorded with no id: a look-alike of it is caught under any id.
        assertFalse(rig.store.check().matchesRecord("w-9", other))
        assertTrue(rig.pins.isPinned(typed))
    }

    @Test
    fun save_aWalletThatWaits_saysWhenAndPicksNothing() = runBlocking {
        val rig = Rig()
        rig.api.answers += WalletAddResult.Added(listOf(wallet(usable = false, usableFrom = "2026-12-05T15:00:00Z")))
        rig.fill()
        rig.vm.save()
        awaitTrue("done") { rig.vm.state.value.done != null }
        assertEquals(AddWalletDone.Waits("2026-12-05T15:00:00Z"), rig.vm.state.value.done)
        assertEquals(
            "Saved. This address starts working from 5 Dec 2026, 15:00 UTC, so pick a saved address for this trade.",
            NewAddressCopy.waits(formatDateTimeUtc("2026-12-05T15:00:00Z")),
        )
    }

    @Test
    fun confirm_closedSendsNothingMore_aFailedKeyStaysOpenWithItsError_andPgpConfirms() = runBlocking {
        val rig = Rig()
        rig.api.answers += confirmRequired()
        rig.fill()
        rig.vm.save()
        awaitTrue("confirm open") { rig.vm.state.value.confirm != null }
        rig.vm.cancelConfirm()
        awaitTrue("closed") { !rig.vm.state.value.saving }
        assertNull(rig.vm.state.value.confirm)
        assertNull(rig.vm.state.value.error)
        assertEquals(1, rig.api.adds.size)

        // Again: the key fails (the sheet stays, with its line), then PGP: a wrong code, then the right one.
        rig.api.answers += confirmRequired()
        rig.api.answers += WalletAddResult.Added(listOf(wallet()))
        rig.api.key = PasskeyFlowResult.Ceremony(PasskeyOutcome.Cancelled)
        rig.vm.save()
        awaitTrue("confirm open") { rig.vm.state.value.confirm != null }
        rig.vm.confirmWithKey("passkey")
        awaitTrue("key error") { rig.vm.state.value.confirm?.error != null }
        assertEquals(CONFIRM_KEY_FAILED, rig.vm.state.value.confirm?.error)
        assertEquals(2, rig.api.adds.size)
        rig.vm.startPgp()
        awaitTrue("challenge") { rig.vm.state.value.confirm?.pgp != null }
        rig.vm.setPgpCode("wrong")
        rig.vm.finishPgp()
        awaitTrue("code error") { rig.vm.state.value.confirm?.error?.contains("That code did not work") == true }
        rig.vm.setPgpCode(" right ")
        rig.vm.finishPgp()
        awaitTrue("done") { rig.vm.state.value.done != null }
        assertEquals("tok-pgp", rig.api.adds.last().confirmToken)
        assertEquals(listOf("wrong", "right"), rig.api.pgpCodes)
    }

    @Test
    fun save_refusalsHaveTheWebsSentences() = runBlocking {
        for ((code, text) in listOf(
            "address-invalid" to "One of those doesn't look like a Monero address on this network.",
            "address-integrated" to "Use a plain address, not an integrated address.",
            "wallet-exists" to "One of those wallets is already linked.",
            "recovery-address-refused" to ADDRESS_NOT_YOURS,
            "confirm-invalid" to CONFIRM_INVALID_WALLETS,
            "bad-request" to ADD_FAILED,
        )) {
            val rig = Rig()
            rig.api.answers += refusal(400, code)
            rig.fill()
            rig.vm.save()
            awaitTrue("error $code") { rig.vm.state.value.error != null }
            assertEquals(code, text, rig.vm.state.value.error)
            assertNull(rig.vm.state.value.done)
        }
        assertEquals("Too many tries. Try again in 2 minutes.", addError(refusal(429, "slow-down", retry = 90)))
        assertEquals(ADD_FAILED, addError(IllegalStateException("network")))
    }

    @Test
    fun save_isRefusedOnTheDevice_forABlankAddress_aBadName_aTeamMember_orTwice() = runBlocking {
        val rig = Rig()
        rig.vm.setAddress("   ")
        rig.vm.save()
        rig.fill(label = "Default")
        rig.vm.save()
        assertTrue(rig.api.adds.isEmpty())
        assertEquals("Pick another name. Default, Ready, Usable, Waiting, Verified and In use are words X2F shows for a wallet.", rig.vm.state.value.nameHelp)

        val member = Rig(Api().apply { member = JsonObject(mapOf("id" to JsonPrimitive("m1"))) })
        awaitTrue("owner known") { member.vm.state.value.owner != null }
        assertEquals(false, member.vm.state.value.owner)
        member.fill()
        member.vm.save()
        assertTrue(member.api.adds.isEmpty())

        // A null member is the account's own owner.
        val owner = Rig(Api().apply { this.member = JsonNull })
        awaitTrue("owner known") { owner.vm.state.value.owner != null }
        assertEquals(true, owner.vm.state.value.owner)

        // A saved wallet's form takes no more typing or saves.
        val done = Rig()
        done.api.answers += WalletAddResult.Added(listOf(wallet()))
        done.fill()
        done.vm.save()
        awaitTrue("done") { done.vm.state.value.done != null }
        done.vm.save()
        assertEquals(1, done.api.adds.size)
        // A new opening is a fresh form; the same opening again (a rotation) keeps it.
        done.vm.open(1)
        assertTrue(done.vm.state.value.done != null)
        done.vm.open(2)
        assertNull(done.vm.state.value.done)
        assertEquals("", done.vm.state.value.address)
        assertFalse(done.vm.state.value.toString().contains(typed))
    }

    // --------------------------------------------------------------------- name and shape

    @Test
    fun walletName_followsTheApisRule() {
        assertNull(walletLabelProblem("Savings"))
        assertNull(walletLabelProblem("Wallet-2"))
        assertNull(walletLabelProblem("Cake Wallet savings"))
        assertEquals(WalletLabelProblem.LENGTH, walletLabelProblem("   "))
        assertEquals(WalletLabelProblem.LENGTH, walletLabelProblem("x".repeat(41)))
        assertEquals(WalletLabelProblem.CHARACTERS, walletLabelProblem("Sav​ings"))
        assertEquals(WalletLabelProblem.CHARACTERS, walletLabelProblem("Sаvings")) // Cyrillic а among Latin
        assertEquals(WalletLabelProblem.CHARACTERS, walletLabelProblem("Savings ‮gnp"))
        assertEquals(WalletLabelProblem.CHARACTERS, walletLabelProblem("שלום"))
        assertEquals(WalletLabelProblem.SEPARATOR, walletLabelProblem("Main · wallet"))
        assertEquals(WalletLabelProblem.SEPARATOR, walletLabelProblem("Main..wallet"))
        assertEquals(WalletLabelProblem.STATUS, walletLabelProblem("D3fault"))
        assertEquals(WalletLabelProblem.STATUS, walletLabelProblem("my ready one"))
        assertEquals(WalletLabelProblem.STATUS, walletLabelProblem("In use"))
        assertEquals(WalletLabelProblem.ADDRESS, walletLabelProblem("Rk3Fz1"))
        assertEquals(WalletLabelProblem.ADDRESS, walletLabelProblem("Savings kfzxq", listOf("4" + "A".repeat(88) + "aKfZxq")))
        assertNull(walletLabelProblem("Savings kfzxq"))
        assertNull(walletLabelProblem("日本語のウォレット"))
    }

    @Test
    fun addressShape_ruleCopy_andTheWaitNote() {
        assertTrue(isAddressShape(" $typed "))
        assertTrue(isAddressShape("4" + "a".repeat(105)))
        assertFalse(isAddressShape(typed.dropLast(1)))
        assertFalse(isAddressShape(typed.dropLast(1) + "0")) // 0 is not base58
        assertEquals("Confirm with a passkey and a PGP key and they work at once.", ruleNote(WalletRuleDto(false, listOf("passkey", "pgp"))))
        assertEquals("Your first wallet works at once.", ruleNote(WalletRuleDto(true, emptyList())))
        assertEquals("Saving asks you to confirm it's you. New wallets work at once.", ruleNote(null))
        assertEquals("Confirm with your passkey or PGP key and this wallet works at once.", walletWaitNote(WalletRuleDto(false, listOf("passkey", "pgp")), batch = false))
        assertEquals("Confirm it's you and these wallets work at once.", walletWaitNote(WalletRuleDto(false, emptyList()), batch = true))
    }

    // ---------------------------------------------------------------------------- the quote

    @Test
    fun quote_offersTheAddToTheOwner_picksAUsableWallet_andTheScreenIsSecure() {
        assertFalse("never before the session is read", liveAddWalletOffered(LiveAuthPhase.Unknown))
        assertFalse(liveAddWalletOffered(LiveAuthPhase.LoggedOut))
        assertTrue(liveAddWalletOffered(LiveAuthPhase.SignedIn(AccountMeDto(tradeTag = "Aurora"))))
        assertFalse(liveAddWalletOffered(LiveAuthPhase.SignedIn(AccountMeDto(tradeTag = "Aurora", member = JsonObject(mapOf("id" to JsonPrimitive("m")))))))
        val target = LiveQuoteTarget("sell", "ZELLE", "USD", "offer-1")
        assertEquals(QuoteDraft("offer-1", "12", "fiat", "w-new"), quoteDraftPicking(QuoteDraft("offer-1", "12", "fiat", "w-old"), target, "w-new"))
        assertEquals("w-new", quoteDraftPicking(null, target, "w-new")?.picked)
        assertEquals("offer-1", quoteDraftPicking(null, target, "w-new")?.offerId)
        assertNull(quoteDraftPicking(null, null, "w-new"))
        assertTrue(DemoRoute.LIVE_ADD_WALLET in SENSITIVE_ROUTES)
        // The member field as the API sends it.
        val me = X2fJson.decodeFromString(AccountMeDto.serializer(), """{"tradeTag":"A","member":{"id":"m1"}}""")
        assertFalse(me.isOwner)
        assertTrue(X2fJson.decodeFromString(AccountMeDto.serializer(), """{"tradeTag":"A","member":null}""").isOwner)
        assertTrue(X2fJson.decodeFromString(AccountMeDto.serializer(), """{"tradeTag":"A"}""").isOwner)
        assertTrue(X2fJson.parseToJsonElement("""{"a":1}""").jsonObject.isNotEmpty())
    }


    // ------------------------------------------------------------------ review #41 (M-1, M-2, M-3, L-*)

    @Test
    fun handOff_isOncePerOpening_aReopenedScreenNeverReplaysTheOldWallet() = runBlocking {
        val rig = Rig()
        rig.api.answers += WalletAddResult.Added(listOf(wallet(id = "w-1")))
        rig.fill()
        rig.vm.save()
        awaitTrue("done") { rig.vm.state.value.done != null }
        assertFalse("another opening's screen takes nothing", rig.vm.consumeDone(2, "w-1"))
        assertTrue(rig.vm.consumeDone(1, "w-1"))
        assertFalse("never twice", rig.vm.consumeDone(1, "w-1"))
        rig.vm.open(2)
        assertEquals(2, rig.vm.state.value.session)
        assertNull(rig.vm.state.value.done)
        assertFalse(rig.vm.consumeDone(2, "w-1"))
        assertFalse(rig.vm.consumeDone(1, "w-1"))
        // The same opening again (a rotation) keeps the form.
        rig.fill()
        rig.vm.open(2)
        assertEquals(typed, rig.vm.state.value.trimmed)
    }

    @Test
    fun confirm_aLateKeyAnswerForAnEarlierAddress_isNeverSentWithALaterOne() = runBlocking {
        val rig = Rig()
        rig.api.answers += confirmRequired()
        rig.fill(address = typed)
        rig.vm.save()
        awaitTrue("confirm A") { rig.vm.state.value.confirm != null }
        val late = kotlinx.coroutines.CompletableDeferred<PasskeyFlowResult<ConfirmToken?>>()
        rig.api.keyGate = late
        rig.vm.confirmWithKey("passkey")
        rig.vm.cancelConfirm()
        awaitTrue("A closed") { !rig.vm.state.value.saving }
        // B: a new confirm for another address, its own key not tapped yet.
        rig.api.keyGate = null
        rig.api.answers += confirmRequired()
        rig.api.answers += WalletAddResult.Added(listOf(wallet(address = other)))
        rig.fill(address = other)
        rig.vm.save()
        awaitTrue("confirm B") { rig.vm.state.value.confirm?.action == walletAction(other) }
        late.complete(PasskeyFlowResult.Done(ConfirmToken("tok-for-A")))
        delay(50)
        assertEquals(listOf<String?>(null, null), rig.api.adds.map { it.confirmToken })
        assertEquals(walletAction(other), rig.vm.state.value.confirm?.action)
        assertNull("A's answer leaves B's sheet as it is", rig.vm.state.value.confirm?.error)
        rig.vm.confirmWithKey("passkey")
        awaitTrue("B done") { rig.vm.state.value.done != null }
        assertEquals("tok-key", rig.api.adds.last().confirmToken)
        assertEquals(walletAction(other).json(), rig.api.confirmActions.last())
    }

    @Test
    fun confirm_aLatePgpAnswer_isNeverSentWithALaterAddress() = runBlocking {
        val rig = Rig()
        rig.api.answers += confirmRequired()
        rig.fill(address = typed)
        rig.vm.save()
        awaitTrue("confirm A") { rig.vm.state.value.confirm != null }
        rig.vm.startPgp()
        awaitTrue("challenge") { rig.vm.state.value.confirm?.pgp != null }
        val late = kotlinx.coroutines.CompletableDeferred<String>()
        rig.api.pgpGate = late
        rig.vm.setPgpCode("right")
        rig.vm.finishPgp()
        rig.vm.cancelConfirm()
        awaitTrue("A closed") { !rig.vm.state.value.saving }
        rig.api.pgpGate = null
        rig.api.answers += confirmRequired()
        rig.fill(address = other)
        rig.vm.save()
        awaitTrue("confirm B") { rig.vm.state.value.confirm?.action == walletAction(other) }
        late.complete("tok-for-A")
        delay(50)
        assertEquals(2, rig.api.adds.size)
        assertTrue(rig.api.adds.none { it.confirmToken == "tok-for-A" })
        assertEquals(walletAction(other), rig.vm.state.value.confirm?.action)
    }


    @Test
    fun confirm_aLateFailureOrChallengeForAnEarlierAddress_neverTouchesTheLaterSheet() = runBlocking {
        val rig = Rig()
        rig.api.answers += confirmRequired()
        rig.fill(address = typed)
        rig.vm.save()
        awaitTrue("confirm A") { rig.vm.state.value.confirm != null }
        // A's key fails late, and A's PGP message arrives late.
        val lateKey = kotlinx.coroutines.CompletableDeferred<PasskeyFlowResult<ConfirmToken?>>()
        rig.api.keyGate = lateKey
        rig.vm.confirmWithKey("passkey")
        rig.vm.cancelConfirm()
        awaitTrue("A closed") { !rig.vm.state.value.saving }
        rig.api.keyGate = null
        rig.api.answers += confirmRequired()
        rig.fill(address = other)
        rig.vm.save()
        awaitTrue("confirm B") { rig.vm.state.value.confirm?.action == walletAction(other) }
        lateKey.complete(PasskeyFlowResult.Ceremony(PasskeyOutcome.Cancelled))
        delay(50)
        assertNull("A's failure is not B's", rig.vm.state.value.confirm?.error)

        val lateChallenge = kotlinx.coroutines.CompletableDeferred<PgpChallengeDto>()
        rig.api.pgpStartGate = lateChallenge
        rig.vm.startPgp()
        rig.vm.cancelConfirm()
        awaitTrue("B closed") { !rig.vm.state.value.saving }
        rig.api.pgpStartGate = null
        rig.api.answers += confirmRequired()
        rig.fill(address = typed)
        rig.vm.save()
        awaitTrue("confirm C") { rig.vm.state.value.confirm?.action == walletAction(typed) }
        lateChallenge.complete(PgpChallengeDto("ch-late", "-----BEGIN PGP MESSAGE----- for B"))
        delay(50)
        assertNull("B's message is not C's", rig.vm.state.value.confirm?.pgp)
    }

    @Test
    fun confirm_cancel_reset_andClear_cancelTheMethodsCallInFlight() = runBlocking {
        val rig = Rig()
        rig.api.answers += confirmRequired()
        rig.fill()
        rig.vm.save()
        awaitTrue("confirm") { rig.vm.state.value.confirm != null }
        rig.api.cancellableKey = true
        rig.api.keyGate = kotlinx.coroutines.CompletableDeferred()
        rig.vm.confirmWithKey("passkey")
        rig.vm.cancelConfirm()
        awaitTrue("cancelled") { rig.api.keyCancelled }

        rig.api.keyCancelled = false
        rig.api.answers += confirmRequired()
        rig.vm.save()
        awaitTrue("confirm") { rig.vm.state.value.confirm != null }
        rig.vm.confirmWithKey("passkey")
        rig.vm.reset()
        awaitTrue("cancelled by reset") { rig.api.keyCancelled }
    }

    @Test
    fun prove_aSecondWhileOneIsOpen_isRefusedBusy_andTheFirstStays() = runBlocking {
        // Bounded: a second prove that waits instead of being refused must fail here, never hang the run.
        withTimeout(10_000) { secondProve() }
    }

    private suspend fun kotlinx.coroutines.CoroutineScope.secondProve() {
        val rig = Rig()
        val first = launch(Dispatchers.Unconfined) { runCatching { rig.vm.prove(walletAction(typed)) } }
        awaitTrue("open") { rig.vm.state.value.confirm != null }
        val e = runCatching { withTimeout(2_000) { rig.vm.prove(walletAction(other)) } }.exceptionOrNull()
        assertTrue(e is com.x2f.demo.core.state.ConfirmAbort && e.busy)
        assertEquals(walletAction(typed), rig.vm.state.value.confirm?.action)
        rig.vm.cancelConfirm()
        first.join()
        assertNull(rig.vm.state.value.confirm)
    }

    @Test
    fun save_anAnswerInAnotherCase_withSpaces_orWithTwoWallets_isAMismatch() = runBlocking {
        for (answer in listOf(
            listOf(wallet(address = typed.lowercase())),
            listOf(wallet(address = " $typed ")),
            listOf(wallet(), wallet(id = "w-2")),
        )) {
            val rig = Rig()
            rig.api.answers += WalletAddResult.Added(answer)
            rig.fill()
            rig.vm.save()
            awaitTrue("error") { rig.vm.state.value.error != null }
            assertEquals(NewAddressCopy.MISMATCH, rig.vm.state.value.error)
            assertNull(rig.vm.state.value.done)
        }
    }

    @Test
    fun redacted_theStateTheConfirmAndTheRequest_neverPrintTheAddressOrSecrets() = runBlocking {
        val rig = Rig()
        rig.api.answers += confirmRequired()
        rig.fill(label = "Savings")
        val filled = rig.vm.state.value.toString()
        assertEquals(typed, rig.vm.state.value.trimmed)
        assertFalse(filled.contains(typed))
        assertFalse(filled.contains(typed.takeLast(6)))
        assertFalse(filled.contains("Savings"))
        rig.vm.save()
        awaitTrue("confirm") { rig.vm.state.value.confirm != null }
        rig.vm.startPgp()
        awaitTrue("challenge") { rig.vm.state.value.confirm?.pgp != null }
        rig.vm.setPgpCode("secret-code")
        val c = rig.vm.state.value.confirm.toString()
        assertFalse(c.contains(typed.takeLast(6)))
        assertFalse(c.contains(sha(typed)))
        assertFalse(c.contains("secret-code"))
        assertFalse(c.contains("BEGIN PGP"))
        val r = AddWalletRequest("other", "Savings", typed, true, "tok-1").toString()
        assertFalse(r.contains(typed))
        assertFalse(r.contains("tok-1"))
    }

    @Test
    fun ruleDto_decodesTheLiveApisAnswer() {
        // apps/api/src/wallets/routes.ts walletRule: { firstWallet, strongMethods } only.
        val r = X2fJson.decodeFromString(WalletRuleDto.serializer(), """{"firstWallet":true,"strongMethods":["pgp","passkey","security-key"]}""")
        assertEquals(WalletRuleDto(true, listOf("pgp", "passkey", "security-key")), r)
        assertEquals(WalletRuleDto(false, emptyList()), X2fJson.decodeFromString(WalletRuleDto.serializer(), """{"firstWallet":false,"strongMethods":[]}"""))
    }

    @Test
    fun load_andProve_answerSessionProofRequired_byRenewingOnce() = runBlocking {
        val proof = refusal(401, "session-proof-required")
        val api = Api().apply { ruleFailures += proof; meFailures += proof }
        val rig = Rig(api)
        awaitTrue("loaded") { rig.vm.state.value.loaded }
        assertEquals(true, rig.vm.state.value.owner)
        assertEquals(false, rig.vm.state.value.rule?.firstWallet)
        assertEquals(2, api.renews)
        // In prove: the methods are read again after a renewal.
        api.answers += confirmRequired()
        api.meFailures += proof
        rig.fill()
        rig.vm.save()
        awaitTrue("confirm") { rig.vm.state.value.confirm != null }
        assertEquals(3, api.renews)
        // A renewal that fails: the account is unknown, and Save stays off.
        val failing = Api().apply { meFailures += proof; renewOk = false }
        val r2 = Rig(failing)
        awaitTrue("loaded") { r2.vm.state.value.loaded }
        assertNull(r2.vm.state.value.owner)
        r2.fill()
        assertFalse(r2.vm.state.value.canSave)
        r2.vm.save()
        assertTrue(failing.adds.isEmpty())
        // Another refusal is not renewed.
        val other401 = Api().apply { meFailures += refusal(401, "not-authenticated") }
        val r3 = Rig(other401)
        awaitTrue("loaded") { r3.vm.state.value.loaded }
        assertEquals(0, other401.renews)
        r3.vm.retryLoad()
        awaitTrue("owner") { r3.vm.state.value.owner == true }
    }

    @Test
    fun withSessionProof_aRetryRefusedAgain_renewsOnce_andTheRefusalPropagates() = runBlocking {
        // #41 re-review (mutant N15): the retry is not itself retried, even when the renewal succeeds.
        val proof = refusal(401, "session-proof-required")
        val api = Api()
        var calls = 0
        val e = withTimeout(5_000) {
            runCatching {
                com.x2f.demo.core.state.withSessionProof(api) {
                    calls++
                    kotlinx.coroutines.yield()
                    throw proof
                }
            }.exceptionOrNull()
        }
        assertSame(proof, e)
        assertEquals(1, api.renews)
        assertEquals(2, calls)
    }

    @Test
    fun save_theAddRefusedSessionProofRequired_isSentOnceMoreAfterARenewal() = runBlocking {
        // #41 re-review: POST /v1/wallets is wrapped in withSessionProof too.
        val rig = Rig()
        awaitTrue("loaded") { rig.vm.state.value.loaded }
        val before = rig.api.renews
        rig.api.answers += refusal(401, "session-proof-required")
        rig.api.answers += WalletAddResult.Added(listOf(wallet()))
        rig.fill()
        rig.vm.save()
        awaitTrue("done") { rig.vm.state.value.done != null }
        assertEquals(AddWalletDone.Usable("w-new"), rig.vm.state.value.done)
        assertEquals(before + 1, rig.api.renews)
        assertEquals(2, rig.api.adds.size)
        // A renewal that fails: the refusal stands and nothing is sent again.
        val r2 = Rig(Api().apply { renewOk = false })
        awaitTrue("loaded") { r2.vm.state.value.loaded }
        r2.api.answers += refusal(401, "session-proof-required")
        r2.fill()
        r2.vm.save()
        awaitTrue("stopped") { r2.api.adds.isNotEmpty() && !r2.vm.state.value.saving }
        assertEquals(1, r2.api.adds.size)
        assertNull(r2.vm.state.value.done)
    }

    @Test
    fun reset_onADispatchedDispatcher_dropsTheKeyCallInFlight() = runBlocking {
        // #41 re-review (N4): off Unconfined, prove's finally runs after reset() has let go of the confirm,
        // so reset itself must cancel the method's call.
        val exec = java.util.concurrent.Executors.newSingleThreadExecutor()
        val main = exec.asCoroutineDispatcher()
        try {
            val api = Api().apply { cancellableKey = true; keyGate = kotlinx.coroutines.CompletableDeferred() }
            api.answers += confirmRequired()
            val vault = MemVault()
            val pins = PayoutPinStore(PayoutPinStoreTest.FakePinVault(), Dispatchers.Unconfined) { 1L }
            val store = WalletRecordStore(vault, pins, Dispatchers.Unconfined)
            val vmScope = CoroutineScope(SupervisorJob() + main)
            val vm = kotlinx.coroutines.withContext(main) { AddWalletViewModel(api, store, vmScope).also { it.open(1) } }
            awaitTrue("loaded") { vm.state.value.loaded }
            kotlinx.coroutines.withContext(main) {
                vm.setLabel("Savings")
                vm.setAddress(typed)
                vm.save()
            }
            awaitTrue("confirm") { vm.state.value.confirm != null }
            kotlinx.coroutines.withContext(main) { vm.confirmWithKey("passkey") }
            awaitTrue("key asked") { api.confirmActions.isNotEmpty() }
            kotlinx.coroutines.withContext(main) { vm.reset() }
            awaitTrue("key call cancelled") { api.keyCancelled }
            assertNull(vm.state.value.confirm)
            vmScope.cancel()
        } finally {
            exec.shutdownNow()
        }
        Unit
    }

    @Test
    fun route_isShownOnlyLive_signedIn_fromAQuote() {
        assertTrue(com.x2f.demo.core.state.liveAddWalletShown(true, true, true))
        assertFalse(com.x2f.demo.core.state.liveAddWalletShown(false, true, true))
        assertFalse(com.x2f.demo.core.state.liveAddWalletShown(true, false, true))
        assertFalse(com.x2f.demo.core.state.liveAddWalletShown(true, true, false))
    }

    companion object {
        fun refusal(status: Int, code: String, raw: JsonObject = JsonObject(emptyMap()), retry: Long? = null) =
            X2fApiException(status, X2fApiError.from(ApiErrorBody(error = code, retryAfterSeconds = retry, raw = raw), null), ApiErrorBody(error = code, retryAfterSeconds = retry, raw = raw), "POST", "/v1/wallets")

        const val STAGED = """{"status":"staged","changeId":"chg-1"}"""
    }
}
