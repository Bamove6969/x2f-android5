package com.x2f.demo.core.escrow

import com.x2f.demo.core.security.PayoutOutput
import kotlin.coroutines.cancellation.CancellationException

/**
 * Whether the native `libx2f_monero.so` (JNI shim over monero_c / Wallet2 API) is usable.
 */
sealed interface NativeLoadState {
    data object Loaded : NativeLoadState

    data class Unavailable(val reason: String) : NativeLoadState
}

/**
 * Typed result of one native call, decoded from the JNI wire format (see [decodeNativeResult]).
 */
sealed interface NativeCallResult {
    data class Ok(val fields: List<String>) : NativeCallResult

    data class Err(val code: String, val message: String) : NativeCallResult
}

/**
 * Narrow Stage-2 contract between [NativeMoneroWalletEngine] and native `wallet2`.
 *
 * Every call is synchronous and blocking (JNI). The engine serialises all calls on one
 * process-wide wallet lane (X2F invariant I15), never retries a call that is still running,
 * and runs the [com.x2f.demo.core.security.evaluateCosign] policy gate in Kotlin first.
 *
 * Result field order (an [NativeCallResult.Ok] carries exactly these):
 *
 * | Call | OK fields |
 * |---|---|
 * | [prepareMultisig] | `localMultisigInfo`, `localPublicKeyHex` |
 * | [makeMultisig] | `escrowAddress`, `threshold`, `totalSigners` |
 * | [describeMultisigTxSet] | `txCount`, `fee`, `unlockTime`, `changeAmount`, `inputSum`, then `address`, `amount` per destination (amounts: decimal piconero) |
 * | [signMultisigTxHex] | `signedTxHex`, `txHash` |
 *
 * **Tx-set binding (plan doc 1.6, invariants I8 and I12).** [evaluateCosign] only checks the
 * payouts the caller *claims*; nothing in it ties `unsignedTxHex` to them. So signing takes a
 * [CheckedTxSet], which only [CheckedTxSet.check] can create, from what native
 * [describeMultisigTxSet] decoded out of the exact hex being signed: exactly one tx, no change
 * output, unlock time 0, destinations exactly equal to the payouts, and a bounded fee.
 * A real native signer must additionally refuse unless its own decode of `unsignedTxHex`
 * yields exactly `payoutAddresses`/`payoutAtomicAmounts`, and must sign that exact hex
 * (never a re-fetched or rebuilt one).
 */
interface MoneroNativeBridge {
    fun loadState(): NativeLoadState

    fun prepareMultisig(tradeCode: String): NativeCallResult

    fun makeMultisig(
        tradeCode: String,
        peerMultisigInfos: List<String>,
        threshold: Int,
    ): NativeCallResult

    /** Decodes (never signs) the multisig tx set; see the field table above. */
    fun describeMultisigTxSet(
        tradeCode: String,
        unsignedTxHex: String,
    ): NativeCallResult

    /** Signs exactly [CheckedTxSet.unsignedTxHex], which already passed [CheckedTxSet.check]. */
    fun signMultisigTxHex(
        tradeCode: String,
        escrowAddress: String,
        txSet: CheckedTxSet,
    ): NativeCallResult
}

/** Network fee bound X2F applies to every escrow tx (`MAX_NETWORK_FEE`, 0.01 XMR). */
const val MAX_NETWORK_FEE_ATOMIC = 10_000_000_000L

/** Decoded native description of a multisig tx set (see [MoneroNativeBridge.describeMultisigTxSet]). */
data class TxSetDescription(
    val txCount: Int,
    val fee: Long,
    val unlockTime: Long,
    val changeAmount: Long,
    val inputSum: Long,
    val destinations: List<PayoutOutput>,
) {
    companion object {
        /** Parses the describe fields; null when they break the field contract. */
        fun fromFields(fields: List<String>): TxSetDescription? {
            if (fields.size < 5 || (fields.size - 5) % 2 != 0) return null
            val txCount = fields[0].toIntOrNull() ?: return null
            val fee = fields[1].toNonNegativeLong() ?: return null
            val unlockTime = fields[2].toNonNegativeLong() ?: return null
            val change = fields[3].toNonNegativeLong() ?: return null
            val inputSum = fields[4].toNonNegativeLong() ?: return null
            val destinations = fields.drop(5).chunked(2).map { (address, amount) ->
                PayoutOutput(address, amount.toNonNegativeLong() ?: return null)
            }
            return TxSetDescription(txCount, fee, unlockTime, change, inputSum, destinations)
        }

        private fun String.toNonNegativeLong(): Long? =
            if (isNotEmpty() && all { it in '0'..'9' }) toLongOrNull() else null
    }
}

