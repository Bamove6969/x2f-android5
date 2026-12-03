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
import java.security.PublicKey
import java.util.concurrent.ConcurrentHashMap
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext

/**
 * First-round multisig message prefix X2F requires from wallet2
 * (X2F web: `packages/escrow/src/monero.ts` `kexSignerKey`).
 */
internal const val NATIVE_MULTISIG_INFO_PREFIX = "MultisigxV2R1"

/** A round-1 kex message body decodes to this many bytes; the signer key is bytes 32 until 64. */
private const val KEX_MESSAGE_BYTES = 128
private const val KEX_SIGNER_KEY_START = 32
private const val KEX_SIGNER_KEY_END = 64

/**
 * The signer public key inside a `MultisigxV2R1` round-1 message, or null when the message
 * is not one (X2F web: `kexSignerKey`, `packages/escrow/src/monero.ts`).
 */
internal fun kexSignerKey(multisigInfo: String): ByteArray? {
    if (!multisigInfo.startsWith(NATIVE_MULTISIG_INFO_PREFIX)) return null
    val body = MoneroBase58.decode(multisigInfo.removePrefix(NATIVE_MULTISIG_INFO_PREFIX)) ?: return null
    if (body.size != KEX_MESSAGE_BYTES) return null
    return body.copyOfRange(KEX_SIGNER_KEY_START, KEX_SIGNER_KEY_END)
}

/** Why [NativeMoneroWalletEngine.createMultisigSession] refuses: the bridge has no multisig session. */
const val NATIVE_SESSION_MISSING =
    "MoneroNativeBridge has no exchange_multisig_keys, multisig info or wallet save/open (JNI contract v1)"

/** [SignTxResult.Refused] reason when `libx2f_monero.so` is not loaded. */
const val REFUSED_NATIVE_UNAVAILABLE = "native-wallet-unavailable"

/** [SignTxResult.Refused] reason when the native result breaks the field contract. */
const val REFUSED_NATIVE_MALFORMED = "native-malformed-result"

/** [SignTxResult.Refused] reason prefix for a native error code (`native-error:<CODE>`). */
const val REFUSED_NATIVE_ERROR_PREFIX = "native-error:"

/**
 * [SignTxResult.Refused] reason when the tx set could not be described natively, so it was
 * never checked against the payouts and must not be signed.
 */
const val REFUSED_NATIVE_TXSET_UNVERIFIED = "native-txset-unverified"

/**
 * Typed fail-closed errors from [NativeMoneroWalletEngine]. None of them is ever turned
 * into a success, and none of them moves funds.
 */
sealed class NativeMoneroException(
    val code: String,
    message: String,
) : IllegalStateException(message) {
    /** The native library is not packaged or did not load (default builds). */
    class Unavailable(val reason: String) :
        NativeMoneroException(REFUSED_NATIVE_UNAVAILABLE, "Native Monero wallet unavailable: $reason")

    /** wallet2 (or the "not built" stub) returned an error code. */
    class NativeError(val nativeCode: String, val nativeMessage: String) :
        NativeMoneroException(
            "$REFUSED_NATIVE_ERROR_PREFIX$nativeCode",
            "Native Monero wallet error $nativeCode: $nativeMessage",
        )

    /** The native result did not match the [MoneroNativeBridge] field contract. */
    class MalformedResult(val detail: String) :
        NativeMoneroException(REFUSED_NATIVE_MALFORMED, "Malformed native Monero result: $detail")
}

/**
 * Stage-2 [EscrowWalletEngine] backed by native `wallet2` (monero_c) through
 * [MoneroNativeBridge].
 *
 * Fail-closed rules:
 * - When the library is not loaded, [prepareMultisig] / [makeMultisig] throw
 *   [NativeMoneroException.Unavailable] and [cosignTransaction] returns
 *   [SignTxResult.Refused] with [REFUSED_NATIVE_UNAVAILABLE]. The bridge is never called.
 * - [evaluateCosign] runs in Kotlin before any native call; a policy refusal never reaches
 *   native code.
 * - Tx-set binding: the exact `unsignedTxHex` is described natively and must pass
 *   [CheckedTxSet.check] (one tx, no change, unlock 0, exact payouts, bounded fee) before
 *   [MoneroNativeBridge.signMultisigTxHex] can even be called; otherwise
 *   [REFUSED_NATIVE_TXSET_UNVERIFIED] or a `txset-*` reason.
 * - Native results are validated field by field; anything off-contract is an error.
 * - All native calls, from every engine instance, are serialised on one process-wide lane
 *   (one wallet thread, X2F invariant I15).
 */
