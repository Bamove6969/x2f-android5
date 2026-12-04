package com.x2f.demo.core.state

import com.x2f.demo.core.crypto.AttestationContext
import com.x2f.demo.core.crypto.AttestationSelf
import com.x2f.demo.core.crypto.AttestationVerdict
import com.x2f.demo.core.crypto.ChatIdentity
import com.x2f.demo.core.crypto.ChatParticipants
import com.x2f.demo.core.crypto.ChatPrivateLanes
import com.x2f.demo.core.crypto.ChatProtocolException
import com.x2f.demo.core.crypto.ChatProtocolV2
import com.x2f.demo.core.crypto.ChatRole
import com.x2f.demo.core.crypto.ChatSodium
import com.x2f.demo.core.crypto.ModAttestation
import com.x2f.demo.core.network.ChatApi
import com.x2f.demo.core.network.ChatEnvelopeDto
import com.x2f.demo.core.network.ChatIdentityRequest
import com.x2f.demo.core.network.ChatViewDto
import com.x2f.demo.core.network.X2fApiException
import com.x2f.demo.core.security.CANONICAL_JSON_MAX_DEPTH
import com.x2f.demo.core.security.normalizeTradeCode
import com.x2f.demo.core.security.requireJsonTextDepth
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.jsonPrimitive
import java.util.concurrent.ConcurrentHashMap

/*
 * Where a live trade chat's session comes from: a port of the web's chat engine set-up
 * (Bamove6969/X2F apps/web/src/chat/engine.ts `ensureIdentity`, `participantsOf`, `chatKey`, over
 * http.ts), so the sealed envelopes are ones the web and the moderator read.
 *
 *  1. `GET /v1/chats/:chat`: this device's role, which chat key the API holds for the role
 *     (`mySignPublic`) and whether a dispute is open (moderator lines are shown only then).
 *  2. The chat identity: a 32-byte seed in the vault (LiveChatIdentityStore), made on the first read
 *     and registered with `POST /v1/chats/:chat/identity { signPublic, boxPublic, proof }` (the web's
 *     exact body). If the API already holds another key for the role, the chat is open on another
 *     device: no session, nothing is ever sealed here.
 *  3. The moderation attestation (`GET /v1/chats/:chat/attestation`: 202 pending, 409 refused),
 *     verified on every start against the build's pinned `modSigningPublic` in the chat context
 *     (`channels.chat === chatChannel(chat)`, this identity in its own slot, no terms, not older than
 *     the identity). The participants' keys come only from it, never from the API. A build without
 *     the key gets no session at all and makes no request.
 *  4. The chat key: `GET /v1/chats/:chat/key`; none yet (404 `no-key`): made here and its signed record
 *     posted (`POST …/key`, the record itself as the body); 409 `key-exists`: the other side's came
 *     first and is read. A record is taken only when signed by the ATTESTED identity of the trader it
 *     names, for this chat's channel, with this device's copy hashing to its tkh. The first tkh is
 *     pinned in the vault before the key is used; another one later (or none) is the `security`
 *     failure. The key itself is kept in memory only.
 *
 *  5. Private moderator lanes (web engine.ts `laneOf`, docs/security/private-mod-chat-2026-11-27.md):
 *     while a dispute is open, once a lane is pinned, or when the codec met a v3 envelope with no lane
 *     key ([wantLane]), `GET /v1/chats/:chat/lane`. The record must be signed by the ATTESTED moderator
 *     identity for this chat's channel and name this trader's lane, and this identity's copy of the lane
 *     key PK must hash to its pkh, which is pinned in the vault before PK is used. A record that does
 *     not check out, of another pkh, or gone once pinned is the `security` failure. PK follows TK's
 *     rules: in memory only, never written anywhere.
 *  6. Fallback grant (web engine.ts `fallbackGrant`, design T1 by proxy and T2): while the API says a
 *     dispute is open, when the counterparty's grant of TK to the moderator (signed by its ATTESTED
 *     identity) has gone unaccepted by the attested moderator for [GRANT_FALLBACK_MS], or a dispute
 *     notice signed by the attested moderator is on the view, and this side has granted nothing, this
 *     device grants TK to the moderator too. A verified system notice sets [LiveChatStatus.systemCalled].
 *
 *  7. Purge: a 410 `chat-purged` from any chat call erases this device's copy of the chat (identity
 *     seed, record, and through [LiveTradeChatCodec] the chat state and receipts) and the problem is
 *     [LiveChatProblem.PURGED] (web engine.ts `purging` / `erase`).
 *
 * Network calls happen only in [ApiLiveChatSessionSource.refresh] (once per chat read, by the room);
 * [ApiLiveChatSessionSource.session] only hands out what that set up, so opening a page of envelopes
 * never makes a request per line.
 */

