package com.x2f.demo.core.escrow

import com.x2f.demo.core.security.KeystoreVault
import java.security.SecureRandom
import java.util.Base64
import java.util.concurrent.CompletableFuture
import java.util.concurrent.ExecutorService
import java.util.concurrent.Executors
import java.util.concurrent.ScheduledExecutorService
import java.util.concurrent.TimeUnit
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.future.await
import kotlinx.coroutines.withContext
import com.x2f.demo.core.security.PayoutOutput
import java.math.BigInteger
import kotlin.coroutines.cancellation.CancellationException

/*
 * Stage-2 multisig session over native wallet2 (JNI contract v3, MoneroNativeBridge). Same contract as the web's
 * MoneroMultisigSession (Bamove6969/X2F packages/escrow/src/monero.ts) and as the debug StagingMultisigSession:
 * prepare → make → exchange (until ready) → address, saved after every step, with the same refusal codes.
 *
 * wallet2 (monero v0.18.5.1, the version monero-ts 0.11.16 binds) for a 2-of-3:
 *  - prepare = get_multisig_first_kex_msg(): "MultisigxV2R1" + base58(128 bytes), naming the same signer key every
 *              time but signed afresh on each call (the bytes differ). Refused once multisig.
 *  - make    = make_multisig(password, round-1 msgs, 2): the wallet becomes multisig (1 of 3 setup rounds passed)
 *              and returns the round-2 message ("MultisigxV2Rn" + base58). NOT an address.
 *  - exchange #1 = exchange_multisig_keys(round-2 msgs): returns the round-3 (post-kex verification) message.
 *  - exchange #2 = exchange_multisig_keys(round-3 msgs): ready (multisig_setup_rounds_required(3, 2) = 3); it still
 *              returns the post-kex message, which the party ignores once ready.
 *  - save    = get_keys_file_data(password) / get_cache_file_data(), never a file (wallet path "").
 *
 * Settlement (contract v3; monero-ts calls of the web's MoneroMultisigSession in brackets):
 *  - sync          = init(daemon) once, refresh(), balance(0) / unlocked_balance(0)              [sync, getBalance]
 *  - incoming      = get_payments + get_unconfirmed_payments of account 0, per tx                 [getTransfers]
 *  - exportState   = export_multisig() as hex                                                     [exportMultisigHex]
 *  - importState   = import_multisig(peer infos) (then refresh)                                   [importMultisigHex]
 *  - buildRelease  = create_transactions_2(dests in feeSplitLayout order, subtract fee from the bearers) +
 *                    save_multisig_tx, then described and checkTxSet'd before it is returned      [createTxs]
 *  - checkRelease  = load_multisig_tx + describe (construction data) + checkTxSet with feeCeiling
 *                    over get_fee_estimate                                                        [describeMultisigTxSet]
 *  - signRelease   = checkRelease, then sign_multisig_tx of that exact hex (C++ decodes it again and matches
 *                    it to the checked destinations first) + save_multisig_tx                     [signMultisigTxHex]
 *  - submit        = load_multisig_tx + commit_tx                                                 [submitMultisigTxHex]
 *  - txStatus      = monerod /gettransactions; spentBy = a confirmed outgoing tx of this wallet   [fetch, getTxs]
 *
 * Chain proofs (MultisigChainProofs, contract v4; monero-ts calls of the web's MoneroMultisigSession in brackets):
 *  - chainHeight   = get_blockchain_current_height() (local, via walletBalance)                  [getHeight]
 *  - outgoing      = get_payments_out + pending get_unconfirmed_payments_out of account 0         [getTxs isOutgoing]
 *  - txKey         = get_tx_key (main + additional keys; a secret, kept only in the party state)  [getTxKey]
 *  - txKeyPays     = monerod /gettransactions of the hash + check_tx_key_helper per address        [checkTxKey]
 *  - txHeight      = the txStatus read's block height                                             [txPlaceOf]
 *  - proveTx       = null (moderator only: Android never moderates; see proveTx)
 */

/** The Monero network a native wallet is made for: wallet2 `network_type` and the primary address tag. */
enum class MoneroNetwork(val code: Int, internal val addressTag: Int) {
    MAINNET(0, 18),
    STAGENET(2, 24),

    /**
     * monerod --regtest: a MAINNET wallet (the mainnet address format) that accepts the regtest hard forks at refresh,
     * as wallet2's own --regtest makes it. Tests only (the web's `regtest` network); the app never selects it, and a
     * library built for the app refuses it (`BAD_ARGUMENT`): only a host test build with -DX2F_ALLOW_REGTEST accepts
     * network code 3.
     */
    REGTEST(3, 18),
}

/** Domain of the native wallet password entry in the vault. */
const val NATIVE_WALLET_PASSWORD_KEY = "x2f_native_wallet_password_v1"

/** Where [NativeWalletPasswords] keeps the password: the KeystoreVault (AES-256-GCM), never a plain file. */
interface NativeWalletPasswordVault {
    /** The value under [key]; null when missing or permanently undecryptable; throws on a transient failure. */
    fun read(key: String): String?

    fun contains(key: String): Boolean

    /** Durable before it returns (the wallets saved under this password are unopenable without it). */
    fun write(key: String, value: String)
}

fun KeystoreVault.asNativeWalletPasswordVault(): NativeWalletPasswordVault {
    val vault = this
    return object : NativeWalletPasswordVault {
        override fun read(key: String): String? = vault.getSecretOrThrow(key)
        override fun contains(key: String): Boolean = vault.contains(key)
        override fun write(key: String, value: String) = vault.putSecret(key, value, sync = true)
        override fun toString(): String = "KeystoreNativeWalletPasswordVault"
    }
}

/**
 * The native wallets' password (web R27: 32 random bytes, never a user password, kept apart from the party
 * state): made once per install with [SecureRandom], held only in the vault, as 64 lowercase hex characters, the
 * same form as the web's per-trade password. [password] hands out a fresh copy the caller wipes after the native
 * call. Device-wide rather than per trade because [EscrowWalletEngine.createMultisigSession] is given no trade.
 *
 * An entry that exists but can never be decrypted again is refused, not replaced: every wallet saved under it
 * would silently stop opening.
 */
