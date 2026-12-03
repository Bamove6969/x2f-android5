package com.x2f.demo.core.escrow

import com.x2f.demo.core.crypto.ChatIdentity
import com.x2f.demo.core.crypto.ChatParticipants
import com.x2f.demo.core.crypto.ChatProtocolException
import com.x2f.demo.core.crypto.ChatProtocolV2
import com.x2f.demo.core.crypto.ChatReplayGuard
import com.x2f.demo.core.crypto.ChatRole
import com.x2f.demo.core.crypto.ChatSodium
import com.x2f.demo.core.crypto.EscrowEnvelopeV1
import com.x2f.demo.core.crypto.PayloadValue
import com.x2f.demo.core.crypto.hex
import com.x2f.demo.core.security.canonicalJson
import com.x2f.demo.core.security.requireJsonTextDepth
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive

/*
 * The escrow multisig party, setup half, ported step for step from Bamove6969/X2F origin/main
 * packages/escrow/src/party.ts `runParty` (on channelFor(code, 'escrow'), apps/web/src/escrow/runtime.ts):
 *
 *   msig.prepare:0  {hex}                    every party's round-1 message, at start
 *   msig.make:1     {hex, echo}              once both peers' prepares are in: session.make(peer hexes)
 *   msig.kex:n      {hex, echo}  (2..12)     each further exchange round until the wallet is ready
 *   msig.addr:0     {address, prev, echo}    the address of the finished wallet, and the last round's key
 *   msig.ready:0    {address}                "I checked all three addresses": sent once both peers' msig.addr
 *                                            name this party's own address
 *
 * Each message goes to both peers in ONE envelope and echoes the BLAKE2b-256 digests (canonical
 * `{key, payload}`) of the previous step's messages from the other two, so a peer that sends different
 * content to different parties is caught (`equivocation`) before anyone advances; a second, different copy
 * of a setup message from one peer is `equivocation` too. A peer's msig.addr with another address is
 * `address-mismatch` (fatal, before msig.ready). ready() resolves once both peers confirmed this party's
 * own address with msig.ready; a confirmation of another address rejects it (`address-mismatch`) but the
 * party lives on. The escrow address is ONLY ever the one this device's own wallet session returned
 * ([DerivedEscrowAddress]); peers' addresses are compared, never adopted.
 *
 * Every frame is opened first (signature, participants, recipient slot, replay guard: core/crypto
 * EscrowEnvelopeV1) and its payload checked against the exact schema for its key and SIGNED sender
 * ([PartySchema.wellFormed]); anything else is ignored with a reason, never fatal. State is saved before
 * anything is acted on or sent (a frame's seq before it leaves). Unanswered messages are resent on the
 * timer (backing off up to resendMaxMs, reset by progress) and on a reconnect, re-sealed with a new seq.
 *
 * The moderator is the third signer of the 2-of-3: it runs this same setup (the moderation service), so
 * no trader alone can spend, and either trader can settle with the moderator after a ruling.
 *
 * NOT ported (the release half of party.ts): settle(), the release keys' processing, spend.info /
 * spend.ack / spend.claim beyond their verdicts before any release, funds(), the moderator's imports.
 * Their messages get the web's verdict for a party with no release: `not-current-release`,
 * `spend-info-not-mod`, `duplicate` (a trader that sent no spend.info); a moderator-role EscrowParty
 * ignores spend.info / spend.claim (`spend-not-supported`) where the web's moderator would import them.
 *
 * Saves and verdicts are byte for byte the web's for the same inputs (party-vectors.json traces, every
 * role). One deliberate difference only: the stored state must name this party's own channel in its guard.
 */

/** party.ts PartyError codes (the setup ones). */
class PartyError(val code: String, detail: String? = null) : Exception(if (detail != null) "$code: $detail" else code) {
    companion object {
        const val EQUIVOCATION = "equivocation"
        const val ADDRESS_MISMATCH = "address-mismatch"
        const val BAD_STATE = "bad-state"
        const val STOPPED = "stopped"
    }
}

/** One peer message as received: its payload (without `key`) and digestOf(key, payload). */
data class PartyReceived(val payload: JsonObject, val digest: String)