/** Why a chat has no session now; null in [LiveChatStatus.problem] when it has one. */
object LiveChatProblem {
    /** The build has no pinned moderation key (or no vault): chat stays off. */
    const val UNCONFIGURED = UnavailableLiveChatCodec.REASON

    /** Moderation has not attested the chat yet (both traders must register first). */
    const val PENDING = "attestation-pending"

    /** Moderation refused to attest the chat (409 `attestation-refused`). */
    const val REFUSED = "attestation-refused"

    /** The attestation, the key record or the pinned key did not check out: nothing is read or sent. */
    const val SECURITY = "security"

    /** Another device of this account holds the chat for this role. */
    const val OTHER_DEVICE = "other-device"

    /** No answer from the API (or one that was not JSON). */
    const val NETWORK = "network"

    /**
     * The API purged the chat (410 `chat-purged`): this device's copy (identity seed, record, chat state
     * and receipts) has been erased, as web engine.ts `purging` / `erase` do.
     */
    const val PURGED = "chat-purged"

    /** web engine.ts `isPurged`: the API answered 410 (`chat-purged`) for the chat. */
    fun isPurged(e: Throwable?): Boolean = e is X2fApiException && e.status == 410

    /** A 404 for the chat (web ChatPanel `gone`: purged, or a block between the two). */
    const val NOT_FOUND = "not-found"

    /** What a chat read settles (a web ChatSnapshot's phase, or a gone or chat-less build); never a load failure. */
    private val SETTLED = setOf(UNCONFIGURED, PENDING, REFUSED, SECURITY, OTHER_DEVICE, PURGED, NOT_FOUND)

    /**
     * A read that failed to load ([NETWORK], or any other API refusal): web ChatPanel's `loadFailed`
     * other than `not-found`. It keeps the last snapshot (its lines, phase and composer) once one has
     * loaded; "Couldn't open the chat" shows only before the first one.
     */
    fun isLoadFailure(problem: String?): Boolean = problem != null && problem !in SETTLED
}

/**
 * Per chat, what must outlive a restart besides the identity seed (the web's ChatRecord minus state,
 * cursor and receipts): the role, when the identity was made (the attestation may not be older), that
 * it was registered, the verified attestation and the pinned key fingerprint. Never a key or any text.
 */
class LiveChatRecordStore(private val vault: LiveChatVault) {
    @Serializable
    data class Record(
        val role: String,
        val identityCreatedAtMs: Long,
        val registered: Boolean = false,
        val tkh: String? = null,
        val attestation: JsonObject? = null,
        /** The fingerprint of this trader's private lane key, pinned as [tkh] is (web ChatRecord `pkh`). */
        val pkh: String? = null,
        val sig: String? = null,
    )

    private val json = Json { ignoreUnknownKeys = false }

    private fun key(chat: String): String = "x2f.chat.record.v1." + (normalizeTradeCode(chat) ?: throw IllegalArgumentException("not a chat code"))