class NativeWalletPasswords(
    private val vault: NativeWalletPasswordVault,
    private val random: (Int) -> ByteArray = { n -> ByteArray(n).also { SecureRandom().nextBytes(it) } },
) {
    /**
     * Write-if-absent under ONE process-wide lock (not this instance's): every holder of the vault, however many
     * [NativeWalletPasswords] exist (each LiveTradeGraph makes its own), sees the entry the first writer made. Two
     * instances racing first use could otherwise write PA then PB, and every wallet saved under PA would never open
     * again after a restart. What is returned is always what the vault holds after the write (read back), never the
     * freshly drawn bytes.
     */
    fun password(): ByteArray = synchronized(PROCESS_LOCK) {
        vault.read(NATIVE_WALLET_PASSWORD_KEY)?.let { return parse(it) }
        check(!vault.contains(NATIVE_WALLET_PASSWORD_KEY)) { "native wallet password entry is unreadable" }
        val raw = random(PASSWORD_BYTES)
        check(raw.size == PASSWORD_BYTES) { "native wallet password: short random" }
        val hex = raw.toLowerHex()
        raw.fill(0)
        vault.write(NATIVE_WALLET_PASSWORD_KEY, hex)
        parse(vault.read(NATIVE_WALLET_PASSWORD_KEY) ?: error("native wallet password was not stored"))
    }

    /**
     * A restored trade's wallet password (core/escrow/EscrowBackup.kt restoreInto), under the same process-wide lock
     * as [password]: written when this install has none yet, accepted when it is the one already here. Another
     * password already here is refused (false), nothing written: every wallet saved under it would stop opening,
     * and the restored wallet would never open under it either. An unreadable entry is refused too.
     */
    fun adopt(hex: String): Boolean = synchronized(PROCESS_LOCK) {
        if (!PASSWORD_HEX.matches(hex)) return false
        vault.read(NATIVE_WALLET_PASSWORD_KEY)?.let { return it == hex }
        if (vault.contains(NATIVE_WALLET_PASSWORD_KEY)) return false
        vault.write(NATIVE_WALLET_PASSWORD_KEY, hex)
        vault.read(NATIVE_WALLET_PASSWORD_KEY) == hex
    }

    private fun parse(stored: String): ByteArray {
        check(PASSWORD_HEX.matches(stored)) { "native wallet password entry is malformed" }
        return stored.toByteArray(Charsets.US_ASCII)
    }

    override fun toString(): String = "NativeWalletPasswords"

    private companion object {
        /** Process-wide: the vault entry is one per install, so its creation is serialised across all instances. */
        val PROCESS_LOCK = Any()
        const val PASSWORD_BYTES = 32
        val PASSWORD_HEX = Regex("^[0-9a-f]{64}$")
    }
}

/**
 * Process-wide: one native wallet thread however many engines and sessions exist (X2F invariant I15). A wallet2 call
 * cannot be interrupted (a hung daemon holds it for wallet2's rpc_timeout, 3.5 min, a compile-time constant), so the
 * calls run on this thread and the caller only waits for them: a caller that is cancelled or times out returns at
 * once while the call it started finishes on the lane, and a call still queued when its caller goes away never runs.
 */
private val nativeWalletThread: ExecutorService = Executors.newSingleThreadExecutor { r ->
    Thread(r, "x2f-native-wallet").apply { isDaemon = true }
}

/** Real-time bound for [queueOnNativeWalletLane] (independent of the caller's dispatcher and its clock). */
private val nativeWalletTimer: ScheduledExecutorService = Executors.newSingleThreadScheduledExecutor { r ->
    Thread(r, "x2f-native-wallet-timer").apply { isDaemon = true }
}

/**
 * Runs [block] on the native wallet thread; the caller's cancellation never interrupts a call that started. As
 * withContext does, a caller cancelled meanwhile gets CancellationException, never the result (CompletableFuture.await
 * returns an already completed result without checking).
 */
internal suspend fun <T> onNativeWalletLane(block: () -> T): T {
    val future = CompletableFuture.supplyAsync(block, nativeWalletThread)
    nativeLaneSubmittedProbe?.invoke(future)
    val result = future.await()
    currentCoroutineContext().ensureActive()
    return result
}

/**
 * Tests only: runs on the caller's thread between queuing a lane call and awaiting it, so a test can let the call
 * finish first (the await fast path that skips the caller's cancellation). Always null in the app.
 */
@Volatile
internal var nativeLaneSubmittedProbe: ((CompletableFuture<*>) -> Unit)? = null

/**
 * Queues [block] on the native wallet thread, where it runs whatever the caller does next (a wallet close must never
 * be dropped), and waits for it at most [waitMs] of real time, ignoring cancellation. True when it ran in time.
 */
internal suspend fun queueOnNativeWalletLane(waitMs: Long, block: () -> Unit): Boolean {
    val task = CompletableFuture.runAsync(block, nativeWalletThread)
    val done = CompletableFuture<Boolean>()
    task.whenComplete { _, _ -> done.complete(true) }
    val timer = nativeWalletTimer.schedule({ done.complete(false) }, waitMs, TimeUnit.MILLISECONDS)
    return try {
        withContext(NonCancellable) { done.await() }
    } finally {
        timer.cancel(false)
    }
}

/** Kotlin-side code: a wallet create/open did not finish on the wallet thread within [NATIVE_CLOSE_WAIT_MS]. */
const val NATIVE_ERR_WALLET_BUSY = "WALLET_BUSY"

/** How long a close waits for the native wallet thread before its caller goes on (the close still runs). */
internal const val NATIVE_CLOSE_WAIT_MS = 20_000L

/** wallet2's kex message of a round after the first ("MultisigxV2Rn", multisig_kex_msg.cpp). */
internal const val NATIVE_KEX_ROUND_N_PREFIX = "MultisigxV2Rn"

internal fun isKexRoundNMessage(message: String): Boolean =
    message.length > NATIVE_KEX_ROUND_N_PREFIX.length &&
        message.startsWith(NATIVE_KEX_ROUND_N_PREFIX) &&
        MoneroBase58.decode(message.substring(NATIVE_KEX_ROUND_N_PREFIX.length)) != null

/**
 * How a native session error maps to the web's codes, the same codes [MultisigSession] documents (and the debug
 * StagingMultisigSession throws). Any other native code is a [NativeMoneroException.NativeError]: never a success,
 * never one of the web's codes it does not mean.
 */
