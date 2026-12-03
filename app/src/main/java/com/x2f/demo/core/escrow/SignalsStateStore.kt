package com.x2f.demo.core.escrow

import com.x2f.demo.core.crypto.ChatProtocolV2
import com.x2f.demo.core.security.KeystoreVault

/**
 * Where the signals state ([SignalsState]: replay guard, seq, the counterparty's adopted address and deal,
 * the ack) is kept: [KeystoreVault] only (Android Keystore AES-256-GCM), one entry per signals channel,
 * never plaintext on disk. Writes are synchronous ([KeystoreVault.putSecret] `sync = true`): the session
 * acts on a frame, or sends one, only after its save returned, so a crash can never replay a seq or
 * reuse one (web runtime.ts keeps the same fields in the escrow record, saved before acting).
 */
class SignalsStateStore(private val vault: LocalEscrowVault) {
    private fun key(channel: String): String {
        require(ChatProtocolV2.isValidTrade(channel)) { "signals store: invalid channel" }
        return "$KEY_PREFIX$channel"
    }

    /** The stored state, a fresh one when none is stored; throws on a transient vault failure or a corrupt entry (never a silent reset). */
    fun load(channel: String): SignalsState {
        val text = vault.read(key(channel)) ?: return SignalsState.new(channel)
        val state = try {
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

/** [KeystoreVault] as a [LocalEscrowVault] whose writes are durable (`commit()`) before they return. */
fun KeystoreVault.asDurableEscrowVault(): LocalEscrowVault {
    val vault = this
    return object : LocalEscrowVault {
        override fun read(key: String): String? = vault.getSecretOrThrow(key)
        override fun write(key: String, value: String) = vault.putSecret(key, value, sync = true)
        override fun toString(): String = "DurableKeystoreEscrowVault"
    }
}