/**
 * party.ts `PartyState` (setup only: `release` is always null). Mutable, owned by one [EscrowParty]. Its
 * wire form ([toWire]) is canonicalJson of the web's object; it holds the wallet's keys, so it is stored
 * only through [PartyStateStore] (KeystoreVault). [toString] shows no keys, payloads or address.
 */
class PartyState internal constructor(
    var session: SavedMultisigSession,
    val channel: String,
    var guardSeen: Map<ChatRole, Long>,
    var seq: Long,
    var step: String,
    var address: String?,
    val sent: LinkedHashMap<String, JsonObject>,
    val received: LinkedHashMap<String, LinkedHashMap<ChatRole, PartyReceived>>,
) {
    fun toWire(): String = canonicalJson(
        JsonObject(
            mapOf(
                "v" to JsonPrimitive(1),
                "session" to JsonObject(mapOf("v" to JsonPrimitive(session.v), "keys" to JsonPrimitive(session.keys), "cache" to JsonPrimitive(session.cache))),
                "guard" to JsonObject(mapOf("trade" to JsonPrimitive(channel), "seen" to JsonObject(guardSeen.entries.associate { (r, n) -> r.wire to JsonPrimitive(n) }))),
                "seq" to JsonPrimitive(seq),
                "step" to JsonPrimitive(step),
                "address" to (address?.let { JsonPrimitive(it) } ?: JsonNull),
                "sent" to JsonObject(sent),
                "received" to JsonObject(
                    received.mapValues { (_, slot) ->
                        JsonObject(slot.entries.associate { (r, x) -> r.wire to JsonObject(mapOf("payload" to x.payload, "digest" to JsonPrimitive(x.digest))) })
                    },
                ),
                "release" to JsonNull,
            ),
        ),
    )

    override fun toString(): String = "PartyState(channel=$channel, seq=$seq, step=$step, addressed=${address != null})"

    companion object {
        private val STATE_KEYS = setOf("v", "session", "guard", "seq", "step", "address", "sent", "received", "release")
        private val DIGEST = Regex("^[0-9a-f]{64}$")

        /**
         * The inverse of [toWire]; [IllegalArgumentException] for anything [toWire] cannot write, a state with
         * a release (Android never makes one), or a guard for another channel than [channel].
         */
        fun fromWire(text: String, channel: String): PartyState {
            requireJsonTextDepth(text) // stored text: never parsed past CANONICAL_JSON_MAX_DEPTH
            val o = Json.parseToJsonElement(text) as? JsonObject ?: throw IllegalArgumentException("party state: shape")
            require(o.keys == STATE_KEYS) { "party state: keys" }
            require(int(o["v"]) == 1L) { "party state: version" }
            require(o["release"] is JsonNull) { "party state: a release" }
            val s = o["session"] as? JsonObject ?: throw IllegalArgumentException("party state: session")
            require(s.keys == setOf("v", "keys", "cache") && int(s["v"]) == 1L) { "party state: session shape" }
            val session = SavedMultisigSession(1, str(s["keys"]), str(s["cache"]))
            val g = o["guard"] as? JsonObject ?: throw IllegalArgumentException("party state: guard")
            require(g.keys == setOf("trade", "seen") && str(g["trade"]) == channel) { "party state: guard" }
            val seenObj = g["seen"] as? JsonObject ?: throw IllegalArgumentException("party state: seen")
            val seen = seenObj.entries.associate { (k, v) -> (ChatRole.of(k) ?: throw IllegalArgumentException("party state: seen role")) to int(v) }
            val step = str(o["step"])
            require(step == PartySchema.PREPARE || step == PartySchema.MAKE || PartySchema.kexRound(step) != null) { "party state: step" }
            val address = when (val a = o["address"]) {
                is JsonNull -> null
                else -> str(a)
            }
            val sentObj = o["sent"] as? JsonObject ?: throw IllegalArgumentException("party state: sent")
            val sent = LinkedHashMap<String, JsonObject>()
            for ((k, v) in sentObj) sent[k] = stringsPayload(v)
            val recObj = o["received"] as? JsonObject ?: throw IllegalArgumentException("party state: received")
            val received = LinkedHashMap<String, LinkedHashMap<ChatRole, PartyReceived>>()
            for ((k, v) in recObj) {
                val slotObj = v as? JsonObject ?: throw IllegalArgumentException("party state: slot")
                val slot = LinkedHashMap<ChatRole, PartyReceived>()
                for ((r, x) in slotObj) {
                    val role = ChatRole.of(r) ?: throw IllegalArgumentException("party state: slot role")
                    val xo = x as? JsonObject ?: throw IllegalArgumentException("party state: received entry")
                    require(xo.keys == setOf("payload", "digest")) { "party state: received entry keys" }
                    val digest = str(xo["digest"])
                    require(DIGEST.matches(digest)) { "party state: digest" }
                    slot[role] = PartyReceived(stringsPayload(xo["payload"]), digest)
                }
                received[k] = slot
            }
            val state = PartyState(session, channel, seen, int(o["seq"]), step, address, sent, received)
            require(state.toWire() == text) { "party state: not canonical" }
            return state
        }

        private fun str(e: JsonElement?): String =
            (e as? JsonPrimitive)?.takeIf { it.isString }?.content ?: throw IllegalArgumentException("party state: string")

        private fun int(e: JsonElement?): Long {
            val p = (e as? JsonPrimitive)?.takeIf { !it.isString } ?: throw IllegalArgumentException("party state: number")
            return ChatProtocolV2.seqOf(p) ?: throw IllegalArgumentException("party state: whole number")
        }

        /** A payload as the party keeps them: strings, or objects of strings (echo). */
        private fun stringsPayload(e: JsonElement?): JsonObject {
            val o = e as? JsonObject ?: throw IllegalArgumentException("party state: payload")
            for (v in o.values) {
                when (v) {
                    is JsonPrimitive -> str(v)
                    is JsonObject -> v.values.forEach { str(it) }
                    else -> throw IllegalArgumentException("party state: payload value")
                }
            }
            return o
        }
    }
}

