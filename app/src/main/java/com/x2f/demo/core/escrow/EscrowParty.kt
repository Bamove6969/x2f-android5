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
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Deferred
import kotlinx.coroutines.TimeoutCancellationException
import kotlinx.coroutines.withTimeout
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import java.math.BigInteger

/*
 * The escrow multisig party, ported step for step from Bamove6969/X2F origin/main
 * packages/escrow/src/party.ts `runParty` (on channelFor(code, 'escrow'), apps/web/src/escrow/runtime.ts).
 *
 * SETUP
 *   msig.prepare:0  {hex}                    every party's round-1 message, at start
 *   msig.make:1     {hex, echo}              once both peers' prepares are in: session.make(peer hexes)
 *   msig.kex:n      {hex, echo}  (2..12)     each further exchange round until the wallet is ready
 *   msig.addr:0     {address, prev, echo}    the address of the finished wallet, and the last round's key
 *   msig.ready:0    {address}                "I checked all three addresses": sent once both peers' msig.addr
 *                                            name this party's own address
 *
 * Each setup message goes to both peers in ONE envelope and echoes the BLAKE2b-256 digests (canonical
 * `{key, payload}`) of the previous step's messages from the other two, so a peer that sends different
 * content to different parties is caught (`equivocation`) before anyone advances; a second, different copy
 * of a setup message from one peer is `equivocation` too (until this party checked the addresses). A peer's
 * msig.addr with another address is `address-mismatch` (fatal, before msig.ready). ready() resolves once
 * both peers confirmed this party's own address; a confirmation of another address rejects it
 * (`address-mismatch`) but the party lives on. The escrow address is ONLY ever the one this device's own
 * wallet session returned ([DerivedEscrowAddress]); peers' addresses are compared, never adopted.
 *
 * SETTLEMENT ([settle] an [Outcome]: who builds, who co-signs, what the tx pays; only once this party
 * checked the addresses itself). Keys carry the outcome's tag (its digest's first 16 hex) and the attempt:
 *   state.export:<tag>.<n>   {hex}      both sides' fresh multisig info (signing nonces), saved with the
 *                                       wallet before it leaves, sent to the counterpart only
 *   release.txset:<tag>.<n>  {txSet}    the builder's set, built once the escrow holds exactly what the
 *                                       outcome pays, all unlocked; saved before it leaves, never rebuilt
 *   release.done:<tag>.0     {txHash}   the co-signer's report that it signed and broadcast the set
 * The co-signer checks the set against the outcome before committing to it (checkRelease), signs exactly
 * that set (signRelease: saved), broadcasts (submit; resubmitted until the tx is in a block, or the escrow is
 * seen emptied by another tx: `settled-elsewhere`). The builder takes a DONE only once its own wallet sees
 * the escrow spent by that tx in a block and its saved tx key proves the tx pays the outcome. A refused or
 * failed attempt starts the next one with fresh exports (at most 20); a set wallet2 can never build gives up
 * at once (`unbuildable`). Nonces are never reused on another message (R26): after a restart the same
 * export, set or signed tx is resent or resubmitted, never new ones. A later release (late funds, `after` =
 * the tx that last emptied the escrow) is moderator-built and checked against this party's own history.
 *
 *   spend.info:0   {hex, txHash, txKey}  a trader whose release the moderator took no part in sends its
 *                                        post-release multisig info to the moderator (resent until acked)
 *   spend.claim:0  {}                    instead, when that info is too big for one message
 *   spend.ack:0    {}                    the moderator's ack (it imports each sender's info once)
 *
 * WHAT IS PAID is decided outside this class: [settle] takes the outcome as given, exactly as the web's
 * runParty does. The gate in front of it (apps/web/src/escrow/policy.ts cosignPolicy: the payouts worked
 * out on this device, a ruling verified against modSigningPublic, payout only to the pinned address) is
 * [EscrowSettlePolicy]; nothing here reads an API field.
 *
 * Every frame is opened first (signature, participants, recipient slot, replay guard: core/crypto
 * EscrowEnvelopeV1) and its payload checked against the exact schema for its key and SIGNED sender
 * ([PartySchema.wellFormed]); anything else is ignored with a reason, never fatal. State is saved before
 * anything is acted on or sent (a frame's seq before it leaves). Unanswered messages are resent on the
 * timer (backing off up to resendMaxMs, reset by progress) and on a reconnect, re-sealed with a new seq.
 * Daemon reads and submit are bounded ([daemonTimeoutMs]): one that does not answer is
 * `daemon-unavailable`, retried on the next tick, never fatal.
 *
 * Saves, frames and verdicts are byte for byte the web's for the same inputs (party-vectors.json traces,
 * every role, setup and settlement over the staging ledger). One deliberate difference only: the stored
 * state must name this party's own channel in its guard, and is parsed strictly (bad-record otherwise).
 */

