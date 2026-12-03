package com.x2f.demo.core.crypto

import com.x2f.demo.core.security.canonicalJson
import com.x2f.demo.core.security.requireJsonTextDepth
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import java.math.BigInteger
import java.security.MessageDigest
import java.util.Base64

/*
 * The web's escrow envelope v1 and its payload codec, ported 1:1 (Bamove6969/X2F origin/main):
 *  - packages/protocol/src/envelope.ts  seal / open: canonical `{type, payload}`, padded to a bucket,
 *                                       secretbox under a fresh content key K, K wrapped per role with
 *                                       crypto_box under one shared nonce (random bytes for a role that is
 *                                       not a recipient), kh = BLAKE2b-256(K), Ed25519 over
 *                                       "x2f/envelope/v1\0" + canonical JSON of every field but `sig`
 *  - packages/protocol/src/payload.ts   encodePayload / decodePayload (bigint tags, `~__t` escapes)
 *  - packages/protocol/src/replay.ts    ReplayGuard ([ChatReplayGuard]: strictly increasing seq per sender)
 *  - packages/protocol/src/join.ts      joinMessage (the relay's signed join challenge)
 *
 * The trade's signals channel (trade.terms, trade.paid, acks: core/escrow/EscrowSignals.kt) and its
 * escrow channel (the multisig setup rounds of packages/escrow party.ts: core/escrow/EscrowParty.kt) both carry v1
 * envelopes over the relay (core/network/RelayTransport.kt). Roles, identities, participants and the
 * replay guard are the chat codec's ([ChatRole], [ChatIdentity], [ChatParticipants], [ChatReplayGuard]):
 * they are @x2f/protocol's own types, which the chat and the escrow share.
 *
 * Every refusal is a [ChatProtocolException] whose code is the web's for the same input (ProtocolError
 * codes, or `type-error` for the web's TypeError), checked against signals-vectors.json.
 */

/** A decoded payload value (decodePayload's output): JSON data plus bigints. */
sealed interface PayloadValue {
    data class Str(val value: String) : PayloadValue
    /** A finite JSON number other than -0, as its JSON literal (canonicalJson writes it as JS would). */
    data class Num(val literal: String) : PayloadValue
    data class Bool(val value: Boolean) : PayloadValue
    data object Null : PayloadValue
    data class Big(val value: BigInteger) : PayloadValue
    data class Arr(val items: List<PayloadValue>) : PayloadValue
    /** A plain object; key order is irrelevant (the wire form is canonical). */
    data class Obj(val fields: Map<String, PayloadValue>) : PayloadValue {
        operator fun get(key: String): PayloadValue? = fields[key]
    }

    companion object {
        fun obj(vararg pairs: Pair<String, PayloadValue>): Obj = Obj(linkedMapOf(*pairs))
        fun str(s: String): Str = Str(s)
        fun big(n: BigInteger): Big = Big(n)
        val EMPTY: Obj = Obj(emptyMap())
    }
}

/** encodePayload / decodePayload of packages/protocol/src/payload.ts. */
object PayloadCodec {
    const val MAX_DEPTH = 64
    private const val TAG = "__t"
    private val ESCAPABLE = Regex("^~*__t$")
    private val ESCAPED = Regex("^~+__t$")
    private val BIGINT_DEC = Regex("^-?(?:0|[1-9]\\d*)$")

    /** The wire form: bigints as `{"__t":"bigint","v":"<decimal>"}`, keys matching `~*__t` given one more `~`. */
    fun encode(value: PayloadValue, depth: Int = 0): JsonElement = when (value) {
        is PayloadValue.Big -> JsonObject(linkedMapOf(TAG to JsonPrimitive("bigint"), "v" to JsonPrimitive(value.value.toString())))
        is PayloadValue.Str -> JsonPrimitive(value.value)
        is PayloadValue.Bool -> JsonPrimitive(value.value)
        is PayloadValue.Null -> JsonNull
        is PayloadValue.Num -> {
            val d = value.literal.toDoubleOrNull() ?: throw ChatProtocolException("type-error", "payload: not a number")
            if (!d.isFinite()) throw ChatProtocolException("type-error", "payload: numbers must be finite")
            if (d == 0.0 && 1.0 / d < 0) throw ChatProtocolException("type-error", "payload: negative zero is not representable")
            JsonPrimitive(d)
        }
        is PayloadValue.Arr -> {
            if (depth + 1 > MAX_DEPTH) throw ChatProtocolException("type-error", "payload: nested too deeply")
            JsonArray(value.items.map { encode(it, depth + 1) })
        }
        is PayloadValue.Obj -> {
            if (depth + 1 > MAX_DEPTH) throw ChatProtocolException("type-error", "payload: nested too deeply")
            val out = LinkedHashMap<String, JsonElement>()
            for ((k, v) in value.fields) out[if (ESCAPABLE.matches(k)) "~$k" else k] = encode(v, depth + 1)
            JsonObject(out)
        }
    }