/** party.ts message keys and `wellFormed`, over decoded payloads. */
object PartySchema {
    const val PREPARE = "msig.prepare:0"
    const val MAKE = "msig.make:1"
    const val ADDR = "msig.addr:0"
    const val READY = "msig.ready:0"
    const val SPEND_INFO = "spend.info:0"
    const val SPEND_ACK = "spend.ack:0"
    const val SPEND_CLAIM = "spend.claim:0"
    const val MAX_KEX_ROUND = 12
    private const val MAX_ATTEMPT = 20
    private val KEX = Regex("^msig\\.kex:([0-9]{1,2})$")
    private val RELEASE_KEY = Regex("^(state\\.export|release\\.txset|release\\.done):([0-9a-f]{16})\\.([0-9]{1,2})$")
    private val KEY_HEX = Regex("^[0-9a-f]{64}$")
    private val TX_KEY = Regex("^(?:[0-9a-f]{64}){1,17}$")

    /** The round of a `msig.kex:n` key (n as JS Number() reads it, so `05` is 5), or null. */
    fun kexRound(key: String): Int? = KEX.matchEntire(key)?.groupValues?.get(1)?.toInt()

    fun isSetupKey(key: String): Boolean = key == PREPARE || key == MAKE || key == ADDR || key == READY || KEX.matches(key)

    fun isReleaseKey(key: String): Boolean = RELEASE_KEY.matches(key)

    private fun str(v: PayloadValue?): String? = (v as? PayloadValue.Str)?.value

    private fun exactStrings(o: PayloadValue.Obj, keys: Set<String>): Boolean =
        o.fields.keys.size == keys.size && keys.all { o.fields[it] is PayloadValue.Str }