internal fun nativeSessionError(code: String, message: String): Exception {
    val detail = message.take(MAX_DETAIL)
    return when (code) {
        NATIVE_ERR_BAD_MULTISIG -> EscrowEngineException(EscrowEngineException.BAD_MULTISIG, detail)
        NATIVE_ERR_NOT_READY -> EscrowEngineException(EscrowEngineException.NOT_READY)
        NATIVE_ERR_BAD_SAVED_SESSION -> EscrowEngineException(EscrowEngineException.BAD_SAVED_SESSION, detail)
        // v3 settlement codes.
        NATIVE_ERR_DAEMON_UNAVAILABLE -> EscrowEngineException(EscrowEngineException.DAEMON_UNAVAILABLE, detail)
        NATIVE_ERR_BAD_TX_SET, NATIVE_ERR_SIGN_REFUSED -> EscrowEngineException(EscrowEngineException.PAYOUT_MISMATCH, detail)
        NATIVE_ERR_BUILD_FAILED -> EscrowEngineException(EscrowEngineException.BUILD_FAILED, detail)
        NATIVE_ERR_BUILD_REFUSED -> EscrowEngineException(EscrowEngineException.NOT_READY, "could not build: $detail")
        in KNOWN_NATIVE_ERRORS -> NativeMoneroException.NativeError(code, detail)
        // A code this contract does not define is never echoed as `native-error:<whatever the library said>`.
        else -> NativeMoneroException.NativeError(NATIVE_ERR_UNKNOWN, "${code.take(40)}: $detail")
    }
}

/** The opaque native codes [nativeSessionError] passes on by name; anything else is [NATIVE_ERR_UNKNOWN]. */
private val KNOWN_NATIVE_ERRORS = setOf(
    NATIVE_ERR_NOT_BUILT, NATIVE_ERR_WALLET_NOT_OPEN, NATIVE_ERR_BAD_ARGUMENT, NATIVE_ERR_WALLET,
    NATIVE_ERR_LINK, NATIVE_ERR_EXCEPTION, NATIVE_ERR_MALFORMED, NATIVE_ERR_BAD_MULTISIG_INFO, NATIVE_ERR_TX_REJECTED,
    NATIVE_ERR_TX_NOT_FOUND,
)

/** [nativeSessionError]'s code for a native error code outside the contract. */
const val NATIVE_ERR_UNKNOWN = "UNKNOWN_NATIVE_ERROR"

private const val MAX_DETAIL = 200

/**
 * One wallet2 multisig wallet held natively under [walletId] (opened by [NativeMoneroWalletEngine]). Every
 * method runs whole on the process-wide wallet lane. Kotlin checks what the web checks before wallet2 sees it
 * (two peers, round-1 messages, three distinct signer keys); wallet2's own refusals come back as
 * `BAD_MULTISIG`. Every native field is validated; anything off contract is [NativeMoneroException.MalformedResult].
 */
