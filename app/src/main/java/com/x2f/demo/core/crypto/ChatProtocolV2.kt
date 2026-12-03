package com.x2f.demo.core.crypto

import com.x2f.demo.core.security.canonicalJson
import com.x2f.demo.core.security.jsNumber
import com.x2f.demo.core.security.normalizeTradeCode
import com.x2f.demo.core.security.requireJsonTextDepth
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import java.nio.ByteBuffer
import java.nio.charset.CharacterCodingException
import java.nio.charset.CodingErrorAction
import java.security.MessageDigest
import java.util.Base64
import javax.crypto.Mac
import javax.crypto.spec.SecretKeySpec

/*
 * The web's trade chat, envelope v2, ported 1:1 (Bamove6969/X2F origin/main):
 *  - packages/protocol/src/chatV2.ts   sealChat / openChat, chatKeyHash, wrap/unwrapChatKey, key records
 *  - packages/protocol/src/envelope.ts pad / unpad (buckets 256..65536, 0x80 marker), strict hex/base64,
 *                                      participantKeys, parsePlaintext (canonical only)
 *  - packages/protocol/src/payload.ts  canonicalJson, the payload codec's tags
 *  - packages/protocol/src/replay.ts   ReplayGuard (strictly increasing seq per sender)
 *  - packages/trade/src/chat.ts        checkChatEnvelopeV2 (the API's shape check), chatIdentityProofBytes
 *  - packages/trade/src/channels.ts    channelFor(code, 'chat')
 *  - apps/web/src/chat/chatCrypto.ts   checkChatText, sealChatMessage / sealChatNotice / openChatMessage
 *  - apps/web/src/chat/notices.ts      CHAT_NOTICES
 *
 * Every refusal is a [ChatProtocolException] whose [ChatProtocolException.code] is the web's own code for
 * the same input (ProtocolError / ChatError / ChatEnvelopeError `code`, or `type-error` for the web's
 * TypeError), checked against the web's verdicts in chat-v2-vectors.json. Only `unsupported` is
 * Android's own: a valid line this client does not show yet (a payment-details package or a proof),
 * which the web would show.
 */

class ChatProtocolException(val code: String, message: String) : Exception(message)

private fun bad(msg: String) = ChatProtocolException("bad-signature", msg)
private fun typeError(msg: String) = ChatProtocolException("type-error", msg)

enum class ChatRole(val wire: String) {
    BUYER("buyer"), SELLER("seller"), MOD("mod");

    companion object {
        fun of(wire: String?): ChatRole? = entries.firstOrNull { it.wire == wire }
    }
}

/** One member's attested public keys (64 lower-case hex each). */
data class ChatPublicKeys(val signPublic: String, val boxPublic: String)

/** The ATTESTED buyer, seller and moderator chat identities (never the API's word). */
data class ChatParticipants(val buyer: ChatPublicKeys, val seller: ChatPublicKeys, val mod: ChatPublicKeys) {
    operator fun get(role: ChatRole): ChatPublicKeys = when (role) {
        ChatRole.BUYER -> buyer
        ChatRole.SELLER -> seller
        ChatRole.MOD -> mod
    }

    /** assertDistinctKeys: two roles never share a key (TypeError on the web). */
    fun assertDistinct() {
        val all = listOf(buyer, seller, mod)
        if (all.map { it.signPublic.lowercase() }.toSet().size != 3 || all.map { it.boxPublic.lowercase() }.toSet().size != 3) {
            throw typeError("two roles share a key")
        }
    }
}

/** A chat identity (@x2f/protocol Identity): Ed25519 keys, with X25519 box keys derived from them. */
class ChatIdentity(val signPublic: String, val boxPublic: String, val signSecret: ByteArray, val boxSecret: ByteArray) {
    val publicKeys: ChatPublicKeys get() = ChatPublicKeys(signPublic, boxPublic)

    /** identityKeysMatch: the secrets are the public keys'. */
    fun keysMatch(): Boolean = runCatching {
        signSecret.size == 64 && boxSecret.size == 32 &&
            MessageDigest.isEqual(ChatSodium.ed25519KeyPairFromSeed(signSecret.copyOfRange(0, 32)).first, signPublic.unhex()) &&
            MessageDigest.isEqual(signSecret.copyOfRange(32, 64), signPublic.unhex()) &&
            MessageDigest.isEqual(ChatSodium.x25519Base(boxSecret), boxPublic.unhex())
    }.getOrDefault(false)

    override fun toString(): String = "ChatIdentity(signPublic=$signPublic)"

    companion object {
        /** generateIdentity, from a 32-byte seed (fresh randomness unless a test pins it). */
        fun fromSeed(seed: ByteArray): ChatIdentity {
            val (pk, sk) = ChatSodium.ed25519KeyPairFromSeed(seed)
            return ChatIdentity(pk.hex(), ChatSodium.ed25519PublicToX25519(pk).hex(), sk, ChatSodium.ed25519SecretToX25519(sk))
        }

        fun generate(): ChatIdentity = fromSeed(ChatSodium.randomBytes(32))
    }
}

/** ReplayGuard: accepts only a strictly increasing seq per sender, for one channel. */
class ChatReplayGuard(val trade: String, seen: Map<ChatRole, Long> = emptyMap()) {
    private val seenMap = LinkedHashMap(seen)