class NativeMoneroWalletEngine(
    private val bridge: MoneroNativeBridge = JniMoneroNativeBridge,
    private val rulingVerifier: Ed25519RulingVerifier = JcaEd25519RulingVerifier(),
    private val walletDispatcher: CoroutineDispatcher = Dispatchers.IO,
    private val maxFeeAtomic: Long = MAX_NETWORK_FEE_ATOMIC,
) : EscrowWalletEngine {

    override val mode: WalletEngineMode = WalletEngineMode.NATIVE_MONERO_JNI

    /** Own round-1 message per trade, to refuse a peer that replays this device's signer key. */
    private val localInfos = ConcurrentHashMap<String, String>()

    /** True only when `libx2f_monero.so` loaded and its contract version matches. */
    val isNativeAvailable: Boolean
        get() = bridge.loadState() is NativeLoadState.Loaded

    override suspend fun prepareMultisig(tradeCode: String): MultisigPrepareResult {
        require(tradeCode.isNotBlank()) { "tradeCode must not be blank" }
        requireLoaded()

        val fields = okFieldsOrThrow(onWalletLane { bridge.prepareMultisig(tradeCode) }, expected = 2)
        val (info, publicKeyHex) = fields
        if (kexSignerKey(info) == null) {
            throw NativeMoneroException.MalformedResult(
                "multisig info is not a $NATIVE_MULTISIG_INFO_PREFIX round-1 message",
            )
        }
        if (!isLowerHex(publicKeyHex, length = 64)) {
            throw NativeMoneroException.MalformedResult("public key is not 32-byte lowercase hex")
        }
        localInfos[tradeCode] = info
        return MultisigPrepareResult(
            tradeCode = tradeCode,
            localMultisigInfo = info,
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
        require(peerMultisigInfos.toSet().size == peerMultisigInfos.size) {
            "peerMultisigInfos must be distinct"
        }
        val peerKeys = peerMultisigInfos.map { info ->
            requireNotNull(kexSignerKey(info)) {
                "peer multisig info is not a $NATIVE_MULTISIG_INFO_PREFIX round-1 message"
            }
        }
        val ownKey = localInfos[tradeCode]?.let(::kexSignerKey)
        val allKeys = (peerKeys + listOfNotNull(ownKey)).map { it.toList() }
        require(allKeys.toSet().size == allKeys.size) {
            "multisig signer keys must be distinct (own and both peers)"
        }
        requireLoaded()

        val fields = okFieldsOrThrow(
            onWalletLane { bridge.makeMultisig(tradeCode, peerMultisigInfos, MULTISIG_THRESHOLD) },
            expected = 3,
        )
        val escrowAddress = fields[0]
        val threshold = fields[1].toIntOrNull()
        val totalSigners = fields[2].toIntOrNull()
        if (threshold != MULTISIG_THRESHOLD || totalSigners != MULTISIG_TOTAL_SIGNERS) {
            throw NativeMoneroException.MalformedResult(
                "wallet is not $MULTISIG_THRESHOLD-of-$MULTISIG_TOTAL_SIGNERS (got ${fields[1]}-of-${fields[2]})",
            )
        }
        if (!isValidMoneroAddress(escrowAddress)) {
            throw NativeMoneroException.MalformedResult("escrow address failed Monero address validation")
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
        if (!isNativeAvailable) {
            return SignTxResult.Refused(REFUSED_NATIVE_UNAVAILABLE)
        }

        // Describe, check, and sign under one hold of the lane so nothing interleaves.
        return onWalletLane {
            val description = when (val described = bridge.describeMultisigTxSet(tradeCode, unsignedTxHex)) {
                is NativeCallResult.Err -> return@onWalletLane SignTxResult.Refused(REFUSED_NATIVE_TXSET_UNVERIFIED)
                is NativeCallResult.Ok -> TxSetDescription.fromFields(described.fields)
                    ?: return@onWalletLane SignTxResult.Refused(REFUSED_NATIVE_TXSET_UNVERIFIED)
            }
            val checked = when (
                val check = CheckedTxSet.check(unsignedTxHex, description, outputs, maxFeeAtomic)
            ) {
                is TxSetCheckResult.Rejected -> return@onWalletLane SignTxResult.Refused(check.reason)
                is TxSetCheckResult.Passed -> check.txSet
            }
            mapSigned(bridge.signMultisigTxHex(tradeCode, escrowAddress, checked))
        }
    }

    /**
     * NOT IMPLEMENTED (fails closed). The escrow party ([EscrowParty]) needs a wallet2 session that can
     * prepare, make, run exchange_multisig_keys rounds, read the finished wallet's shape and address, and be
     * saved and reopened. [MoneroNativeBridge] exposes only prepare_multisig and a make_multisig that
     * returns the address directly: there is no exchange_multisig_keys, no multisig-info read and no
     * session save/restore. So this refuses before any wallet call, and a party on this engine stops before
     * it sends anything. Needs (JNI contract v2): nativeExchangeMultisigKeys, nativeMultisigInfo
     * (ready, threshold, total), nativeWalletSave / nativeWalletOpen.
     */
    override suspend fun createMultisigSession(): MultisigSession =
        throw EscrowEngineException(EscrowEngineException.UNSUPPORTED, NATIVE_SESSION_MISSING)

    /** NOT IMPLEMENTED: see [createMultisigSession]. */
    override suspend fun resumeMultisigSession(saved: SavedMultisigSession): MultisigSession =
        throw EscrowEngineException(EscrowEngineException.UNSUPPORTED, NATIVE_SESSION_MISSING)

    private fun mapSigned(result: NativeCallResult): SignTxResult = when (result) {
        is NativeCallResult.Err -> SignTxResult.Refused("$REFUSED_NATIVE_ERROR_PREFIX${result.code}")
        is NativeCallResult.Ok -> {
            val fields = result.fields
            if (fields.size != 2 || !isLowerHex(fields[0]) || !isLowerHex(fields[1], length = 64)) {
                SignTxResult.Refused(REFUSED_NATIVE_MALFORMED)
            } else {
                SignTxResult.Signed(signedTxHex = fields[0], txHash = fields[1])
            }
        }
    }

    /** See [verifyRulingAndCosign]: the ruling is verified on-device before any signing. */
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
    ): SignTxResult = verifyRulingAndCosign(
        engine = this,
        rulingVerifier = rulingVerifier,
        tradeCode = tradeCode,
        escrowAddress = escrowAddress,
        outcome = outcome,
        ownRole = ownRole,
        ownPayoutAddress = ownPayoutAddress,
        payoutPinned = payoutPinned,
        outputs = outputs,
        rulingRound = rulingRound,
        rulingWinner = rulingWinner,
        rulingPayouts = rulingPayouts,
        rulingMessageBytes = rulingMessageBytes,
        rulingSignature = rulingSignature,
        moderationPublicKey = moderationPublicKey,
        firstRecordedWinner = firstRecordedWinner,
        unsignedTxHex = unsignedTxHex,
    )

    private fun requireLoaded() {
        val state = bridge.loadState()
        if (state is NativeLoadState.Unavailable) {
            throw NativeMoneroException.Unavailable(state.reason)
        }
    }

    private suspend fun <T> onWalletLane(block: suspend () -> T): T =
        walletLane.withLock { withContext(walletDispatcher) { block() } }

    private companion object {
        /** Process-wide: one native wallet thread no matter how many engines exist (I15). */
        val walletLane = Mutex()
    }

    private fun okFieldsOrThrow(result: NativeCallResult, expected: Int): List<String> = when (result) {
        is NativeCallResult.Err -> throw NativeMoneroException.NativeError(result.code, result.message)
        is NativeCallResult.Ok -> {
            if (result.fields.size != expected) {
                throw NativeMoneroException.MalformedResult(
                    "expected $expected fields, got ${result.fields.size}",
                )
            }
            result.fields
        }
    }
}

private fun isLowerHex(value: String, length: Int? = null): Boolean {
    if (value.isEmpty() || value.length % 2 != 0) return false
    if (length != null && value.length != length) return false
    return value.all { it in '0'..'9' || it in 'a'..'f' }
}