class NativeMultisigSession internal constructor(
    private val bridge: MoneroNativeBridge,
    internal val walletId: String,
    private val network: MoneroNetwork,
    /** The monerod the settlement calls use; null refuses them (`unsupported`) before any native call. */
    private val daemonUri: String? = null,
    /**
     * The PEM CA bundle for an https [daemonUri] (see [MoneroNativeBridge.walletConnect]), asked for at connect, on the
     * wallet lane; a null answer refuses the connect (`daemon-unavailable`, asked again next time). Null: none passed.
     */
    private val daemonCaFile: (() -> String?)? = null,
    /** How long [close] waits for the native wallet thread (real time; the close still runs after it). */
    private val closeWaitMs: Long = NATIVE_CLOSE_WAIT_MS,
) : MultisigSession, MultisigChainProofs {

    private data class Info(val isMultisig: Boolean, val ready: Boolean, val threshold: Int, val total: Int) {
        val isTwoOfThree: Boolean get() = threshold == MULTISIG_THRESHOLD && total == MULTISIG_TOTAL_SIGNERS
    }

    private fun bad(detail: String): Nothing = throw EscrowEngineException(EscrowEngineException.BAD_MULTISIG, detail)

    private fun malformed(detail: String): Nothing = throw NativeMoneroException.MalformedResult(detail)

    private fun ok(result: NativeCallResult, expected: Int): List<String> = when (result) {
        is NativeCallResult.Err -> throw nativeSessionError(result.code, result.message)
        is NativeCallResult.Ok -> result.fields.also {
            if (it.size != expected) malformed("expected $expected fields, got ${it.size}")
        }
    }

    private fun info(): Info {
        val f = ok(bridge.multisigInfo(walletId), 4)
        val flag = { s: String -> if (s == "0") false else if (s == "1") true else malformed("multisig flag is not 0/1") }
        val count = { s: String -> if (s.length in 1..2 && s.all { it in '0'..'9' }) s.toInt() else malformed("multisig count is not a small number") }
        val info = Info(flag(f[0]), flag(f[1]), count(f[2]), count(f[3]))
        if (!info.isMultisig && info.ready) malformed("a wallet that is not multisig cannot be ready")
        return info
    }

    /** prepare without the lane (callers hold it): the round-1 message and its signer key, checked. */
    private fun firstKexMessage(): Pair<String, String> {
        val f = ok(bridge.prepareMultisig(walletId), 2)
        val key = kexSignerKey(f[0]) ?: malformed("multisig info is not a $NATIVE_MULTISIG_INFO_PREFIX round-1 message")
        val keyHex = key.toLowerHex()
        if (f[1] != keyHex) malformed("public key is not the round-1 message's signer key")
        return f[0] to keyHex
    }

    private suspend fun <T> lane(block: () -> T): T = onNativeWalletLane(block)

    override suspend fun prepare(): String = lane { firstKexMessage().first }

    override suspend fun make(peers: List<String>): String = lane {
        if (info().isMultisig) bad("already multisig")
        if (peers.size != REQUIRED_PEER_COUNT) bad("expected $REQUIRED_PEER_COUNT peers, got ${peers.size}")
        val keys = peers.map { kexSignerKey(it)?.toLowerHex() ?: bad("a peer setup message is not a round-1 kex message") }
        val own = firstKexMessage().second
        if ((keys + own).toSet().size != MULTISIG_TOTAL_SIGNERS) bad("two signers share a key")
        val message = ok(bridge.makeMultisig(walletId, peers, MULTISIG_THRESHOLD), 1)[0]
        if (!isKexRoundNMessage(message)) malformed("make_multisig gave no next-round kex message")
        val after = info()
        if (!after.isMultisig || after.ready) malformed("make_multisig left the wallet ${if (after.ready) "ready" else "not multisig"}")
        if (!after.isTwoOfThree) bad("not a $MULTISIG_THRESHOLD-of-$MULTISIG_TOTAL_SIGNERS multisig wallet")
        message
    }

    override suspend fun exchange(peers: List<String>): KexResult = lane {
        val before = info()
        if (!before.isMultisig || before.ready) bad("not in a kex round")
        if (peers.size != REQUIRED_PEER_COUNT) bad("expected $REQUIRED_PEER_COUNT peers, got ${peers.size}")
        if (peers.any { !isKexRoundNMessage(it) }) bad("a peer message is not of this round")
        if (peers.toSet().size != peers.size) bad("a peer message names another signer")
        val hex = ok(bridge.exchangeMultisigKeys(walletId, peers), 1)[0]
        val after = info()
        if (!after.isMultisig) malformed("exchange_multisig_keys left the wallet not multisig")
        if (!after.isTwoOfThree) bad("not a $MULTISIG_THRESHOLD-of-$MULTISIG_TOTAL_SIGNERS multisig wallet")
        // Once ready wallet2 still returns the post-kex verification message (the party ignores it); before, the
        // next message is what peers wait for, so it must be one.
        if (!(after.ready && hex.isEmpty()) && !isKexRoundNMessage(hex)) malformed("exchange gave no kex message")
        KexResult(hex, after.ready)
    }

    override suspend fun address(): String = lane {
        val info = info()
        if (!info.isMultisig || !info.ready) throw EscrowEngineException(EscrowEngineException.NOT_READY)
        if (!info.isTwoOfThree) bad("not a $MULTISIG_THRESHOLD-of-$MULTISIG_TOTAL_SIGNERS multisig wallet")
        val address = ok(bridge.multisigAddress(walletId), 1)[0]
        if (!isPrimaryAddress(address, network)) malformed("escrow address is not a ${network.name} primary address")
        address
    }

    override suspend fun save(): SavedMultisigSession = lane {
        val (keysHex, cacheHex) = ok(bridge.walletSave(walletId), 2)
        if (!isLowerHexBytes(keysHex) || !isLowerHexBytes(cacheHex)) malformed("saved wallet data is not hex bytes")
        val keys = hexToBytes(keysHex)
        val cache = hexToBytes(cacheHex)
        try {
            SavedMultisigSession(SAVED_SESSION_V, Base64.getEncoder().encodeToString(keys), Base64.getEncoder().encodeToString(cache))
        } finally {
            keys.fill(0)
            cache.fill(0)
        }
    }

    // ── settlement (JNI contract v3) ──────────────────────────────────────────────────────────────────────────
    // Every call runs whole on the wallet lane, only on a finished 2-of-3 wallet. Nothing is signed unless the exact
    // set was described natively and passed ReleaseMath.checkTxSet against the outcome first (the C++ side decodes
    // it once more and matches it to the checked destinations before wallet2 signs).

    private var connected = false

    private fun requireReady() {
        val info = info()
        if (!info.isMultisig || !info.ready) throw EscrowEngineException(EscrowEngineException.NOT_READY)
        if (!info.isTwoOfThree) bad("not a $MULTISIG_THRESHOLD-of-$MULTISIG_TOTAL_SIGNERS multisig wallet")
    }

    /**
     * Gives the wallet its daemon once (wallets stay offline through setup), on the lane. No daemon configured:
     * `unsupported`. The CA bundle for an https daemon is made here ([daemonCaFile]); none: `daemon-unavailable`
     * and nothing connected (the next call asks again). Then the daemon's own network (`get_info`, which the node
     * proxy allows) must be [network] ([checkDaemonNetwork]); until it is, the wallet counts as not connected, so
     * every daemon read asks again and nothing is read from, built on or sent to a daemon of another network; a
     * refused (or unread) check also takes the wallet off that daemon natively ([MoneroNativeBridge.walletDisconnect]).
     */
    private fun connect() {
        if (connected) return
        val uri = daemonUri ?: throw EscrowEngineException(EscrowEngineException.UNSUPPORTED, NATIVE_NO_DAEMON)
        if (!isDaemonAddress(uri)) throw EscrowEngineException(EscrowEngineException.UNSUPPORTED, "the configured Monero daemon address is refused")
        val ca = daemonCaFile?.let { make ->
            make() ?: throw EscrowEngineException(EscrowEngineException.DAEMON_UNAVAILABLE, "no CA bundle for the https Monero daemon")
        }
        ok(bridge.walletConnect(walletId, uri, ca), 0)
        try {
            checkDaemonNetwork()
        } catch (e: Exception) {
            // Refused or unread: the wallet is taken off that daemon natively (best effort; the refusal stands either
            // way and `connected` stays false, so the next call connects and checks again). A disconnect that fails
            // or throws never replaces the refusal.
            runCatching { bridge.walletDisconnect(walletId) }
            throw e
        }
        connected = true
    }

    /**
     * monerod `get_info` (JNI contract v5, [MoneroNativeBridge.daemonInfo]): its `nettype` and its `mainnet` /
     * `testnet` / `stagenet` flags must all name [network] ([daemonNetworkMatches]). A daemon that cannot be read is
     * `daemon-unavailable` (asked again); one on another network is `unsupported` (a build or proxy misconfiguration:
     * no retry makes it right).
     */
    private fun checkDaemonNetwork() {
        val f = ok(bridge.daemonInfo(walletId), 4)
        if (f[0].isEmpty() || f[0].length > 16 || !f[0].all { it in 'a'..'z' }) malformed("daemon info: nettype")
        if (f.drop(1).any { it != "0" && it != "1" }) malformed("daemon info: network flags")
        if (!daemonNetworkMatches(network, f[0], f[1] == "1", f[2] == "1", f[3] == "1")) {
            throw EscrowEngineException(EscrowEngineException.UNSUPPORTED, "the Monero daemon is not on ${network.name.lowercase(java.util.Locale.ROOT)}")
        }
    }

    private class LocalBalance(val balance: BigInteger, val unlocked: BigInteger, val outputs: Int, val height: Long)

    private fun localBalance(): LocalBalance {
        val f = ok(bridge.walletBalance(walletId), 4)
        val balance = dec(f[0])
        val unlocked = dec(f[1])
        if (unlocked > balance) malformed("unlocked balance above the balance")
        val outputs = dec(f[2]).takeIf { it <= BigInteger.valueOf(1_000_000) }?.toInt() ?: malformed("output count")
        val height = dec(f[3]).toLongOrMalformed()
        return LocalBalance(balance, unlocked, outputs, height)
    }

    /** web sweepableBalance: the whole escrow, refused while any of it is locked (a release is a full sweep). */
    private fun sweepable(): LocalBalance {
        val b = localBalance()
        if (b.balance != b.unlocked) throw EscrowEngineException(EscrowEngineException.NOT_READY, "part of the escrow is still locked")
        return b
    }

    /**
     * wallet2's own decode of the exact set (`nativeDescribeMultisigTxSet`), or null when it refuses it. Fields off the
     * contract are malformed, never a description.
     */
    private fun describe(txSet: String): ReleaseMath.DescribedTx? {
        if (!isBoundedHex(txSet, MAX_TX_SET_HEX, TX_SET_MAGIC_HEX)) return null
        val f = when (val r = bridge.describeMultisigTxSet(walletId, txSet)) {
            is NativeCallResult.Err -> return null
            is NativeCallResult.Ok -> r.fields
        }
        if (f.size < 7 || (f.size - 5) % 2 != 0 || (f.size - 5) / 2 > MAX_OUTPUTS) malformed("describe: field count")
        if (f[0] != "1") malformed("describe: not exactly one tx")
        val destinations = f.drop(5).chunked(2).map { (address, amount) ->
            if (address.isEmpty() || address.length > MAX_ADDRESS_CHARS) malformed("describe: address")
            Payout(address, dec(amount))
        }
        return ReleaseMath.DescribedTx(
            fee = dec(f[1]),
            unlockTime = dec(f[2]),
            changeAmount = dec(f[3]),
            inputSum = dec(f[4]),
            outputSum = ReleaseMath.sumPayouts(destinations),
            destinations = destinations,
        )
    }

    private fun feeEstimate(): ReleaseMath.FeeEstimate {
        val f = ok(bridge.feeEstimate(walletId), 3)
        val opt = { x: String -> if (x.isEmpty()) null else dec(x) }
        return ReleaseMath.feeEstimate(dec(f[0]), opt(f[1]), opt(f[2]))
    }

    /** web checkRelease, on the lane: the bound it checked against, and what it checked. */
    private fun checkLocked(txSet: String, expected: List<Payout>, maxFee: BigInteger?): Pair<BigInteger, ReleaseMath.DescribedTx> {
        val tx = describe(txSet) ?: throw EscrowEngineException(EscrowEngineException.PAYOUT_MISMATCH, "tx set could not be decoded")
        val b = sweepable()
        val bound = maxFee ?: run {
            connect()
            ReleaseMath.feeCeiling(feeEstimate(), maxOf(1, b.outputs), maxOf(2, tx.destinations.size))
        }
        ReleaseMath.checkTxSet(listOf(tx), expected, b.balance, bound)
        return bound to tx
    }

    override suspend fun sync(): EscrowBalance = lane {
        requireReady()
        connect()
        ok(bridge.walletRefresh(walletId), 0)
        val b = localBalance()
        EscrowBalance(b.balance, b.unlocked)
    }

    override suspend fun incoming(): List<Incoming> = lane {
        requireReady()
        val f = when (val r = bridge.incomingTransfers(walletId)) {
            is NativeCallResult.Err -> throw nativeSessionError(r.code, r.message)
            is NativeCallResult.Ok -> r.fields
        }
        val n = f.firstOrNull()?.takeIf { it.length in 1..4 && it.all(Char::isDigit) }?.toInt() ?: malformed("incoming: count")
        if (f.size != 1 + 5 * n) malformed("incoming: field count")
        (0 until n).map { i ->
            val (hash, amount, confirmations, unlocked, height) = f.subList(1 + 5 * i, 6 + 5 * i)
            if (!ReleaseMath.TX_HASH.matches(hash)) malformed("incoming: tx hash")
            if (unlocked != "0" && unlocked != "1") malformed("incoming: unlocked flag")
            val h = if (height.isEmpty()) null else dec(height).toLongOrMalformed()
            Incoming(hash, dec(amount), dec(confirmations).toLongOrMalformed(), unlocked == "1", h)
        }
    }

    override suspend fun exportState(): String = lane {
        requireReady()
        val hex = ok(bridge.exportMultisigInfo(walletId), 1)[0]
        if (!isBoundedHex(hex, MAX_MULTISIG_INFO_HEX, MULTISIG_INFO_MAGIC_HEX)) malformed("export is not a multisig info")
        hex
    }

    /** import_multisig of the peers' infos. A refused info is never an EscrowEngineException (the party wraps it). */
    override suspend fun importState(peers: List<String>): Unit = lane {
        requireReady()
        if (peers.isEmpty() || peers.size > REQUIRED_PEER_COUNT || peers.any { !isBoundedHex(it, MAX_MULTISIG_INFO_HEX, MULTISIG_INFO_MAGIC_HEX) }) {
            throw nativeSessionError(NATIVE_ERR_BAD_MULTISIG_INFO, "not 1 or 2 bounded multisig infos")
        }
        connect()
        val n = ok(bridge.importMultisigInfos(walletId, peers), 1)[0]
        dec(n)
        Unit
    }

    override suspend fun buildRelease(payouts: List<Payout>): BuiltRelease = lane {
        requireReady()
        connect()
        ReleaseMath.checkPayouts(payouts)
        val b = sweepable()
        if (ReleaseMath.sumPayouts(payouts) != b.balance) throw EscrowEngineException(EscrowEngineException.BAD_PAYOUTS, "payouts must sweep the whole escrow")
        if (payouts.any { it.amountAtomic.bitLength() > 63 }) throw EscrowEngineException(EscrowEngineException.BAD_PAYOUTS, "amount too large")
        val (order, subtractFrom) = try {
            ReleaseMath.feeSplitLayout(ReleaseMath.feeBearers(payouts))
        } catch (e: IllegalArgumentException) {
            throw EscrowEngineException(EscrowEngineException.BAD_PAYOUTS, e.message)
        }
        val result = bridge.buildMultisigTx(
            walletId,
            order.map { payouts[it].address },
            LongArray(order.size) { payouts[order[it]].amountAtomic.toLong() },
            subtractFrom.toIntArray(),
        )
        if (result is NativeCallResult.Err) {
            val why = result.message.take(120)
            throw when (result.code) {
                // A fee bearer below its share: no attempt can build this set (web UNBUILDABLE). Nothing was signed.
                NATIVE_ERR_BUILD_REFUSED -> if (ReleaseMath.UNBUILDABLE.containsMatchIn(why)) {
                    EscrowEngineException(EscrowEngineException.BUILD_FAILED, "could not build: $why")
                } else {
                    EscrowEngineException(EscrowEngineException.NOT_READY, "could not build: $why")
                }
                // web: a daemon timeout at build is a refused attempt; the next one exports afresh.
                NATIVE_ERR_DAEMON_UNAVAILABLE -> EscrowEngineException(EscrowEngineException.NOT_READY, "could not build: $why")
                else -> nativeSessionError(result.code, result.message)
            }
        }
        val (txSet, txKey, feeText) = ok(result, 3)
        if (!isBoundedHex(txSet, MAX_TX_SET_HEX, TX_SET_MAGIC_HEX)) malformed("build gave no multisig tx set")
        if (txKey.isNotEmpty() && !ReleaseMath.TX_KEY.matches(txKey)) malformed("build gave a tx key of another shape")
        val fee = dec(feeText)
        val described = describe(txSet) ?: throw EscrowEngineException(EscrowEngineException.BUILD_FAILED, "the built set could not be described")
        if (described.fee != fee) malformed("the built set's fee differs from its description")
        ReleaseMath.checkTxSet(listOf(described), payouts, b.balance)
        BuiltRelease(txSet, described.destinations, txKey.ifEmpty { null }, fee)
    }

    override suspend fun checkRelease(txSet: String, expected: List<Payout>, maxFee: BigInteger?): BigInteger = lane {
        requireReady()
        checkLocked(txSet, expected, maxFee).first
    }

    override suspend fun signRelease(txSet: String, expected: List<Payout>, maxFee: BigInteger?): SignedRelease = lane {
        requireReady()
        // Check first; nothing below runs unless this exact set pays exactly the outcome.
        val (bound, tx) = checkLocked(txSet, expected, maxFee)
        fun refuse(why: String): Nothing = throw EscrowEngineException(EscrowEngineException.PAYOUT_MISMATCH, why)
        val outputs = tx.destinations.map { d ->
            if (d.amountAtomic.bitLength() > 63) refuse("amount too large")
            PayoutOutput(d.address, d.amountAtomic.toLong())
        }
        val description = TxSetDescription(
            txCount = 1,
            fee = tx.fee!!.toLongOrRefused(::refuse),
            unlockTime = tx.unlockTime!!.toLongOrRefused(::refuse),
            changeAmount = tx.changeAmount!!.toLongOrRefused(::refuse),
            inputSum = tx.inputSum!!.toLongOrRefused(::refuse),
            destinations = outputs,
        )
        // CheckedTxSet is the only token the native sign accepts. Its expected payouts are the described destinations
        // themselves, which is sound only because checkLocked above already matched those exact destinations to
        // the outcome (ReleaseMath.checkTxSet: addresses, amounts after the fee shares, sweep of the whole escrow).
        // Here it re-checks the shape (one tx, no change, no unlock time, fee within the bound, inputs = payouts +
        // fee) and carries destinations and fee to C++, which decodes the same hex again and refuses unless they
        // are what wallet2 will sign.
        val checked = when (val c = CheckedTxSet.check(txSet, description, outputs, bound.min(ReleaseMath.MAX_NETWORK_FEE).toLong())) {
            is TxSetCheckResult.Rejected -> refuse(c.reason)
            is TxSetCheckResult.Passed -> c.txSet
        }
        val escrow = ok(bridge.multisigAddress(walletId), 1)[0]
        if (!isPrimaryAddress(escrow, network)) malformed("escrow address is not a ${network.name} primary address")
        val result = bridge.signMultisigTxHex(walletId, escrow, checked)
        if (result is NativeCallResult.Err && (result.code == NATIVE_ERR_SIGN_REFUSED || result.code == NATIVE_ERR_BAD_TX_SET)) {
            // Nothing was signed: a refused attempt (e.g. stale nonces), not a fatal error.
            refuse("wallet refused to sign: ${result.message.take(120)}")
        }
        val (signedHex, txHash) = ok(result, 2)
        if (!isBoundedHex(signedHex, MAX_TX_SET_HEX, TX_SET_MAGIC_HEX)) malformed("signing gave no signed set")
        if (!ReleaseMath.TX_HASH.matches(txHash)) malformed("signing gave no tx hash")
        SignedRelease(signedHex, txHash)
    }

    override suspend fun submit(signedHex: String): String = lane {
        requireReady()
        if (!isBoundedHex(signedHex, MAX_TX_SET_HEX, TX_SET_MAGIC_HEX)) throw nativeSessionError(NATIVE_ERR_BAD_TX_SET, "not a bounded signed set")
        connect()
        val txHash = ok(bridge.submitMultisigTxHex(walletId, signedHex), 1)[0]
        if (!ReleaseMath.TX_HASH.matches(txHash)) malformed("submit gave no tx hash")
        txHash
    }

    /** monero.ts txPlaceOf on the lane: where the daemon has [txHash], with the block height for BLOCK. */
    private fun place(txHash: String): Pair<TxStatus, Long?> {
        connect()
        val (status, height) = ok(bridge.txStatus(walletId, txHash), 2)
        return when (status) {
            "none" -> if (height.isEmpty()) TxStatus.NONE to null else malformed("tx status: height")
            "pool" -> if (height.isEmpty()) TxStatus.POOL to null else malformed("tx status: height")
            "block" -> dec(height).let { if (it.signum() > 0) TxStatus.BLOCK to it.toLongOrMalformed() else malformed("tx status: height") }
            else -> malformed("tx status")
        }
    }

    override suspend fun txStatus(txHash: String): TxStatus {
        if (!ReleaseMath.TX_HASH.matches(txHash)) return TxStatus.NONE
        return lane { place(txHash).first }
    }

    override suspend fun txSeen(txHash: String): Boolean = txStatus(txHash) == TxStatus.BLOCK

    /** Fails closed: anything but this wallet's own "yes" is false (web: a failed read is false). */
    override suspend fun spentBy(txHash: String): Boolean {
        if (!ReleaseMath.TX_HASH.matches(txHash)) return false
        return lane {
            try {
                requireReady()
                ok(bridge.spentBy(walletId, txHash), 1)[0] == "1"
            } catch (e: CancellationException) {
                throw e
            } catch (_: Exception) {
                false
            }
        }
    }

    // ── chain proofs (JNI contract v4, MultisigChainProofs) ───────────────────────────────────────────────────
    // engine.ts's optional reads. A tx key is a secret: it crosses JNI only as the argument or answer of these calls,
    // is never part of an error message, and the party keeps it only in its KeystoreVault-sealed state.

    /** The wallet's own chain height as of its last refresh (local, as monero-ts getHeight). */
    override suspend fun chainHeight(): Long = lane {
        requireReady()
        localBalance().height
    }

    /** engine.ts outgoing(): every tx this wallet records as spending the escrow (pool ones with no height). */
    override suspend fun outgoing(): List<Outgoing> = lane {
        requireReady()
        val f = when (val r = bridge.outgoingTransfers(walletId)) {
            is NativeCallResult.Err -> throw nativeSessionError(r.code, r.message)
            is NativeCallResult.Ok -> r.fields
        }
        val n = f.firstOrNull()?.takeIf { it.length in 1..4 && it.all(Char::isDigit) }?.toInt() ?: malformed("outgoing: count")
        if (f.size != 1 + 4 * n) malformed("outgoing: field count")
        (0 until n).map { i ->
            val (hash, height, spent, fee) = f.subList(1 + 4 * i, 5 + 4 * i)
            if (!ReleaseMath.TX_HASH.matches(hash)) malformed("outgoing: tx hash")
            val h = if (height.isEmpty()) null else dec(height).toLongOrMalformed().also { if (it <= 0) malformed("outgoing: height") }
            Outgoing(hash, h, dec(spent), if (fee.isEmpty()) null else dec(fee))
        }
    }

    /**
     * engine.ts txKey(): the secret key wallet2 stores for a tx this wallet submitted, or null. As the web, any failure
     * is null (the party then sends no key), and so is an answer that is not a [ReleaseMath.isTxKey].
     */
    override suspend fun txKey(txHash: String): String? {
        if (!ReleaseMath.TX_HASH.matches(txHash)) return null
        return lane {
            try {
                requireReady()
                val r = bridge.txKey(walletId, txHash)
                if (r !is NativeCallResult.Ok || r.fields.size != 1) return@lane null
                r.fields[0].takeIf { ReleaseMath.isTxKey(it) }
            } catch (e: CancellationException) {
                throw e
            } catch (_: Exception) {
                null
            }
        }
    }

    /**
     * engine.ts txKeyPays(): with [txKey], what each address received, whether the tx is in the pool, and its fee
     * ([knownFeeAtomic] when given, else the tx's own rct fee from the daemon's copy). Fails closed: a hash, key
     * (every chunk a reduced non-zero scalar) or address list off shape is [TxKeyPaysNone] before any native call;
     * a daemon that could not be read, or that does not have the tx, is [TxKeyPaysUnavailable]; every other native
     * refusal (a key or address that does not fit, any other error) is [TxKeyPaysNone]. Only an answer of exactly the contract's shape is ever a payment.
     */
    override suspend fun txKeyPays(txHash: String, txKey: String, addresses: List<String>, knownFeeAtomic: BigInteger?): TxKeyPaysResult {
        if (!ReleaseMath.TX_HASH.matches(txHash) || !ReleaseMath.isTxKey(txKey)) return TxKeyPaysNone
        if (addresses.isEmpty() || addresses.size > MAX_OUTPUTS || !addresses.all(::isAddressText)) return TxKeyPaysNone
        if (knownFeeAtomic != null && (knownFeeAtomic.signum() < 0 || knownFeeAtomic.bitLength() > 64)) return TxKeyPaysNone
        return lane {
            connect()
            val f = when (val r = bridge.checkTxKey(walletId, txHash, txKey, addresses)) {
                // As the web: wallet2's check_tx_key fails "Failed to get transaction from daemon" both for a daemon that
                // cannot be read and for a tx it does not have (yet): unavailable, asked again, never counted as proven.
                is NativeCallResult.Err -> return@lane if (r.code in TX_KEY_UNAVAILABLE) TxKeyPaysUnavailable else TxKeyPaysNone
                is NativeCallResult.Ok -> r.fields
            }
            if (f.size != 2 + addresses.size) malformed("check tx key: field count")
            val inPool = when (f[0]) { "0" -> false; "1" -> true; else -> malformed("check tx key: pool flag") }
            val fee = dec(f[1])
            val received = f.drop(2).map(::dec)
            TxKeyPaysFound(TxKeyPayment(inPool, received, knownFeeAtomic ?: fee))
        }
    }

    /** engine.ts txHeight(): the block height of a tx in a block, null in the pool or unknown. */
    override suspend fun txHeight(txHash: String): Long? {
        if (!ReleaseMath.TX_HASH.matches(txHash)) return null
        return lane { place(txHash).second }
    }

    /**
     * engine.ts proveTx() is the moderator's (EscrowParty.proveSweep, the moderation watcher): its `spendsEscrow`
     * needs each input's ring read from the daemon against this wallet's key images. An Android party is always a
     * trader, never the moderator, so this is not ported: null proves nothing (proveSweep is false, fail closed).
     */
    override suspend fun proveTx(txHash: String, txKey: String, addresses: List<String>): TxProof? = null

    private fun dec(value: String): BigInteger {
        if (value.isEmpty() || value.length > 20 || !value.all { it in '0'..'9' } || (value.length > 1 && value[0] == '0')) malformed("not a decimal amount")
        val v = BigInteger(value)
        if (v.bitLength() > 64) malformed("amount above 2^64")
        return v
    }

    private fun BigInteger.toLongOrMalformed(): Long = if (bitLength() <= 63) toLong() else malformed("number too large")

    private fun BigInteger.toLongOrRefused(refuse: (String) -> Nothing): Long = if (bitLength() <= 63) toLong() else refuse("amount too large")

    @Volatile
    private var closed = false

    /**
     * Drops the native wallet and wipes its password (wallet2 runs unattended, so its spend key is decrypted in the
     * native heap until then). Idempotent; runs even when the caller is cancelled. It is queued on the wallet thread
     * and waited for at most [NATIVE_CLOSE_WAIT_MS] (it still runs after a call that hangs the lane). Every call after
     * it refuses (`native-error:WALLET_NOT_OPEN`).
     */
    override suspend fun close() {
        if (closed) return
        closed = true
        // Queued, so it runs even when a hung call holds the lane past the wait (or the caller gives up waiting).
        queueOnNativeWalletLane(closeWaitMs) { bridge.walletClose(walletId) }
    }

    override fun toString(): String = "NativeMultisigSession(${network.name})"

    internal companion object {
        const val SAVED_SESSION_V = 1
    }
}

