package com.x2f.demo.core.crypto

import com.x2f.demo.core.security.canonicalJson
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import java.security.MessageDigest
import java.time.LocalDate
import java.time.ZoneOffset
import java.util.Base64

/*
 * The web's private moderator lanes and the dispute statements a trader checks, ported 1:1
 * (Bamove6969/X2F origin/main, docs/security/private-mod-chat-2026-11-27.md):
 *  - packages/protocol/src/chatV2.ts  privateKeyHash, wrap/unwrapPrivateKey, the lane record
 *                                     (make/verify/openPrivateLaneRecord), envelope v3 (sealPrivate /
 *                                     openPrivate), makeChatGrant / verifyChatGrant, verifyGrantAccepted,
 *                                     verifyDisputeNotice (and the moderator's makers, for tests)
 *  - apps/web/src/chat/chatCrypto.ts  laneKeyOf, sealLaneMessage, openLaneMessage (LaneState)
 *
 * In a dispute the moderator may talk to ONE trader. The moderation process keeps a lane key PK per
 * trader (32 random bytes; never held by the API or the other trader) and hands this trader its own in a
 * lane record `{v:1, chat, to, pkh, wrap, sig}` signed by the chat's ATTESTED moderator identity, PK
 * sealed to this trader's attested box key. A lane message is envelope v3 `{v:3, trade, from, to, seq,
 * nonce, ct, sig}` under PK (`from` is 'mod' or `to`), seq per (from, to) lane, kept in the lane's own
 * state (a [ChatState]: next seq and guard), apart from the shared one. Only plain text (`chat.msg`
 * exactly `{text}`) and the moderator's private mode switch (`chat.mode` exactly `{on}`, from 'mod'
 * alone) travel in a lane.
 *
 * Every refusal is a [ChatProtocolException] with the web's own code for the same input (checked
 * against chat-lanes-vectors.json, made by the real web code).
 */
object ChatPrivateLanes {
    const val CHAT_MODE_TYPE = "chat.mode"

    private const val PKH_DOMAIN = "x2f/chat-private-key/v1\u0000"
    private const val LANE_DOMAIN = "x2f/chat-private-lane/v1\u0000"
    private const val PRIVATE_AD_DOMAIN = "x2f/chat-private/v1\u0000"
    private const val PRIVATE_ENVELOPE_DOMAIN = "x2f/chat-envelope-private/v1\u0000"
    private const val GRANT_DOMAIN = "x2f/chat-grant/v1\u0000"
    private const val NOTICE_DOMAIN = "x2f/chat-dispute-notice/v1\u0000"
    private const val ACCEPTED_DOMAIN = "x2f/chat-grant-accepted/v1\u0000"

    val LANE_RECORD_KEYS = listOf("v", "chat", "to", "pkh", "wrap", "sig")
    val ENVELOPE_V3_KEYS = listOf("v", "trade", "from", "to", "seq", "nonce", "ct", "sig")
    val GRANT_KEYS = listOf("v", "chat", "by", "tkh", "wrap", "disputeAt", "sig")
    val NOTICE_KEYS = listOf("v", "chat", "disputeSeq", "openedAt", "openedBy", "sig")
    val ACCEPTED_KEYS = listOf("v", "chat", "tkh", "grantBy", "grantSig", "sig")

    private val SIG_HEX = Regex("^[0-9a-f]{128}$")
    private val ISO = Regex("^([0-9]{4})-([0-9]{2})-([0-9]{2})T([0-9]{2}):([0-9]{2}):([0-9]{2})(?:\\.([0-9]{3}))?Z$")

    private fun bad(msg: String) = ChatProtocolException("bad-signature", msg)
    private fun typeError(msg: String) = ChatProtocolException("type-error", msg)

    private fun isLane(r: ChatRole?): Boolean = r == ChatRole.BUYER || r == ChatRole.SELLER

