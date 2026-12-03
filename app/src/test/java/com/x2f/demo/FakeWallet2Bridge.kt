package com.x2f.demo

import com.x2f.demo.core.escrow.CheckedTxSet
import com.x2f.demo.core.escrow.MoneroBase58
import com.x2f.demo.core.escrow.MoneroNativeBridge
import com.x2f.demo.core.escrow.NATIVE_ERR_BAD_ARGUMENT
import com.x2f.demo.core.escrow.NATIVE_ERR_BAD_MULTISIG
import com.x2f.demo.core.escrow.NATIVE_ERR_BAD_SAVED_SESSION
import com.x2f.demo.core.escrow.NATIVE_ERR_NOT_BUILT
import com.x2f.demo.core.escrow.NATIVE_ERR_NOT_READY
import com.x2f.demo.core.escrow.NATIVE_ERR_WALLET_NOT_OPEN
import com.x2f.demo.core.escrow.NativeCallResult
import com.x2f.demo.core.escrow.NativeLoadState
import java.nio.ByteBuffer
import java.security.MessageDigest

/**
 * A JVM stand-in for libx2f_monero.so contract v2 that models wallet2 (monero v0.18.5.1) multisig setup as the
 * C++ side drives it: no Monero cryptography, but the same message rounds, refusals and error codes.
 *  - prepare: "MultisigxV2R1" + base58(128 bytes), signer key at bytes 32..64 (multisig_kex_msg round 1), the
 *    signature bytes different on every call (as real wallet2's);
 *    refused once multisig (the C++ side refuses: wallet2 has replaced the spend key it derives from).
 *  - make: wallet2 make_multisig: round-1 messages only, duplicate signers refused, the own message skipped
 *    (so own + one peer makes a 2-of-2, as wallet2 would; the Kotlin session must refuse that first).
 *    Returns the round-2 message "MultisigxV2Rn" + base58(round | signer | digest).
 *  - exchange: kex_update: messages of exactly the expected round, from every other signer; own messages are
 *    ignored; refused once ready. Ready after multisig_setup_rounds_required = total - threshold + 2 rounds.
 *  - save/open: keys = SHA-256(password) | seed (the real keys are chacha20 under the password), cache = state.
 * [overrides] replaces the answer of a call by name ("prepare", "make", "exchange", "info", "address", "save",
 * "create", "open", "close") to script a misbehaving native library.
 */
class FakeWallet2Bridge(var state: NativeLoadState = NativeLoadState.Loaded) : MoneroNativeBridge {
    private class Wallet(
        val seed: ByteArray,
        val pwHash: ByteArray,
        var multisig: Boolean = false,
        var rounds: Int = 0,
        var threshold: Int = 0,
        var signers: List<String> = emptyList(),
    ) {
        val required: Int get() = signers.size - threshold + 2
        val ready: Boolean get() = multisig && rounds == required
    }

    private val wallets = HashMap<String, Wallet>()
    val calls = mutableListOf<String>()
    val overrides = HashMap<String, NativeCallResult>()

    /** One-shot answers per call name, used before [overrides] (scripts a sequence of answers). */
    val queued = HashMap<String, ArrayDeque<NativeCallResult>>()

    /** Seeds for the next created wallets (deterministic tests); random-ish by counter when empty. */
    val nextSeeds = ArrayDeque<ByteArray>()
    private var counter = 0
    private var prepares = 0

    /** Every password array the engine handed over (to check it was wiped after) and a copy taken at call time. */
    val passwordArgs = mutableListOf<ByteArray>()
    val passwordCopies = mutableListOf<ByteArray>()
    val openArgs = mutableListOf<ByteArray>()

    val openWallets: Set<String> get() = wallets.keys

    /** Runs right after a create/open succeeded natively (to cancel the caller at the worst moment). */
    var afterOpen: (() -> Unit)? = null

    /** Create/open succeed natively but answer a field the contract does not have. */
    var offContractOpenAnswer = false

    override fun loadState(): NativeLoadState = state

    private fun err(code: String, message: String = code) = NativeCallResult.Err(code, message)

    private fun ok(vararg fields: String) = NativeCallResult.Ok(fields.toList())

    private inline fun call(name: String, block: () -> NativeCallResult): NativeCallResult {
        calls += name
        return queued[name]?.removeFirstOrNull() ?: overrides[name] ?: block()
    }