    /**
     * Null only when no entry exists. One that exists but cannot be decrypted or parsed throws
     * [ChatProtocolException] `bad-record` (fail closed: its pin and attestation would be lost).
     */
    fun load(chat: String): Record? {
        val k = key(chat)
        val raw = vault.read(k) ?: if (vault.contains(k)) throw unreadable() else return null
        return try {
            requireJsonTextDepth(raw, CANONICAL_JSON_MAX_DEPTH)
            json.decodeFromString(Record.serializer(), raw).also { check(ChatRole.of(it.role) != null && it.role != ChatRole.MOD.wire) }
        } catch (_: Exception) {
            throw unreadable()
        }
    }

    private fun unreadable() = ChatProtocolException(LiveChatIdentityStore.BAD_RECORD, "the saved chat record is unreadable")

    fun save(chat: String, record: Record) = vault.write(key(chat), json.encodeToString(Record.serializer(), record))

    fun erase(chat: String) = vault.remove(key(chat))
}

/**
 * The real [LiveChatSessionSource] (see the top of this file). One per vault, shared by every room,
 * so two rooms never register or key one chat twice.
 *
 * @param modSigningPublicHex the build's pinned moderation key; anything but 64 lower-case hex means no
 *   session ever (and no request).
 * @param now this device's clock (ms).
 * @param newSeed a fresh identity seed (a test pins it).
 */
