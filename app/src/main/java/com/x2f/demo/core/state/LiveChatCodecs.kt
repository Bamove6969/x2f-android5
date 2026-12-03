package com.x2f.demo.core.state

import com.x2f.demo.core.security.requireJsonTextDepth
import com.x2f.demo.core.crypto.ChatIdentity
import com.x2f.demo.core.crypto.ChatParticipants
import com.x2f.demo.core.crypto.ChatPrivateLanes
import com.x2f.demo.core.crypto.ChatProtocolException
import com.x2f.demo.core.crypto.ChatProtocolV2
import com.x2f.demo.core.crypto.ChatRole
import com.x2f.demo.core.crypto.ChatSodium
import com.x2f.demo.core.crypto.ChatState
import com.x2f.demo.core.network.ChatEnvelopeDto
import com.x2f.demo.core.security.KeystoreVault
import com.x2f.demo.core.security.normalizeTradeCode
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject

/** [LiveChatCodec.seal] cannot seal on this device; nothing was posted. */
class LiveChatUnavailableException(val reason: String) : Exception(reason)

/**
 * The codec the live graph runs while this device cannot hold a chat session (see
 * [ProtocolLiveChatCodec] for what one needs): it opens nothing (every line shows as one this device
 * cannot read) and refuses to seal (`chat-unavailable`), so nothing is ever posted that the web or the
 * moderator could not read.
 */
object UnavailableLiveChatCodec : LiveChatCodec {
    const val REASON = "chat-unavailable"

    override suspend fun seal(chat: String, text: String): JsonObject = throw LiveChatUnavailableException(REASON)

    override suspend fun open(chat: String, envelope: ChatEnvelopeDto): String? = null

    override suspend fun refresh(chat: String): LiveChatStatus = LiveChatStatus(problem = REASON)
}

// ---------------------------------------------------------------------------------------------
// The real codec: envelope v2, byte-for-byte the web's (core/crypto/ChatProtocolV2.kt)
// ---------------------------------------------------------------------------------------------

/**
 * Everything a chat needs that this device must already hold AND have verified itself, never taken
 * from the API alone (web engine.ts):
 *  - [identity]: this device's chat identity, registered for [role] (`POST /v1/chats/:chat/identity`);
 *  - [participants]: the buyer, seller and moderator keys from the moderation attestation, verified
 *    against the pinned `modSigningPublic` (`channels.chat === chatChannel(chat)`, own keys in own slot);
 *  - [tk]: the chat key from the signed key record, verified against [participants] and this
 *    identity's copy checked against its tkh ([ChatProtocolV2.chatKeyOf]); kept in memory only;
 *  - [modMayPost]: a dispute is open (the API's view), so a moderator line may be shown;
 *  - [pk]: this trader's private moderator lane key, from the lane record signed by the ATTESTED
 *    moderator for this channel and this trader's lane, this identity's copy checked against its pinned
 *    pkh (web engine.ts `laneOf`); null while there is none. Kept in memory only.
 */
class LiveChatSession(
    val role: ChatRole,
    val channel: String,
    val identity: ChatIdentity,
    val participants: ChatParticipants,
    val tk: ByteArray,
    val modMayPost: Boolean,
    val pk: ByteArray? = null,
) {
    init {
        require(role != ChatRole.MOD) { "a trader's session" }
        require(participants[role] == identity.publicKeys) { "the identity is not the attested one for this role" }
        require(tk.size == ChatProtocolV2.CHAT_KEY_BYTES) { "the chat key must be 32 bytes" }
        require(pk == null || pk.size == ChatProtocolV2.CHAT_KEY_BYTES) { "the lane key must be 32 bytes" }
    }

    override fun toString(): String = "LiveChatSession(role=$role, channel=$channel)"
}

/** Where sessions come from: null while the chat is not ready on this device (no line is opened or sealed). */
fun interface LiveChatSessionSource {
    suspend fun session(chat: String): LiveChatSession?

    /** A v3 envelope came while the session held no lane key: read the lane on the next refresh. Never a request here. */
    fun wantLane(chat: String) {}
}

