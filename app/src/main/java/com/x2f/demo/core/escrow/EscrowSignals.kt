package com.x2f.demo.core.escrow

import com.x2f.demo.core.crypto.ChatIdentity
import com.x2f.demo.core.crypto.ChatParticipants
import com.x2f.demo.core.crypto.ChatProtocolException
import com.x2f.demo.core.crypto.ChatProtocolV2
import com.x2f.demo.core.crypto.ChatReplayGuard
import com.x2f.demo.core.crypto.ChatRole
import com.x2f.demo.core.crypto.ChatSodium
import com.x2f.demo.core.crypto.EscrowEnvelopeV1
import com.x2f.demo.core.crypto.PayloadCodec
import com.x2f.demo.core.crypto.PayloadValue
import com.x2f.demo.core.security.requireJsonTextDepth
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import java.math.BigInteger

/*
 * The trade's signals channel, ported from Bamove6969/X2F origin/main:
 *  - packages/trade/src/signals.ts    the payload schema (SIGNAL_TYPES, SIGNAL_SENDERS, signalPayloadOk,
 *                                     parseSignalDeal, signalAddressKey, SIGNAL_MAX_ADDRESS)
 *  - apps/web/src/escrow/signals.ts   runSignals: trade.terms at start and resent until the moderator's
 *                                     ack, answers to a peer still resending, user signals, its own
 *                                     ReplayGuard and seq saved before anything is acted on or sent
 *  - apps/moderation/src/signals.ts   the moderator's ack, sealed to the sender alone
 *
 * Signals are v1 envelopes (core/crypto/EscrowEnvelopeV1.kt) on channelFor(code, 'signals'), sealed to
 * all three roles. Every inbound frame is opened (signature, recipient slot, kh, canonical plaintext,
 * replay guard) and its payload checked against the schema for its SIGNED sender before anything uses it;
 * only terms whose address and deal are the ones the moderator attested are adopted.
 *
 * Android differs from the web only where the web can fail half way: a step's new state (replay guard,
 * seq, adopted terms, ack) is committed in memory only after [SignalsSession] saved it, so a failed save
 * leaves nothing accepted (the web keeps its in-memory guard and state even when the save threw). The
 * success paths are byte for byte the web's (signals-vectors.json `traces`).
 */

/** SIGNAL_TYPES and SIGNAL_SENDERS. */
enum class SignalType(val wire: String, val senders: Set<ChatRole>) {
    TERMS("trade.terms", setOf(ChatRole.BUYER, ChatRole.SELLER)),
    PAID("trade.paid", setOf(ChatRole.BUYER)),
    CANCEL("trade.cancel", setOf(ChatRole.BUYER)),
    EXTEND("trade.extend", setOf(ChatRole.SELLER)),
    REFUND_REQUEST("trade.refund-request", setOf(ChatRole.SELLER)),
    ACK("trade.ack", setOf(ChatRole.MOD)),
    ;

    companion object {
        fun of(wire: String): SignalType? = entries.firstOrNull { it.wire == wire }
    }
}

/** The deal both sides sign in trade.terms (web escrow/policy.ts `Deal`, @x2f/trade `ConfirmedDeal`). */
data class SignalDeal(
    /** `buyer` | `seller`. */
    val poster: String,
    val takeAmountAtomic: BigInteger,
    /** Three upper-case letters. */
    val currency: String,
    val centsPerXmr: BigInteger,
    val maxFiatCents: BigInteger,
) {
    fun toPayload(): PayloadValue.Obj = PayloadValue.obj(
        "poster" to PayloadValue.Str(poster),
        "takeAmountAtomic" to PayloadValue.Big(takeAmountAtomic),
        "currency" to PayloadValue.Str(currency),
        "centsPerXmr" to PayloadValue.Big(centsPerXmr),
        "maxFiatCents" to PayloadValue.Big(maxFiatCents),
    )

    companion object {
        /** From the confirmed trade this device stored at take ([ConfirmedDealRecord]); null when not well formed. */
        fun of(r: ConfirmedDealRecord): SignalDeal? = runCatching {
            SignalSchema.parseDeal(
                SignalDeal(r.poster, BigInteger(r.takeAmountAtomic), r.currency, BigInteger(r.centsPerXmr), BigInteger(r.maxFiatCents)).toPayload(),
            )
        }.getOrNull()
    }
}