    /** decodePayload over parsed JSON; [IllegalArgumentException] on anything encode cannot produce. */
    fun decode(value: JsonElement, depth: Int = 0): PayloadValue {
        when (value) {
            is JsonNull -> return PayloadValue.Null
            is JsonPrimitive -> {
                if (value.isString) return PayloadValue.Str(value.content)
                if (value.content == "true") return PayloadValue.Bool(true)
                if (value.content == "false") return PayloadValue.Bool(false)
                val d = ChatProtocolV2.jsonNumber(value)
                require(d != null && d.isFinite() && !(d == 0.0 && 1.0 / d < 0)) { "payload: bad number" }
                return PayloadValue.Num(value.content)
            }
            is JsonObject -> if (value.containsKey(TAG)) {
                val v = (value["v"] as? JsonPrimitive)?.takeIf { it.isString }?.content
                val tag = (value[TAG] as? JsonPrimitive)?.takeIf { it.isString }?.content
                require(value.size == 2 && tag == "bigint" && v != null && BIGINT_DEC.matches(v) && v != "-0") { "payload: bad tag" }
                return PayloadValue.Big(BigInteger(v))
            }
            is JsonArray -> Unit
        }
        require(depth + 1 <= MAX_DEPTH) { "payload: nested too deeply" }
        return when (value) {
            is JsonArray -> PayloadValue.Arr(value.map { decode(it, depth + 1) })
            is JsonObject -> PayloadValue.Obj(LinkedHashMap<String, PayloadValue>().also { out ->
                for ((k, v) in value) out[if (ESCAPED.matches(k)) k.substring(1) else k] = decode(v, depth + 1)
            })
            else -> error("unreachable")
        }
    }

    /** canonicalJson(encodePayload(value)). */
    fun canonical(value: PayloadValue): String = canonicalJson(encode(value))
}

object EscrowEnvelopeV1 {
    private const val SIG_DOMAIN = "x2f/envelope/v1\u0000"
    private const val JOIN_DOMAIN = "x2f/relay-join/v1\u0000"
    val ENVELOPE_KEYS = listOf("v", "trade", "from", "seq", "slots", "nonce", "kh", "ct", "ctNonce", "sig")
    private const val MAX_PADDED = 65536
    private const val KEY_LEN = 32
    private const val NONCE_LEN = 24
    private const val MAC_LEN = 16
    private const val SLOT_LEN = KEY_LEN + MAC_LEN
    private val CT_LENS = setOf(256, 1024, 4096, 16384, 65536).map { it + MAC_LEN }.toSet()
    private fun b64Len(bytes: Int) = 4 * ((bytes + 2) / 3)
    private val CT_MAX_CHARS = b64Len(MAX_PADDED + MAC_LEN)
    private val CHALLENGE_B64 = Regex("^[A-Za-z0-9+/]{42}[AEIMQUYcgkosw048]=$")
    private val KEY_HEX = Regex("^[0-9a-f]{64}$")

    private fun bad(msg: String) = ChatProtocolException("bad-signature", msg)
    private fun typeError(msg: String) = ChatProtocolException("type-error", msg)
    private fun b64(b: ByteArray): String = Base64.getEncoder().encodeToString(b)

    /** The verified result of [open]. [from] is the signed sender: use it, never the raw frame's `from`. */
    data class Opened(val type: String, val payload: PayloadValue, val from: ChatRole, val seq: Long)

    // ── seal ────────────────────────────────────────────────────────────

