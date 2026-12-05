package com.x2f.demo

import com.x2f.demo.core.crypto.ChatProtocolV2
import com.x2f.demo.core.escrow.ConfirmedDealRecord
import com.x2f.demo.core.escrow.ConfirmedTradeRecord
import com.x2f.demo.core.escrow.LocalEscrowStore
import com.x2f.demo.core.escrow.LocalEscrowVault
import com.x2f.demo.core.escrow.MoneroNetwork
import com.x2f.demo.core.escrow.PartyStateStore
import com.x2f.demo.core.escrow.RESTORE_SEQ_GAP
import com.x2f.demo.core.escrow.SignalsState
import com.x2f.demo.core.escrow.SignalsStateStore
import com.x2f.demo.core.escrow.SignalsVault
import com.x2f.demo.core.escrow.freshRoundAfterRestore
import com.x2f.demo.core.escrow.withoutWalletCache
import com.x2f.demo.core.network.ChatAttestationDto
import com.x2f.demo.core.network.ChatIdentityRequest
import com.x2f.demo.core.network.RulingStatementEnvelopeDto
import com.x2f.demo.core.network.TradeViewDto
import com.x2f.demo.core.security.PayoutPinStore
import com.x2f.demo.core.state.EscrowRunRecord
import com.x2f.demo.core.state.EscrowRunStore
import com.x2f.demo.core.state.EscrowRuntimeApi
import com.x2f.demo.core.state.EscrowRuntimeDeps
import com.x2f.demo.core.state.FeeWallets
import com.x2f.demo.core.state.LiveEscrowRuntime
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.util.Base64
import java.util.concurrent.atomic.AtomicBoolean

/**
 * The runtime's part of the restore (web runtime.ts run(): `loaded.restored` goes through restoredForRun before
 * anything runs): a restored trade's first run starts a fresh export/import round and jumps both seqs before it asks
 * the API for anything; a trade that was not restored resumes from its party state untouched.
 */
class EscrowBackupRuntimeTest {
    private class Vault : SignalsVault, LocalEscrowVault {
        val values = java.util.concurrent.ConcurrentHashMap<String, String>()
        override fun read(key: String): String? = values[key]
        override fun contains(key: String): Boolean = values.containsKey(key)
        override fun write(key: String, value: String) {
            values[key] = value
        }
        override fun erase(key: String): Boolean = values.remove(key).let { true }
    }

