package com.x2f.demo.core.state

import com.x2f.demo.core.network.ChatEnvelopeDto
import kotlinx.serialization.json.JsonObject

/** [LiveChatCodec.seal] cannot seal on this device; nothing was posted. */
class LiveChatUnavailableException(val reason: String) : Exception(reason)

/**
 * The trade chat codec Android can run today: none. It opens nothing (every line shows as one this
 * device cannot read) and refuses to seal (`chat-unavailable`), so no envelope in a format the web
 * cannot read is ever posted.
 *
 * Why there is no real codec yet: the web's trade chat is envelope v2 (packages/protocol/src/chatV2.ts,
 * apps/web/src/chat/chatCrypto.ts + engine.ts): XChaCha20-Poly1305 (24-byte nonce) of the padded
 * canonical `{type, payload}` under the chat key TK, with AD `"x2f/chat/v2\0" || channel || "\0" || from
 * || "\0" || seq`, signed Ed25519 by the sender's ATTESTED chat identity over `"x2f/chat-envelope/v2\0"` +
 * canonical JSON. Opening one needs (1) this device's chat identity registered with
 * `POST /v1/chats/:chat/identity`, (2) the moderation attestation verified against the pinned key,
 * (3) TK from the signed key record (`GET/POST /v1/chats/:chat/key`), unwrapped with crypto_box_seal
 * (X25519 + XSalsa20-Poly1305, BLAKE2b nonce) and checked against its BLAKE2b `tkh`, and (4) a persisted
 * per-chat ReplayGuard and seq. [com.x2f.demo.core.crypto.NativeChatProofCrypto] is AES-256-GCM under an
 * HKDF'd X25519 secret with no signature: it is not wire-compatible with any of that, so it is not used
 * here (a line sealed with it would be unreadable to the web and to the moderator).
 */
object UnavailableLiveChatCodec : LiveChatCodec {
    const val REASON = "chat-unavailable"

    override suspend fun seal(chat: String, text: String): JsonObject = throw LiveChatUnavailableException(REASON)

    override suspend fun open(chat: String, envelope: ChatEnvelopeDto): String? = null
}
