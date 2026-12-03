package com.x2f.demo.core.escrow

import com.x2f.demo.core.crypto.ChatProtocolV2
import com.x2f.demo.core.crypto.ChatRole
import com.x2f.demo.core.security.canonicalJson
import com.x2f.demo.core.security.requireJsonTextDepth
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive

/** One peer message as received: its payload (without `key`) and digestOf(key, payload). */
data class PartyReceived(val payload: JsonObject, val digest: String)

/** party.ts `ReleasePhase`. */
enum class ReleasePhase(val wire: String) {
    WAITING_FUNDS("waiting-funds"),
    EXPORT("export"),
    BUILT("built"),
    COSIGNING("cosigning"),
    SIGNED("signed"),
    DONE("done"),
    EXHAUSTED("exhausted"),
    UNBUILDABLE("unbuildable"),
    SUPERSEDED("superseded"),
    ;

    companion object {
        fun of(wire: String): ReleasePhase? = entries.firstOrNull { it.wire == wire }
    }
}

/**
 * party.ts `ReleaseState`: one release this party takes part in. A field that is null is absent from the
 * saved JSON, exactly as the web's `undefined` / `delete`; [committed] is three-valued as there (absent,
 * false after a refused attempt, true once a set was built or accepted for checking).
 */
class ReleaseState(
    val outcome: String,
    val after: String?,
    /** `builder` or `cosigner`. */
    val builder: Boolean,
    val counterpart: ChatRole,
    var attempt: Int,
    var committed: Boolean? = null,
    var phase: ReleasePhase,
    var txSet: String? = null,
    var feeCeiling: String? = null,
    var txKey: String? = null,
    var txFee: String? = null,
    var signedHex: String? = null,
    var txHash: String? = null,
) {
    fun toJson(): JsonObject = JsonObject(
        buildMap {
            put("outcome", JsonPrimitive(outcome))
            after?.let { put("after", JsonPrimitive(it)) }
            put("part", JsonPrimitive(if (builder) "builder" else "cosigner"))
            put("counterpart", JsonPrimitive(counterpart.wire))
            put("attempt", JsonPrimitive(attempt))
            committed?.let { put("committed", JsonPrimitive(it)) }
            put("phase", JsonPrimitive(phase.wire))
            txSet?.let { put("txSet", JsonPrimitive(it)) }
            feeCeiling?.let { put("feeCeiling", JsonPrimitive(it)) }
            txKey?.let { put("txKey", JsonPrimitive(it)) }
            txFee?.let { put("txFee", JsonPrimitive(it)) }
            signedHex?.let { put("signedHex", JsonPrimitive(it)) }
            txHash?.let { put("txHash", JsonPrimitive(it)) }
        },
    )

    override fun toString(): String = "ReleaseState(${outcome.take(16)}, ${if (builder) "builder" else "cosigner"}, attempt=$attempt, phase=${phase.wire})"

    companion object {
        private val KEYS = setOf("outcome", "after", "part", "counterpart", "attempt", "committed", "phase", "txSet", "feeCeiling", "txKey", "txFee", "signedHex", "txHash")

        internal fun fromJson(e: JsonElement?): ReleaseState {
            val o = e as? JsonObject ?: throw IllegalArgumentException("party state: release")
            require(KEYS.containsAll(o.keys)) { "party state: release keys" }
            val outcome = PartyState.str(o["outcome"])
            require(ReleaseMath.TX_HASH.matches(outcome)) { "party state: release outcome" }
            val after = o["after"]?.let { PartyState.str(it) }
            require(after == null || ReleaseMath.TX_HASH.matches(after)) { "party state: release after" }
            val builder = when (PartyState.str(o["part"])) {
                "builder" -> true
                "cosigner" -> false
                else -> throw IllegalArgumentException("party state: release part")
            }
            val counterpart = ChatRole.of(PartyState.str(o["counterpart"])) ?: throw IllegalArgumentException("party state: release counterpart")
            val attempt = PartyState.int(o["attempt"])
            require(attempt in 1L..(PartySchema.MAX_ATTEMPT + 1L)) { "party state: release attempt" }
            val committed = o["committed"]?.let { (it as? JsonPrimitive)?.takeIf { p -> !p.isString && (p.content == "true" || p.content == "false") }?.content?.toBooleanStrict() ?: throw IllegalArgumentException("party state: committed") }
            val phase = ReleasePhase.of(PartyState.str(o["phase"])) ?: throw IllegalArgumentException("party state: release phase")
            val txHash = o["txHash"]?.let { PartyState.str(it) }
            require(txHash == null || ReleaseMath.TX_HASH.matches(txHash)) { "party state: release txHash" }
            return ReleaseState(
                outcome = outcome,
                after = after,
                builder = builder,
                counterpart = counterpart,
                attempt = attempt.toInt(),
                committed = committed,
                phase = phase,
                txSet = o["txSet"]?.let { PartyState.str(it) },
                feeCeiling = o["feeCeiling"]?.let { PartyState.str(it) },
                txKey = o["txKey"]?.let { PartyState.str(it) },
                txFee = o["txFee"]?.let { PartyState.str(it) },
                signedHex = o["signedHex"]?.let { PartyState.str(it) },
                txHash = txHash,
            )
        }
    }
}

