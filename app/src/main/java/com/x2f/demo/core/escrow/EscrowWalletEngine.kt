package com.x2f.demo.core.escrow

import com.x2f.demo.core.crypto.Ed25519RulingVerifier
import com.x2f.demo.core.crypto.canonicalRulingBytes
import com.x2f.demo.core.security.EscrowOutcome
import com.x2f.demo.core.security.PayoutOutput
import com.x2f.demo.core.security.VerifiedRuling
import java.security.PublicKey

internal const val MULTISIG_THRESHOLD = 2
internal const val MULTISIG_TOTAL_SIGNERS = 3
internal const val REQUIRED_PEER_COUNT = MULTISIG_TOTAL_SIGNERS - 1

/**
 * Execution mode for [EscrowWalletEngine]:
 * - [STAGING_TEST]: deterministic Stage-1 in-process engine for staging, UI, and policy testing.
 * - [NATIVE_MONERO_JNI]: Stage-2 native `wallet2` JNI engine for production Monero multisig.
 */
enum class WalletEngineMode {
    STAGING_TEST,
    NATIVE_MONERO_JNI,
}

/**
 * Output of the local device's `prepare_multisig` round.
 */
data class MultisigPrepareResult(
    val tradeCode: String,
    val localMultisigInfo: String,
    val localPublicKeyHex: String,
)

/**
 * Output of finalizing a 2-of-3 multisig escrow address via `make_multisig`.
 */
data class MultisigAddressResult(
    val tradeCode: String,
    val escrowAddress: String,
    val threshold: Int = MULTISIG_THRESHOLD,
    val totalSigners: Int = MULTISIG_TOTAL_SIGNERS,
)

/**
 * Outcome of an on-device co-signing request.
 */
sealed interface SignTxResult {
    data class Signed(
        val signedTxHex: String,
        val txHash: String,
    ) : SignTxResult

    data class Refused(
        val reason: String,
    ) : SignTxResult
}

/**
 * Pluggable Monero 2-of-3 multisig escrow wallet engine contract shared by Stage-1
 * (`StagingEscrowWalletEngine`, debug builds only: `app/src/debug/`) and Stage-2
 * ([NativeMoneroWalletEngine], native `wallet2` through JNI) implementations.
 */
interface EscrowWalletEngine {
    val mode: WalletEngineMode

    suspend fun prepareMultisig(tradeCode: String): MultisigPrepareResult

    suspend fun makeMultisig(
        tradeCode: String,
        peerMultisigInfos: List<String>,
    ): MultisigAddressResult

    suspend fun cosignTransaction(
        tradeCode: String,
        escrowAddress: String,
        outcome: EscrowOutcome,
        ownRole: String,
        ownPayoutAddress: String,
        payoutPinned: Boolean,
        outputs: List<PayoutOutput>,
        ruling: VerifiedRuling?,
        firstRecordedWinner: String?,
        unsignedTxHex: String,
    ): SignTxResult

    /**
     * A fresh wallet for one trade's escrow party (engine.ts `EscrowEngine.create`), driven by [EscrowParty].
     * The default refuses (`unsupported`), so an engine that has no multisig session can never start a party.
     */
    suspend fun createMultisigSession(): MultisigSession =
        throw EscrowEngineException(EscrowEngineException.UNSUPPORTED, "$mode has no multisig session")

    /**
     * engine.ts `EscrowEngine.resume`: the session a party saved. Refuses like [createMultisigSession]. An empty cache
     * opens only with [keysOnlyAllowed] (a trade restored from a backup, after its fresh round).
     */
    suspend fun resumeMultisigSession(saved: SavedMultisigSession, keysOnlyAllowed: Boolean = false): MultisigSession =
        throw EscrowEngineException(EscrowEngineException.UNSUPPORTED, "$mode has no multisig session")
}

/**
 * Verifies a raw Ed25519 moderation ruling signature on-device against the pinned
 * moderation key, builds the [VerifiedRuling] from the verification result (never from
 * an untrusted API field), and delegates to [EscrowWalletEngine.cosignTransaction].
 *
 * The signed bytes must equal the canonical encoding this device computes for the trade,
 * escrow address, round, winner, and payouts; any mismatch yields an unverified ruling,
 * which the [com.x2f.demo.core.security.evaluateCosign] gate refuses.
 */
suspend fun verifyRulingAndCosign(
    engine: EscrowWalletEngine,
    rulingVerifier: Ed25519RulingVerifier,
    tradeCode: String,
    escrowAddress: String,
    outcome: EscrowOutcome,
    ownRole: String,
    ownPayoutAddress: String,
    payoutPinned: Boolean,
    outputs: List<PayoutOutput>,
    rulingRound: Int,
    rulingWinner: String,
    rulingPayouts: List<PayoutOutput>,
    rulingMessageBytes: ByteArray,
    rulingSignature: ByteArray,
    moderationPublicKey: PublicKey,
    firstRecordedWinner: String?,
    unsignedTxHex: String,
): SignTxResult {
    val expectedCanonical = canonicalRulingBytes(
        tradeCode = tradeCode,
        escrowAddress = escrowAddress,
        round = rulingRound,
        winner = rulingWinner,
        outputs = rulingPayouts,
    )
    val isValid = rulingMessageBytes.contentEquals(expectedCanonical) &&
        rulingVerifier.verify(
            publicKey = moderationPublicKey,
            message = rulingMessageBytes,
            signature = rulingSignature,
        )

    val verifiedRuling = VerifiedRuling(
        tradeCode = tradeCode,
        escrowAddress = escrowAddress,
        round = rulingRound,
        winner = rulingWinner,
        signatureVerified = isValid,
        payouts = rulingPayouts,
    )

    return engine.cosignTransaction(
        tradeCode = tradeCode,
        escrowAddress = escrowAddress,
        outcome = outcome,
        ownRole = ownRole,
        ownPayoutAddress = ownPayoutAddress,
        payoutPinned = payoutPinned,
        outputs = outputs,
        ruling = verifiedRuling,
        firstRecordedWinner = firstRecordedWinner,
        unsignedTxHex = unsignedTxHex,
    )
}
