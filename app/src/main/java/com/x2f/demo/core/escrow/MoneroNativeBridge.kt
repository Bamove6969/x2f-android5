package com.x2f.demo.core.escrow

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
 * Every call is synchronous and blocking (JNI). The engine serialises calls onto one
 * wallet lane, never retries a call that is still running, and runs the
 * [com.x2f.demo.core.security.evaluateCosign] policy gate in Kotlin before any signing call.
 *
 * Result field order (an [NativeCallResult.Ok] carries exactly these):
 * - [prepareMultisig]: `[localMultisigInfo, localPublicKeyHex]`
 * - [makeMultisig]: `[escrowAddress, threshold, totalSigners]`
 * - [signMultisigTxHex]: `[signedTxHex, txHash]`
 */
interface MoneroNativeBridge {
    fun loadState(): NativeLoadState

    fun prepareMultisig(tradeCode: String): NativeCallResult

    fun makeMultisig(
        tradeCode: String,
        peerMultisigInfos: List<String>,
        threshold: Int,
    ): NativeCallResult

    fun signMultisigTxHex(
        tradeCode: String,
        escrowAddress: String,
        unsignedTxHex: String,
        payoutAddresses: List<String>,
        payoutAtomicAmounts: List<Long>,
    ): NativeCallResult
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

    override fun signMultisigTxHex(
        tradeCode: String,
        escrowAddress: String,
        unsignedTxHex: String,
        payoutAddresses: List<String>,
        payoutAtomicAmounts: List<Long>,
    ): NativeCallResult = call {
        nativeSignMultisigTxHex(
            tradeCode,
            escrowAddress,
            unsignedTxHex,
            payoutAddresses.toTypedArray(),
            payoutAtomicAmounts.toLongArray(),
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
    } catch (e: SecurityException) {
        NativeLoadState.Unavailable("library-load-denied: ${e.message}")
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
    private external fun nativeSignMultisigTxHex(
        tradeCode: String,
        escrowAddress: String,
        unsignedTxHex: String,
        payoutAddresses: Array<String>,
        payoutAtomicAmounts: LongArray,
    ): Array<String?>?
}