/** Outcome of [CheckedTxSet.check]. */
sealed interface TxSetCheckResult {
    data class Passed(val txSet: CheckedTxSet) : TxSetCheckResult

    data class Rejected(val reason: String) : TxSetCheckResult
}

/**
 * An unsigned multisig tx set whose native description passed X2F's co-signer check
 * (`checkTxSet`, X2F web `packages/escrow/src/verify.ts`). The constructor is private:
 * the only way to obtain one, and so the only way to reach
 * [MoneroNativeBridge.signMultisigTxHex], is [check].
 */
class CheckedTxSet private constructor(
    val unsignedTxHex: String,
    val destinations: List<PayoutOutput>,
    val fee: Long,
) {
    companion object {
        fun check(
            unsignedTxHex: String,
            description: TxSetDescription,
            expectedPayouts: List<PayoutOutput>,
            maxFeeAtomic: Long = MAX_NETWORK_FEE_ATOMIC,
        ): TxSetCheckResult {
            if (unsignedTxHex.isBlank()) return TxSetCheckResult.Rejected("missing-unsigned-tx")
            if (description.txCount != 1) return TxSetCheckResult.Rejected("txset-not-single-tx")
            if (description.changeAmount != 0L) return TxSetCheckResult.Rejected("txset-change-output")
            if (description.unlockTime != 0L) return TxSetCheckResult.Rejected("txset-unlock-time")
            if (description.fee <= 0L || description.fee > maxFeeAtomic) {
                return TxSetCheckResult.Rejected("txset-fee-out-of-bounds")
            }
            if (expectedPayouts.isEmpty() || !samePayouts(description.destinations, expectedPayouts)) {
                return TxSetCheckResult.Rejected("txset-payout-mismatch")
            }
            val spent = try {
                description.destinations.fold(description.fee) { acc, it -> Math.addExact(acc, it.atomicAmount) }
            } catch (_: ArithmeticException) {
                return TxSetCheckResult.Rejected("txset-amount-overflow")
            }
            if (description.inputSum != spent) return TxSetCheckResult.Rejected("txset-input-sum-mismatch")
            return TxSetCheckResult.Passed(CheckedTxSet(unsignedTxHex, description.destinations, description.fee))
        }

        private fun samePayouts(a: List<PayoutOutput>, b: List<PayoutOutput>): Boolean {
            if (a.size != b.size) return false
            val order = compareBy<PayoutOutput>({ it.address }, { it.atomicAmount })
            return a.sortedWith(order) == b.sortedWith(order)
        }
    }
}

/** JNI wire status for a successful call: `["OK", field0, field1, ...]`. */
const val NATIVE_STATUS_OK = "OK"

/** JNI wire status for a failed call: `["ERR", code, message]`. */
const val NATIVE_STATUS_ERR = "ERR"

/** Error code the C++ stub returns from every call until wallet2 is linked in. */
const val NATIVE_ERR_NOT_BUILT = "NOT_BUILT"

/** Error code for a native result that does not follow the wire format. */
const val NATIVE_ERR_MALFORMED = "MALFORMED_RESULT"

/** Error code for a JNI symbol missing from a loaded library. */
const val NATIVE_ERR_LINK = "LINK_ERROR"

/** Error code for any other exception thrown across the JNI boundary. */
const val NATIVE_ERR_EXCEPTION = "NATIVE_EXCEPTION"

/**
 * Decodes the JNI wire format. Anything that is not a well-formed `OK` or `ERR` array is
 * an [NativeCallResult.Err] with [NATIVE_ERR_MALFORMED]; it is never treated as success.
 */
fun decodeNativeResult(raw: Array<String?>?): NativeCallResult {
    if (raw == null || raw.isEmpty()) {
        return NativeCallResult.Err(NATIVE_ERR_MALFORMED, "empty native result")
    }
    return when (raw[0]) {
        NATIVE_STATUS_OK -> {
            val fields = raw.drop(1)
            if (fields.any { it == null }) {
                NativeCallResult.Err(NATIVE_ERR_MALFORMED, "null field in native result")
            } else {
                NativeCallResult.Ok(fields.map { it!! })
            }
        }
        NATIVE_STATUS_ERR -> {
            val code = raw.getOrNull(1)
            if (code.isNullOrBlank()) {
                NativeCallResult.Err(NATIVE_ERR_MALFORMED, "native error without a code")
            } else {
                NativeCallResult.Err(code, raw.getOrNull(2).orEmpty())
            }
        }
        else -> NativeCallResult.Err(NATIVE_ERR_MALFORMED, "unknown native status")
    }
}