/** Why a native settlement call refuses: no monerod is configured for native sessions. */
const val NATIVE_NO_DAEMON = "no Monero daemon is configured for the native wallet"

/** Largest tx set (unsigned or signed) the session hands to or takes from wallet2, in hex chars (C++ kMaxTxSetHex). */
const val MAX_TX_SET_HEX = 4 * 1024 * 1024

/** Largest multisig info (export_multisig), in hex chars (C++ kMaxMultisigInfoHex). */
const val MAX_MULTISIG_INFO_HEX = 2 * 1024 * 1024

/** The native refusals of a tx-key check that mean "ask again" (web: 'unavailable'). */
private val TX_KEY_UNAVAILABLE = setOf(NATIVE_ERR_DAEMON_UNAVAILABLE, NATIVE_ERR_TX_NOT_FOUND)

private const val MAX_OUTPUTS = 16
private const val MAX_ADDRESS_CHARS = 120

private const val BASE58_ALPHABET = "123456789ABCDEFGHJKLMNPQRSTUVWXYZabcdefghijkmnopqrstuvwxyz"

/** An address argument as the sign gate bounds addresses: 1..120 base58 chars (wallet2 parses it for the network). */
internal fun isAddressText(address: String): Boolean =
    address.length in 1..MAX_ADDRESS_CHARS && address.all { it in BASE58_ALPHABET }