    private fun assertKey(k: ByteArray, where: String) {
        if (k.size != ChatProtocolV2.CHAT_KEY_BYTES) throw typeError("$where: the chat key must be 32 bytes")
    }

    // ── pkh and wraps ───────────────────────────────────────────────────

    /** `pkh`: lower-case hex BLAKE2b-256("x2f/chat-private-key/v1\0" || PK), never a tkh for the same bytes. */
    fun privateKeyHash(pk: ByteArray): String {
        assertKey(pk, "privateKeyHash")
        val msg = PKH_DOMAIN.toByteArray(Charsets.UTF_8) + pk
        try {
            return ChatSodium.blake2b(32, msg).hex()
        } finally {
            msg.fill(0)
        }
    }

    /** Test seam (golden vectors, the fake moderation process): PK sealed to [boxPublic] with a pinned ephemeral key. */
    internal fun wrapPrivateKeyWith(boxPublic: String, pk: ByteArray, ephemeralSecret: ByteArray): String {
        assertKey(pk, "wrapPrivateKey")
        return ChatProtocolV2.wrapChatKeyWith(boxPublic, pk, ephemeralSecret)
    }

    /** unwrapPrivateKey: opens a wrap of PK and checks it against the pinned [pkh] (as unwrapChatKey for TK). */
    fun unwrapPrivateKey(me: ChatIdentity, wrap: JsonElement?, pkh: String): ByteArray {
        val bytes = ChatProtocolV2.b64Field(wrap, { it == ChatProtocolV2.WRAP_LEN }, ChatProtocolV2.b64Len(ChatProtocolV2.WRAP_LEN), "wrap")
        val want = ChatProtocolV2.hexField(JsonPrimitive(pkh), 32, "pkh")
        val pk = ChatProtocolV2.openSealed(me.boxPublic, me.boxSecret, bytes)
        if (pk.size != ChatProtocolV2.CHAT_KEY_BYTES || !MessageDigest.isEqual(privateKeyHash(pk).unhex(), want)) {
            pk.fill(0)
            throw bad("Invalid wrap: the private key does not match pkh")
        }
        return pk
    }

    private fun wrapOk(v: JsonElement?): Boolean = runCatching {
        ChatProtocolV2.b64Field(v, { it == ChatProtocolV2.WRAP_LEN }, ChatProtocolV2.b64Len(ChatProtocolV2.WRAP_LEN), "wrap")
    }.isSuccess

    // ── signed statements (chatV2.ts signStatement / verifyStatement) ───

    private fun sign(domain: String, body: JsonObject, me: ChatIdentity): String =
        ChatSodium.ed25519Sign(ChatProtocolV2.signerSecret(me), (domain + canonicalJson(body)).toByteArray(Charsets.UTF_8)).hex()

    /**
     * verifyStatement: exactly [keys], `v` 1 and [check], then the Ed25519 signature over [domain] + the
     * canonical body (every key but `sig`) by [signer]'s ATTESTED key. Returns the statement as given.
     */
    private fun verifyStatement(
        domain: String,
        raw: JsonElement?,
        keys: List<String>,
        check: (JsonObject) -> Boolean,
        signer: (JsonObject) -> ChatPublicKeys,
        what: String,
    ): JsonObject {
        val s = raw as? JsonObject
        if (s == null || s.size != keys.size || s.keys != keys.toSet()) throw bad("Invalid $what: bad shape")
        if (!ChatProtocolV2.numberIs(s["v"], 1.0) || !check(s)) throw bad("Invalid $what")
        val (pk, _) = ChatProtocolV2.participantKeys(signer(s), "$what signer")
        val sig = ChatProtocolV2.hexField(s["sig"], ChatSodium.SIGNATURE_BYTES, "$what.sig")
        val body = JsonObject(s.filterKeys { it != "sig" })
        val ok = runCatching { ChatSodium.ed25519Verify(sig, (domain + canonicalJson(body)).toByteArray(Charsets.UTF_8), pk) }.getOrDefault(false)
        if (!ok) throw bad("Invalid $what.sig")
        return s
    }

