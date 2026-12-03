package com.x2f.demo.core.escrow

/*
 * One party's multisig wallet session, as the escrow party drives it (Bamove6969/X2F origin/main
 * packages/escrow/src/engine.ts `EscrowEngine` / `EscrowSession`, setup half): prepare → make → exchange
 * (repeated until ready) → address, saved after every step. The settlement half (export/import, build,
 * sign, submit, sync) is not here: Android does not run the release protocol yet.
 */

/**
 * A session's wallet as saved text (engine.ts `SavedSession`): base64 keys and cache. It holds the wallet's
 * secret keys, so it is only ever stored inside the party state in [PartyStateStore] (KeystoreVault).
 */
data class SavedMultisigSession(val v: Int, val keys: String, val cache: String) {
    override fun toString(): String = "SavedMultisigSession(v=$v)"
}

/** engine.ts `exchange` result: the next kex message, or `ready` once the wallet is a finished multisig. */
data class KexResult(val hex: String, val ready: Boolean)

/**
 * engine.ts `EscrowError` for the setup calls. [code] is the web's: `bad-multisig` (a peer message that is
 * not of this round, a signer key taken twice, a finished wallet that is not a 2-of-3), `not-ready`
 * (address before setup ended), `bad-saved-session`, `daemon-unavailable`, or `unsupported` (Android only:
 * this engine has no multisig session).
 */
class EscrowEngineException(val code: String, detail: String? = null) : Exception(if (detail != null) "$code: $detail" else code) {
    companion object {
        const val BAD_MULTISIG = "bad-multisig"
        const val NOT_READY = "not-ready"
        const val BAD_SAVED_SESSION = "bad-saved-session"
        const val DAEMON_UNAVAILABLE = "daemon-unavailable"
        const val UNSUPPORTED = "unsupported"
    }
}

/** engine.ts `EscrowSession`, setup only. Calls never interleave: the party runs one step at a time. */
interface MultisigSession {
    /**
     * wallet2 prepare_multisig: this wallet's round-1 kex message. It names the same signer key every time, but
     * wallet2 signs it afresh on each call, so the bytes may differ (the staging fake's do not). Only for a wallet
     * that is not multisig yet: the native session refuses it after make (`bad-multisig`).
     */
    suspend fun prepare(): String

    /**
     * make_multisig from both peers' round-1 messages (in role order). Refuses with `bad-multisig` unless
     * there are exactly two, each a round-1 message, and the three signer keys (own included) are distinct.
     */
    suspend fun make(peers: List<String>): String

    /** exchange_multisig_keys with both peers' messages of the current round. */
    suspend fun exchange(peers: List<String>): KexResult

    /** The escrow address of a finished 2-of-3 wallet only: `not-ready` before, `bad-multisig` for another shape. */
    suspend fun address(): String

    suspend fun save(): SavedMultisigSession

    /**
     * engine.ts `EscrowSession.close`: releases the wallet (the native one holds its keys in memory). Idempotent;
     * every call after it may refuse. The party calls it once it stops or fails. The default does nothing (staging).
     */
    suspend fun close() {}
}