/** The payload schema of packages/trade/src/signals.ts, over decoded payloads. */
object SignalSchema {
    /** SIGNAL_MAX_ADDRESS (UTF-16 code units, as the web's `length`). */
    const val MAX_ADDRESS = 256
    private val CURRENCY = Regex("^[A-Z]{3}$")
    private val DEAL_KEYS = setOf("poster", "takeAmountAtomic", "currency", "centsPerXmr", "maxFiatCents")

    /** signalAddressKey: the buyer's payout, the seller's refund. */
    fun addressKey(role: ChatRole): String = if (role == ChatRole.BUYER) "payoutAddress" else "refundAddress"

    private fun positive(v: PayloadValue?): BigInteger? = (v as? PayloadValue.Big)?.value?.takeIf { it.signum() > 0 }

    /** parseSignalDeal: exact keys, a known poster, a three-letter currency, positive bigints. Null otherwise. */
    fun parseDeal(d: PayloadValue?): SignalDeal? {
        val o = d as? PayloadValue.Obj ?: return null
        if (o.fields.keys != DEAL_KEYS) return null
        val poster = (o["poster"] as? PayloadValue.Str)?.value?.takeIf { it == "buyer" || it == "seller" } ?: return null
        val currency = (o["currency"] as? PayloadValue.Str)?.value?.takeIf { CURRENCY.matches(it) } ?: return null
        val take = positive(o["takeAmountAtomic"]) ?: return null
        val rate = positive(o["centsPerXmr"]) ?: return null
        val max = positive(o["maxFiatCents"]) ?: return null
        return SignalDeal(poster, take, currency, rate, max)
    }

    /** signalPayloadOk: the payload's exact shape for its type and its SIGNED sender. */
    fun payloadOk(type: SignalType, from: ChatRole, p: PayloadValue): Boolean {
        if (p !is PayloadValue.Obj || from !in type.senders) return false
        val keys = p.fields.keys
        return when (type) {
            SignalType.TERMS -> {
                val k = addressKey(from)
                val addr = (p[k] as? PayloadValue.Str)?.value
                keys == setOf(k, "deal") && addr != null && addr.isNotEmpty() && addr.length <= MAX_ADDRESS && parseDeal(p["deal"]) != null
            }
            SignalType.ACK -> {
                val of = (p["of"] as? PayloadValue.Str)?.value
                keys == setOf("of") && of != null && SignalType.of(of) != null && of != SignalType.ACK.wire
            }
            SignalType.PAID -> keys == setOf("amountAtomic", "fiatCents") && positive(p["amountAtomic"]) != null && positive(p["fiatCents"]) != null
            else -> keys.isEmpty()
        }
    }

    /** This side's own trade.terms payload. */
    fun termsPayload(role: ChatRole, ownAddress: String, deal: SignalDeal): PayloadValue.Obj =
        PayloadValue.obj(addressKey(role) to PayloadValue.Str(ownAddress), "deal" to deal.toPayload())
}

/**
 * The signals state saved before anything is acted on or sent (web `SignalsState`). It holds the
 * counterparty's address, so it is kept only in [KeystoreVault]-backed storage ([SignalsStateStore]);
 * [toString] never shows the address.
 */
