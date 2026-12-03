package com.x2f.demo.core.escrow

import com.x2f.demo.core.crypto.Ed25519RulingVerifier
import com.x2f.demo.core.crypto.JcaEd25519RulingVerifier
import com.x2f.demo.core.crypto.canonicalRulingBytes
import com.x2f.demo.core.crypto.isValidMoneroAddress
import com.x2f.demo.core.security.CosignDecision
import com.x2f.demo.core.security.EscrowOutcome
import com.x2f.demo.core.security.PayoutOutput
import com.x2f.demo.core.security.VerifiedRuling
import com.x2f.demo.core.security.evaluateCosign
import java.nio.ByteBuffer
import java.security.MessageDigest
import java.security.PublicKey

private const val MONERO_BASE58_ALPHABET =
    "123456789ABCDEFGHJKLMNPQRSTUVWXYZabcdefghijkmnopqrstuvwxyz"
private const val MONERO_SUBADDRESS_BODY_LEN = 94
private const val MULTISIG_THRESHOLD = 2
private const val MULTISIG_TOTAL_SIGNERS = 3
private const val REQUIRED_PEER_COUNT = MULTISIG_TOTAL_SIGNERS - 1

private const val PREPARE_KEY_DOMAIN = "x2f:staging:multisig-prepare-key:v1"
private const val PREPARE_INFO_DOMAIN = "x2f:staging:multisig-prepare-info:v1"
private const val MAKE_ADDRESS_DOMAIN = "x2f:staging:multisig-address:v1"
private const val COSIGN_SIG_DOMAIN = "x2f:staging:cosign-sig:v1"
private const val COSIGN_TXHASH_DOMAIN = "x2f:staging:cosign-txhash:v1"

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
 * ([StagingEscrowWalletEngine]) and Stage-2 native JNI implementations.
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
}

/**
 * Deterministic Stage-1 implementation of [EscrowWalletEngine].
 *
 * Enforces the exact same fail-closed [evaluateCosign] policy gate and Ed25519 ruling
 * verification invariants as the Stage-2 native wallet engine.
 */