class ApiLiveChatSessionSource(
    private val api: ChatApi,
    private val identities: LiveChatIdentityStore,
    private val records: LiveChatRecordStore,
    private val modSigningPublicHex: String,
    private val now: () -> Long = System::currentTimeMillis,
    private val newSeed: () -> ByteArray = { ChatSodium.randomBytes(32) },
) : LiveChatSessionSource {
    /** The build pins a moderation key: without one, no chat session is ever made. */
    val configured: Boolean = MOD_KEY.matches(modSigningPublicHex)

    private val lock = Mutex()
    private val live = ConcurrentHashMap<String, LiveChatSession>()

    /** Chats whose codec met a v3 envelope before this device held the lane key: the next refresh reads the lane. */
    private val laneWanted = ConcurrentHashMap.newKeySet<String>()

    /** Review F6 (web engine.ts `grantSeen`): when this device first saw each counterparty grant (by its signature). */
    private val grantSeen = ConcurrentHashMap<String, Long>()

    private class NoSession(val problem: String) : Exception(problem, null, false, false)

    private fun keyOf(chat: String): String = normalizeTradeCode(chat) ?: chat

    /** The session [refresh] set up for [chat], or null. Never makes a request. */
    override suspend fun session(chat: String): LiveChatSession? = if (configured) live[keyOf(chat)] else null

    override fun wantLane(chat: String) {
        laneWanted += keyOf(chat)
    }

    /**
     * Re-reads the chat view and, once, sets the session up (identity, attestation, key). Returns
     * whether a moderator line may be shown now (`disputeOpen`) or why there is no session. Never throws
     * but for cancellation.
     */
    suspend fun refresh(chat: String): LiveChatStatus {
        if (!configured) return LiveChatStatus(problem = LiveChatProblem.UNCONFIGURED)
        return lock.withLock {
            try {
                val view = api.get(chat)
                val held = live[keyOf(chat)]
                val s = if (held != null && sameHolder(held, view)) held else {
                    held?.let { drop(chat) }
                    establish(chat, view)
                }
                // The lane key: the one held, else read while a dispute is open, once pinned, or when asked for.
                var pk = s.pk
                if (pk == null) {
                    val wanted = laneWanted.remove(keyOf(chat))
                    val rec = records.load(chat) ?: throw ChatProtocolException("bad-signature", "the chat record is gone")
                    if (view.disputeOpen || rec.pkh != null || wanted) pk = laneOf(chat, s, rec)
                }
                val session = LiveChatSession(s.role, s.channel, s.identity, s.participants, s.tk, view.disputeOpen, pk)
                live[keyOf(chat)] = session
                val systemCalled = if (view.disputeOpen) fallbackGrant(chat, session, view) else false
                LiveChatStatus(modMayPost = view.disputeOpen, systemCalled = systemCalled)
            } catch (e: CancellationException) {
                throw e
            } catch (e: NoSession) {
                drop(chat)
                LiveChatStatus(problem = e.problem)
            } catch (e: ChatProtocolException) {
                drop(chat)
                LiveChatStatus(problem = LiveChatProblem.SECURITY)
            } catch (e: X2fApiException) {
                if (LiveChatProblem.isPurged(e)) {
                    // Reported as purged even if the vault fails to erase: what is left fails closed later.
                    runCatching { eraseLocked(chat) }
                    LiveChatStatus(problem = LiveChatProblem.PURGED)
                } else {
                    LiveChatStatus(problem = e.error.code)
                }
            } catch (_: Exception) {
                LiveChatStatus(problem = LiveChatProblem.NETWORK)
            }
        }
    }

    /**
     * Web engine.ts `prepare` (gap 9, chat preparation; TradeChatPrepare.kt): the identity step of a read alone, under
     * the same lock as [refresh] (never two identities for one chat). Makes, saves and registers this device's chat
     * identity as the first read does, and reads nothing else (no attestation, no key, no envelope).
     * [ChatPrepared.OTHER_DEVICE] when another device of the account holds the role. A 410 erases this device's copy
     * of the chat and is rethrown; anything else that fails (a broken local record included) throws.
     */
    suspend fun prepare(chat: String): String {
        check(configured) { "chat is not configured in this build" }
        return lock.withLock {
            try {
                val view = api.get(chat)
                val role = ChatRole.of(view.role)?.takeIf { it != ChatRole.MOD } ?: throw ChatProtocolException("bad-role", "not a trader's chat")
                ensureIdentity(chat, role, view)
                ChatPrepared.REGISTERED
            } catch (e: NoSession) {
                if (e.problem == LiveChatProblem.OTHER_DEVICE) ChatPrepared.OTHER_DEVICE else throw ChatProtocolException(e.problem, "chat identity unusable")
            } catch (e: X2fApiException) {
                if (LiveChatProblem.isPurged(e)) runCatching { eraseLocked(chat) }
                throw e
            }
        }
    }

    /** The API still holds this device's key for the same role (web: the view's `mySignPublic`). */
    private fun sameHolder(s: LiveChatSession, view: ChatViewDto): Boolean =
        ChatRole.of(view.role) == s.role && (view.mySignPublic == null || view.mySignPublic == s.identity.signPublic)

    /**
     * web engine.ts `erase` on a purge (410 `chat-purged`): forgets the session and erases this device's
     * identity seed and record for [chat]. A later read starts over (the API decides whether it may).
     */
    suspend fun erase(chat: String) {
        lock.withLock { eraseLocked(chat) }
    }

    private fun eraseLocked(chat: String) {
        drop(chat)
        // Each erased on its own: a failure on one never keeps the other. What is left fails closed later
        // (a seed without its record, or a registered record without its seed, is the `security` failure).
        val record = runCatching { records.erase(chat) }
        val identity = runCatching { identities.erase(chat) }
        record.exceptionOrNull()?.let { throw it }
        identity.exceptionOrNull()?.let { throw it }
    }

    /**
     * Forgets the chat's session. The key is not wiped here: a seal or open under the codec's own lock
     * may still hold this session, and sealing under a zeroed key would post a line no one can read.
     */
    private fun drop(chat: String) {
        live.remove(keyOf(chat))
    }

    private suspend fun establish(chat: String, view: ChatViewDto): LiveChatSession {
        val role = ChatRole.of(view.role)?.takeIf { it != ChatRole.MOD } ?: throw NoSession(LiveChatProblem.SECURITY)
        val (identity, rec0) = ensureIdentity(chat, role, view)
        var rec = rec0

        // The attestation: the stored one (verified again on every start) or the API's.
        val attestation: JsonObject
        val sig: String
        if (rec.attestation != null && rec.sig != null) {
            attestation = rec.attestation!!
            sig = rec.sig!!
        } else {
            val got = try {
                api.attestation(chat)
            } catch (e: X2fApiException) {
                if (e.error.code == LiveChatProblem.REFUSED) throw NoSession(LiveChatProblem.REFUSED)
                throw e
            }
            if (got.pending) throw NoSession(LiveChatProblem.PENDING)
            attestation = got.attestation as? JsonObject ?: throw NoSession(LiveChatProblem.SECURITY)
            sig = got.sig ?: throw NoSession(LiveChatProblem.SECURITY)
        }
        val verdict = ModAttestation.verifyAttestation(
            attestation,
            sig,
            ModAttestation.attestationKeys(modSigningPublicHex),
            AttestationSelf(
                trade = chat,
                role = role,
                signPublic = identity.signPublic,
                boxPublic = identity.boxPublic,
                context = AttestationContext.CHAT,
                nowMs = now(),
                identityCreatedAtMs = rec.identityCreatedAtMs,
            ),
        )
        val verified = (verdict as? AttestationVerdict.Verified)?.attestation ?: throw NoSession(LiveChatProblem.SECURITY)
        val participants = verified.participants
        val channel = ChatProtocolV2.chatChannel(chat)
        if (verified.channels["chat"] != channel) throw NoSession(LiveChatProblem.SECURITY)
        if (rec.attestation == null) {
            rec = rec.copy(attestation = attestation, sig = sig)
            records.save(chat, rec)
        }

        val tk = chatKey(chat, channel, role, identity, participants, rec)
        return LiveChatSession(role, channel, identity, participants, tk, view.disputeOpen, pk = null)
    }

    /**
     * engine.ts `ensureIdentity`: the stored identity for [role], or a new one saved first (its record,
     * with the time it was made, before its seed), then registered. [NoSession] `other-device` when the
     * API holds another key for the role.
     */
    private suspend fun ensureIdentity(chat: String, role: ChatRole, view: ChatViewDto): Pair<ChatIdentity, LiveChatRecordStore.Record> {
        // Both throw `bad-record` (→ security) for an entry that exists but cannot be read: a lost seed or
        // record is never taken for a missing one, so its pin and attestation are never written over.
        var rec = records.load(chat)
        if (rec != null && rec.role != role.wire) throw NoSession(LiveChatProblem.OTHER_DEVICE)
        var identity = identities.get(chat)
        if (rec == null && identity != null) {
            // A seed without its record cannot be told apart from a lost pin: fail closed.
            throw NoSession(LiveChatProblem.SECURITY)
        }
        if (identity == null) {
            // A registered record whose seed is gone: this device's registered identity is lost; never make another.
            if (rec != null && rec.registered) throw NoSession(LiveChatProblem.SECURITY)
            if (view.mySignPublic != null) throw NoSession(LiveChatProblem.OTHER_DEVICE)
            // Nothing, or a record never registered (its seed not saved yet): a fresh identity, timed now.
            rec = LiveChatRecordStore.Record(role = role.wire, identityCreatedAtMs = now())
            records.save(chat, rec)
            identity = identities.getOrCreate(chat, newSeed)
        }
        checkNotNull(rec) // made above when it was missing
        if (!rec.registered) {
            if (view.mySignPublic != null && view.mySignPublic != identity.signPublic) throw NoSession(LiveChatProblem.OTHER_DEVICE)
            if (view.mySignPublic == null) {
                val proof = ChatProtocolV2.signChatIdentity(identity, chat, role)
                try {
                    api.postIdentity(chat, ChatIdentityRequest(signPublic = identity.signPublic, boxPublic = identity.boxPublic, proof = proof))
                } catch (e: X2fApiException) {
                    if (e.status != 409 || e.error.code != "identity-exists") throw e
                    // Another device won the race: re-read who holds the role.
                    if (api.get(chat).mySignPublic != identity.signPublic) throw NoSession(LiveChatProblem.OTHER_DEVICE)
                }
            }
            rec = rec.copy(registered = true)
            records.save(chat, rec)
        } else if (view.mySignPublic != null && view.mySignPublic != identity.signPublic) {
            throw NoSession(LiveChatProblem.OTHER_DEVICE)
        }
        return identity to rec
    }

    /** engine.ts `chatKey`: read, or make and post, the signed key record; pin its tkh before use. */
    private suspend fun chatKey(
        chat: String,
        channel: String,
        role: ChatRole,
        me: ChatIdentity,
        participants: ChatParticipants,
        rec: LiveChatRecordStore.Record,
    ): ByteArray {
        var raw = readKey(chat)
        if (raw == null) {
            if (rec.tkh != null) throw ChatProtocolException("bad-signature", "the pinned chat key record is gone")
            val tk = ChatSodium.randomBytes(ChatProtocolV2.CHAT_KEY_BYTES)
            val record = ChatProtocolV2.makeChatKeyRecord(channel, role, tk, me, participants)
            val posted = try {
                api.postKey(chat, record)
                true
            } catch (e: X2fApiException) {
                if (e.status != 409 || e.error.code != "key-exists") {
                    tk.fill(0)
                    throw e
                }
                false
            }
            if (posted) return pin(chat, rec, tk, record.getValue("tkh").jsonPrimitive.content)
            tk.fill(0)
            raw = readKey(chat) ?: throw ChatProtocolException("bad-signature", "key record missing after key-exists")
        }
        val tk = ChatProtocolV2.chatKeyOf(raw, channel, role, me, participants)
        return pin(chat, rec, tk, ChatProtocolV2.chatKeyHash(tk))
    }

    private suspend fun readKey(chat: String) = try {
        api.key(chat).record
    } catch (e: X2fApiException) {
        if (e.status == 404 && e.error.code == "no-key") null else throw e
    }

    private fun pin(chat: String, rec: LiveChatRecordStore.Record, tk: ByteArray, tkh: String): ByteArray {
        if (rec.tkh != null && rec.tkh != tkh) {
            tk.fill(0)
            throw ChatProtocolException("bad-signature", "the chat key is not the one this device pinned")
        }
        if (rec.tkh == null) {
            try {
                records.save(chat, rec.copy(tkh = tkh))
            } catch (e: Exception) {
                tk.fill(0)
                throw e
            }
        }
        return tk
    }

    /**
     * web engine.ts `laneOf`: this trader's lane key PK from the API's lane record, or null while there is
     * none and none was pinned. Throws [ChatProtocolException] (→ `security`) for a record that does not
     * check out against the ATTESTED moderator, this channel and this trader's lane, of another pkh than
     * the pinned one, or gone once pinned. The pkh is pinned in the vault before PK is used.
     */
    private suspend fun laneOf(chat: String, s: LiveChatSession, rec: LiveChatRecordStore.Record): ByteArray? {
        val raw = try {
            api.lane(chat).record
        } catch (e: X2fApiException) {
            if (e.status == 404 && e.error.code == "no-lane") null else throw e
        }
        if (raw == null) {
            if (rec.pkh != null) throw ChatProtocolException("bad-signature", "the pinned lane record is gone")
            return null
        }
        val got = ChatPrivateLanes.laneKeyOf(raw, s.channel, s.role, s.identity, s.participants)
        if (rec.pkh != null && rec.pkh != got.pkh) {
            got.pk.fill(0)
            throw ChatProtocolException("bad-signature", "the lane key is not the one this device pinned")
        }
        if (rec.pkh == null) {
            try {
                records.save(chat, rec.copy(pkh = got.pkh))
            } catch (e: Exception) {
                got.pk.fill(0)
                throw e
            }
        }
        return got.pk
    }

    /**
     * web engine.ts `fallbackGrant` (build task 6, T1 by proxy; build task 7, T2), run only while the
     * API's own view says a dispute is open. Grants TK to the ATTESTED moderator when this side has filed
     * no grant, no grant of THIS chat's key carries a matching acceptance signed by the attested
     * moderator, and either the counterparty's grant (signed by its attested identity) has waited
     * [GRANT_FALLBACK_MS] since the earlier of its signed `disputeAt` and when this device first saw it,
     * or a dispute notice signed by the attested moderator is on the view. Best effort: a refusal is left
     * for the next read; a purge (410) is rethrown. Returns whether a verified notice says the system
     * opened the dispute.
     */
    private suspend fun fallbackGrant(chat: String, s: LiveChatSession, view: ChatViewDto): Boolean {
        val ours = ChatProtocolV2.chatKeyHash(s.tk)
        var theirs: ChatPrivateLanes.Grant? = null
        var accepted = false
        var mineFiled = false
        for (g in view.grants) {
            // web: any failure to verify (not only a protocol refusal) skips the grant.
            val v = try {
                ChatPrivateLanes.verifyChatGrant(g.grant, s.channel, s.participants)
            } catch (_: Exception) {
                continue
            }
            if (v.by == s.role) mineFiled = true else theirs = v
            val a = runCatching { ChatPrivateLanes.verifyGrantAccepted(g.accepted, s.channel, s.participants) }.getOrNull()
            if (a != null && a.grantSig == v.sig && a.grantBy == v.by && v.tkh == ours && a.tkh == ours) accepted = true
        }
        val notice = view.notice?.let { runCatching { ChatPrivateLanes.verifyDisputeNotice(it, s.channel, s.participants) }.getOrNull() }
        val systemCalled = notice?.openedBy == "system"
        if (mineFiled || accepted) return systemCalled
        val nowMs = now()
        var byProxy = false
        theirs?.let { t ->
            val seen = grantSeen.getOrPut(t.sig) { nowMs }
            val signedAt = ChatPrivateLanes.isoMs(t.disputeAt) ?: nowMs
            byProxy = nowMs - minOf(signedAt, seen) >= GRANT_FALLBACK_MS
        }
        if (!byProxy && notice == null) return systemCalled
        // `new Date(now).toISOString()`: always with milliseconds.
        val disputeAt = ISO_MS.format(java.time.Instant.ofEpochMilli(nowMs))
        // Best effort, like the post: a grant this device cannot make is tried again on the next read,
        // never a `security` failure of the session (refresh maps a ChatProtocolException to that).
        val grant = try {
            ChatPrivateLanes.makeChatGrant(s.channel, s.role, s.tk, disputeAt, s.identity, s.participants)
        } catch (_: Exception) {
            return systemCalled
        }
        try {
            api.postGrant(chat, grant)
        } catch (e: CancellationException) {
            throw e
        } catch (e: X2fApiException) {
            if (LiveChatProblem.isPurged(e)) throw e
        } catch (_: Exception) {
            // No answer: the next read grants again.
        }
        return systemCalled
    }

    /**
     * web engine.ts `grant` (design build task 6): reads the chat as a sync does, then this trader's signed grant of
     * TK to the ATTESTED moderator ([ChatPrivateLanes.makeChatGrant], over the participants the attestation names,
     * never the API's). Throws [LiveChatUnavailableException] with the chat's problem ([LiveChatProblem]: a pending
     * or refused attestation, a security problem, a purged chat…), or `not-ready` while there is simply no session yet.
     */
    suspend fun grant(chat: String, disputeAt: String): JsonObject {
        val status = refresh(chat)
        val s = session(chat)
        status.problem?.let { throw LiveChatUnavailableException(it) }
        if (s == null) throw LiveChatUnavailableException(GRANT_NOT_READY)
        return ChatPrivateLanes.makeChatGrant(s.channel, s.role, s.tk, disputeAt, s.identity, s.participants)
    }

    override fun toString(): String = "ApiLiveChatSessionSource(configured=$configured)"

    companion object {
        private val MOD_KEY = Regex("^[0-9a-f]{64}$")

        /** web engine.ts GRANT_FALLBACK_MS: how long a counterparty waits for the moderator to accept the disputer's grant. */
        const val GRANT_FALLBACK_MS = 2 * 60_000L

        private val ISO_MS = java.time.format.DateTimeFormatter.ofPattern("yyyy-MM-dd'T'HH:mm:ss.SSS'Z'").withZone(java.time.ZoneOffset.UTC)
    }
}