data class SignalsState(
    val channel: String,
    /** The replay guard: the last seq accepted from each sender. */
    val seen: Map<ChatRole, Long>,
    /** The last seq this side sealed with. */
    val seq: Long,
    val theirAddress: String?,
    val theirDeal: SignalDeal?,
    val termsAcked: Boolean,
) {
    init {
        require(ChatProtocolV2.isValidTrade(channel)) { "signals state: invalid channel" }
        require(seq in 0..ChatProtocolV2.MAX_SAFE_INTEGER && seen.values.all { it in 0..ChatProtocolV2.MAX_SAFE_INTEGER }) { "signals state: bad seq" }
        require((theirAddress == null) == (theirDeal == null)) { "signals state: address and deal go together" }
    }

    fun guard(): ChatReplayGuard = ChatReplayGuard(channel, seen)

    /**
     * canonicalJson(encodePayload(state)) of the web's SignalsState (`{guard: {trade, seen}, seq,
     * theirAddress, theirDeal, termsAcked}`), the format [SignalsStateStore] keeps.
     */
    fun toWire(): String = PayloadCodec.canonical(
        PayloadValue.obj(
            "guard" to PayloadValue.obj(
                "trade" to PayloadValue.Str(channel),
                "seen" to PayloadValue.Obj(seen.entries.associate { (r, s) -> r.wire to PayloadValue.Num(s.toString()) }),
            ),
            "seq" to PayloadValue.Num(seq.toString()),
            "theirAddress" to (theirAddress?.let { PayloadValue.Str(it) } ?: PayloadValue.Null),
            "theirDeal" to (theirDeal?.toPayload() ?: PayloadValue.Null),
            "termsAcked" to PayloadValue.Bool(termsAcked),
        ),
    )

    override fun toString(): String =
        "SignalsState(channel=$channel, seen=$seen, seq=$seq, theirTerms=${theirAddress != null}, termsAcked=$termsAcked)"

    companion object {
        fun new(channel: String) = SignalsState(channel, emptyMap(), 0, null, null, false)

        /** The inverse of [toWire]; [IllegalArgumentException] for anything [toWire] cannot write. */
        fun fromWire(text: String): SignalsState {
            requireJsonTextDepth(text) // stored text: never parsed past CANONICAL_JSON_MAX_DEPTH
            val v = PayloadCodec.decode(Json.parseToJsonElement(text)) as? PayloadValue.Obj ?: throw IllegalArgumentException("signals state: shape")
            require(v.fields.keys == setOf("guard", "seq", "theirAddress", "theirDeal", "termsAcked")) { "signals state: keys" }
            val g = v["guard"] as? PayloadValue.Obj ?: throw IllegalArgumentException("signals state: guard")
            require(g.fields.keys == setOf("trade", "seen")) { "signals state: guard keys" }
            val trade = (g["trade"] as? PayloadValue.Str)?.value ?: throw IllegalArgumentException("signals state: trade")
            val seenObj = g["seen"] as? PayloadValue.Obj ?: throw IllegalArgumentException("signals state: seen")
            val seen = seenObj.fields.entries.associate { (k, n) ->
                val role = ChatRole.of(k) ?: throw IllegalArgumentException("signals state: seen role")
                role to wholeOf(n)
            }
            val addr = when (val a = v["theirAddress"]) {
                is PayloadValue.Null -> null
                is PayloadValue.Str -> a.value
                else -> throw IllegalArgumentException("signals state: address")
            }
            val deal = when (val d = v["theirDeal"]) {
                is PayloadValue.Null -> null
                else -> SignalSchema.parseDeal(d) ?: throw IllegalArgumentException("signals state: deal")
            }
            val acked = (v["termsAcked"] as? PayloadValue.Bool)?.value ?: throw IllegalArgumentException("signals state: termsAcked")
            val state = SignalsState(trade, seen, wholeOf(v["seq"]), addr, deal, acked)
            require(state.toWire() == text) { "signals state: not canonical" }
            return state
        }

        private fun wholeOf(n: PayloadValue?): Long {
            val lit = (n as? PayloadValue.Num)?.literal ?: throw IllegalArgumentException("signals state: number")
            requireJsonTextDepth(lit)
            return ChatProtocolV2.seqOf(Json.parseToJsonElement(lit)) ?: throw IllegalArgumentException("signals state: seq")
        }
    }
}