/** The narrow vault seam (a fake in unit tests); values are encrypted at rest by [KeystoreVault]. */
interface LiveChatVault {
    /** The value under [key]; null when missing OR permanently undecryptable; throws on a transient failure. */
    fun read(key: String): String?

    /** Whether an entry exists under [key], decryptable or not (tells a lost entry from a missing one). */
    fun contains(key: String): Boolean

    fun write(key: String, value: String)

    fun remove(key: String)
}

fun KeystoreVault.asLiveChatVault(): LiveChatVault {
    val vault = this
    return object : LiveChatVault {
        override fun read(key: String): String? = vault.getSecretOrThrow(key)
        override fun contains(key: String): Boolean = vault.contains(key)
        // commit(), not apply(): the guard and receipts must be on disk before a line is shown or posted.
        override fun write(key: String, value: String) = vault.putSecret(key, value, sync = true)
        override fun remove(key: String) = vault.remove(key, sync = true)
        override fun toString(): String = "KeystoreLiveChatVault"
    }
}

/**
 * This device's chat identities, one per chat, in the vault only (the 32-byte Ed25519 seed as hex;
 * every other key is derived from it). Never written anywhere else.
 */
class LiveChatIdentityStore(private val vault: LiveChatVault) {
    private fun key(chat: String): String = "x2f.chat.identity.v1." + (normalizeTradeCode(chat) ?: throw IllegalArgumentException("not a chat code"))

    /**
     * The stored identity, or null only when no entry exists. An entry that is present but cannot be
     * decrypted (a regenerated Keystore key, a bad GCM tag) or is not a 32-byte hex seed throws
     * [ChatProtocolException] `bad-record`: never treated as absent, so no second identity is made over it.
     */
    fun get(chat: String): ChatIdentity? {
        val k = key(chat)
        val seedHex = vault.read(k) ?: if (vault.contains(k)) throw badRecord() else return null
        if (!SEED_HEX.matches(seedHex)) throw badRecord()
        val seed = ByteArray(32) { i -> seedHex.substring(2 * i, 2 * i + 2).toInt(16).toByte() }
        try {
            return ChatIdentity.fromSeed(seed)
        } finally {
            seed.fill(0)
        }
    }

    private fun badRecord() = ChatProtocolException(BAD_RECORD, "the saved chat identity is unreadable")

    /** The stored identity, or a new one saved first (as the web's store `create`: the first one stays). */
    fun getOrCreate(chat: String): ChatIdentity = getOrCreate(chat) { ChatSodium.randomBytes(32) }

    /** Test seam: a pinned seed. */
    internal fun getOrCreate(chat: String, newSeed: () -> ByteArray): ChatIdentity {
        get(chat)?.let { return it }
        val seed = newSeed()
        try {
            vault.write(key(chat), seed.joinToString("") { "%02x".format(it.toInt() and 0xff) })
        } finally {
            seed.fill(0)
        }
        return get(chat) ?: error("the chat identity was not saved")
    }

    fun erase(chat: String) = vault.remove(key(chat))

    companion object {
        /** A vault entry that exists but cannot be read: fail closed, never start over. */
        const val BAD_RECORD = "bad-record"
        private val SEED_HEX = Regex("^[0-9a-f]{64}$")
    }
}

/**
 * The per-chat ChatState (next seq and ReplayGuard) and a receipt per accepted line, in the vault. A
 * receipt is keyed by the server's envelope id and holds the line's verified sender, seq and signature
 * (web engine.ts `known.get(e.id)`). No message text is ever stored (web engine.ts, owner p11-10): a
 * reload re-reads the chat, and a line the guard already took is shown again only under its own id,
 * for the same sender, seq and signed envelope.
 *
 * Resync: a state that does not yet know this device's highest own seq is [Stored.resyncRequired]: a
 * chat with no record (never read here, or its record lost) and a record that could not be read
 * (corrupt: erased and replaced by a fresh one, [Stored.resetNow] set for the line at hand). The flag is
 * persisted and only [resynced] clears it, so no seal can ever reuse a seq this device already sent.
 */