    private inline fun withWallet(id: String, block: (Wallet) -> NativeCallResult): NativeCallResult =
        wallets[id]?.let(block) ?: err(NATIVE_ERR_WALLET_NOT_OPEN, "no wallet $id")

    override fun walletCreate(walletId: String, networkType: Int, password: ByteArray): NativeCallResult = call("create") {
        passwordArgs += password
        passwordCopies += password.copyOf()
        if (walletId.isEmpty() || networkType !in setOf(0, 2) || password.isEmpty() || walletId in wallets) return@call err(NATIVE_ERR_BAD_ARGUMENT)
        val seed = nextSeeds.removeFirstOrNull() ?: h("seed", (counter++).toString())
        wallets[walletId] = Wallet(seed, sha256(password))
        afterOpen?.invoke()
        if (offContractOpenAnswer) ok("extra") else ok()
    }

    override fun walletOpen(walletId: String, networkType: Int, password: ByteArray, keysData: ByteArray, cacheData: ByteArray): NativeCallResult = call("open") {
        passwordArgs += password
        passwordCopies += password.copyOf()
        openArgs += keysData
        openArgs += cacheData
        if (walletId.isEmpty() || networkType !in setOf(0, 2) || password.isEmpty() || walletId in wallets) return@call err(NATIVE_ERR_BAD_ARGUMENT)
        if (keysData.size != 64 || !keysData.copyOfRange(0, 32).contentEquals(sha256(password))) {
            return@call err(NATIVE_ERR_BAD_SAVED_SESSION, "failed to load keys from buffer")
        }
        val parts = String(cacheData, Charsets.UTF_8).split('|')
        if (parts.size != 5 || parts[0] != "fakecache") return@call err(NATIVE_ERR_BAD_SAVED_SESSION, "failed to deserialize cache")
        val w = Wallet(keysData.copyOfRange(32, 64), sha256(password))
        w.multisig = parts[1] == "1"
        w.rounds = parts[2].toIntOrNull() ?: return@call err(NATIVE_ERR_BAD_SAVED_SESSION)
        w.threshold = parts[3].toIntOrNull() ?: return@call err(NATIVE_ERR_BAD_SAVED_SESSION)
        w.signers = if (parts[4].isEmpty()) emptyList() else parts[4].split(',')
        wallets[walletId] = w
        afterOpen?.invoke()
        if (offContractOpenAnswer) ok("extra") else ok()
    }

    override fun walletSave(walletId: String): NativeCallResult = call("save") {
        withWallet(walletId) { w ->
            val cache = "fakecache|${if (w.multisig) 1 else 0}|${w.rounds}|${w.threshold}|${w.signers.joinToString(",")}"
            ok((w.pwHash + w.seed).hex(), cache.toByteArray(Charsets.UTF_8).hex())
        }
    }

    override fun walletClose(walletId: String): NativeCallResult = call("close") {
        if (wallets.remove(walletId) == null) err(NATIVE_ERR_WALLET_NOT_OPEN) else ok()
    }

    private fun signer(w: Wallet): String = h("signer", w.seed.hex()).hex()

    override fun prepareMultisig(tradeCode: String): NativeCallResult = call("prepare") {
        withWallet(tradeCode) { w ->
            if (w.multisig) return@withWallet err(NATIVE_ERR_BAD_MULTISIG, "This wallet is already multisig")
            // Like wallet2: the same signer key, but a fresh signature (and so other bytes) on every call.
            val n = (prepares++).toString()
            val body = h("priv", w.seed.hex()) + h("signer", w.seed.hex()) + h("sig1", w.seed.hex(), n) + h("sig2", w.seed.hex(), n)
            ok("MultisigxV2R1" + MoneroBase58.encode(body), signer(w))
        }
    }