/** The trade.paid payload: the amount the buyer's device fixed and the fiat total the buyer confirmed. */
data class PaidPayload(val amountAtomic: BigInteger, val fiatCents: BigInteger)

/** What the session tells its owner. Calls run inside the session's step, in the web's order. */
interface SignalsListener {
    /**
     * A valid peer signal BEFORE its state is saved: fold it into the caller's own record here, so the
     * caller's save of the state holds both. MUST be idempotent: when that save fails nothing is
     * committed (the replay guard has not seen the frame), so the same signal can be absorbed again when
     * the relay redelivers it or the peer resends it.
     */
    fun absorb(type: SignalType, from: ChatRole, payload: PayloadValue.Obj) {}

    /** A valid peer signal, after its state was saved. */
    fun onSignal(type: SignalType, from: ChatRole, payload: PayloadValue.Obj) {}

    /** A frame that was refused (a ProtocolError code, `malformed`, `terms-mismatch`), or `error`. */
    fun onIgnored(reason: String) {}

    /**
     * The transport ended for good while the channel was running (e.g. RelayClosedException 4401, 4404,
     * 4409): [SignalsChannel] stopped its resends and takes no more user signals. Not called after stop().
     */
    fun onClosed(cause: Exception) {}
}

/**
 * The relay seam (@x2f/escrow `Transport`): at-most-once delivery of envelopes to and from the relay.
 * [next] gives the next frame from a peer as untrusted parsed JSON, or throws once the transport ended.
 */
interface EscrowTransport {
    fun send(envelope: JsonObject)

    suspend fun next(): JsonElement

    /** [cb] runs when frames may have been lost (a reconnect, or the relay's queue-full), so the caller resends. */
    fun onReconnect(cb: () -> Unit)

    fun close()
}

/**
 * runSignals' per-step logic, deterministic and single-threaded: the caller runs one step at a time
 * ([SignalsChannel] does, under a mutex). [save] must resolve only once the state is stored; it is
 * called before anything is acted on or sent. Steps throw on a failed save, and then change nothing.
 *
 * A stored state whose adopted terms are not the attested ones (address and deal) starts without them
 * (runtime.ts clears `theirAddress` / `theirDeal` the same way before the signals run); the next save
 * stores that.
 */