    private fun str(s: JsonObject, k: String): String? = s[k].stringOrNull()
    private fun trader(s: JsonObject, k: String): ChatRole? = ChatRole.of(str(s, k))?.takeIf { isLane(it) }

    // ── ISO times (chatV2.ts isIso: the pattern, then JS Date.parse) ────

    /**
     * The time JS `Date.parse` gives an ISO text the web takes (`isIso`), in ms; null for any other. As
     * V8 reads it: month 1..12, day 1..31 in any month (a day past the month's end rolls over), hour
     * 0..24 (24 only as 24:00:00.000, the next midnight), minute and second 0..59.
     */
    fun isoMs(v: String?): Long? {
        val m = v?.let { ISO.matchEntire(it) } ?: return null
        val g = m.groupValues
        val year = g[1].toInt()
        val month = g[2].toInt()
        val day = g[3].toInt()
        val hour = g[4].toInt()
        val minute = g[5].toInt()
        val second = g[6].toInt()
        val ms = g[7].ifEmpty { "0" }.toInt()
        if (month !in 1..12 || day !in 1..31 || hour !in 0..24 || minute !in 0..59 || second !in 0..59) return null
        if (hour == 24 && (minute != 0 || second != 0 || ms != 0)) return null
        val date = LocalDate.of(year, month, 1).plusDays((day - 1).toLong())
        return date.atStartOfDay().toInstant(ZoneOffset.UTC).toEpochMilli() + ((hour * 60L + minute) * 60L + second) * 1000L + ms
    }

    private fun isIso(v: JsonElement?): Boolean = isoMs(v.stringOrNull()) != null

    // ── the lane record (`x2f/chat-private-lane/v1`) ────────────────────

    /** Test seam (the fake moderation process, golden vectors): the moderator's lane record with a pinned ephemeral key. */
    internal fun makePrivateLaneRecordPinned(chat: String, to: ChatRole, pk: ByteArray, mod: ChatIdentity, participants: ChatParticipants, ephemeral: ByteArray): JsonObject {
        if (!ChatProtocolV2.isValidTrade(chat)) throw typeError("makePrivateLaneRecord: invalid chat")
        if (!isLane(to)) throw typeError("makePrivateLaneRecord: to must be buyer or seller")
        assertKey(pk, "makePrivateLaneRecord")
        if (mod.signPublic != participants.mod.signPublic) throw typeError("makePrivateLaneRecord: identity does not match the participant")
        ChatProtocolV2.signerSecret(mod)
        ChatProtocolV2.participantKeys(participants[to], to.wire)
        val body = JsonObject(
            linkedMapOf(
                "v" to JsonPrimitive(1),
                "chat" to JsonPrimitive(chat),
                "to" to JsonPrimitive(to.wire),
                "pkh" to JsonPrimitive(privateKeyHash(pk)),
                "wrap" to JsonPrimitive(wrapPrivateKeyWith(participants[to].boxPublic, pk, ephemeral)),
            ),
        )
        return JsonObject(body + ("sig" to JsonPrimitive(sign(LANE_DOMAIN, body, mod))))
    }

    /** verifyPrivateLaneRecord: shape, fields and the ATTESTED moderator's signature (only `to` can open the wrap). */
    fun verifyPrivateLaneRecord(raw: JsonElement?, chat: String, participants: ChatParticipants): JsonObject = verifyStatement(
        LANE_DOMAIN, raw, LANE_RECORD_KEYS,
        { s -> str(s, "chat") == chat && trader(s, "to") != null && str(s, "pkh")?.let { ChatProtocolV2.TKH_HEX.matches(it) } == true && wrapOk(s["wrap"]) },
        { participants.mod },
        "lane record",
    )

