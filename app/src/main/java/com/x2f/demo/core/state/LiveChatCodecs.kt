package com.x2f.demo.core.state

import com.x2f.demo.core.security.requireJsonTextDepth
import com.x2f.demo.core.crypto.ChatIdentity
import com.x2f.demo.core.crypto.ChatParticipants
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
 *  - [modMayPost]: a dispute is open (the API's view), so a moderator line may be shown.
 */
class LiveChatSession(
    val role: ChatRole,
    val channel: String,
    val identity: ChatIdentity,
    val participants: ChatParticipants,
    val tk: ByteArray,
    val modMayPost: Boolean,
) {
    init {
        require(role != ChatRole.MOD) { "a trader's session" }
        require(participants[role] == identity.publicKeys) { "the identity is not the attested one for this role" }
        require(tk.size == ChatProtocolV2.CHAT_KEY_BYTES) { "the chat key must be 32 bytes" }
    }

    override fun toString(): String = "LiveChatSession(role=$role, channel=$channel)"
}

/** Where sessions come from: null while the chat is not ready on this device (no line is opened or sealed). */
fun interface LiveChatSessionSource {
    suspend fun session(chat: String): LiveChatSession?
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
    @Serializable
    data class Receipt(val from: String, val seq: Long, val sig: String)

    @Serializable
    internal data class Record(
        val channel: String,
        val nextSeq: Long,
        val seen: Map<String, Long> = emptyMap(),
        val receipts: Map<String, Receipt> = emptyMap(),
        val resync: Boolean = false,
    )

    data class Stored(
        val state: ChatState,
        val receipts: Map<String, Receipt>,
        /** Seals are refused until a cold re-read of the whole chat ([LiveChatStateStore.resynced]). */
        val resyncRequired: Boolean = false,
        /** The saved record was unreadable and was reset just now: the line at hand fails closed. */
        val resetNow: Boolean = false,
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
            check(r.receipts.values.all { ChatRole.of(it.from) != null && it.seq >= 0 }) { "bad saved chat state" }
            Stored(ChatState(channel, r.nextSeq, seen), r.receipts, resyncRequired = r.resync)
        } catch (_: Exception) {
            // Replaced (not just erased), so the resync requirement survives this load.
            val fresh = Stored(ChatState.new(channel), emptyMap(), resyncRequired = true)
            save(fresh)
            fresh.copy(resetNow = true)
        }
    }

    fun save(stored: Stored) {
        val s = stored.state
        val r = Record(s.channel, s.nextSeq, s.seen.mapKeys { it.key.wire }, stored.receipts, stored.resyncRequired)
        vault.write(key(s.channel), json.encodeToString(Record.serializer(), r))
    }

    /**
     * The caller has just read the whole chat from its start through this codec (every envelope opened,
     * so the guard holds this device's own lines), and [highestOwnSeq] is the highest seq it saw from
     * this device's role, or null for none. Seals may go on from past both. False (still required) when
     * the record turned out unreadable now: what that re-read put in the guard is gone, so it must be done again.
     */
    fun resynced(channel: String, highestOwnSeq: Long?): Boolean {
        require(highestOwnSeq == null || highestOwnSeq in 0 until ChatProtocolV2.MAX_SAFE_INTEGER) { "bad seq" }
        val stored = load(channel)
        if (stored.resetNow) return false
        val floor = highestOwnSeq?.plus(1) ?: 0
        save(stored.copy(state = stored.state.copy(nextSeq = maxOf(stored.state.nextSeq, floor)), resyncRequired = false, resetNow = false))
        return true
    }

    fun erase(channel: String) = vault.remove(key(channel))
}

