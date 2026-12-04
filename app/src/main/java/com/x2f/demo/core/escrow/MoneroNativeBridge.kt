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
 * | [prepareMultisig] | `localMultisigInfo` (wallet2 `get_multisig_first_kex_msg`, `MultisigxV2R1…`), `localPublicKeyHex` (its signer key) |
 * | [makeMultisig] | `nextKexMessage` (contract v2: wallet2 `make_multisig` returns the next round's kex message, `MultisigxV2Rn…`, never an address for a 2-of-3) |
 * | [describeMultisigTxSet] | `txCount`, `fee`, `unlockTime`, `changeAmount`, `inputSum`, then `address`, `amount` per destination (amounts: decimal piconero) |
 * | [signMultisigTxHex] | `signedTxHex`, `txHash` |
 * | [walletCreate], [walletOpen], [walletClose] | none |
 * | [walletSave] | `keysHex` (wallet2 `keys_file_data`, encrypted with the wallet password), `cacheHex` (`cache_file_data`, encrypted with the wallet's cache key) |
 * | [exchangeMultisigKeys] | `nextKexMessage` (may be the post-kex verification message once ready) |
 * | [multisigInfo] | `isMultisig`, `ready` (`0`/`1`), `threshold`, `total` (wallet2 `multisig(&ready, &threshold, &total)`) |
 * | [multisigAddress] | `address` (primary address; refused with `NOT_READY` unless multisig and ready) |
 * | [walletConnect], [walletRefresh] | none (v3) |
 * | [walletBalance] | `balance`, `unlocked`, `outputCount`, `chainHeight` (v3, local) |
 * | [incomingTransfers] | `count`, then `txHash`, `amount`, `confirmations`, `unlocked` (`0`/`1`), `height` (`""` in the pool) per tx (v3) |
 * | [exportMultisigInfo] | `hex` (v3, wallet2 `export_multisig`) |
 * | [importMultisigInfos] | `outputsUpdated` (v3, wallet2 `import_multisig`) |
 * | [buildMultisigTx] | `txSetHex`, `txKeyHex` (`""` when none), `fee` (v3, `create_transactions_2` + `save_multisig_tx`) |
 * | [submitMultisigTxHex] | `txHash` (v3, `commit_tx` of a set signed by the threshold) |
 * | [feeEstimate] | `fee`, `normalFee` (`""` when absent), `quantizationMask` (v3, monerod `get_fee_estimate`) |
 * | [txStatus] | `none` / `pool` / `block`, `height` (`""` unless block) (v3, monerod `/gettransactions`) |
 * | [spentBy] | `0` / `1` (v3, a confirmed outgoing tx of this wallet) |
 * | [outgoingTransfers] | `count`, then `txHash`, `height` (`""` in the pool), `spentAtomic`, `feeAtomic` (`""` when unknown) per tx (v4) |
 * | [txKey] | `txKeyHex` (v4, wallet2 `get_tx_key`: main key + additional keys, `""` when this wallet stores none) |
 * | [checkTxKey] | `inPool` (`0`/`1`), `feeAtomic`, then `received` per address in order (v4, wallet2 `check_tx_key_helper` over the daemon's copy of the tx) |
 * | [daemonInfo] | `nettype` (`mainnet` / `stagenet` / `testnet` / `fakechain`), `mainnet`, `testnet`, `stagenet` (`0`/`1`) (v5, monerod `/get_info`) |
 * | [walletDisconnect] | none (v6, wallet2 `set_offline(true)`) |
 *
 * Contract v2: the first argument of the multisig calls (`tradeCode` in the v1 names) is the id of a wallet
 * opened with [walletCreate] or [walletOpen]; the native side holds that wallet and its password in memory until
 * [walletClose]. Nothing is ever written to disk natively: [walletSave] returns wallet2's encrypted buffers and
 * Kotlin keeps them only inside the party state (KeystoreVault). Error codes of the session calls are
 * [NATIVE_ERR_BAD_MULTISIG], [NATIVE_ERR_NOT_READY], [NATIVE_ERR_BAD_SAVED_SESSION], [NATIVE_ERR_WALLET_NOT_OPEN],
 * [NATIVE_ERR_BAD_ARGUMENT], [NATIVE_ERR_WALLET], or [NATIVE_ERR_NOT_BUILT] (see [NativeMultisigSession] for how
 * each maps to an [EscrowEngineException] code).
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

    /**
     * Signs exactly [CheckedTxSet.unsignedTxHex], which already passed [CheckedTxSet.check]. The native side decodes it
     * again and refuses (`BAD_TX_SET`) unless its destinations, fee and input sum are the checked ones, it has no
     * change or unlock time, and no paid output goes to the change address.
     */
    fun signMultisigTxHex(
        tradeCode: String,
        escrowAddress: String,
        txSet: CheckedTxSet,
    ): NativeCallResult

    // ── contract v2: multisig session ([NativeMultisigSession]) ──────────────────────────────────
    // The defaults refuse, so a bridge written against v1 (test fakes) can never fake a session.

    /**
     * A fresh random wallet (wallet2 `generate("", password)`: in memory, no file) held natively as [walletId].
     * The caller wipes [password] after the call; the native side copies it into a wipeable buffer.
     */
    fun walletCreate(walletId: String, networkType: Int, password: ByteArray): NativeCallResult = v2Missing()

    /**
     * wallet2 `load("", password, keys, cache)` from [walletSave]'s buffers; `BAD_SAVED_SESSION` when they do not open.
     * An empty [cacheData] (v7) opens the wallet from its keys only (a restored backup; wallet2 then starts from an
     * empty chain and rescans); empty keys are refused.
     */
    fun walletOpen(
        walletId: String,
        networkType: Int,
        password: ByteArray,
        keysData: ByteArray,
        cacheData: ByteArray,
    ): NativeCallResult = v2Missing()

    /** wallet2 `get_keys_file_data(password, false)` and `get_cache_file_data()`, serialized, as lowercase hex. */
    fun walletSave(walletId: String): NativeCallResult = v2Missing()

    /** Drops the wallet and wipes its password. */
    fun walletClose(walletId: String): NativeCallResult = v2Missing()

    /** wallet2 `exchange_multisig_keys(password, peerKexMessages)`. */
    fun exchangeMultisigKeys(walletId: String, peerKexMessages: List<String>): NativeCallResult = v2Missing()

    /** wallet2 `multisig(&ready, &threshold, &total)`. */
    fun multisigInfo(walletId: String): NativeCallResult = v2Missing()

    /** The wallet's primary address, only for a finished multisig wallet. */
    fun multisigAddress(walletId: String): NativeCallResult = v2Missing()

    // ── contract v3: settlement ([NativeMultisigSession] sync / export / import / build / check / sign / submit) ──
    // The defaults refuse, so a bridge written against v2 can never fake a settlement call.

    /**
     * wallet2 `init(daemonAddress, untrusted)` and `set_offline(false)`. A wallet is offline until this. TLS is never
     * autodetected: `https://` requires a certificate that verifies against the CAs with a host name check, `http://`
     * is refused (`BAD_ARGUMENT`) unless the host is loopback, and `.onion` is refused (no Tor proxy is wired). [caFile]: an absolute path to a PEM CA
     * bundle (OpenSSL `SSL_CERT_FILE`); Android gives native OpenSSL no CA store, so https needs one there.
     */
    fun walletConnect(walletId: String, daemonAddress: String, caFile: String? = null): NativeCallResult = v3Missing()

    /** wallet2 `refresh` (pool included); `DAEMON_UNAVAILABLE` on any failure. */
    fun walletRefresh(walletId: String): NativeCallResult = v3Missing()

    /** Local: `balance(0)`, `unlocked_balance(0)`, the outputs this wallet holds (spent included), its chain height. */
    fun walletBalance(walletId: String): NativeCallResult = v3Missing()

    /** Local: every tx paying account 0, confirmed and in the pool, summed per tx. */
    fun incomingTransfers(walletId: String): NativeCallResult = v3Missing()

    /** wallet2 `export_multisig` as hex. */
    fun exportMultisigInfo(walletId: String): NativeCallResult = v3Missing()

    /** wallet2 `import_multisig` of the peers' hex infos (then refreshes); `BAD_MULTISIG_INFO` when refused. */
    fun importMultisigInfos(walletId: String, infosHex: List<String>): NativeCallResult = v3Missing()

    /**
     * wallet2 `create_transactions_2` to exactly these destinations in this order, the fee taken from the positions
     * in [subtractFeeFrom], then `save_multisig_tx`. Never signs anything of the co-signer's.
     */
    fun buildMultisigTx(
        walletId: String,
        addresses: List<String>,
        amounts: LongArray,
        subtractFeeFrom: IntArray,
    ): NativeCallResult = v3Missing()

    /** Broadcasts a set signed by the threshold (wallet2 `commit_tx`): its tx hash. */
    fun submitMultisigTxHex(walletId: String, signedTxHex: String): NativeCallResult = v3Missing()

    /** monerod `get_fee_estimate` (10 grace blocks) through the wallet's daemon connection. */
    fun feeEstimate(walletId: String): NativeCallResult = v3Missing()

    /** monerod `/gettransactions` for one hash. */
    fun txStatus(walletId: String, txHash: String): NativeCallResult = v3Missing()

    /** Local: whether this wallet records [txHash] as a confirmed tx that spent its outputs. */
    fun spentBy(walletId: String, txHash: String): NativeCallResult = v3Missing()

    // ── contract v4: tx-key proofs ([MultisigChainProofs] on [NativeMultisigSession]) ─────────────────────
    // The defaults refuse, so a bridge written against v3 can never fake a proof.

    /** Local: every tx of account 0 this wallet records as outgoing (`get_payments_out` + pending pool ones). */
    fun outgoingTransfers(walletId: String): NativeCallResult = v4Missing()

    /**
     * Local: wallet2 `get_tx_key` of [txHash] (a SECRET: the caller keeps it only in the party state, never logs it).
     * `""` when the wallet stores no key for it.
     */
    fun txKey(walletId: String, txHash: String): NativeCallResult = v4Missing()

    /**
     * What [txHash] pays each of [addresses] with the tx secret key [txKeyHex] (main key, then one additional key per
     * output when the tx has them): monerod `/gettransactions` of that hash (parsed, its hash checked), then wallet2
     * `check_tx_key_helper` per address. `TX_NOT_FOUND` when the daemon names the tx missed, `DAEMON_UNAVAILABLE`
     * when it cannot be read, `BAD_ARGUMENT` for a key, address or additional-key count that does not fit.
     */
    fun checkTxKey(walletId: String, txHash: String, txKeyHex: String, addresses: List<String>): NativeCallResult = v4Missing()

    // ── contract v5: the daemon's network ([NativeMultisigSession] connect) ───────────────────────────────
    // The default refuses, so a session on a bridge written against v4 never connects (fail closed).

    /**
     * monerod `/get_info` through the connected wallet (the node proxy allows it): the daemon's network, read at
     * connect and checked against the wallet's. `DAEMON_UNAVAILABLE` when no daemon is connected or it gives no OK answer.
     */
    fun daemonInfo(walletId: String): NativeCallResult = v5Missing()

    // ── contract v6: leaving a refused daemon ([NativeMultisigSession] connect) ─────────────────────────────

    /** wallet2 `set_offline(true)`: the wallet no longer points at its daemon (called when [daemonInfo] refuses it). */
    fun walletDisconnect(walletId: String): NativeCallResult = v6Missing()
}

private fun v2Missing(): NativeCallResult =
    NativeCallResult.Err(NATIVE_ERR_NOT_BUILT, "bridge implements JNI contract v1 only (no multisig session calls)")

private fun v3Missing(): NativeCallResult =
    NativeCallResult.Err(NATIVE_ERR_NOT_BUILT, "bridge implements JNI contract v2 or older (no settlement calls)")

private fun v4Missing(): NativeCallResult =
    NativeCallResult.Err(NATIVE_ERR_NOT_BUILT, "bridge implements JNI contract v3 or older (no tx-key proofs)")

private fun v5Missing(): NativeCallResult =
    NativeCallResult.Err(NATIVE_ERR_NOT_BUILT, "bridge implements JNI contract v4 or older (no daemon network read)")

private fun v6Missing(): NativeCallResult =
    NativeCallResult.Err(NATIVE_ERR_NOT_BUILT, "bridge implements JNI contract v5 or older (no disconnect)")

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

/** v2: a kex message that wallet2 refused, a signer taken twice, a wallet that is already (or not yet) multisig. */
const val NATIVE_ERR_BAD_MULTISIG = "BAD_MULTISIG"

/** v2: the address of a wallet that is not a finished multisig. */
const val NATIVE_ERR_NOT_READY = "NOT_READY"

/** v2: saved wallet buffers that wallet2 cannot open (corrupt, or the wrong password), or cannot save. */
const val NATIVE_ERR_BAD_SAVED_SESSION = "BAD_SAVED_SESSION"

/** v2: no wallet is open under that id. */
const val NATIVE_ERR_WALLET_NOT_OPEN = "WALLET_NOT_OPEN"

/** v2: an argument the native side refuses before touching wallet2 (empty id, unknown network, empty password). */
const val NATIVE_ERR_BAD_ARGUMENT = "BAD_ARGUMENT"

/** v2: any other wallet2 failure. */
const val NATIVE_ERR_WALLET = "WALLET_ERROR"

/** v3: no daemon connected, or the daemon did not answer (retried later). */
const val NATIVE_ERR_DAEMON_UNAVAILABLE = "DAEMON_UNAVAILABLE"

/** v3: a peer's multisig info that wallet2 refused to import (or that is not bounded hex). */
const val NATIVE_ERR_BAD_MULTISIG_INFO = "BAD_MULTISIG_INFO"

/** v3: a tx set that does not decode, is not exactly one tx, does not add up, or is not the one checked. */
const val NATIVE_ERR_BAD_TX_SET = "BAD_TX_SET"

/** v3: wallet2 refused to build the release (the message says why, e.g. `destination amount is zero`). */
const val NATIVE_ERR_BUILD_REFUSED = "BUILD_REFUSED"

/** v3: the build gave no single tx set. */
const val NATIVE_ERR_BUILD_FAILED = "BUILD_FAILED"

/** v3: wallet2 refused to sign (stale nonces, already signed, ...): nothing was signed. */
const val NATIVE_ERR_SIGN_REFUSED = "SIGN_REFUSED"

/** v3: the daemon rejected the broadcast tx. */
const val NATIVE_ERR_TX_REJECTED = "TX_REJECTED"

/** v4: the daemon names the tx a tx-key check asked for as missed (it does not have it). */
const val NATIVE_ERR_TX_NOT_FOUND = "TX_NOT_FOUND"

/**
 * The load state for a library that reports [nativeVersion]: only [JniMoneroNativeBridge.CONTRACT_VERSION] loads.
 * A library of another contract version is refused whole (never called), however compatible some symbols look.
 */
fun contractLoadState(nativeVersion: Int): NativeLoadState =
    if (nativeVersion == JniMoneroNativeBridge.CONTRACT_VERSION) {
        NativeLoadState.Loaded
    } else {
        NativeLoadState.Unavailable("contract-version-mismatch: native=$nativeVersion kotlin=${JniMoneroNativeBridge.CONTRACT_VERSION}")
    }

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

    /**
     * Must equal `X2F_MONERO_CONTRACT_VERSION` in `x2f_monero_jni.cpp`. v2 added the multisig session calls, v3 the
     * settlement calls (and real describe / sign), v4 the tx-key proof reads (outgoing, get_tx_key, check_tx_key), v5
     * the daemon network read (get_info) every connect checks, v6 the disconnect from a daemon that check refuses, v7
     * the keys-only [walletOpen] (an empty cache: a trade restored from a backup).
     */
    const val CONTRACT_VERSION = 7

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
            txSet.fee,
        )
    }

    override fun walletCreate(walletId: String, networkType: Int, password: ByteArray): NativeCallResult =
        call { nativeWalletCreate(walletId, networkType, password) }

    override fun walletOpen(
        walletId: String,
        networkType: Int,
        password: ByteArray,
        keysData: ByteArray,
        cacheData: ByteArray,
    ): NativeCallResult = call { nativeWalletOpen(walletId, networkType, password, keysData, cacheData) }

    override fun walletSave(walletId: String): NativeCallResult = call { nativeWalletSave(walletId) }

    override fun walletClose(walletId: String): NativeCallResult = call { nativeWalletClose(walletId) }

    override fun exchangeMultisigKeys(walletId: String, peerKexMessages: List<String>): NativeCallResult =
        call { nativeExchangeMultisigKeys(walletId, peerKexMessages.toTypedArray()) }

    override fun multisigInfo(walletId: String): NativeCallResult = call { nativeMultisigInfo(walletId) }

    override fun multisigAddress(walletId: String): NativeCallResult = call { nativeMultisigAddress(walletId) }

    override fun walletConnect(walletId: String, daemonAddress: String, caFile: String?): NativeCallResult =
        call { nativeWalletConnect(walletId, daemonAddress, caFile ?: "") }

    override fun walletRefresh(walletId: String): NativeCallResult = call { nativeWalletRefresh(walletId) }

    override fun walletBalance(walletId: String): NativeCallResult = call { nativeWalletBalance(walletId) }

    override fun incomingTransfers(walletId: String): NativeCallResult = call { nativeIncomingTransfers(walletId) }

    override fun exportMultisigInfo(walletId: String): NativeCallResult = call { nativeExportMultisigInfo(walletId) }

    override fun importMultisigInfos(walletId: String, infosHex: List<String>): NativeCallResult =
        call { nativeImportMultisigInfos(walletId, infosHex.toTypedArray()) }

    override fun buildMultisigTx(
        walletId: String,
        addresses: List<String>,
        amounts: LongArray,
        subtractFeeFrom: IntArray,
    ): NativeCallResult = call { nativeBuildMultisigTx(walletId, addresses.toTypedArray(), amounts, subtractFeeFrom) }

    override fun submitMultisigTxHex(walletId: String, signedTxHex: String): NativeCallResult =
        call { nativeSubmitMultisigTxHex(walletId, signedTxHex) }

    override fun feeEstimate(walletId: String): NativeCallResult = call { nativeFeeEstimate(walletId) }

    override fun txStatus(walletId: String, txHash: String): NativeCallResult = call { nativeTxStatus(walletId, txHash) }

    override fun spentBy(walletId: String, txHash: String): NativeCallResult = call { nativeSpentBy(walletId, txHash) }

    override fun outgoingTransfers(walletId: String): NativeCallResult = call { nativeOutgoingTransfers(walletId) }

    override fun txKey(walletId: String, txHash: String): NativeCallResult = call { nativeTxKey(walletId, txHash) }

    override fun checkTxKey(walletId: String, txHash: String, txKeyHex: String, addresses: List<String>): NativeCallResult =
        call { nativeCheckTxKey(walletId, txHash, txKeyHex, addresses.toTypedArray()) }

    override fun daemonInfo(walletId: String): NativeCallResult = call { nativeDaemonInfo(walletId) }

    override fun walletDisconnect(walletId: String): NativeCallResult = call { nativeWalletDisconnect(walletId) }

    private fun load(): NativeLoadState = try {
        System.loadLibrary(LIBRARY_NAME)
        contractLoadState(nativeContractVersion())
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
    private external fun nativeWalletCreate(walletId: String, networkType: Int, password: ByteArray): Array<String?>?

    @JvmStatic
    private external fun nativeWalletOpen(
        walletId: String,
        networkType: Int,
        password: ByteArray,
        keysData: ByteArray,
        cacheData: ByteArray,
    ): Array<String?>?

    @JvmStatic
    private external fun nativeWalletSave(walletId: String): Array<String?>?

    @JvmStatic
    private external fun nativeWalletClose(walletId: String): Array<String?>?

    @JvmStatic
    private external fun nativeExchangeMultisigKeys(walletId: String, peerKexMessages: Array<String>): Array<String?>?

    @JvmStatic
    private external fun nativeMultisigInfo(walletId: String): Array<String?>?

    @JvmStatic
    private external fun nativeMultisigAddress(walletId: String): Array<String?>?

    @JvmStatic
    private external fun nativeWalletConnect(walletId: String, daemonAddress: String, caFile: String): Array<String?>?

    @JvmStatic
    private external fun nativeWalletRefresh(walletId: String): Array<String?>?

    @JvmStatic
    private external fun nativeWalletBalance(walletId: String): Array<String?>?

    @JvmStatic
    private external fun nativeIncomingTransfers(walletId: String): Array<String?>?

    @JvmStatic
    private external fun nativeExportMultisigInfo(walletId: String): Array<String?>?

    @JvmStatic
    private external fun nativeImportMultisigInfos(walletId: String, infosHex: Array<String>): Array<String?>?

    @JvmStatic
    private external fun nativeBuildMultisigTx(
        walletId: String,
        addresses: Array<String>,
        amounts: LongArray,
        subtractFeeFrom: IntArray,
    ): Array<String?>?

    @JvmStatic
    private external fun nativeSubmitMultisigTxHex(walletId: String, signedTxHex: String): Array<String?>?

    @JvmStatic
    private external fun nativeFeeEstimate(walletId: String): Array<String?>?

    @JvmStatic
    private external fun nativeTxStatus(walletId: String, txHash: String): Array<String?>?

    @JvmStatic
    private external fun nativeSpentBy(walletId: String, txHash: String): Array<String?>?

    @JvmStatic
    private external fun nativeOutgoingTransfers(walletId: String): Array<String?>?

    @JvmStatic
    private external fun nativeTxKey(walletId: String, txHash: String): Array<String?>?

    @JvmStatic
    private external fun nativeCheckTxKey(walletId: String, txHash: String, txKeyHex: String, addresses: Array<String>): Array<String?>?

    @JvmStatic
    private external fun nativeDaemonInfo(walletId: String): Array<String?>?

    @JvmStatic
    private external fun nativeWalletDisconnect(walletId: String): Array<String?>?

    @JvmStatic
    private external fun nativeSignMultisigTxHex(
        tradeCode: String,
        escrowAddress: String,
        unsignedTxHex: String,
        payoutAddresses: Array<String>,
        payoutAtomicAmounts: LongArray,
        feeAtomic: Long,
    ): Array<String?>?
}