/** party.ts PartyError codes. */
class PartyError(val code: String, detail: String? = null) : Exception(if (detail != null) "$code: $detail" else code) {
    companion object {
        const val EQUIVOCATION = "equivocation"
        const val ADDRESS_MISMATCH = "address-mismatch"
        const val BAD_OUTCOME = "bad-outcome"
        const val BAD_STATE = "bad-state"
        const val STOPPED = "stopped"
        const val SETTLED_ELSEWHERE = "settled-elsewhere"
        const val UNBUILDABLE = "unbuildable"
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
    const val MAX_ATTEMPT = 20
    private val KEX = Regex("^msig\\.kex:([0-9]{1,2})$")
    private val RELEASE_KEY = Regex("^(state\\.export|release\\.txset|release\\.done):([0-9a-f]{16})\\.([0-9]{1,2})$")
    private val KEY_HEX = Regex("^[0-9a-f]{64}$")
    private val TX_KEY = Regex("^(?:[0-9a-f]{64}){1,17}$")

    /** The round of a `msig.kex:n` key (n as JS Number() reads it, so `05` is 5), or null. */
    fun kexRound(key: String): Int? = KEX.matchEntire(key)?.groupValues?.get(1)?.toInt()

    fun isSetupKey(key: String): Boolean = key == PREPARE || key == MAKE || key == ADDR || key == READY || KEX.matches(key)

    fun isReleaseKey(key: String): Boolean = RELEASE_KEY.matches(key)

    /** RELEASE_KEY's groups (kind, tag, attempt), or null. */
    fun releaseKeyParts(key: String): Triple<String, String, String>? =
        RELEASE_KEY.matchEntire(key)?.groupValues?.let { Triple(it[1], it[2], it[3]) }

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

/** party.ts peerRelease(): what this party has heard from a peer about settling (read only, never acted on). */
data class PeerRelease(val current: Boolean, val elsewhere: HeardElsewhere?)

/** The latest release message a peer sent for another outcome than the current release (in memory only). */
data class HeardElsewhere(val tag: String, val txSet: Boolean, val at: Long)

/**
 * runParty, deterministic and single-threaded: the caller runs one entry point at a time
 * ([EscrowPartyChannel] does, under a mutex). Any error inside a step that the web treats as fatal stops
 * the party for good ([failure]; the transport is closed, ready() and settle() reject); later steps do
 * nothing. The read calls ([funds], [spendInfo], [landed], ...) answer after the transport ended too, as the
 * web's do, but not after a [PartyError] or [stop].
 *
 * The wallet session follows the same rule (review M1): a [PartyError] failure closes it at once (no read
 * may use it again); any other failure (the transport ended for good, a failed save, a daemon or engine
 * error) keeps it open for those reads, and only [stop] closes it. So the owner must always [stop] a party
 * it started, failed or not (the room does on teardown).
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
    /**
     * party.ts daemonTimeoutMs: DAEMON_TIMEOUT_MS + 5 s. It does not bound the native engine's create/open: that waits
     * for the wallet thread ignoring cancellation, up to NATIVE_CLOSE_WAIT_MS (20 s) for the create/open and, when it
     * fails or its caller was cancelled, up to 20 s more for the close of that wallet, so a cancelled start() can take
     * up to 40 s behind a wallet2 call that hangs (a native session's close() waits up to 20 s the same way).
     */
    private val daemonTimeoutMs: Long = 20_000,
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

    /**
     * Android (N5): the saved session may be opened from its keys alone (an empty cache). Only for a trade restored
     * from a backup whose fresh round restoredForRun applied (EscrowRunRecord.restoredKeysOnly); anything else with an
     * empty cache is `bad-saved-session` (fail closed: a cache that went missing could have held used nonces).
     */
    @Volatile var keysOnlyResume: Boolean = false

    init {
        require(ChatProtocolV2.isValidTrade(channel)) { "party: invalid channel" }
        require(me.signPublic == participants[role].signPublic && me.boxPublic == participants[role].boxPublic) { "party: identity is not this role's" }
        participants.assertDistinct()
        require(resendMs > 0 && resendMaxMs >= resendMs) { "party: bad resend interval" }
        require(daemonTimeoutMs > 0) { "party: bad daemon timeout" }
    }

    private val peers: List<ChatRole> = ChatRole.entries.filter { it != role }
    private lateinit var state: PartyState
    private lateinit var session: MultisigSession
    private lateinit var guard: ChatReplayGuard

    /** The fatal error that stopped the party, or null while it runs. */
    var failure: Exception? = null
        private set
    private var stopped = false

    /**
     * Set at once by [requestStop] (the channel's stop(), before it waits for the step in progress): like the
     * web's synchronous `stopped`, no queued step, settle() or read runs after it, although [stop] itself (the
     * party's failure with `stopped`) waits for that step.
     */
    @Volatile
    private var stopRequested = false

    private var isReady = false
    private var readySettled = false
    private var readyEvent: (() -> Unit)? = null
    private var readyResends = 0
    private var checkedResends = 0
    private var mismatchLogged = false
    private var resendDelay = resendMs
    private var nextResendAt = 0L
    private var lastResend = 0L

    private var settleOutcome: Outcome? = null
    private var settleWaiter: CompletableDeferred<String?>? = null

    /** The co-signer's export this process already imported before building (re-verify gap (b)), by message key. */
    private var importedEarly: String? = null
    private val heardElsewhere = HashMap<ChatRole, HeardElsewhere>()

    /** Moderator: when each sender's last spend.info import was tried (in memory; review M2). */
    private val importTried = HashMap<ChatRole, Long>()

    /** The address both peers confirmed (ready() resolved), or null. */
    var readyAddress: DerivedEscrowAddress? = null
        private set

    /** The saved state's wire form (tests, diagnostics); null before start. */
    fun stateWire(): String? = if (this::state.isInitialized) state.toWire() else null

    // ── steps ─────────────────────────────────────────────────────────

    private suspend fun run(fn: suspend () -> Unit) {
        if (stopped || stopRequested || failure != null) return
        try {
            fn()
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            fail(e)
        } finally {
            // ready() settles asynchronously in the web (a promise): after the step's own events.
            readyEvent?.let { readyEvent = null; it() }
            // A party that failed with a PartyError never steps or reads again: release its wallet now (the
            // native one holds keys in memory). Any other failure keeps it for the reads readable() still
            // allows (a transport that ended: funds(), landed(), keyPays()); stop() closes it then.
            if (failure is PartyError) closeSessionAfterFailure()
        }
    }

    /**
     * A party failed with a [PartyError] never steps or reads again, so its wallet session is closed at once (the
     * native one holds its keys in memory), even if the step was cancelled meanwhile. A close that fails is
     * ignored, as in [stop].
     */
    private suspend fun closeSessionAfterFailure() {
        if (!this::session.isInitialized) return
        withContext(NonCancellable) {
            try {
                // Bounded, as in [stop]. A native session's close waits for the wallet thread at most
                // NATIVE_CLOSE_WAIT_MS of real time and leaves the close queued there, so a call that hangs wallet2
                // (it cannot be interrupted) never holds this mutex past that bound.
                withTimeoutOrNull(daemonTimeoutMs) { session.close() }
            } catch (_: Exception) {
            }
        }
    }

    private fun fail(e: Exception) {
        if (failure != null) return
        failure = e
        readyReject(codeOf(e))
        settleWaiter?.completeExceptionally(e)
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
            session = engine.resumeMultisigSession(state.session, keysOnlyAllowed = keysOnlyResume)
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

    /** The web's synchronous `stopped = true`: from now on no step, settle() or read runs. [stop] still follows. */
    fun requestStop() {
        stopRequested = true
    }

    /**
     * stop(): no more steps; ready() and settle() reject with `stopped` if they had not settled. Then, as party.ts
     * stop()'s `session?.close().catch(() => undefined)`, the wallet session is closed (idempotent: a party that
     * failed closed it already), bounded by daemonTimeoutMs.
     */
    suspend fun stop() {
        if (stopped) return
        stopped = true
        if (failure == null) {
            val e = PartyError(PartyError.STOPPED)
            failure = e
            readyReject(PartyError.STOPPED)
            settleWaiter?.completeExceptionally(e)
            readyEvent?.let { readyEvent = null; it() }
        }
        closeTransport()
        if (this::session.isInitialized) {
            try {
                // Bounded: a close that never returns must not hold the channel's mutex (and stop()) forever.
                withTimeoutOrNull(daemonTimeoutMs) { session.close() }
            } catch (e: CancellationException) {
                throw e
            } catch (_: Exception) {
            }
        }
    }

    /** One frame from the relay (untrusted parsed JSON). */
    suspend fun onFrame(raw: JsonElement) = run { onMessage(raw) }

    /**
     * party.ts settle(): settle the escrow by [o] once it is funded and fully unlocked. The result completes
     * with the tx hash for the co-signer, null for the builder (once its own wallet saw the tx land) and for
     * a role that takes no part in [o]; it fails with the web's errors (`bad-outcome` for a refused or
     * replaced outcome, `unbuildable`, `settled-elsewhere`, the party's failure). A later call with another
     * outcome replaces this one (the earlier result fails) unless this party already committed to a set.
     * Never call it with an outcome [EscrowSettlePolicy] did not allow.
     */
    suspend fun settle(o: Outcome): Deferred<String?> {
        if (o.to.isEmpty() || o.builder == o.cosigner) return CompletableDeferred<String?>().also { it.completeExceptionally(PartyError(PartyError.BAD_OUTCOME)) }
        if (o.after != null && (o.builder != ChatRole.MOD || !ReleaseMath.TX_HASH.matches(o.after))) {
            return CompletableDeferred<String?>().also { it.completeExceptionally(PartyError(PartyError.BAD_OUTCOME, "a later release is moderator-built and names the earlier tx")) }
        }
        if (role != o.builder && role != o.cosigner) return CompletableDeferred<String?>().also { it.complete(null) } // not CompletableDeferred(null): that is the (parent: Job?) overload, never completed
        failure?.let { f -> return CompletableDeferred<String?>().also { it.completeExceptionally(f) } }
        if (stopRequested) return CompletableDeferred<String?>().also { it.completeExceptionally(PartyError(PartyError.STOPPED)) }
        // Before start() there is no state to settle from: refused, and the party lives on (as readable()).
        if (!this::state.isInitialized) return CompletableDeferred<String?>().also { it.completeExceptionally(PartyError(PartyError.BAD_STATE, "not started")) }
        val mine = CompletableDeferred<String?>()
        run {
            val rel = state.release
            val why: String? = try {
                outcomeRefusal(o)
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                mine.completeExceptionally(e) // a daemon that cannot answer now: nothing saved or sent
                return@run
            }
            if (why != null) {
                mine.completeExceptionally(PartyError(PartyError.BAD_OUTCOME, why)) // the earlier settle() keeps going
                return@run
            }
            val switching = rel != null && rel.outcome != o.digest() && o.after == null
            if (switching && rel!!.committed == true) {
                mine.completeExceptionally(PartyError(PartyError.BAD_OUTCOME, "already signed for another outcome"))
                return@run
            }
            settleWaiter?.completeExceptionally(PartyError(PartyError.BAD_OUTCOME, "replaced by a later settle()"))
            settleWaiter = mine
            settleOutcome = o
            advance()
        }
        return mine
    }

    // ── reads (party.ts PartyHandle; in the work queue, no peer needed) ──

    private fun readable() {
        if (stopped || stopRequested) throw PartyError(PartyError.STOPPED)
        val f = failure
        if (f != null && (f is PartyError || !this::session.isInitialized)) throw f
        if (!this::state.isInitialized) throw PartyError(PartyError.BAD_STATE, "not started")
    }

    /** party.ts funds(): the escrow's balance and incoming payments (moderator: claims, own txs, proofs). */
    suspend fun funds(): Funds {
        readable()
        val (balance, unlocked) = daemonSync()
        val incoming = session.incoming()
        val proofs = session as? MultisigChainProofs
        val chainHeight = proofs?.chainHeight()
        var outgoing = proofs?.outgoing()
        if (role != ChatRole.MOD) return Funds(balance, unlocked, incoming, chainHeight, outgoing)
        val claims = (state.claims ?: emptyList()).toList()
        if (outgoing != null) outgoing = shownOutgoing(outgoing)
        val ownTxs = allReleases().filter { it.txHash != null && (it.phase == ReleasePhase.SIGNED || it.phase == ReleasePhase.DONE || it.phase == ReleasePhase.SUPERSEDED) }.map { it.txHash!! }
        val spendProofs = (state.received[PartySchema.SPEND_INFO] ?: emptyMap()).map { (from, r) ->
            SpendProof(from, str(r.payload, "txHash") ?: "", str(r.payload, "txKey") ?: "")
        }
        return Funds(balance, unlocked, incoming, chainHeight, outgoing, claims, ownTxs, spendProofs)
    }

    /** party.ts spendInfo(): this party's post-release multisig info, once its release is done (`bad-state` before). */
    suspend fun spendInfo(): String {
        readable()
        state.sent[PartySchema.SPEND_INFO]?.let { return str(it, "hex") ?: "" }
        val owed = spendInfoRelease() ?: throw PartyError(PartyError.BAD_STATE, "no release of this party is done")
        return exportSpendInfo(owed)
    }

    /** party.ts importSpendInfo(): a peer's post-release info into this wallet (the moderator's side). */
    suspend fun importSpendInfo(info: String) {
        readable()
        importRefusal(info)?.let { throw it }
        importSpendInfoNow(info)
    }

    /** party.ts landed(): chain proof (this wallet and daemon only) that [o] landed: its tx hash, or null. */
    suspend fun landed(o: Outcome): String? {
        readable()
        return landedNow(o)
    }

    /** party.ts proveSweep(). */
    suspend fun proveSweep(txHash: String, txKey: String, minimums: List<Payout>): Boolean {
        readable()
        val proofs = session as? MultisigChainProofs ?: return false
        if (minimums.isEmpty()) return false
        val r = bounded("prove tx") { proofs.proveTx(txHash, txKey, minimums.map { it.address }) }
        if (r == null || !r.inBlock || !r.spendsEscrow || r.received.size != minimums.size) return false
        val fee = if (r.feeAtomic > ReleaseMath.MAX_NETWORK_FEE) ReleaseMath.MAX_NETWORK_FEE else r.feeAtomic
        val shares = ReleaseMath.networkFeeShares(if (fee.signum() < 0) BigInteger.ZERO else fee, ReleaseMath.feeBearers(minimums))
        return minimums.indices.all { i -> r.received[i] + shares[i] >= minimums[i].amountAtomic }
    }

    /** party.ts keyPays(): true / false, or null for 'unavailable'. */
    suspend fun keyPays(txHash: String, txKey: String, to: List<Payout>): Boolean? {
        readable()
        if (!ReleaseMath.TX_KEY.matches(txKey)) return false
        val pays = keyPaysNow(txHash, txKey, to, null) ?: return null
        if (!pays) return false
        return daemonTxSeen(txHash)
    }

    /** party.ts txHeight(). */
    suspend fun txHeight(txHash: String): Long? {
        readable()
        val proofs = session as? MultisigChainProofs ?: return null
        if (!ReleaseMath.TX_HASH.matches(txHash)) return null
        return bounded("tx lookup") { proofs.txHeight(txHash) }
    }

    /** party.ts keyReceived(): what each address received and the fee (UNCAPPED), null, or [TxKeyPaysUnavailable]. */
    suspend fun keyReceived(txHash: String, txKey: String, addresses: List<String>): TxKeyPaysResult {
        readable()
        val proofs = session as? MultisigChainProofs ?: return TxKeyPaysNone
        if (!ReleaseMath.TX_HASH.matches(txHash) || !ReleaseMath.TX_KEY.matches(txKey)) return TxKeyPaysNone
        if (addresses.isEmpty() || addresses.any { it.isEmpty() }) return TxKeyPaysNone
        val r = bounded("check tx key") { proofs.txKeyPays(txHash, txKey, addresses) }
        if (r !is TxKeyPaysFound) return r
        if (r.payment.inPool || r.payment.received.size != addresses.size) return TxKeyPaysNone
        return if (daemonTxSeen(txHash)) r else TxKeyPaysNone
    }

    /** party.ts txKeyOf(): the secret key of a tx this party signed for this escrow, or null. */
    suspend fun txKeyOf(txHash: String): String? {
        readable()
        if (!ReleaseMath.TX_HASH.matches(txHash)) return null
        val rel = allReleases().firstOrNull { it.txHash == txHash && (it.phase == ReleasePhase.SIGNED || it.phase == ReleasePhase.DONE || it.phase == ReleasePhase.SUPERSEDED) } ?: return null
        val key = rel.txKey ?: (session as? MultisigChainProofs)?.let { p -> bounded("tx key") { p.txKey(txHash) } }
        return key?.takeIf { ReleaseMath.TX_KEY.matches(it) }
    }

    /** party.ts builderOf(). */
    fun builderOf(txHash: String): ChatRole? {
        if (!this::state.isInitialized) return null
        val r = allReleases().firstOrNull { it.txHash == txHash && (it.phase == ReleasePhase.SIGNED || it.phase == ReleasePhase.DONE || it.phase == ReleasePhase.SUPERSEDED) } ?: return null
        return if (r.builder) role else r.counterpart
    }

    /** party.ts settleSent(). */
    fun settleSent(o: Outcome): Boolean {
        val rel = (if (this::state.isInitialized) state.release else null) ?: return false
        if (rel.outcome != o.digest()) return false
        if (rel.phase == ReleasePhase.DONE) return true
        return rel.builder && rel.phase == ReleasePhase.BUILT && state.received[doneKey(rel)]?.get(rel.counterpart) != null
    }

    /** party.ts acceptedOutcome(). */
    fun acceptedOutcome(): Outcome? = settleOutcome

    /** party.ts peerRelease(). */
    fun peerRelease(from: ChatRole): PeerRelease {
        val rel = if (this::state.isInitialized) state.release else null
        val tag = rel?.let { ":${tagOf(it.outcome)}." }
        val current = tag != null && state.received.any { (k, slot) -> PartySchema.isReleaseKey(k) && k.contains(tag) && slot[from] != null }
        return PeerRelease(current, heardElsewhere[from])
    }

    /** party.ts currentRelease(). */
    fun currentRelease(): CurrentRelease? {
        val rel = (if (this::state.isInitialized) state.release else null) ?: return null
        return CurrentRelease(tagOf(rel.outcome), rel.counterpart, rel.committed == true)
    }

    /** party.ts committedBuilder(). */
    fun committedBuilder(): ChatRole? {
        val rel = (if (this::state.isInitialized) state.release else null) ?: return null
        if (rel.committed != true) return null
        return if (rel.builder) role else rel.counterpart
    }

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

    /** Daemon lookups are bounded: one that never answers is `daemon-unavailable` (reads and submit only, R26). */
    private suspend fun <T> bounded(what: String, call: suspend () -> T): T = try {
        withTimeout(daemonTimeoutMs) { call() }
    } catch (e: TimeoutCancellationException) {
        throw EscrowEngineException(EscrowEngineException.DAEMON_UNAVAILABLE, "$what: no answer in $daemonTimeoutMs ms")
    }

    private suspend fun daemonSync(): EscrowBalance = bounded("sync") { session.sync() }
    private suspend fun daemonTxStatus(h: String): TxStatus = bounded("tx lookup") { session.txStatus(h) }
    private suspend fun daemonTxSeen(h: String): Boolean = bounded("tx lookup") { session.txSeen(h) }
    private suspend fun daemonSpentBy(h: String): Boolean = bounded("spent by") { session.spentBy(h) }
    private suspend fun daemonSubmit(hex: String): String = bounded("submit") { session.submit(hex) }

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
        if (state.received[PartySchema.SPEND_ACK]?.get(ChatRole.MOD) == null) sendSpend()
        val rel = state.release ?: return
        if (rel.phase == ReleasePhase.EXHAUSTED || rel.phase == ReleasePhase.UNBUILDABLE || rel.phase == ReleasePhase.SUPERSEDED) return
        if (rel.phase != ReleasePhase.WAITING_FUNDS) send(exportKey(rel), listOf(rel.counterpart))
        if (rel.builder && rel.phase == ReleasePhase.BUILT) send(txSetKey(rel), listOf(rel.counterpart))
        if (rel.phase == ReleasePhase.DONE && !rel.builder) send(doneKey(rel), listOf(rel.counterpart))
    }

    private fun progressed() {
        resendDelay = resendMs
        nextResendAt = clock() + resendMs
    }

    private fun str(o: JsonObject, k: String): String? = (o[k] as? JsonPrimitive)?.takeIf { it.isString }?.content

    // ── setup ───────────────────────────────────────────────────────────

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

    // ── settlement ──────────────────────────────────────────────────────

    private fun tagOf(outcome: String): String = outcome.substring(0, 16)
    private fun exportKey(r: ReleaseState, n: Int = r.attempt): String = "state.export:${tagOf(r.outcome)}.$n"
    private fun txSetKey(r: ReleaseState): String = "release.txset:${tagOf(r.outcome)}.${r.attempt}"
    private fun doneKey(r: ReleaseState): String = "release.done:${tagOf(r.outcome)}.0"

    private fun isRetryable(e: Exception): Boolean =
        e is EscrowEngineException && (e.code == EscrowEngineException.BAD_PAYOUTS || e.code == EscrowEngineException.NOT_READY || e.code == EscrowEngineException.PAYOUT_MISMATCH)

    /** Start a new attempt (a refused or failed one): the next step exports afresh, and the outcome lock lifts. */
    private suspend fun nextAttempt(rel: ReleaseState) {
        rel.attempt += 1
        if (rel.attempt > PartySchema.MAX_ATTEMPT) return giveUp(rel)
        rel.committed = false
        rel.txSet = null
        rel.txKey = null
        rel.txFee = null
        rel.feeCeiling = null
        rel.phase = ReleasePhase.WAITING_FUNDS
        saveState()
    }

    /** Give up on this outcome only; the party stays alive and can settle another. */
    private suspend fun giveUp(rel: ReleaseState, unbuildable: Boolean = false, why: String? = null) {
        rel.committed = false
        rel.txSet = null
        rel.txKey = null
        rel.feeCeiling = null
        rel.phase = if (unbuildable) ReleasePhase.UNBUILDABLE else ReleasePhase.EXHAUSTED
        saveState()
        settleWaiter?.completeExceptionally(
            if (unbuildable) {
                PartyError(PartyError.UNBUILDABLE, why ?: "this release cannot be built")
            } else {
                PartyError(PartyError.BAD_OUTCOME, "settlement attempts for this outcome are used up${if (why != null) " ($why)" else ""}")
            },
        )
    }

    /** The escrow holds exactly what the outcome pays, all of it unlocked. */
    private suspend fun fundsReady(o: Outcome): Boolean {
        val (balance, unlocked) = daemonSync()
        return balance.signum() > 0 && balance == unlocked && ReleaseMath.sumPayouts(o.to) == balance
    }

    private fun history(): List<ReleaseState> = state.releases ?: emptyList()
    private fun allReleases(): List<ReleaseState> = history() + listOfNotNull(state.release)
    private fun priorDoneTx(): String? = history().lastOrNull { it.phase == ReleasePhase.DONE && it.txHash != null }?.txHash

    /** party.ts readyToExport: the full check before this party exports for an attempt (see the web). */
    private suspend fun readyToExport(o: Outcome, rel: ReleaseState): Boolean {
        if (o.after != null && rel.builder) {
            val key = exportKey(rel)
            val exp = state.received[key]?.get(rel.counterpart)
            if (exp != null && importedEarly != "$key/${exp.digest}") {
                daemonSync()
                importPeer(exp)
                importedEarly = "$key/${exp.digest}"
            }
            if (priorDoneTx() != o.after) {
                daemonSync()
                if (!daemonSpentBy(o.after)) return false
            }
            return fundsReady(o)
        }
        if (o.after == null || rel.builder || priorDoneTx() == o.after) return fundsReady(o)
        val (balance, unlocked) = daemonSync()
        return balance.signum() > 0 && balance == unlocked
    }

    /** Why [o] may not be settled now, or null (later-release rules; read only). */
    private suspend fun outcomeRefusal(o: Outcome): String? {
        val digest = o.digest()
        val rel = state.release
        if (history().any { it.outcome == digest }) return "that outcome was an earlier release"
        val after = o.after
        if (after == null) {
            if (history().isNotEmpty() || rel?.after != null) return "a later release names the tx it follows"
            return null
        }
        if (o.builder != ChatRole.MOD) return "a later release is moderator-built"
        if (!ReleaseMath.TX_HASH.matches(after)) return "after is not a tx hash"
        if (rel != null && rel.outcome == digest) return null
        var cur = rel
        if (rel != null && rel.phase != ReleasePhase.DONE) {
            if (rel.after == null) return "a first release is under way"
            if (rel.committed == true || rel.phase == ReleasePhase.SUPERSEDED) return "a release is under way"
            cur = null
        }
        val mine = history() + listOfNotNull(cur)
        if (mine.count { it.after != null } >= ReleaseMath.MAX_LATER_RELEASES) return "the later-release cap is reached"
        if (mine.isEmpty()) {
            if (!daemonTxSeen(after)) return "after is not a tx in a block"
            return null
        }
        val own = mine.filter { it.phase == ReleasePhase.DONE && it.txHash != null }.map { it.txHash!! }
        val latest = own.lastOrNull()
        if (after == latest) return null
        if (own.contains(after)) return "after is not the latest release"
        if (role == o.builder) return "after is not this party's latest release"
        if (!daemonTxSeen(after)) return "after is not a tx in a block"
        return null
    }

    /** Import the counterpart's export; garbage counts as a refused attempt, not a crash. */
    private suspend fun importPeer(exp: PartyReceived) {
        try {
            session.importState(listOf(str(exp.payload, "hex") ?: "undefined"))
        } catch (e: CancellationException) {
            throw e
        } catch (_: Exception) {
            throw EscrowEngineException(EscrowEngineException.PAYOUT_MISMATCH, "counterpart export could not be imported")
        }
    }

    /** The counterpart moved one attempt ahead (it refused or failed ours). Never jump further. */
    private fun counterpartNext(rel: ReleaseState): Boolean = state.received[exportKey(rel, rel.attempt + 1)]?.get(rel.counterpart) != null

    /** true / false, or null for 'unavailable'. */
    private suspend fun keyProof(rel: ReleaseState, o: Outcome, h: String): Boolean? {
        val key = rel.txKey ?: return false
        val stored = rel.txFee?.takeIf { FEE_TEXT.matches(it) }?.let { BigInteger(it) }
        return keyPaysNow(h, key, o.to, stored)
    }

    /** party.ts keyPays (internal): true / false, or null for 'unavailable'. */
    private suspend fun keyPaysNow(h: String, key: String, to: List<Payout>, knownFee: BigInteger?): Boolean? {
        val proofs = session as? MultisigChainProofs ?: return false
        if (!ReleaseMath.TX_HASH.matches(h) || to.isEmpty()) return false
        val r = when (val x = bounded("check tx key") { proofs.txKeyPays(h, key, to.map { it.address }, knownFee) }) {
            TxKeyPaysUnavailable -> return null
            TxKeyPaysNone -> return false
            is TxKeyPaysFound -> x.payment
        }
        if (r.inPool || r.received.size != to.size) return false
        val fee = knownFee ?: r.feeAtomic
        if (fee.signum() < 0 || fee > ReleaseMath.MAX_NETWORK_FEE) return false
        val shares = ReleaseMath.networkFeeShares(fee, ReleaseMath.feeBearers(to))
        return to.indices.all { i -> r.received[i].signum() > 0 && r.received[i] + shares[i] >= to[i].amountAtomic }
    }

    private suspend fun provenByKey(rel: ReleaseState, o: Outcome, h: String): Boolean = keyProof(rel, o, h) == true

    /**
     * A builder accepts only a tx its own saved tx key proves pays [o] (review N3). Only the staging engine
     * (debug builds, never real coins) may lack the key check and take the named tx on spentBy + txSeen, as
     * the web's test doubles do; any other engine's session without [MultisigChainProofs], or a build that
     * kept no tx key, never takes a DONE (fail closed: the release waits).
     */
    private suspend fun keyAllows(rel: ReleaseState, o: Outcome, h: String): Boolean {
        if (!rel.builder) return true
        if (session !is MultisigChainProofs || rel.txKey == null) return engine.mode == WalletEngineMode.STAGING_TEST
        return keyProof(rel, o, h) == true
    }

    private suspend fun landedNow(o: Outcome): String? {
        val digest = o.digest()
        val rel = allReleases().lastOrNull { it.outcome == digest } ?: return null
        daemonSync()
        val done = if (rel.builder) state.received[doneKey(rel)]?.get(rel.counterpart)?.let { str(it.payload, "txHash") } else null
        val named = listOfNotNull(rel.txHash, done).filter { ReleaseMath.TX_HASH.matches(it) }
        for (h in LinkedHashSet(named)) {
            if (daemonSpentBy(h) && daemonTxSeen(h) && keyAllows(rel, o, h)) return h
        }
        val proofs = session as? MultisigChainProofs
        if (!rel.builder || rel.txKey == null || proofs == null) return null
        for (out in proofs.outgoing()) {
            if (out.height == null || named.contains(out.txHash)) continue
            if (daemonSpentBy(out.txHash) && daemonTxSeen(out.txHash) && provenByKey(rel, o, out.txHash)) return out.txHash
        }
        return null
    }

    private suspend fun advanceRelease() {
        val o = settleOutcome
        val rel = state.release
        if (o == null || rel == null || !checked() || rel.outcome != o.digest() || rel.phase == ReleasePhase.EXHAUSTED) return
        if (rel.phase == ReleasePhase.UNBUILDABLE) {
            settleWaiter?.completeExceptionally(PartyError(PartyError.UNBUILDABLE, "this release cannot be built"))
            return
        }
        if (rel.phase == ReleasePhase.SUPERSEDED) {
            settleWaiter?.completeExceptionally(PartyError(PartyError.SETTLED_ELSEWHERE, "another transaction emptied the escrow"))
            return
        }
        val cp = rel.counterpart
        fun theirs(key: String): PartyReceived? = state.received[key]?.get(cp)

        // The counterpart moved to the next attempt (e.g. it refused our set): follow, unless we signed.
        if (counterpartNext(rel) && (rel.phase == ReleasePhase.WAITING_FUNDS || rel.phase == ReleasePhase.EXPORT || rel.phase == ReleasePhase.BUILT)) {
            nextAttempt(rel)
            if (rel.phase == ReleasePhase.EXHAUSTED) return
        }

        if (rel.phase == ReleasePhase.WAITING_FUNDS) {
            // M4: an earlier release's spend.info is exported and sent before this release's first export.
            if (spendInfoRelease() != null) return
            val ready = try {
                readyToExport(o, rel)
            } catch (e: EscrowEngineException) {
                if (e.code != EscrowEngineException.PAYOUT_MISMATCH) throw e
                ignored("build-payout-mismatch")
                nextAttempt(rel)
                return
            }
            if (!ready) return
            val key = exportKey(rel)
            state.sent[key] = JsonObject(mapOf("hex" to JsonPrimitive(session.exportState())))
            rel.phase = ReleasePhase.EXPORT
            persist() // the export's nonces are saved with the wallet before they are sent
            send(exportKey(rel), listOf(cp))
        }

        if (rel.builder) {
            val exp = theirs(exportKey(rel))
            if (rel.phase == ReleasePhase.EXPORT && exp != null) {
                try {
                    importPeer(exp)
                    if (!fundsReady(o)) throw EscrowEngineException(EscrowEngineException.NOT_READY)
                    val built = session.buildRelease(o.to)
                    rel.phase = ReleasePhase.BUILT
                    rel.committed = true
                    rel.txSet = built.txSet
                    if (built.txKey != null) rel.txKey = built.txKey
                    if (built.feeAtomic != null) rel.txFee = built.feeAtomic.toString()
                    state.sent[txSetKey(rel)] = JsonObject(mapOf("txSet" to JsonPrimitive(built.txSet)))
                    persist() // the set is saved before it leaves the device; never rebuilt
                    send(exportKey(rel), listOf(cp))
                    send(txSetKey(rel), listOf(cp))
                } catch (e: CancellationException) {
                    throw e
                } catch (e: Exception) {
                    if (e is EscrowEngineException && e.code == EscrowEngineException.BUILD_FAILED && ReleaseMath.UNBUILDABLE.containsMatchIn(e.message.orEmpty())) {
                        ignored("release-unbuildable")
                        giveUp(rel, unbuildable = true, why = e.message)
                        return
                    }
                    if (!isRetryable(e)) throw e
                    ignored("build-${(e as EscrowEngineException).code}")
                    nextAttempt(rel)
                }
            }
            val done = theirs(doneKey(rel))
            if (rel.phase == ReleasePhase.BUILT && done != null) {
                // Never take the co-signer's word: done only once this wallet sees the escrow spent by the
                // reported tx in a block, the daemon has it, and this builder's tx key proves it pays o.
                val txHash = str(done.payload, "txHash") ?: "undefined"
                daemonSync()
                if (daemonSpentBy(txHash) && daemonTxSeen(txHash) && keyAllows(rel, o, txHash)) {
                    rel.phase = ReleasePhase.DONE
                    rel.txHash = txHash
                    saveState()
                }
            }
            if (rel.phase == ReleasePhase.DONE) settleWaiter?.complete(null)
            return
        }

        // Co-signer.
        val exp = theirs(exportKey(rel))
        val tx = theirs(txSetKey(rel))
        if (rel.phase == ReleasePhase.EXPORT && exp != null && tx != null) {
            val txSet = str(tx.payload, "txSet") ?: "undefined"
            val bound: BigInteger
            try {
                importPeer(exp)
                if (o.after != null) {
                    if (!fundsReady(o)) throw EscrowEngineException(EscrowEngineException.PAYOUT_MISMATCH, "the escrow does not hold exactly what the outcome pays")
                    if (priorDoneTx() != o.after && history().isNotEmpty() && !(daemonSpentBy(o.after) && daemonTxSeen(o.after))) {
                        throw EscrowEngineException(EscrowEngineException.PAYOUT_MISMATCH, "the release this one follows is not proven")
                    }
                }
                daemonSync()
                // Check before committing to this set, so a garbage set cannot lock the outcome.
                bound = session.checkRelease(txSet, o.to)
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                if (!isRetryable(e)) throw e
                ignored("cosign-${(e as EscrowEngineException).code}")
                nextAttempt(rel)
                return
            }
            rel.phase = ReleasePhase.COSIGNING
            rel.committed = true
            rel.txSet = txSet
            rel.feeCeiling = bound.toString()
            persist() // from here on, never sign any other set for this trade
        }
        val cosignSet = rel.txSet
        if (rel.phase == ReleasePhase.COSIGNING && !cosignSet.isNullOrEmpty()) {
            try {
                val stored = rel.feeCeiling?.takeIf { POSITIVE.matches(it) }?.let { BigInteger(it) }
                val signed = session.signRelease(cosignSet, o.to, stored)
                rel.phase = ReleasePhase.SIGNED
                rel.signedHex = signed.signedHex
                rel.txHash = signed.txHash
                persist()
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                // signRelease checks before it signs, so a refused set was never signed.
                if (!isRetryable(e)) throw e
                ignored("cosign-${(e as EscrowEngineException).code}")
                nextAttempt(rel)
                return
            }
        }
        val signedHex = rel.signedHex
        val signedTx = rel.txHash
        if (rel.phase == ReleasePhase.SIGNED && !signedHex.isNullOrEmpty() && !signedTx.isNullOrEmpty()) {
            try {
                daemonSubmit(signedHex)
            } catch (e: CancellationException) {
                throw e
            } catch (_: Exception) {
                // Already broadcast (e.g. before a crash) or rejected: only the daemon knows.
                val status = daemonTxStatus(signedTx)
                if (status == TxStatus.POOL) return
                if (status == TxStatus.NONE) {
                    // Refused for good once another tx has emptied the escrow: stop, never rebuild or resend.
                    if (daemonSync().balance.signum() == 0) {
                        rel.phase = ReleasePhase.SUPERSEDED
                        saveState()
                        settleWaiter?.completeExceptionally(PartyError(PartyError.SETTLED_ELSEWHERE, "another transaction emptied the escrow"))
                    }
                    return
                }
            }
            rel.phase = ReleasePhase.DONE
            state.sent[doneKey(rel)] = JsonObject(mapOf("txHash" to JsonPrimitive(signedTx)))
            saveState()
            send(doneKey(rel), listOf(cp))
        }
        if (rel.phase == ReleasePhase.DONE) settleWaiter?.complete(rel.txHash)
    }

    // ── spend info (Task 9, lead decision A) ────────────────────────────

    /** The done release whose spend.info this party still owes the moderator (one the moderator did not sign), or null. */
    private fun spendInfoRelease(): ReleaseState? {
        if (role == ChatRole.MOD || state.sent[PartySchema.SPEND_INFO] != null) return null
        return allReleases().lastOrNull { it.phase == ReleasePhase.DONE && it.counterpart != ChatRole.MOD }
    }

    private suspend fun offerSpendInfo() {
        val rel = spendInfoRelease() ?: return
        try {
            exportSpendInfo(rel)
        } catch (e: CancellationException) {
            throw e
        } catch (_: Exception) {
            // Never fatal after a release that is done: nothing was sent, tried again on the next tick.
            return ignored("spend-info-export-failed")
        }
        sendSpend()
    }

    /** The exported info when it fits one sealed message, else the claim alone (never sent before an export). */
    private suspend fun sendSpend() {
        if (state.sent[PartySchema.SPEND_INFO] == null) return
        if (spendInfoSendable()) return send(PartySchema.SPEND_INFO, listOf(ChatRole.MOD))
        if (state.sent[PartySchema.SPEND_CLAIM] == null) state.sent[PartySchema.SPEND_CLAIM] = JsonObject(emptyMap())
        send(PartySchema.SPEND_CLAIM, listOf(ChatRole.MOD))
    }

    private fun spendInfoSendable(): Boolean {
        val hex = state.sent[PartySchema.SPEND_INFO]?.let { str(it, "hex") }
        return hex != null && hex.length <= ReleaseMath.SPEND_INFO_MAX_HEX
    }

    private suspend fun exportSpendInfo(rel: ReleaseState): String {
        // The co-signer submitted the tx, so its wallet stores the key; the builder kept it from the build.
        val txHash = rel.txHash
        val txKey = rel.txKey ?: (if (!txHash.isNullOrEmpty()) (session as? MultisigChainProofs)?.txKey(txHash) else null) ?: ""
        val hex = session.exportState()
        if (hex.length > ReleaseMath.SPEND_INFO_MAX_HEX) ignored("spend-info-too-large")
        state.sent[PartySchema.SPEND_INFO] = JsonObject(mapOf("hex" to JsonPrimitive(hex), "txHash" to JsonPrimitive(rel.txHash ?: ""), "txKey" to JsonPrimitive(txKey)))
        try {
            persist() // the export's fresh nonces are saved with the wallet before it leaves
        } catch (e: Exception) {
            state.sent.remove(PartySchema.SPEND_INFO) // never sent unsaved; exported afresh next time
            throw e
        }
        return hex
    }

    /** Null when the info may be imported now, else why not. */
    private fun importRefusal(info: String?): Exception? {
        if (info == null || info.isEmpty() || info.length > ReleaseMath.SPEND_INFO_MAX_HEX || info.length % 2 != 0 || !HEX.matches(info)) {
            return EscrowEngineException(EscrowEngineException.BAD_SPEND_INFO, "not a hex string of the right size")
        }
        if (state.address == null || !checked()) return PartyError(PartyError.BAD_STATE, "setup has not ended")
        val ph = state.release?.phase
        if (ph != null && ph != ReleasePhase.DONE && ph != ReleasePhase.EXHAUSTED && ph != ReleasePhase.UNBUILDABLE && ph != ReleasePhase.SUPERSEDED && ph != ReleasePhase.WAITING_FUNDS) {
            return PartyError(PartyError.BAD_STATE, "a release of this party is under way")
        }
        return null
    }

    /** Sync, import one peer's info alone, then save the wallet. Refused: `bad-spend-info`. */
    private suspend fun importSpendInfoNow(info: String) {
        daemonSync()
        try {
            session.importState(listOf(info))
        } catch (e: CancellationException) {
            throw e
        } catch (e: EscrowEngineException) {
            throw e
        } catch (e: Exception) {
            throw EscrowEngineException(EscrowEngineException.BAD_SPEND_INFO, e.message?.take(120) ?: "import failed")
        }
        persist()
    }

    /** Moderator: the wallet's outgoing view now, plus every in-block tx it ever showed (saved). */
    private suspend fun shownOutgoing(now: List<Outgoing>): List<Outgoing> {
        val shown = state.shown ?: emptyList()
        val fresh = now.filter { o -> o.height != null && shown.none { it.txHash == o.txHash } }
        if (fresh.isNotEmpty()) {
            state.shown = shown + fresh.map { ShownTx(it.txHash, it.height!!, it.spentAtomic.toString(), it.feeAtomic?.toString()) }
            saveState()
        }
        val out = now.toMutableList()
        for (x in state.shown ?: emptyList()) {
            if (out.none { it.txHash == x.txHash }) out += Outgoing(x.txHash, x.height, BigInteger(x.spentAtomic), x.feeAtomic?.let { BigInteger(it) })
        }
        return out
    }

    /** A spend message (opened, well-formed): the moderator imports info and acks; a party records the ack. */
    private suspend fun onSpend(key: String, from: ChatRole, payload: JsonObject) {
        val digest = PartySchema.digestOf(key, payload)
        if (key == PartySchema.SPEND_ACK) {
            if (role == ChatRole.MOD || state.sent[PartySchema.SPEND_INFO] == null || state.received[PartySchema.SPEND_ACK]?.get(ChatRole.MOD) != null) return ignored("duplicate")
            state.received.getOrPut(PartySchema.SPEND_ACK) { LinkedHashMap() }[ChatRole.MOD] = PartyReceived(payload, digest)
            state.guardSeen = guard.seen
            saveState()
            return
        }
        if (role != ChatRole.MOD) return ignored("spend-info-not-mod")
        // Opened, signed by a trade party: a claim that its release is done, imported or not (lead decision b).
        val claims = state.claims ?: emptyList()
        if (!claims.contains(from)) {
            state.claims = claims + from
            saveState()
        }
        if (key == PartySchema.SPEND_CLAIM) {
            val slot = state.received.getOrPut(PartySchema.SPEND_CLAIM) { LinkedHashMap() }
            if (slot[from] == null) slot[from] = PartyReceived(payload, digest)
        } else if (state.received[PartySchema.SPEND_INFO]?.get(from) == null) {
            // Review M2: one import per sender; a refused one is tried again at most every SPEND_IMPORT_RETRY_MS.
            val last = importTried[from]
            if (last != null && clock() - last < ReleaseMath.SPEND_IMPORT_RETRY_MS) return ignored("spend-info-throttled")
            importTried[from] = clock()
            val hex = str(payload, "hex")
            if (importRefusal(hex) != null) return ignored("spend-info-refused")
            try {
                importSpendInfoNow(hex!!)
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                // Garbage, another escrow's info, or a daemon that did not answer: not recorded. Never fatal.
                return ignored(if (e is EscrowEngineException && e.code == EscrowEngineException.DAEMON_UNAVAILABLE) "daemon-unavailable" else "spend-info-refused")
            }
            state.received.getOrPut(PartySchema.SPEND_INFO) { LinkedHashMap() }[from] = PartyReceived(payload, digest)
        } else if (state.received.getValue(PartySchema.SPEND_INFO).getValue(from).digest != digest) {
            ignored("spend-info-again")
        }
        state.guardSeen = guard.seen
        state.sent[PartySchema.SPEND_ACK] = JsonObject(emptyMap())
        saveState()
        send(PartySchema.SPEND_ACK, listOf(from)) // also for a resend: our ack may have been lost
    }

    private suspend fun beginRelease(o: Outcome) {
        val digest = o.digest()
        val rel = state.release
        if (rel != null && rel.outcome == digest) return
        if (o.after != null && rel != null && rel.phase == ReleasePhase.DONE) {
            // A later release (checked by outcomeRefusal before it was accepted): the done one is kept in the history.
            state.releases = (state.releases ?: emptyList()) + rel
            state.release = null
        } else if (rel != null && rel.committed == true) {
            throw PartyError(PartyError.BAD_OUTCOME, "already signed for another outcome")
        }
        val builder = role == o.builder
        state.release = ReleaseState(
            outcome = digest,
            after = o.after,
            builder = builder,
            counterpart = if (builder) o.cosigner else o.builder,
            attempt = 1, // attempts are counted per outcome
            phase = ReleasePhase.WAITING_FUNDS,
        )
        saveState()
    }

    private suspend fun advance() {
        try {
            if (state.address == null) advanceSetup() else checkAddresses()
            offerSpendInfo() // M4: before a later release can export
            val o = settleOutcome
            if (o != null && state.address != null && checked()) {
                beginRelease(o)
                advanceRelease()
            }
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
            onSpend(key, from, payload)
            return
        }
        if (!PartySchema.isSetupKey(key)) {
            val rel = state.release
            if (rel == null || from != rel.counterpart || !key.contains(":${tagOf(rel.outcome)}.")) {
                // peerRelease: remembered, never stored or acted on. A set for that outcome stays counted.
                val m = PartySchema.releaseKeyParts(key)
                if (m != null && (rel == null || m.second != tagOf(rel.outcome))) {
                    val was = heardElsewhere[from]
                    heardElsewhere[from] = HeardElsewhere(m.second, m.first == "release.txset" || (was != null && was.tag == m.second && was.txSet), clock())
                }
                ignored("not-current-release")
                return
            }
            // Only a co-signer sends a DONE; one from the builder side is dropped, never stored.
            if (key.startsWith("release.done:") && !rel.builder) {
                ignored("done-from-builder")
                return
            }
        }
        val digest = PartySchema.digestOf(key, payload)
        val slot = state.received.getOrPut(key) { LinkedHashMap() }
        val seen = slot[from]
        if (seen != null) {
            if (seen.digest != digest && PartySchema.isSetupKey(key) && !checked()) throw PartyError(PartyError.EQUIVOCATION, "${from.wire} sent two versions of $key")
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
        private val HEX = Regex("^[0-9a-f]+$")
        private val FEE_TEXT = Regex("^(?:0|[1-9][0-9]{0,30})$")
        private val POSITIVE = Regex("^[1-9][0-9]*$")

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
