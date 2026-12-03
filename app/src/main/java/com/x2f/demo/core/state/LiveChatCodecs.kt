package com.x2f.demo.core.state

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
    /** The value under [key]; null when missing; throws on a transient failure. */
    fun read(key: String): String?

    fun write(key: String, value: String)

    fun remove(key: String)
}

fun KeystoreVault.asLiveChatVault(): LiveChatVault {
    val vault = this
    return object : LiveChatVault {
        override fun read(key: String): String? = vault.getSecretOrThrow(key)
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

    fun get(chat: String): ChatIdentity? = vault.read(key(chat))?.let { seedHex ->
        val seed = ByteArray(32) { i -> seedHex.substring(2 * i, 2 * i + 2).toInt(16).toByte() }
        try {
            ChatIdentity.fromSeed(seed)
        } finally {
            seed.fill(0)
        }
    }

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
}

/**
 * The per-chat ChatState (next seq and ReplayGuard) and a receipt per accepted line, in the vault. A
 * receipt is keyed by the server's envelope id and holds the line's verified sender, seq and signature
 * (web engine.ts `known.get(e.id)`). No message text is ever stored (web engine.ts, owner p11-10): a
 * reload re-reads the chat, and a line the guard already took is shown again only under its own id,
 * for the same sender, seq and signed envelope.
 *
 * A saved state that cannot be read (corrupt, or another format) is erased and a fresh one returned
 * with [Stored.reset] set, so one bad record never blocks the chat for good; the caller fails closed
 * for the line at hand.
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
    )

    data class Stored(val state: ChatState, val receipts: Map<String, Receipt>, val reset: Boolean = false)

    private val json = Json { ignoreUnknownKeys = false }

    private fun key(channel: String) = "x2f.chat.state.v2.$channel"

    /** Throws only when the vault itself failed (possibly transient); never for a bad record. */
    fun load(channel: String): Stored {
        val raw = vault.read(key(channel)) ?: return Stored(ChatState.new(channel), emptyMap())
        return try {
            val r = json.decodeFromString(Record.serializer(), raw)
            check(r.channel == channel && r.nextSeq in 0..ChatProtocolV2.MAX_SAFE_INTEGER) { "bad saved chat state" }
            val seen = r.seen.mapKeys { (k, _) -> ChatRole.of(k) ?: error("bad saved chat state") }
            check(seen.values.all { it in 0..ChatProtocolV2.MAX_SAFE_INTEGER }) { "bad saved chat state" }
            check(r.receipts.values.all { ChatRole.of(it.from) != null && it.seq >= 0 }) { "bad saved chat state" }
            Stored(ChatState(channel, r.nextSeq, seen), r.receipts)
        } catch (_: Exception) {
            vault.remove(key(channel))
            Stored(ChatState.new(channel), emptyMap(), reset = true)
        }
    }

    fun save(stored: Stored) {
        val s = stored.state
        val r = Record(s.channel, s.nextSeq, s.seen.mapKeys { it.key.wire }, stored.receipts)
        vault.write(key(s.channel), json.encodeToString(Record.serializer(), r))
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
 *   posting, so a seq is never reused. The caller must have opened every pending envelope first (so the
 *   guard knows this identity's latest seq) and post one at a time, as the web's engine does.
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
            // A state that had to be reset no longer knows this device's last seq: nothing is sealed on it
            // until the chat is read again.
            if (stored.reset) throw LiveChatUnavailableException("bad-state")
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
            } catch (_: Exception) {
                null
            }
        }
    }

    private fun openLocked(s: LiveChatSession, envelope: ChatEnvelopeDto): String? {
        val body = envelope.envelope
        val stored = states.load(s.channel)
        if (stored.reset) return null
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
                ChatProtocolV2.openChatMessage(body, ChatState.new(s.channel), s.participants, s.tk, s.modMayPost).first.text
            } catch (_: ChatProtocolException) {
                null
            }
        }
        // A line the chat already holds, served again under another id: refused (the guard would too).
        if (stored.receipts.values.any { it.sig == header.sig || (it.from == header.from.wire && it.seq == header.seq) }) return null
        return try {
            val (line, guard) = ChatProtocolV2.openChatMessage(body, stored.state, s.participants, s.tk, s.modMayPost)
            val receipt = LiveChatStateStore.Receipt(header.from.wire, header.seq, header.sig)
            states.save(LiveChatStateStore.Stored(stored.state.copy(seen = guard.seen), stored.receipts + (envelope.id to receipt)))
            line.text
        } catch (_: ChatProtocolException) {
            null
        }
    }
}
