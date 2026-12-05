package com.x2f.demo.core.escrow

import com.x2f.demo.core.crypto.Ed25519RulingVerifier
import com.x2f.demo.core.crypto.JcaEd25519RulingVerifier
import com.x2f.demo.core.crypto.canonicalRulingBytes
import com.x2f.demo.core.security.CosignDecision
import com.x2f.demo.core.security.EscrowOutcome
import com.x2f.demo.core.security.PayoutOutput
import com.x2f.demo.core.security.VerifiedRuling
import com.x2f.demo.core.security.evaluateCosign
import java.security.PublicKey
import java.security.SecureRandom
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicReference
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlin.coroutines.cancellation.CancellationException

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

/** Why [NativeMoneroWalletEngine.createMultisigSession] refuses: `libx2f_monero.so` is not loaded (or of another contract). */
const val NATIVE_SESSION_UNAVAILABLE = "native-wallet-unavailable"

/** Why [NativeMoneroWalletEngine.createMultisigSession] refuses: the engine was given no wallet password store. */
const val NATIVE_SESSION_NO_PASSWORDS = "no native wallet password store (KeystoreVault) was wired"

/**
 * Why the one-shot [NativeMoneroWalletEngine.makeMultisig] refuses: wallet2's make_multisig for a 2-of-3 returns
 * the round-2 kex message, not an address; the address only exists after two exchange_multisig_keys rounds, which
 * only a [MultisigSession] runs.
 */
const val NATIVE_ONE_SHOT_MAKE =
    "wallet2 make_multisig gives a 2-of-3 no address (two exchange_multisig_keys rounds follow): use createMultisigSession"

/** [SignTxResult.Refused] reason when `libx2f_monero.so` is not loaded. */
const val REFUSED_NATIVE_UNAVAILABLE = "native-wallet-unavailable"