    init {
        if (!ChatProtocolV2.isValidTrade(trade)) throw typeError("ReplayGuard: invalid trade")
    }

    val seen: Map<ChatRole, Long> get() = seenMap.toMap()

    fun accept(from: ChatRole, seq: Long): Boolean {
        if (seq < 0 || seq > ChatProtocolV2.MAX_SAFE_INTEGER) return false
        val last = seenMap[from]
        if (last != null && seq <= last) return false
        seenMap[from] = seq
        return true
    }

    fun copy(): ChatReplayGuard = ChatReplayGuard(trade, seenMap)
}

/** chatCrypto's ChatState: the next seq this device seals with and its guard over every sender. */
data class ChatState(val channel: String, val nextSeq: Long, val seen: Map<ChatRole, Long>) {
    fun guard(): ChatReplayGuard = ChatReplayGuard(channel, seen)

    companion object {
        fun new(channel: String) = ChatState(channel, 0, emptyMap())
    }
}

/** An opened chat line (chatCrypto's ChatMessage, plain text and notices). */
data class OpenedChatLine(val from: ChatRole, val seq: Long, val text: String, val notice: String?)

/** The parts of a v2 envelope a reader needs after the shape check. */
data class ChatEnvelopeV2Header(val from: ChatRole, val seq: Long, val sig: String)

object ChatProtocolV2 {
    const val CHAT_KEY_BYTES = 32
    const val CHAT_MSG_TYPE = "chat.msg"
    const val CHAT_BODY_MAX_BYTES = 16 * 1024
    const val CHAT_TEXT_MAX_BYTES = 2000
    const val MAX_SAFE_INTEGER = 9007199254740991L
    const val MAX_TRADE_LEN = 256

    /** apps/web/src/chat/notices.ts (COPY-UNSIGNED P-020): a reader shows its own copy of the wording. */
    val CHAT_NOTICES: Map<String, String> = mapOf(
        "proof-code-hidden" to "Automated proof check: the trade code was covered in this proof.",
    )

    private val BUCKETS = intArrayOf(256, 1024, 4096, 16384, 65536)
    private const val MAX_PADDED = 65536
    internal const val NONCE_LEN = 24
    internal const val MAC_LEN = 16
    internal val CT_LENS = BUCKETS.map { it + MAC_LEN }.toSet()
    internal const val WRAP_LEN = CHAT_KEY_BYTES + ChatSodium.SEAL_BYTES

    private const val TKH_DOMAIN = "x2f/chat-key/v1\u0000"
    private const val AD_DOMAIN = "x2f/chat/v2\u0000"
    private const val ENVELOPE_DOMAIN = "x2f/chat-envelope/v2\u0000"
    private const val RECORD_DOMAIN = "x2f/chat-key-record/v1\u0000"
    private const val IDENTITY_DOMAIN = "x2f/chat-identity/v1\u0000"

    val ENVELOPE_V2_KEYS = listOf("v", "trade", "from", "seq", "nonce", "ct", "sig")
    val KEY_RECORD_KEYS = listOf("v", "chat", "tkh", "by", "wrapBuyer", "wrapSeller", "sig")

    private val CANONICAL_B64 = Regex("^(?:[A-Za-z0-9+/]{4})*(?:[A-Za-z0-9+/]{2}==|[A-Za-z0-9+/]{3}=)?$")
    private val LOOSE_B64 = Regex("^[A-Za-z0-9+/]*={0,2}$")
    private val LOWER_HEX = Regex("^[0-9a-f]*$")
    private val HEX = Regex("^[0-9a-f]+$")
    internal val TKH_HEX = Regex("^[0-9a-f]{64}$")
    private val TRADE = Regex("^[\\x21-\\x7e]{1,256}$")
    private val BIGINT_DEC = Regex("^-?(?:0|[1-9]\\d*)$")
    private const val MAX_DEPTH = 64

    internal fun b64Len(bytes: Int) = 4 * ((bytes + 2) / 3)

    fun isValidTrade(t: String): Boolean = TRADE.matches(t)

    // ── channel and identity proof ──────────────────────────────────────

    /** channelFor(code, 'chat'): HKDF-SHA256(normalized code, salt empty, info) → 10 bytes → Crockford base32. */
    fun chatChannel(code: String): String = channelFor(code, "chat")

    fun channelFor(code: String, kind: String): String {
        val normalized = normalizeTradeCode(code) ?: throw typeError("channelFor: invalid trade code")
        require(kind in setOf("escrow", "signals", "chat")) { "channelFor: unknown channel kind" }
        val prk = hmac(ByteArray(32), normalized.toByteArray(Charsets.UTF_8))
        val okm = hmac(prk, "x2f/relay-channel/v1/$kind".toByteArray(Charsets.UTF_8) + byteArrayOf(1))
        var n = java.math.BigInteger(1, okm.copyOfRange(0, 10))
        val alphabet = "0123456789ABCDEFGHJKMNPQRSTVWXYZ"
        val raw = CharArray(16)
        for (i in 15 downTo 0) {
            raw[i] = alphabet[n.toInt() and 31]
            n = n.shiftRight(5)
        }
        val s = String(raw)
        return "${s.substring(0, 4)}-${s.substring(4, 8)}-${s.substring(8, 12)}-${s.substring(12, 16)}"
    }

