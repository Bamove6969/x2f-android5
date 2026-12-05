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
import com.x2f.demo.core.escrow.NATIVE_ERR_BAD_MULTISIG_INFO
import com.x2f.demo.core.escrow.NATIVE_ERR_BAD_TX_SET
import com.x2f.demo.core.escrow.NATIVE_ERR_DAEMON_UNAVAILABLE
import com.x2f.demo.core.escrow.NATIVE_ERR_SIGN_REFUSED
import com.x2f.demo.core.escrow.NATIVE_ERR_TX_NOT_FOUND
import com.x2f.demo.core.escrow.NATIVE_ERR_TX_REJECTED
import com.x2f.demo.core.escrow.ReleaseMath
import java.math.BigInteger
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
        var connected: Boolean = false,
        /** The network code the wallet was created or opened with. */
        val net: Int = 0,
        var exports: Int = 0,
        val importedFrom: MutableSet<String> = mutableSetOf(),
        val signedSets: MutableSet<String> = mutableSetOf(),
        /** Txs this wallet broadcast (wallet2 commit_tx stores their tx key). */
        val submitted: MutableSet<String> = mutableSetOf(),
    ) {
        val required: Int get() = signers.size - threshold + 2
        val ready: Boolean get() = multisig && rounds == required
    }

    private val wallets = HashMap<String, Wallet>()
    val calls: MutableList<String> = java.util.Collections.synchronizedList(mutableListOf())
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

    /** The network code of every walletCreate, and the CA file of every walletConnect, in call order. */
    val createdNetworks = mutableListOf<Int>()
    val caFiles = mutableListOf<String?>()

    /** Runs right after a create/open succeeded natively (to cancel the caller at the worst moment). */
    @Volatile
    var afterOpen: (() -> Unit)? = null

    /** Create/open succeed natively but answer a field the contract does not have. */
    var offContractOpenAnswer = false

    /** Create/open succeed natively (the wallet is open) but answer this instead (an Err that did not decode, ...). */
    @Volatile
    var openAnswer: NativeCallResult? = null

    /**
     * Rewrites the answer of a per-tx read ("status", "spentBy", "checkTxKey"; txHash is "" for "outgoing") after
     * the fake computed it: scripts a wallet or daemon that disagrees about one tx only.
     */
    @Volatile
    var rewrite: ((name: String, txHash: String, answer: NativeCallResult) -> NativeCallResult)? = null

    private fun rewritten(name: String, txHash: String, answer: NativeCallResult): NativeCallResult = rewrite?.invoke(name, txHash, answer) ?: answer

    /** Opens with an empty cache (keys only). */
    @Volatile
    var keysOnlyOpens = 0

    /** Runs on the wallet thread at the start of every native call, with the call's name. */
    @Volatile
    var onCall: ((String) -> Unit)? = null

    override fun loadState(): NativeLoadState = state

    private fun err(code: String, message: String = code) = NativeCallResult.Err(code, message)

    private fun ok(vararg fields: String) = NativeCallResult.Ok(fields.toList())

    private inline fun call(name: String, block: () -> NativeCallResult): NativeCallResult {
        calls += name
        onCall?.invoke(name)
        return queued[name]?.removeFirstOrNull() ?: overrides[name] ?: block()
    }

    private inline fun withWallet(id: String, block: (Wallet) -> NativeCallResult): NativeCallResult =
        wallets[id]?.let(block) ?: err(NATIVE_ERR_WALLET_NOT_OPEN, "no wallet $id")

    override fun walletCreate(walletId: String, networkType: Int, password: ByteArray): NativeCallResult = call("create") {
        passwordArgs += password
        passwordCopies += password.copyOf()
        createdNetworks += networkType
        if (walletId.isEmpty() || networkType !in setOf(0, 2, 3) || password.isEmpty() || walletId in wallets) return@call err(NATIVE_ERR_BAD_ARGUMENT)
        val seed = nextSeeds.removeFirstOrNull() ?: h("seed", (counter++).toString())
        wallets[walletId] = Wallet(seed, sha256(password), net = networkType)
        afterOpen?.invoke()
        openAnswer ?: if (offContractOpenAnswer) ok("extra") else ok()
    }

    override fun walletOpen(walletId: String, networkType: Int, password: ByteArray, keysData: ByteArray, cacheData: ByteArray): NativeCallResult = call("open") {
        passwordArgs += password
        passwordCopies += password.copyOf()
        openArgs += keysData
        openArgs += cacheData
        if (walletId.isEmpty() || networkType !in setOf(0, 2) || password.isEmpty() || walletId in wallets) return@call err(NATIVE_ERR_BAD_ARGUMENT)
        if (keysData.size <= 64 || !keysData.copyOfRange(0, 32).contentEquals(sha256(password))) {
            return@call err(NATIVE_ERR_BAD_SAVED_SESSION, "failed to load keys from buffer")
        }
        // Like wallet2: the multisig keys live in the keys file, so a keys-only open (an empty cache: JNI v7, a
        // restored backup) is the same wallet, with no chain data and no nonce from before.
        val keyParts = String(keysData.copyOfRange(64, keysData.size), Charsets.UTF_8).split('|')
        if (keyParts.size != 5 || keyParts[0] != "fakekeys") return@call err(NATIVE_ERR_BAD_SAVED_SESSION, "failed to load keys from buffer")
        if (cacheData.isEmpty()) keysOnlyOpens++
        val parts = if (cacheData.isEmpty()) keyParts else String(cacheData, Charsets.UTF_8).split('|')
        if (cacheData.isNotEmpty() && (parts.size != 5 || parts[0] != "fakecache")) return@call err(NATIVE_ERR_BAD_SAVED_SESSION, "failed to deserialize cache")
        val w = Wallet(keysData.copyOfRange(32, 64), sha256(password), net = networkType)
        w.multisig = parts[1] == "1"
        w.rounds = parts[2].toIntOrNull() ?: return@call err(NATIVE_ERR_BAD_SAVED_SESSION)
        w.threshold = parts[3].toIntOrNull() ?: return@call err(NATIVE_ERR_BAD_SAVED_SESSION)
        w.signers = if (parts[4].isEmpty()) emptyList() else parts[4].split(',')
        wallets[walletId] = w
        afterOpen?.invoke()
        openAnswer ?: if (offContractOpenAnswer) ok("extra") else ok()
    }

    override fun walletSave(walletId: String): NativeCallResult = call("save") {
        withWallet(walletId) { w ->
            val state = "${if (w.multisig) 1 else 0}|${w.rounds}|${w.threshold}|${w.signers.joinToString(",")}"
            ok((w.pwHash + w.seed + "fakekeys|$state".toByteArray(Charsets.UTF_8)).hex(), "fakecache|$state".toByteArray(Charsets.UTF_8).hex())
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

    // ── contract v3: settlement over a tiny fake chain shared by every wallet of this bridge ───────────────────
    // A set is MAGIC + hex("set|escrow|builder|fee|inputSum|addr=amt,...|n"), a signed one MAGIC + hex("signed|" + set).
    // The fee comes off the bearers exactly as wallet2 subtracts it (wallet2PayOrder over the order given).

    /** What the fake daemon holds: per escrow address its balance, and every broadcast tx. */
    class Chain {
        val balances = HashMap<String, BigInteger>()
        var locked = false
        /** hash -> (escrow address it spent, in a block). */
        val txs = HashMap<String, Pair<String, Boolean>>()
        /** hash -> the raw set it was broadcast from (what it pays, its fee, its tx key). */
        val sets = HashMap<String, String>()
        var height = 100L
        var fee: BigInteger = BigInteger.valueOf(30_000_000L)
        fun mine() { for (k in txs.keys.toList()) txs[k] = txs[k]!!.first to true; height++ }
    }

    val chain = Chain()

    /** The daemon each wallet was connected to. */
    val daemons = mutableListOf<String>()

    private fun addressOf(w: Wallet): String {
        val s = w.signers.joinToString(",")
        return MoneroBase58.encode(byteArrayOf(18) + h("spend", s) + h("view", s) + h("check", s).copyOfRange(0, 4))
    }

    /** The escrow address of the first ready wallet (tests fund it). */
    fun escrowAddress(): String = addressOf(wallets.values.first { it.ready })

    private fun readyOr(id: String, block: (Wallet) -> NativeCallResult): NativeCallResult = withWallet(id) { w ->
        if (!w.ready) err(NATIVE_ERR_NOT_READY) else block(w)
    }

    private fun online(id: String, block: (Wallet) -> NativeCallResult): NativeCallResult = readyOr(id) { w ->
        if (!w.connected) err(NATIVE_ERR_DAEMON_UNAVAILABLE, "no daemon connected") else block(w)
    }

    private fun text(hex: String, magic: String): String? {
        if (!hex.startsWith(magic) || hex.length % 2 != 0) return null
        return runCatching { String(ByteArray((hex.length - magic.length) / 2) { i -> hex.substring(magic.length + 2 * i, magic.length + 2 * i + 2).toInt(16).toByte() }, Charsets.UTF_8) }.getOrNull()
    }

    private class FakeSet(val escrow: String, val builder: String, val fee: BigInteger, val inputSum: BigInteger, val dests: List<Pair<String, BigInteger>>, val raw: String)

    private fun parseSet(t: String?): FakeSet? {
        val p = t?.split('|') ?: return null
        if (p.size != 7 || p[0] != "set") return null
        val dests = p[5].split(',').map { d -> d.split('=').let { it[0] to (it.getOrNull(1)?.toBigIntegerOrNull() ?: return null) } }
        return FakeSet(p[1], p[2], p[3].toBigIntegerOrNull() ?: return null, p[4].toBigIntegerOrNull() ?: return null, dests, t)
    }

    private fun balanceOf(w: Wallet): BigInteger = chain.balances[addressOf(w)] ?: BigInteger.ZERO

    override fun walletConnect(walletId: String, daemonAddress: String, caFile: String?): NativeCallResult = call("connect") {
        withWallet(walletId) { w -> w.connected = true; daemons += daemonAddress; caFiles += caFile; ok() }
    }

    /**
     * The daemon's `get_info` network: `nettype`, `mainnet`, `testnet`, `stagenet`. Null (default): the connected
     * wallet's own network (0 mainnet, 2 stagenet, 3 regtest as monerod --regtest's `fakechain`).
     */
    @Volatile
    var daemonNetwork: List<String>? = null

    override fun walletDisconnect(walletId: String): NativeCallResult = call("disconnect") {
        withWallet(walletId) { w -> w.connected = false; ok() }
    }

    /** Whether [walletId]'s wallet is connected to a daemon now (null: no such wallet). */
    fun isConnected(walletId: String): Boolean? = wallets[walletId]?.connected

    override fun daemonInfo(walletId: String): NativeCallResult = call("daemonInfo") {
        withWallet(walletId) { w ->
            if (!w.connected) return@withWallet err(NATIVE_ERR_DAEMON_UNAVAILABLE, "no daemon connected")
            val f = daemonNetwork ?: when (w.net) {
                0 -> listOf("mainnet", "1", "0", "0")
                2 -> listOf("stagenet", "0", "0", "1")
                else -> listOf("fakechain", "0", "0", "0")
            }
            NativeCallResult.Ok(f)
        }
    }

    /** Runs inside the native refresh (on the wallet thread), e.g. to block it as a hung daemon would. */
    @Volatile
    var beforeRefresh: (() -> Unit)? = null

    override fun walletRefresh(walletId: String): NativeCallResult = call("refresh") { beforeRefresh?.invoke(); online(walletId) { ok() } }

    override fun walletBalance(walletId: String): NativeCallResult = call("balance") {
        readyOr(walletId) { w ->
            val b = balanceOf(w)
            ok(b.toString(), (if (chain.locked) BigInteger.ZERO else b).toString(), "1", chain.height.toString())
        }
    }

    override fun incomingTransfers(walletId: String): NativeCallResult = call("incoming") {
        readyOr(walletId) { w ->
            val funded = chain.balances.containsKey(addressOf(w))
            if (!funded) ok("0") else ok("1", h("fund", addressOf(w)).hex(), (chain.balances[addressOf(w)] ?: BigInteger.ZERO).max(BigInteger.ONE).toString(), "12", if (chain.locked) "0" else "1", "88")
        }
    }

    override fun exportMultisigInfo(walletId: String): NativeCallResult = call("export") {
        readyOr(walletId) { w -> ok(INFO_MAGIC + "info|${signer(w)}|${addressOf(w)}|${w.exports++}".toByteArray().hex()) }
    }

    override fun importMultisigInfos(walletId: String, infosHex: List<String>): NativeCallResult = call("import") {
        online(walletId) { w ->
            for (i in infosHex) {
                val p = text(i, INFO_MAGIC)?.split('|')
                if (p == null || p.size != 4 || p[0] != "info" || p[2] != addressOf(w) || p[1] !in w.signers) return@online err(NATIVE_ERR_BAD_MULTISIG_INFO, "Multisig info is for a different account")
                if (p[1] != signer(w)) w.importedFrom += p[1]
            }
            ok("1")
        }
    }

    override fun buildMultisigTx(walletId: String, addresses: List<String>, amounts: LongArray, subtractFeeFrom: IntArray): NativeCallResult = call("build") {
        online(walletId) { w ->
            if (w.importedFrom.isEmpty()) return@online err(NATIVE_ERR_BAD_TX_SET, "multisig import needed")
            val n = addresses.size
            val bearers = subtractFeeFrom.toSet()
            val inPay = ReleaseMath.wallet2PayOrder(n).filter { it in bearers }
            val k = BigInteger.valueOf(inPay.size.toLong())
            val rest = chain.fee.mod(k).toInt()
            val share = MutableList(n) { BigInteger.ZERO }
            inPay.forEachIndexed { j, i -> share[i] = chain.fee.divide(k) + (if (j < rest) BigInteger.ONE else BigInteger.ZERO) }
            val dests = addresses.indices.map { i -> addresses[i] to (BigInteger.valueOf(amounts[i]) - share[i]) }
            if (dests.any { it.second.signum() <= 0 }) return@online err("BUILD_REFUSED", "destination amount is zero")
            val set = "set|${addressOf(w)}|${signer(w)}|${chain.fee}|${balanceOf(w)}|${dests.joinToString(",") { "${it.first}=${it.second}" }}|${w.exports}"
            ok(SET_MAGIC + set.toByteArray().hex(), txKeyOf(set), chain.fee.toString())
        }
    }

    override fun describeMultisigTxSet(tradeCode: String, unsignedTxHex: String): NativeCallResult = call("describe") {
        readyOr(tradeCode) { w ->
            val set = parseSet(text(unsignedTxHex, SET_MAGIC)) ?: return@readyOr err(NATIVE_ERR_BAD_TX_SET, "the tx set does not decode")
            if (set.escrow != addressOf(w)) return@readyOr err(NATIVE_ERR_BAD_TX_SET, "not this wallet's")
            ok("1", set.fee.toString(), "0", "0", set.inputSum.toString(), *set.dests.flatMap { listOf(it.first, it.second.toString()) }.toTypedArray())
        }
    }

    override fun signMultisigTxHex(tradeCode: String, escrowAddress: String, txSet: CheckedTxSet): NativeCallResult = call("sign") {
        readyOr(tradeCode) { w ->
            val set = parseSet(text(txSet.unsignedTxHex, SET_MAGIC)) ?: return@readyOr err(NATIVE_ERR_BAD_TX_SET, "the tx set does not decode")
            // As the C++ side: decode again, and refuse unless it pays exactly what Kotlin checked.
            if (escrowAddress != addressOf(w) || set.escrow != escrowAddress) return@readyOr err(NATIVE_ERR_BAD_TX_SET, "this wallet is not that escrow's")
            val checked = txSet.destinations.map { it.address to BigInteger.valueOf(it.atomicAmount) }.sortedBy { it.first }
            if (set.dests.sortedBy { it.first } != checked) return@readyOr err(NATIVE_ERR_BAD_TX_SET, "the tx set does not pay exactly the checked payouts")
            if (set.builder !in w.importedFrom) return@readyOr err(NATIVE_ERR_SIGN_REFUSED, "need to export multisig")
            w.signedSets += set.raw
            ok(SET_MAGIC + "signed|${set.raw}".toByteArray().hex(), h("tx", set.raw).hex())
        }
    }

    override fun submitMultisigTxHex(walletId: String, signedTxHex: String): NativeCallResult = call("submit") {
        online(walletId) { _ ->
            val t = text(signedTxHex, SET_MAGIC)
            val set = if (t != null && t.startsWith("signed|")) parseSet(t.removePrefix("signed|")) else null
            if (set == null) return@online err(NATIVE_ERR_BAD_TX_SET, "not signed by enough signers")
            val hash = h("tx", set.raw).hex()
            if (hash in chain.txs) return@online ok(hash)
            if ((chain.balances[set.escrow] ?: BigInteger.ZERO) != set.inputSum) return@online err(NATIVE_ERR_TX_REJECTED, "double spend")
            chain.balances[set.escrow] = BigInteger.ZERO
            chain.txs[hash] = set.escrow to false
            chain.sets[hash] = set.raw
            wallets[walletId]?.submitted?.add(hash)
            ok(hash)
        }
    }

    override fun feeEstimate(walletId: String): NativeCallResult = call("fee") { online(walletId) { ok("20000", "80000", "10000") } }

    override fun txStatus(walletId: String, txHash: String): NativeCallResult = rewritten("status", txHash, txStatusNow(walletId, txHash))

    private fun txStatusNow(walletId: String, txHash: String): NativeCallResult = call("status") {
        online(walletId) {
            when (val t = chain.txs[txHash]) {
                null -> ok("none", "")
                else -> if (t.second) ok("block", chain.height.toString()) else ok("pool", "")
            }
        }
    }

    override fun spentBy(walletId: String, txHash: String): NativeCallResult = rewritten("spentBy", txHash, spentByNow(walletId, txHash))

    private fun spentByNow(walletId: String, txHash: String): NativeCallResult = call("spentBy") {
        readyOr(walletId) { w -> ok(if (chain.txs[txHash]?.let { it.first == addressOf(w) && it.second } == true) "1" else "0") }
    }

    // ── contract v4: tx-key proofs ─────────────────────────────────────────────────────────────────────────────
    // A tx's key is txKeyOf(its set): a reduced scalar (top nibble cleared). check_tx_key with another key "receives"
    // nothing, as wallet2's derivation finds no output; an unknown tx is TX_NOT_FOUND.

    override fun outgoingTransfers(walletId: String): NativeCallResult = rewritten("outgoing", "", outgoingNow(walletId))

    private fun outgoingNow(walletId: String): NativeCallResult = call("outgoing") {
        readyOr(walletId) { w ->
            val rows = chain.txs.filter { (h, t) -> t.first == addressOf(w) && (t.second || h in w.submitted) }.toSortedMap()
            val fields = mutableListOf(rows.size.toString())
            for ((h, t) in rows) {
                val set = parseSet(chain.sets[h])!!
                fields += listOf(h, if (t.second) chain.height.toString() else "", set.inputSum.toString(), set.fee.toString())
            }
            NativeCallResult.Ok(fields)
        }
    }

    override fun txKey(walletId: String, txHash: String): NativeCallResult = call("txKey") {
        readyOr(walletId) { w -> ok(if (txHash in w.submitted) txKeyOf(chain.sets[txHash]!!) else "") }
    }

    /** Every key / address list the session handed to checkTxKey. */
    val checkedKeys = mutableListOf<Pair<String, List<String>>>()

    override fun checkTxKey(walletId: String, txHash: String, txKeyHex: String, addresses: List<String>): NativeCallResult =
        rewritten("checkTxKey", txHash, checkTxKeyNow(walletId, txHash, txKeyHex, addresses))

    private fun checkTxKeyNow(walletId: String, txHash: String, txKeyHex: String, addresses: List<String>): NativeCallResult = call("checkTxKey") {
        checkedKeys += txKeyHex to addresses
        withWallet(walletId) { w ->
            if (!w.connected) return@withWallet err(NATIVE_ERR_DAEMON_UNAVAILABLE, "no daemon connected")
            val raw = chain.sets[txHash] ?: return@withWallet err(NATIVE_ERR_TX_NOT_FOUND, "the daemon does not have the tx")
            val set = parseSet(raw)!!
            val fits = txKeyHex == txKeyOf(raw)
            val received = addresses.map { a -> if (!fits) BigInteger.ZERO else set.dests.filter { it.first == a }.fold(BigInteger.ZERO) { x, d -> x + d.second } }
            NativeCallResult.Ok(listOf(if (chain.txs[txHash]!!.second) "0" else "1", set.fee.toString()) + received.map { it.toString() })
        }
    }

    companion object {
        /** The fake tx key of a set: 32 bytes, little-endian below 2^252, so a reduced scalar. */
        fun txKeyOf(set: String): String = h("txkey", set).also { it[31] = (it[31].toInt() and 0x0f).toByte() }.hex()

        val SET_MAGIC = "Monero multisig unsigned tx set\u0001".toByteArray().hex()
        val INFO_MAGIC = "Monero multisig export\u0001".toByteArray().hex()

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
