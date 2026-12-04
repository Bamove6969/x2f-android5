package com.x2f.demo.core.escrow

/*
 * One party's multisig wallet session, as the escrow party drives it (Bamove6969/X2F origin/main
 * packages/escrow/src/engine.ts `EscrowEngine` / `EscrowSession`): setup (prepare → make → exchange,
 * repeated until ready → address) and settlement (sync, export/import of multisig info, build / check /
 * sign / submit a release, and the chain reads the party checks a release by), saved after every step.
 *
 * The settlement calls default to refusing with `unsupported`, so a session without them can never sign
 * anything (the native session implements them over JNI contract v3); the chain-proof reads of [MultisigChainProofs] are
 * optional, as they are in the web (`session.txKeyPays?`): a party whose session lacks them proves nothing (the native
 * session has them since JNI contract v4, all but the moderator's proveTx).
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
 * engine.ts `EscrowError`. [code] is the web's: `bad-multisig` (a peer message that is not of this round, a
 * signer key taken twice, a finished wallet that is not a 2-of-3), `not-ready` (address before setup ended,
 * nothing to sweep yet, no multisig info exchanged), `bad-saved-session`, `daemon-unavailable` (retry
 * later), `payout-mismatch` (a tx set that is not exactly the outcome, stale multisig info), `bad-payouts`,
 * `build-failed` (wallet2 refused to build; [UNBUILDABLE][ReleaseMath.UNBUILDABLE] is permanent),
 * `bad-spend-info`, or `unsupported` (Android only: this engine has no multisig session or call).
 */
class EscrowEngineException(val code: String, detail: String? = null) : Exception(if (detail != null) "$code: $detail" else code) {
    companion object {
        const val BAD_MULTISIG = "bad-multisig"
        const val NOT_READY = "not-ready"
        const val BAD_SAVED_SESSION = "bad-saved-session"
        const val DAEMON_UNAVAILABLE = "daemon-unavailable"
        const val UNSUPPORTED = "unsupported"
        const val PAYOUT_MISMATCH = "payout-mismatch"
        const val BAD_PAYOUTS = "bad-payouts"
        const val BUILD_FAILED = "build-failed"
        const val BAD_SPEND_INFO = "bad-spend-info"
    }
}

/** engine.ts `EscrowSession`. Calls never interleave: the party runs one step at a time. */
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

    // ── settlement (engine.ts; refused with `unsupported` unless the session implements it) ──

    /** The escrow's balance and unlocked part after a wallet refresh; `daemon-unavailable` on a timeout. */
    suspend fun sync(): EscrowBalance = unsupported("sync")

    /** Every tx paying the escrow, from the last sync (pool included). */
    suspend fun incoming(): List<Incoming> = unsupported("incoming")

    /** export_multisig_info: fresh signing nonces for the next release (saved with the wallet before it leaves). */
    suspend fun exportState(): String = unsupported("exportState")

    /** import_multisig_info of every peer's info in one call. */
    suspend fun importState(peers: List<String>): Unit = unsupported("importState")

    /** Sweep the whole escrow to [payouts]; the fee comes off the bearers (ReleaseMath.networkFeeShares). */
    suspend fun buildRelease(payouts: List<Payout>): BuiltRelease = unsupported("buildRelease")

    /** Decode and check a set without signing; the fee bound it checked against. `payout-mismatch` for any failure. */
    suspend fun checkRelease(txSet: String, expected: List<Payout>, maxFee: java.math.BigInteger? = null): java.math.BigInteger = unsupported("checkRelease")

    /** Check, then sign exactly that set. Nothing is signed if the check fails. */
    suspend fun signRelease(txSet: String, expected: List<Payout>, maxFee: java.math.BigInteger? = null): SignedRelease = unsupported("signRelease")

    /** Broadcast a signed set; its tx hash. */
    suspend fun submit(signedHex: String): String = unsupported("submit")

    /** Where the daemon has this tx. */
    suspend fun txStatus(txHash: String): TxStatus = unsupported("txStatus")

    /** True only for a tx in a block. */
    suspend fun txSeen(txHash: String): Boolean = unsupported("txSeen")

    /** True only when this wallet records txHash as a confirmed tx that spent the escrow's own outputs. */
    suspend fun spentBy(txHash: String): Boolean = unsupported("spentBy")

    /**
     * engine.ts `EscrowSession.close`: releases the wallet (the native one holds its keys in memory). Idempotent;
     * every call after it may refuse. The party calls it once it stops or fails. The default does nothing (staging).
     */
    suspend fun close() {}
}

/**
 * engine.ts's optional session reads (`chainHeight?`, `outgoing?`, `txKey?`, `txKeyPays?`, `txHeight?`,
 * `proveTx?`): a session that implements this interface has all of them; the party treats one that does
 * not as the web treats a test double without them (nothing proven by a tx key, no outgoing view).
 */
interface MultisigChainProofs {
    suspend fun chainHeight(): Long

    suspend fun outgoing(): List<Outgoing>

    /** The secret key of a tx this wallet submitted, or null. */
    suspend fun txKey(txHash: String): String?

    /**
     * With a tx's secret key: what each address received, whether it is in the pool, its fee ([knownFeeAtomic]
     * when given); null when the key does not fit or the tx is unknown; [TxKeyPaysUnavailable] when the
     * daemon could not read the tx.
     */
    suspend fun txKeyPays(txHash: String, txKey: String, addresses: List<String>, knownFeeAtomic: java.math.BigInteger? = null): TxKeyPaysResult

    suspend fun txHeight(txHash: String): Long?

    suspend fun proveTx(txHash: String, txKey: String, addresses: List<String>): TxProof?
}

/** txKeyPays(): a payment, null (no fit), or unavailable. */
sealed interface TxKeyPaysResult
data class TxKeyPaysFound(val payment: TxKeyPayment) : TxKeyPaysResult
data object TxKeyPaysNone : TxKeyPaysResult
data object TxKeyPaysUnavailable : TxKeyPaysResult

private fun unsupported(call: String): Nothing = throw EscrowEngineException(EscrowEngineException.UNSUPPORTED, "this session has no $call")