    /**
     * Only known keys with exactly the fields they need, all strings (echo: exactly the two other roles,
     * strings). Anything else is ignored, never fatal.
     */
    fun wellFormed(p: PayloadValue.Obj, from: ChatRole): Boolean {
        val key = str(p["key"]) ?: return false
        fun echoOk(): Boolean {
            val e = p["echo"] as? PayloadValue.Obj ?: return false
            return exactStrings(e, ChatRole.entries.filter { it != from }.map { it.wire }.toSet())
        }
        val n = p.fields.size
        kexRound(key)?.let { r -> return r in 2..MAX_KEX_ROUND && n == 3 && p["hex"] is PayloadValue.Str && echoOk() }
        return when (key) {
            PREPARE -> exactStrings(p, setOf("key", "hex"))
            MAKE -> n == 3 && p["hex"] is PayloadValue.Str && echoOk()
            ADDR -> n == 4 && p["address"] is PayloadValue.Str && p["prev"] is PayloadValue.Str && echoOk()
            READY -> exactStrings(p, setOf("key", "address"))
            SPEND_INFO -> from != ChatRole.MOD && exactStrings(p, setOf("key", "hex", "txHash", "txKey")) &&
                KEY_HEX.matches(str(p["txHash"])!!) && (str(p["txKey"]) == "" || TX_KEY.matches(str(p["txKey"])!!))
            SPEND_ACK -> from == ChatRole.MOD && exactStrings(p, setOf("key"))
            SPEND_CLAIM -> from != ChatRole.MOD && exactStrings(p, setOf("key"))
            else -> {
                val m = RELEASE_KEY.matchEntire(key) ?: return false
                val (kind, _, attempt) = m.destructured
                if (attempt.toInt() > MAX_ATTEMPT) return false
                when (kind) {
                    "state.export" -> exactStrings(p, setOf("key", "hex"))
                    "release.txset" -> exactStrings(p, setOf("key", "txSet"))
                    else -> attempt == "0" && exactStrings(p, setOf("key", "txHash"))
                }
            }
        }
    }

    /** digestOf: BLAKE2b-256 of canonicalJson({key, payload}), hex. */
    fun digestOf(key: String, payload: JsonObject): String =
        ChatSodium.blake2b(32, canonicalJson(JsonObject(mapOf("key" to JsonPrimitive(key), "payload" to payload))).toByteArray(Charsets.UTF_8)).hex()
}

/**
 * The escrow address this device's OWN wallet session derived and both peers confirmed (ready()). Only
 * [EscrowParty] can make one, so nothing built from a peer's message or an API field can pass for it.
 */
class DerivedEscrowAddress internal constructor(val channel: String, val role: ChatRole, val address: String) {
    override fun toString(): String = "DerivedEscrowAddress(channel=$channel, role=${role.wire})"
}

/** What the party tells its owner. Calls run inside the party's step. */
interface PartyListener {
    /** An envelope or message that was ignored, with the web's reason (a ProtocolError code, `malformed`, ...). */
    fun onIgnored(reason: String) {}

    /** ready() resolved: both peers confirmed this party's own address. */
    fun onReady(address: DerivedEscrowAddress) {}

    /** ready() rejected, with the error's code (once; ready() never settles twice). */
    fun onReadyRefused(code: String) {}
}

/** party.ts `PartyStore`, over [PartyState.toWire] text. [save] returns only once the text is durable. */
interface PartyStore {
    suspend fun load(): String?

    suspend fun save(wire: String)
}

/**
 * runParty's setup, deterministic and single-threaded: the caller runs one entry point at a time
 * ([EscrowPartyChannel] does, under a mutex). Any error inside a step that the web treats as fatal stops
 * the party for good ([failure]; the transport is closed, ready() rejects); later steps do nothing.
 */