class SignalsSession internal constructor(
    val channel: String,
    val role: ChatRole,
    private val me: ChatIdentity,
    private val participants: ChatParticipants,
    initial: SignalsState,
    private val ownAddress: String,
    /** This device's deal, as the moderator attested it (verified before the signals run). */
    private val deal: SignalDeal,
    /** The counterparty's address as the moderator attested it; terms with another one are ignored. */
    private val attestedTheirAddress: String,
    private val save: suspend (SignalsState) -> Unit,
    private val sendFrame: (JsonObject) -> Unit,
    private val listener: SignalsListener = object : SignalsListener {},
    /** Least time (monotonic ms) between our last terms and an answer to the peer's copies (web default 5 s). */
    private val answerMs: Long = 5000,
    private val clock: () -> Long = { System.nanoTime() / 1_000_000 },
    /** Test seam (golden vectors): the envelopes' randomness. Production always uses fresh randomness. */
    private val random: (Int) -> ByteArray,
) {
    constructor(
        channel: String,
        role: ChatRole,
        me: ChatIdentity,
        participants: ChatParticipants,
        initial: SignalsState,
        ownAddress: String,
        deal: SignalDeal,
        attestedTheirAddress: String,
        save: suspend (SignalsState) -> Unit,
        sendFrame: (JsonObject) -> Unit,
        listener: SignalsListener = object : SignalsListener {},
        answerMs: Long = 5000,
        clock: () -> Long = { System.nanoTime() / 1_000_000 },
    ) : this(channel, role, me, participants, initial, ownAddress, deal, attestedTheirAddress, save, sendFrame, listener, answerMs, clock, ChatSodium::randomBytes)

    var state: SignalsState =
        if (initial.theirAddress == null || (initial.theirAddress == attestedTheirAddress && initial.theirDeal == deal)) {
            initial
        } else {
            initial.copy(theirAddress = null, theirDeal = null)
        }
        private set

    /** When this side last sent its terms (monotonic ms), or null before the first. */
    private var termsSentAt: Long? = null

    /** Copies of the peer's (already adopted) terms received since this side last sent its own. */
    private var copiesSinceSent = 0

    init {
        require(role == ChatRole.BUYER || role == ChatRole.SELLER) { "signals: a trader's channel" }
        require(initial.channel == channel) { "signals: state is for another channel" }
        require(me.signPublic == participants[role].signPublic && me.boxPublic == participants[role].boxPublic) { "signals: identity is not this role's" }
        participants.assertDistinct()
        require(SignalSchema.payloadOk(SignalType.TERMS, role, SignalSchema.termsPayload(role, ownAddress, deal))) { "signals: own terms are not well formed" }
        require(attestedTheirAddress.isNotEmpty() && attestedTheirAddress.length <= SignalSchema.MAX_ADDRESS) { "signals: bad attested address" }
    }

    val termsDone: Boolean get() = state.theirAddress != null && state.termsAcked

    private val peer: ChatRole get() = if (role == ChatRole.BUYER) ChatRole.SELLER else ChatRole.BUYER

    private suspend fun commit(next: SignalsState) {
        save(next)
        state = next
    }

    private suspend fun sendNow(type: SignalType, payload: PayloadValue.Obj) {
        val next = state.copy(seq = state.seq + 1)
        commit(next) // the seq is stored before the envelope leaves
        sendFrame(EscrowEnvelopeV1.sealWith(channel, role, next.seq, type.wire, payload, ChatRole.entries, me, participants, random))
    }

    /** Sends this side's trade.terms (at start, on the resend timer and on reconnect until done, and as an answer). */
    suspend fun sendTerms() {
        copiesSinceSent = 0
        termsSentAt = clock()
        sendNow(SignalType.TERMS, SignalSchema.termsPayload(role, ownAddress, deal))
    }

    /** The resend timer's and a reconnect's step: terms again until the peer's are adopted and ours acked. */
    suspend fun resendIfNeeded() {
        if (!termsDone) sendTerms()
    }

    /** One frame from the relay. Every refusal is reported to [SignalsListener.onIgnored]; nothing unverified is used. */
    suspend fun onFrame(raw: JsonElement) {
        val guard = state.guard()
        val opened = try {
            EscrowEnvelopeV1.open(raw, me, role, participants, channel, guard)
        } catch (e: ChatProtocolException) {
            listener.onIgnored(e.code)
            return
        }
        val seen = state.copy(seen = guard.seen)
        val type = SignalType.of(opened.type)
        val from = opened.from
        val p = opened.payload as? PayloadValue.Obj
        if (type == null || p == null || !SignalSchema.payloadOk(type, from, p)) {
            commit(seen)
            listener.onIgnored("malformed")
            return
        }
        var next = seen
        var answerTerms = false
        var copies = copiesSinceSent
        if (type == SignalType.TERMS) {
            val addr = (p[SignalSchema.addressKey(from)] as PayloadValue.Str).value
            val theirDeal = SignalSchema.parseDeal(p["deal"])!!
            if (from != peer || addr != attestedTheirAddress || theirDeal != deal) {
                commit(seen) // the replay guard has seen it
                listener.onIgnored("terms-mismatch")
                return
            }
            if (next.theirAddress == null) {
                next = next.copy(theirAddress = addr, theirDeal = theirDeal)
                answerTerms = true // the peer may have missed ours
            } else {
                // A copy after we adopted the peer's terms: one is the peer's answer to our last send; a
                // second before we sent again means it is still resending, so it never got ours.
                copies += 1
                val sentAt = termsSentAt
                if (copies >= 2 && (sentAt == null || clock() - sentAt >= answerMs)) answerTerms = true
            }
        }
        if (type == SignalType.ACK && (p["of"] as PayloadValue.Str).value == SignalType.TERMS.wire) next = next.copy(termsAcked = true)
        listener.absorb(type, from, p)
        commit(next) // saved (with what absorb folded in) before acting on it
        copiesSinceSent = copies
        listener.onSignal(type, from, p)
        if (answerTerms) sendTerms()
    }

    /**
     * A signal from this trader's app: `trade.paid` (buyer, with its [PaidPayload]), `trade.cancel`
     * (buyer), `trade.extend` and `trade.refund-request` (seller). `type-error` for any other.
     */
    suspend fun sendUser(type: SignalType, paid: PaidPayload? = null) {
        if (role !in type.senders || type == SignalType.TERMS || type == SignalType.ACK) {
            throw ChatProtocolException("type-error", "signals: ${role.wire} may not send ${type.wire}")
        }
        val body = if (type == SignalType.PAID && paid != null) {
            PayloadValue.obj("amountAtomic" to PayloadValue.Big(paid.amountAtomic), "fiatCents" to PayloadValue.Big(paid.fiatCents))
        } else {
            PayloadValue.EMPTY
        }
        if (!SignalSchema.payloadOk(type, role, body)) throw ChatProtocolException("type-error", "signals: bad ${type.wire} payload")
        sendNow(type, body)
    }
}