class LiveChatStateStore(private val vault: LiveChatVault) {
    /** [to]: the private lane of a v3 line (this trader's own role), null for a shared one (web receipt `to`). */
    @Serializable
    data class Receipt(val from: String, val seq: Long, val sig: String, val to: String? = null)

    /** The private lane's own seq counter and guard (web LaneState), apart from the shared ones. */
    @Serializable
    internal data class Lane(val nextSeq: Long = 0, val seen: Map<String, Long> = emptyMap())

    @Serializable
    internal data class Record(
        val channel: String,
        val nextSeq: Long,
        val seen: Map<String, Long> = emptyMap(),
        val receipts: Map<String, Receipt> = emptyMap(),
        val resync: Boolean = false,
        val lane: Lane? = null,
        val privateMode: Boolean = false,
    )

    data class Stored(
        val state: ChatState,
        val receipts: Map<String, Receipt>,
        /** Seals are refused until a cold re-read of the whole chat ([LiveChatStateStore.resynced]). */
        val resyncRequired: Boolean = false,
        /** The saved record was unreadable and was reset just now: the line at hand fails closed. */
        val resetNow: Boolean = false,
        /** The private lane's state (a [ChatState] of this channel: the lane's next seq and its own guard). */
        val lane: ChatState = ChatState.new(state.channel),
        /** The moderator's private mode with this trader: the `on` of the latest `chat.mode` it signed in the lane. */
        val privateMode: Boolean = false,
    )

    private val json = Json { ignoreUnknownKeys = false }

    private fun key(channel: String) = "x2f.chat.state.v2.$channel"

    /** Throws only when the vault itself failed (possibly transient); never for a bad record. */
    fun load(channel: String): Stored {
        val raw = vault.read(key(channel)) ?: return Stored(ChatState.new(channel), emptyMap(), resyncRequired = true)
        return try {
            requireJsonTextDepth(raw)
            val r = json.decodeFromString(Record.serializer(), raw)
            check(r.channel == channel && r.nextSeq in 0..ChatProtocolV2.MAX_SAFE_INTEGER) { "bad saved chat state" }
            val seen = r.seen.mapKeys { (k, _) -> ChatRole.of(k) ?: error("bad saved chat state") }
            check(seen.values.all { it in 0..ChatProtocolV2.MAX_SAFE_INTEGER }) { "bad saved chat state" }
            check(r.receipts.values.all { ChatRole.of(it.from) != null && it.seq >= 0 && (it.to == null || it.to == "buyer" || it.to == "seller") }) { "bad saved chat state" }
            val lane = r.lane?.let { l -> ChatState(channel, l.nextSeq, l.seen.mapKeys { (k, _) -> ChatRole.of(k) ?: error("bad saved chat state") }) } ?: ChatState.new(channel)
            ChatPrivateLanes.checkLaneState(lane, channel)
            Stored(ChatState(channel, r.nextSeq, seen), r.receipts, resyncRequired = r.resync, lane = lane, privateMode = r.privateMode)
        } catch (_: Exception) {
            // Replaced (not just erased), so the resync requirement survives this load.
            val fresh = Stored(ChatState.new(channel), emptyMap(), resyncRequired = true)
            save(fresh)
            fresh.copy(resetNow = true)
        }
    }

    fun save(stored: Stored) {
        val s = stored.state
        require(stored.lane.channel == s.channel) { "the lane state is another chat's" }
        val lane = stored.lane.takeIf { it.nextSeq != 0L || it.seen.isNotEmpty() }?.let { Lane(it.nextSeq, it.seen.mapKeys { e -> e.key.wire }) }
        val r = Record(s.channel, s.nextSeq, s.seen.mapKeys { it.key.wire }, stored.receipts, stored.resyncRequired, lane, stored.privateMode)
        vault.write(key(s.channel), json.encodeToString(Record.serializer(), r))
    }