    /** The verified lane key of this trader: PK and its pkh (the fingerprint to pin). */
    class LaneKey(val pk: ByteArray, val pkh: String) {
        override fun toString(): String = "LaneKey(pkh=$pkh)"
    }

    /**
     * laneKeyOf: the record must be signed by the ATTESTED moderator for this chat's [channel], name THIS
     * trader's lane ([role]), and this identity's copy must hash to its pkh. Any failure throws.
     */
    fun laneKeyOf(raw: JsonElement?, channel: String, role: ChatRole, me: ChatIdentity, participants: ChatParticipants): LaneKey {
        val rec = verifyPrivateLaneRecord(raw, channel, participants)
        if (str(rec, "to") != role.wire) throw bad("the lane record is for the other trader")
        val pkh = str(rec, "pkh")!!
        return LaneKey(unwrapPrivateKey(me, rec["wrap"], pkh), pkh)
    }

    // ── envelope v3 ─────────────────────────────────────────────────────

    fun privateAd(trade: String, from: ChatRole, to: ChatRole, seq: Long): ByteArray =
        "$PRIVATE_AD_DOMAIN$trade\u0000${from.wire}\u0000${to.wire}\u0000$seq".toByteArray(Charsets.UTF_8)

    private fun body3(trade: String, from: ChatRole, to: ChatRole, seq: Long, nonce: String, ct: String) = JsonObject(
        linkedMapOf(
            "v" to JsonPrimitive(3),
            "trade" to JsonPrimitive(trade),
            "from" to JsonPrimitive(from.wire),
            "to" to JsonPrimitive(to.wire),
            "seq" to JsonPrimitive(seq),
            "nonce" to JsonPrimitive(nonce),
            "ct" to JsonPrimitive(ct),
        ),
    )

    private fun envelopeMessage(trade: String, from: ChatRole, to: ChatRole, seq: Long, nonce: String, ct: String): ByteArray =
        (PRIVATE_ENVELOPE_DOMAIN + canonicalJson(body3(trade, from, to, seq, nonce, ct))).toByteArray(Charsets.UTF_8)

    private fun laneSenderOk(from: ChatRole?, to: ChatRole?): Boolean = isLane(to) && (from == ChatRole.MOD || from == to)

    /** sealPrivate (encryptPrivate + signPrivateEnvelope) with a fresh nonce. */
    fun sealPrivate(trade: String, from: ChatRole, to: ChatRole, seq: Long, type: String, payload: JsonElement, pk: ByteArray, me: ChatIdentity): JsonObject =
        sealPrivateWithNonce(trade, from, to, seq, type, payload, pk, me, ChatSodium.randomBytes(ChatProtocolV2.NONCE_LEN))

    /** Test seam (golden vectors, the fake moderation process): [sealPrivate] with a pinned nonce. */
    internal fun sealPrivateWithNonce(
        trade: String,
        from: ChatRole,
        to: ChatRole,
        seq: Long,
        type: String,
        payload: JsonElement,
        pk: ByteArray,
        me: ChatIdentity,
        nonce: ByteArray,
    ): JsonObject {
        ChatProtocolV2.signerSecret(me)
        if (!ChatProtocolV2.isValidTrade(trade)) throw typeError("sealPrivate: invalid trade")
        if (!laneSenderOk(from, to)) throw typeError("sealPrivate: from must be mod or the lane trader")
        if (seq < 0 || seq > ChatProtocolV2.MAX_SAFE_INTEGER) throw typeError("sealPrivate: seq must be a non-negative safe integer")
        assertKey(pk, "sealPrivate")
        require(nonce.size == ChatProtocolV2.NONCE_LEN) { "sealPrivate: a 24-byte nonce" }
        val padded = ChatProtocolV2.pad(canonicalJson(JsonObject(mapOf("type" to JsonPrimitive(type), "payload" to payload))).toByteArray(Charsets.UTF_8))
        val ct = try {
            ChatSodium.xchacha20poly1305Encrypt(padded, privateAd(trade, from, to, seq), nonce, pk)
        } finally {
            padded.fill(0)
        }
        val nonceB64 = Base64.getEncoder().encodeToString(nonce)
        val ctB64 = Base64.getEncoder().encodeToString(ct)
        val sig = ChatSodium.ed25519Sign(me.signSecret, envelopeMessage(trade, from, to, seq, nonceB64, ctB64)).hex()
        return JsonObject(body3(trade, from, to, seq, nonceB64, ctB64) + ("sig" to JsonPrimitive(sig)))
    }