/** wallet2 MULTISIG_UNSIGNED_TX_PREFIX ("Monero multisig unsigned tx set\u0001"; signed sets carry it too), as hex. */
internal val TX_SET_MAGIC_HEX = "Monero multisig unsigned tx set\u0001".toByteArray(Charsets.US_ASCII).toLowerHex()

/** wallet2 MULTISIG_EXPORT_FILE_MAGIC ("Monero multisig export\u0001"), as hex. */
internal val MULTISIG_INFO_MAGIC_HEX = "Monero multisig export\u0001".toByteArray(Charsets.US_ASCII).toLowerHex()

/** Lower-case hex, even, starting with [magicHex] and with something after it, at most [max] chars. */
internal fun isBoundedHex(value: String, max: Int, magicHex: String): Boolean =
    value.length in (magicHex.length + 2)..max && value.length % 2 == 0 && value.startsWith(magicHex) &&
        value.all { it in '0'..'9' || it in 'a'..'f' }

/**
 * A daemon address with a host, no credentials, no whitespace, at most 256 chars: `https://` anywhere (TLS verified
 * natively, never autodetected), `http://` only to a loopback host (`localhost`, 127.0.0.0/8). A `.onion` host is
 * refused either way: no SOCKS proxy is wired, so wallet2 would hand the name to the system resolver. The C++
 * side (daemonTransport) applies the same rule again.
 */