class EscrowParty internal constructor(
    val role: ChatRole,
    /** channelFor(code, 'escrow'), never the trade code. */
    val channel: String,
    private val me: ChatIdentity,
    /** The ATTESTED participants (VerifiedAttestation.participants), never the API's. */
    private val participants: ChatParticipants,
    private val engine: EscrowWalletEngine,
    private val store: PartyStore,
    private val sendFrame: (JsonObject) -> Unit,
    private val closeTransport: () -> Unit,
    private val listener: PartyListener,
    private val resendMs: Long,
    private val resendMaxMs: Long,
    /** Wall-clock ms (the web's Date.now). */
    private val clock: () -> Long,
    /** Test seam (golden vectors): the envelopes' randomness. */
    private val random: (Int) -> ByteArray,
) {
    constructor(
        role: ChatRole,
        channel: String,
        me: ChatIdentity,
        participants: ChatParticipants,
        engine: EscrowWalletEngine,
        store: PartyStore,
        sendFrame: (JsonObject) -> Unit,
        closeTransport: () -> Unit,
        listener: PartyListener = object : PartyListener {},
        resendMs: Long = 3000,
        resendMaxMs: Long = 60_000,
        clock: () -> Long = System::currentTimeMillis,
    ) : this(role, channel, me, participants, engine, store, sendFrame, closeTransport, listener, resendMs, resendMaxMs, clock, ChatSodium::randomBytes)

    init {
        require(ChatProtocolV2.isValidTrade(channel)) { "party: invalid channel" }
        require(me.signPublic == participants[role].signPublic && me.boxPublic == participants[role].boxPublic) { "party: identity is not this role's" }
        participants.assertDistinct()
        require(resendMs > 0 && resendMaxMs >= resendMs) { "party: bad resend interval" }
    }

    private val peers: List<ChatRole> = ChatRole.entries.filter { it != role }
    private lateinit var state: PartyState
    private lateinit var session: MultisigSession
    private lateinit var guard: ChatReplayGuard

    /** The fatal error that stopped the party, or null while it runs. */
    var failure: Exception? = null
        private set
    private var stopped = false

    private var isReady = false
    private var readySettled = false
    private var readyEvent: (() -> Unit)? = null
    private var readyResends = 0
    private var checkedResends = 0
    private var mismatchLogged = false
    private var resendDelay = resendMs
    private var nextResendAt = 0L
    private var lastResend = 0L

    /** The address both peers confirmed (ready() resolved), or null. */
    var readyAddress: DerivedEscrowAddress? = null
        private set

    /** The saved state's wire form (tests, diagnostics); null before start. */
    fun stateWire(): String? = if (this::state.isInitialized) state.toWire() else null

    // ── steps ─────────────────────────────────────────────────────────

    private suspend fun run(fn: suspend () -> Unit) {
        if (stopped || failure != null) return
        try {
            fn()
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            fail(e)
        } finally {
            // ready() settles asynchronously in the web (a promise): after the step's own events.
            readyEvent?.let { readyEvent = null; it() }
            // A failed party never steps again: release its wallet now (the native one holds keys in memory).
            if (failure != null) closeSessionAfterFailure()
        }
    }

    /**
     * A failed party never steps again, so its wallet session is closed at once (the native one holds its keys in
     * memory), even if the step was cancelled meanwhile. A close that fails is ignored, as in [stop].
     */
    private suspend fun closeSessionAfterFailure() {
        if (!this::session.isInitialized) return
        withContext(NonCancellable) {
            try {
                session.close()
            } catch (_: Exception) {
            }
        }
    }

    private fun fail(e: Exception) {
        if (failure != null) return
        failure = e
        readyReject(codeOf(e))
        closeTransport()
    }

    private fun readyResolve(a: DerivedEscrowAddress) {
        if (readySettled) return
        readySettled = true
        readyAddress = a
        readyEvent = { listener.onReady(a) }
    }

    private fun readyReject(code: String) {
        if (readySettled) return
        readySettled = true
        readyEvent = { listener.onReadyRefused(code) }
    }

    /** Start (or resume from the store) and send what peers may be waiting for. */
    suspend fun start() = run {
        val saved = store.load()
        if (saved != null) {
            state = try {
                PartyState.fromWire(saved, channel)
            } catch (_: IllegalArgumentException) { // SerializationException included
                throw LocalEscrowException(LocalEscrowException.BAD_RECORD)
            }
            session = engine.resumeMultisigSession(state.session)
            guard = ChatReplayGuard(channel, state.guardSeen)
        } else {
            session = engine.createMultisigSession()
            guard = ChatReplayGuard(channel)
            val saved0 = session.save()
            val hex = session.prepare()
            state = PartyState(
                session = saved0,
                channel = channel,
                guardSeen = guard.seen,
                seq = 0,
                step = PartySchema.PREPARE,
                address = null,
                sent = linkedMapOf(PartySchema.PREPARE to JsonObject(mapOf("hex" to JsonPrimitive(hex)))),
                received = LinkedHashMap(),
            )
            persist()
        }
        resend()
        nextResendAt = clock() + resendDelay
        advance()
    }

    /** The timer (every resendMs): resend with backoff when due, then advance. */
    suspend fun tick() = run {
        if (clock() >= nextResendAt) {
            resend()
            nextResendAt = clock() + resendDelay
            resendDelay = minOf(resendDelay * 2, resendMaxMs)
        }
        advance()
    }

    /** Frames may have been lost (a reconnect, the relay's queue-full): resend, at most once per resendMs. */
    suspend fun reconnected() {
        if (stopped || failure != null || !this::state.isInitialized) return
        if (clock() - lastResend >= resendMs) run { resend() }
    }

    /** The transport ended for good: the party stops (the web's loop fails with the transport's error). */
    suspend fun transportEnded(cause: Exception) = run { throw cause }

    /**
     * stop(): no more steps; ready() rejects with `stopped` if it had not settled. Then, as party.ts stop()'s
     * `session?.close().catch(() => undefined)`, the wallet session is closed (idempotent: a party that failed
     * closed it already).
     */
    suspend fun stop() {
        if (stopped) return
        stopped = true
        if (failure == null) {
            failure = PartyError(PartyError.STOPPED)
            readyReject(PartyError.STOPPED)
            readyEvent?.let { readyEvent = null; it() }
        }
        closeTransport()
        if (this::session.isInitialized) {
            try {
                session.close()
            } catch (e: CancellationException) {
                throw e
            } catch (_: Exception) {
            }
        }
    }

    /** One frame from the relay (untrusted parsed JSON). */
    suspend fun onFrame(raw: JsonElement) = run { onMessage(raw) }

    // ── internals (party.ts, same names) ──────────────────────────────

    private fun checked(): Boolean = state.sent[PartySchema.READY] != null

    private fun ignored(reason: String) = listener.onIgnored(reason)

    private suspend fun saveState() = store.save(state.toWire())

    private suspend fun persist() {
        state.session = session.save()
        state.guardSeen = guard.seen
        saveState()
    }

    private suspend fun send(key: String, to: List<ChatRole>) {
        val payload = state.sent[key] ?: return
        if (to.isEmpty()) return
        state.seq += 1
        saveState() // the seq is stored before the envelope leaves
        val body = LinkedHashMap<String, PayloadValue>()
        body["key"] = PayloadValue.Str(key)
        for ((k, v) in payload) body[k] = toPayload(v)
        sendFrame(EscrowEnvelopeV1.sealWith(channel, role, state.seq, key.substringBefore(':'), PayloadValue.Obj(body), to, me, participants, random))
    }

    private fun prevKeyOf(key: String): String {
        if (key == PartySchema.MAKE) return PartySchema.PREPARE
        if (key == PartySchema.ADDR) return state.step
        val n = key.substringAfter(':').toInt()
        return if (n == 2) PartySchema.MAKE else "msig.kex:${n - 1}"
    }

    private fun pastSetup(p: ChatRole): Boolean =
        state.received.any { (k, slot) -> !PartySchema.isSetupKey(k) && slot[p] != null }

    private suspend fun resend() {
        lastResend = clock()
        if (state.address == null) {
            if (state.step != PartySchema.PREPARE) send(prevKeyOf(state.step), peers)
            send(state.step, peers)
        } else if (!isReady && checkedResends < 20) {
            if (checked()) checkedResends += 1
            send(state.step, peers)
            send(PartySchema.ADDR, peers)
            send(PartySchema.READY, peers)
        } else if (readyResends < 5) {
            readyResends += 1
            send(PartySchema.READY, peers.filter { !pastSetup(it) })
        }
        // spend.info / release resends: never on Android (no release).
    }

    private fun progressed() {
        resendDelay = resendMs
        nextResendAt = clock() + resendMs
    }

    private fun str(o: JsonObject, k: String): String? = (o[k] as? JsonPrimitive)?.takeIf { it.isString }?.content

    /** A peer's step message must echo what it got from me and from the third party. */
    private fun checkEcho(key: String, from: ChatRole, payload: JsonObject) {
        if (key == PartySchema.PREPARE) return
        val prevKey = prevKeyOf(key)
        if (key == PartySchema.ADDR && str(payload, "prev") != prevKey) throw PartyError(PartyError.EQUIVOCATION, "${from.wire} finished setup at another step")
        val echo = payload["echo"] as JsonObject
        val mine = state.sent[prevKey]
        if (mine == null || str(echo, role.wire) != PartySchema.digestOf(prevKey, mine)) throw PartyError(PartyError.EQUIVOCATION, "${from.wire} saw a different message from me")
        val third = peers.first { it != from }
        val theirs = state.received[prevKey]?.get(third)
        if (theirs == null || str(echo, third.wire) != theirs.digest) throw PartyError(PartyError.EQUIVOCATION, "${third.wire} sent different messages to ${from.wire} and me")
    }

    private fun echoFor(prevKey: String): JsonObject =
        JsonObject(peers.associate { p -> p.wire to JsonPrimitive(state.received[prevKey]?.get(p)?.digest ?: "") })

    private fun peerHex(key: String): List<String> = peers.map { p -> str(state.received.getValue(key).getValue(p).payload, "hex") ?: "undefined" }

    /** A session that refuses to make the multisig or give an address stops the party with bad-state. */
    private suspend fun <T> shaped(step: suspend () -> T): T = try {
        step()
    } catch (e: EscrowEngineException) {
        if (e.code != EscrowEngineException.DAEMON_UNAVAILABLE) throw PartyError(PartyError.BAD_STATE, "multisig refused: ${e.message.orEmpty().take(120)}")
        throw e
    }

    private suspend fun advanceSetup() {
        while (state.address == null) {
            val key = state.step
            val got = state.received[key]
            if (got == null || peers.any { got[it] == null }) return
            for (p in peers) checkEcho(key, p, got.getValue(p).payload)
            val echo = echoFor(key)
            val next: String
            val out: JsonObject
            if (key == PartySchema.PREPARE) {
                next = PartySchema.MAKE
                out = JsonObject(mapOf("hex" to JsonPrimitive(shaped { session.make(peerHex(PartySchema.PREPARE)) }), "echo" to echo))
            } else {
                val r = session.exchange(peerHex(key))
                if (r.ready) {
                    val address = shaped { session.address() }
                    state.address = address
                    next = PartySchema.ADDR
                    out = JsonObject(mapOf("address" to JsonPrimitive(address), "prev" to JsonPrimitive(key), "echo" to echo))
                } else {
                    val n = PartySchema.kexRound(key)?.plus(1) ?: 2
                    if (n > PartySchema.MAX_KEX_ROUND) throw PartyError(PartyError.BAD_STATE, "multisig setup did not converge")
                    next = "msig.kex:$n"
                    out = JsonObject(mapOf("hex" to JsonPrimitive(r.hex), "echo" to echo))
                }
            }
            state.sent[next] = out
            if (next != PartySchema.ADDR) state.step = next
            persist()
            send(next, peers)
        }
        checkAddresses()
    }

    /** Check all three addresses, confirm, and become ready once both peers have confirmed. */
    private suspend fun checkAddresses() {
        val got = state.received[PartySchema.ADDR]
        val address = state.address
        if (isReady || address == null || got == null || peers.any { got[it] == null }) return
        if (!checked()) {
            for (p in peers) {
                val payload = got.getValue(p).payload
                checkEcho(PartySchema.ADDR, p, payload)
                if (str(payload, "address") != address) throw PartyError(PartyError.ADDRESS_MISMATCH, "${p.wire} reports another escrow address")
            }
            state.sent[PartySchema.READY] = JsonObject(mapOf("address" to JsonPrimitive(address)))
            saveState()
            send(PartySchema.READY, peers)
        }
        val confirmed = state.received[PartySchema.READY]
        if (confirmed == null || peers.any { confirmed[it] == null }) return
        for (p in peers) {
            if (str(confirmed.getValue(p).payload, "address") != address) {
                // This party checked the addresses itself and can still settle with the honest peer: a wrong
                // confirmation only means "don't fund". ready() fails, the party lives on.
                if (!mismatchLogged) ignored("ready-mismatch")
                mismatchLogged = true
                readyReject(PartyError.ADDRESS_MISMATCH)
                return
            }
        }
        isReady = true
        readyResolve(DerivedEscrowAddress(channel, role, address))
    }

    private suspend fun advance() {
        try {
            if (state.address == null) advanceSetup() else checkAddresses()
        } catch (e: EscrowEngineException) {
            // A slow or unreachable daemon is retried on the next tick; nothing was saved or sent in between.
            if (e.code == EscrowEngineException.DAEMON_UNAVAILABLE) {
                ignored(EscrowEngineException.DAEMON_UNAVAILABLE)
                return
            }
            throw e
        }
    }

    /** Accept a peer message once per (sender, key); during setup a different copy is fatal. */
    private suspend fun onMessage(raw: JsonElement) {
        val opened = try {
            EscrowEnvelopeV1.open(raw, me, role, participants, channel, guard)
        } catch (e: ChatProtocolException) {
            if (e.code == "type-error") throw e // the web's TypeError, not a ProtocolError: fatal there too
            ignored(e.code)
            return
        }
        val from = opened.from // the signed sender, never the raw frame's field
        val p = opened.payload as? PayloadValue.Obj
        if (p == null || !PartySchema.wellFormed(p, from) || (p["key"] as PayloadValue.Str).value.substringBefore(':') != opened.type) {
            ignored("malformed")
            return
        }
        val key = (p["key"] as PayloadValue.Str).value
        val payload = JsonObject(p.fields.filterKeys { it != "key" }.mapValues { (_, v) -> toJson(v) })
        // Once this party has checked the addresses, setup is over for it: only peers' READY still counts.
        if (PartySchema.isSetupKey(key) && key != PartySchema.READY && state.address != null && checked()) {
            readyResends = 0
            checkedResends = 0
            nextResendAt = 0
            ignored("setup-after-ready")
            return
        }
        if (key == PartySchema.SPEND_INFO || key == PartySchema.SPEND_ACK || key == PartySchema.SPEND_CLAIM) {
            when {
                // A trader that sent no spend.info (Android never does: no release) takes no ack.
                key == PartySchema.SPEND_ACK -> ignored("duplicate")
                role != ChatRole.MOD -> ignored("spend-info-not-mod")
                else -> ignored("spend-not-supported")
            }
            return
        }
        if (!PartySchema.isSetupKey(key)) {
            ignored("not-current-release") // no release on Android
            return
        }
        val digest = PartySchema.digestOf(key, payload)
        val slot = state.received.getOrPut(key) { LinkedHashMap() }
        val seen = slot[from]
        if (seen != null) {
            if (seen.digest != digest && !checked()) throw PartyError(PartyError.EQUIVOCATION, "${from.wire} sent two versions of $key")
            ignored("duplicate")
            return
        }
        slot[from] = PartyReceived(payload, digest)
        state.guardSeen = guard.seen
        saveState() // saved before acting on it
        progressed()
        advance()
    }

    private fun toPayload(v: JsonElement): PayloadValue = when (v) {
        is JsonObject -> PayloadValue.Obj(LinkedHashMap(v.mapValues { (_, x) -> toPayload(x) }))
        is JsonPrimitive -> PayloadValue.Str(v.content)
        else -> error("party payloads hold strings and objects of strings")
    }

    private fun toJson(v: PayloadValue): JsonElement = when (v) {
        is PayloadValue.Str -> JsonPrimitive(v.value)
        is PayloadValue.Obj -> JsonObject(v.fields.mapValues { (_, x) -> toJson(x) })
        else -> error("well-formed payloads hold strings and objects of strings")
    }

    companion object {
        fun codeOf(e: Exception): String = when (e) {
            is PartyError -> e.code
            is EscrowEngineException -> e.code
            is LocalEscrowException -> e.code
            is ChatProtocolException -> e.code
            is NativeMoneroException -> e.code
            else -> "error"
        }
    }
}