    /** The opened `{type, payload}` of a v3 envelope and its lane. */
    data class OpenedPrivate(val from: ChatRole, val to: ChatRole, val seq: Long, val type: String, val payload: JsonElement)

    /**
     * openPrivate, in openChat's order: shape → wrong-trade → lane (`to` is the lane [pk] is for, `from`
     * is 'mod' or `to`: else not-participant) → sender → encodings → signature → AEAD → padding and
     * canonical parse → replay ([guard] is that lane's own; changed only on success, and last).
     */
    fun openPrivate(e: JsonElement?, pk: ByteArray, trade: String, to: ChatRole, participants: ChatParticipants, guard: ChatReplayGuard): OpenedPrivate {
        assertKey(pk, "openPrivate")
        if (!isLane(to)) throw typeError("openPrivate: invalid lane")
        participants.assertDistinct()
        val s = e as? JsonObject
        if (s == null || s.size != ENVELOPE_V3_KEYS.size || s.keys != ENVELOPE_V3_KEYS.toSet()) throw bad("Invalid envelope: bad shape")
        if (!ChatProtocolV2.numberIs(s["v"], 3.0)) throw bad("Invalid v")
        val t = s["trade"].stringOrNull()
        if (t == null || t.length > ChatProtocolV2.MAX_TRADE_LEN) throw bad("Invalid trade")
        val fromWire = s["from"].stringOrNull()
        if (fromWire == null || fromWire.length > 16) throw bad("Invalid from")
        val seq = ChatProtocolV2.seqOf(s["seq"]) ?: throw bad("Invalid seq")
        val nonceS = s["nonce"].stringOrNull()
        val ctS = s["ct"].stringOrNull()
        if (nonceS == null || ctS == null || s["sig"].stringOrNull() == null) throw bad("Invalid fields")
        if (t != trade || guard.trade != trade) throw ChatProtocolException("wrong-trade", "Envelope is for another chat")
        val from = ChatRole.of(fromWire)
        val toWire = s["to"]
        if (toWire !is JsonPrimitive || !toWire.isString || toWire.content != to.wire || !laneSenderOk(from, to)) {
            throw ChatProtocolException("not-participant", "Envelope is for another lane")
        }
        val (signKey, _) = ChatProtocolV2.participantKeys(participants[from!!], "participants[from]")
        val nonce = ChatProtocolV2.b64Field(s["nonce"], { it == ChatProtocolV2.NONCE_LEN }, ChatProtocolV2.b64Len(ChatProtocolV2.NONCE_LEN), "nonce")
        val ct = ChatProtocolV2.b64Field(s["ct"], { it in ChatProtocolV2.CT_LENS }, ChatProtocolV2.b64Len(65536 + ChatProtocolV2.MAC_LEN), "ct")
        val sig = ChatProtocolV2.hexField(s["sig"], ChatSodium.SIGNATURE_BYTES, "sig")
        if (!ChatSodium.ed25519Verify(sig, envelopeMessage(t, from, to, seq, nonceS, ctS), signKey)) throw bad("Invalid sig")
        val padded = try {
            ChatSodium.xchacha20poly1305Decrypt(ct, privateAd(t, from, to, seq), nonce, pk)
        } catch (_: ChatSodium.ChatSodiumException) {
            throw bad("Invalid ct: decryption failed")
        }
        val inner = try {
            ChatProtocolV2.parsePlaintext(padded)
        } catch (_: Exception) {
            throw bad("Invalid plaintext")
        } finally {
            padded.fill(0)
        }
        if (!guard.accept(from, seq)) throw ChatProtocolException("replay", "Sequence number already seen")
        return OpenedPrivate(from, to, seq, inner.first, inner.second)
    }

