package com.x2f.demo

import com.x2f.demo.core.crypto.ChatIdentity
import com.x2f.demo.core.crypto.ChatParticipants
import com.x2f.demo.core.crypto.ChatProtocolV2
import com.x2f.demo.core.crypto.ChatRole
import com.x2f.demo.core.crypto.ChatSodium
import com.x2f.demo.core.crypto.EscrowEnvelopeV1
import com.x2f.demo.core.crypto.ModAttestation
import com.x2f.demo.core.crypto.hex
import com.x2f.demo.core.escrow.ConfirmedDealRecord
import com.x2f.demo.core.escrow.ConfirmedTradeRecord
import com.x2f.demo.core.escrow.DerivedEscrowAddress
import com.x2f.demo.core.escrow.EscrowParty
import com.x2f.demo.core.escrow.EscrowPartyChannel
import com.x2f.demo.core.escrow.EscrowTransport
import com.x2f.demo.core.escrow.EscrowWalletEngine
import com.x2f.demo.core.escrow.LocalEscrowStore
import com.x2f.demo.core.escrow.LocalEscrowVault
import com.x2f.demo.core.escrow.MultisigSession
import com.x2f.demo.core.escrow.Outcome
import com.x2f.demo.core.escrow.Payout
import com.x2f.demo.core.escrow.PartyListener
import com.x2f.demo.core.escrow.PartyStore
import com.x2f.demo.core.escrow.SavedMultisigSession
import com.x2f.demo.core.escrow.SignalsVault
import com.x2f.demo.core.escrow.StagingEscrowWalletEngine
import com.x2f.demo.core.escrow.StagingLedger
import com.x2f.demo.core.network.X2fApiEndpoints
import com.x2f.demo.core.network.X2fSite
import com.x2f.demo.core.security.PayoutFacts
import com.x2f.demo.core.security.PayoutPinStore
import com.x2f.demo.core.security.SettlementKind
import com.x2f.demo.core.security.canonicalJson
import com.x2f.demo.core.security.escrowPlan
import com.x2f.demo.core.security.payoutsFor
import com.x2f.demo.core.state.EscrowRunAction
import com.x2f.demo.core.state.EscrowRunRecord
import com.x2f.demo.core.state.EscrowRunStore
import com.x2f.demo.core.state.IntentRecord
import com.x2f.demo.core.state.EscrowRunPhase
import com.x2f.demo.core.state.EscrowRunRefused
import com.x2f.demo.core.state.EscrowRuntimeDeps
import com.x2f.demo.core.state.EscrowTransportFactory
import com.x2f.demo.core.state.FeeWallets
import com.x2f.demo.core.state.LiveEscrowRuntime
import com.x2f.demo.core.state.TradeEscrowRun
import com.x2f.demo.core.state.asEscrowRuntimeApi
import com.x2f.demo.core.state.fiatCentsOf
import io.ktor.client.engine.mock.MockEngine
import io.ktor.client.engine.mock.respond
import io.ktor.client.engine.mock.toByteArray
import io.ktor.http.Headers
import io.ktor.http.HttpHeaders
import io.ktor.http.HttpMethod
import io.ktor.http.HttpStatusCode
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotSame
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.math.BigInteger
import java.security.MessageDigest
import java.util.Collections

/**
 * The live escrow runtime end to end (Track 14): two Android runs (buyer, seller) and a moderator fake (its own
 * multisig party) over an in-memory relay, the API on a Ktor MockEngine (identity registration, the attestation
 * signed by a pinned moderation key, the trade view, the ruling statement), staging wallets on one fake chain.
 * Setup to a committed escrow address, release by agreement, a dispute settled by a verified ruling, restarts
 * mid-setup and mid-release, the payout prompt rules, and teardown stopping the party.
 */
class LiveEscrowRuntimeTest {
    private val code = "ABCD-EFGH-JKMN-PQRS"
    private fun sha(s: String) = MessageDigest.getInstance("SHA-256").digest(s.toByteArray())
    private val modKey = ChatIdentity.fromSeed(sha("runtime-test/mod-signing-key"))
    private val modId = ChatIdentity.fromSeed(sha("runtime-test/mod"))
    private val buyerPayout = "4" + "B".repeat(94)
    private val sellerRefund = "4" + "S".repeat(94)
    private val fees = FeeWallets("4" + "F".repeat(94), "4" + "P".repeat(94))
    private val take = 1_000_000_000_000L
    private val rate = BigInteger("15000")
    private val maxFiat = fiatCentsOf(BigInteger.valueOf(take), rate)
    private val now = 1_764_547_200_000L // 2025-12-01T00:00:00.000Z