internal fun isDaemonAddress(uri: String): Boolean {
    if (uri.length > 256) return false
    val m = DAEMON_ADDRESS.matchEntire(uri) ?: return false
    val port = m.groupValues[3].removePrefix(":")
    if (port.isNotEmpty() && port.toInt() !in 1..65535) return false
    // DNS names are case-insensitive. wallet2 gets the name as written, so the trailing (root) dot is stripped only
    // to refuse .onion in any spelling; the http loopback allowance takes only a name without it ("localhost." skips
    // the hosts file and goes to DNS, which could answer with a remote host).
    val host = m.groupValues[2].lowercase(java.util.Locale.ROOT)
    val rooted = host.trimEnd('.')
    if (rooted.isEmpty() || rooted == "onion" || rooted.endsWith(".onion")) return false
    if (m.groupValues[1] == "https") return true
    return host == "localhost" || isLoopbackV4(host)
}

/**
 * 127.0.0.0/8 as a canonical dotted quad: four decimal octets 0..255 without leading zeros. Other spellings
 * (127.999.0.1, 127.08.0.1) are not IPv4 literals to the native resolver, which would look them up in DNS.
 */
internal fun isLoopbackV4(host: String): Boolean {
    val octets = host.split('.')
    if (octets.size != 4 || octets[0] != "127") return false
    return octets.all { CANONICAL_OCTET.matches(it) && it.toInt() <= 255 }
}