    override fun makeMultisig(tradeCode: String, peerMultisigInfos: List<String>, threshold: Int): NativeCallResult = call("make") {
        withWallet(tradeCode) { w ->
            if (w.multisig) return@withWallet err(NATIVE_ERR_BAD_MULTISIG, "This wallet is already multisig")
            val own = signer(w)
            val seen = mutableListOf<String>()
            for (m in peerMultisigInfos) {
                val body = if (m.startsWith("MultisigxV2R1")) MoneroBase58.decode(m.removePrefix("MultisigxV2R1")) else null
                if (body == null || body.size != 128) return@withWallet err(NATIVE_ERR_BAD_MULTISIG, "invalid multisig kex round (should be '1')")
                val key = body.copyOfRange(32, 64).hex()
                if (key in seen) return@withWallet err(NATIVE_ERR_BAD_MULTISIG, "Duplicate signers not allowed")
                seen += key
            }
            val signers = (seen.filter { it != own } + own).sorted()
            if (signers.size < 2 || threshold < 1 || threshold > signers.size) return@withWallet err(NATIVE_ERR_BAD_MULTISIG, "bad threshold/signers")
            w.multisig = true
            w.threshold = threshold
            w.signers = signers
            w.rounds = 1
            ok(kexMessage(w, 2))
        }
    }

    private fun kexMessage(w: Wallet, round: Int): String {
        val body = byteArrayOf(round.toByte()) + h("signer", w.seed.hex()) + h("kex", w.seed.hex(), round.toString(), w.signers.joinToString(","))
        return "MultisigxV2Rn" + MoneroBase58.encode(body)
    }

    override fun exchangeMultisigKeys(walletId: String, peerKexMessages: List<String>): NativeCallResult = call("exchange") {
        withWallet(walletId) { w ->
            if (!w.multisig) return@withWallet err(NATIVE_ERR_BAD_MULTISIG, "The wallet is not multisig")
            if (w.ready) return@withWallet err(NATIVE_ERR_BAD_MULTISIG, "kex is already complete")
            val own = signer(w)
            val origins = mutableSetOf<String>()
            for (m in peerKexMessages) {
                val body = if (m.startsWith("MultisigxV2Rn")) MoneroBase58.decode(m.removePrefix("MultisigxV2Rn")) else null
                if (body == null || body.size != 65) return@withWallet err(NATIVE_ERR_BAD_MULTISIG, "bad kex message")
                if (body[0].toInt() != w.rounds + 1) return@withWallet err(NATIVE_ERR_BAD_MULTISIG, "Messages don't have the expected kex round number.")
                val origin = body.copyOfRange(1, 33).hex()
                if (origin !in w.signers) return@withWallet err(NATIVE_ERR_BAD_MULTISIG, "message from an unknown signer")
                if (origin != own) origins += origin
            }
            if (origins != w.signers.toSet() - own) return@withWallet err(NATIVE_ERR_BAD_MULTISIG, "not every other signer sent a message")
            w.rounds += 1
            ok(kexMessage(w, minOf(w.rounds + 1, w.required)))
        }
    }

    override fun multisigInfo(walletId: String): NativeCallResult = call("info") {
        withWallet(walletId) { w ->
            if (!w.multisig) ok("0", "0", "0", "0") else ok("1", if (w.ready) "1" else "0", w.threshold.toString(), w.signers.size.toString())
        }
    }

    override fun multisigAddress(walletId: String): NativeCallResult = call("address") {
        withWallet(walletId) { w ->
            if (!w.ready) return@withWallet err(NATIVE_ERR_NOT_READY)
            val s = w.signers.joinToString(",")
            ok(MoneroBase58.encode(byteArrayOf(18) + h("spend", s) + h("view", s) + h("check", s).copyOfRange(0, 4)))
        }
    }

    override fun describeMultisigTxSet(tradeCode: String, unsignedTxHex: String): NativeCallResult = err(NATIVE_ERR_NOT_BUILT)

    override fun signMultisigTxHex(tradeCode: String, escrowAddress: String, txSet: CheckedTxSet): NativeCallResult = err(NATIVE_ERR_NOT_BUILT)

    companion object {
        fun sha256(b: ByteArray): ByteArray = MessageDigest.getInstance("SHA-256").digest(b)

        fun h(vararg parts: String): ByteArray {
            val d = MessageDigest.getInstance("SHA-256")
            for (p in parts) {
                val b = p.toByteArray(Charsets.UTF_8)
                d.update(ByteBuffer.allocate(4).putInt(b.size).array())
                d.update(b)
            }
            return d.digest()
        }

        fun ByteArray.hex(): String = joinToString("") { "%02x".format(it.toInt() and 0xFF) }
    }
}