/** party.ts `ShownTx` (moderator only): an in-block tx its wallet once showed spending the escrow. */
data class ShownTx(val txHash: String, val height: Long, val spentAtomic: String, val feeAtomic: String? = null) {
    fun toJson(): JsonObject = JsonObject(
        buildMap {
            put("txHash", JsonPrimitive(txHash))
            put("height", JsonPrimitive(height))
            put("spentAtomic", JsonPrimitive(spentAtomic))
            feeAtomic?.let { put("feeAtomic", JsonPrimitive(it)) }
        },
    )

    companion object {
        private val DECIMAL = Regex("^(0|[1-9][0-9]*)$")

        /** party.ts isShownTx. */
        internal fun fromJson(e: JsonElement?): ShownTx {
            val o = e as? JsonObject ?: throw IllegalArgumentException("party state: shown")
            require(setOf("txHash", "height", "spentAtomic", "feeAtomic").containsAll(o.keys)) { "party state: shown keys" }
            val txHash = PartyState.str(o["txHash"])
            val spent = PartyState.str(o["spentAtomic"])
            val fee = o["feeAtomic"]?.let { PartyState.str(it) }
            require(ReleaseMath.TX_HASH.matches(txHash) && DECIMAL.matches(spent) && (fee == null || DECIMAL.matches(fee))) { "party state: shown" }
            return ShownTx(txHash, PartyState.int(o["height"]), spent, fee)
        }
    }
}

/**
 * party.ts `PartyState`. Mutable, owned by one [EscrowParty]. Its wire form ([toWire]) is canonicalJson of
 * the web's object (optional fields absent until the web sets them: `releases`, `claims`, `shown`); it
 * holds the wallet's keys, so it is stored only through [PartyStateStore] (KeystoreVault). [toString]
 * shows no keys, payloads or address.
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
    var release: ReleaseState? = null,
    var releases: List<ReleaseState>? = null,
    var claims: List<ChatRole>? = null,
    var shown: List<ShownTx>? = null,
) {
    fun toWire(): String = canonicalJson(
        JsonObject(
            buildMap {
                put("v", JsonPrimitive(1))
                put("session", JsonObject(mapOf("v" to JsonPrimitive(session.v), "keys" to JsonPrimitive(session.keys), "cache" to JsonPrimitive(session.cache))))
                put("guard", JsonObject(mapOf("trade" to JsonPrimitive(channel), "seen" to JsonObject(guardSeen.entries.associate { (r, n) -> r.wire to JsonPrimitive(n) }))))
                put("seq", JsonPrimitive(seq))
                put("step", JsonPrimitive(step))
                put("address", address?.let { JsonPrimitive(it) } ?: JsonNull)
                put("sent", JsonObject(sent))
                put(
                    "received",
                    JsonObject(
                        received.mapValues { (_, slot) ->
                            JsonObject(slot.entries.associate { (r, x) -> r.wire to JsonObject(mapOf("payload" to x.payload, "digest" to JsonPrimitive(x.digest))) })
                        },
                    ),
                )
                put("release", release?.toJson() ?: JsonNull)
                releases?.let { l -> put("releases", JsonArray(l.map { it.toJson() })) }
                claims?.let { l -> put("claims", JsonArray(l.map { JsonPrimitive(it.wire) })) }
                shown?.let { l -> put("shown", JsonArray(l.map { it.toJson() })) }
            },
        ),
    )

    override fun toString(): String = "PartyState(channel=$channel, seq=$seq, step=$step, addressed=${address != null}, release=${release?.phase?.wire})"

    companion object {
        private val REQUIRED_KEYS = setOf("v", "session", "guard", "seq", "step", "address", "sent", "received", "release")
        private val OPTIONAL_KEYS = setOf("releases", "claims", "shown")
        private val DIGEST = Regex("^[0-9a-f]{64}$")

        /**
         * The inverse of [toWire]; [IllegalArgumentException] for anything [toWire] cannot write (unknown or
         * missing fields, a release of another shape, text that is not canonical), or a guard for another
         * channel than [channel].
         */
        fun fromWire(text: String, channel: String): PartyState {
            requireJsonTextDepth(text) // stored text: never parsed past CANONICAL_JSON_MAX_DEPTH
            val o = Json.parseToJsonElement(text) as? JsonObject ?: throw IllegalArgumentException("party state: shape")
            require(o.keys.containsAll(REQUIRED_KEYS) && (REQUIRED_KEYS + OPTIONAL_KEYS).containsAll(o.keys)) { "party state: keys" }
            require(int(o["v"]) == 1L) { "party state: version" }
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
            val release = when (val r = o["release"]) {
                is JsonNull -> null
                else -> ReleaseState.fromJson(r)
            }
            val releases = o["releases"]?.let { a -> (a as? JsonArray ?: throw IllegalArgumentException("party state: releases")).map { ReleaseState.fromJson(it) } }
            val claims = o["claims"]?.let { a ->
                (a as? JsonArray ?: throw IllegalArgumentException("party state: claims")).map { ChatRole.of(str(it)) ?: throw IllegalArgumentException("party state: claim") }
            }
            val shown = o["shown"]?.let { a -> (a as? JsonArray ?: throw IllegalArgumentException("party state: shown")).map { ShownTx.fromJson(it) } }
            val state = PartyState(session, channel, seen, int(o["seq"]), step, address, sent, received, release, releases, claims, shown)
            require(state.toWire() == text) { "party state: not canonical" }
            return state
        }

        internal fun str(e: JsonElement?): String =
            (e as? JsonPrimitive)?.takeIf { it.isString }?.content ?: throw IllegalArgumentException("party state: string")

        internal fun int(e: JsonElement?): Long {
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
