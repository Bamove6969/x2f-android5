package com.x2f.demo.core.escrow

import com.x2f.demo.core.crypto.ChatProtocolV2
import com.x2f.demo.core.security.KeystoreVault
import com.x2f.demo.core.security.requireJsonTextDepth

/**
 * Where the signals state ([SignalsState]: replay guard, seq, the counterparty's adopted address and deal,
 * the ack) is kept: [KeystoreVault] only (Android Keystore AES-256-GCM), one entry per signals channel,
 * never plaintext on disk. Writes are synchronous ([KeystoreVault.putSecret] `sync = true`): the session
 * acts on a frame, or sends one, only after its save returned, so a crash can never replay a seq or
 * reuse one (web runtime.ts keeps the same fields in the escrow record, saved before acting).
 */
class SignalsStateStore(private val vault: SignalsVault) {
    private fun key(channel: String): String {
        require(ChatProtocolV2.isValidTrade(channel)) { "signals store: invalid channel" }
        return "$KEY_PREFIX$channel"
    }

    /**
     * The stored state, or a fresh one only when no entry exists for [channel]. An entry that is present
     * but can never be decrypted (a bad GCM tag, bad Base64, a regenerated Keystore key) or does not parse
     * is `bad-record`, never a fresh state: an empty replay guard and seq 0 would let the relay replay every
     * earlier peer frame, and get this side's new frames refused as replays. A transient vault failure throws.
     */
    fun load(channel: String): SignalsState {
        val k = key(channel)
        val text = vault.read(k)
        if (text == null) {
            if (vault.contains(k)) throw LocalEscrowException(LocalEscrowException.BAD_RECORD)
            return SignalsState.new(channel)
        }
        val state = try {
            requireJsonTextDepth(text) // before any parse (fromWire checks again): a deep entry is bad-record, never a StackOverflowError
            SignalsState.fromWire(text)
        } catch (e: IllegalArgumentException) {
            throw LocalEscrowException(LocalEscrowException.BAD_RECORD)
        }
        if (state.channel != channel) throw LocalEscrowException(LocalEscrowException.BAD_RECORD)
        return state
    }

    /** Stores [state]; returns only once the vault write landed (throws otherwise). */
    fun save(state: SignalsState) {
        vault.write(key(state.channel), state.toWire())
    }

    companion object {
        const val KEY_PREFIX = "escrow_signals_v1_"
    }
}

/** The vault seam of [SignalsStateStore] (a fake in unit tests). Values are encrypted at rest. */
interface SignalsVault {
    /** The value under [key]; null when missing OR permanently undecryptable; throws on a transient failure. */
    fun read(key: String): String?

    /** Whether an entry exists under [key], decryptable or not. */
    fun contains(key: String): Boolean

    /** Stores [value]; returns only once it is durable, throws otherwise. */
    fun write(key: String, value: String)

    /**
     * Removes [key]; true only once that is durable. The default removes nothing (false): a vault that cannot
     * forget keeps the entry, never half of a trade.
     */
    fun erase(key: String): Boolean = false
}

/** [KeystoreVault] as a [SignalsVault]: reads via `getSecretOrThrow`, writes with `commit()`. */
fun KeystoreVault.asSignalsVault(): SignalsVault {
    val vault = this
    return object : SignalsVault {
        override fun read(key: String): String? = vault.getSecretOrThrow(key)
        override fun contains(key: String): Boolean = vault.contains(key)
        override fun write(key: String, value: String) = vault.putSecret(key, value, sync = true)
        override fun erase(key: String): Boolean {
            vault.remove(key, sync = true)
            return true
        }
        override fun toString(): String = "DurableKeystoreSignalsVault"
    }
}