    private fun hmac(key: ByteArray, data: ByteArray): ByteArray =
        Mac.getInstance("HmacSHA256").apply { init(SecretKeySpec(key, "HmacSHA256")) }.doFinal(data)

    /** chatIdentityProofBytes (packages/trade/src/chat.ts). */
    fun chatIdentityProofBytes(chat: String, role: ChatRole, signPublic: String, boxPublic: String): ByteArray {
        val code = normalizeTradeCode(chat) ?: throw typeError("chatIdentityProofBytes: invalid chat code")
        if (role == ChatRole.MOD) throw typeError("chatIdentityProofBytes: role must be buyer or seller")
        if (!TKH_HEX.matches(signPublic) || !TKH_HEX.matches(boxPublic)) throw typeError("chatIdentityProofBytes: keys must be 32 bytes lower-case hex")
        return "$IDENTITY_DOMAIN$code\u0000${role.wire}\u0000$signPublic$boxPublic".toByteArray(Charsets.UTF_8)
    }

    /** signChatIdentity: the hex proof for `POST /v1/chats/:chat/identity`. */
    fun signChatIdentity(me: ChatIdentity, chat: String, role: ChatRole): String =
        ChatSodium.ed25519Sign(signerSecret(me), chatIdentityProofBytes(chat, role, me.signPublic, me.boxPublic)).hex()

    // ── padding ─────────────────────────────────────────────────────────

    fun pad(data: ByteArray): ByteArray {
        if (data.size + 1 > MAX_PADDED) throw ChatProtocolException("too-large", "Plaintext too large")
        val bucket = BUCKETS.first { it >= data.size + 1 }
        val out = ByteArray(bucket)
        System.arraycopy(data, 0, out, 0, data.size)
        out[data.size] = 0x80.toByte()
        return out
    }

    fun unpad(data: ByteArray): ByteArray {
        if (data.size !in BUCKETS) throw bad("Invalid plaintext: bad padding")
        var i = data.size - 1
        while (i >= 0 && data[i].toInt() == 0) i--
        if (i < 0 || data[i] != 0x80.toByte()) throw bad("Invalid plaintext: bad padding")
        // The bucket must be the smallest that fits, exactly as pad() chooses.
        if (BUCKETS.first { it >= i + 1 } != data.size) throw bad("Invalid plaintext: bucket too large")
        return data.copyOfRange(0, i)
    }

    // ── strict decoding ─────────────────────────────────────────────────

    fun hexField(v: JsonElement?, len: Int, field: String): ByteArray {
        val s = v.stringOrNull()
        if (s == null || s.length != len * 2 || !LOWER_HEX.matches(s)) throw bad("Invalid $field: expected $len bytes lower-case hex")
        return s.unhex()
    }

    fun b64Field(v: JsonElement?, okLen: (Int) -> Boolean, maxChars: Int, field: String): ByteArray {
        val s = v.stringOrNull()
        if (s == null || s.length > maxChars || !CANONICAL_B64.matches(s)) throw bad("Invalid $field: bad base64")
        val bytes = try {
            Base64.getDecoder().decode(s)
        } catch (_: IllegalArgumentException) {
            throw bad("Invalid $field: bad base64")
        }
        if (Base64.getEncoder().encodeToString(bytes) != s) throw bad("Invalid $field: non-canonical base64")
        if (!okLen(bytes.size)) throw bad("Invalid $field: bad length")
        return bytes
    }

    /** participantKeys: valid hex keys and boxPublic is the X25519 conversion of signPublic. */
    fun participantKeys(p: ChatPublicKeys, field: String): Pair<ByteArray, ByteArray> {
        val sign = hexField(JsonPrimitive(p.signPublic), 32, "$field.signPublic")
        val box = hexField(JsonPrimitive(p.boxPublic), 32, "$field.boxPublic")
        val derived = try {
            ChatSodium.ed25519PublicToX25519(sign)
        } catch (_: ChatSodium.ChatSodiumException) {
            throw bad("Invalid $field.signPublic")
        }
        if (!MessageDigest.isEqual(derived, box)) throw bad("Invalid $field: boxPublic does not match signPublic")
        return sign to box
    }

    /** RFC 8259 number syntax: what JSON.parse reads as a number (never `1.0D`, `5d`, `0x1p0`, `NaN`, `+1`, `.5`). */
    private val JSON_NUMBER = Regex("^-?(?:0|[1-9][0-9]*)(?:\\.[0-9]+)?(?:[eE][+-]?[0-9]+)?$")

    /**
     * The value of a JSON number, as JSON.parse reads it; null for anything else. Kotlin's parser keeps an
     * unquoted token such as `5d` or `0x1p0` as a literal and Java's parseDouble accepts it, so the syntax is
     * checked first: the web never gets that far (JSON.parse refuses the frame).
     */
    fun jsonNumber(v: JsonElement?): Double? {
        val p = v as? JsonPrimitive ?: return null
        if (p.isString || p is JsonNull || !JSON_NUMBER.matches(p.content)) return null
        return p.content.toDoubleOrNull()
    }

    /** isValidSeq on a JSON value: a non-negative safe integer that is not -0. */
    fun seqOf(v: JsonElement?): Long? {
        val d = jsonNumber(v) ?: return null
        if (!d.isFinite() || d != Math.floor(d) || d < 0 || d > MAX_SAFE_INTEGER.toDouble()) return null
        if (d == 0.0 && 1.0 / d < 0) return null
        return d.toLong()
    }