/** Code of [NativeMoneroException.PasswordStore]. */
const val REFUSED_NATIVE_PASSWORD_STORE = "native-password-store"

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

    /** The KeystoreVault password store failed (unreadable, malformed, or the Keystore unavailable). */
    class PasswordStore(val detail: String) :
        NativeMoneroException(REFUSED_NATIVE_PASSWORD_STORE, "Native wallet password store failed: $detail")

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
 * - Multisig setup runs only through [createMultisigSession] / [resumeMultisigSession] ([NativeMultisigSession],
 *   JNI contract v2); both refuse with `unsupported` when the library is not loaded or no
 *   [NativeWalletPasswords] was wired. The one-shot [makeMultisig] always refuses (`unsupported`): wallet2 gives
 *   a 2-of-3 no address at make_multisig.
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
    private val maxFeeAtomic: Long = MAX_NETWORK_FEE_ATOMIC,
    /** The wallets' password (KeystoreVault); null refuses every multisig session (`unsupported`). */
    private val walletPasswords: NativeWalletPasswords? = null,
    private val network: MoneroNetwork = MoneroNetwork.MAINNET,
    private val newWalletId: () -> String = { "w" + ByteArray(16).also { SecureRandom().nextBytes(it) }.toLowerHex() },
    /**
     * The monerod (http(s)://host[:port]) the sessions' settlement calls use (JNI contract v3). Null, the default
     * while the app has no configured Monero daemon, refuses every settlement call with `unsupported` before any
     * native call; setup never needs it.
     */
    private val daemonUri: String? = null,
    /**
     * The PEM CA bundle for an https [daemonUri] (native OpenSSL has no CA store on Android; see
     * [MoneroNativeBridge.walletConnect]), asked for on the wallet lane when a session first connects. Null: none.
     */
    private val daemonCaFile: (() -> String?)? = null,
    /**
     * How long a create/open, and the close after a failed one, wait for the native wallet thread (real time; each
     * bound applies once, so a cancelled create/open can take up to twice this). Tests shorten it.
     */
    private val nativeWaitMs: Long = NATIVE_CLOSE_WAIT_MS,
) : EscrowWalletEngine {

    init {
        require(nativeWaitMs > 0) { "nativeWaitMs must be positive" }
    }

    override val mode: WalletEngineMode = WalletEngineMode.NATIVE_MONERO_JNI

    /** Own round-1 message per trade, to refuse a peer that replays this device's signer key. */
    private val localInfos = ConcurrentHashMap<String, String>()

    /** True only when `libx2f_monero.so` loaded and its contract version matches. */
    val isNativeAvailable: Boolean
        get() = bridge.loadState() is NativeLoadState.Loaded

    /**
     * Legacy one-shot prepare. Under contract v2 the native argument is a wallet id, so this only answers for a
     * wallet opened under [tradeCode] (otherwise `native-error:WALLET_NOT_OPEN`); multisig setup runs through
     * [createMultisigSession].
     */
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
        // Contract v2: nativeMakeMultisig returns wallet2's round-2 kex message. A one-shot "make gives the
        // address" cannot exist for a 2-of-3, so this refuses before wallet2 is touched (no half-made wallet).
        throw EscrowEngineException(EscrowEngineException.UNSUPPORTED, NATIVE_ONE_SHOT_MAKE)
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
     * A fresh wallet2 wallet for one escrow party (engine.ts `EscrowEngine.create`): a random wallet made in native
     * memory (no file) under the KeystoreVault-held password, driven as a [NativeMultisigSession]. Refuses with
     * `unsupported` before any native call when the library is not loaded (or is of another contract version) or
     * no password store was wired, so a party on this engine then stops before it sends anything.
     */
    override suspend fun createMultisigSession(): MultisigSession {
        val passwords = sessionPreconditions()
        val walletId = newWalletId()
        val password = passwordOf(passwords)
        // openNative owns the password from here and wipes it once the native call is done with it.
        return openNative(walletId, listOf(password)) { bridge.walletCreate(walletId, network.code, password) }
    }

    /**
     * engine.ts `EscrowEngine.resume`: reopens what [NativeMultisigSession.save] wrote. An empty cache (a trade restored
     * from a backup, which carries the keys only: EscrowBackup.kt withoutWalletCache, R26) opens the wallet from its
     * keys, which scans the chain again from the wallet's own refresh height and holds no multisig nonce (monero.ts
     * `if (saved.cache !== '') config.setCacheData(...)`; wallet2 `load` with an empty cache buffer, JNI v7).
     * `bad-saved-session` for a save of another version, keys that are not strict non-empty base64, a cache that is
     * neither empty nor strict base64, or buffers wallet2 cannot open (corrupt, or sealed under another password).
     * An empty cache opens only with [keysOnlyAllowed] (the run record is restored, or restored for this run:
     * EscrowRunRecord.restoredKeysOnly); otherwise it is `bad-saved-session` (fail closed: a cache that went missing
     * could have held nonces this wallet already used). Refuses like [createMultisigSession] first.
     */
    override suspend fun resumeMultisigSession(saved: SavedMultisigSession, keysOnlyAllowed: Boolean): MultisigSession {
        val passwords = sessionPreconditions()
        fun badSaved(detail: String): Nothing =
            throw EscrowEngineException(EscrowEngineException.BAD_SAVED_SESSION, detail)
        if (saved.v != NativeMultisigSession.SAVED_SESSION_V) badSaved("version")
        if (saved.cache.isEmpty() && !keysOnlyAllowed) badSaved("an empty cache outside a restore")
        val keys = strictBase64(saved.keys) ?: badSaved("keys are not base64")
        val cache = if (saved.cache.isEmpty()) ByteArray(0) else strictBase64(saved.cache) ?: run { keys.fill(0); badSaved("cache is not base64") }
        val walletId = newWalletId()
        val password = try {
            passwordOf(passwords)
        } catch (e: Exception) {
            keys.fill(0)
            cache.fill(0)
            throw e
        }
        // openNative owns password, keys and cache from here and wipes them once the native call is done with them.
        return openNative(walletId, listOf(password, keys, cache)) { bridge.walletOpen(walletId, network.code, password, keys, cache) }
    }

    /**
     * Runs the native create/open of [walletId] and wraps it in a session. If anything fails after the call was
     * queued (an off-contract answer, the caller cancelled, the wallet thread busy past the bound), the native wallet
     * is closed before the error goes on, so no wallet (and no decrypted spend key) is left in the native heap without
     * a session that can close it. Only a clean native refusal ([OPEN_REFUSALS]) opened nothing; any other `Err` (a
     * result that did not decode, a native exception) may have opened the wallet, so it is closed too (an extra close
     * is harmless: `WALLET_NOT_OPEN`).
     *
     * The call is queued and never cancelled once queued, and this caller waits for it (ignoring cancellation, at
     * most [nativeWaitMs] of real time, then `WALLET_BUSY`): a caller cancelled while it runs must still learn whether a wallet was
     * opened, and must not get a session after it was cancelled (nobody would close it). [secrets] (the buffers [call]
     * passes to native) are owned by the call from here: it wipes them when it is done with them, even when it runs
     * after this caller gave up, so no caller wipes a buffer native is still reading. A failure returns only once the
     * close ran, or once its own bound expired (the close stays queued and still runs).
     */
    private suspend fun openNative(walletId: String, secrets: List<ByteArray>, call: () -> NativeCallResult): NativeMultisigSession {
        val outcome = AtomicReference<Result<NativeCallResult>?>(null)
        val finished = queueOnNativeWalletLane(nativeWaitMs) {
            outcome.set(runCatching { try { call() } finally { secrets.forEach { it.fill(0) } } })
        }
        val result = if (finished) outcome.get() else null
        try {
            if (result == null) throw NativeMoneroException.NativeError(NATIVE_ERR_WALLET_BUSY, "the native wallet thread is busy")
            expectEmptyOk(result.getOrThrow())
            // Cancelled while the open ran: never hand a session to a caller that is gone.
            currentCoroutineContext().ensureActive()
            return NativeMultisigSession(bridge, walletId, network, daemonUri, daemonCaFile, nativeWaitMs)
        } catch (e: Throwable) {
            // Queued behind the create/open, so it always runs after it; the wait for it is bounded in real time.
            val refused = (result?.getOrNull() as? NativeCallResult.Err)?.code in OPEN_REFUSALS
            if (!refused) queueOnNativeWalletLane(nativeWaitMs) { bridge.walletClose(walletId) }
            throw e
        }
    }

    private companion object {
        /** The create/open answers that mean native opened nothing (checked before any wallet is made). */
        val OPEN_REFUSALS = setOf(NATIVE_ERR_BAD_ARGUMENT, NATIVE_ERR_BAD_SAVED_SESSION, NATIVE_ERR_NOT_BUILT)
    }

    /** The wallet password; a store that fails is [NativeMoneroException.PasswordStore], never a bare error. */
    private fun passwordOf(passwords: NativeWalletPasswords): ByteArray = try {
        passwords.password()
    } catch (e: CancellationException) {
        throw e
    } catch (e: Exception) {
        throw NativeMoneroException.PasswordStore(e.javaClass.simpleName)
    }

    private fun sessionPreconditions(): NativeWalletPasswords {
        val state = bridge.loadState()
        if (state is NativeLoadState.Unavailable) {
            throw EscrowEngineException(EscrowEngineException.UNSUPPORTED, "$NATIVE_SESSION_UNAVAILABLE: ${state.reason}")
        }
        return walletPasswords ?: throw EscrowEngineException(EscrowEngineException.UNSUPPORTED, NATIVE_SESSION_NO_PASSWORDS)
    }

    private fun expectEmptyOk(result: NativeCallResult) {
        when (result) {
            is NativeCallResult.Err -> throw nativeSessionError(result.code, result.message)
            is NativeCallResult.Ok -> if (result.fields.isNotEmpty()) {
                throw NativeMoneroException.MalformedResult("expected 0 fields, got ${result.fields.size}")
            }
        }
    }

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

    /** The process-wide lane shared with every [NativeMultisigSession] (one wallet thread, I15). */
    private suspend fun <T> onWalletLane(block: () -> T): T = onNativeWalletLane(block)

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