    // ── lane lines (chatCrypto.ts) ──────────────────────────────────────

    /** parseLaneState: the lane state is this chat's, with valid seqs. ChatError('bad-state') otherwise. */
    fun checkLaneState(lane: ChatState, channel: String) {
        val ok = lane.channel == channel && lane.nextSeq in 0..ChatProtocolV2.MAX_SAFE_INTEGER &&
            lane.seen.values.all { it in 0..ChatProtocolV2.MAX_SAFE_INTEGER }
        if (!ok) throw ChatProtocolException("bad-state", "Invalid saved lane state")
    }

    /** One opened lane line: plain text, or the moderator's private mode switch ([mode], text ''). */
    data class LaneLine(val from: ChatRole, val to: ChatRole, val seq: Long, val text: String, val mode: Boolean?)

    /**
     * sealLaneMessage: one private line to the moderator in this trader's own lane (v3, from = to =
     * [role]) with the lane's own seq, never one this device already saw from itself in the lane. Returns
     * the envelope and the lane state to persist BEFORE posting it.
     */
    fun sealLaneMessage(role: ChatRole, me: ChatIdentity, channel: String, lane: ChatState, text: String, pk: ByteArray): Pair<JsonObject, ChatState> =
        sealLaneMessageWithNonce(role, me, channel, lane, text, pk, ChatSodium.randomBytes(ChatProtocolV2.NONCE_LEN))

    /** Test seam (golden vectors): a pinned nonce. */
    internal fun sealLaneMessageWithNonce(role: ChatRole, me: ChatIdentity, channel: String, lane: ChatState, text: String, pk: ByteArray, nonce: ByteArray): Pair<JsonObject, ChatState> {
        if (!isLane(role)) throw typeError("sealLaneMessage: role must be buyer or seller")
        val checked = ChatProtocolV2.checkChatText(text)
        checkLaneState(lane, channel)
        val seenOwn = lane.seen[role]
        val seq = if (seenOwn != null && seenOwn >= lane.nextSeq) seenOwn + 1 else lane.nextSeq
        if (seq + 1 > ChatProtocolV2.MAX_SAFE_INTEGER) throw ChatProtocolException("bad-state", "Sequence exhausted")
        val envelope = sealPrivateWithNonce(channel, role, role, seq, ChatProtocolV2.CHAT_MSG_TYPE, JsonObject(mapOf("text" to JsonPrimitive(checked))), pk, me, nonce)
        if (ChatProtocolV2.jsonUtf8Size(envelope) > ChatProtocolV2.CHAT_BODY_MAX_BYTES) throw ChatProtocolException("too-large", "Message is too long")
        return envelope to lane.copy(nextSeq = seq + 1)
    }