    /**
     * seal: `{type, payload}` for the roles in [to]. `type-error` on invalid arguments (the web's
     * TypeError), `too-large` when the plaintext exceeds 65535 bytes. The envelope's keys are in the
     * web's order, so [frameText] is byte for byte the web's `JSON.stringify(envelope)`.
     */
    fun seal(
        trade: String,
        from: ChatRole,
        seq: Long,
        type: String,
        payload: PayloadValue,
        to: Collection<ChatRole>,
        me: ChatIdentity,
        participants: ChatParticipants,
    ): JsonObject = sealWith(trade, from, seq, type, payload, to, me, participants, ChatSodium::randomBytes)

    /**
     * Test seam (golden vectors): [seal] with the randomness drawn from [random], in the web's order: the
     * content key (32), the ciphertext nonce (24), the slots' nonce (24), then 48 bytes for each role that
     * is not a recipient (buyer, seller, mod). Production always passes fresh randomness.
     */
    internal fun sealWith(
        trade: String,
        from: ChatRole,
        seq: Long,
        type: String,
        payload: PayloadValue,
        to: Collection<ChatRole>,
        me: ChatIdentity,
        participants: ChatParticipants,
        random: (Int) -> ByteArray,
    ): JsonObject {
        if (!ChatProtocolV2.isValidTrade(trade)) throw typeError("seal: invalid trade")
        if (seq < 0 || seq > ChatProtocolV2.MAX_SAFE_INTEGER) throw typeError("seal: seq must be a non-negative safe integer")
        if (to.isEmpty()) throw typeError("seal: `to` must name at least one recipient")
        val keys = ChatRole.entries.associateWith { role ->
            try {
                ChatProtocolV2.participantKeys(participants[role], role.wire)
            } catch (_: ChatProtocolException) {
                throw typeError("seal: invalid participant keys for ${role.wire}")
            }
        }
        participants.assertDistinct()
        val mine = participants[from]
        if (me.signPublic != mine.signPublic || me.boxPublic != mine.boxPublic) throw typeError("seal: identity does not match participants[from]")
        if (me.signSecret.size != 64 || !MessageDigest.isEqual(me.signSecret.copyOfRange(32, 64), keys.getValue(from).first)) {
            throw typeError("seal: signSecret does not match signPublic")
        }
        if (me.boxSecret.size != KEY_LEN || !MessageDigest.isEqual(ChatSodium.x25519Base(me.boxSecret), keys.getValue(from).second)) {
            throw typeError("seal: boxSecret does not match boxPublic")
        }
        val inner = canonicalJson(JsonObject(mapOf("type" to JsonPrimitive(type), "payload" to PayloadCodec.encode(payload))))
        val padded = ChatProtocolV2.pad(inner.toByteArray(Charsets.UTF_8))

        val key = random(KEY_LEN)
        val ctNonce = random(NONCE_LEN)
        val nonce = random(NONCE_LEN)
        val slots = LinkedHashMap<String, JsonElement>()
        val ct: ByteArray
        val kh: String
        try {
            ct = ChatSodium.secretboxEasy(padded, ctNonce, key)
            val recipients = to.toSet()
            for (role in ChatRole.entries) {
                val slot = if (role in recipients) {
                    ChatSodium.boxEasy(key, nonce, keys.getValue(role).second, me.boxSecret)
                } else {
                    random(SLOT_LEN)
                }
                slots[role.wire] = JsonPrimitive(b64(slot))
            }
            kh = ChatSodium.blake2b(32, key).hex()
        } finally {
            key.fill(0)
            padded.fill(0)
        }
        val fields = Fields(trade, from, seq, slots.mapValues { (it.value as JsonPrimitive).content }, b64(nonce), kh, b64(ct), b64(ctNonce))
        val sig = ChatSodium.ed25519Sign(me.signSecret, signedMessage(fields)).hex()
        return JsonObject(
            linkedMapOf(
                "v" to JsonPrimitive(1),
                "trade" to JsonPrimitive(trade),
                "from" to JsonPrimitive(from.wire),
                "seq" to JsonPrimitive(seq),
                "slots" to JsonObject(slots),
                "nonce" to JsonPrimitive(fields.nonce),
                "kh" to JsonPrimitive(kh),
                "ct" to JsonPrimitive(fields.ct),
                "ctNonce" to JsonPrimitive(fields.ctNonce),
                "sig" to JsonPrimitive(sig),
            ),
        )
    }

