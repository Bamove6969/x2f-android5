package com.x2f.demo.core.escrow

import com.x2f.demo.core.crypto.ChatProtocolV2
import com.x2f.demo.core.security.requireJsonTextDepth

/**
 * Where an escrow party's state ([PartyState]: the wallet session's keys and cache, the replay guard, the
 * seq, every setup message sent and received, the derived address) is kept: [KeystoreVault] only
 * (Android Keystore AES-256-GCM), one entry per escrow channel, never plaintext on disk. The same
 * fail-closed rules as [SignalsStateStore]:
 *  - present but undecryptable (bad GCM tag, bad Base64, a regenerated Keystore key) or not parseable is
 *    `bad-record`, NEVER a fresh party: a fresh one would make a new wallet (another escrow address) and
 *    restart its seq at 0 under an empty replay guard;
 *  - text is depth-checked before any kotlinx parse;
 *  - [save] returns only once the write landed (`commit()`): the party acts on a frame, or sends one, only
 *    after its save returned.
 */
class PartyStateStore(private val vault: SignalsVault, val channel: String) : PartyStore {
    init {
        require(ChatProtocolV2.isValidTrade(channel)) { "party store: invalid channel" }
    }

    private val key: String = "$KEY_PREFIX$channel"

    /** The stored state's text, or null only when no entry exists. Throws `bad-record`, or a transient vault failure. */
    override suspend fun load(): String? {
        val text = vault.read(key)
        if (text == null) {
            if (vault.contains(key)) throw LocalEscrowException(LocalEscrowException.BAD_RECORD)
            return null
        }
        try {
            requireJsonTextDepth(text) // before any parse (fromWire checks again): deep text is bad-record
            PartyState.fromWire(text, channel)
        } catch (_: IllegalArgumentException) {
            throw LocalEscrowException(LocalEscrowException.BAD_RECORD)
        }
        return text
    }

    override suspend fun save(wire: String) {
        vault.write(key, wire)
    }

    override fun toString(): String = "PartyStateStore($channel)"

    companion object {
        const val KEY_PREFIX = "escrow_party_v1_"
    }
}