    internal fun numberIs(v: JsonElement?, n: Double): Boolean = jsonNumber(v) == n

    internal fun jsonUtf8Size(o: JsonElement): Int = canonicalJson(o).toByteArray(Charsets.UTF_8).size

    // ── TK, tkh, wraps ──────────────────────────────────────────────────

    private fun assertKey(tk: ByteArray, where: String) {
        if (tk.size != CHAT_KEY_BYTES) throw typeError("$where: the chat key must be 32 bytes")
    }

    /** `tkh`: lower-case hex BLAKE2b-256("x2f/chat-key/v1\0" || TK). */
    fun chatKeyHash(tk: ByteArray): String {
        assertKey(tk, "chatKeyHash")
        val msg = TKH_DOMAIN.toByteArray(Charsets.UTF_8) + tk
        try {
            return ChatSodium.blake2b(32, msg).hex()
        } finally {
            msg.fill(0)
        }
    }

    /** TK sealed to one member's X25519 key, as canonical base64 (80 bytes). */
    fun wrapChatKey(boxPublic: String, tk: ByteArray): String = wrapChatKeyWith(boxPublic, tk, ChatSodium.randomBytes(32))

    /** Test seam (golden vectors): the wrap with a pinned ephemeral key. Production always takes fresh randomness. */
    internal fun wrapChatKeyWith(boxPublic: String, tk: ByteArray, ephemeralSecret: ByteArray): String {
        assertKey(tk, "wrapChatKey")
        if (!TKH_HEX.matches(boxPublic)) throw typeError("sealTo: invalid boxPublic")
        val sealed = try {
            ChatSodium.boxSealWith(tk, boxPublic.unhex(), ephemeralSecret)
        } catch (_: ChatSodium.ChatSodiumException) {
            throw typeError("sealTo: boxPublic is a low-order point")
        }
        return Base64.getEncoder().encodeToString(sealed)
    }

    /** openSealed with a chat identity's box keys: `not-for-me` for any box it does not open. */
    fun openSealed(boxPublic: String, boxSecret: ByteArray, sealed: ByteArray): ByteArray {
        if (!TKH_HEX.matches(boxPublic)) throw typeError("openSealed: invalid boxPublic")
        if (boxSecret.size != 32 || !MessageDigest.isEqual(ChatSodium.x25519Base(boxSecret), boxPublic.unhex())) {
            throw typeError("openSealed: boxSecret does not match boxPublic")
        }
        if (sealed.size < ChatSodium.SEAL_BYTES) throw ChatProtocolException("not-for-me", "sealed box too short")
        return try {
            ChatSodium.boxSealOpen(sealed, boxPublic.unhex(), boxSecret)
        } catch (_: ChatSodium.ChatSodiumException) {
            throw ChatProtocolException("not-for-me", "sealed box does not open with this key")
        }
    }

    /** unwrapChatKey: opens a member's wrap and checks it against the pinned `tkh`. */
    fun unwrapChatKey(me: ChatIdentity, wrap: JsonElement?, tkh: String): ByteArray {
        val bytes = b64Field(wrap, { it == WRAP_LEN }, b64Len(WRAP_LEN), "wrap")
        val want = hexField(JsonPrimitive(tkh), 32, "tkh")
        val tk = openSealed(me.boxPublic, me.boxSecret, bytes)
        if (tk.size != CHAT_KEY_BYTES || !MessageDigest.isEqual(chatKeyHash(tk).unhex(), want)) {
            tk.fill(0)
            throw bad("Invalid wrap: the chat key does not match tkh")
        }
        return tk
    }

    // ── envelope v2 ─────────────────────────────────────────────────────

    fun additionalData(trade: String, from: ChatRole, seq: Long): ByteArray =
        "$AD_DOMAIN$trade\u0000${from.wire}\u0000$seq".toByteArray(Charsets.UTF_8)

    fun envelopeMessage(trade: String, from: ChatRole, seq: Long, nonce: String, ct: String): ByteArray =
        (ENVELOPE_DOMAIN + canonicalJson(envelopeBody(trade, from, seq, nonce, ct))).toByteArray(Charsets.UTF_8)

    private fun envelopeBody(trade: String, from: ChatRole, seq: Long, nonce: String, ct: String) = JsonObject(
        linkedMapOf(
            "v" to JsonPrimitive(2),
            "trade" to JsonPrimitive(trade),
            "from" to JsonPrimitive(from.wire),
            "seq" to JsonPrimitive(seq),
            "nonce" to JsonPrimitive(nonce),
            "ct" to JsonPrimitive(ct),
        ),
    )

    /** signerSecret: the identity's secret signs as its own signPublic, or it never signs. */
    internal fun signerSecret(me: ChatIdentity): ByteArray {
        if (!TKH_HEX.matches(me.signPublic)) throw typeError("invalid signPublic")
        if (me.signSecret.size != 64 || !MessageDigest.isEqual(me.signSecret.copyOfRange(32, 64), me.signPublic.unhex())) {
            throw typeError("signSecret does not match signPublic")
        }
        return me.signSecret
    }