class StagingEscrowWalletEngine(
    private val rulingVerifier: Ed25519RulingVerifier = JcaEd25519RulingVerifier(),
) : EscrowWalletEngine {

    override val mode: WalletEngineMode = WalletEngineMode.STAGING_TEST

    override suspend fun prepareMultisig(tradeCode: String): MultisigPrepareResult {
        require(tradeCode.isNotBlank()) { "tradeCode must not be blank" }

        val publicKeyHex = sha256Hex(PREPARE_KEY_DOMAIN, tradeCode)
        val infoDigestHex = sha256Hex(PREPARE_INFO_DOMAIN, tradeCode, publicKeyHex)
        val localMultisigInfo = "MultisigV1$infoDigestHex"

        return MultisigPrepareResult(
            tradeCode = tradeCode,
            localMultisigInfo = localMultisigInfo,
            localPublicKeyHex = publicKeyHex,
        )
    }

    override suspend fun makeMultisig(
        tradeCode: String,
        peerMultisigInfos: List<String>,
    ): MultisigAddressResult {
        require(tradeCode.isNotBlank()) { "tradeCode must not be blank" }
        require(peerMultisigInfos.size == REQUIRED_PEER_COUNT) {
            "2-of-3 multisig requires exactly $REQUIRED_PEER_COUNT peer multisig infos, got ${peerMultisigInfos.size}"
        }
        require(peerMultisigInfos.all { it.isNotBlank() }) {
            "peerMultisigInfos must not contain blank entries"
        }

        val sortedPeers = peerMultisigInfos.sorted()
        val escrowAddress = deriveDeterministicSubaddress(tradeCode, sortedPeers)
        check(isValidMoneroAddress(escrowAddress)) {
            "Derived staging escrow address failed Monero address validation"
        }

        return MultisigAddressResult(
            tradeCode = tradeCode,
            escrowAddress = escrowAddress,
            threshold = MULTISIG_THRESHOLD,
            totalSigners = MULTISIG_TOTAL_SIGNERS,
        )
    }

    override suspend fun cosignTransaction(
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
    ): SignTxResult {
        val decision = evaluateCosign(
            outcome = outcome,
            ownRole = ownRole,
            ownPayoutAddress = ownPayoutAddress,
            payoutPinned = payoutPinned,
            outputs = outputs,
            ruling = ruling,
            expectedTradeCode = tradeCode,
            expectedEscrowAddress = escrowAddress,
            firstRecordedWinner = firstRecordedWinner,
        )
        if (decision is CosignDecision.Reject) {
            return SignTxResult.Refused(decision.reason)
        }
        if (unsignedTxHex.isBlank()) {
            return SignTxResult.Refused("missing-unsigned-tx")
        }

        val sigInputs = buildList {
            add(COSIGN_SIG_DOMAIN)
            add(tradeCode)
            add(escrowAddress)
            add(outcome.name)
            add(ownRole)
            add(unsignedTxHex)
            for (output in outputs) {
                add(output.address)
                add(output.atomicAmount.toString())
            }
        }
        val signatureHex = sha256Hex(*sigInputs.toTypedArray())
        val signedTxHex = unsignedTxHex + signatureHex
        val txHash = sha256Hex(COSIGN_TXHASH_DOMAIN, signedTxHex)

        return SignTxResult.Signed(
            signedTxHex = signedTxHex,
            txHash = txHash,
        )
    }

    /**
     * Verifies a raw Ed25519 moderation ruling signature on-device before constructing
     * [VerifiedRuling] and delegating to [cosignTransaction].
     */
    suspend fun verifyAndCosignRuling(
        tradeCode: String,
        escrowAddress: String,
        outcome: EscrowOutcome,
        ownRole: String,
        ownPayoutAddress: String,
        payoutPinned: Boolean,
        outputs: List<PayoutOutput>,
        rulingRound: Int,
        rulingWinner: String,
        rulingPayouts: List<PayoutOutput> = outputs,
        rulingMessageBytes: ByteArray = canonicalRulingBytes(
            tradeCode = tradeCode,
            escrowAddress = escrowAddress,
            round = rulingRound,
            winner = rulingWinner,
            outputs = rulingPayouts,
        ),
        rulingSignature: ByteArray,
        moderationPublicKey: PublicKey,
        firstRecordedWinner: String? = null,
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

        return cosignTransaction(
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

    private fun deriveDeterministicSubaddress(
        tradeCode: String,
        sortedPeers: List<String>,
    ): String {
        val builder = StringBuilder(MONERO_SUBADDRESS_BODY_LEN + 1)
        builder.append('8')

        var counter = 0
        while (builder.length < MONERO_SUBADDRESS_BODY_LEN + 1) {
            val digest = sha256Bytes(
                MAKE_ADDRESS_DOMAIN,
                tradeCode,
                sortedPeers[0],
                sortedPeers[1],
                counter.toString(),
            )
            for (b in digest) {
                if (builder.length >= MONERO_SUBADDRESS_BODY_LEN + 1) break
                val idx = (b.toInt() and 0xFF) % MONERO_BASE58_ALPHABET.length
                builder.append(MONERO_BASE58_ALPHABET[idx])
            }
            counter++
        }
        return builder.toString()
    }
}

private fun sha256Bytes(vararg parts: String): ByteArray {
    val digest = MessageDigest.getInstance("SHA-256")
    for (part in parts) {
        val bytes = part.toByteArray(Charsets.UTF_8)
        digest.update(ByteBuffer.allocate(Int.SIZE_BYTES).putInt(bytes.size).array())
        digest.update(bytes)
    }
    return digest.digest()
}

private fun sha256Hex(vararg parts: String): String =
    sha256Bytes(*parts).joinToString(separator = "") { "%02x".format(it) }