    /** The devices' clock: fixed unless a test moves it (the ruling poll is paced by it). */
    @Volatile private var clock = now
    private val iso = "2025-12-01T00:00:00.000Z"
    private val ledger = StagingLedger()
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)

    @After
    fun tearDown() {
        scope.cancel()
    }

    // ── the relay ────────────────────────────────────────────────────

    /** Every frame on a channel to the other roles connected there; a reopened role replaces its old socket. */
    private class Relay {
        val sockets = HashMap<String, HashMap<ChatRole, Socket>>()

        inner class Socket(val channel: String, val role: ChatRole) : EscrowTransport {
            val inbox = Channel<JsonElement>(Channel.UNLIMITED)
            @Volatile var closed = false
            override fun send(envelope: JsonObject) {
                if (closed) return
                val text = EscrowEnvelopeV1.frameText(envelope)
                val peers = synchronized(sockets) { sockets[channel]!!.filter { it.key != role }.values.toList() }
                for (p in peers) p.inbox.trySend(EscrowEnvelopeV1.parseFrame(text))
            }
            override suspend fun next(): JsonElement = inbox.receive()
            override fun onReconnect(cb: () -> Unit) {}
            override fun close() {
                closed = true
                inbox.close(IllegalStateException("closed"))
            }
        }

        fun open(channel: String, role: ChatRole): Socket = synchronized(sockets) {
            Socket(channel, role).also { sockets.getOrPut(channel) { HashMap() }[role] = it }
        }
    }

    private val relay = Relay()

    // ── the API ──────────────────────────────────────────────────────

    private val registered = Collections.synchronizedMap(HashMap<ChatRole, Pair<String, String>>())
    @Volatile var state = "funding"
    @Volatile var paidAt: String? = null
    @Volatile var settling: String? = null
    @Volatile var releasable = false
    @Volatile var ruling: JsonObject? = null

    /** The golden payment instructions and their attested hash (android-crypto-vectors.json `attestation`). */
    private val goldenSection = Json.parseToJsonElement(
        LiveEscrowRuntimeTest::class.java.classLoader!!.getResource("android-crypto-vectors.json")!!.readText(),
    ).jsonObject.getValue("attestation").jsonObject
    private val goldenInstructions = goldenSection.getValue("instructions").jsonPrimitive.content
    private val goldenInstructionsSha = goldenSection.getValue("attestation").jsonObject.getValue("terms").jsonObject
        .getValue("deal").jsonObject.getValue("instructionsSha256").jsonPrimitive.content

    /** The view's `paymentInstructions` as raw JSON (null: the key is left out); `methodId` as the view shows it. */
    @Volatile var instructionsJson: String? = JsonPrimitive(goldenInstructions).toString()
    @Volatile var viewMethod = "sepa"
    @Volatile var securedAt: String? = null
    private val posts = Collections.synchronizedList(mutableListOf<String>())

    private fun keys(signPublic: String, boxPublic: String) = JsonObject(mapOf("signPublic" to JsonPrimitive(signPublic), "boxPublic" to JsonPrimitive(boxPublic)))

    private fun attestationBody(): JsonObject {
        val b = registered.getValue(ChatRole.BUYER)
        val s = registered.getValue(ChatRole.SELLER)
        return JsonObject(
            mapOf(
                "v" to JsonPrimitive(1),
                "trade" to JsonPrimitive(code),
                "channels" to JsonObject(mapOf("escrow" to JsonPrimitive(ChatProtocolV2.channelFor(code, "escrow")), "signals" to JsonPrimitive(ChatProtocolV2.channelFor(code, "signals")))),
                "participants" to JsonObject(mapOf("buyer" to keys(b.first, b.second), "seller" to keys(s.first, s.second), "mod" to keys(modId.signPublic, modId.boxPublic))),
                "issuedAt" to JsonPrimitive(iso),
                "terms" to JsonObject(
                    mapOf(
                        "deal" to JsonObject(
                            mapOf(
                                "poster" to JsonPrimitive("seller"),
                                "takeAmountAtomic" to JsonPrimitive(take.toString()),
                                "currency" to JsonPrimitive("USD"),
                                "centsPerXmr" to JsonPrimitive(rate.toString()),
                                "maxFiatCents" to JsonPrimitive(maxFiat.toString()),
                                "methodId" to JsonPrimitive("sepa"),
                                "instructionsSha256" to JsonPrimitive(goldenInstructionsSha),
                            ),
                        ),
                        "payWindowMin" to JsonPrimitive(60),
                        "buyerPayout" to JsonPrimitive(buyerPayout),
                        "sellerRefund" to JsonPrimitive(sellerRefund),
                    ),
                ),
            ),
        )
    }

    private fun view(role: ChatRole): String = """{"code":"$code","role":"${role.wire}","poster":"seller","state":"$state",
        "counterparty":{"tradeTag":"sam","displayName":"Sam"},"methodId":"$viewMethod","amountAtomic":"$take",
        ${instructionsJson?.let { "\"paymentInstructions\":$it," } ?: ""}${securedAt?.let { "\"securedAt\":\"$it\"," } ?: ""}
        "fiatCents":"$maxFiat","lockedRate":{"currency":"USD","centsPerXmr":"$rate"},"maxFiatCents":"$maxFiat",
        "receivedAtomic":"0","releasable":$releasable,"takenAt":"$iso","payWindowMin":60,
        ${paidAt?.let { "\"paidAt\":\"$it\"," } ?: ""}${settling?.let { "\"settling\":\"$it\"," } ?: ""}"serverNow":"$iso"}"""

    private fun api(role: ChatRole): X2fApiEndpoints {
        val engine = MockEngine { req ->
            val path = req.url.encodedPath
            val json = Headers.build { append(HttpHeaders.ContentType, "application/json") }
            posts += "${role.wire} ${req.method.value} $path"
            when {
                path == "/v1/trades/$code/identity" && req.method == HttpMethod.Post -> {
                    val body = Json.parseToJsonElement(String(req.body.toByteArray())).jsonObject
                    val signPublic = body.getValue("signPublic").jsonPrimitive.content
                    val boxPublic = body.getValue("boxPublic").jsonPrimitive.content
                    assertTrue(ModAttestation.identityProofValid(code, role, signPublic, boxPublic, body.getValue("proof").jsonPrimitive.content))
                    val had = registered.putIfAbsent(role, signPublic to boxPublic)
                    if (had != null && had.first != signPublic) respond("""{"error":"identity-conflict"}""", HttpStatusCode.Conflict, json)
                    else if (had != null) respond("""{"error":"identity-exists"}""", HttpStatusCode.Conflict, json)
                    else respond("", HttpStatusCode.Created, json)
                }
                path == "/v1/trades/$code/attestation" ->
                    if (registered.size < 2) {
                        respond("""{"status":"pending"}""", HttpStatusCode.Accepted, json)
                    } else {
                        val body = attestationBody()
                        val sig = ChatSodium.ed25519Sign(modKey.signSecret, ModAttestation.attestationBytes(body)).hex()
                        respond(JsonObject(mapOf("attestation" to body, "sig" to JsonPrimitive(sig))).toString(), HttpStatusCode.OK, json)
                    }
                path == "/v1/trades/$code/ruling-statement" -> ruling?.let { respond(it.toString(), HttpStatusCode.OK, json) } ?: respond("", HttpStatusCode.NoContent)
                path == "/v1/trades/$code" -> respond(view(role), HttpStatusCode.OK, json)
                else -> respond("""{"error":"not-found"}""", HttpStatusCode.NotFound, json)
            }
        }
        return X2fApiEndpoints(trader = X2fSite(baseUrlProvider = { "https://x2f.example" }), engine = engine)
    }

    // ── the devices ──────────────────────────────────────────────────

    private class Vault : SignalsVault, LocalEscrowVault {
        val values = java.util.concurrent.ConcurrentHashMap<String, String>()
        override fun read(key: String): String? = values[key]
        override fun contains(key: String): Boolean = values.containsKey(key)
        override fun write(key: String, value: String) { values[key] = value }
    }

    /** One phone: its vault and pins survive restarts (a new runtime over the same stores is a new process). */
    private inner class Device(
        val role: ChatRole,
        val dispatcher: kotlinx.coroutines.CoroutineDispatcher = Dispatchers.Default,
        val network: com.x2f.demo.core.escrow.MoneroNetwork = com.x2f.demo.core.escrow.MoneroNetwork.MAINNET,
    ) {
        val vault = Vault()
        val pinVault = PayoutPinStoreTest.FakePinVault()
        val pins = PayoutPinStore(pinVault, Dispatchers.Unconfined) { now }
        val api = api(role)
        val engine = CloseCounting(StagingEscrowWalletEngine(ledger = ledger))
        val own = if (role == ChatRole.BUYER) buyerPayout else sellerRefund
        val confirmed = ConfirmedTradeRecord(
            code = code, role = role.wire, ownAddress = own,
            deal = ConfirmedDealRecord("seller", take.toString(), "USD", rate.toString(), maxFiat.toString()),
        )
        /** Called as each transport of this device opens (after it opened). */
        @Volatile var onOpen: ((String) -> Unit)? = null
        var runtime = newRuntime()

        fun newRuntime() = LiveEscrowRuntime(
            EscrowRuntimeDeps(
                api = api.asEscrowRuntimeApi(),
                vault = vault,
                localStore = LocalEscrowStore(vault),
                pins = pins,
                engine = { engine },
                transports = EscrowTransportFactory { channel, r, _, _ -> relay.open(channel, r).also { onOpen?.invoke(channel) } },
                modSigningPublicHex = modKey.signPublic,
                feeWallets = fees,
                network = network,
                pollMs = 40,
                rulingPollMs = 40,
                partyResendMs = 40,
                now = { clock },
                newSeed = { sha("runtime-test/identity/${role.wire}/${System.nanoTime()}") },
                dispatcher = dispatcher,
                ioDispatcher = if (dispatcher == Dispatchers.Default) Dispatchers.IO else dispatcher,
            ),
            CoroutineScope(SupervisorJob(scope.coroutineContext[kotlinx.coroutines.Job]) + dispatcher),
        )

        fun record(): EscrowRunRecord? = EscrowRunStore(vault).load(code, role.wire)

        /** As the trade start does: the confirmed trade is stored first, then the run starts. */
        suspend fun run(): TradeEscrowRun {
            LocalEscrowStore(vault).putConfirmed(confirmed)
            return runtime.open(code, confirmed)!!
        }

        /** A process restart: the run stops (as on teardown) and a new runtime resumes from the same stores. */
        suspend fun restart(): TradeEscrowRun {
            runtime.closeAll()
            runtime = newRuntime()
            return runtime.open(code)!!
        }
    }

    /** Counts closes, and how many of this device's wallets are open at once (two would be two parties on one key set). */
    private class CloseCounting(val inner: StagingEscrowWalletEngine) : EscrowWalletEngine by inner {
        val closes = java.util.concurrent.atomic.AtomicInteger()
        val live = java.util.concurrent.atomic.AtomicInteger()
        val maxLive = java.util.concurrent.atomic.AtomicInteger()
        @Volatile var closeDelayMs = 0L

        /** The daemon is unreachable: every incoming() read (so funds()) fails with daemon-unavailable. */
        @Volatile var daemonDown = false
        private fun wrap(s: MultisigSession): MultisigSession {
            maxLive.accumulateAndGet(live.incrementAndGet(), ::maxOf)
            val closed = java.util.concurrent.atomic.AtomicBoolean()
            return object : MultisigSession by s {
                override suspend fun incoming() =
                    if (daemonDown) throw com.x2f.demo.core.escrow.EscrowEngineException(com.x2f.demo.core.escrow.EscrowEngineException.DAEMON_UNAVAILABLE, "down") else s.incoming()

                override suspend fun close() {
                    if (closeDelayMs > 0) delay(closeDelayMs)
                    closes.incrementAndGet()
                    if (closed.compareAndSet(false, true)) live.decrementAndGet()
                    s.close()
                }
            }
        }
        override suspend fun createMultisigSession(): MultisigSession = wrap(inner.createMultisigSession())
        override suspend fun resumeMultisigSession(saved: SavedMultisigSession): MultisigSession = wrap(inner.resumeMultisigSession(saved))
    }

    /** The moderator's own party (its service is a fake here): sets up, and builds the ruling's set. */
    private inner class Moderator {
        var stored: String? = null
        var address: String? = null
        val channel = EscrowPartyChannel.forParty(relay.open(ChatProtocolV2.channelFor(code, "escrow"), ChatRole.MOD), 40) { send, close ->
            EscrowParty(
                ChatRole.MOD, ChatProtocolV2.channelFor(code, "escrow"), modId, participants(), StagingEscrowWalletEngine(ledger = ledger),
                object : PartyStore {
                    override suspend fun load() = stored
                    override suspend fun save(wire: String) { stored = wire }
                },
                send, close,
                object : PartyListener {
                    override fun onReady(address: DerivedEscrowAddress) { this@Moderator.address = address.address }
                },
                resendMs = 40, resendMaxMs = 160,
            )
        }

        fun start() = channel.start(scope)
    }

    private fun participants(): ChatParticipants {
        val b = registered.getValue(ChatRole.BUYER)
        val s = registered.getValue(ChatRole.SELLER)
        return ChatParticipants(
            com.x2f.demo.core.crypto.ChatPublicKeys(b.first, b.second),
            com.x2f.demo.core.crypto.ChatPublicKeys(s.first, s.second),
            modId.publicKeys,
        )
    }

    private suspend fun until(what: String, ms: Long = 20_000, ok: suspend () -> Boolean) {
        try {
            withTimeout(ms) { while (!ok()) delay(20) }
        } catch (e: Exception) {
            throw AssertionError("timed out waiting for: $what", e)
        }
    }

    private val funds = escrowPlan(take, "seller").first

    /** Chain: blocks keep coming (what lands in the pool is mined). */
    private fun mining() = scope.launch {
        while (true) {
            delay(30)
            ledger.mine(1)
        }
    }

    private suspend fun setUp(buyer: Device, seller: Device): Triple<TradeEscrowRun, TradeEscrowRun, Moderator> {
        val b = buyer.run()
        val s = seller.run()
        until("both registered") { registered.size == 2 }
        val mod = Moderator().also { it.start() }
        until("both ready (buyer ${b.status.value}, seller ${s.status.value}, mod ${mod.address != null})") {
            b.status.value.escrowAddress != null && s.status.value.escrowAddress != null
        }
        return Triple(b, s, mod)
    }

    private suspend fun fund() {
        ledger.fund(BigInteger.valueOf(funds))
        ledger.mine(12)
        state = "secured"
        releasable = true
    }

    // ── tests ────────────────────────────────────────────────────────

    @Test
    fun setupCommitsTheEscrowAddressTheirOwnWalletsDerived() = runBlocking {
        val buyer = Device(ChatRole.BUYER)
        val seller = Device(ChatRole.SELLER)
        val (b, s, mod) = setUp(buyer, seller)
        val address = b.status.value.escrowAddress!!
        assertEquals(address, s.status.value.escrowAddress)
        until("mod ready") { mod.address != null }
        assertEquals(address, mod.address)
        // Written to this device's escrow record only after EscrowAddressCheck.
        assertEquals(address, LocalEscrowStore(buyer.vault).read(code)!!.escrowAddress)
        assertEquals(EscrowRunPhase.READY, b.status.value.phase)
        // Nothing secret in the run record's text form, and nothing plaintext outside the vault (one store).
        assertTrue(buyer.vault.values.keys.any { it.startsWith("escrow_run_v1_") })
    }

    @Test
    fun theEscrowAddressIsCheckedAgainstTheBuildsNetwork() = runBlocking {
        // The staging wallets derive a mainnet address: a device built for stagenet refuses to commit it.
        val buyer = Device(ChatRole.BUYER, network = com.x2f.demo.core.escrow.MoneroNetwork.STAGENET)
        val seller = Device(ChatRole.SELLER)
        val b = buyer.run()
        val s = seller.run()
        until("both registered") { registered.size == 2 }
        Moderator().also { it.start() }
        until("seller ready, buyer stopped (${b.status.value})") { s.status.value.escrowAddress != null && b.status.value.phase == EscrowRunPhase.ERROR }
        assertEquals("escrow-failed", b.status.value.error)
        assertEquals(null, b.status.value.escrowAddress)
        assertEquals(null, LocalEscrowStore(buyer.vault).read(code))
        assertEquals('4', s.status.value.escrowAddress!![0])
    }

    @Test
    fun releaseByAgreementPaysTheBuyerOnceItsPayoutIsPinned() = runBlocking {
        val buyer = Device(ChatRole.BUYER)
        val seller = Device(ChatRole.SELLER)
        val (b, s, _) = setUp(buyer, seller)
        fund()
        mining()
        // The buyer is asked to confirm its payout wallet; nothing pays it before.
        until("prompt") { b.status.value.payoutToConfirm == buyerPayout }
        val refused = runCatching { b.act(EscrowRunAction.Paid(maxFiat)) }.exceptionOrNull()
        assertEquals("payout-not-confirmed", (refused as? EscrowRunRefused)?.reason)
        b.act(EscrowRunAction.ConfirmPayout(buyerPayout))
        until("no prompt") { b.status.value.payoutToConfirm == null }
        // "I've paid": fixed on the device, signed to the seller (trade.paid), then the API's state.
        b.act(EscrowRunAction.Paid(maxFiat))
        state = "paid"
        paidAt = iso
        until("seller fixed the buyer's signed amount") { s.status.value.amountAtomic == BigInteger.valueOf(take) }
        s.act(EscrowRunAction.Release)
        settling = "release"
        state = "settling"
        until("both done", 30_000) { b.status.value.phase == EscrowRunPhase.DONE && s.status.value.phase == EscrowRunPhase.DONE }
        val tx = ledger.txs.single()
        assertTrue(tx.outputs.any { it.first == buyerPayout })
        assertTrue(tx.outputs.none { it.first == sellerRefund })
    }

    @Test
    fun aBuyerNeverCoSignsAReleaseToAPayoutThatIsNotPinnedWhenItSigns() = runBlocking {
        val buyer = Device(ChatRole.BUYER)
        val seller = Device(ChatRole.SELLER)
        val (b, s, _) = setUp(buyer, seller)
        // Confirmed and paid while the funds are not yet spendable (the buyer hands its part over only then).
        state = "secured"
        releasable = true
        b.act(EscrowRunAction.ConfirmPayout(buyerPayout))
        b.act(EscrowRunAction.Paid(maxFiat))
        state = "paid"
        paidAt = iso
        // The pin is gone (cleared app data, a wiped keystore entry) before the buyer ever signs.
        synchronized(buyer.pinVault) { buyer.pinVault.entries.clear() }
        until("buyer prompted again") { b.status.value.payoutToConfirm == buyerPayout }
        ledger.fund(BigInteger.valueOf(funds))
        ledger.mine(12)
        mining()
        until("seller fixed the buyer's signed amount") { s.status.value.amountAtomic == BigInteger.valueOf(take) }
        s.act(EscrowRunAction.Release)
        settling = "release"
        state = "settling"
        delay(1_500)
        assertTrue(ledger.txs.isEmpty())
        assertEquals(buyerPayout, b.status.value.payoutToConfirm)
        // Confirmed again: the same release completes.
        b.act(EscrowRunAction.ConfirmPayout(buyerPayout))
        until("both done", 30_000) { b.status.value.phase == EscrowRunPhase.DONE && s.status.value.phase == EscrowRunPhase.DONE }
        assertTrue(ledger.txs.single().outputs.any { it.first == buyerPayout })
    }

    @Test
    fun aDisputeIsSettledOnlyByARulingVerifiedOnTheDeviceAndASellerWinNeverPromptsTheBuyer() = runBlocking {
        val buyer = Device(ChatRole.BUYER)
        val seller = Device(ChatRole.SELLER)
        val (b, s, mod) = setUp(buyer, seller)
        fund()
        mining()
        state = "disputed"
        until("buyer prompted while no ruling") { b.status.value.payoutToConfirm == buyerPayout }
        val escrow = b.status.value.escrowAddress!!
        val to = payoutsFor(
            PayoutFacts(SettlementKind.DISPUTE_SELLER, take, "seller", funds, buyerPayout, sellerRefund, fees.feeWallet, fees.payrollWallet),
        ).map { Payout(it.address, BigInteger.valueOf(it.amountAtomic), it.bearsNetworkFee) }
        // A statement under another key is never taken.
        ruling = signedRuling(escrow, "seller", to, ChatIdentity.fromSeed(sha("not-the-mod-key")))
        delay(300)
        assertNull(s.status.value.rulingWinner)
        assertEquals(buyerPayout, b.status.value.payoutToConfirm)
        // The real one: verified against modSigningPublic and this device's own escrow address.
        ruling = signedRuling(escrow, "seller", to, modKey)
        clock += 1_000 // the next ruling poll is due
        until("seller saw the ruling") { s.status.value.rulingWinner == "seller" }
        until("buyer saw the ruling") { b.status.value.rulingWinner == "seller" }
        // Round 1 verified seller ruling that pays the buyer nothing: no payout prompt.
        assertNull(b.status.value.payoutToConfirm)
        // The moderator builds the ruling's set; the seller co-signs it.
        val o = Outcome(to, ChatRole.MOD, ChatRole.SELLER)
        mod.channel.settle(o)
        until("seller done", 30_000) { s.status.value.phase == EscrowRunPhase.DONE }
        val tx = ledger.txs.single()
        assertTrue(tx.outputs.any { it.first == sellerRefund })
        assertTrue(tx.outputs.none { it.first == buyerPayout })
    }

    @Test
    fun aBuyerWinStillNeedsThePinAndPromptsUntilConfirmed() = runBlocking {
        val buyer = Device(ChatRole.BUYER)
        val seller = Device(ChatRole.SELLER)
        val (b, _, _) = setUp(buyer, seller)
        fund()
        state = "disputed"
        val escrow = b.status.value.escrowAddress!!
        val to = payoutsFor(
            PayoutFacts(SettlementKind.DISPUTE_BUYER, take, "seller", funds, buyerPayout, sellerRefund, fees.feeWallet, fees.payrollWallet),
        ).map { Payout(it.address, BigInteger.valueOf(it.amountAtomic), it.bearsNetworkFee) }
        ruling = signedRuling(escrow, "buyer", to, modKey)
        until("buyer saw the ruling") { b.status.value.rulingWinner == "buyer" }
        assertEquals(buyerPayout, b.status.value.payoutToConfirm)
        assertEquals("payout-not-confirmed", b.status.value.refusal)
    }

    @Test
    fun aRestartMidSetupResumesTheSameIdentityAndWallet() = runBlocking {
        val buyer = Device(ChatRole.BUYER)
        val seller = Device(ChatRole.SELLER)
        val b0 = buyer.run()
        val s = seller.run()
        until("both registered") { registered.size == 2 }
        until("buyer setting up") { b0.status.value.phase == EscrowRunPhase.SETTING_UP }
        val identity = registered.getValue(ChatRole.BUYER)
        // The process dies mid-setup (no moderator yet): the run is stopped and its wallet closed.
        val b = buyer.restart()
        assertTrue(buyer.engine.closes.get() >= 1)
        Moderator().start()
        until("ready after restart") { b.status.value.escrowAddress != null && s.status.value.escrowAddress != null }
        assertEquals(s.status.value.escrowAddress, b.status.value.escrowAddress)
        assertEquals(identity, registered.getValue(ChatRole.BUYER)) // never a new trade identity
        assertEquals(1, synchronized(posts) { posts.count { it == "buyer POST /v1/trades/$code/identity" } })
    }

    @Test
    fun aRestartMidReleaseSettlesTheSameStoredOutcome() = runBlocking {
        val buyer = Device(ChatRole.BUYER)
        val seller = Device(ChatRole.SELLER)
        val (b, s0, _) = setUp(buyer, seller)
        fund()
        b.act(EscrowRunAction.ConfirmPayout(buyerPayout))
        b.act(EscrowRunAction.Paid(maxFiat))
        state = "paid"
        paidAt = iso
        until("seller fixed the amount") { s0.status.value.amountAtomic == BigInteger.valueOf(take) }
        s0.act(EscrowRunAction.Release)
        settling = "release"
        state = "settling"
        // The seller's process dies right after the tap: the intent (and its outcome) were saved first.
        val s = seller.restart()
        mining()
        until("both done after restart", 30_000) { b.status.value.phase == EscrowRunPhase.DONE && s.status.value.phase == EscrowRunPhase.DONE }
        assertEquals(1, ledger.txs.size)
    }

    @Test
    fun closingTheRunStopsThePartyAndClosesItsWallet() = runBlocking {
        val buyer = Device(ChatRole.BUYER)
        val seller = Device(ChatRole.SELLER)
        setUp(buyer, seller)
        val before = buyer.engine.closes.get()
        buyer.runtime.close(code)
        until("wallet closed") { buyer.engine.closes.get() > before }
        val socket = relay.sockets[ChatProtocolV2.channelFor(code, "escrow")]!![ChatRole.BUYER]!!
        assertTrue(socket.closed)
    }

    /** Every payout prompt [run] emits from now on (the room would show each one). */
    private fun prompts(run: TradeEscrowRun): MutableList<String> {
        val seen = Collections.synchronizedList(mutableListOf<String>())
        scope.launch { run.status.collect { st -> st.payoutToConfirm?.let { seen += it } } }
        return seen
    }

    private fun disputePayouts(kind: SettlementKind) = payoutsFor(
        PayoutFacts(kind, take, "seller", funds, buyerPayout, sellerRefund, fees.feeWallet, fees.payrollWallet),
    ).map { Payout(it.address, BigInteger.valueOf(it.amountAtomic), it.bearsNetworkFee) }

    @Test
    fun aSellerRulingVerifiedOnceKeepsTheBuyerUnpromptedAfterARestartAndItsWinnerIsKept() = runBlocking {
        val buyer = Device(ChatRole.BUYER)
        val seller = Device(ChatRole.SELLER)
        val (b0, _, _) = setUp(buyer, seller)
        fund()
        state = "disputed"
        val escrow = b0.status.value.escrowAddress!!
        ruling = signedRuling(escrow, "seller", disputePayouts(SettlementKind.DISPUTE_SELLER), modKey)
        until("buyer saw the ruling") { b0.status.value.rulingWinner == "seller" }
        assertNull(b0.status.value.payoutToConfirm)
        assertTrue(buyer.record()!!.sellerRulingPaysBuyerNothing)
        // The process restarts and the service serves no statement now (204): still no prompt, ever.
        ruling = null
        val b = buyer.restart()
        val seen = prompts(b)
        until("ready after restart") { b.status.value.escrowAddress != null }
        clock += 1_000
        delay(600)
        assertEquals(emptyList<String>(), synchronized(seen) { seen.toList() })
        // A statement with another winner (even signed by the moderator) is never taken: the first winner is kept.
        ruling = signedRuling(escrow, "buyer", disputePayouts(SettlementKind.DISPUTE_BUYER), modKey)
        clock += 1_000
        delay(600)
        assertEquals("seller", b.status.value.rulingWinner)
        assertEquals("seller", buyer.record()!!.rulingWinner)
        assertEquals(emptyList<String>(), synchronized(seen) { seen.toList() })
    }

    @Test
    fun aResumedStoredOutcomeIsSettledOnlyIfThePolicyStillAllowsIt() = runBlocking {
        val buyer = Device(ChatRole.BUYER)
        val seller = Device(ChatRole.SELLER)
        val (b, s, _) = setUp(buyer, seller)
        state = "secured"
        releasable = true
        b.act(EscrowRunAction.ConfirmPayout(buyerPayout))
        b.act(EscrowRunAction.Paid(maxFiat))
        state = "paid"
        paidAt = iso
        until("seller fixed the buyer's signed amount") { s.status.value.amountAtomic == BigInteger.valueOf(take) }
        // The buyer's process stops before the funds unlock, and its pin is lost meanwhile.
        buyer.runtime.closeAll()
        synchronized(buyer.pinVault) { buyer.pinVault.entries.clear() }
        ledger.fund(BigInteger.valueOf(funds))
        ledger.mine(12)
        mining()
        s.act(EscrowRunAction.Release)
        settling = "release"
        state = "settling"
        until("seller's release outcome") { seller.record()?.intent?.outcome != null }
        // The buyer's stored intent holds that very outcome (as if it had stored it before the stop).
        val o = seller.record()!!.intent!!.outcome!!
        EscrowRunStore(buyer.vault).save(buyer.record()!!.copy(intent = IntentRecord("release", o, done = false, auto = true)))
        val b2 = buyer.restart()
        until("buyer ready again") { b2.status.value.escrowAddress != null }
        delay(1_500)
        assertTrue(ledger.txs.isEmpty())
        assertEquals(buyerPayout, b2.status.value.payoutToConfirm)
    }

    @Test
    fun aReleaseIsNeverBuiltForAnotherAmountThanTheOneItWasFirstBoundTo() = runBlocking {
        val buyer = Device(ChatRole.BUYER)
        val seller = Device(ChatRole.SELLER)
        val (b, s0, _) = setUp(buyer, seller)
        fund()
        mining()
        b.act(EscrowRunAction.ConfirmPayout(buyerPayout))
        b.act(EscrowRunAction.Paid(maxFiat))
        state = "paid"
        paidAt = iso
        until("seller fixed the buyer's signed amount") { s0.status.value.amountAtomic == BigInteger.valueOf(take) }
        // The seller's record says a release for another amount was handed over before.
        seller.runtime.closeAll()
        EscrowRunStore(seller.vault).save(seller.record()!!.copy(releaseBoundAtomic = (take + 1).toString()))
        val s = seller.restart()
        until("seller ready again") { s.status.value.escrowAddress != null }
        s.act(EscrowRunAction.Release)
        settling = "release"
        state = "settling"
        delay(1_500)
        assertTrue(ledger.txs.isEmpty())
        assertEquals("amount-changed", s.status.value.refusal)
    }

    private fun closeThenOpenNeverRunsTwoParties(dispatcher: kotlinx.coroutines.CoroutineDispatcher) = runBlocking {
        val buyer = Device(ChatRole.BUYER, dispatcher)
        val seller = Device(ChatRole.SELLER)
        val (b, s, _) = setUp(buyer, seller)
        assertEquals(1, buyer.engine.maxLive.get())
        // The old party's stop takes a while (its wallet closes slowly); the room reopens at once.
        buyer.engine.closeDelayMs = 300
        val closesBefore = buyer.engine.closes.get()
        buyer.runtime.close(code)
        assertTrue(b.halted)
        val b2 = buyer.runtime.open(code)!!
        assertNotSame(b, b2)
        assertFalse(b2.halted)
        // open() returned only after the old wallet closed: one party (one wallet) on these keys at any time.
        assertTrue(buyer.engine.closes.get() > closesBefore)
        until("ready after reopen") { b2.status.value.escrowAddress != null }
        assertEquals(s.status.value.escrowAddress, b2.status.value.escrowAddress)
        assertEquals(1, buyer.engine.maxLive.get())
    }

    /** Reviewer probe: a close that lands while a run is building its party (as the escrow transport opens). */
    private fun closeWhileStartingNeverLeaksAWallet(dispatcher: kotlinx.coroutines.CoroutineDispatcher) = runBlocking {
        val buyer = Device(ChatRole.BUYER, dispatcher)
        val seller = Device(ChatRole.SELLER)
        setUp(buyer, seller)
        buyer.runtime.closeAll()
        assertEquals(0, buyer.engine.live.get())
        val escrowChannel = ChatProtocolV2.channelFor(code, "escrow")
        // The halt begins AND finishes inside the window (after the transport opened, before the party is installed).
        buyer.onOpen = { ch -> if (ch == escrowChannel) runBlocking { buyer.runtime.closeAll() } }
        repeat(10) { i ->
            val r = buyer.runtime.open(code)!!
            until("probe run $i halted") { r.halted }
            r.halt()
            assertEquals("no wallet open after probe run $i", 0, buyer.engine.live.get())
        }
        buyer.onOpen = null
        // And the trade still runs afterwards, on one wallet.
        val b = buyer.runtime.open(code)!!
        until("ready again") { b.status.value.escrowAddress != null }
        buyer.runtime.closeAll()
        assertEquals("leaked wallets", 0, buyer.engine.live.get())
        assertTrue("wallets open at once: ${buyer.engine.maxLive.get()}", buyer.engine.maxLive.get() <= 1)
    }

    @Test
    fun aCloseWhileTheRunStartsNeverLeaksAWalletOnAWorkerDispatcher() = closeWhileStartingNeverLeaksAWallet(Dispatchers.Default)

    @Test
    fun aCloseWhileTheRunStartsNeverLeaksAWalletOnAnImmediateDispatcher() = closeWhileStartingNeverLeaksAWallet(Dispatchers.Unconfined)

    @Test
    fun afterShutdownNoRunOpens() = runBlocking {
        val buyer = Device(ChatRole.BUYER)
        LocalEscrowStore(buyer.vault).putConfirmed(buyer.confirmed)
        buyer.runtime.shutdown()
        assertNull(buyer.runtime.open(code))
    }

    @Test
    fun closeThenOpenWaitsForTheOldPartyToStopOnAWorkerDispatcher() = closeThenOpenNeverRunsTwoParties(Dispatchers.Default)

    @Test
    fun closeThenOpenWaitsForTheOldPartyToStopOnAnImmediateDispatcher() = closeThenOpenNeverRunsTwoParties(Dispatchers.Unconfined)

    @Test
    fun aRecordThatCannotBeReadBackStopsTheRunForGoodNeverAsARetry() = runBlocking {
        val buyer = Device(ChatRole.BUYER)
        buyer.vault.values[EscrowRunStore.KEY_PREFIX + code] = "{not json"
        val b = buyer.run()
        until("failed") { b.status.value.phase == EscrowRunPhase.ERROR }
        assertEquals("bad-record", b.status.value.error)
        assertFalse(b.status.value.retryable)
        assertTrue(registered.isEmpty()) // never a fresh identity over the lost one
    }

    // ── payment instructions (web instructionsAttested, Task 34 review I1) ──

    /** One tick on [run] with the view as it is now, then its status. */
    private suspend fun checked(run: TradeEscrowRun) = run.tick().let { run.status.value }

    @Test
    fun theGoldenInstructionsUnderTheAttestedMethodAreShown() = runBlocking {
        val buyer = Device(ChatRole.BUYER)
        val seller = Device(ChatRole.SELLER)
        val (b, s, _) = setUp(buyer, seller)
        fund()
        assertEquals("141e3cca148f1c923bce953b61ab723f66d4de34947e5864e5ac21d4d2270273", goldenInstructionsSha)
        val st = checked(b)
        assertEquals(goldenInstructions, st.paymentInstructions)
        assertFalse(st.instructionsMismatch)
        assertEquals(goldenInstructions, checked(s).paymentInstructions)
        assertFalse(st.toString().contains(goldenInstructions)) // the text never shows in logs
    }

    @Test
    fun anotherMethodOrAnotherTextIsAMismatchAndTheTextIsNeverShown() = runBlocking {
        val buyer = Device(ChatRole.BUYER)
        val seller = Device(ChatRole.SELLER)
        val (b, _, _) = setUp(buyer, seller)
        fund()
        assertEquals(goldenInstructions, checked(b).paymentInstructions)
        // The method is not the attested one (the text still hashes right).
        viewMethod = "interac"
        var st = checked(b)
        assertTrue(st.instructionsMismatch)
        assertNull(st.paymentInstructions)
        assertEquals("view-mismatch", st.refusal)
        // The text is not the attested one (one character off).
        viewMethod = "sepa"
        instructionsJson = JsonPrimitive(goldenInstructions + " ").toString()
        st = checked(b)
        assertTrue(st.instructionsMismatch)
        assertNull(st.paymentInstructions)
        assertNull(st.instructions!!.text)
        assertEquals("view-mismatch", st.refusal)
        // Right again: shown again.
        instructionsJson = JsonPrimitive(goldenInstructions).toString()
        st = checked(b)
        assertEquals(goldenInstructions, st.paymentInstructions)
        assertFalse(st.instructionsMismatch)
    }

    @Test
    fun aMalformedValueFailsClosedEvenBeforeTheEscrowIsSecured() = runBlocking {
        val buyer = Device(ChatRole.BUYER)
        val seller = Device(ChatRole.SELLER)
        val (b, _, _) = setUp(buyer, seller)
        assertEquals("funding", state)
        for (raw in listOf("42", "{}", "[\"x\"]", "true", JsonPrimitive("x".repeat(1001)).toString())) {
            instructionsJson = raw
            val st = checked(b)
            assertTrue(raw.take(20), st.instructionsMismatch)
            assertNull(st.paymentInstructions)
            assertEquals("view-mismatch", st.refusal)
        }
        // 1000 code points of astral text (2000 UTF-16 units) is still text a trade can lock: a plain hash mismatch.
        instructionsJson = JsonPrimitive("\uD83D\uDE00".repeat(1000)).toString()
        assertTrue(checked(b).instructionsMismatch)
    }

    @Test
    fun noInstructionsAreFineBeforeTheEscrowIsSecuredAndAMismatchOnceItIs() = runBlocking {
        val buyer = Device(ChatRole.BUYER)
        val seller = Device(ChatRole.SELLER)
        val (b, _, _) = setUp(buyer, seller)
        instructionsJson = null
        var st = checked(b)
        assertNull(st.instructions) // none yet: nothing shown, nothing warned
        assertFalse(st.instructionsMismatch)
        assertFalse(buyer.record()!!.securedSeen)
        // JSON null before securing is the same as none.
        instructionsJson = "null"
        assertNull(checked(b).instructions)
        // securedAt set (still `funding` per state): the text is due now.
        securedAt = iso
        st = checked(b)
        assertTrue(st.instructionsMismatch)
        assertEquals("view-mismatch", st.refusal)
        assertTrue(buyer.record()!!.securedSeen)
        // A secured state with no text, and no securedAt, is a mismatch too.
        securedAt = null
        instructionsJson = null
        state = "secured"
        assertTrue(checked(b).instructionsMismatch)
    }

    @Test
    fun securedSeenSurvivesARestartSoALaterViewWithoutTheTextIsStillAMismatch() = runBlocking {
        val buyer = Device(ChatRole.BUYER)
        val seller = Device(ChatRole.SELLER)
        val (b0, _, _) = setUp(buyer, seller)
        state = "secured"
        assertEquals(goldenInstructions, checked(b0).paymentInstructions)
        assertTrue(buyer.record()!!.securedSeen)
        // The API now claims the trade was never secured and sends no text: after a restart the device still knows.
        state = "funding"
        instructionsJson = null
        val b = buyer.restart()
        until("ready after restart") { b.status.value.escrowAddress != null }
        assertTrue(buyer.record()!!.securedSeen)
        val st = checked(b)
        assertTrue(st.instructionsMismatch)
        assertEquals("view-mismatch", st.refusal)
    }

    @Test
    fun theHashCacheKeepsTheLastTwoTextsAndEvictsTheLeastRecentlyUsed() = runBlocking {
        val buyer = Device(ChatRole.BUYER)
        val seller = Device(ChatRole.SELLER)
        val (b, _, _) = setUp(buyer, seller)
        fund()
        assertEquals(2, TradeEscrowRun.HASH_CACHE_MAX)
        val a = goldenInstructions
        val other = "Pay someone else"
        val third = "Pay a third party"
        fun show(t: String) { instructionsJson = JsonPrimitive(t).toString() }
        show(a)
        checked(b)
        assertEquals(listOf(a), b.cachedInstructionTexts())
        show(other)
        assertTrue(checked(b).instructionsMismatch)
        assertEquals(listOf(a, other), b.cachedInstructionTexts())
        // A hit: the cached result is used and the text becomes the most recently used.
        show(a)
        assertEquals(a, checked(b).paymentInstructions)
        assertEquals(listOf(other, a), b.cachedInstructionTexts())
        // A third text evicts the least recently used one (`other`), never the attested text just seen.
        show(third)
        assertTrue(checked(b).instructionsMismatch)
        assertEquals(listOf(a, third), b.cachedInstructionTexts())
        show(other)
        assertTrue(checked(b).instructionsMismatch)
        assertEquals(listOf(third, other), b.cachedInstructionTexts())
        show(a)
        assertEquals(a, checked(b).paymentInstructions)
        assertEquals(listOf(other, a), b.cachedInstructionTexts())
    }

    @Test
    fun theBuyersPaidTapIsRefusedWhileTheInstructionsAreNotTheAttestedOnes() = runBlocking {
        val buyer = Device(ChatRole.BUYER)
        val seller = Device(ChatRole.SELLER)
        val (b, s, _) = setUp(buyer, seller)
        fund()
        b.act(EscrowRunAction.ConfirmPayout(buyerPayout))
        // Other text: refused, nothing fixed, nothing signed to the seller.
        instructionsJson = JsonPrimitive("Pay to IBAN XX99 ATTACKER").toString()
        var refused = runCatching { b.act(EscrowRunAction.Paid(maxFiat)) }.exceptionOrNull()
        assertEquals("instructions-mismatch", (refused as? EscrowRunRefused)?.reason)
        assertTrue(b.status.value.instructionsMismatch)
        // No text on a secured trade: refused too.
        instructionsJson = null
        refused = runCatching { b.act(EscrowRunAction.Paid(maxFiat)) }.exceptionOrNull()
        assertEquals("instructions-mismatch", (refused as? EscrowRunRefused)?.reason)
        // Another method: refused too.
        instructionsJson = JsonPrimitive(goldenInstructions).toString()
        viewMethod = "interac"
        refused = runCatching { b.act(EscrowRunAction.Paid(maxFiat)) }.exceptionOrNull()
        assertEquals("instructions-mismatch", (refused as? EscrowRunRefused)?.reason)
        assertNull(buyer.record()!!.acceptedAtomic)
        assertFalse(buyer.record()!!.paidSeen)
        assertTrue(buyer.record()!!.securedSeen) // stored although the tap was refused
        delay(300)
        assertNull(seller.record()!!.paidPending)
        assertNull(s.status.value.amountAtomic)
        // The attested ones: the tap is taken.
        viewMethod = "sepa"
        b.act(EscrowRunAction.Paid(maxFiat))
        assertEquals(take.toString(), buyer.record()!!.acceptedAtomic)
        until("seller got the buyer's signed amount") { seller.record()?.paidPending != null }
    }

    @Test
    fun thePayoutRefusalClearsOnConfirmEvenWhileFundsCannotBeRead() = runBlocking {
        val buyer = Device(ChatRole.BUYER)
        val seller = Device(ChatRole.SELLER)
        val (b, _, _) = setUp(buyer, seller)
        state = "secured"
        until("payout refusal") { b.status.value.refusal == "payout-not-confirmed" && b.status.value.payoutToConfirm == buyerPayout }
        // The daemon goes away: every tick now returns before it recomputes the refusal.
        buyer.engine.daemonDown = true
        b.tick()
        assertEquals("payout-not-confirmed", b.status.value.refusal)
        b.act(EscrowRunAction.ConfirmPayout(buyerPayout))
        repeat(5) {
            b.tick()
            delay(50)
        }
        assertNull(b.status.value.payoutToConfirm)
        assertNull(b.status.value.refusal) // never "Confirm your payout wallet first" with no prompt to confirm it
        assertEquals(EscrowRunPhase.READY, b.status.value.phase)
    }

    @Test
    fun aTickSettlesNothingWhileTheInstructionsAreNotTheAttestedOnes() = runBlocking {
        val buyer = Device(ChatRole.BUYER)
        val seller = Device(ChatRole.SELLER)
        val (b, _, _) = setUp(buyer, seller)
        // Paid on the attested instructions while nothing is in escrow yet: the buyer's auto release intent is
        // stored, with no outcome and no bound amount (nothing to settle with an empty balance).
        state = "secured"
        releasable = true
        b.act(EscrowRunAction.ConfirmPayout(buyerPayout))
        b.act(EscrowRunAction.Paid(maxFiat))
        state = "paid"
        paidAt = iso
        until("auto release intent") { buyer.record()?.intent?.kind == "release" }
        val before = buyer.record()!!.intent!!
        assertNull(before.outcome)
        assertNull(buyer.record()!!.releaseBoundAtomic)
        // The server now shows other payment instructions; then the funds arrive and unlock.
        instructionsJson = JsonPrimitive("Pay to IBAN XX99 ATTACKER").toString()
        until("mismatch seen") { b.tick(); b.status.value.instructionsMismatch }
        ledger.fund(BigInteger.valueOf(funds))
        ledger.mine(12)
        mining()
        until("buyer's wallet sees the funds") { b.status.value.receivedAtomic == BigInteger.valueOf(funds) }
        repeat(10) {
            b.tick()
            delay(60)
        }
        // Nothing was handed to the party: no outcome, no bound amount, still the stored intent, no signing.
        val r = buyer.record()!!
        assertEquals(before, r.intent)
        assertNull(r.releaseBoundAtomic)
        assertEquals("view-mismatch", b.status.value.refusal)
        assertFalse(b.status.value.handedOff)
        assertTrue(b.status.value.phase == EscrowRunPhase.READY)
        assertTrue(ledger.txs.isEmpty())
        // Control: with the attested text again, the very same tick builds the release (the outcome is bound).
        instructionsJson = JsonPrimitive(goldenInstructions).toString()
        until("release outcome once the text is right") {
            b.tick()
            buyer.record()!!.intent?.outcome != null && buyer.record()!!.releaseBoundAtomic == take.toString()
        }
    }

    private fun signedRuling(escrow: String, winner: String, to: List<Payout>, key: ChatIdentity): JsonObject {
        val statement = JsonObject(
            mapOf(
                "v" to JsonPrimitive(1),
                "trade" to JsonPrimitive(code),
                "escrowAddress" to JsonPrimitive(escrow),
                "round" to JsonPrimitive(1),
                "rulingId" to JsonPrimitive("r1"),
                "outcome" to JsonPrimitive(if (winner == "buyer") "release-to-buyer" else "refund-to-seller"),
                "winner" to JsonPrimitive(winner),
                "payouts" to JsonArray(to.map { JsonObject(mapOf("address" to JsonPrimitive(it.address), "amountAtomic" to JsonPrimitive(it.amountAtomic.toString()))) }),
                "issuedAt" to JsonPrimitive(iso),
            ),
        )
        val sig = ChatSodium.ed25519Sign(key.signSecret, ("x2f/ruling-statement/v1\u0000" + canonicalJson(statement)).toByteArray(Charsets.UTF_8)).hex()
        return JsonObject(mapOf("statement" to statement, "sig" to JsonPrimitive(sig)))
    }

    init {
        assertNotNull(modKey)
    }
}