    private val code = "ABCD-EFGH-JKMN-PQRS"
    private val escrowChannel = ChatProtocolV2.channelFor(code, "escrow")
    private val signalsChannel = ChatProtocolV2.channelFor(code, "signals")
    private val party = Json.parseToJsonElement(javaClass.classLoader!!.getResourceAsStream("restore-vectors.json")!!.bufferedReader().use { it.readText() })
        .jsonObject.getValue("cases").jsonArray.map { it.jsonObject.getValue("state").jsonPrimitive.content }
        .first { it.contains("\"phase\":\"export\"") }
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)

    @After
    fun tearDown() = scope.cancel()

    /**
     * Answers nothing: the run waits on its first API call for ever (anything it does before is the restore). The
     * first call, whichever it is, records what the vault held at that moment in [atFirstCall].
     */
    private class Api(val asked: AtomicBoolean, val snapshot: () -> Map<String, String>) : EscrowRuntimeApi {
        @Volatile var atFirstCall: Map<String, String>? = null
        private fun first() {
            synchronized(this) { if (atFirstCall == null) atFirstCall = snapshot() }
            asked.set(true)
        }
        override suspend fun trade(code: String): TradeViewDto {
            first()
            awaitCancellation()
        }
        override suspend fun registerIdentity(code: String, body: ChatIdentityRequest) {
            first()
            awaitCancellation()
        }
        override suspend fun attestation(code: String): ChatAttestationDto {
            first()
            awaitCancellation()
        }
        override suspend fun rulingStatement(code: String): RulingStatementEnvelopeDto? = awaitCancellation()
        override suspend fun afterRefundStatement(code: String): RulingStatementEnvelopeDto? = awaitCancellation()
        override suspend fun settledStatement(code: String): RulingStatementEnvelopeDto? = awaitCancellation()
    }

    private fun start(restored: Boolean, registered: Boolean = true, partyWire: String = party, keysOnly: Boolean = false): Triple<Vault, AtomicBoolean, Api> = runBlocking {
        val v = Vault()
        val confirmed = ConfirmedTradeRecord(code = code, role = "seller", ownAddress = "4OwnAddress", deal = ConfirmedDealRecord("seller", "1000", "USD", "15000", "15000"))
        val store = LocalEscrowStore(v, Dispatchers.Unconfined)
        store.putConfirmed(confirmed)
        EscrowRunStore(v).save(
            EscrowRunRecord(
                code = code, role = "seller", identitySeed = Base64.getEncoder().encodeToString(ByteArray(32) { 7 }),
                identityCreatedAt = 1, sizeAtomic = "1000", registered = registered, restored = restored,
                restoredKeysOnly = keysOnly,
            ),
        )
        v.write(PartyStateStore.KEY_PREFIX + escrowChannel, partyWire)
        SignalsStateStore(v).save(SignalsState.new(signalsChannel).copy(seq = 3))
        val asked = AtomicBoolean(false)
        val api = Api(asked) { HashMap(v.values) }
        val runtime = LiveEscrowRuntime(
            EscrowRuntimeDeps(
                api = api,
                vault = v,
                localStore = store,
                pins = PayoutPinStore(PayoutPinStoreTest.FakePinVault(), Dispatchers.Unconfined) { 0L },
                engine = { error("no wallet in this test") },
                transports = { _, _, _, _ -> error("no transport in this test") },
                modSigningPublicHex = "00".repeat(32),
                feeWallets = FeeWallets("4" + "F".repeat(94), "4" + "P".repeat(94)),
                network = MoneroNetwork.MAINNET,
                pollMs = 20,
            ),
            scope,
        )
        runtime.open(code)
        withTimeout(10_000) { while (!asked.get()) delay(10) }
        Triple(v, asked, api)
    }

    @Test
    fun aRestoredTradesFirstRunStartsAFreshRoundBeforeAskingTheApiAnything() {
        val (v, _, api) = start(restored = true)
        assertEquals("stored before the first API call", freshRoundAfterRestore(party, escrowChannel), api.atFirstCall!![PartyStateStore.KEY_PREFIX + escrowChannel])
        assertEquals(freshRoundAfterRestore(party, escrowChannel), v.values[PartyStateStore.KEY_PREFIX + escrowChannel])
        assertEquals(3 + RESTORE_SEQ_GAP, SignalsStateStore(v).load(signalsChannel).seq)
        assertFalse("cleared once stored: a reload resumes it like any record", EscrowRunStore(v).load(code, "seller")!!.restored)
    }

    @Test
    fun anUnregisteredRestoredTradeStoresItsFreshRoundBeforeItRegisters() {
        // Its first API call is the identity registration: the fresh round and both seq jumps are stored before it.
        val (v, _, api) = start(restored = true, registered = false)
        val seen = api.atFirstCall!!
        assertEquals(freshRoundAfterRestore(party, escrowChannel), seen[PartyStateStore.KEY_PREFIX + escrowChannel])
        assertEquals(3 + RESTORE_SEQ_GAP, SignalsState.fromWire(seen.getValue(SignalsStateStore.KEY_PREFIX + signalsChannel)).seq)
        assertFalse(Json.decodeFromString(EscrowRunRecord.serializer(), seen.getValue(EscrowRunStore.KEY_PREFIX + code)).restored)
        assertFalse(EscrowRunStore(v).load(code, "seller")!!.restored)
    }

    @Test
    fun aTradeThatWasNotRestoredResumesItsPartyUntouched() {
        val (v, asked, _) = start(restored = false)
        assertTrue(asked.get())
        assertEquals(party, v.values[PartyStateStore.KEY_PREFIX + escrowChannel])
        assertEquals(3L, SignalsStateStore(v).load(signalsChannel).seq)
    }

    @Test
    fun aRestoredPartyMayOpenFromItsKeysOnlyUntilItsCacheIsStored() {
        // N5: restored with the keys only (as every backup is): the run record allows a keys-only open.
        val (v, _, _) = start(restored = true, partyWire = withoutWalletCache(party, code))
        assertTrue(EscrowRunStore(v).load(code, "seller")!!.restoredKeysOnly)
        // Its party has stored a cache since: the next start clears it, so an empty cache never opens again.
        val (w, _, _) = start(restored = false, keysOnly = true)
        withTimeoutOrNullBlocking { !EscrowRunStore(w).load(code, "seller")!!.restoredKeysOnly }
        assertFalse(EscrowRunStore(w).load(code, "seller")!!.restoredKeysOnly)
        // Still keys only: kept.
        val (u, _, _) = start(restored = false, keysOnly = true, partyWire = withoutWalletCache(party, code))
        assertTrue(EscrowRunStore(u).load(code, "seller")!!.restoredKeysOnly)
    }

    private fun withTimeoutOrNullBlocking(ok: () -> Boolean) = runBlocking { kotlinx.coroutines.withTimeoutOrNull(5_000) { while (!ok()) delay(10) } }
}