    /**
     * The caller has just read the whole chat from its start through this codec (every envelope opened,
     * so the guard holds this device's own lines), and [highestOwnSeq] is the highest seq it saw from
     * this device's role, or null for none. Seals may go on from past both. False (still required) when
     * the record turned out unreadable now: what that re-read put in the guard is gone, so it must be done again.
     */
    fun resynced(channel: String, highestOwnSeq: Long?, highestOwnLaneSeq: Long? = null): Boolean {
        require(highestOwnSeq == null || highestOwnSeq in 0 until ChatProtocolV2.MAX_SAFE_INTEGER) { "bad seq" }
        require(highestOwnLaneSeq == null || highestOwnLaneSeq in 0 until ChatProtocolV2.MAX_SAFE_INTEGER) { "bad seq" }
        val stored = load(channel)
        if (stored.resetNow) return false
        val floor = highestOwnSeq?.plus(1) ?: 0
        // The private lane's own seq gets the same floor from this device's own lane lines (seq is per lane).
        val laneFloor = highestOwnLaneSeq?.plus(1) ?: 0
        save(
            stored.copy(
                state = stored.state.copy(nextSeq = maxOf(stored.state.nextSeq, floor)),
                lane = stored.lane.copy(nextSeq = maxOf(stored.lane.nextSeq, laneFloor)),
                resyncRequired = false,
                resetNow = false,
            ),
        )
        return true
    }

    fun erase(channel: String) = vault.remove(key(channel))
}
/**
 * The trade chat codec: seals and opens envelope v2 exactly as the web does (ChatProtocolV2,
 * golden-vector tested both ways), and this trader's private moderator lane, envelope v3
 * (ChatPrivateLanes, web chatCrypto.ts `sealLaneMessage` / `openLaneMessage`). It needs a
 * [LiveChatSession]; without one it behaves as [UnavailableLiveChatCodec] (opens nothing, seals nothing).
 *
 * - open (shared, v2): the envelope's signed `from` must be the server's `senderRole` (both must agree,
 *   as the web); a moderator line only while [LiveChatSession.modMayPost]. A new line passes the guard,
 *   which is saved with a receipt under the server's envelope id BEFORE the text is returned (a reload
 *   never shows a replay). An id with a receipt is shown again only for the same sender, seq and
 *   signature (and verified again); different content under a known id, or a line the chat already
 *   holds served under another id, is refused (the web never reads either). Plain lines and fixed
 *   notices are shown; payment-details packages and proofs are not yet (null). Anything unexpected
 *   fails closed (null).
 * - open (private, v3): only this trader's own lane opens, under the verified lane key with the lane's
 *   own guard (seq is per lane), the same receipt rules (a receipt carries its lane). A v3 envelope
 *   while the session holds no lane key is [LiveChatOpen.NotYet] (the lane is asked for, and the caller's
 *   cursor stops before it, web `LaneNotYet`). Plain text is a private line; the moderator's signed
 *   `chat.mode` sets this trader's private mode (saved) and is a mode line. Never opened under TK, and a
 *   v2 envelope never under the lane key.
 * - seal: plain text only, into this trader's lane (v3) while the moderator's private mode is on (a
 *   dispute open, the lane key held), else the shared chat (v2). The caller's `expectPrivate` (the lane
 *   the draft was written in) must match that, or nothing is sealed (`mode-changed`): a private draft
 *   never goes to the shared chat, a shared one never to the moderator alone. The state is saved after
 *   sealing and BEFORE the envelope is returned for posting, so a seq is never reused. Refused
 *   ([RESYNC_REQUIRED]) until the caller has read the whole chat from its start through [open] and called
 *   [resynced] (once per new, lost or reset state), so both guards know this identity's latest seqs.
 */