    /**
     * sealChat: the padded canonical `{type, payload}` under TK (XChaCha20-Poly1305, AD for (trade,
     * from, seq)), signed Ed25519 by [me]. [nonce] is fresh randomness unless a test pins it.
     */
    fun sealChat(trade: String, from: ChatRole, seq: Long, type: String, payload: JsonElement, tk: ByteArray, me: ChatIdentity): JsonObject =
        sealChatWithNonce(trade, from, seq, type, payload, tk, me, ChatSodium.randomBytes(NONCE_LEN))

    /** Test seam (golden vectors): [sealChat] with a pinned nonce. Production always takes a fresh one. */
    internal fun sealChatWithNonce(
        trade: String,
        from: ChatRole,
        seq: Long,
        type: String,
        payload: JsonElement,
        tk: ByteArray,
        me: ChatIdentity,
        nonce: ByteArray,
    ): JsonObject {
        signerSecret(me)
        if (!isValidTrade(trade)) throw typeError("sealChat: invalid trade")
        if (seq < 0 || seq > MAX_SAFE_INTEGER) throw typeError("sealChat: seq must be a non-negative safe integer")
        assertKey(tk, "sealChat")
        require(nonce.size == NONCE_LEN) { "sealChat: a 24-byte nonce" }
        val plaintext = canonicalJson(JsonObject(mapOf("type" to JsonPrimitive(type), "payload" to payload)))
        val padded = pad(plaintext.toByteArray(Charsets.UTF_8))
        val ct = try {
            ChatSodium.xchacha20poly1305Encrypt(padded, additionalData(trade, from, seq), nonce, tk)
        } finally {
            padded.fill(0)
        }
        val nonceB64 = Base64.getEncoder().encodeToString(nonce)
        val ctB64 = Base64.getEncoder().encodeToString(ct)
        val sig = ChatSodium.ed25519Sign(me.signSecret, envelopeMessage(trade, from, seq, nonceB64, ctB64)).hex()
        return JsonObject(envelopeBody(trade, from, seq, nonceB64, ctB64) + ("sig" to JsonPrimitive(sig)))
    }

    /**
     * checkChatEnvelopeV2 (the API's check, which chatCrypto's open runs first): exact keys, at most
     * 16 KiB as JSON, the field types, then the channel (`wrong-channel`).
     */
    fun checkChatEnvelopeV2(body: JsonElement, channel: String): ChatEnvelopeV2Header {
        fun badEnv(what: String) = ChatProtocolException("bad-envelope", "Invalid $what")
        val o = body as? JsonObject ?: throw badEnv("envelope shape")
        if (o.keys != ENVELOPE_V2_KEYS.toSet()) throw badEnv("envelope shape")
        // A number JSON.stringify could not write (non-finite) is a bad envelope, never an unchecked throw.
        val size = try {
            jsonUtf8Size(o)
        } catch (_: IllegalArgumentException) {
            throw badEnv("envelope")
        }
        if (size > CHAT_BODY_MAX_BYTES) throw ChatProtocolException("too-large", "Envelope too large")
        if (!numberIs(o["v"], 2.0)) throw badEnv("v")
        val trade = o["trade"].stringOrNull() ?: throw badEnv("trade")
        val from = ChatRole.of(o["from"].stringOrNull()) ?: throw badEnv("from")
        val seq = seqOf(o["seq"]) ?: throw badEnv("seq")
        fun b64(v: JsonElement?, max: Int, what: String) {
            val s = v.stringOrNull()
            if (s == null || s.isEmpty() || s.length > max || s.length % 4 != 0 || !LOOSE_B64.matches(s)) throw badEnv(what)
        }
        b64(o["nonce"], 32, "nonce")
        b64(o["ct"], CHAT_BODY_MAX_BYTES, "ct")
        val sig = o["sig"].stringOrNull()
        if (sig == null || sig.length != 128 || !HEX.matches(sig)) throw badEnv("sig")
        if (trade != channel) throw ChatProtocolException("wrong-channel", "Envelope is for another channel")
        return ChatEnvelopeV2Header(from, seq, sig)
    }

    /** The opened `{type, payload}` of a v2 envelope (payload as its canonical JSON tree). */
    data class Opened(val from: ChatRole, val seq: Long, val type: String, val payload: JsonElement)

