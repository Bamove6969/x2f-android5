package com.x2f.demo.core.escrow

import com.x2f.demo.core.security.KeystoreVault
import java.security.SecureRandom
import java.util.Base64
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext

/*
 * Stage-2 multisig session over native wallet2 (JNI contract v2, MoneroNativeBridge). Same contract as the web's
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
 */

/** The Monero network a native wallet is made for: wallet2 `network_type` and the primary address tag. */
enum class MoneroNetwork(val code: Int, internal val addressTag: Int) {
    /** Also regtest: the web's regtest wallets use the mainnet address format. */
    MAINNET(0, 18),
    STAGENET(2, 24),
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

/** Process-wide: one native wallet thread however many engines and sessions exist (X2F invariant I15). */
private val nativeWalletLane = Mutex()

internal suspend fun <T> onNativeWalletLane(dispatcher: CoroutineDispatcher, block: suspend () -> T): T =
    nativeWalletLane.withLock { withContext(dispatcher) { block() } }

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
        in KNOWN_NATIVE_ERRORS -> NativeMoneroException.NativeError(code, detail)
        // A code this contract does not define is never echoed as `native-error:<whatever the library said>`.
        else -> NativeMoneroException.NativeError(NATIVE_ERR_UNKNOWN, "${code.take(40)}: $detail")
    }
}

/** The opaque native codes [nativeSessionError] passes on by name; anything else is [NATIVE_ERR_UNKNOWN]. */
private val KNOWN_NATIVE_ERRORS = setOf(
    NATIVE_ERR_NOT_BUILT, NATIVE_ERR_WALLET_NOT_OPEN, NATIVE_ERR_BAD_ARGUMENT, NATIVE_ERR_WALLET,
    NATIVE_ERR_LINK, NATIVE_ERR_EXCEPTION, NATIVE_ERR_MALFORMED,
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
    private val walletDispatcher: CoroutineDispatcher,
) : MultisigSession {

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

    private suspend fun <T> lane(block: suspend () -> T): T = onNativeWalletLane(walletDispatcher, block)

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

    @Volatile
    private var closed = false

    /**
     * Drops the native wallet and wipes its password (wallet2 runs unattended, so its spend key is decrypted in the
     * native heap until then). Idempotent; runs even when the caller is cancelled. Every call after it refuses
     * (`native-error:WALLET_NOT_OPEN`).
     */
    override suspend fun close() {
        if (closed) return
        closed = true
        withContext(NonCancellable) { lane { bridge.walletClose(walletId) } }
    }

    override fun toString(): String = "NativeMultisigSession(${network.name})"

    internal companion object {
        const val SAVED_SESSION_V = 1
    }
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