/**
 * JNI-backed [MoneroNativeBridge] over `libx2f_monero.so` (`app/src/main/cpp/`).
 *
 * The library is only packaged when the app is built with `-Px2f.nativeMonero=true`.
 * In a default build (and in JVM unit tests) [System.loadLibrary] fails, [loadState] is
 * [NativeLoadState.Unavailable], and every call returns an error without touching JNI.
 */
object JniMoneroNativeBridge : MoneroNativeBridge {
    const val LIBRARY_NAME = "x2f_monero"

    /** Must equal `X2F_MONERO_CONTRACT_VERSION` in `x2f_monero_jni.cpp`. */
    const val CONTRACT_VERSION = 1

    private val state: NativeLoadState by lazy(LazyThreadSafetyMode.SYNCHRONIZED) { load() }

    override fun loadState(): NativeLoadState = state

    override fun prepareMultisig(tradeCode: String): NativeCallResult =
        call { nativePrepareMultisig(tradeCode) }

    override fun makeMultisig(
        tradeCode: String,
        peerMultisigInfos: List<String>,
        threshold: Int,
    ): NativeCallResult = call {
        nativeMakeMultisig(tradeCode, peerMultisigInfos.toTypedArray(), threshold)
    }

    override fun describeMultisigTxSet(
        tradeCode: String,
        unsignedTxHex: String,
    ): NativeCallResult = call { nativeDescribeMultisigTxSet(tradeCode, unsignedTxHex) }

    override fun signMultisigTxHex(
        tradeCode: String,
        escrowAddress: String,
        txSet: CheckedTxSet,
    ): NativeCallResult = call {
        nativeSignMultisigTxHex(
            tradeCode,
            escrowAddress,
            txSet.unsignedTxHex,
            txSet.destinations.map { it.address }.toTypedArray(),
            txSet.destinations.map { it.atomicAmount }.toLongArray(),
        )
    }

    private fun load(): NativeLoadState = try {
        System.loadLibrary(LIBRARY_NAME)
        val version = nativeContractVersion()
        if (version == CONTRACT_VERSION) {
            NativeLoadState.Loaded
        } else {
            NativeLoadState.Unavailable("contract-version-mismatch: native=$version kotlin=$CONTRACT_VERSION")
        }
    } catch (e: UnsatisfiedLinkError) {
        NativeLoadState.Unavailable("library-not-loaded: lib$LIBRARY_NAME.so (${e.message})")
    } catch (e: CancellationException) {
        throw e
    } catch (e: Throwable) {
        NativeLoadState.Unavailable("library-load-failed: ${e.javaClass.simpleName}: ${e.message}")
    }

    private inline fun call(block: () -> Array<String?>?): NativeCallResult {
        val current = state
        if (current is NativeLoadState.Unavailable) {
            return NativeCallResult.Err(NATIVE_ERR_NOT_BUILT, current.reason)
        }
        return try {
            decodeNativeResult(block())
        } catch (e: UnsatisfiedLinkError) {
            NativeCallResult.Err(NATIVE_ERR_LINK, e.message.orEmpty())
        } catch (e: CancellationException) {
            throw e
        } catch (e: Throwable) {
            NativeCallResult.Err(NATIVE_ERR_EXCEPTION, "${e.javaClass.simpleName}: ${e.message}")
        }
    }

    @JvmStatic
    private external fun nativeContractVersion(): Int

    @JvmStatic
    private external fun nativePrepareMultisig(tradeCode: String): Array<String?>?

    @JvmStatic
    private external fun nativeMakeMultisig(
        tradeCode: String,
        peerMultisigInfos: Array<String>,
        threshold: Int,
    ): Array<String?>?

    @JvmStatic
    private external fun nativeDescribeMultisigTxSet(
        tradeCode: String,
        unsignedTxHex: String,
    ): Array<String?>?

    @JvmStatic
    private external fun nativeSignMultisigTxHex(
        tradeCode: String,
        escrowAddress: String,
        unsignedTxHex: String,
        payoutAddresses: Array<String>,
        payoutAtomicAmounts: LongArray,
    ): Array<String?>?
}