    /**
     * openChat: shape → wrong-trade → not-participant → encodings → signature → AEAD → padding and
     * canonical parse → replay (the guard is changed only on success, and last).
     */
    fun openChat(e: JsonElement, tk: ByteArray, trade: String, participants: ChatParticipants, guard: ChatReplayGuard): Opened {
        assertKey(tk, "openChat")
        participants.assertDistinct()
        val s = e as? JsonObject
        if (s == null || s.keys != ENVELOPE_V2_KEYS.toSet()) throw bad("Invalid envelope: bad shape")
        if (!numberIs(s["v"], 2.0)) throw bad("Invalid v")
        val t = s["trade"].stringOrNull()
        if (t == null || t.length > MAX_TRADE_LEN) throw bad("Invalid trade")
        val fromWire = s["from"].stringOrNull()
        if (fromWire == null || fromWire.length > 16) throw bad("Invalid from")
        val seq = seqOf(s["seq"]) ?: throw bad("Invalid seq")
        val nonceS = s["nonce"].stringOrNull()
        val ctS = s["ct"].stringOrNull()
        if (nonceS == null || ctS == null || s["sig"].stringOrNull() == null) throw bad("Invalid fields")
        if (t != trade || guard.trade != trade) throw ChatProtocolException("wrong-trade", "Envelope is for another chat")
        val from = ChatRole.of(fromWire) ?: throw ChatProtocolException("not-participant", "Sender is not a participant")
        val (signKey, _) = participantKeys(participants[from], "participants[from]")
        val nonce = b64Field(s["nonce"], { it == NONCE_LEN }, b64Len(NONCE_LEN), "nonce")
        val ct = b64Field(s["ct"], { it in CT_LENS }, b64Len(65536 + MAC_LEN), "ct")
        val sig = hexField(s["sig"], ChatSodium.SIGNATURE_BYTES, "sig")
        if (!ChatSodium.ed25519Verify(sig, envelopeMessage(t, from, seq, nonceS, ctS), signKey)) throw bad("Invalid sig")
        val padded = try {
            ChatSodium.xchacha20poly1305Decrypt(ct, additionalData(t, from, seq), nonce, tk)
        } catch (_: ChatSodium.ChatSodiumException) {
            throw bad("Invalid ct: decryption failed")
        }
        val inner = try {
            parsePlaintext(padded)
        } catch (_: Exception) {
            throw bad("Invalid plaintext")
        } finally {
            padded.fill(0)
        }
        if (!guard.accept(from, seq)) throw ChatProtocolException("replay", "Sequence number already seen")
        return Opened(from, seq, inner.first, inner.second)
    }

    /** parsePlaintext: strict UTF-8, exactly `{type, payload}`, a decodable payload, and canonical text only. */
    fun parsePlaintext(padded: ByteArray): Pair<String, JsonElement> {
        val text = strictUtf8(unpad(padded))
        requireJsonTextDepth(text)
        val parsed = Json.parseToJsonElement(text) as? JsonObject ?: error("bad inner shape")
        if (parsed.keys != setOf("type", "payload")) error("bad inner shape")
        val type = parsed["type"].stringOrNull() ?: error("bad inner shape")
        val payload = parsed.getValue("payload")
        checkDecodable(payload, 0)
        // Rejects duplicate keys, key order, whitespace, escapes, number forms and a BOM.
        if (canonicalJson(parsed) != text) error("non-canonical plaintext")
        return type to payload
    }

    /** decodePayload's checks (payload.ts): finite numbers (not -0), bigint tags exact, depth ≤ 64. */
    private fun checkDecodable(v: JsonElement, depth: Int) {
        when (v) {
            is JsonNull -> Unit
            is JsonPrimitive -> if (!v.isString && v.content != "true" && v.content != "false") {
                val d = v.content.toDouble()
                require(d.isFinite() && !(d == 0.0 && 1.0 / d < 0)) { "payload: bad number" }
                jsNumber(v.content)
            }
            is JsonArray -> {
                require(depth + 1 <= MAX_DEPTH) { "payload: nested too deeply" }
                v.forEach { checkDecodable(it, depth + 1) }
            }
            is JsonObject -> {
                if (v.containsKey("__t")) {
                    val tv = v["v"].stringOrNull()
                    require(v.size == 2 && v["__t"].stringOrNull() == "bigint" && tv != null && BIGINT_DEC.matches(tv) && tv != "-0") { "payload: bad tag" }
                    return
                }
                require(depth + 1 <= MAX_DEPTH) { "payload: nested too deeply" }
                v.values.forEach { checkDecodable(it, depth + 1) }
            }
        }
    }

    private fun strictUtf8(b: ByteArray): String = try {
        Charsets.UTF_8.newDecoder()
            .onMalformedInput(CodingErrorAction.REPORT)
            .onUnmappableCharacter(CodingErrorAction.REPORT)
            .decode(ByteBuffer.wrap(b)).toString()
    } catch (e: CharacterCodingException) {
        throw IllegalArgumentException("bad utf-8", e)
    }

    // ── chat lines (chatCrypto.ts) ──────────────────────────────────────

    /** The seq to seal with: never one this device has already seen from itself. */
    fun nextSeqOf(state: ChatState, role: ChatRole): Long {
        val seenOwn = state.seen[role]
        val seq = if (seenOwn != null && seenOwn >= state.nextSeq) seenOwn + 1 else state.nextSeq
        if (seq + 1 > MAX_SAFE_INTEGER) throw ChatProtocolException("bad-state", "Sequence exhausted")
        return seq
    }

    /** sealChatMessage (v2, under TK): returns the envelope and the state to persist BEFORE posting it. */
    fun sealChatMessage(role: ChatRole, me: ChatIdentity, state: ChatState, text: String, tk: ByteArray): Pair<JsonObject, ChatState> =
        sealChatMessageWithNonce(role, me, state, text, tk, ChatSodium.randomBytes(NONCE_LEN))

    /** Test seam (golden vectors): a pinned nonce. */
    internal fun sealChatMessageWithNonce(role: ChatRole, me: ChatIdentity, state: ChatState, text: String, tk: ByteArray, nonce: ByteArray): Pair<JsonObject, ChatState> =
        sealInner(role, me, state, JsonObject(mapOf("text" to JsonPrimitive(checkChatText(text)))), tk, nonce)

    /** sealChatNotice: a fixed notice in exactly its wording. */
    fun sealChatNotice(role: ChatRole, me: ChatIdentity, state: ChatState, notice: String, tk: ByteArray): Pair<JsonObject, ChatState> =
        sealChatNoticeWithNonce(role, me, state, notice, tk, ChatSodium.randomBytes(NONCE_LEN))