    /**
     * openLaneMessage: one v3 envelope of this trader's own lane under [pk], with the lane's own guard. A
     * moderator line without [modMayPost] is `mod-not-allowed` (the guard does not move); anything but
     * plain text or the moderator's `chat.mode` is `bad-message`. Returns the line and the lane state
     * after it; [lane] is not changed.
     */
    fun openLaneMessage(body: JsonElement?, role: ChatRole, channel: String, participants: ChatParticipants, lane: ChatState, pk: ByteArray, modMayPost: Boolean): Pair<LaneLine, ChatState> {
        checkLaneState(lane, channel)
        val size = try {
            ChatProtocolV2.jsonUtf8Size(body ?: JsonNull)
        } catch (_: IllegalArgumentException) {
            throw ChatProtocolException("bad-message", "Envelope too large")
        }
        if (size > ChatProtocolV2.CHAT_BODY_MAX_BYTES) throw ChatProtocolException("bad-message", "Envelope too large")
        // A copy: the guard moves only in this copy, returned on success, so a refusal leaves no trace.
        val guard = lane.guard()
        val opened = openPrivate(body, pk, channel, role, participants, guard)
        if (opened.from == ChatRole.MOD && !modMayPost) throw ChatProtocolException("mod-not-allowed", "Moderator messages are shown only in a dispute")
        val p = opened.payload as? JsonObject
        val after = lane.copy(seen = guard.seen)
        if (opened.type == CHAT_MODE_TYPE) {
            val on = p?.get("on") as? JsonPrimitive
            if (opened.from != ChatRole.MOD || p == null || p.size != 1 || on == null || on.isString || (on.content != "true" && on.content != "false")) {
                throw ChatProtocolException("bad-message", "Not a mode switch")
            }
            return LaneLine(opened.from, opened.to, opened.seq, "", on.content == "true") to after
        }
        if (opened.type != ChatProtocolV2.CHAT_MSG_TYPE || p == null || p.keys != setOf("text")) throw ChatProtocolException("bad-message", "Not a chat message")
        val text = p["text"].stringOrNull()?.let { runCatching { ChatProtocolV2.checkChatText(it) }.getOrNull() }
            ?: throw ChatProtocolException("bad-message", "Not a chat message")
        return LaneLine(opened.from, opened.to, opened.seq, text, null) to after
    }

    // ── dispute grants (`x2f/chat-grant/v1`), acceptances, notices ──────

    /** A verified grant of TK to the moderator: who granted, which key, when (signed), and its own signature. */
    data class Grant(val by: ChatRole, val tkh: String, val disputeAt: String, val sig: String)

    /** makeChatGrant: TK sealed to the ATTESTED moderator's box key, signed by this trader ([by]). */
    fun makeChatGrant(chat: String, by: ChatRole, tk: ByteArray, disputeAt: String, me: ChatIdentity, participants: ChatParticipants): JsonObject =
        makeChatGrantPinned(chat, by, tk, disputeAt, me, participants, ChatSodium.randomBytes(32))

    /** Test seam (golden vectors): the grant with a pinned ephemeral key for its wrap. */
    internal fun makeChatGrantPinned(chat: String, by: ChatRole, tk: ByteArray, disputeAt: String, me: ChatIdentity, participants: ChatParticipants, ephemeral: ByteArray): JsonObject {
        if (!ChatProtocolV2.isValidTrade(chat)) throw typeError("makeChatGrant: invalid chat")
        if (!isLane(by)) throw typeError("makeChatGrant: by must be buyer or seller")
        if (isoMs(disputeAt) == null) throw typeError("makeChatGrant: disputeAt must be an ISO time")
        assertKey(tk, "makeChatGrant")
        if (me.signPublic != participants[by].signPublic) throw typeError("makeChatGrant: identity does not match the participant")
        ChatProtocolV2.signerSecret(me)
        ChatProtocolV2.participantKeys(participants.mod, "mod")
        val body = JsonObject(
            linkedMapOf(
                "v" to JsonPrimitive(1),
                "chat" to JsonPrimitive(chat),
                "by" to JsonPrimitive(by.wire),
                "tkh" to JsonPrimitive(ChatProtocolV2.chatKeyHash(tk)),
                "wrap" to JsonPrimitive(ChatProtocolV2.wrapChatKeyWith(participants.mod.boxPublic, tk, ephemeral)),
                "disputeAt" to JsonPrimitive(disputeAt),
            ),
        )
        return JsonObject(body + ("sig" to JsonPrimitive(sign(GRANT_DOMAIN, body, me))))
    }