class ProtocolLiveChatCodec(
    private val sessions: LiveChatSessionSource,
    private val states: LiveChatStateStore,
) : LiveChatCodec {
    private val lock = Mutex()

    override suspend fun seal(chat: String, text: String): JsonObject = sealLine(chat, text, expectPrivate = null)

    override suspend fun sealLine(chat: String, text: String, expectPrivate: Boolean?): JsonObject {
        val s = sessions.session(chat) ?: throw LiveChatUnavailableException(UnavailableLiveChatCodec.REASON)
        return lock.withLock {
            val stored = states.load(s.channel)
            // A state that does not know this device's highest own seq (new, lost or reset) never seals:
            // only a cold re-read of the whole chat ([resynced]) lets it go on.
            if (stored.resyncRequired) throw LiveChatUnavailableException(RESYNC_REQUIRED)
            val pk = s.pk
            val private = pk != null && s.modMayPost && stored.privateMode
            if (expectPrivate != null && expectPrivate != private) throw LiveChatUnavailableException(MODE_CHANGED)
            try {
                if (private) {
                    val (envelope, lane) = ChatPrivateLanes.sealLaneMessage(s.role, s.identity, s.channel, stored.lane, text, pk!!)
                    states.save(stored.copy(lane = lane))
                    envelope
                } else {
                    val (envelope, next) = ChatProtocolV2.sealChatMessage(s.role, s.identity, stored.state, text, s.tk)
                    states.save(stored.copy(state = next))
                    envelope
                }
            } catch (e: ChatProtocolException) {
                throw LiveChatUnavailableException(e.code)
            }
        }
    }

    override suspend fun open(chat: String, envelope: ChatEnvelopeDto): String? =
        (openLine(chat, envelope) as? LiveChatOpen.Line)?.text

    override suspend fun openLine(chat: String, envelope: ChatEnvelopeDto): LiveChatOpen? {
        val s = sessions.session(chat) ?: return null
        val v3 = isV3(envelope.envelope)
        // A shared (v2) envelope the server files in a private lane: the two disagree, so it is not read.
        if (!v3 && envelope.to != null) return null
        if (v3 && s.pk == null) {
            // web LaneNotYet: no lane key yet; the next refresh reads the lane, and the cursor stops here.
            sessions.wantLane(chat)
            return LiveChatOpen.NotYet
        }
        return lock.withLock {
            try {
                if (v3) openLaneLocked(s, envelope, s.pk!!) else openLocked(s, envelope)
            } catch (e: CancellationException) {
                throw e
            } catch (_: Exception) {
                null
            }
        }
    }

    /** web: the moderator's private mode is on, in an open dispute, with the verified lane key held. */
    override suspend fun privateMode(chat: String): Boolean {
        val s = sessions.session(chat) ?: return false
        if (s.pk == null || !s.modMayPost) return false
        return lock.withLock {
            try {
                val stored = states.load(s.channel)
                !stored.resetNow && stored.privateMode
            } catch (e: CancellationException) {
                throw e
            } catch (_: Exception) {
                false
            }
        }
    }

    /**
     * Call after reading the whole chat from its first envelope through [open] (a cold re-read), with the
     * highest seq seen from this device's role in the shared chat and in its private lane (null for none).
     * Until then [seal] refuses with [RESYNC_REQUIRED], so a seq this device already sent is never sealed again.
     */
    override suspend fun resynced(chat: String, highestOwnSeq: Long?, highestOwnLaneSeq: Long?) {
        val s = sessions.session(chat) ?: throw LiveChatUnavailableException(UnavailableLiveChatCodec.REASON)
        lock.withLock {
            if (!states.resynced(s.channel, highestOwnSeq, highestOwnLaneSeq)) throw LiveChatUnavailableException(RESYNC_REQUIRED)
        }
    }

    /** The chat was purged (410 `chat-purged`): erases its state and receipts, under the codec's lock. */
    suspend fun erase(chat: String) {
        val channel = try {
            ChatProtocolV2.chatChannel(chat)
        } catch (_: IllegalArgumentException) {
            return
        }
        lock.withLock { states.erase(channel) }
    }

    companion object {
        const val RESYNC_REQUIRED = "resync-required"

        /** The moderator switched private mode (or the dispute closed) since the draft was started: nothing sealed. */
        const val MODE_CHANGED = "mode-changed"

        /** web engine.ts `isV3`: an envelope whose `v` is 3 (everything else is openPrivate's to check). */
        fun isV3(envelope: kotlinx.serialization.json.JsonElement): Boolean =
            (envelope as? JsonObject)?.get("v")?.let { ChatProtocolV2.jsonNumber(it) } == 3.0
    }

    private fun openLocked(s: LiveChatSession, envelope: ChatEnvelopeDto): LiveChatOpen? {
        val body = envelope.envelope
        val stored = states.load(s.channel)
        if (stored.resetNow) return null
        val header = try {
            ChatProtocolV2.checkChatEnvelopeV2(body, s.channel)
        } catch (_: ChatProtocolException) {
            return null
        }
        if (header.from.wire != envelope.senderRole) return null
        val known = stored.receipts[envelope.id]
        if (known != null) {
            // Only the very line taken under this id: same sender, seq and signature, in the shared chat,
            // verified and opened again with the guard untouched. Anything else under a known id is refused.
            if (known.to != null || known.from != header.from.wire || known.seq != header.seq || known.sig != header.sig) return null
            return try {
                // A moderator line the guard took during a dispute is shown again after it (web engine.ts reopen).
                LiveChatOpen.Line(ChatProtocolV2.openChatMessage(body, ChatState.new(s.channel), s.participants, s.tk, modMayPost = true).first.text)
            } catch (_: ChatProtocolException) {
                null
            }
        }
        // A line the chat already holds, served again under another id: refused (the guard would too).
        // Seq is per lane: only a shared receipt's (sender, seq) is this line's.
        if (stored.receipts.values.any { it.sig == header.sig || (it.to == null && it.from == header.from.wire && it.seq == header.seq) }) return null
        return try {
            val (line, guard) = ChatProtocolV2.openChatMessage(body, stored.state, s.participants, s.tk, s.modMayPost)
            val receipt = LiveChatStateStore.Receipt(header.from.wire, header.seq, header.sig)
            states.save(stored.copy(state = stored.state.copy(seen = guard.seen), receipts = stored.receipts + (envelope.id to receipt)))
            LiveChatOpen.Line(line.text)
        } catch (_: ChatProtocolException) {
            null
        }
    }

    /** A v3 envelope of this trader's own lane (web engine.ts readAll's v3 branch and `reopenLane`). */
    private fun openLaneLocked(s: LiveChatSession, envelope: ChatEnvelopeDto, pk: ByteArray): LiveChatOpen? {
        val body = envelope.envelope
        val stored = states.load(s.channel)
        if (stored.resetNow) return null
        val sig = (body as? JsonObject)?.get("sig")?.let { (it as? kotlinx.serialization.json.JsonPrimitive)?.takeIf { p -> p.isString }?.content } ?: return null
        val known = stored.receipts[envelope.id]
        if (known != null) {
            // Only the same signed envelope, sender, seq and lane, opened again with a fresh lane guard.
            if (known.to == null || known.from != envelope.senderRole || known.sig != sig) return null
            return try {
                val (line, _) = ChatPrivateLanes.openLaneMessage(body, s.role, s.channel, s.participants, ChatState.new(s.channel), pk, modMayPost = true)
                if (line.from.wire != known.from || line.seq != known.seq || line.to.wire != known.to) null else LiveChatOpen.Line(line.text, privateLane = true, mode = line.mode)
            } catch (_: ChatProtocolException) {
                null
            }
        }
        // The same signed envelope served again under another id: refused (the lane guard would refuse its seq too).
        if (stored.receipts.values.any { it.sig == sig }) return null
        return try {
            val (line, lane) = ChatPrivateLanes.openLaneMessage(body, s.role, s.channel, s.participants, stored.lane, pk, s.modMayPost)
            // The signer and the server's record must agree (never trust one of them alone).
            if (line.from.wire != envelope.senderRole) return null
            val receipt = LiveChatStateStore.Receipt(line.from.wire, line.seq, sig, to = line.to.wire)
            // The latest `chat.mode` the moderator signed in this lane is this trader's private mode (in seq order: the guard).
            states.save(stored.copy(lane = lane, privateMode = line.mode ?: stored.privateMode, receipts = stored.receipts + (envelope.id to receipt)))
            LiveChatOpen.Line(line.text, privateLane = true, mode = line.mode)
        } catch (_: ChatProtocolException) {
            null
        }
    }
}