    /** Test seam (golden vectors): a pinned nonce. */
    internal fun sealChatNoticeWithNonce(role: ChatRole, me: ChatIdentity, state: ChatState, notice: String, tk: ByteArray, nonce: ByteArray): Pair<JsonObject, ChatState> {
        val words = CHAT_NOTICES[notice] ?: throw typeError("sealChatNotice: unknown notice")
        return sealInner(role, me, state, JsonObject(mapOf("text" to JsonPrimitive(checkChatText(words)), "notice" to JsonPrimitive(notice))), tk, nonce)
    }

    private fun sealInner(role: ChatRole, me: ChatIdentity, state: ChatState, payload: JsonObject, tk: ByteArray, nonce: ByteArray): Pair<JsonObject, ChatState> {
        if (role == ChatRole.MOD) throw typeError("sealChatMessage: role must be buyer or seller")
        val seq = nextSeqOf(state, role)
        val envelope = sealChatWithNonce(state.channel, role, seq, CHAT_MSG_TYPE, payload, tk, me, nonce)
        if (jsonUtf8Size(envelope) > CHAT_BODY_MAX_BYTES) throw ChatProtocolException("too-large", "Message is too long")
        return envelope to state.copy(nextSeq = seq + 1)
    }

    /**
     * openChatMessage (v2): the API's shape check, openChat, then the line rules: a moderator line only
     * while [modMayPost]; `chat.msg` with exactly `{text}`, or `{text, notice}` (a trader's, a known
     * notice in exactly its words; the reader's own copy is returned). Returns the line and the guard
     * after it; [state] is not changed.
     */
    fun openChatMessage(body: JsonElement, state: ChatState, participants: ChatParticipants, tk: ByteArray, modMayPost: Boolean): Pair<OpenedChatLine, ChatReplayGuard> {
        checkChatEnvelopeV2(body, state.channel)
        val guard = state.guard()
        val opened = openChat(body, tk, state.channel, participants, guard)
        if (opened.from == ChatRole.MOD && !modMayPost) throw ChatProtocolException("mod-not-allowed", "Moderator messages are shown only in a dispute")
        val notChat = ChatProtocolException("bad-message", "Not a chat message")
        if (opened.type == "proof.attached") throw ChatProtocolException("unsupported", "Proofs are not shown on this client yet")
        val p = opened.payload as? JsonObject
        if (opened.type != CHAT_MSG_TYPE || p == null || !p.containsKey("text")) throw notChat
        val packaged = p.size == 2 && p.containsKey("pay")
        val noticed = p.size == 2 && p.containsKey("notice")
        if (!packaged && !noticed && p.size != 1) throw notChat
        val text = p["text"].stringOrNull()?.let { runCatching { checkChatText(it) }.getOrNull() } ?: throw notChat
        if (noticed) {
            val id = p["notice"].stringOrNull()
            val words = id?.let { CHAT_NOTICES[it] }
            if (opened.from == ChatRole.MOD || words == null || text != words) throw notChat
            return OpenedChatLine(opened.from, opened.seq, words, id) to guard
        }
        if (packaged) {
            // The web shows a checked package (payFields.ts) only while the escrow is secured; this client
            // does not port that table yet, so it never shows the sender's text in place of the boxes.
            if (opened.from == ChatRole.MOD) throw notChat
            throw ChatProtocolException("unsupported", "Payment details packages are not shown on this client yet")
        }
        return OpenedChatLine(opened.from, opened.seq, text, null) to guard
    }

    // ── chat text (chatCrypto.ts checkChatText) ─────────────────────────

    private const val HIDDEN_CLASS = "[\\p{Cf}\\p{Cc}\\u034f\\u115f\\u1160\\u3164\\uffa0\\x{E0000}-\\x{E007F}]"
    private val HIDDEN = Regex(HIDDEN_CLASS)
    private val FORBIDDEN = Regex("(?![\\t\\n\\u061c\\u200c-\\u200f])$HIDDEN_CLASS")

    /** ECMAScript String.prototype.trim's WhiteSpace and LineTerminator. */
    private fun isJsSpace(c: Char): Boolean = c in '\u0009'..'\u000d' || c == ' ' || c == ' ' || c == ' ' ||
        c in ' '..' ' || c == ' ' || c == ' ' || c == ' ' || c == ' ' || c == '　' || c == '﻿'

    private fun hasLoneSurrogate(s: String): Boolean {
        var i = 0
        while (i < s.length) {
            val c = s[i]
            if (c.isHighSurrogate()) {
                if (i + 1 < s.length && s[i + 1].isLowSurrogate()) i++ else return true
            } else if (c.isLowSurrogate()) return true
            i++
        }
        return false
    }

    /** Returns [text] unchanged, or throws `bad-text` / `too-large` exactly where the web does. */
    fun checkChatText(text: String): String {
        if (HIDDEN.replace(text, "").all { isJsSpace(it) }) throw ChatProtocolException("bad-text", "Message is empty")
        if (FORBIDDEN.containsMatchIn(text) || hasLoneSurrogate(text)) throw ChatProtocolException("bad-text", "Message has characters that are not allowed")
        if (text.toByteArray(Charsets.UTF_8).size > CHAT_TEXT_MAX_BYTES) throw ChatProtocolException("too-large", "Message is too long")
        return text
    }