/**
 * The live room's chat codec: [ProtocolLiveChatCodec] over an [ApiLiveChatSessionSource], with the
 * session refreshed once per read ([refresh]) and the codec's resync passed through.
 */
class LiveTradeChatCodec(
    private val sessions: ApiLiveChatSessionSource,
    private val codec: ProtocolLiveChatCodec,
) : LiveChatCodec {
    /** A purge seen by the refresh erased the identity and record; the chat state and receipts go too. */
    override suspend fun refresh(chat: String): LiveChatStatus =
        sessions.refresh(chat).also { s ->
            if (s.problem == LiveChatProblem.PURGED) {
                try {
                    codec.erase(chat)
                } catch (e: CancellationException) {
                    throw e
                } catch (_: Exception) {
                    // Still purged; the next read meets the 410 again and erases again.
                }
            }
        }

    /** A 410 `chat-purged` from a read or a post: erases this device's whole copy of [chat]. */
    override suspend fun purged(chat: String) {
        try {
            sessions.erase(chat)
        } finally {
            codec.erase(chat)
        }
    }

    /**
     * Web engine.ts `prepare` through `purging`: [ApiLiveChatSessionSource.prepare]; a 410 there erases the chat state
     * and receipts too, as [purged] does.
     */
    suspend fun prepare(chat: String): String = try {
        sessions.prepare(chat)
    } catch (e: X2fApiException) {
        if (LiveChatProblem.isPurged(e)) {
            try {
                codec.erase(chat)
            } catch (c: CancellationException) {
                throw c
            } catch (_: Exception) {
                // Still purged; the next call meets the 410 again and erases again.
            }
        }
        throw e
    }

    override suspend fun seal(chat: String, text: String): JsonObject = codec.seal(chat, text)

    override suspend fun sealLine(chat: String, text: String, expectPrivate: Boolean?): JsonObject = codec.sealLine(chat, text, expectPrivate)

    override suspend fun open(chat: String, envelope: ChatEnvelopeDto): String? = codec.open(chat, envelope)

    override suspend fun openLine(chat: String, envelope: ChatEnvelopeDto): LiveChatOpen? = codec.openLine(chat, envelope)

    override suspend fun privateMode(chat: String): Boolean = codec.privateMode(chat)

    override suspend fun resynced(chat: String, highestOwnSeq: Long?, highestOwnLaneSeq: Long?) = codec.resynced(chat, highestOwnSeq, highestOwnLaneSeq)

    override suspend fun grant(chat: String, disputeAt: String): JsonObject = sessions.grant(chat, disputeAt)

    override fun toString(): String = "LiveTradeChatCodec($sessions)"

    companion object {
        /**
         * The codec for a graph: the real one over [vault] when the build pins a moderation key, else
         * [UnavailableLiveChatCodec] (never plaintext, never demo lines). One per vault: the codec's lock
         * and the sessions are shared by every room.
         */
        fun over(
            api: ChatApi,
            vault: LiveChatVault?,
            modSigningPublicHex: String,
            now: () -> Long = System::currentTimeMillis,
            newSeed: () -> ByteArray = { ChatSodium.randomBytes(32) },
        ): LiveChatCodec {
            if (vault == null) return UnavailableLiveChatCodec
            val sessions = ApiLiveChatSessionSource(api, LiveChatIdentityStore(vault), LiveChatRecordStore(vault), modSigningPublicHex, now, newSeed)
            if (!sessions.configured) return UnavailableLiveChatCodec
            return LiveTradeChatCodec(sessions, ProtocolLiveChatCodec(sessions, LiveChatStateStore(vault)))
        }
    }
}