    /**
     * Parses an untrusted relay frame (JSON.parse in the web's transport). Nesting deeper than
     * CANONICAL_JSON_MAX_DEPTH is refused before kotlinx sees it (its array parsing recurses, and a
     * StackOverflowError would escape `catch (Exception)`): SerializationException, like any bad JSON.
     */
    fun parseFrame(text: String): JsonElement {
        requireJsonTextDepth(text)
        return Json.parseToJsonElement(text)
    }

    /** The relay frame: `JSON.stringify(envelope)` (compact, keys in insertion order). */
    fun frameText(envelope: JsonObject): String = envelope.toString()

    private class Fields(
        val trade: String,
        val from: ChatRole,
        val seq: Long,
        val slots: Map<String, String>,
        val nonce: String,
        val kh: String,
        val ct: String,
        val ctNonce: String,
    )

    private fun signedMessage(f: Fields): ByteArray {
        val body = JsonObject(
            mapOf(
                "v" to JsonPrimitive(1),
                "trade" to JsonPrimitive(f.trade),
                "from" to JsonPrimitive(f.from.wire),
                "seq" to JsonPrimitive(f.seq),
                "slots" to JsonObject(ChatRole.entries.associate { it.wire to JsonPrimitive(f.slots.getValue(it.wire)) }),
                "nonce" to JsonPrimitive(f.nonce),
                "kh" to JsonPrimitive(f.kh),
                "ct" to JsonPrimitive(f.ct),
                "ctNonce" to JsonPrimitive(f.ctNonce),
            ),
        )
        return (SIG_DOMAIN + canonicalJson(body)).toByteArray(Charsets.UTF_8)
    }

    // ── open ────────────────────────────────────────────────────────────

    private fun numberIs(v: JsonElement?, n: Double): Boolean = ChatProtocolV2.jsonNumber(v) == n

    private fun cappedString(v: JsonElement?, max: Int, field: String): String {
        val s = v.stringOrNull()
        if (s == null || s.length > max) throw bad("Invalid $field")
        return s
    }