/**
 * The trade chat codec: seals and opens envelope v2 exactly as the web does (ChatProtocolV2,
 * golden-vector tested both ways). It needs a [LiveChatSession]; without one it behaves as
 * [UnavailableLiveChatCodec] (opens nothing, seals nothing).
 *
 * - open: the envelope must be a shared (v2) one whose signed `from` is the server's `senderRole`
 *   (both must agree, as the web); a moderator line only while [LiveChatSession.modMayPost]. A new line
 *   passes the guard, which is saved with a receipt under the server's envelope id BEFORE the text is
 *   returned (a reload never shows a replay). An id with a receipt is shown again only for the same
 *   sender, seq and signature (and verified again); different content under a known id, or a line the
 *   chat already holds served under another id, is refused (the web never reads either). Plain lines
 *   and fixed notices are shown; payment-details packages and proofs are not yet (null), private lanes
 *   (v3) neither. Anything unexpected fails closed (null).
 * - seal: plain text only; the state is saved after sealing and BEFORE the envelope is returned for
 *   posting, so a seq is never reused. Refused ([RESYNC_REQUIRED]) until the caller has read the whole
 *   chat from its start through [open] and called [resynced] (once per new, lost or reset state), so
 *   the guard knows this identity's latest seq; then posts go one at a time, as the web's engine does.
 */
class ProtocolLiveChatCodec(
    private val sessions: LiveChatSessionSource,
    private val states: LiveChatStateStore,
) : LiveChatCodec {
    private val lock = Mutex()

    override suspend fun seal(chat: String, text: String): JsonObject {
        val s = sessions.session(chat) ?: throw LiveChatUnavailableException(UnavailableLiveChatCodec.REASON)
        return lock.withLock {
            val stored = states.load(s.channel)
            // A state that does not know this device's highest own seq (new, lost or reset) never seals:
            // only a cold re-read of the whole chat ([resynced]) lets it go on.
            if (stored.resyncRequired) throw LiveChatUnavailableException(RESYNC_REQUIRED)
            val (envelope, next) = try {
                ChatProtocolV2.sealChatMessage(s.role, s.identity, stored.state, text, s.tk)
            } catch (e: ChatProtocolException) {
                throw LiveChatUnavailableException(e.code)
            }
            states.save(stored.copy(state = next))
            envelope
        }
    }

    override suspend fun open(chat: String, envelope: ChatEnvelopeDto): String? {
        val s = sessions.session(chat) ?: return null
        if (envelope.to != null) return null
        return lock.withLock {
            try {
                openLocked(s, envelope)
            } catch (e: CancellationException) {
                throw e
            } catch (_: Exception) {
                null
            }
        }
    }

    /**
     * Call after reading the whole chat from its first envelope through [open] (a cold re-read), with the
     * highest seq seen from this device's role (null for none). Until then [seal] refuses with
     * [RESYNC_REQUIRED], so a seq this device already sent is never sealed again.
     */
    override suspend fun resynced(chat: String, highestOwnSeq: Long?) {
        val s = sessions.session(chat) ?: throw LiveChatUnavailableException(UnavailableLiveChatCodec.REASON)
        lock.withLock {
            if (!states.resynced(s.channel, highestOwnSeq)) throw LiveChatUnavailableException(RESYNC_REQUIRED)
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
    }

    private fun openLocked(s: LiveChatSession, envelope: ChatEnvelopeDto): String? {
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
            // Only the very line taken under this id: same sender, seq and signature, verified and opened
            // again with the guard untouched. Anything else under a known id is refused.
            if (known.from != header.from.wire || known.seq != header.seq || known.sig != header.sig) return null
            return try {
                // A moderator line the guard took during a dispute is shown again after it (web engine.ts reopen).
                ChatProtocolV2.openChatMessage(body, ChatState.new(s.channel), s.participants, s.tk, modMayPost = true).first.text
            } catch (_: ChatProtocolException) {
                null
            }
        }
        // A line the chat already holds, served again under another id: refused (the guard would too).
        if (stored.receipts.values.any { it.sig == header.sig || (it.from == header.from.wire && it.seq == header.seq) }) return null
        return try {
            val (line, guard) = ChatProtocolV2.openChatMessage(body, stored.state, s.participants, s.tk, s.modMayPost)
            val receipt = LiveChatStateStore.Receipt(header.from.wire, header.seq, header.sig)
            states.save(stored.copy(state = stored.state.copy(seen = guard.seen), receipts = stored.receipts + (envelope.id to receipt)))
            line.text
        } catch (_: ChatProtocolException) {
            null
        }
    }
}
