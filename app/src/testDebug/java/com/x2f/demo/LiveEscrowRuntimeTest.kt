package com.x2f.demo

import com.x2f.demo.core.crypto.AttestedDeal
import com.x2f.demo.core.crypto.AttestedRecovery
import com.x2f.demo.core.crypto.AttestedTerms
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
import com.x2f.demo.core.state.OutcomeRecord
import com.x2f.demo.core.state.PriorIntentRecord
import com.x2f.demo.core.state.ReleasePriorRecord
import com.x2f.demo.core.state.EscrowRunPhase
import com.x2f.demo.core.state.EscrowRunRefused
import com.x2f.demo.core.state.EscrowRuntimeDeps
import com.x2f.demo.core.state.EscrowTransportFactory
import com.x2f.demo.core.state.FeeWallets
import com.x2f.demo.core.state.SellerFundingFacts
import com.x2f.demo.core.state.VerifiedAfterRefund
import com.x2f.demo.core.state.sellerFundingOf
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
import kotlinx.coroutines.async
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
import org.junit.Assert.assertSame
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
    /** The deal's (attested) fiat cap: [maxFiat] unless a test lets the trade grow. */
    @Volatile private var dealMaxFiat = maxFiat
    /** The trade amount the API view shows. */
    @Volatile private var viewAmount = take
    private val now = 1_764_547_200_000L // 2025-12-01T00:00:00.000Z

    /** The devices' clock: fixed unless a test moves it (the ruling poll is paced by it). */
    private val clockMs = java.util.concurrent.atomic.AtomicLong(now)
    /** Reads and absolute sets only; moves go through [advance] so the ticker and the test never lose a jump. */
    private var clock: Long
        get() = clockMs.get()
        set(v) = clockMs.set(v)
    private fun advance(ms: Long) { clockMs.addAndGet(ms) }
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
    /** The view's `cancelProposedBy` (a standing mutual-cancel proposal). */
    @Volatile var cancelProposedBy: String? = null
    @Volatile var releasable = false
    @Volatile var ruling: JsonObject? = null

    /** Settled-without-device proof: the view's `settledStatementExpected`, the served statement, and its reads per role. */
    @Volatile var settledExpected = false
    /** The API refuses the attestation with 409 trade-closed (closed before both registered). */
    @Volatile var attestationClosed = false
    /** The attestation's issuedAt (the trade's own clock starts there too when a test moves it). */
    @Volatile var attestedAt = "2025-12-01T00:00:00.000Z"
    @Volatile var settledStatement: JsonObject? = null
    @Volatile var afterRefundStatement: JsonObject? = null
    private val afterRefundReads = java.util.concurrent.ConcurrentHashMap<ChatRole, java.util.concurrent.atomic.AtomicInteger>()
    private val settledReads = java.util.concurrent.ConcurrentHashMap<ChatRole, java.util.concurrent.atomic.AtomicInteger>()
    private fun settledReadsOf(role: ChatRole): Int = settledReads[role]?.get() ?: 0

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

    /**
     * The seller's lien extra and owed fee (atomic) the moderator attests and the seller's device confirmed at take,
     * with the owed fee's rate (bps) and the lien's recovery address; null: neither (set before the devices are made).
     */
    private class SellerExtras(val lienAtomic: Long, val owedAtomic: Long, val owedRateBps: Int, val lienAddress: String)
    @Volatile private var sellerExtras: SellerExtras? = null

    private fun attestationBody(): JsonObject {
        val b = registered.getValue(ChatRole.BUYER)
        val s = registered.getValue(ChatRole.SELLER)
        return JsonObject(
            mapOf(
                "v" to JsonPrimitive(1),
                "trade" to JsonPrimitive(code),
                "channels" to JsonObject(mapOf("escrow" to JsonPrimitive(ChatProtocolV2.channelFor(code, "escrow")), "signals" to JsonPrimitive(ChatProtocolV2.channelFor(code, "signals")))),
                "participants" to JsonObject(mapOf("buyer" to keys(b.first, b.second), "seller" to keys(s.first, s.second), "mod" to keys(modId.signPublic, modId.boxPublic))),
                "issuedAt" to JsonPrimitive(attestedAt),
                "terms" to JsonObject(
                    mapOf(
                        "deal" to JsonObject(
                            mapOf(
                                "poster" to JsonPrimitive("seller"),
                                "takeAmountAtomic" to JsonPrimitive(take.toString()),
                                "currency" to JsonPrimitive("USD"),
                                "centsPerXmr" to JsonPrimitive(rate.toString()),
                                "maxFiatCents" to JsonPrimitive(dealMaxFiat.toString()),
                                "methodId" to JsonPrimitive("sepa"),
                                "instructionsSha256" to JsonPrimitive(goldenInstructionsSha),
                            ),
                        ),
                        "payWindowMin" to JsonPrimitive(60),
                        "buyerPayout" to JsonPrimitive(buyerPayout),
                        "sellerRefund" to JsonPrimitive(sellerRefund),
                    ) + (
                        sellerExtras?.let { x ->
                            mapOf(
                                "sellerLienRecovery" to JsonObject(mapOf("address" to JsonPrimitive(x.lienAddress), "amountAtomic" to JsonPrimitive(x.lienAtomic.toString()))),
                                "sellerFeeOwedAtomic" to JsonPrimitive(x.owedAtomic.toString()),
                                "sellerFeeOwedRateBps" to JsonPrimitive(x.owedRateBps),
                            )
                        } ?: emptyMap()
                    ),
                ),
            ),
        )
    }

    private fun view(role: ChatRole): String = """{"code":"$code","role":"${role.wire}","poster":"seller","state":"$state",
        "counterparty":{"tradeTag":"sam","displayName":"Sam"},"methodId":"$viewMethod","amountAtomic":"$viewAmount",
        ${instructionsJson?.let { "\"paymentInstructions\":$it," } ?: ""}${securedAt?.let { "\"securedAt\":\"$it\"," } ?: ""}
        "fiatCents":"$maxFiat","lockedRate":{"currency":"USD","centsPerXmr":"$rate"},"maxFiatCents":"$dealMaxFiat",
        "receivedAtomic":"0","releasable":$releasable,"takenAt":"$iso","payWindowMin":60,
        ${paidAt?.let { "\"paidAt\":\"$it\"," } ?: ""}${cancelProposedBy?.let { "\"cancelProposedBy\":\"$it\"," } ?: ""}${settling?.let { "\"settling\":\"$it\"," } ?: ""}${if (settledExpected) "\"settledStatementExpected\":true," else ""}"serverNow":"$iso"}"""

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
                    if (attestationClosed) {
                        respond("""{"error":"trade-closed"}""", HttpStatusCode.Conflict, json)
                    } else if (registered.size < 2) {
                        respond("""{"status":"pending"}""", HttpStatusCode.Accepted, json)
                    } else {
                        val body = attestationBody()
                        val sig = ChatSodium.ed25519Sign(modKey.signSecret, ModAttestation.attestationBytes(body)).hex()
                        respond(JsonObject(mapOf("attestation" to body, "sig" to JsonPrimitive(sig))).toString(), HttpStatusCode.OK, json)
                    }
                path == "/v1/trades/$code/after-refund-statement" -> {
                    afterRefundReads.getOrPut(role) { java.util.concurrent.atomic.AtomicInteger() }.incrementAndGet()
                    afterRefundStatement?.let { respond(it.toString(), HttpStatusCode.OK, json) } ?: respond("", HttpStatusCode.NoContent)
                }
                path == "/v1/trades/$code/settled-statement" -> {
                    settledReads.getOrPut(role) { java.util.concurrent.atomic.AtomicInteger() }.incrementAndGet()
                    settledStatement?.let { respond(it.toString(), HttpStatusCode.OK, json) } ?: respond("", HttpStatusCode.NoContent)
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
        /** Every read throws while set (a locked or failing keystore: LocalEscrowStore answers `unavailable`). */
        @Volatile var throwOnRead = false
        override fun read(key: String): String? {
            if (throwOnRead) throw IllegalStateException("vault read failed")
            return values[key]
        }
        override fun contains(key: String): Boolean {
            if (throwOnRead) throw IllegalStateException("vault read failed")
            return values.containsKey(key)
        }
        /** Writes of run records that hold this text fail while set (a full or locked keystore at the tap's save). */
        @Volatile var failRunWritesWith: String? = null
        /** Runs before each write (on the writing thread): a test may block it there. */
        @Volatile var beforeWrite: ((String, String) -> Unit)? = null
        /** Keys starting with any of these cannot be removed ([erase] answers false and keeps them). */
        @Volatile var keepOnErase: List<String> = emptyList()
        /** Keys starting with any of these make [erase] throw (a vault failing mid-forget). */
        @Volatile var throwOnErase: List<String> = emptyList()
        override fun write(key: String, value: String) {
            beforeWrite?.invoke(key, value)
            val bad = failRunWritesWith
            if (bad != null && key.startsWith("escrow_run_v1_") && bad in value) throw java.io.IOException("write failed")
            values[key] = value
        }
        override fun erase(key: String): Boolean {
            if (throwOnErase.any { key.startsWith(it) }) throw IllegalStateException("vault write failed")
            if (keepOnErase.any { key.startsWith(it) }) return false
            values.remove(key)
            return true
        }
    }

    /** One phone: its vault and pins survive restarts (a new runtime over the same stores is a new process). */
    private inner class Device(
        val role: ChatRole,
        val dispatcher: kotlinx.coroutines.CoroutineDispatcher = Dispatchers.Default,
        proofs: Boolean = false,
        val network: com.x2f.demo.core.escrow.MoneroNetwork = com.x2f.demo.core.escrow.MoneroNetwork.MAINNET,
    ) {
        val vault = Vault()
        val pinVault = PayoutPinStoreTest.FakePinVault()
        val pins = PayoutPinStore(pinVault, Dispatchers.Unconfined) { now }
        val api = api(role)
        val engine = CloseCounting(StagingEscrowWalletEngine(ledger = ledger), proofs)
        val own = if (role == ChatRole.BUYER) buyerPayout else sellerRefund
        val confirmed = ConfirmedTradeRecord(
            code = code, role = role.wire, ownAddress = own,
            deal = ConfirmedDealRecord("seller", take.toString(), "USD", rate.toString(), dealMaxFiat.toString()),
            sellerLienRecoveryAtomic = sellerExtras?.takeIf { role == ChatRole.SELLER }?.lienAtomic?.toString(),
            sellerFeeOwedAtomic = sellerExtras?.takeIf { role == ChatRole.SELLER }?.owedAtomic?.toString(),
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
    /** [proofs]: the wrapped session also passes the staging session's chain proofs on (chainHeight, txHeight, check_tx_key). */
    private class CloseCounting(val inner: StagingEscrowWalletEngine, val proofs: Boolean = false) : EscrowWalletEngine by inner {
        val closes = java.util.concurrent.atomic.AtomicInteger()
        val live = java.util.concurrent.atomic.AtomicInteger()
        val maxLive = java.util.concurrent.atomic.AtomicInteger()
        /** Every wallet session this engine handed out. */
        val opens = java.util.concurrent.atomic.AtomicInteger()
        @Volatile var closeDelayMs = 0L

        /** The daemon is unreachable: every incoming() read (so funds()) fails with daemon-unavailable. */
        @Volatile var daemonDown = false
        /** Every sync() fails as a native engine's does (EscrowEngineException), whatever the staging session would do. */
        @Volatile var syncDown = false
        private fun wrap(staging: MultisigSession): MultisigSession {
            val s = withRealAddress(staging)
            opens.incrementAndGet()
            maxLive.accumulateAndGet(live.incrementAndGet(), ::maxOf)
            val closed = java.util.concurrent.atomic.AtomicBoolean()
            val incomingFn: suspend () -> List<com.x2f.demo.core.escrow.Incoming> = {
                if (daemonDown) throw com.x2f.demo.core.escrow.EscrowEngineException(com.x2f.demo.core.escrow.EscrowEngineException.DAEMON_UNAVAILABLE, "down") else s.incoming()
            }
            val syncFn: suspend () -> com.x2f.demo.core.escrow.EscrowBalance = {
                if (syncDown) throw com.x2f.demo.core.escrow.EscrowEngineException(com.x2f.demo.core.escrow.EscrowEngineException.DAEMON_UNAVAILABLE, "sync failed") else s.sync()
            }
            val closeFn: suspend () -> Unit = {
                if (closeDelayMs > 0) delay(closeDelayMs)
                closes.incrementAndGet()
                if (closed.compareAndSet(false, true)) live.decrementAndGet()
                s.close()
            }
            if (proofs) {
                return object : MultisigSession by s, com.x2f.demo.core.escrow.MultisigChainProofs by (s as com.x2f.demo.core.escrow.MultisigChainProofs) {
                    override suspend fun incoming() = incomingFn()
                    override suspend fun sync() = syncFn()
                    override suspend fun close() = closeFn()
                }
            }
            return object : MultisigSession by s {
                override suspend fun incoming() = incomingFn()
                override suspend fun sync() = syncFn()
                override suspend fun close() = closeFn()
            }
        }
        override suspend fun createMultisigSession(): MultisigSession = wrap(inner.createMultisigSession())
        /** What each resume was allowed (N5: a keys-only open). */
        val keysOnly: MutableList<Boolean> = java.util.Collections.synchronizedList(mutableListOf())
        override suspend fun resumeMultisigSession(saved: SavedMultisigSession, keysOnlyAllowed: Boolean): MultisigSession {
            keysOnly += keysOnlyAllowed
            return wrap(inner.resumeMultisigSession(saved, keysOnlyAllowed))
        }
    }

    /** [withRealAddress] for every session of [inner] (the moderator's engine, which counts nothing). */
    private class RealAddresses(val inner: StagingEscrowWalletEngine) : EscrowWalletEngine by inner {
        override suspend fun createMultisigSession(): MultisigSession = withRealAddress(inner.createMultisigSession())
        override suspend fun resumeMultisigSession(saved: SavedMultisigSession, keysOnlyAllowed: Boolean): MultisigSession = withRealAddress(inner.resumeMultisigSession(saved, keysOnlyAllowed))
    }

    /** The moderator's own party (its service is a fake here): sets up, and builds the ruling's set. */
    private inner class Moderator {
        var stored: String? = null
        var address: String? = null
        val channel = EscrowPartyChannel.forParty(relay.open(ChatProtocolV2.channelFor(code, "escrow"), ChatRole.MOD), 40) { send, close ->
            EscrowParty(
                ChatRole.MOD, ChatProtocolV2.channelFor(code, "escrow"), modId, participants(), RealAddresses(StagingEscrowWalletEngine(ledger = ledger)),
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

    /** The moderator party of the last [setUp]. */
    private var lastMod: Moderator? = null

    private suspend fun setUp(buyer: Device, seller: Device): Triple<TradeEscrowRun, TradeEscrowRun, Moderator> {
        val b = buyer.run()
        val s = seller.run()
        until("both registered") { registered.size == 2 }
        val mod = Moderator().also { it.start() }
        lastMod = mod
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
    fun theSellersRunReportsItsFundingFromTheVerifiedTermsWithTheCommittedAddress() = runBlocking {
        val buyer = Device(ChatRole.BUYER)
        val seller = Device(ChatRole.SELLER)
        val (b, s, _) = setUp(buyer, seller)
        assertNotNull(s.status.value.escrowAddress)
        // escrowPlan over the attested terms this device verified (the ones the moderator signed in attestationBody).
        val verified = AttestedTerms(
            deal = AttestedDeal("seller", BigInteger.valueOf(take), "USD", rate, dealMaxFiat, "sepa", goldenInstructionsSha),
            payWindowMin = 60,
            buyerPayout = buyerPayout,
            sellerRefund = sellerRefund,
        )
        assertEquals(sellerFundingOf(verified), s.status.value.sellerFunding)
        // A seller's ad: the amount at take plus its 1% fee, and no lien extra or owed fee.
        val fee = BigInteger.valueOf(take / 100)
        assertEquals(SellerFundingFacts("seller", BigInteger.valueOf(take) + fee, fee, BigInteger.ZERO, BigInteger.ZERO), s.status.value.sellerFunding)
        // The buyer's run never carries one.
        assertNotNull(b.status.value.escrowAddress)
        assertNull(b.status.value.sellerFunding)
    }

    @Test
    fun theSellersFundingCarriesTheAttestedLienExtraAndOwedFee() = runBlocking {
        // A seller who owes a fee and bears a lien extra: both confirmed on this device at take, both attested.
        val lien = 50_000_000_000L
        val owed = 7_000_000_000L
        sellerExtras = SellerExtras(lien, owed, owedRateBps = 100, lienAddress = "4" + "L".repeat(94))
        val buyer = Device(ChatRole.BUYER)
        val seller = Device(ChatRole.SELLER)
        val (b, s, _) = setUp(buyer, seller)
        assertNotNull(s.status.value.escrowAddress)
        val verified = AttestedTerms(
            deal = AttestedDeal("seller", BigInteger.valueOf(take), "USD", rate, dealMaxFiat, "sepa", goldenInstructionsSha),
            payWindowMin = 60,
            buyerPayout = buyerPayout,
            sellerRefund = sellerRefund,
            sellerLienRecovery = AttestedRecovery("4" + "L".repeat(94), BigInteger.valueOf(lien)),
            sellerFeeOwedAtomic = BigInteger.valueOf(owed),
            sellerFeeOwedRateBps = 100,
        )
        assertEquals(sellerFundingOf(verified), s.status.value.sellerFunding)
        // The amount at take, its 1% fee, the lien extra and the owed fee: each one passed into the plan.
        val fee = BigInteger.valueOf(take / 100)
        val expected = SellerFundingFacts("seller", BigInteger.valueOf(take) + fee + BigInteger.valueOf(lien + owed), fee, BigInteger.valueOf(lien), BigInteger.valueOf(owed))
        assertEquals(expected, s.status.value.sellerFunding)
        // The same figure as the web's escrowPlan(take, poster, sellerLien, sellerOwed).
        assertEquals(escrowPlan(take, "seller", lien, owed).first, s.status.value.sellerFunding!!.fundsAtomic.toLong())
        assertNull(b.status.value.sellerFunding)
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
        until("seller fixed the buyer's signed amount") { seller.record()?.acceptedAtomic == take.toString() }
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
        until("seller fixed the buyer's signed amount") { seller.record()?.acceptedAtomic == take.toString() }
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
        advance(1_000) // the next ruling poll is due
        until("seller saw the ruling") { s.status.value.rulingWinner == "seller" }
        until("buyer saw the ruling") { b.status.value.rulingWinner == "seller" }
        // The statement pays the seller's own refund address: its ending; the buyer's payout: nothing.
        until("seller's own ending") { s.status.value.rulingPaysOwnEnd == sellerRefund.takeLast(4) }
        assertNull(b.status.value.rulingPaysOwnEnd)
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
        until("buyer's own ending") { b.status.value.rulingPaysOwnEnd == buyerPayout.takeLast(4) }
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
    fun onlyARecordRestoredWithItsKeysAloneLetsThePartyOpenFromThem() = runBlocking {
        val buyer = Device(ChatRole.BUYER)
        val seller = Device(ChatRole.SELLER)
        setUp(buyer, seller)
        // A plain restart: never a keys-only open.
        buyer.restart()
        until("resumed") { buyer.engine.keysOnly.isNotEmpty() }
        assertEquals(listOf(false), buyer.engine.keysOnly.toList())
        // The record restored with the keys only (restoredForRun), its party still without a cache: allowed.
        buyer.runtime.closeAll()
        val partyKey = com.x2f.demo.core.escrow.PartyStateStore.KEY_PREFIX + ChatProtocolV2.channelFor(code, "escrow")
        buyer.vault.write(partyKey, com.x2f.demo.core.escrow.withoutWalletCache(buyer.vault.read(partyKey)!!, code))
        EscrowRunStore(buyer.vault).save(buyer.record()!!.copy(restoredKeysOnly = true))
        buyer.runtime = buyer.newRuntime()
        buyer.runtime.open(code)
        until("resumed keys only") { buyer.engine.keysOnly.size == 2 }
        assertEquals(listOf(false, true), buyer.engine.keysOnly.toList())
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
        until("seller fixed the amount") { seller.record()?.acceptedAtomic == take.toString() }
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
        advance(1_000)
        delay(600)
        assertEquals(emptyList<String>(), synchronized(seen) { seen.toList() })
        // A statement with another winner (even signed by the moderator) is never taken: the first winner is kept.
        ruling = signedRuling(escrow, "buyer", disputePayouts(SettlementKind.DISPUTE_BUYER), modKey)
        advance(1_000)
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
        until("seller fixed the buyer's signed amount") { seller.record()?.acceptedAtomic == take.toString() }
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
        until("seller fixed the buyer's signed amount") { seller.record()?.acceptedAtomic == take.toString() }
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
        // Never null ("no run here" would let the room purge): a shut runtime says nothing about the trade.
        val thrown = try {
            buyer.runtime.open(code)
            null
        } catch (e: com.x2f.demo.core.state.EscrowRuntimeShutException) {
            e
        }
        assertNotNull(thrown)
    }

    @Test
    fun anOpenOverAVaultThatCannotBeReadIsNoAnswerAndARetryRecovers() = runBlocking {
        // PR #67 review B1: a vault that cannot be read right now is never "no run here" (which purges without a
        // verdict); the room's retry opens the run once the vault reads again.
        val buyer = Device(ChatRole.BUYER)
        LocalEscrowStore(buyer.vault).putConfirmed(buyer.confirmed)
        buyer.vault.throwOnRead = true
        val thrown = try {
            buyer.runtime.open(code)
            null
        } catch (e: com.x2f.demo.core.escrow.LocalEscrowException) {
            e
        }
        assertEquals(com.x2f.demo.core.escrow.LocalEscrowException.UNAVAILABLE, thrown?.code)
        val failures = java.util.concurrent.atomic.AtomicInteger()
        val opening = async {
            com.x2f.demo.core.state.openEscrowRunRetrying(buyer.runtime, code, { false }, firstMs = 10, maxMs = 20, onFailure = { failures.incrementAndGet() })
        }
        until("asked again") { failures.get() >= 3 }
        assertFalse("no answer while the vault cannot be read", opening.isCompleted)
        buyer.vault.throwOnRead = false
        val got = withTimeout(10_000) { opening.await() }
        assertTrue(got.toString(), got is com.x2f.demo.core.state.EscrowRunOpen.Opened)
        buyer.runtime.closeAll()
    }

    @Test
    fun anOpenOfATradeThisDeviceNeverConfirmedIsNoRun() = runBlocking {
        val buyer = Device(ChatRole.BUYER)
        assertNull(buyer.runtime.open(code))
        assertEquals(com.x2f.demo.core.state.EscrowRunOpen.NoRun, com.x2f.demo.core.state.openEscrowRunRetrying(buyer.runtime, code, { false }, firstMs = 10))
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
        assertNull(seller.record()!!.acceptedAtomic)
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

    // ── settled without this device (web settledProof.test.ts, the runtime part) ──

    private val graceMs = 5 * 60 * 1000L

    /** The devices' clock moves on its own (the statement is asked again once per rulingPollMs of it). */
    private fun ticking() = scope.launch {
        while (true) {
            delay(20)
            advance(50)
        }
    }

    private class Closed(val run: TradeEscrowRun, val escrow: String, val sweep: StagingLedger.Tx?)

    /**
     * A secured, funded trade; then the buyer and the moderator sweep it (a tx from neither of the seller's wallets: the
     * seller's wallet never sees the spend as its own) to [to], and the API shows it refunded by a buyer cancel.
     */
    private suspend fun closedByOthers(
        to: String = sellerRefund,
        sweep: Boolean = true,
        me: ChatRole = ChatRole.SELLER,
        scanned: Boolean = true,
        payouts: List<Payout>? = null,
        /** Runs on this side's device before anything starts (a test's vault hook). */
        prepare: (Device) -> Unit = {},
    ): Pair<Device, Closed> {
        val buyer = Device(ChatRole.BUYER, proofs = me == ChatRole.BUYER)
        val seller = Device(ChatRole.SELLER, proofs = me == ChatRole.SELLER)
        prepare(if (me == ChatRole.SELLER) seller else buyer)
        val (b, s, _) = setUp(buyer, seller)
        val (mine, run, other) = if (me == ChatRole.SELLER) Triple(seller, s, buyer) else Triple(buyer, b, seller)
        fund()
        until("${me.wire} read the deposit") { run.status.value.receivedAtomic == BigInteger.valueOf(funds) }
        other.runtime.closeAll()
        if (payouts != null) sweepPaying(payouts) else if (sweep) ledger.foreignSpend(to) // else the coins stay in the escrow
        val sweepTx = ledger.txs.lastOrNull()
        if (scanned) ledger.mine(1) // this device's wallet scanned past the sweep's block
        state = "refunded"
        settling = if (me == ChatRole.SELLER) "buyer-cancel" else "auto-refund"
        return mine to Closed(run, run.status.value.escrowAddress!!, sweepTx)
    }

    /** A sweep by the other two of every unspent deposit, paying exactly [set] (the fee split over the fee-bearing payouts, as wallet2 does). */
    private fun sweepPaying(set: List<Payout>) = synchronized(ledger) {
        val fee = com.x2f.demo.core.escrow.StagingMultisigSession.STAGING_FEE
        val bearers = set.count { it.bearsNetworkFee }.toBigInteger()
        val share = fee / bearers
        var rest = fee - share * bearers
        val outs = set.map {
            if (!it.bearsNetworkFee) return@map it.address to it.amountAtomic
            val mine = share + rest
            rest = BigInteger.ZERO
            it.address to it.amountAtomic - mine
        }
        val n = ledger.txs.size.toString()
        ledger.txs += StagingLedger.Tx(
            com.x2f.demo.core.escrow.StagingMultisigSession.hh("x2f:test:sweep:v1", n), com.x2f.demo.core.escrow.TxStatus.BLOCK, ledger.height,
            ledger.unspent().map { it.txHash },
            outs, fee,
            com.x2f.demo.core.escrow.StagingMultisigSession.hh("x2f:test:sweep-key:v1", n), emptyList(),
        )
    }

    private fun settledFor(c: Closed, kind: String = "buyer-cancel", key: ChatIdentity = modKey): JsonObject {
        val statement = JsonObject(
            mapOf(
                "v" to JsonPrimitive(1),
                "trade" to JsonPrimitive(code),
                "escrowAddress" to JsonPrimitive(c.escrow),
                "kind" to JsonPrimitive(kind),
                "txHash" to JsonPrimitive(c.sweep!!.txHash),
                "txKey" to JsonPrimitive(c.sweep.txKey),
            ),
        )
        val sig = ChatSodium.ed25519Sign(key.signSecret, ("x2f/settled-statement/v1\u0000" + canonicalJson(statement)).toByteArray(Charsets.UTF_8)).hex()
        return JsonObject(mapOf("statement" to statement, "sig" to JsonPrimitive(sig)))
    }

    @Test
    fun aCloseByTheOtherTwoIsSettledWithoutThisDeviceOnceTheStatementVerifiesAndItsTxPaysTheWholeEscrow() = runBlocking {
        settledExpected = true
        val (seller, c) = closedByOthers()
        settledStatement = settledFor(c)
        ticking()
        until("settled without the device") { c.run.status.value.phase == EscrowRunPhase.SETTLED_WITHOUT_DEVICE }
        assertNull(c.run.status.value.error)
        assertTrue(seller.record()!!.settledWithoutDevice)
        assertTrue(settledReadsOf(ChatRole.SELLER) > 0)
        // Kept: a restart shows it again from the record.
        val again = seller.restart()
        until("settled after restart") { again.status.value.phase == EscrowRunPhase.SETTLED_WITHOUT_DEVICE }
    }

    @Test
    fun noStatementWithinTheGraceIsEscrowFailedThenAProofWithinTheRecheckWindowClearsIt() = runBlocking {
        settledExpected = true
        val (seller, c) = closedByOthers()
        ticking()
        until("the statement was asked for") { settledReadsOf(ChatRole.SELLER) > 1 }
        assertEquals(EscrowRunPhase.READY, c.run.status.value.phase) // the grace runs; never settled on the API's word
        advance(graceMs)
        until("escrow-failed") { c.run.status.value.error == "escrow-failed" }
        assertFalse(c.run.status.value.retryable)
        until("kept") { seller.record()!!.failed == "escrow-failed" }
        assertNotNull(seller.record()!!.settledRecheckFrom)
        // A restart keeps the alarm shown, and keeps rechecking (not stopped for good yet).
        val beforeRestart = settledReadsOf(ChatRole.SELLER)
        val again = seller.restart()
        until("alarm after restart") { again.status.value.error == "escrow-failed" }
        until("asked once after restart") { settledReadsOf(ChatRole.SELLER) > beforeRestart }
        val reads = settledReadsOf(ChatRole.SELLER)
        settledStatement = settledFor(c)
        delay(500)
        assertEquals("not again before the hour", reads, settledReadsOf(ChatRole.SELLER))
        assertEquals(EscrowRunPhase.ERROR, again.status.value.phase)
        advance(60 * 60 * 1000L)
        until("recovered") { again.status.value.phase == EscrowRunPhase.SETTLED_WITHOUT_DEVICE }
        assertNull(again.status.value.error)
        val r = seller.record()!!
        assertTrue(r.settledWithoutDevice)
        assertNull(r.failed)
        assertNull(r.settledRecheckFrom)
        assertNotNull(r.settledRecoveredAt)
    }

    @Test
    fun aStatementOfAKindThisDeviceDoesNotAllowIsEscrowFailedAfterTheGrace() = runBlocking {
        settledExpected = true
        val (_, c) = closedByOthers()
        settledStatement = settledFor(c, kind = "auto-refund")
        ticking()
        until("asked") { settledReadsOf(ChatRole.SELLER) > 1 }
        assertFalse(c.run.status.value.phase == EscrowRunPhase.SETTLED_WITHOUT_DEVICE)
        advance(graceMs)
        until("escrow-failed") { c.run.status.value.error == "escrow-failed" }
    }

    @Test
    fun aStatementSignedByAnotherKeyIsEscrowFailedAfterTheGrace() = runBlocking {
        settledExpected = true
        val (_, c) = closedByOthers()
        settledStatement = settledFor(c, key = modId)
        ticking()
        until("asked") { settledReadsOf(ChatRole.SELLER) > 1 }
        assertFalse(c.run.status.value.phase == EscrowRunPhase.SETTLED_WITHOUT_DEVICE)
        advance(graceMs)
        until("escrow-failed") { c.run.status.value.error == "escrow-failed" }
    }

    @Test
    fun aSignedStatementWhoseTxPaidSomeoneElseIsEscrowFailedAfterTheGrace() = runBlocking {
        settledExpected = true
        val (_, c) = closedByOthers(to = buyerPayout)
        settledStatement = settledFor(c)
        ticking()
        until("asked") { settledReadsOf(ChatRole.SELLER) > 1 }
        assertFalse(c.run.status.value.phase == EscrowRunPhase.SETTLED_WITHOUT_DEVICE)
        advance(graceMs)
        until("escrow-failed") { c.run.status.value.error == "escrow-failed" }
    }

    @Test
    fun aLegacyTradeKeepsTheApiKindWithItsOwnWalletReadingTheEscrowEmptyAndNeverAsksForAStatement() = runBlocking {
        val (seller, c) = closedByOthers() // attested before the cutoff, and the API names no statement
        until("settled without the device") { c.run.status.value.phase == EscrowRunPhase.SETTLED_WITHOUT_DEVICE }
        assertTrue(seller.record()!!.settledWithoutDevice)
        assertEquals(0, settledReadsOf(ChatRole.SELLER))
    }

    @Test
    fun aLegacyCloseWhoseEscrowThisWalletStillReadsFundedIsNotSettledWithoutTheDevice() = runBlocking {
        val (_, c) = closedByOthers(sweep = false)
        ticking()
        until("read after the close") { c.run.status.value.receivedAtomic == BigInteger.valueOf(funds) }
        delay(400)
        assertFalse(c.run.status.value.phase == EscrowRunPhase.SETTLED_WITHOUT_DEVICE)
        assertEquals(0, settledReadsOf(ChatRole.SELLER))
    }

    @Test
    fun duringTheRecheckAViewShowingTheTradeOpenIsNotActedOnAndAfterTheWindowTheAlarmIsFinal() = runBlocking {
        settledExpected = true
        val (seller, c) = closedByOthers()
        ticking()
        until("asked") { settledReadsOf(ChatRole.SELLER) > 0 }
        advance(graceMs)
        until("escrow-failed") { c.run.status.value.error == "escrow-failed" }
        until("kept") { seller.record()!!.settledRecheckFrom != null }
        val before = seller.record()!!
        // The API shows it secured and paid again: nothing is taken in, nothing is asked.
        state = "paid"
        paidAt = iso
        settling = null
        val reads = settledReadsOf(ChatRole.SELLER)
        advance(60 * 60 * 1000L)
        delay(400)
        assertEquals(reads, settledReadsOf(ChatRole.SELLER))
        assertEquals(before, seller.record())
        assertEquals(EscrowRunPhase.ERROR, c.run.status.value.phase)
        // After the window the alarm is final: a restart stops, and the statement is never asked for again.
        state = "refunded"
        settling = "buyer-cancel"
        paidAt = null
        settledStatement = settledFor(c)
        advance(7L * 24 * 60 * 60 * 1000)
        val opened = seller.engine.opens.get()
        val again = seller.restart()
        until("stopped") { again.status.value.error == "escrow-failed" }
        val after = settledReadsOf(ChatRole.SELLER)
        delay(400)
        assertEquals(after, settledReadsOf(ChatRole.SELLER))
        // Stopped at startup: the restart never opens the escrow wallet again.
        assertEquals(opened, seller.engine.opens.get())
        assertEquals("escrow-failed", seller.record()!!.failed)
        assertFalse(again.status.value.phase == EscrowRunPhase.SETTLED_WITHOUT_DEVICE)
    }

    // ── after the close: the keep, the emptied-elsewhere alarm, the legacy rulingLost (web runtime.ts afterClose) ──

    private val keepMs = 30L * 24 * 60 * 60 * 1000 // web KEEP_AFTER_CLOSE_MS

    /** Every store of the trade on [d]: the run record, party and signals states, the escrow record and the confirmed trade. */
    private fun storesOf(d: Device): List<String> = d.vault.values.keys.filter { it.startsWith("escrow_") }.sorted()

    @Test
    fun aSettledCloseIsKeptThirtyDaysFromWhenItWasFirstSeenClosedThenEveryStoreIsForgotten() = runBlocking {
        val (seller, c) = closedByOthers() // legacy: settled without the device
        until("settled without the device") { c.run.status.value.phase == EscrowRunPhase.SETTLED_WITHOUT_DEVICE }
        until("closed seen") { seller.record()?.closedSeenAt != null }
        val seenAt = seller.record()!!.closedSeenAt!!
        assertTrue(storesOf(seller).any { it.startsWith("escrow_party_v1_") })
        assertTrue(storesOf(seller).any { it.startsWith("escrow_signals_v1_") })
        assertNotNull(LocalEscrowStore(seller.vault).readConfirmed(code))
        // A restart days later keeps the first sighting: the 30 days never start again.
        advance(3L * 24 * 60 * 60 * 1000)
        val again = seller.restart()
        ticking()
        until("settled after restart") { again.status.value.phase == EscrowRunPhase.SETTLED_WITHOUT_DEVICE }
        delay(300)
        assertEquals(seenAt, seller.record()!!.closedSeenAt)
        // Just before the 30 days: kept.
        clock = seenAt + keepMs - 60_000
        delay(400)
        assertNotNull(seller.record())
        assertNotNull(LocalEscrowStore(seller.vault).readConfirmed(code))
        // Then everything goes, and the run stopped (its wallet closed).
        clock = seenAt + keepMs
        until("forgotten") { seller.record() == null }
        until("every store gone (${storesOf(seller)})") { storesOf(seller).isEmpty() }
        assertNull(LocalEscrowStore(seller.vault).readConfirmed(code))
        assertNull(LocalEscrowStore(seller.vault).read(code))
        until("wallet closed") { seller.engine.live.get() == 0 }
    }

    @Test
    fun anEscrowEmptiedWithoutThisDevicesSettleOrAProvenCloseIsEscrowFailedAndNeverForgotten() = runBlocking {
        // The seller never settled, no ruling it verified names a winner, and the API shows the trade released.
        val (seller, c) = closedByOthers(to = buyerPayout)
        state = "released"
        settling = null
        ticking()
        until("escrow-failed") { c.run.status.value.error == "escrow-failed" }
        assertFalse(c.run.status.value.retryable)
        until("kept") { seller.record()!!.failed == "escrow-failed" }
        assertFalse(seller.record()!!.settledWithoutDevice)
        // An alarm is never forgotten, however long it stays.
        advance(keepMs + 60_000)
        delay(400)
        assertNotNull(seller.record())
        val again = seller.restart()
        until("stopped after restart") { again.status.value.error == "escrow-failed" }
        delay(300)
        assertNotNull(seller.record())
    }

    @Test
    fun anOwnSettleStillOpenWhenTheEscrowWasEmptiedElsewhereIsEscrowFailedOnlyAfterTheGrace() = runBlocking {
        val buyer = Device(ChatRole.BUYER)
        val seller = Device(ChatRole.SELLER, proofs = true)
        val (b, s, _) = setUp(buyer, seller)
        fund()
        b.act(EscrowRunAction.ConfirmPayout(buyerPayout))
        b.act(EscrowRunAction.Paid(maxFiat))
        state = "paid"
        paidAt = iso
        until("seller fixed the buyer's signed amount") { seller.record()?.acceptedAtomic == take.toString() }
        buyer.runtime.closeAll() // the buyer never co-signs: the seller's release stays open
        s.act(EscrowRunAction.Release)
        until("release intent saved") { seller.record()!!.intent?.outcome != null }
        ledger.foreignSpend(sellerRefund) // a tx that is not the seller's release empties the escrow
        ledger.mine(1)
        state = "refunded"
        settling = "buyer-cancel"
        paidAt = null
        ticking()
        until("closed seen") { seller.record()!!.closedSeenAt != null }
        delay(400)
        assertNull("within the grace", s.status.value.error)
        assertFalse(seller.record()!!.intent!!.done)
        advance(graceMs)
        until("escrow-failed") { s.status.value.error == "escrow-failed" }
        until("kept") { seller.record()!!.failed == "escrow-failed" }
        assertFalse(seller.record()!!.settledWithoutDevice)
    }

    @Test
    fun theLegacyRulingLostNamesTheOtherSideAsTheWinnerSoItsCloseIsSettledWithoutTheDevice() = runBlocking {
        val buyer = Device(ChatRole.BUYER)
        val seller = Device(ChatRole.SELLER, proofs = true)
        val (_, s, _) = setUp(buyer, seller)
        fund()
        until("seller read the deposit") { s.status.value.receivedAtomic == BigInteger.valueOf(funds) }
        seller.runtime.closeAll()
        buyer.runtime.closeAll()
        // A record from before the winner was kept: only `rulingLost` says this seller lost the ruling.
        EscrowRunStore(seller.vault).save(seller.record()!!.copy(rulingLost = true, rulingWinner = null))
        ledger.foreignSpend(buyerPayout)
        ledger.mine(1)
        state = "released"
        settling = null
        val again = seller.restart()
        until("settled without the device") { again.status.value.phase == EscrowRunPhase.SETTLED_WITHOUT_DEVICE }
        assertNull(again.status.value.error)
        assertTrue(seller.record()!!.settledWithoutDevice)
        assertNull(seller.record()!!.failed)
    }

    @Test
    fun aTradeClosedBeforeItsAttestationIsIdleKeptThirtyDaysThenForgotten() = runBlocking {
        attestationClosed = true
        val seller = Device(ChatRole.SELLER)
        val s = seller.run()
        until("closed seen") { seller.record()?.closedSeenAt != null }
        until("idle") { s.status.value.phase == EscrowRunPhase.IDLE }
        assertNull(s.status.value.error)
        val seenAt = seller.record()!!.closedSeenAt!!
        clock = seenAt + keepMs - 60_000
        val again = seller.restart()
        until("idle again") { again.status.value.phase == EscrowRunPhase.IDLE && synchronized(posts) { posts.count { it == "seller GET /v1/trades/$code/attestation" } } >= 2 }
        delay(200)
        assertEquals(seenAt, seller.record()!!.closedSeenAt)
        assertNotNull(LocalEscrowStore(seller.vault).readConfirmed(code))
        clock = seenAt + keepMs
        seller.restart()
        until("forgotten") { seller.record() == null }
        until("every store gone (${storesOf(seller)})") { storesOf(seller).isEmpty() }
        assertNull(LocalEscrowStore(seller.vault).readConfirmed(code))
    }

    // ── review of #42: the attested cutoff, the final alarm, and the web runtime's remaining cases ──

    /** The trade attested a day after SETTLED_STATEMENT_REQUIRED_FROM, with this device's clock there too. */
    private fun attestedAfterCutoff() {
        val at = java.time.Instant.parse(com.x2f.demo.core.security.SETTLED_STATEMENT_REQUIRED_FROM).plusMillis(24 * 60 * 60 * 1000L)
        attestedAt = java.time.format.DateTimeFormatter.ofPattern("yyyy-MM-dd'T'HH:mm:ss.SSS'Z'").withZone(java.time.ZoneOffset.UTC).format(at)
        clock = at.toEpochMilli()
    }

    @Test
    fun theApiCannotMakeANewTradeLegacyItStillWaitsForTheStatementAndFailsWithoutIt() = runBlocking {
        attestedAfterCutoff()
        settledExpected = false // the API says no statement is due
        val (seller, c) = closedByOthers() // and this wallet reads the escrow empty, in a block
        ticking()
        until("the statement was asked for") { settledReadsOf(ChatRole.SELLER) > 1 }
        assertFalse(c.run.status.value.phase == EscrowRunPhase.SETTLED_WITHOUT_DEVICE)
        assertFalse(seller.record()!!.settledWithoutDevice)
        advance(graceMs)
        until("escrow-failed") { c.run.status.value.error == "escrow-failed" }
        assertFalse(seller.record()!!.settledWithoutDevice)
    }

    @Test
    fun afterTheSevenDayWindowARunningAlarmIsFinalAndTheStatementIsNeverReadAgain() = runBlocking {
        settledExpected = true
        val (seller, c) = closedByOthers()
        ticking()
        until("asked") { settledReadsOf(ChatRole.SELLER) > 0 }
        advance(graceMs)
        until("escrow-failed") { c.run.status.value.error == "escrow-failed" }
        until("kept") { seller.record()!!.settledRecheckFrom != null }
        delay(300)
        // The same run (no restart): a statement that would verify, served only once the window is over.
        val reads = settledReadsOf(ChatRole.SELLER)
        settledStatement = settledFor(c)
        advance(7L * 24 * 60 * 60 * 1000 + 60_000)
        delay(800)
        assertEquals("never read again", reads, settledReadsOf(ChatRole.SELLER))
        assertEquals(EscrowRunPhase.ERROR, c.run.status.value.phase)
        assertEquals("escrow-failed", c.run.status.value.error)
        assertFalse(seller.record()!!.settledWithoutDevice)
    }

    @Test
    fun aStatementThatArrivesLateButWithinTheGraceStillSettlesIt() = runBlocking {
        settledExpected = true
        val (_, c) = closedByOthers()
        ticking()
        until("asked") { settledReadsOf(ChatRole.SELLER) > 1 }
        advance(graceMs - 5_000)
        settledStatement = settledFor(c)
        until("settled without the device") { c.run.status.value.phase == EscrowRunPhase.SETTLED_WITHOUT_DEVICE || c.run.status.value.error != null }
        assertEquals(EscrowRunPhase.SETTLED_WITHOUT_DEVICE, c.run.status.value.phase)
    }

    @Test
    fun aWalletStillBehindTheSweepsBlockProvesNothingUntilItScannedPastIt() = runBlocking {
        settledExpected = true
        val (seller, c) = closedByOthers(scanned = false)
        settledStatement = settledFor(c)
        ticking()
        until("asked") { settledReadsOf(ChatRole.SELLER) > 1 }
        delay(300)
        assertFalse(c.run.status.value.phase == EscrowRunPhase.SETTLED_WITHOUT_DEVICE)
        assertFalse(seller.record()!!.settledWithoutDevice)
        ledger.mine(1)
        until("settled once scanned") { c.run.status.value.phase == EscrowRunPhase.SETTLED_WITHOUT_DEVICE }
    }

    @Test
    fun theBuyerThatNeverTappedPaidInAnAutoRefundIsSettledOnceTheWholeEscrowWentToTheSellersRefund() = runBlocking {
        settledExpected = true
        val (buyer, c) = closedByOthers(me = ChatRole.BUYER)
        settledStatement = settledFor(c, kind = "auto-refund")
        ticking()
        until("settled without the device") { c.run.status.value.phase == EscrowRunPhase.SETTLED_WITHOUT_DEVICE }
        assertNull(c.run.status.value.error)
        assertTrue(buyer.record()!!.settledWithoutDevice)
    }

    @Test
    fun theSameBuyerWithTheEscrowNotPaidToTheSellerIsEscrowFailedAfterTheGrace() = runBlocking {
        settledExpected = true
        val (_, c) = closedByOthers(me = ChatRole.BUYER, to = buyerPayout)
        settledStatement = settledFor(c, kind = "auto-refund")
        ticking()
        until("asked") { settledReadsOf(ChatRole.BUYER) > 1 }
        assertFalse(c.run.status.value.phase == EscrowRunPhase.SETTLED_WITHOUT_DEVICE)
        advance(graceMs)
        until("escrow-failed") { c.run.status.value.error == "escrow-failed" }
    }

    /** The buyer won a ruling and fixed no amount; the escrow is swept by [set]; the API shows it released. */
    private suspend fun buyerRulingSwept(set: List<Payout>): Pair<Device, TradeEscrowRun> {
        settledExpected = true
        val (buyer, c) = closedByOthers(me = ChatRole.BUYER, payouts = set)
        buyer.runtime.closeAll()
        EscrowRunStore(buyer.vault).save(buyer.record()!!.copy(rulingWinner = "buyer", acceptedAtomic = null, paidSeen = false))
        state = "released"
        settling = null
        settledStatement = settledFor(c, kind = "dispute-buyer")
        return buyer to buyer.restart()
    }

    @Test
    fun aBuyerRulingWithNoFixedAmountIsSettledWhenTheSweepPaysTheBoundedSetOverTheWholeEscrow() = runBlocking {
        val (buyer, run) = buyerRulingSwept(disputePayouts(SettlementKind.DISPUTE_BUYER))
        ticking()
        until("settled without the device") { run.status.value.phase == EscrowRunPhase.SETTLED_WITHOUT_DEVICE }
        assertNull(run.status.value.error)
        assertTrue(buyer.record()!!.settledWithoutDevice)
    }

    @Test
    fun aBuyerRulingSweepThatPaidTheBuyerLessThanItsShareAtTheTakeAmountIsEscrowFailedAfterTheGrace() = runBlocking {
        val honest = disputePayouts(SettlementKind.DISPUTE_BUYER)
        val moved = BigInteger.valueOf(1_000_000L)
        // Moved from the buyer to the seller's refund address.
        val short = honest.map { if (it.address == buyerPayout) it.copy(amountAtomic = it.amountAtomic - moved) else it } + Payout(sellerRefund, moved)
        val (_, run) = buyerRulingSwept(short)
        ticking()
        until("asked") { settledReadsOf(ChatRole.BUYER) > 1 }
        assertFalse(run.status.value.phase == EscrowRunPhase.SETTLED_WITHOUT_DEVICE)
        advance(graceMs)
        until("escrow-failed") { run.status.value.error == "escrow-failed" }
    }

    // ── gap 2: the buyer's growth rebind before paid (web mayRebindUp, attestation-flow.test.ts) ──

    private val grown = 2 * take

    /** A secured trade that may grow to [grown]; the buyer's standing co-sign of a release at [take] is with its party. */
    private suspend fun standingCosign(max: Long = grown): Triple<Device, Device, TradeEscrowRun> {
        dealMaxFiat = fiatCentsOf(BigInteger.valueOf(max), rate)
        val buyer = Device(ChatRole.BUYER)
        val seller = Device(ChatRole.SELLER)
        val (b, _, _) = setUp(buyer, seller)
        fund()
        b.act(EscrowRunAction.ConfirmPayout(buyerPayout))
        until("the release at the take amount is bound and handed over") {
            val r = buyer.record()
            r?.releaseBoundAtomic == take.toString() && r.intent?.kind == "release" && r.intent.outcome != null
        }
        return Triple(buyer, seller, b)
    }

    /** More coins come in and (with [show]) the API shows the grown amount. */
    private fun grow(to: Long = grown, show: Boolean = true) {
        ledger.fund(BigInteger.valueOf(escrowPlan(to, "seller").first - funds))
        ledger.mine(12)
        if (show) viewAmount = to
    }

    @Test
    fun growthBeforePaidMovesTheBuyersBoundUpAndThePriorIsDroppedOnceThePartyTookTheNewRelease() = runBlocking {
        val (buyer, _, b) = standingCosign()
        grow()
        until("rebound") { buyer.record()!!.releaseBoundAtomic == grown.toString() }
        val r = buyer.record()!!
        assertTrue(r.releaseRebound)
        assertFalse(r.releaseRebindRefused)
        until("the party took the rebound release (prior dropped)") { buyer.record()!!.releasePrior == null }
        until("the grown amount shows") { b.status.value.amountAtomic == BigInteger.valueOf(grown) }
        assertNull(b.status.value.refusal)
        // "I've paid" at the grown amount is taken; at the old one it is refused.
        val old = runCatching { b.act(EscrowRunAction.Paid(maxFiat)) }.exceptionOrNull()
        assertTrue("old total refused: $old", old is EscrowRunRefused)
        b.act(EscrowRunAction.Paid(fiatCentsOf(BigInteger.valueOf(grown), rate)))
        assertEquals(grown.toString(), buyer.record()!!.acceptedAtomic)
    }

    @Test
    fun theRebindIsUpwardOnlyALowerAmountIsRefusedAndTheBoundKept() = runBlocking {
        val (buyer, _, b) = standingCosign()
        grow()
        until("rebound") { buyer.record()!!.releaseBoundAtomic == grown.toString() }
        until("prior dropped") { buyer.record()!!.releasePrior == null }
        viewAmount = take + take / 2 // the API lowers it: within range, but below the bound
        until("refused") { b.status.value.refusal == "amount-changed" }
        delay(300)
        assertEquals(grown.toString(), buyer.record()!!.releaseBoundAtomic)
        assertNull(buyer.record()!!.releasePrior)
    }

    @Test
    fun noRebindOnceTheBuyerKnowsOfPaid() = runBlocking {
        val (buyer, _, b) = standingCosign()
        // The coins came while secured (this device's size grew) but the API still shows the take amount.
        grow(show = false)
        until("size grew") { buyer.record()!!.sizeAtomic == grown.toString() }
        // Then the API shows paid (not this device's tap), and only then the grown amount.
        paidAt = iso
        until("paid seen") { buyer.record()!!.paidSeen }
        viewAmount = grown
        until("refused") { b.status.value.refusal != null }
        delay(400)
        val r = buyer.record()!!
        assertEquals(take.toString(), r.releaseBoundAtomic)
        assertNull(r.releasePrior)
        assertFalse(r.releaseRebound)
    }

    @Test
    fun noRebindOutsideSecured() = runBlocking {
        val (buyer, _, b) = standingCosign()
        grow(show = false)
        until("size grew") { buyer.record()!!.sizeAtomic == grown.toString() }
        // The API leaves `secured` (a release under way, nothing paid), and only then shows the grown amount.
        state = "settling"
        settling = "release"
        delay(300)
        viewAmount = grown
        delay(800)
        val r = buyer.record()!!
        assertEquals(take.toString(), r.releaseBoundAtomic)
        assertNull(r.releasePrior)
        assertFalse(r.releaseRebound)
        assertEquals("amount-changed", b.status.value.refusal)
    }

    @Test
    fun aRebindThePartyRefusedShowsNoSumTakesNoTapAndSaysTheAmountChanged() = runBlocking {
        val (buyer, _, _) = standingCosign()
        buyer.runtime.closeAll()
        // As saved after the party refused the rebound release ("already signed" for the earlier one).
        val r = buyer.record()!!
        EscrowRunStore(buyer.vault).save(
            r.copy(
                releasePrior = ReleasePriorRecord(take.toString(), r.intent!!.outcome!!),
                releaseBoundAtomic = grown.toString(),
                releaseRebound = true,
                releaseRebindRefused = true,
            ),
        )
        val b = buyer.restart()
        until("refused") { b.status.value.refusal == "amount-changed" }
        assertNull(b.status.value.amountAtomic)
        val tap = runCatching { b.act(EscrowRunAction.Paid(maxFiat)) }.exceptionOrNull()
        assertEquals("amount-changed", (tap as? EscrowRunRefused)?.reason)
        assertNull(buyer.record()!!.acceptedAtomic)
        // Even with a bound equal to the tapped amount, a refused rebind takes no tap.
        buyer.runtime.closeAll()
        EscrowRunStore(buyer.vault).save(buyer.record()!!.copy(releaseBoundAtomic = take.toString(), releaseRebound = false))
        val again = buyer.restart()
        until("ready again") { again.status.value.escrowAddress != null }
        delay(300)
        val tap2 = runCatching { again.act(EscrowRunAction.Paid(maxFiat)) }.exceptionOrNull()
        assertEquals("amount-changed", (tap2 as? EscrowRunRefused)?.reason)
        assertNull(buyer.record()!!.acceptedAtomic)
    }

    @Test
    fun aBuyersBoundAboveItsOwnSizeIsOutOfRangeNotAChangedAmount() = runBlocking {
        val (buyer, _, _) = standingCosign()
        buyer.runtime.closeAll()
        // The bound grew with coins that went again (a deep reorg): this buyer's own size is the take amount.
        EscrowRunStore(buyer.vault).save(buyer.record()!!.copy(releaseBoundAtomic = grown.toString()))
        val b = buyer.restart()
        until("out of range") { b.status.value.refusal == "amount-out-of-range" }
    }

    @Test
    fun aClosedTradeWhoseRecordDoesNotSayItWasNeverFundedIsKeptAfterThirtyDaysAndOneThatSaysSoIsForgotten() = runBlocking {
        val buyer = Device(ChatRole.BUYER)
        val seller = Device(ChatRole.SELLER)
        setUp(buyer, seller)
        buyer.runtime.closeAll()
        seller.runtime.closeAll()
        // An older record: no fundedSeen (unknown), so never-funded cannot be assumed (fail closed).
        EscrowRunStore(seller.vault).save(seller.record()!!.copy(fundedSeen = null))
        state = "cancelled"
        var s = seller.restart()
        until("closed seen") { seller.record()!!.closedSeenAt != null }
        advance(keepMs + 60_000)
        s = seller.restart()
        delay(800)
        assertNotNull("kept", seller.record())
        assertNull(s.status.value.error)
        // The same close with a record that saw no coins at all: forgotten after the 30 days.
        seller.runtime.closeAll()
        EscrowRunStore(seller.vault).save(seller.record()!!.copy(fundedSeen = false))
        seller.restart()
        until("forgotten") { seller.record() == null }
    }

    // ── parity follow-ups: the saved address, a landed earlier intent, a committed party, no cancel after paid ──

    @Test
    fun aRunWhosePartyNeverBecomesReadyAgainStillProvesTheCloseWithTheAddressItsPartySaved() = runBlocking {
        settledExpected = true
        val (seller, c) = closedByOthers()
        settledStatement = settledFor(c)
        seller.runtime.closeAll()
        // The party saved its address, but never the others' ready (and the relay carries nothing from now on).
        neverReadyAgain(seller)
        lastMod!!.channel.stop() // the other two are gone: no ready ever comes again
        val again = seller.restart()
        ticking()
        until("settled without the device (${again.status.value})") { seller.record()!!.settledWithoutDevice }
        assertNull(again.status.value.escrowAddress) // its party never confirmed it in this run
        assertEquals(EscrowRunPhase.SETTING_UP, again.status.value.phase) // web refresh(): not ready is setting-up
        assertNull(again.status.value.error)
    }

    /** A release by agreement that landed: both devices done. */
    private suspend fun releasedByAgreement(): Triple<Device, Device, Outcome> {
        val buyer = Device(ChatRole.BUYER)
        val seller = Device(ChatRole.SELLER)
        val (b, s, _) = setUp(buyer, seller)
        fund()
        val chain = mining()
        b.act(EscrowRunAction.ConfirmPayout(buyerPayout))
        b.act(EscrowRunAction.Paid(maxFiat))
        state = "paid"
        paidAt = iso
        until("seller fixed the amount") { seller.record()?.acceptedAtomic == take.toString() }
        s.act(EscrowRunAction.Release)
        settling = "release"
        state = "settling"
        until("both done", 30_000) { b.status.value.phase == EscrowRunPhase.DONE && s.status.value.phase == EscrowRunPhase.DONE }
        chain.cancel()
        ledger.mine(2)
        buyer.runtime.closeAll()
        seller.runtime.closeAll()
        state = "released"
        settling = null
        return Triple(buyer, seller, seller.record()!!.intent!!.outcome!!.toOutcome()!!)
    }

    @Test
    fun theIntentARulingReplacedIsAskedTooAndItsLandedTxIsTheOwnSettle() = runBlocking {
        val (_, seller, release) = releasedByAgreement()
        // As saved when a ruling replaced the open release (the ruling's set never landed).
        val ruling = OutcomeRecord.of(Outcome(disputePayouts(SettlementKind.DISPUTE_SELLER), ChatRole.MOD, ChatRole.SELLER))
        val r = seller.record()!!
        EscrowRunStore(seller.vault).save(
            r.copy(
                intent = IntentRecord("ruling", ruling, done = false, auto = true, prior = PriorIntentRecord("release", OutcomeRecord.of(release), done = false, auto = false)),
                settleSeenAt = null,
            ),
        )
        val s = seller.restart()
        ticking()
        until("the replaced release proven landed") { seller.record()!!.intent?.let { it.kind == "release" && it.done } == true }
        assertEquals(OutcomeRecord.of(release), seller.record()!!.intent!!.outcome)
        advance(graceMs * 2)
        delay(600)
        assertNull(s.status.value.error)
        assertNotNull(seller.record()!!.settleSeenAt)
    }

    @Test
    fun afterARefusedRebindThePriorReleaseIsAskedAndItsLandedTxIsTheOwnSettle() = runBlocking {
        val (buyer, _, release) = releasedByAgreement()
        // As saved when the party refused a rebound release: the prior (the one it was committed to) is the one that landed.
        val rebound = OutcomeRecord.of(Outcome(release.to.map { if (it.address == buyerPayout) it.copy(amountAtomic = it.amountAtomic + BigInteger.ONE) else it }, ChatRole.SELLER, ChatRole.BUYER))
        val r = buyer.record()!!
        EscrowRunStore(buyer.vault).save(
            r.copy(
                intent = IntentRecord("release", rebound, done = false, auto = true),
                releasePrior = ReleasePriorRecord(take.toString(), OutcomeRecord.of(release)),
                releaseRebound = true,
                releaseRebindRefused = true,
                settleSeenAt = null,
            ),
        )
        val b = buyer.restart()
        ticking()
        until("the prior release proven landed") { buyer.record()!!.intent?.done == true }
        assertEquals(OutcomeRecord.of(release), buyer.record()!!.intent!!.outcome)
        advance(graceMs * 2)
        delay(600)
        assertNull(b.status.value.error)
    }

    /** The buyer's standing co-sign at the take amount, then a seller that (doctored record) releases at it before paid: the buyer's party signs, committed. */
    private suspend fun committedCosign(): Triple<Device, Device, TradeEscrowRun> {
        val (buyer, seller, b) = standingCosign()
        seller.runtime.closeAll()
        EscrowRunStore(seller.vault).save(seller.record()!!.copy(acceptedAtomic = take.toString(), paidSeen = true))
        val s = seller.restart()
        until("seller ready again") { s.status.value.escrowAddress != null }
        ledger.refuseSubmit = true // the seller cannot broadcast: the buyer signed, the release stays open
        s.act(EscrowRunAction.Release)
        until("both parties are on the seller's release") { s.status.value.phase == EscrowRunPhase.SIGNING && b.status.value.phase == EscrowRunPhase.SIGNING }
        delay(2_000) // the build, the buyer's signature and the refused broadcast (40 ms steps)
        delay(500)
        return Triple(buyer, seller, b)
    }

    @Test
    fun noRebindWhileTheBuyersPartyIsCommittedToTheReleaseItSigned() = runBlocking {
        val (buyer, _, b) = committedCosign()
        grow()
        until("refused (${b.status.value}, ${buyer.record()!!.intent})") { b.status.value.refusal == "amount-changed" }
        delay(400)
        val r = buyer.record()!!
        assertEquals(take.toString(), r.releaseBoundAtomic)
        assertNull(r.releasePrior)
        assertFalse(r.releaseRebound)
        assertFalse(r.releaseRebindRefused)
    }

    @Test
    fun aRebindSavedJustBeforeThePartyCommittedIsRefusedByThePartyAndShowsNoSum() = runBlocking {
        val (buyer, _, _) = committedCosign()
        buyer.runtime.closeAll()
        grow()
        // As saved by a rebind that raced the commit (I8: saved before the party gets the new outcome).
        val r = buyer.record()!!
        val at = r.intent!!.outcome!!
        val rebound = OutcomeRecord.of(Outcome(payoutsFor(PayoutFacts(SettlementKind.RELEASE, grown, "seller", escrowPlan(grown, "seller").first, buyerPayout, sellerRefund, fees.feeWallet, fees.payrollWallet)).map { Payout(it.address, BigInteger.valueOf(it.amountAtomic), it.bearsNetworkFee) }, ChatRole.SELLER, ChatRole.BUYER))
        EscrowRunStore(buyer.vault).save(
            r.copy(
                intent = r.intent.copy(outcome = rebound, done = false),
                sizeAtomic = grown.toString(),
                releasePrior = ReleasePriorRecord(take.toString(), at),
                releaseBoundAtomic = grown.toString(),
                releaseRebound = true,
            ),
        )
        val b = buyer.restart()
        until("the party refused the rebound release") { buyer.record()!!.releaseRebindRefused }
        until("refused") { b.status.value.refusal == "amount-changed" }
        assertNull(b.status.value.amountAtomic)
        val tap = runCatching { b.act(EscrowRunAction.Paid(fiatCentsOf(BigInteger.valueOf(grown), rate))) }.exceptionOrNull()
        assertTrue("no tap: $tap", tap is EscrowRunRefused)
        assertNull(buyer.record()!!.acceptedAtomic)
    }

    @Test
    fun theBuyersPaidTapDropsAnUnsettledCancel() = runBlocking {
        val buyer = Device(ChatRole.BUYER)
        val seller = Device(ChatRole.SELLER)
        setUp(buyer, seller)
        fund()
        buyer.runtime.closeAll()
        EscrowRunStore(buyer.vault).save(buyer.record()!!.copy(intent = IntentRecord("buyer-cancel", null, done = false, auto = false)))
        val b = buyer.restart()
        until("ready again") { b.status.value.escrowAddress != null }
        b.act(EscrowRunAction.ConfirmPayout(buyerPayout))
        until("still the cancel") { buyer.record()!!.intent?.kind == "buyer-cancel" }
        b.act(EscrowRunAction.Paid(maxFiat))
        assertEquals(take.toString(), buyer.record()!!.acceptedAtomic)
        assertFalse("the cancel is gone", buyer.record()!!.intent?.kind == "buyer-cancel")
    }

    // ── the buyer's cancel and the mutual cancel (web act buyer-cancel, propose-cancel-sign) ──

    /** A test that could wait on the chain or the relay forever: 30 s at most. */
    private fun bounded(block: suspend CoroutineScope.() -> Unit) = runBlocking { withTimeout(30_000) { block() } }

    private fun refundSet(kind: SettlementKind) = payoutsFor(
        PayoutFacts(kind, take, "seller", funds, buyerPayout, sellerRefund, fees.feeWallet, fees.payrollWallet),
    ).map { Payout(it.address, BigInteger.valueOf(it.amountAtomic), it.bearsNetworkFee) }

    /** The signal types the moderator receives on the trade's signals channel (opened and verified as the moderator). */
    private suspend fun modSignals(socket: Relay.Socket, guard: com.x2f.demo.core.crypto.ChatReplayGuard): List<String> {
        val out = mutableListOf<String>()
        while (true) {
            val raw = socket.inbox.tryReceive().getOrNull() ?: return out
            val opened = runCatching { EscrowEnvelopeV1.open(raw, modId, ChatRole.MOD, participants(), ChatProtocolV2.channelFor(code, "signals"), guard) }.getOrNull()
            opened?.let { out += "${it.from.wire} ${it.type}" }
        }
    }

    @Test
    fun theBuyersCancelIsSavedBeforeTradeCancelLeavesAndTheRefundGoesToTheSellerOnly() = bounded {
        val buyer = Device(ChatRole.BUYER)
        val seller = Device(ChatRole.SELLER)
        val (b, _, mod) = setUp(buyer, seller)
        val signalsChannel = ChatProtocolV2.channelFor(code, "signals")
        val modSocket = relay.open(signalsChannel, ChatRole.MOD)
        val guard = com.x2f.demo.core.crypto.ChatReplayGuard(signalsChannel)
        fund()
        mining()
        b.act(EscrowRunAction.BuyerCancel)
        val i = buyer.record()!!.intent!!
        assertEquals("buyer-cancel", i.kind)
        assertFalse(i.auto)
        val seen = mutableListOf<String>()
        until("trade.cancel reached the moderator") { seen += modSignals(modSocket, guard); "buyer trade.cancel" in seen }
        assertEquals("buyer-cancel", b.status.value.intentKind)
        // The API moves the trade to settling; the moderator co-signs the refund the buyer's device built.
        state = "settling"
        settling = "buyer-cancel"
        mod.channel.settle(Outcome(refundSet(SettlementKind.BUYER_CANCEL), ChatRole.BUYER, ChatRole.MOD))
        until("buyer done", 30_000) { b.status.value.phase == EscrowRunPhase.DONE }
        val tx = ledger.txs.single()
        assertTrue(tx.outputs.any { it.first == sellerRefund })
        assertTrue(tx.outputs.none { it.first == buyerPayout })
    }

    @Test
    fun onlyTheBuyerCancelsAloneAndNeverOnceThePaidOrSettlingViewSaysOtherwise() = bounded {
        val buyer = Device(ChatRole.BUYER)
        val seller = Device(ChatRole.SELLER)
        val (b, s, _) = setUp(buyer, seller)
        fund()
        val sellerTap = runCatching { s.act(EscrowRunAction.BuyerCancel) }.exceptionOrNull()
        assertEquals("not-buyer", (sellerTap as? EscrowRunRefused)?.reason)
        assertNull(seller.record()!!.intent)
        for ((st, set) in listOf("paid" to null, "settling" to "release", "settling" to "auto-refund", "released" to null, "disputed" to null)) {
            state = st
            settling = set
            val tap = runCatching { b.act(EscrowRunAction.BuyerCancel) }.exceptionOrNull()
            assertEquals("$st/$set", "wrong-state", (tap as? EscrowRunRefused)?.reason)
            assertFalse("$st/$set", buyer.record()!!.intent?.let { it.kind == "buyer-cancel" && !it.auto } ?: false)
        }
        // Settling as the buyer's own cancel (a Try again): taken.
        state = "settling"
        settling = "buyer-cancel"
        b.act(EscrowRunAction.BuyerCancel)
        assertEquals("buyer-cancel", buyer.record()!!.intent!!.kind)
    }

    @Test
    fun aCancelTapWhoseSaveFailsIsUndoneAndNothingLeaves() = bounded {
        val buyer = Device(ChatRole.BUYER)
        val seller = Device(ChatRole.SELLER)
        val (b, _, _) = setUp(buyer, seller)
        val signalsChannel = ChatProtocolV2.channelFor(code, "signals")
        val modSocket = relay.open(signalsChannel, ChatRole.MOD)
        val guard = com.x2f.demo.core.crypto.ChatReplayGuard(signalsChannel)
        fund()
        buyer.vault.failRunWritesWith = "buyer-cancel"
        val tap = runCatching { b.act(EscrowRunAction.BuyerCancel) }.exceptionOrNull()
        buyer.vault.failRunWritesWith = null
        assertEquals("not-saved", (tap as? EscrowRunRefused)?.reason)
        // Undone in memory too: later ticks neither show nor store it, and trade.cancel never left.
        delay(400)
        assertFalse(buyer.record()!!.intent?.kind == "buyer-cancel")
        assertFalse(b.status.value.intentKind == "buyer-cancel")
        assertFalse("buyer trade.cancel" in modSignals(modSocket, guard))
        cancelProposedBy = "seller"
        buyer.vault.failRunWritesWith = "mutual-cancel"
        val accept = runCatching { b.act(EscrowRunAction.ProposeCancelSign) }.exceptionOrNull()
        buyer.vault.failRunWritesWith = null
        assertEquals("not-saved", (accept as? EscrowRunRefused)?.reason)
        assertFalse(b.status.value.intentKind == "mutual-cancel")
    }

    /** The run's own save (private `persist`), as a tick or a signals seq calls it: it queues on the run's save lock. */
    private suspend fun saveRun(run: TradeEscrowRun) {
        val m = TradeEscrowRun::class.java.getDeclaredMethod("persist", kotlin.coroutines.Continuation::class.java).apply { isAccessible = true }
        kotlin.coroutines.intrinsics.suspendCoroutineUninterceptedOrReturn<Any?> { c -> m.invoke(run, c) }
    }

    @Test
    fun aSaveQueuedBehindAFailedCancelSaveNeverStoresTheTap() = bounded {
        val buyer = Device(ChatRole.BUYER)
        val seller = Device(ChatRole.SELLER)
        val (b, _, _) = setUp(buyer, seller)
        val signalsChannel = ChatProtocolV2.channelFor(code, "signals")
        val modSocket = relay.open(signalsChannel, ChatRole.MOD)
        val guard = com.x2f.demo.core.crypto.ChatReplayGuard(signalsChannel)
        fund()
        val runKey = EscrowRunStore.KEY_PREFIX + code
        // The tap's own save is held (a slow disk) and then fails; every other write goes through.
        val entered = java.util.concurrent.CountDownLatch(1)
        val release = java.util.concurrent.CountDownLatch(1)
        val failing = java.util.concurrent.atomic.AtomicBoolean()
        buyer.vault.beforeWrite = { k, v ->
            if (k == runKey && "buyer-cancel" in v && failing.compareAndSet(false, true)) {
                entered.countDown()
                release.await(20, java.util.concurrent.TimeUnit.SECONDS)
                throw java.io.IOException("write failed")
            }
        }
        // A save queued on the lock meanwhile (web: "one already queued behind the failed one"); the gate lets it run
        // as soon as the failed save lets go of the lock, before the tap returns.
        val queuedDone = kotlinx.coroutines.CompletableDeferred<Unit>()
        b.tapSaveFailedGate = { queuedDone.await() }
        val tap = kotlinx.coroutines.CompletableDeferred<Throwable?>()
        launch(Dispatchers.Default) { tap.complete(runCatching { b.act(EscrowRunAction.BuyerCancel) }.exceptionOrNull()) }
        until("the tap's save is under way") { entered.count == 0L }
        launch(Dispatchers.Default) {
            saveRun(b)
            queuedDone.complete(Unit)
        }
        release.countDown()
        assertEquals("not-saved", (tap.await() as? EscrowRunRefused)?.reason)
        assertTrue("the queued save ran", queuedDone.isCompleted)
        // Neither the queued save nor the restored record's save stored the tap, and trade.cancel never left.
        assertFalse(buyer.record()!!.intent?.kind == "buyer-cancel")
        assertFalse(b.status.value.intentKind == "buyer-cancel")
        b.tapSaveFailedGate = null
        buyer.vault.beforeWrite = null
        delay(400)
        assertFalse(buyer.record()!!.intent?.kind == "buyer-cancel")
        assertFalse("buyer trade.cancel" in modSignals(modSocket, guard))
        // Once the disk is back, the same tap is saved and sent.
        b.act(EscrowRunAction.BuyerCancel)
        assertEquals("buyer-cancel", buyer.record()!!.intent!!.kind)
    }

    /**
     * The queued-save race for any tap: [device]'s write of a run record holding [marker] (the tap's own save) is held
     * and then fails once; meanwhile the run's own save is queued on its lock, and [TradeEscrowRun.tapSaveFailedGate]
     * lets it run as soon as the failed save lets go of the lock. Returns the tap's failure; the hooks are cleared.
     */
    private suspend fun CoroutineScope.queuedSaveBehindAFailedTap(device: Device, run: TradeEscrowRun, marker: String, action: EscrowRunAction): Throwable? {
        val runKey = EscrowRunStore.KEY_PREFIX + code
        val entered = java.util.concurrent.CountDownLatch(1)
        val release = java.util.concurrent.CountDownLatch(1)
        val failing = java.util.concurrent.atomic.AtomicBoolean()
        device.vault.beforeWrite = { k, v ->
            if (k == runKey && marker in v && failing.compareAndSet(false, true)) {
                entered.countDown()
                release.await(20, java.util.concurrent.TimeUnit.SECONDS)
                throw java.io.IOException("write failed")
            }
        }
        val queuedDone = kotlinx.coroutines.CompletableDeferred<Unit>()
        run.tapSaveFailedGate = { queuedDone.await() }
        try {
            val tap = kotlinx.coroutines.CompletableDeferred<Throwable?>()
            launch(Dispatchers.Default) { tap.complete(runCatching { run.act(action) }.exceptionOrNull()) }
            until("the tap's save is under way") { entered.count == 0L }
            launch(Dispatchers.Default) {
                saveRun(run)
                queuedDone.complete(Unit)
            }
            release.countDown()
            val failure = tap.await()
            assertTrue("the queued save ran", queuedDone.isCompleted)
            return failure
        } finally {
            run.tapSaveFailedGate = null
            device.vault.beforeWrite = null
        }
    }

    @Test
    fun aSaveQueuedBehindAFailedPaidSaveNeverStoresIvePaid() = bounded {
        val buyer = Device(ChatRole.BUYER)
        val seller = Device(ChatRole.SELLER)
        val (b, _, _) = setUp(buyer, seller)
        state = "secured"
        releasable = true
        b.act(EscrowRunAction.ConfirmPayout(buyerPayout))
        val failure = queuedSaveBehindAFailedTap(buyer, b, "\"paidSeen\":true", EscrowRunAction.Paid(maxFiat))
        assertEquals("not-saved", (failure as? EscrowRunRefused)?.reason)
        // Neither the queued save nor the restored record's save stored the tap: no paid, no fixed amount.
        fun unpaid() {
            val r = buyer.record()!!
            assertFalse(r.paidSeen)
            assertNull(r.acceptedAtomic)
            assertNull(r.releaseBoundAtomic)
            assertFalse(b.status.value.paidRecorded)
        }
        unpaid()
        delay(400)
        unpaid()
        // trade.paid never left: the seller fixed nothing.
        assertNull(seller.record()?.acceptedAtomic)
        // Once the disk is back, the same tap is saved and sent.
        b.act(EscrowRunAction.Paid(maxFiat))
        assertTrue(buyer.record()!!.paidSeen)
        assertEquals(take.toString(), buyer.record()!!.acceptedAtomic)
        until("seller fixed the buyer's signed amount") { seller.record()?.acceptedAtomic == take.toString() }
    }

    @Test
    fun aSaveQueuedBehindAFailedReleaseSaveNeverStoresTheRelease() = bounded {
        val buyer = Device(ChatRole.BUYER)
        val seller = Device(ChatRole.SELLER)
        val (_, s, _) = setUp(buyer, seller)
        state = "secured"
        fun noRelease() {
            assertFalse(seller.record()!!.intent?.let { it.kind == "release" && !it.auto } ?: false)
            assertNull(s.status.value.intentKind)
        }
        noRelease()
        val failure = queuedSaveBehindAFailedTap(seller, s, "\"kind\":\"release\"", EscrowRunAction.Release)
        assertEquals("not-saved", (failure as? EscrowRunRefused)?.reason)
        noRelease()
        delay(400)
        noRelease()
        // Once the disk is back, the same tap is saved.
        s.act(EscrowRunAction.Release)
        assertEquals("release", seller.record()!!.intent!!.kind)
        assertFalse(seller.record()!!.intent!!.auto)
    }


    // ── the two branches of the "I've paid" rollback a plain tap does not reach (review PR #65) ──

    @Test
    fun aFailedPaidSaveBringsBackTheCancelItDropped() = bounded {
        val buyer = Device(ChatRole.BUYER)
        val seller = Device(ChatRole.SELLER)
        val (b, _, _) = setUp(buyer, seller)
        state = "secured"
        releasable = true
        b.act(EscrowRunAction.ConfirmPayout(buyerPayout))
        b.act(EscrowRunAction.BuyerCancel)
        assertEquals("buyer-cancel", buyer.record()!!.intent!!.kind)
        assertFalse(buyer.record()!!.intent!!.done)
        buyer.vault.failRunWritesWith = "\"paidSeen\":true"
        val tap = runCatching { b.act(EscrowRunAction.Paid(maxFiat)) }.exceptionOrNull()
        buyer.vault.failRunWritesWith = null
        assertEquals("not-saved", (tap as? EscrowRunRefused)?.reason)
        // The cancel the tap dropped is back, in memory and on disk (later saves store memory).
        assertEquals("buyer-cancel", b.status.value.intentKind)
        delay(400)
        assertEquals("buyer-cancel", buyer.record()!!.intent?.kind)
        assertEquals("buyer-cancel", b.status.value.intentKind)
    }

    @Test
    fun aFailedPaidSaveAfterAnUntakenRebindKeepsTheReboundBound() = runBlocking {
        val (buyer, b) = untakenRebind(committed = false)
        until("an amount shows (${b.status.value})") { b.status.value.amountAtomic != null }
        viewAmount = take
        buyer.vault.failRunWritesWith = "\"paidSeen\":true"
        val tap = runCatching { b.act(EscrowRunAction.Paid(maxFiat)) }.exceptionOrNull()
        buyer.vault.failRunWritesWith = null
        assertEquals("not-saved", (tap as? EscrowRunRefused)?.reason)
        // Bound back to the rebound amount (not the tap's), nothing fixed; a later save stores the same.
        saveRun(b)
        val r = buyer.record()!!
        assertEquals(grown.toString(), r.releaseBoundAtomic)
        assertNull(r.acceptedAtomic)
        assertFalse(r.paidSeen)
    }

    /**
     * PR #69 N1 (mutant "Paid undo restores intent with no guard"): the buyer's own release settle finishes and marks
     * its intent done while an "I've paid" save is failing. The undo puts back only what the tap set: the intent marked
     * done meanwhile stays done, never the not-done one read before the tap.
     */
    @Test
    fun aFailedPaidSaveNeverBringsBackTheIntentASettleMarkedDoneMeanwhile() = bounded {
        val (buyer, seller, b) = standingCosign()
        mining()
        val runKey = EscrowRunStore.KEY_PREFIX + code
        // The buyer's settle of its standing co-sign is held as the party answers, before the intent is marked done.
        val atMark = kotlinx.coroutines.CompletableDeferred<Unit>()
        val mark = kotlinx.coroutines.CompletableDeferred<Unit>()
        val once = java.util.concurrent.atomic.AtomicBoolean()
        b.settleDoneGate = {
            if (once.compareAndSet(false, true)) {
                atMark.complete(Unit)
                mark.await()
            }
        }
        // The seller releases at the take amount (doctored: it fixed it), and the release lands.
        seller.runtime.closeAll()
        EscrowRunStore(seller.vault).save(seller.record()!!.copy(acceptedAtomic = take.toString(), paidSeen = true))
        val s = seller.restart()
        until("seller ready again") { s.status.value.escrowAddress != null }
        s.act(EscrowRunAction.Release)
        withTimeout(25_000) { atMark.await() }
        val before = memoryOf(b).intent!!
        assertEquals("release", before.kind)
        assertFalse(before.done)
        // The tap's save: the settle marks the intent done while it is under way, then it fails.
        val failed = java.util.concurrent.atomic.AtomicBoolean()
        buyer.vault.beforeWrite = { k, v ->
            if (k == runKey && "\"paidSeen\":true" in v && failed.compareAndSet(false, true)) {
                mark.complete(Unit)
                val until = System.currentTimeMillis() + 10_000
                while (memoryOf(b).intent?.done != true && System.currentTimeMillis() < until) Thread.sleep(5)
                throw java.io.IOException("write failed")
            }
        }
        val tap = runCatching { b.act(EscrowRunAction.Paid(maxFiat)) }.exceptionOrNull()
        buyer.vault.beforeWrite = null
        assertTrue("the tap's save was reached", failed.get())
        assertEquals("not-saved", (tap as? EscrowRunRefused)?.reason)
        // The undo kept the intent the settle marked done (and dropped what the tap set).
        val now = memoryOf(b)
        assertEquals("release", now.intent?.kind)
        assertTrue("the done intent stays done", now.intent!!.done)
        assertFalse(now.paidSeen)
        assertNull(now.acceptedAtomic)
        until("the done intent is stored") { buyer.record()!!.intent?.done == true }
        b.settleDoneGate = null
    }

    // ── the tap's save (persistTap): under the save lock, never cancelled half-way ──

    /** The run's record in memory. */
    private fun memoryOf(run: TradeEscrowRun): EscrowRunRecord = run.recordInMemory()

    /** A change to the run's record from elsewhere, as a settle's completion or a tick makes one. */
    private fun mutateRun(run: TradeEscrowRun, change: (EscrowRunRecord) -> EscrowRunRecord) {
        run.mutateInMemory(change)
    }

    /** Waits until [n] more of [run]'s ticks finished (the first may have been under way: [n] >= 2 for a whole one). */
    private suspend fun ticksOver(run: TradeEscrowRun, n: Int = 2) {
        val from = run.ticksDone
        until("$n ticks over it") { run.ticksDone >= from + n }
    }

    /**
     * [device]'s first write of a run record holding [marker] (the tap's own save) runs [during] and then fails; with
     * [lands] the record is stored before it fails (a write whose answer was lost). Returns the tap's failure.
     */
    private suspend fun failTheTapsSave(device: Device, run: TradeEscrowRun, marker: String, action: EscrowRunAction, lands: Boolean = false, during: () -> Unit = {}): Throwable? {
        val runKey = EscrowRunStore.KEY_PREFIX + code
        val failing = java.util.concurrent.atomic.AtomicBoolean()
        device.vault.beforeWrite = { k, v ->
            if (k == runKey && marker in v && failing.compareAndSet(false, true)) {
                during()
                if (lands) device.vault.values[k] = v
                throw java.io.IOException("write failed")
            }
        }
        try {
            return runCatching { run.act(action) }.exceptionOrNull()
        } finally {
            device.vault.beforeWrite = null
        }
    }

    @Test
    fun aFailedCancelSaveLeavesAnIntentSetMeanwhileAlone() = bounded {
        val buyer = Device(ChatRole.BUYER)
        val seller = Device(ChatRole.SELLER)
        val (b, _, _) = setUp(buyer, seller)
        fund()
        // While the tap's save is under way, something else (a settle's completion) sets the intent.
        val other = IntentRecord("release", null, done = false, auto = true)
        val failure = failTheTapsSave(buyer, b, "buyer-cancel", EscrowRunAction.BuyerCancel) { mutateRun(b) { it.copy(intent = other) } }
        assertEquals("not-saved", (failure as? EscrowRunRefused)?.reason)
        // Only the tap's own intent is undone: the other one stays, in memory and in the restored record's save.
        assertSame(other, memoryOf(b).intent)
        assertEquals("release", buyer.record()!!.intent?.kind)
    }

    @Test
    fun aFailedReleaseSaveLeavesAnIntentSetMeanwhileAlone() = bounded {
        val buyer = Device(ChatRole.BUYER)
        val seller = Device(ChatRole.SELLER)
        val (_, s, _) = setUp(buyer, seller)
        state = "secured"
        val other = IntentRecord("auto-refund", null, done = false, auto = true)
        val failure = failTheTapsSave(seller, s, "\"kind\":\"release\"", EscrowRunAction.Release) { mutateRun(s) { it.copy(intent = other) } }
        assertEquals("not-saved", (failure as? EscrowRunRefused)?.reason)
        assertSame(other, memoryOf(s).intent)
        assertEquals("auto-refund", seller.record()!!.intent?.kind)
    }

    @Test
    fun aCancelSaveThatLandedButFailedIsOverwrittenByTheRestoredRecord() = bounded {
        val buyer = Device(ChatRole.BUYER)
        val seller = Device(ChatRole.SELLER)
        val (b, _, _) = setUp(buyer, seller)
        fund()
        // The tap's record reached the disk but the write reported a failure: the tap is undone, so the restored
        // record is saved behind it and the disk no longer holds the tap.
        val failure = failTheTapsSave(buyer, b, "buyer-cancel", EscrowRunAction.BuyerCancel, lands = true)
        assertEquals("not-saved", (failure as? EscrowRunRefused)?.reason)
        assertFalse(memoryOf(b).intent?.kind == "buyer-cancel")
        assertFalse(buyer.record()!!.intent?.kind == "buyer-cancel")
    }

    @Test
    fun aSaveRightBeforeTheTapsOwnNeverStoresTheTapEvenWhenBothOfTheTapsSavesFail() = bounded {
        val buyer = Device(ChatRole.BUYER)
        val seller = Device(ChatRole.SELLER)
        val (b, _, _) = setUp(buyer, seller)
        fund()
        val runKey = EscrowRunStore.KEY_PREFIX + code
        // Another save (a signals seq) runs as the tap goes to save; then the tap's save and the restored record's
        // save both fail. Nothing ever stored the tap, so the disk never holds it.
        val armed = java.util.concurrent.atomic.AtomicBoolean()
        val restoreNext = java.util.concurrent.atomic.AtomicBoolean()
        val failed = java.util.concurrent.atomic.AtomicInteger()
        buyer.vault.beforeWrite = { k, v ->
            if (k == runKey && armed.get()) {
                if ("buyer-cancel" in v && restoreNext.compareAndSet(false, true)) {
                    failed.incrementAndGet()
                    throw java.io.IOException("write failed") // the tap's own save
                }
                if (restoreNext.get() && "buyer-cancel" !in v && armed.compareAndSet(true, false)) {
                    failed.incrementAndGet()
                    throw java.io.IOException("write failed") // the restored record's save
                }
            }
        }
        b.tapSaveGate = {
            saveRun(b)
            armed.set(true)
        }
        try {
            val tap = runCatching { b.act(EscrowRunAction.BuyerCancel) }.exceptionOrNull()
            assertEquals("not-saved", (tap as? EscrowRunRefused)?.reason)
            assertEquals("both of the tap's saves failed", 2, failed.get())
        } finally {
            b.tapSaveGate = null
            buyer.vault.beforeWrite = null
        }
        assertFalse(buyer.record()!!.intent?.kind == "buyer-cancel")
        assertFalse(memoryOf(b).intent?.kind == "buyer-cancel")
        saveRun(b)
        assertFalse(buyer.record()!!.intent?.kind == "buyer-cancel")
    }

    @Test
    fun aTapCancelledWhileItsSaveRunsKeepsMemoryAndDiskTheSame() = bounded {
        val buyer = Device(ChatRole.BUYER)
        val seller = Device(ChatRole.SELLER)
        val (b, _, _) = setUp(buyer, seller)
        fund()
        val runKey = EscrowRunStore.KEY_PREFIX + code
        // The tap's save is held; the caller (a view model's scope) is cancelled meanwhile; then the save lands.
        val entered = java.util.concurrent.CountDownLatch(1)
        val release = java.util.concurrent.CountDownLatch(1)
        val holding = java.util.concurrent.atomic.AtomicBoolean()
        buyer.vault.beforeWrite = { k, v ->
            if (k == runKey && "buyer-cancel" in v && holding.compareAndSet(false, true)) {
                entered.countDown()
                release.await(20, java.util.concurrent.TimeUnit.SECONDS)
            }
        }
        try {
            val job = launch(Dispatchers.Default) { b.act(EscrowRunAction.BuyerCancel) }
            until("the tap's save is under way") { entered.count == 0L }
            job.cancel()
            release.countDown()
            job.join()
        } finally {
            buyer.vault.beforeWrite = null
        }
        // The save landed, so the tap stands in memory too (never undone in memory while the disk holds it).
        assertEquals("buyer-cancel", buyer.record()!!.intent?.kind)
        assertEquals("buyer-cancel", memoryOf(b).intent?.kind)
    }

    @Test
    fun aTapLandingAsASettleFinishesIsMarkedDoneNotOverwritten() = bounded {
        val buyer = Device(ChatRole.BUYER)
        val seller = Device(ChatRole.SELLER)
        val (b, s, _) = setUp(buyer, seller)
        fund()
        mining()
        until("prompt") { b.status.value.payoutToConfirm == buyerPayout }
        b.act(EscrowRunAction.ConfirmPayout(buyerPayout))
        b.act(EscrowRunAction.Paid(maxFiat))
        state = "paid"
        paidAt = iso
        until("seller fixed the buyer's signed amount") { seller.record()?.acceptedAtomic == take.toString() }
        // As the seller's settle finishes, another intent lands (web: in the same turn the settle resolves, as a tap
        // could on Android between the party's answer and the mark).
        val landed = IntentRecord("mutual-cancel", null, done = false, auto = false)
        val once = java.util.concurrent.atomic.AtomicBoolean()
        s.settleDoneGate = { if (once.compareAndSet(false, true)) mutateRun(s) { it.copy(intent = landed) } }
        s.act(EscrowRunAction.Release)
        settling = "release"
        state = "settling"
        until("the seller's settle finished", 30_000) { once.get() && seller.record()?.intent?.done == true }
        s.settleDoneGate = null
        // The intent marked done is the one there now (web `{ ...this.rec.intent, outcome, done: true }`), never the
        // one read before the tap landed.
        val i = seller.record()!!.intent!!
        assertEquals("mutual-cancel", i.kind)
        assertFalse(i.auto)
        assertTrue(i.done)
        assertNotNull(i.outcome)
    }

    @Test
    fun aSaveQueuedBehindAFailedBuildRefundSaveNeverStoresTheRefundTap() = bounded {
        val buyer = Device(ChatRole.BUYER)
        val seller = Device(ChatRole.SELLER)
        val (_, s, _) = setUp(buyer, seller)
        fund()
        // The API took the seller's cancel: the run may already hold its own (auto) intent; the tap is the seller's.
        state = "settling"
        settling = "auto-refund"
        fun noTap() = assertFalse(seller.record()!!.intent?.let { it.kind == "auto-refund" && !it.auto } ?: false)
        noTap()
        val failure = queuedSaveBehindAFailedTap(seller, s, "\"kind\":\"auto-refund\",\"auto\":false", EscrowRunAction.BuildRefund)
        assertEquals("not-saved", (failure as? EscrowRunRefused)?.reason)
        noTap()
        delay(400)
        noTap()
        // Once the disk is back, the same tap is saved as the seller's.
        s.act(EscrowRunAction.BuildRefund)
        assertEquals("auto-refund", seller.record()!!.intent!!.kind)
        assertFalse(seller.record()!!.intent!!.auto)
    }

    @Test
    fun acceptingAMutualCancelIsSavedFirstAndBuiltOnlyOnceTheTradeSettlesAsOne() = bounded {
        val buyer = Device(ChatRole.BUYER)
        val seller = Device(ChatRole.SELLER)
        val (b, s, _) = setUp(buyer, seller)
        val signalsChannel = ChatProtocolV2.channelFor(code, "signals")
        val modSocket = relay.open(signalsChannel, ChatRole.MOD)
        val guard = com.x2f.demo.core.crypto.ChatReplayGuard(signalsChannel)
        fund()
        mining()
        // No standing proposal: nothing to accept.
        val none = runCatching { b.act(EscrowRunAction.ProposeCancelSign) }.exceptionOrNull()
        assertEquals("wrong-state", (none as? EscrowRunRefused)?.reason)
        assertFalse(buyer.record()!!.intent?.let { it.kind == "mutual-cancel" } ?: false)
        // The seller's proposal stands: the tap is saved on the device (escrow first), and nothing is built yet.
        cancelProposedBy = "seller"
        b.act(EscrowRunAction.ProposeCancelSign)
        assertEquals("mutual-cancel", buyer.record()!!.intent!!.kind)
        assertFalse(buyer.record()!!.intent!!.auto)
        delay(600)
        assertTrue(ledger.txs.isEmpty())
        assertNull(partyOf(b)?.acceptedOutcome())
        assertEquals("mutual-cancel", b.status.value.intentKind)
        // Accepting sends no signal of its own (the API's accept-cancel follows): never trade.cancel.
        assertFalse(modSignals(modSocket, guard).any { it.endsWith("trade.cancel") })
        // The API took accept-cancel: the buyer builds the cancel, the seller co-signs it on its own.
        cancelProposedBy = null
        state = "settling"
        settling = "mutual-cancel"
        until("both done", 30_000) { b.status.value.phase == EscrowRunPhase.DONE && s.status.value.phase == EscrowRunPhase.DONE }
        val tx = ledger.txs.single()
        assertTrue(tx.outputs.any { it.first == sellerRefund })
        assertTrue(tx.outputs.none { it.first == buyerPayout })
        assertEquals(refundSet(SettlementKind.MUTUAL_CANCEL).map { it.address }.toSet(), tx.outputs.map { it.first }.toSet())
    }

    @Test
    fun aWithdrawnProposalGivesTheSavedAcceptWayToTheRelease() = bounded {
        val buyer = Device(ChatRole.BUYER)
        val seller = Device(ChatRole.SELLER)
        val (b, _, _) = setUp(buyer, seller)
        fund()
        cancelProposedBy = "seller"
        b.act(EscrowRunAction.ProposeCancelSign)
        assertEquals("mutual-cancel", buyer.record()!!.intent!!.kind)
        // The seller withdrew before the accept-cancel post landed: the tap no longer holds (web viewSupports).
        cancelProposedBy = null
        until("the release took over") { buyer.record()!!.intent?.let { it.kind == "release" && it.auto } == true }
        assertNull(b.status.value.intentKind)
        assertTrue(ledger.txs.isEmpty())
    }

    // ── the after-refund pay form's target (web loadAfterRefund, review p4t22 M2) ──

    private fun afterRefundFor(round: Int = 1, outcome: String = "seller-sends-xmr", amount: Long = take, payout: String = buyerPayout, key: ChatIdentity = modKey): JsonObject {
        val statement = JsonObject(
            mapOf(
                "v" to JsonPrimitive(1),
                "kind" to JsonPrimitive("after-refund"),
                "trade" to JsonPrimitive(code),
                "round" to JsonPrimitive(round),
                "rulingId" to JsonPrimitive("ar$round"),
                "outcome" to JsonPrimitive(outcome),
                "amountAtomic" to JsonPrimitive(amount.toString()),
                "buyerPayout" to JsonPrimitive(payout),
                "issuedAt" to JsonPrimitive(iso),
            ),
        )
        val sig = ChatSodium.ed25519Sign(key.signSecret, ("x2f/ruling-statement-after-refund/v1\u0000" + canonicalJson(statement)).toByteArray(Charsets.UTF_8)).hex()
        return JsonObject(mapOf("statement" to statement, "sig" to JsonPrimitive(sig)))
    }

    @Test
    fun theSellerGetsThePayFormsTargetOnlyFromAStatementVerifiedForItsOwnAmountAndTheAttestedPayout() = runBlocking {
        val buyer = Device(ChatRole.BUYER)
        val seller = Device(ChatRole.SELLER)
        val (b, s, _) = setUp(buyer, seller)
        state = "refunded"
        ticking()
        // None served: no target.
        until("asked") { (afterRefundReads[ChatRole.SELLER]?.get() ?: 0) > 1 }
        assertNull(s.status.value.restitution)
        // Another amount, another address, another key: never a target.
        for (bad in listOf(afterRefundFor(amount = take + 1), afterRefundFor(payout = sellerRefund), afterRefundFor(key = modId))) {
            afterRefundStatement = bad
            val reads = afterRefundReads[ChatRole.SELLER]?.get() ?: 0
            until("asked again") { (afterRefundReads[ChatRole.SELLER]?.get() ?: 0) > reads + 1 }
            assertNull(s.status.value.restitution)
        }
        // A seller-sends-xmr statement for exactly this device's amount and the attested payout.
        afterRefundStatement = afterRefundFor()
        until("target") { s.status.value.restitution != null }
        assertEquals(com.x2f.demo.core.state.Restitution(buyerPayout, BigInteger.valueOf(take)), s.status.value.restitution)
        // Round 2 decided nothing to send: the form goes, and a round-1 statement served again never brings it back.
        afterRefundStatement = afterRefundFor(round = 2, outcome = "no-action")
        until("gone") { s.status.value.restitution == null }
        until("round kept") { seller.record()!!.afterRefundRound == 2 }
        afterRefundStatement = afterRefundFor()
        val reads = afterRefundReads[ChatRole.SELLER]?.get() ?: 0
        until("asked again") { (afterRefundReads[ChatRole.SELLER]?.get() ?: 0) > reads + 1 }
        assertNull(s.status.value.restitution)
        // The buyer reads and verifies it too (Android), but never gets a pay form.
        assertNull(b.status.value.restitution)
    }

    @Test
    fun bothSidesKeepTheAfterRefundRulingVerifiedHereOfTheHighestRoundOnly() = runBlocking {
        val buyer = Device(ChatRole.BUYER)
        val seller = Device(ChatRole.SELLER)
        val (b, s, _) = setUp(buyer, seller)
        state = "refunded"
        ticking()
        // None served: nothing verified.
        until("asked") { (afterRefundReads[ChatRole.BUYER]?.get() ?: 0) > 1 }
        assertNull(b.status.value.afterRefundRuling)
        // Another amount, another address, another key: never verified, on either side.
        for (bad in listOf(afterRefundFor(amount = take + 1, outcome = "no-action"), afterRefundFor(payout = sellerRefund, outcome = "no-action"), afterRefundFor(key = modId, outcome = "no-action"))) {
            afterRefundStatement = bad
            val reads = afterRefundReads[ChatRole.BUYER]?.get() ?: 0
            val sellerReads = afterRefundReads[ChatRole.SELLER]?.get() ?: 0
            until("asked again") { (afterRefundReads[ChatRole.BUYER]?.get() ?: 0) > reads + 1 && (afterRefundReads[ChatRole.SELLER]?.get() ?: 0) > sellerReads + 1 }
            assertNull(b.status.value.afterRefundRuling)
            assertNull(s.status.value.afterRefundRuling)
        }
        // Round 1 orders the payment returned: both sides verify it, nothing to send by XMR.
        afterRefundStatement = afterRefundFor(outcome = "seller-returns-fiat")
        until("buyer verified") { b.status.value.afterRefundRuling == VerifiedAfterRefund("seller-returns-fiat", 1, BigInteger.valueOf(take)) }
        until("seller verified") { s.status.value.afterRefundRuling == VerifiedAfterRefund("seller-returns-fiat", 1, BigInteger.valueOf(take)) }
        assertNull(s.status.value.restitution)
        assertNull(b.status.value.restitution)
        // Round 2 overrules it: kept, also across the record, and a round-1 statement served again is never taken.
        afterRefundStatement = afterRefundFor(round = 2, outcome = "no-action")
        until("buyer round 2") { b.status.value.afterRefundRuling == VerifiedAfterRefund("no-action", 2, BigInteger.valueOf(take)) }
        until("buyer round kept") { buyer.record()!!.afterRefundRound == 2 }
        until("seller round 2") { s.status.value.afterRefundRuling == VerifiedAfterRefund("no-action", 2, BigInteger.valueOf(take)) }
        afterRefundStatement = afterRefundFor(outcome = "seller-sends-xmr")
        until("buyer gave up round 2") { b.status.value.afterRefundRuling == null }
        until("seller gave up round 2") { s.status.value.afterRefundRuling == null }
        assertNull(s.status.value.restitution)
        // A round-2 seller-sends-xmr: the buyer sees it verified, only the seller gets the form.
        afterRefundStatement = afterRefundFor(round = 2, outcome = "seller-sends-xmr")
        until("buyer sends") { b.status.value.afterRefundRuling == VerifiedAfterRefund("seller-sends-xmr", 2, BigInteger.valueOf(take)) }
        until("seller form") { s.status.value.restitution != null }
        assertEquals(VerifiedAfterRefund("seller-sends-xmr", 2, BigInteger.valueOf(take)), s.status.value.afterRefundRuling)
        assertNull(b.status.value.restitution)
        // None served any more: nothing verified is kept.
        afterRefundStatement = null
        until("buyer none") { b.status.value.afterRefundRuling == null }
        until("seller none") { s.status.value.afterRefundRuling == null && s.status.value.restitution == null }
    }

    @Test
    fun aPayFormTargetNoLongerThisSellersOwnAmountGoesAtOnceNotAtTheNextRead() = runBlocking {
        val buyer = Device(ChatRole.BUYER)
        val seller = Device(ChatRole.SELLER)
        val (_, s, _) = setUp(buyer, seller)
        state = "refunded"
        afterRefundStatement = afterRefundFor()
        until("target") { s.status.value.restitution != null }
        // The clock stands still: the statement is not asked again. The API's amount leaves this seller's own range, so
        // its accepted amount is gone, and the target verified for the old one goes with it.
        val reads = afterRefundReads[ChatRole.SELLER]?.get() ?: 0
        assertEquals(VerifiedAfterRefund("seller-sends-xmr", 1, BigInteger.valueOf(take)), s.status.value.afterRefundRuling)
        viewAmount = take + 1
        until("gone") { s.status.value.restitution == null }
        assertNull(s.status.value.afterRefundRuling)
        assertEquals(reads, afterRefundReads[ChatRole.SELLER]?.get() ?: 0)
    }

    // ── #44 review follow-ups: the untaken rebind's amount and tap, a committed party, a late deposit, the pay form ──

    /** [d]'s saved party state loses the others' ready, so its party never becomes ready in a later run. */
    private fun neverReadyAgain(d: Device) {
        val key = com.x2f.demo.core.escrow.PartyStateStore.KEY_PREFIX + ChatProtocolV2.channelFor(code, "escrow")
        val wire = Json.parseToJsonElement(d.vault.values.getValue(key)).jsonObject
        val received = wire.getValue("received").jsonObject
        assertNotNull(received["msig.ready:0"])
        d.vault.values[key] = canonicalJson(JsonObject(wire + ("received" to JsonObject(received - "msig.ready:0"))))
    }

    /** The party [run] runs (read only: what it last took from settle()). */
    private fun partyOf(run: TradeEscrowRun): com.x2f.demo.core.escrow.EscrowParty? {
        val f = TradeEscrowRun::class.java.getDeclaredField("channel").apply { isAccessible = true }
        return (f.get(run) as? EscrowPartyChannel)?.party
    }

    private fun releaseAt(amount: Long) = OutcomeRecord.of(
        Outcome(
            payoutsFor(PayoutFacts(SettlementKind.RELEASE, amount, "seller", escrowPlan(amount, "seller").first, buyerPayout, sellerRefund, fees.feeWallet, fees.payrollWallet))
                .map { Payout(it.address, BigInteger.valueOf(it.amountAtomic), it.bearsNetworkFee) },
            ChatRole.SELLER,
            ChatRole.BUYER,
        ),
    )

    /**
     * A rebind to [grown] as saved before the party took the rebound release (I8), over a buyer party that never becomes
     * ready again (the seller and the moderator are gone): no tick gets past the address check, so nothing takes the
     * prior or hands it back but the rebind's own paths. The API shows the grown amount. With [committed], the buyer's
     * party already signed the seller's release at the take amount.
     */
    private suspend fun untakenRebind(committed: Boolean): Pair<Device, TradeEscrowRun> {
        val (buyer, seller, _) = if (committed) committedCosign() else standingCosign()
        buyer.runtime.closeAll()
        seller.runtime.closeAll()
        lastMod!!.channel.stop()
        grow()
        val r = buyer.record()!!
        EscrowRunStore(buyer.vault).save(
            r.copy(
                intent = r.intent!!.copy(outcome = releaseAt(grown), done = false),
                sizeAtomic = grown.toString(),
                releasePrior = ReleasePriorRecord(take.toString(), r.intent.outcome!!),
                releaseBoundAtomic = grown.toString(),
                releaseRebound = true,
            ),
        )
        neverReadyAgain(buyer)
        return buyer to buyer.restart()
    }

    @Test
    fun anUntakenRebindShowsThePriorAmountAndTakesATapOnlyThereBindingTheReleaseBackToIt() = runBlocking {
        val (buyer, b) = untakenRebind(committed = false)
        until("an amount shows (${b.status.value})") { b.status.value.amountAtomic != null }
        delay(300)
        // Web emit(): this device's own accepted amount, the bound before the untaken rebind (A), never the API's (B).
        assertEquals(BigInteger.valueOf(take), b.status.value.amountAtomic)
        assertEquals(maxFiat, b.status.value.fiatCents)
        assertNotNull(buyer.record()!!.releasePrior) // still untaken
        // "I've paid" at B is refused: the party may still build the release at A.
        val atB = runCatching { b.act(EscrowRunAction.Paid(fiatCentsOf(BigInteger.valueOf(grown), rate))) }.exceptionOrNull()
        assertEquals("amount-changed", (atB as? EscrowRunRefused)?.reason)
        assertNull(buyer.record()!!.acceptedAtomic)
        assertEquals(grown.toString(), buyer.record()!!.releaseBoundAtomic)
        // The API shows A again: the tap there is taken, and it binds the release back to A.
        viewAmount = take
        b.act(EscrowRunAction.Paid(maxFiat))
        val r = buyer.record()!!
        assertEquals(take.toString(), r.acceptedAtomic)
        assertEquals(take.toString(), r.releaseBoundAtomic)
    }

    @Test
    fun aRebindThePartyRefusedHandsThePriorBackAtOnceNotAtSomeLaterTick() = runBlocking {
        val (buyer, b) = untakenRebind(committed = true)
        val prior = buyer.record()!!.releasePrior!!.outcome.toOutcome()!!
        until("the party refused the rebound release") { buyer.record()!!.releaseRebindRefused }
        // No tick of this run gets there (its party is never ready): only the refusal itself hands the prior back.
        until("the prior is back with the party") { partyOf(b)?.acceptedOutcome() == prior }
        assertNull(b.status.value.amountAtomic)
    }

    @Test
    fun afterARebindTheBuyersTapIsRefusedWhileItsPartyIsCommitted() = runBlocking {
        val (buyer, _, _) = committedCosign()
        buyer.runtime.closeAll()
        // As saved after a rebind the party took (no prior left); the party then signed the seller's release.
        EscrowRunStore(buyer.vault).save(buyer.record()!!.copy(releaseRebound = true))
        val b = buyer.restart()
        until("ready again") { b.status.value.escrowAddress != null }
        delay(300)
        val tap = runCatching { b.act(EscrowRunAction.Paid(maxFiat)) }.exceptionOrNull()
        assertEquals("amount-changed", (tap as? EscrowRunRefused)?.reason)
        assertNull(buyer.record()!!.acceptedAtomic)
    }

    @Test
    fun aClosedTradesRefusedRebindHandsThePriorBackFromTheTick() = runBlocking {
        val (buyer, _, _) = committedCosign()
        buyer.runtime.closeAll()
        // As saved after the party refused a rebound release; then the API shows the trade released (the release the
        // party signed is still open: the seller could not broadcast it).
        val r = buyer.record()!!
        val at = r.intent!!.outcome!!
        EscrowRunStore(buyer.vault).save(
            r.copy(
                intent = r.intent.copy(outcome = releaseAt(take + 1), done = false),
                releasePrior = ReleasePriorRecord(take.toString(), at),
                releaseRebound = true,
                releaseRebindRefused = true,
            ),
        )
        state = "released"
        settling = null
        val b = buyer.restart()
        until("ready again") { b.status.value.escrowAddress != null }
        // Web tick: a closed trade's tick goes on past afterClose, so the prior goes back to the party there too.
        until("the prior is back with the party") { partyOf(b)?.acceptedOutcome() == at.toOutcome() }
        assertNull(b.status.value.error)
    }

    @Test
    fun aDepositThatComesAfterTheCloseKeepsEveryStorePastTheThirtyDays() = runBlocking {
        val (seller, c) = closedByOthers() // legacy: settled without the device
        until("settled without the device") { c.run.status.value.phase == EscrowRunPhase.SETTLED_WITHOUT_DEVICE }
        until("closed seen") { seller.record()?.closedSeenAt != null }
        val seenAt = seller.record()!!.closedSeenAt!!
        // Coins sent to the escrow after the close (a late or mistaken deposit): it no longer reads empty.
        ledger.fund(BigInteger.valueOf(funds))
        ledger.mine(12)
        until("the late deposit read") { (c.run.status.value.receivedAtomic ?: BigInteger.ZERO).signum() > 0 }
        clock = seenAt + keepMs + 60_000
        delay(800)
        assertNotNull(seller.record())
        assertNotNull(LocalEscrowStore(seller.vault).readConfirmed(code))
        assertTrue(storesOf(seller).any { it.startsWith("escrow_party_v1_") })
        assertTrue(seller.engine.live.get() > 0)
    }

    @Test
    fun aPayFormTargetGoesWhenThisSellersAcceptedAmountMovesToAnotherInRangeAmount() = runBlocking {
        dealMaxFiat = fiatCentsOf(BigInteger.valueOf(grown), rate)
        val buyer = Device(ChatRole.BUYER)
        val seller = Device(ChatRole.SELLER)
        val (_, s, _) = setUp(buyer, seller)
        fund()
        grow(show = false)
        until("the seller's own size grew") { seller.record()!!.sizeAtomic == grown.toString() }
        state = "refunded"
        afterRefundStatement = afterRefundFor()
        until("target") { s.status.value.restitution != null }
        // Web emit(): the seller's status amount is its own accepted amount (the API's, within [take, its own size]).
        assertEquals(BigInteger.valueOf(take), s.status.value.amountAtomic)
        // Still within this seller's own range, but no longer the amount the statement was verified for: the form goes.
        assertEquals(VerifiedAfterRefund("seller-sends-xmr", 1, BigInteger.valueOf(take)), s.status.value.afterRefundRuling)
        viewAmount = grown
        until("gone") { s.status.value.restitution == null }
        assertEquals(BigInteger.valueOf(grown), s.status.value.amountAtomic)
        // The verified ruling was verified for the old amount too: it goes with it.
        assertNull(s.status.value.afterRefundRuling)
    }

    // ── runtime follow-ups: proof-only recheck, a forget the vault refuses, nothing shown before it is stored ──

    @Test
    fun aClosedTradesRecheckHandsNoPriorBackItOnlyReprovesTheClose() = runBlocking {
        val (buyer, _, _) = committedCosign()
        buyer.runtime.closeAll()
        // As aClosedTradesRefusedRebindHandsThePriorBackFromTheTick, but with an escrow-failed alarm still rechecked.
        val r = buyer.record()!!
        val at = r.intent!!.outcome!!
        EscrowRunStore(buyer.vault).save(
            r.copy(
                intent = r.intent.copy(outcome = releaseAt(take + 1), done = false),
                releasePrior = ReleasePriorRecord(take.toString(), at),
                releaseRebound = true,
                releaseRebindRefused = true,
                failed = "escrow-failed",
                settledRecheckFrom = clock,
            ),
        )
        state = "released"
        settling = null
        val b = buyer.restart()
        until("ready again") { b.status.value.escrowAddress != null }
        // The closed recheck ticks (afterClose ran: the close was seen), and nothing but the proof runs there.
        until("closed seen in the recheck") { buyer.record()!!.closedSeenAt != null }
        delay(600)
        assertEquals("escrow-failed", b.status.value.error)
        assertNotNull("the party runs (the check below is not vacuous)", partyOf(b))
        assertFalse("no prior handed back during a recheck", partyOf(b)?.acceptedOutcome() == at.toOutcome())
    }

    @Test
    fun aForgetTheVaultCutsShortKeepsTheConfirmedTradeAndItsRunRecordAndTheNextRunForgetsAgain() = runBlocking {
        val (seller, c) = closedByOthers() // legacy: settled without the device
        until("settled without the device") { c.run.status.value.phase == EscrowRunPhase.SETTLED_WITHOUT_DEVICE }
        until("closed seen") { seller.record()?.closedSeenAt != null }
        val seenAt = seller.record()!!.closedSeenAt!!
        // The vault fails on the confirmed trade's erase (the escrow record's, just before it, went through).
        seller.vault.throwOnErase = listOf(LocalEscrowStore.CONFIRMED_KEY_PREFIX)
        clock = seenAt + keepMs
        // The keep rules are met: the run stops (its wallet closes) and tries to forget the trade.
        until("the run stopped") { seller.engine.live.get() == 0 }
        delay(300)
        // Cut short: the confirmed trade and the run record stay (the trade still opens, with its own record).
        assertNotNull(LocalEscrowStore(seller.vault).readConfirmed(code))
        assertEquals(seenAt, seller.record()!!.closedSeenAt)
        assertNull(LocalEscrowStore(seller.vault).read(code))
        // The vault works again: the next run's keep rule forgets everything.
        seller.vault.throwOnErase = emptyList()
        seller.restart()
        until("every store gone (${storesOf(seller)})") { storesOf(seller).isEmpty() }
        assertNull(seller.record())
        assertNull(LocalEscrowStore(seller.vault).readConfirmed(code))
    }

    @Test
    fun aForgetCutShortAfterThePartyStateWentOnlyForgetsOnTheNextRunWhateverTheEngineDoes() = runBlocking {
        val (seller, c) = closedByOthers()
        until("settled without the device") { c.run.status.value.phase == EscrowRunPhase.SETTLED_WITHOUT_DEVICE }
        until("closed seen") { seller.record()?.closedSeenAt != null }
        val seenAt = seller.record()!!.closedSeenAt!!
        assertFalse("not marked before the keep rules are met", seller.record()!!.forgetting)
        // Cut short after the party and signals states (and the escrow record) went, at the confirmed trade's erase.
        seller.vault.throwOnErase = listOf(LocalEscrowStore.CONFIRMED_KEY_PREFIX)
        clock = seenAt + keepMs
        until("the run stopped") { seller.engine.live.get() == 0 }
        until("the party state gone") { storesOf(seller).none { it.startsWith(com.x2f.demo.core.escrow.PartyStateStore.KEY_PREFIX) } }
        delay(300)
        assertTrue("the marker was stored before the first erase", seller.record()!!.forgetting)
        assertNotNull(LocalEscrowStore(seller.vault).readConfirmed(code))
        assertTrue(storesOf(seller).none { it.startsWith(com.x2f.demo.core.escrow.SignalsStateStore.KEY_PREFIX) })
        // The next run: a native engine whose sync() throws, and a working vault.
        seller.vault.throwOnErase = emptyList()
        seller.engine.syncDown = true
        seller.engine.daemonDown = true
        val opens = seller.engine.opens.get()
        val transports = java.util.concurrent.CopyOnWriteArrayList<String>()
        seller.onOpen = { transports += it }
        val before = synchronized(posts) { posts.count { it.startsWith("seller ") } }
        val r = seller.restart()
        until("every store gone (${storesOf(seller)})") { storesOf(seller).isEmpty() }
        r.awaitStopped()
        delay(300)
        assertNull(seller.record())
        assertNull(LocalEscrowStore(seller.vault).readConfirmed(code))
        assertEquals("no party started (no wallet session)", opens, seller.engine.opens.get())
        assertTrue("no relay opened ($transports)", transports.isEmpty())
        assertEquals("no API call", before, synchronized(posts) { posts.count { it.startsWith("seller ") } })
        assertNull("the run did not fail", r.status.value.error)
    }

    @Test
    fun aRunRecordFromBeforeTheForgetMarkerStillDecodes() {
        val vault = Vault()
        val store = EscrowRunStore(vault)
        val rec = EscrowRunRecord(
            code = code, role = "seller", identitySeed = java.util.Base64.getEncoder().encodeToString(ByteArray(32) { 7 }),
            identityCreatedAt = 1L, sizeAtomic = take.toString(), fundedSeen = true, closedSeenAt = 5L,
        )
        store.save(rec)
        val key = EscrowRunStore.KEY_PREFIX + code
        val stored = Json.parseToJsonElement(vault.values.getValue(key)).jsonObject
        // As an older build wrote it: neither the forget marker nor chatPrepared.
        vault.values[key] = JsonObject(stored - "forgetting" - "chatPrepared").toString()
        assertFalse(vault.values.getValue(key).contains("forgetting"))
        val loaded = store.load(code, "seller")!!
        assertFalse(loaded.forgetting)
        assertFalse(loaded.chatPrepared)
        assertEquals(rec, loaded)
        // A marked record round-trips.
        store.save(rec.copy(forgetting = true))
        assertTrue(store.load(code, "seller")!!.forgetting)
    }

    @Test
    fun aVaultThatRefusesTheConfirmedTradesEraseKeepsItAndTheRunRecord() = runBlocking {
        val (seller, c) = closedByOthers()
        until("settled without the device") { c.run.status.value.phase == EscrowRunPhase.SETTLED_WITHOUT_DEVICE }
        until("closed seen") { seller.record()?.closedSeenAt != null }
        val seenAt = seller.record()!!.closedSeenAt!!
        // Only the confirmed trade's erase is refused (answers false): everything before it goes.
        seller.vault.keepOnErase = listOf(LocalEscrowStore.CONFIRMED_KEY_PREFIX)
        clock = seenAt + keepMs
        until("the run stopped") { seller.engine.live.get() == 0 }
        delay(300)
        assertNull("the escrow record, erased just before, went", LocalEscrowStore(seller.vault).read(code))
        assertNotNull(LocalEscrowStore(seller.vault).readConfirmed(code))
        assertTrue("the run record stays, marked", seller.record()!!.forgetting)
    }

    @Test
    fun doneShowsOnlyOnceTheRecordThatSaysSoIsStored() = runBlocking {
        val buyer = Device(ChatRole.BUYER)
        val seller = Device(ChatRole.SELLER)
        val (b, s, _) = setUp(buyer, seller)
        fund()
        val chain = mining()
        b.act(EscrowRunAction.ConfirmPayout(buyerPayout))
        b.act(EscrowRunAction.Paid(maxFiat))
        state = "paid"
        paidAt = iso
        until("seller fixed the amount") { seller.record()?.acceptedAtomic == take.toString() }
        // The buyer's save of its done release is held (a slow disk) until released below.
        val held = java.util.concurrent.CountDownLatch(1)
        val holding = java.util.concurrent.atomic.AtomicBoolean()
        val runKey = EscrowRunStore.KEY_PREFIX + code
        buyer.vault.beforeWrite = { k, v -> if (k == runKey && "\"done\":true" in v && holding.compareAndSet(false, true)) held.await(20, java.util.concurrent.TimeUnit.SECONDS) }
        s.act(EscrowRunAction.Release)
        settling = "release"
        state = "settling"
        try {
            until("the buyer's done is being saved", 30_000) { holding.get() }
            delay(600) // many ticks (40 ms) and their refreshes
            assertFalse("not DONE before it is stored", b.status.value.phase == EscrowRunPhase.DONE)
            assertFalse(buyer.record()!!.intent!!.done)
        } finally {
            held.countDown()
        }
        until("DONE once stored") { b.status.value.phase == EscrowRunPhase.DONE }
        assertTrue(buyer.record()!!.intent!!.done)
        chain.cancel()
    }

    @Test
    fun settledWithoutTheDeviceShowsOnlyOnceTheRecordThatSaysSoIsStored() = runBlocking {
        val held = java.util.concurrent.CountDownLatch(1)
        val holding = java.util.concurrent.atomic.AtomicBoolean()
        val runKey = EscrowRunStore.KEY_PREFIX + code
        // Legacy rule (no statement expected): the buyer that never tapped paid, the escrow swept to the seller.
        val (buyer, c) = closedByOthers(me = ChatRole.BUYER, prepare = { d ->
            d.vault.beforeWrite = { k, v ->
                if (k == runKey && "\"settledWithoutDevice\":true" in v && holding.compareAndSet(false, true)) held.await(20, java.util.concurrent.TimeUnit.SECONDS)
            }
        })
        try {
            until("settled without the device is being saved") { holding.get() }
            // A refresh outside the tick (the payout confirm shows its result at once) while that save is held.
            c.run.act(EscrowRunAction.ConfirmPayout(buyerPayout))
            delay(300)
            assertFalse("not shown before it is stored", c.run.status.value.phase == EscrowRunPhase.SETTLED_WITHOUT_DEVICE)
            assertFalse(buyer.record()!!.settledWithoutDevice)
        } finally {
            held.countDown()
        }
        until("shown once stored") { c.run.status.value.phase == EscrowRunPhase.SETTLED_WITHOUT_DEVICE }
        assertTrue(buyer.record()!!.settledWithoutDevice)
    }

    /** The party channel [run] runs (tests: to set its settle gate). */
    private fun channelOf(run: TradeEscrowRun): EscrowPartyChannel? {
        val f = TradeEscrowRun::class.java.getDeclaredField("channel").apply { isAccessible = true }
        return f.get(run) as? EscrowPartyChannel
    }

    @Test
    fun aForgetCutShortKeepsTheConfirmedTradeAndALaterForgetClearsEverything() = runBlocking {
        val vault = Vault()
        val store = LocalEscrowStore(vault)
        val trade = ConfirmedTradeRecord(code = code, role = "seller", ownAddress = sellerRefund, deal = ConfirmedDealRecord("seller", take.toString(), "USD", rate.toString(), maxFiat.toString()))
        store.putConfirmed(trade)
        vault.values[LocalEscrowStore.keyOf(code)] = "{}" // the escrow record (its content is not read here)
        // The second erase (the confirmed trade) fails: it stays, so the trade still opens and is forgotten again.
        vault.throwOnErase = listOf(LocalEscrowStore.CONFIRMED_KEY_PREFIX)
        assertTrue(runCatching { store.forget(code) }.exceptionOrNull() is com.x2f.demo.core.escrow.LocalEscrowException)
        assertNotNull(store.readConfirmed(code))
        assertFalse(vault.values.containsKey(LocalEscrowStore.keyOf(code)))
        // A later forget clears it (the escrow record already gone is no failure).
        vault.throwOnErase = emptyList()
        assertTrue(store.forget(code))
        assertNull(store.readConfirmed(code))
        // The first erase (the escrow record) fails: the confirmed trade was not touched.
        store.putConfirmed(trade)
        vault.values[LocalEscrowStore.keyOf(code)] = "{}"
        vault.throwOnErase = listOf(LocalEscrowStore.KEY_PREFIX)
        assertTrue(runCatching { store.forget(code) }.exceptionOrNull() is com.x2f.demo.core.escrow.LocalEscrowException)
        assertNotNull(store.readConfirmed(code))
        vault.throwOnErase = emptyList()
        assertTrue(store.forget(code))
        assertNull(store.readConfirmed(code))
        assertFalse(vault.values.containsKey(LocalEscrowStore.keyOf(code)))
    }

    @Test
    fun aSellerInAClosedTradesRecheckStillReadsTheAfterRefundStatement() = runBlocking {
        val buyer = Device(ChatRole.BUYER)
        val seller = Device(ChatRole.SELLER)
        setUp(buyer, seller)
        seller.runtime.closeAll()
        // An escrow-failed alarm still rechecked, on a refunded trade (web tick: loadAfterRefund runs for a closed view).
        EscrowRunStore(seller.vault).save(seller.record()!!.copy(failed = "escrow-failed", settledRecheckFrom = clock))
        state = "refunded"
        afterRefundStatement = afterRefundFor()
        val s = seller.restart()
        until("the statement was read in the recheck") { (afterRefundReads[ChatRole.SELLER]?.get() ?: 0) > 0 }
        until("target") { s.status.value.restitution != null }
        assertEquals(com.x2f.demo.core.state.Restitution(buyerPayout, BigInteger.valueOf(take)), s.status.value.restitution)
        assertEquals("escrow-failed", s.status.value.error)
    }

    @Test
    fun aRulingThePartyRefusedBecauseItCommittedMeanwhileGivesTheEarlierIntentBackAtOnce() = runBlocking {
        val (buyer, seller, b) = standingCosign()
        val earlier = buyer.record()!!.intent!!
        assertEquals("release", earlier.kind)
        seller.runtime.closeAll() // the seller is away while disputed: it never co-signs the ruling
        // The race (review M2): the ruling passes rulingTick's committedElsewhere() check, and its hand-off is held
        // before it reaches the party.
        val ch = channelOf(b)!!
        val open = kotlinx.coroutines.CompletableDeferred<Unit>()
        val holding = java.util.concurrent.atomic.AtomicBoolean()
        ch.settleGate = { o -> if (o.builder == ChatRole.MOD && holding.compareAndSet(false, true)) open.await() }
        state = "disputed"
        val escrow = b.status.value.escrowAddress!!
        ruling = signedRuling(escrow, "seller", disputePayouts(SettlementKind.DISPUTE_SELLER), modKey)
        advance(1_000)
        until("the ruling's hand-off is held") { holding.get() }
        val saved = buyer.record()!!.intent!!
        assertEquals("ruling", saved.kind)
        assertEquals(earlier.outcome, saved.prior?.outcome)
        // Meanwhile the seller releases at the standing amount, and the buyer's party signs it: committed.
        state = "secured"
        EscrowRunStore(seller.vault).save(seller.record()!!.copy(acceptedAtomic = take.toString(), paidSeen = true))
        val s = seller.restart()
        until("seller ready again") { s.status.value.escrowAddress != null }
        ledger.refuseSubmit = true // the release stays open
        s.act(EscrowRunAction.Release)
        until("the buyer's party committed to the seller's release", 30_000) { partyOf(b)?.committedBuilder() == ChatRole.SELLER }
        seller.runtime.closeAll()
        // The API then shows the trade closed: no later tick replaces the ruling intent; only the refusal gives it back.
        state = "released"
        settling = null
        delay(200)
        assertEquals("ruling", buyer.record()!!.intent!!.kind)
        open.complete(Unit)
        until("the earlier intent is back (${buyer.record()!!.intent})") { buyer.record()!!.intent?.let { it.kind == "release" && it.outcome == earlier.outcome } == true }
        assertNull(buyer.record()!!.intent!!.prior)
    }

    /**
     * The buyer's standing co-sign at the take amount (its party took release A, uncommitted), with a rebind to [grown]
     * (release B) as saved before its hand-off reached the party: the prior is A, the bound B. The API shows the take
     * amount, so no tick hands B over (cosignPolicy refuses it there) and nothing takes the prior: it stays untaken.
     */
    private suspend fun liveUntakenRebind(max: Long = grown): Triple<Device, Device, TradeEscrowRun> {
        val (buyer, seller, b) = standingCosign(max)
        val a = buyer.record()!!.intent!!.outcome!!
        assertEquals(a.toOutcome(), partyOf(b)?.acceptedOutcome())
        mutateRun(b) {
            it.copy(
                intent = it.intent!!.copy(outcome = releaseAt(grown), done = false),
                releasePrior = ReleasePriorRecord(take.toString(), a),
                releaseBoundAtomic = grown.toString(),
                releaseRebound = true,
            )
        }
        ticksOver(b) // nothing hands B over, the party keeps A
        val r = memoryOf(b)
        assertEquals(a, r.releasePrior?.outcome)
        assertFalse(r.releaseRebindRefused)
        assertEquals(a.toOutcome(), partyOf(b)?.acceptedOutcome())
        return Triple(buyer, seller, b)
    }

    /**
     * Mutant R2 (rebindRefused for any outcome): a ruling the party refused ("already signed" for the seller's release
     * it committed to) while a rebind is untaken gives the earlier intent back, and is never taken for a refused rebind:
     * only a seller-built, buyer-co-signed release is (web rebindRefused).
     */
    @Test
    fun aRefusedRulingWhileARebindIsUntakenIsNeverTakenForARefusedRebind() = bounded {
        val (buyer, seller, b) = liveUntakenRebind()
        val rebound = memoryOf(b).intent!!
        seller.runtime.closeAll() // away while disputed: it never co-signs the ruling
        val ch = channelOf(b)!!
        val open = kotlinx.coroutines.CompletableDeferred<Unit>()
        val holding = java.util.concurrent.atomic.AtomicBoolean()
        ch.settleGate = { o -> if (o.builder == ChatRole.MOD && holding.compareAndSet(false, true)) open.await() }
        state = "disputed"
        val escrow = b.status.value.escrowAddress!!
        ruling = signedRuling(escrow, "seller", disputePayouts(SettlementKind.DISPUTE_SELLER), modKey)
        advance(1_000)
        until("the ruling's hand-off is held") { holding.get() }
        val saved = buyer.record()!!
        assertEquals("ruling", saved.intent!!.kind)
        assertEquals(rebound.outcome, saved.intent.prior?.outcome)
        assertNotNull(saved.releasePrior)
        assertFalse(saved.releaseRebindRefused)
        // Meanwhile the seller releases at the take amount and the buyer's party (holding A) signs it: committed.
        state = "secured"
        EscrowRunStore(seller.vault).save(seller.record()!!.copy(acceptedAtomic = take.toString(), paidSeen = true))
        val s = seller.restart()
        until("seller ready again") { s.status.value.escrowAddress != null }
        ledger.refuseSubmit = true // the release stays open
        s.act(EscrowRunAction.Release)
        until("the buyer's party committed to the seller's release", 25_000) { partyOf(b)?.committedBuilder() == ChatRole.SELLER }
        seller.runtime.closeAll()
        state = "released"
        settling = null
        open.complete(Unit)
        until("the rebound intent is back (${buyer.record()!!.intent})") { buyer.record()!!.intent?.let { it.kind == "release" && it.outcome == rebound.outcome } == true }
        ticksOver(b) // the closed ticks after it
        val r = buyer.record()!!
        assertFalse("a refused ruling is not a refused rebind", r.releaseRebindRefused)
        assertEquals(take.toString(), r.releasePrior?.boundAtomic)
        assertFalse(memoryOf(b).releaseRebindRefused)
    }

    /**
     * Mutant B8 (two rebinds at once): the party takes the rebound release B after this tick's priorTaken() and before
     * its mayRebindUp(). With the prior still set the tick binds nothing more (one rebind at a time); the next tick drops
     * the prior and only then moves the bound on to C.
     */
    @Test
    fun aRebindThePartyTookMidTickIsNotReboundAgainUntilItsPriorIsDropped() = bounded {
        val c = 3 * take
        val (_, _, b) = liveUntakenRebind(max = c)
        val a = memoryOf(b).releasePrior!!.outcome
        val rebound = memoryOf(b).intent!!.outcome!!
        ledger.fund(BigInteger.valueOf(escrowPlan(c, "seller").first - funds))
        ledger.mine(12)
        until("this device's size grew to C") { memoryOf(b).sizeAtomic == c.toString() }
        val entries = java.util.concurrent.atomic.AtomicInteger()
        val inWindow = kotlinx.coroutines.CompletableDeferred<Unit>()
        val go = kotlinx.coroutines.CompletableDeferred<Unit>()
        val next = kotlinx.coroutines.CompletableDeferred<EscrowRunRecord>()
        b.rebindGate = { amount ->
            if (amount == BigInteger.valueOf(c)) {
                when (entries.incrementAndGet()) {
                    1 -> {
                        inWindow.complete(Unit)
                        go.await()
                    }
                    2 -> next.complete(memoryOf(b))
                }
            }
        }
        viewAmount = c
        inWindow.await()
        // In the window: priorTaken() already ran (the party held A), and now the party takes B.
        assertEquals(a, memoryOf(b).releasePrior?.outcome)
        channelOf(b)!!.settle(rebound.toOutcome()!!)
        assertEquals(rebound.toOutcome(), partyOf(b)?.acceptedOutcome())
        go.complete(Unit)
        // The next tick, at the same point (after its own priorTaken() dropped the prior): still bound to B.
        val r = next.await()
        assertEquals("no second rebind in the tick the prior was still set", grown.toString(), r.releaseBoundAtomic)
        assertEquals(rebound, r.intent?.outcome)
        b.rebindGate = null
        // Then that tick moves the bound on to C, and the party takes it.
        until("rebound to C") { memoryOf(b).releaseBoundAtomic == c.toString() }
        until("the party took C (prior dropped)") { memoryOf(b).releasePrior == null }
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

    // ── the seller's refund after the time to pay (SellerRefundRuntime.kt, web act build-refund / signal) ──

    /** The signal types the moderator's socket on the signals channel has opened so far (drained into [into]). */
    private fun drainSignals(sock: Relay.Socket, into: MutableList<String>) {
        val ch = ChatProtocolV2.channelFor(code, "signals")
        while (true) {
            val f = sock.inbox.tryReceive().getOrNull() ?: break
            try {
                into += EscrowEnvelopeV1.open(f, modId, ChatRole.MOD, participants(), ch, com.x2f.demo.core.crypto.ChatReplayGuard(ch)).type
            } catch (_: Exception) {
            }
        }
    }

    private suspend fun refusalOf(block: suspend () -> Unit): String? = try {
        block()
        null
    } catch (e: EscrowRunRefused) {
        e.reason
    }

    @Test
    fun theSellersRefundIsSignalledAndBuiltOnlyForTheirCancelAndPaysOnlyTheirRefundAddress() = runBlocking {
        val modSignals = relay.open(ChatProtocolV2.channelFor(code, "signals"), ChatRole.MOD)
        val buyer = Device(ChatRole.BUYER)
        val seller = Device(ChatRole.SELLER)
        val (b, s, _) = setUp(buyer, seller)
        // The attested time to pay is on the status once verified (the refund timer check reads it).
        assertEquals(60, s.status.value.attestedPayWindowMin)
        fund()
        mining()
        assertEquals("not-seller", refusalOf { b.act(EscrowRunAction.BuildRefund) })
        assertEquals("use-paid-action", refusalOf { s.act(EscrowRunAction.Signal(com.x2f.demo.core.escrow.SignalType.PAID)) })
        assertEquals("wrong-party", refusalOf { s.act(EscrowRunAction.Signal(com.x2f.demo.core.escrow.SignalType.CANCEL)) })
        assertEquals("wrong-party", refusalOf { b.act(EscrowRunAction.Signal(com.x2f.demo.core.escrow.SignalType.REFUND_REQUEST)) })
        // Secured: no refund is recorded, whatever the tap.
        assertEquals("wrong-state", refusalOf { s.act(EscrowRunAction.BuildRefund) })
        assertNull(seller.record()?.intent)
        // Another settlement in progress is not the seller's cancel either.
        state = "settling"
        settling = "release"
        assertEquals("wrong-state", refusalOf { s.act(EscrowRunAction.BuildRefund) })
        assertTrue(seller.record()?.intent?.kind != "auto-refund")
        state = "secured"
        settling = null
        val seen = mutableListOf<String>()
        s.act(EscrowRunAction.Signal(com.x2f.demo.core.escrow.SignalType.REFUND_REQUEST))
        until("the moderator got trade.refund-request") { drainSignals(modSignals, seen); "trade.refund-request" in seen }
        s.act(EscrowRunAction.Signal(com.x2f.demo.core.escrow.SignalType.EXTEND))
        until("the moderator got trade.extend") { drainSignals(modSignals, seen); "trade.extend" in seen }
        // The API took the cancel: settling as auto-refund. The tap is recorded (saved) as this user's.
        state = "settling"
        settling = "auto-refund"
        s.act(EscrowRunAction.BuildRefund)
        val i = seller.record()!!.intent!!
        assertEquals("auto-refund", i.kind)
        assertFalse(i.auto)
        assertEquals("auto-refund", s.status.value.intentKind)
        until("the refund set is worked out") { seller.record()?.intent?.outcome != null }
        val o = seller.record()!!.intent!!.outcome!!.toOutcome()!!
        assertEquals(ChatRole.SELLER, o.builder)
        assertEquals(ChatRole.MOD, o.cosigner)
        assertTrue(o.to.isNotEmpty())
        assertTrue(o.to.all { it.address == sellerRefund })
        // The buyer never builds or co-signs the seller's refund on its own.
        assertTrue(buyer.record()?.intent?.kind != "auto-refund")
    }

    init {
        assertNotNull(modKey)
    }
}

/**
 * The staging session with its address as a real checksummed mainnet standard address. The staging fake's address
 * ("4" + base58 of a hash, pinned byte for byte by tools/party-vectors) has no valid Keccak checksum, and
 * EscrowAddressCheck refuses it; every party here maps it the same way, so the three still agree. The ledger is one
 * shared chain whatever the address, so funding is unchanged.
 */
private fun withRealAddress(s: MultisigSession): MultisigSession =
    object : MultisigSession by s, com.x2f.demo.core.escrow.MultisigChainProofs by (s as com.x2f.demo.core.escrow.MultisigChainProofs) {
        override suspend fun address(): String = realAddressFor(s.address())
    }

/** Tag 18, a spend and a view key hashed from [staging], and the Keccak checksum: a valid mainnet standard address. */
internal fun realAddressFor(staging: String): String {
    fun h(domain: String) = MessageDigest.getInstance("SHA-256").digest("$domain|$staging".toByteArray())
    val body = byteArrayOf(18) + h("x2f:test:spend") + h("x2f:test:view")
    return com.x2f.demo.core.escrow.MoneroBase58.encode(body + com.x2f.demo.core.crypto.moneroAddressChecksum(body))
}