    /**
     * open: verify and decrypt an untrusted frame. Checks, in the web's order: shape (exact keys, types,
     * length caps) → wrong-trade → not-participant → field encodings → signature → self (`not-for-me`
     * unless [allowSelf]) → unwrap (`not-for-me`) → kh → decrypt / unpad / canonical parse → replay.
     * [guard] is changed only on full success, and last.
     */
    fun open(
        e: JsonElement,
        me: ChatIdentity,
        myRole: ChatRole,
        participants: ChatParticipants,
        trade: String,
        guard: ChatReplayGuard,
        allowSelf: Boolean = false,
    ): Opened {
        participants.assertDistinct()
        // Shape: every check before any decoding.
        val s = e as? JsonObject
        if (s == null || s.size != ENVELOPE_KEYS.size || s.keys != ENVELOPE_KEYS.toSet()) throw bad("Invalid envelope: bad shape")
        if (!numberIs(s["v"], 1.0)) throw bad("Invalid v")
        val t = cappedString(s["trade"], ChatProtocolV2.MAX_TRADE_LEN, "trade")
        val fromWire = cappedString(s["from"], 16, "from")
        val seq = ChatProtocolV2.seqOf(s["seq"]) ?: throw bad("Invalid seq")
        val slotsObj = s["slots"] as? JsonObject
        if (slotsObj == null || slotsObj.size != 3 || slotsObj.keys != ChatRole.entries.map { it.wire }.toSet()) throw bad("Invalid slots: bad shape")
        val slots = ChatRole.entries.associate { it.wire to cappedString(slotsObj[it.wire], b64Len(SLOT_LEN), "slots.${it.wire}") }
        val nonceS = cappedString(s["nonce"], b64Len(NONCE_LEN), "nonce")
        val ctNonceS = cappedString(s["ctNonce"], b64Len(NONCE_LEN), "ctNonce")
        val khS = cappedString(s["kh"], 64, "kh")
        cappedString(s["sig"], 128, "sig")
        val ctS = cappedString(s["ct"], CT_MAX_CHARS, "ct")

        if (t != trade || guard.trade != trade) throw ChatProtocolException("wrong-trade", "Envelope is for another trade")
        val from = ChatRole.of(fromWire) ?: throw ChatProtocolException("not-participant", "Sender is not a participant")

        val (senderSign, senderBox) = ChatProtocolV2.participantKeys(participants[from], "participants[from]")
        for (r in ChatRole.entries) ChatProtocolV2.b64Field(slotsObj[r.wire], { it == SLOT_LEN }, b64Len(SLOT_LEN), "slots.${r.wire}")
        val slot = ChatProtocolV2.b64Field(slotsObj[myRole.wire], { it == SLOT_LEN }, b64Len(SLOT_LEN), "slots.${myRole.wire}")
        val nonce = ChatProtocolV2.b64Field(s["nonce"], { it == NONCE_LEN }, b64Len(NONCE_LEN), "nonce")
        val ctNonce = ChatProtocolV2.b64Field(s["ctNonce"], { it == NONCE_LEN }, b64Len(NONCE_LEN), "ctNonce")
        val ct = ChatProtocolV2.b64Field(s["ct"], { it in CT_LENS }, CT_MAX_CHARS, "ct")
        val kh = ChatProtocolV2.hexField(s["kh"], 32, "kh")
        val sig = ChatProtocolV2.hexField(s["sig"], ChatSodium.SIGNATURE_BYTES, "sig")

        val message = signedMessage(Fields(t, from, seq, slots, nonceS, khS, ctS, ctNonceS))
        val verified = runCatching { ChatSodium.ed25519Verify(sig, message, senderSign) }.getOrDefault(false)
        if (!verified) throw bad("Invalid sig")

        if (from == myRole && !allowSelf) throw ChatProtocolException("not-for-me", "Envelope is from this role (pass allowSelf to read it)")

        val key = try {
            ChatSodium.boxOpenEasy(slot, nonce, senderBox, me.boxSecret)
        } catch (_: ChatSodium.ChatSodiumException) {
            throw ChatProtocolException("not-for-me", "Envelope is not addressed to this role")
        }
        val padded: ByteArray
        try {
            if (key.size != KEY_LEN || !MessageDigest.isEqual(ChatSodium.blake2b(32, key), kh)) throw bad("Invalid kh: content key does not match")
            padded = try {
                ChatSodium.secretboxOpenEasy(ct, ctNonce, key)
            } catch (_: ChatSodium.ChatSodiumException) {
                throw bad("Invalid ct: decryption failed")
            }
        } finally {
            key.fill(0)
        }
        val (type, payload) = try {
            val (ty, wire) = ChatProtocolV2.parsePlaintext(padded)
            ty to PayloadCodec.decode(wire)
        } catch (_: Exception) {
            throw bad("Invalid plaintext")
        } finally {
            padded.fill(0)
        }
        if (!guard.accept(from, seq)) throw ChatProtocolException("replay", "Sequence number already seen")
        return Opened(type, payload, from, seq)
    }

    // ── relay join ──────────────────────────────────────────────────────

    /** joinMessage: "x2f/relay-join/v1\0" + code + "\0" + role + "\0" + challenge (canonical base64 of 32 bytes). */
    fun joinMessage(code: String, role: ChatRole, challengeB64: String): ByteArray {
        if (code.contains('\u0000')) throw typeError("joinMessage: invalid code")
        if (!CHALLENGE_B64.matches(challengeB64)) throw typeError("joinMessage: challenge must be canonical base64 of 32 bytes")
        return "$JOIN_DOMAIN$code\u0000${role.wire}\u0000$challengeB64".toByteArray(Charsets.UTF_8)
    }

    /** Whether [challenge] is one the transport answers (canonical base64 of exactly 32 bytes). */
    fun isChallenge(challenge: String): Boolean = CHALLENGE_B64.matches(challenge)

    /** The join answer `{"role":..,"sig":..}` (sig: standard base64 Ed25519 over [joinMessage]). */
    fun joinFrame(code: String, role: ChatRole, challengeB64: String, me: ChatIdentity): String {
        if (!KEY_HEX.matches(me.signPublic) || me.signSecret.size != 64 || !MessageDigest.isEqual(me.signSecret.copyOfRange(32, 64), me.signPublic.unhex())) {
            throw typeError("joinFrame: signSecret does not match signPublic")
        }
        val sig = ChatSodium.ed25519Sign(me.signSecret, joinMessage(code, role, challengeB64))
        return JsonObject(linkedMapOf("role" to JsonPrimitive(role.wire), "sig" to JsonPrimitive(b64(sig)))).toString()
    }
}