private val DAEMON_ADDRESS = Regex("^(https?)://([A-Za-z0-9.\\-]+)(:[0-9]{1,5})?/?$")
private val CANONICAL_OCTET = Regex("^(0|[1-9][0-9]{0,2})$")

/**
 * Whether a daemon's `get_info` answer ([nettype] and its three flags) is [network]'s, every part of it: monerod
 * reports `mainnet`, `stagenet`, `testnet` or `fakechain` (regtest) and sets exactly the matching flag (none for
 * fakechain). [MoneroNetwork.REGTEST] wallets (host tests only) take a `fakechain` daemon.
 */
internal fun daemonNetworkMatches(network: MoneroNetwork, nettype: String, mainnet: Boolean, testnet: Boolean, stagenet: Boolean): Boolean =
    when (network) {
        MoneroNetwork.MAINNET -> nettype == "mainnet" && mainnet && !testnet && !stagenet
        MoneroNetwork.STAGENET -> nettype == "stagenet" && stagenet && !mainnet && !testnet
        MoneroNetwork.REGTEST -> nettype == "fakechain" && !mainnet && !testnet && !stagenet
    }

/** A primary (not sub-, not integrated) address of [network]: 95 base58 chars decoding to tag + 2 keys + checksum. */
internal fun isPrimaryAddress(address: String, network: MoneroNetwork): Boolean {
    if (address.length != PRIMARY_ADDRESS_CHARS) return false
    val raw = MoneroBase58.decode(address) ?: return false
    return raw.size == PRIMARY_ADDRESS_BYTES && (raw[0].toInt() and 0xFF) == network.addressTag
}

private const val PRIMARY_ADDRESS_CHARS = 95
private const val PRIMARY_ADDRESS_BYTES = 69

internal fun ByteArray.toLowerHex(): String {
    val out = StringBuilder(size * 2)
    for (b in this) {
        val v = b.toInt() and 0xFF
        out.append(HEX_DIGITS[v ushr 4]).append(HEX_DIGITS[v and 0x0F])
    }
    return out.toString()
}

private const val HEX_DIGITS = "0123456789abcdef"

private fun isLowerHexBytes(value: String): Boolean =
    value.isNotEmpty() && value.length % 2 == 0 && value.all { it in '0'..'9' || it in 'a'..'f' }

private fun hexToBytes(value: String): ByteArray =
    ByteArray(value.length / 2) { i -> ((HEX_DIGITS.indexOf(value[2 * i]) shl 4) or HEX_DIGITS.indexOf(value[2 * i + 1])).toByte() }

/** Strict standard base64 (what [NativeMultisigSession.save] writes); null for anything else, empty included. */
internal fun strictBase64(value: String): ByteArray? {
    if (value.isEmpty()) return null
    val bytes = try {
        Base64.getDecoder().decode(value)
    } catch (_: IllegalArgumentException) {
        return null
    }
    if (bytes.isEmpty() || Base64.getEncoder().encodeToString(bytes) != value) {
        bytes.fill(0)
        return null
    }
    return bytes
}