/**
 * runSignals' loop around a [SignalsSession]: terms at start, every [resendMs] and on every reconnect
 * until done; each relay frame in turn. One step at a time (a mutex, the web's promise chain); a step
 * that throws (a failed save) is reported as `error` and accepted nothing.
 */
class SignalsChannel(
    private val session: SignalsSession,
    private val transport: EscrowTransport,
    private val listener: SignalsListener = object : SignalsListener {},
    private val resendMs: Long = 5000,
) {
    private val mutex = Mutex()
    private var jobs: List<Job> = emptyList()

    @Volatile
    private var stopped = false

    /** Why the transport ended while running (null while it runs, and after [stop]). */
    @Volatile
    var closedBy: Exception? = null
        private set

    private suspend fun run(step: suspend () -> Unit) {
        mutex.withLock {
            if (!stopped) step()
        }
    }

    private suspend fun guarded(step: suspend () -> Unit) {
        try {
            run(step)
        } catch (e: CancellationException) {
            throw e
        } catch (_: Exception) {
            listener.onIgnored("error")
        }
    }

    fun start(scope: CoroutineScope) {
        check(jobs.isEmpty()) { "signals: already started" }
        transport.onReconnect { scope.launch { guarded { session.resendIfNeeded() } } }
        jobs = listOf(
            scope.launch {
                guarded { session.sendTerms() }
                while (isActive && !stopped) {
                    val raw = try {
                        transport.next()
                    } catch (e: CancellationException) {
                        throw e
                    } catch (e: Exception) {
                        // The transport ended for good: stop resending (nothing can arrive) and tell the owner.
                        if (!stopped) {
                            closedBy = e
                            stopped = true
                            jobs.forEach { if (it !== coroutineContext[Job]) it.cancel() }
                            listener.onClosed(e)
                        }
                        return@launch
                    }
                    guarded { session.onFrame(raw) }
                }
            },
            scope.launch {
                while (isActive && !stopped) {
                    delay(resendMs)
                    guarded { session.resendIfNeeded() }
                }
            },
        )
    }

    /** A user signal ([SignalsSession.sendUser]); throws its `type-error`, or the failed save. */
    suspend fun send(type: SignalType, paid: PaidPayload? = null) {
        mutex.withLock {
            closedBy?.let { throw IllegalStateException("signals: the transport ended", it) }
            check(!stopped) { "signals: stopped" }
            session.sendUser(type, paid)
        }
    }

    fun stop() {
        stopped = true
        jobs.forEach { it.cancel() }
        transport.close()
    }
}