    /** verifyChatGrant: shape and the granting trader's ATTESTED signature (no one but the moderator can open the wrap). */
    fun verifyChatGrant(raw: JsonElement?, chat: String, participants: ChatParticipants): Grant {
        val s = verifyStatement(
            GRANT_DOMAIN, raw, GRANT_KEYS,
            { s -> str(s, "chat") == chat && trader(s, "by") != null && str(s, "tkh")?.let { ChatProtocolV2.TKH_HEX.matches(it) } == true && wrapOk(s["wrap"]) && isIso(s["disputeAt"]) },
            { s -> participants[trader(s, "by")!!] },
            "grant",
        )
        return Grant(trader(s, "by")!!, str(s, "tkh")!!, str(s, "disputeAt")!!, str(s, "sig")!!)
    }

    /** A verified moderator acceptance of one grant. */
    data class Accepted(val tkh: String, val grantBy: ChatRole, val grantSig: String)

    /** Test seam (the fake moderation process): the moderator's acceptance of one grant. */
    internal fun makeGrantAccepted(grant: JsonObject, mod: ChatIdentity): JsonObject {
        val body = JsonObject(
            linkedMapOf(
                "v" to JsonPrimitive(1),
                "chat" to grant.getValue("chat"),
                "tkh" to grant.getValue("tkh"),
                "grantBy" to grant.getValue("by"),
                "grantSig" to grant.getValue("sig"),
            ),
        )
        return JsonObject(body + ("sig" to JsonPrimitive(sign(ACCEPTED_DOMAIN, body, mod))))
    }

    fun verifyGrantAccepted(raw: JsonElement?, chat: String, participants: ChatParticipants): Accepted {
        val s = verifyStatement(
            ACCEPTED_DOMAIN, raw, ACCEPTED_KEYS,
            { s ->
                str(s, "chat") == chat && str(s, "tkh")?.let { ChatProtocolV2.TKH_HEX.matches(it) } == true && trader(s, "grantBy") != null &&
                    str(s, "grantSig")?.let { SIG_HEX.matches(it) } == true
            },
            { participants.mod },
            "grant acceptance",
        )
        return Accepted(str(s, "tkh")!!, trader(s, "grantBy")!!, str(s, "grantSig")!!)
    }

    /** A verified dispute notice: who opened the dispute (`buyer`, `seller` or `system`). */
    data class Notice(val disputeSeq: Long, val openedAt: String, val openedBy: String)

    private fun noticeOk(s: JsonObject): Boolean {
        val seq = ChatProtocolV2.seqOf(s["disputeSeq"])
        val by = str(s, "openedBy")
        return seq != null && seq >= 1 && isIso(s["openedAt"]) && (by == "buyer" || by == "seller" || by == "system")
    }

    /** Test seam (the fake moderation process): the moderator's dispute notice. */
    internal fun makeDisputeNotice(chat: String, disputeSeq: Long, openedAt: String, openedBy: String, mod: ChatIdentity): JsonObject {
        val body = JsonObject(
            linkedMapOf(
                "v" to JsonPrimitive(1),
                "chat" to JsonPrimitive(chat),
                "disputeSeq" to JsonPrimitive(disputeSeq),
                "openedAt" to JsonPrimitive(openedAt),
                "openedBy" to JsonPrimitive(openedBy),
            ),
        )
        if (!noticeOk(body)) throw typeError("makeDisputeNotice: invalid fields")
        return JsonObject(body + ("sig" to JsonPrimitive(sign(NOTICE_DOMAIN, body, mod))))
    }

    fun verifyDisputeNotice(raw: JsonElement?, chat: String, participants: ChatParticipants): Notice {
        val s = verifyStatement(NOTICE_DOMAIN, raw, NOTICE_KEYS, { s -> str(s, "chat") == chat && noticeOk(s) }, { participants.mod }, "notice")
        return Notice(ChatProtocolV2.seqOf(s["disputeSeq"])!!, str(s, "openedAt")!!, str(s, "openedBy")!!)
    }
}