    // ── key record (`x2f/chat-key-record/v1`) ───────────────────────────

    /** makeChatKeyRecord: TK locked to the buyer's and the seller's attested chat identities, signed by [by]. */
    fun makeChatKeyRecord(chat: String, by: ChatRole, tk: ByteArray, me: ChatIdentity, participants: ChatParticipants): JsonObject =
        makeChatKeyRecordPinned(chat, by, tk, me, participants, ChatSodium.randomBytes(32), ChatSodium.randomBytes(32))

    /** Test seam (golden vectors): the record with pinned ephemeral keys for its two wraps. */
    internal fun makeChatKeyRecordPinned(
        chat: String,
        by: ChatRole,
        tk: ByteArray,
        me: ChatIdentity,
        participants: ChatParticipants,
        ephemeralBuyer: ByteArray,
        ephemeralSeller: ByteArray,
    ): JsonObject {
        if (!isValidTrade(chat)) throw typeError("makeChatKeyRecord: invalid chat")
        if (by == ChatRole.MOD) throw typeError("makeChatKeyRecord: by must be buyer or seller")
        assertKey(tk, "makeChatKeyRecord")
        if (me.signPublic != participants[by].signPublic) throw typeError("makeChatKeyRecord: identity does not match the participant")
        signerSecret(me)
        for (r in ChatRole.entries) participantKeys(participants[r], r.wire)
        val body = JsonObject(
            linkedMapOf(
                "v" to JsonPrimitive(1),
                "chat" to JsonPrimitive(chat),
                "tkh" to JsonPrimitive(chatKeyHash(tk)),
                "by" to JsonPrimitive(by.wire),
                "wrapBuyer" to JsonPrimitive(wrapChatKeyWith(participants.buyer.boxPublic, tk, ephemeralBuyer)),
                "wrapSeller" to JsonPrimitive(wrapChatKeyWith(participants.seller.boxPublic, tk, ephemeralSeller)),
            ),
        )
        val sig = ChatSodium.ed25519Sign(me.signSecret, (RECORD_DOMAIN + canonicalJson(body)).toByteArray(Charsets.UTF_8)).hex()
        return JsonObject(body + ("sig" to JsonPrimitive(sig)))
    }

    /** verifyChatKeyRecord: shape, fields and its creator's signature (the creator's ATTESTED key). */
    fun verifyChatKeyRecord(raw: JsonElement, chat: String, participants: ChatParticipants): JsonObject {
        val s = raw as? JsonObject
        if (s == null || s.keys != KEY_RECORD_KEYS.toSet()) throw bad("Invalid key record: bad shape")
        val by = ChatRole.of(s["by"].stringOrNull())
        val wrapOk = { v: JsonElement? -> runCatching { b64Field(v, { it == WRAP_LEN }, b64Len(WRAP_LEN), "wrap") }.isSuccess }
        val ok = numberIs(s["v"], 1.0) && s["chat"].stringOrNull() == chat && s["tkh"].stringOrNull()?.let { TKH_HEX.matches(it) } == true &&
            (by == ChatRole.BUYER || by == ChatRole.SELLER) && wrapOk(s["wrapBuyer"]) && wrapOk(s["wrapSeller"])
        if (!ok) throw bad("Invalid key record")
        val (pk, _) = participantKeys(participants[by!!], "key record signer")
        val sig = hexField(s["sig"], ChatSodium.SIGNATURE_BYTES, "key record.sig")
        val body = JsonObject(s.filterKeys { it != "sig" })
        if (!ChatSodium.ed25519Verify(sig, (RECORD_DOMAIN + canonicalJson(body)).toByteArray(Charsets.UTF_8), pk)) throw bad("Invalid key record.sig")
        return s
    }

    /** openChatKeyRecord: this trader's own copy of TK from a verified record, checked against its tkh. */
    fun openChatKeyRecord(record: JsonObject, role: ChatRole, me: ChatIdentity): ByteArray {
        val wrap = when (role) {
            ChatRole.BUYER -> record["wrapBuyer"]
            ChatRole.SELLER -> record["wrapSeller"]
            ChatRole.MOD -> throw typeError("openChatKeyRecord: a trader's copy")
        }
        return unwrapChatKey(me, wrap, record["tkh"].stringOrNull() ?: throw bad("Invalid key record"))
    }

    /** chatKeyOf: verify against the ATTESTED participants, then open this trader's copy. */
    fun chatKeyOf(raw: JsonElement, channel: String, role: ChatRole, me: ChatIdentity, participants: ChatParticipants): ByteArray =
        openChatKeyRecord(verifyChatKeyRecord(raw, channel, participants), role, me)
}

internal fun JsonElement?.stringOrNull(): String? = (this as? JsonPrimitive)?.takeIf { it.isString }?.content

internal fun ByteArray.hex(): String = joinToString("") { "%02x".format(it.toInt() and 0xff) }

internal fun String.unhex(): ByteArray {
    require(length % 2 == 0 && all { it in '0'..'9' || it in 'a'..'f' || it in 'A'..'F' }) { "bad hex" }
    return ByteArray(length / 2) { i -> ((Character.digit(this[i * 2], 16) shl 4) or Character.digit(this[i * 2 + 1], 16)).toByte() }
}
