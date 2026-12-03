package com.x2f.demo.core.escrow

import com.x2f.demo.core.security.canonicalJson
import com.x2f.demo.core.security.requireJsonTextDepth
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import java.math.BigInteger
import java.nio.ByteBuffer
import java.nio.charset.CharacterCodingException
import java.nio.charset.CodingErrorAction
import java.security.MessageDigest
import java.util.Base64

// Stage-1 staging/test multisig session and chain. Debug source set only (like StagingEscrowWalletEngine):
// release builds cannot compile, reference or ship them.

/**
 * One staged escrow's FAKE chain, shared by the three wallets of a trade (tools/party-vectors' StagingLedger,
 * byte for byte): deposits, txs in the pool or in a block, the height, and switches a test flips (a daemon
 * that is down, a broadcast that is refused). Every wallet sees all of it: there are no key images. Its
 * JSON form ([toJson] / [restore]) is each golden-vector step's `chain` input.
 */
class StagingLedger {
    class Deposit(val txHash: String, val amount: BigInteger, var height: Long?)

    class Tx(
        val txHash: String,
        var status: TxStatus,
        var height: Long?,
        val inputs: List<String>,
        val outputs: List<Pair<String, BigInteger>>,
        val fee: BigInteger,
        val txKey: String,
        val signers: List<String>,
    )

    var height: Long = 100
    var down: Boolean = false
    var refuseSubmit: Boolean = false
    val deposits = ArrayList<Deposit>()
    val txs = ArrayList<Tx>()

    @Synchronized
    fun fund(amount: BigInteger, confirmed: Boolean = true) {
        deposits += Deposit(StagingMultisigSession.hh("x2f:staging:chain:deposit:v1", deposits.size.toString()), amount, if (confirmed) height else null)
    }

    /** [n] blocks: what is in the pool (deposits and txs) goes into the first. */
    @Synchronized
    fun mine(n: Int) {
        for (d in deposits) if (d.height == null) d.height = height + 1
        for (t in txs) if (t.status == TxStatus.POOL) {
            t.status = TxStatus.BLOCK
            t.height = height + 1
        }
        height += n
    }

    /** Another tx (not from these wallets) empties the escrow, in a block. */
    @Synchronized
    fun foreignSpend(to: String) {
        val u = unspent()
        val total = u.fold(BigInteger.ZERO) { s, d -> s + d.amount }
        txs += Tx(
            StagingMultisigSession.hh("x2f:staging:chain:foreign:v1", txs.size.toString()), TxStatus.BLOCK, height, u.map { it.txHash },
            listOf(to to total - StagingMultisigSession.STAGING_FEE), StagingMultisigSession.STAGING_FEE,
            StagingMultisigSession.hh("x2f:staging:chain:foreign-key:v1", txs.size.toString()), emptyList(),
        )
    }

    fun unspent(): List<Deposit> = deposits.filter { d -> txs.none { it.inputs.contains(d.txHash) } }

    fun unlocked(d: Deposit): Boolean = d.height != null && height - d.height!! >= UNLOCK_BLOCKS

    fun tx(h: String): Tx? = txs.firstOrNull { it.txHash == h }

    fun toJson(): JsonObject = JsonObject(
        mapOf(
            "height" to JsonPrimitive(height),
            "down" to JsonPrimitive(down),
            "refuseSubmit" to JsonPrimitive(refuseSubmit),
            "deposits" to JsonArray(deposits.map { JsonObject(mapOf("txHash" to JsonPrimitive(it.txHash), "amountAtomic" to JsonPrimitive(it.amount.toString()), "height" to (it.height?.let { h -> JsonPrimitive(h) } ?: JsonNull))) }),
            "txs" to JsonArray(
                txs.map { t ->
                    JsonObject(
                        mapOf(
                            "txHash" to JsonPrimitive(t.txHash),
                            "status" to JsonPrimitive(t.status.wire),
                            "height" to (t.height?.let { JsonPrimitive(it) } ?: JsonNull),
                            "inputs" to JsonArray(t.inputs.map { JsonPrimitive(it) }),
                            "outputs" to JsonArray(t.outputs.map { (a, x) -> JsonObject(mapOf("address" to JsonPrimitive(a), "amountAtomic" to JsonPrimitive(x.toString()))) }),
                            "feeAtomic" to JsonPrimitive(t.fee.toString()),
                            "txKey" to JsonPrimitive(t.txKey),
                            "signers" to JsonArray(t.signers.map { JsonPrimitive(it) }),
                        ),
                    )
                },
            ),
        ),
    )

    /** Replaces this ledger's content with [o] (a [toJson] form). */
    @Synchronized
    fun restore(o: JsonObject) {
        fun s(e: JsonElement?) = (e as JsonPrimitive).content
        fun n(e: JsonElement?) = if (e is JsonNull) null else (e as JsonPrimitive).content.toLong()
        height = s(o["height"]).toLong()
        down = s(o["down"]).toBooleanStrict()
        refuseSubmit = s(o["refuseSubmit"]).toBooleanStrict()
        deposits.clear()
        for (d in o["deposits"] as JsonArray) {
            val x = d as JsonObject
            deposits += Deposit(s(x["txHash"]), BigInteger(s(x["amountAtomic"])), n(x["height"]))
        }
        txs.clear()
        for (t in o["txs"] as JsonArray) {
            val x = t as JsonObject
            txs += Tx(
                s(x["txHash"]),
                TxStatus.entries.first { it.wire == s(x["status"]) },
                n(x["height"]),
                (x["inputs"] as JsonArray).map { s(it) },
                (x["outputs"] as JsonArray).map { val y = it as JsonObject; s(y["address"]) to BigInteger(s(y["amountAtomic"])) },
                BigInteger(s(x["feeAtomic"])),
                s(x["txKey"]),
                (x["signers"] as JsonArray).map { s(it) },
            )
        }
    }

    companion object {
        /** Blocks before a deposit is spendable (wallet2's 10-block unlock). */
        const val UNLOCK_BLOCKS = 10L
    }
}

/**
 * A FAKE, deterministic multisig wallet with wallet2's 2-of-3 flow and refusals, and NOTHING else: no Monero
 * keys, a [StagingLedger] for a chain. It is byte for byte the fake engine of tools/party-vectors (the web
 * party ran against it to make party-vectors.json). Setup:
 *  - signer key  = H("x2f:staging:msig:signer:v1", seed)
 *  - prepare     = "StagingMsigR1" + signer key                        (round 1, the same every time)
 *  - make        = "StagingMsigR2" + own key + H(kex, seed, "2", signers)  after checking two distinct
 *                  round-1 messages whose keys differ from the own one (`bad-multisig` otherwise)
 *  - exchange #1 = "StagingMsigR3" + own key + H(kex, seed, "3", signers, sorted peer messages), not ready
 *  - exchange #2 = ready; the address is "4" + base58 chars of H("x2f:staging:msig:address:v1", signers, i)
 * Settlement (wallet2's flow; refusals as the web's EscrowError codes):
 *  - exportState = own key + H("x2f:staging:msig:export:v1", seed, n)  for the n-th export (n is saved)
 *  - importState = peers' exports (128 hex, a peer signer's key): kept until the next import; else bad-spend-info
 *  - buildRelease sweeps every unspent, unlocked deposit to the payouts less their fee shares (fee
 *    [STAGING_FEE]); the set is hex(canonical JSON {v, builder, builderExport, cosignerExport, fee, inputs,
 *    outputs}); not-ready without exchanged info or unlocked coins, bad-payouts, build-failed for a fee bearer
 *    below its share (UNBUILDABLE)
 *  - checkRelease / signRelease refuse (payout-mismatch) a set not built on this wallet's LATEST export and an
 *    imported builder export (stale nonces), or not exactly the expected sweep (verify.ts checkTxSet)
 *  - submit puts the tx in the ledger's pool; tx hash and key are H(tx domains, the set's JSON)
 *  - save        = {v: 1, keys: base64(seed), cache: base64("<round>|<signers,>|<address>|<exports>|<imported,>")}
 * where H is SHA-256 over each part as a 4-byte big-endian length and its UTF-8 bytes.
 */
class StagingMultisigSession private constructor(
    private val seed: ByteArray,
    private val ledger: StagingLedger,
    private var round: Int,
    private var signers: List<String>,
    private var addr: String,
    private var exports: Int,
    private var imported: List<String>,
) : MultisigSession, MultisigChainProofs {
    constructor(seed: ByteArray, ledger: StagingLedger = StagingLedger()) : this(seed.copyOf(), ledger, 0, emptyList(), "", 0, emptyList()) {
        require(seed.size == SEED_BYTES) { "staging multisig: seed must be 32 bytes" }
    }

    private val seedHex: String = seed.toHex()

    private fun own(): String = hh(SIGNER_DOMAIN, seedHex)

    private fun bad(detail: String): Nothing = throw EscrowEngineException(EscrowEngineException.BAD_MULTISIG, detail)

    override suspend fun prepare(): String = R1 + own()

    override suspend fun make(peers: List<String>): String {
        if (round != 0) bad("already multisig")
        if (peers.size != 2) bad("expected 2 peers")
        val keys = peers.map { p -> if (p.startsWith(R1) && KEY.matches(p.substring(R1.length))) p.substring(R1.length) else bad("a peer setup message is not a round-1 kex message") }
        val all = listOf(own()) + keys
        if (all.toSet().size != 3) bad("two signers share a key")
        signers = all.sorted()
        round = 1
        return R2 + own() + hh(KEX_DOMAIN, seedHex, "2", signers.joinToString(","))
    }

    override suspend fun exchange(peers: List<String>): KexResult {
        if (round != 1 && round != 2) bad("not in a kex round")
        val prefix = if (round == 1) R2 else R3
        if (peers.size != 2) bad("expected 2 peers")
        val keys = peers.map { p ->
            if (p.startsWith(prefix) && p.length == prefix.length + 128 && HEX.matches(p.substring(prefix.length))) {
                p.substring(prefix.length, prefix.length + 64)
            } else {
                bad("a peer message is not of this round")
            }
        }
        val own = own()
        if (keys.any { it !in signers || it == own } || keys[0] == keys[1]) bad("a peer message names another signer")
        if (round == 1) {
            round = 2
            return KexResult(R3 + own + hh(KEX_DOMAIN, seedHex, "3", signers.joinToString(","), peers.sorted().joinToString(",")), ready = false)
        }
        round = 3
        addr = stagingAddress(signers)
        return KexResult("", ready = true)
    }

    override suspend fun address(): String {
        if (round != 3) throw EscrowEngineException(EscrowEngineException.NOT_READY)
        return addr
    }

    override suspend fun save(): SavedMultisigSession = SavedMultisigSession(
        v = 1,
        keys = Base64.getEncoder().encodeToString(seed),
        cache = Base64.getEncoder().encodeToString("$round|${signers.joinToString(",")}|$addr|$exports|${imported.joinToString(",")}".toByteArray(Charsets.UTF_8)),
    )

    // ── settlement ──────────────────────────────────────────────────────

    private fun ready3() {
        if (round != 3) throw EscrowEngineException(EscrowEngineException.NOT_READY, "not a finished multisig wallet")
    }

    private fun daemon() {
        if (ledger.down) throw EscrowEngineException(EscrowEngineException.DAEMON_UNAVAILABLE, "staging daemon down")
    }

    private fun ownExport(n: Int): String = own() + hh(EXPORT_DOMAIN, seedHex, n.toString())

    private fun mismatch(d: String): Nothing = throw EscrowEngineException(EscrowEngineException.PAYOUT_MISMATCH, d)

    private fun sum(l: List<StagingLedger.Deposit>): BigInteger = l.fold(BigInteger.ZERO) { s, d -> s + d.amount }

    override suspend fun sync(): EscrowBalance = synchronized(ledger) {
        daemon()
        if (round != 3) return EscrowBalance(BigInteger.ZERO, BigInteger.ZERO)
        val u = ledger.unspent()
        EscrowBalance(sum(u), sum(u.filter { ledger.unlocked(it) }))
    }

    override suspend fun incoming(): List<Incoming> = synchronized(ledger) {
        ledger.deposits.map { d -> Incoming(d.txHash, d.amount, if (d.height == null) 0 else ledger.height - d.height!!, ledger.unlocked(d), d.height) }
    }

    override suspend fun chainHeight(): Long = synchronized(ledger) { ledger.height }

    override suspend fun outgoing(): List<Outgoing> = synchronized(ledger) {
        ledger.txs.map { t -> Outgoing(t.txHash, t.height, t.outputs.fold(BigInteger.ZERO) { s, o -> s + o.second } + t.fee, t.fee) }
    }

    override suspend fun exportState(): String {
        ready3()
        exports += 1
        return ownExport(exports)
    }

    override suspend fun importState(peers: List<String>) {
        ready3()
        val own = own()
        if (peers.isEmpty() || peers.size > 2) throw EscrowEngineException(EscrowEngineException.BAD_SPEND_INFO, "expected 1 or 2 peer infos")
        val keys = peers.map { p -> if (HEX128.matches(p)) p.substring(0, 64) else "" }
        if (keys.any { it !in signers || it == own } || keys.toSet().size != keys.size) {
            throw EscrowEngineException(EscrowEngineException.BAD_SPEND_INFO, "not multisig info of this wallet's peers")
        }
        imported = peers.toList()
    }

    override suspend fun buildRelease(payouts: List<Payout>): BuiltRelease = synchronized(ledger) {
        ready3()
        ReleaseMath.checkPayouts(payouts)
        daemon()
        if (exports == 0 || imported.isEmpty()) throw EscrowEngineException(EscrowEngineException.NOT_READY, "no multisig info exchanged")
        val u = ledger.unspent()
        if (u.isEmpty() || u.any { !ledger.unlocked(it) }) throw EscrowEngineException(EscrowEngineException.NOT_READY, "nothing unlocked to sweep")
        if (ReleaseMath.sumPayouts(payouts) != sum(u)) throw EscrowEngineException(EscrowEngineException.BAD_PAYOUTS, "payouts do not sweep the escrow")
        val shares = ReleaseMath.networkFeeShares(STAGING_FEE, ReleaseMath.feeBearers(payouts))
        if (payouts.indices.any { i -> shares[i].signum() > 0 && payouts[i].amountAtomic <= shares[i] }) {
            throw EscrowEngineException(EscrowEngineException.BUILD_FAILED, "destination amount is zero")
        }
        val set = JsonObject(
            mapOf(
                "v" to JsonPrimitive(1),
                "builder" to JsonPrimitive(own()),
                "builderExport" to JsonPrimitive(ownExport(exports)),
                "cosignerExport" to JsonPrimitive(imported[0]),
                "fee" to JsonPrimitive(STAGING_FEE.toString()),
                "inputs" to JsonArray(u.map { JsonPrimitive(it.txHash) }),
                "outputs" to JsonArray(payouts.indices.map { i -> JsonObject(mapOf("address" to JsonPrimitive(payouts[i].address), "amountAtomic" to JsonPrimitive((payouts[i].amountAtomic - shares[i]).toString()))) }),
            ),
        )
        val text = canonicalJson(set)
        BuiltRelease(utf8Hex(text), payouts, hh(TX_KEY_DOMAIN, text), STAGING_FEE)
    }

    override suspend fun checkRelease(txSet: String, expected: List<Payout>, maxFee: BigInteger?): BigInteger = synchronized(ledger) {
        ready3()
        val s = hexUtf8(txSet)?.let { decodeSet(it) } ?: mismatch("not a staging tx set")
        if (exports == 0 || s.cosignerExport != ownExport(exports)) mismatch("not built on this wallet's latest multisig info")
        if (s.builderExport !in imported || s.builder == own() || s.builder !in signers) mismatch("not built by the peer whose info was imported")
        val bound = if (maxFee != null) {
            maxFee
        } else {
            daemon()
            STAGING_FEE_BOUND
        }
        val u = ledger.unspent()
        val balance = sum(u)
        if (s.inputs.size != u.size || !u.all { it.txHash in s.inputs }) mismatch("inputs are not the escrow")
        val destinations = s.outputs.map { (a, x) -> Payout(a, x) }
        ReleaseMath.checkTxSet(
            listOf(ReleaseMath.DescribedTx(s.fee, BigInteger.ZERO, BigInteger.ZERO, balance, ReleaseMath.sumPayouts(destinations), destinations)),
            expected,
            balance,
            bound,
        )
        bound
    }

    override suspend fun signRelease(txSet: String, expected: List<Payout>, maxFee: BigInteger?): SignedRelease {
        checkRelease(txSet, expected, maxFee)
        val text = hexUtf8(txSet)!!
        val set = Json.parseToJsonElement(text)
        return SignedRelease(utf8Hex(canonicalJson(JsonObject(mapOf("set" to set, "cosigner" to JsonPrimitive(own()))))), hh(TX_HASH_DOMAIN, text))
    }

    override suspend fun submit(signedHex: String): String = synchronized(ledger) {
        daemon()
        val text = hexUtf8(signedHex)
        val o = text?.let { t -> runCatching { requireJsonTextDepth(t); Json.parseToJsonElement(t) }.getOrNull() } as? JsonObject
        val setObj = o?.get("set") as? JsonObject
        val setText = setObj?.let { runCatching { canonicalJson(it) }.getOrNull() }
        val s = setText?.let { decodeSet(it) }
        val cosigner = (o?.get("cosigner") as? JsonPrimitive)?.takeIf { it.isString }?.content
        if (o == null || s == null || setText == null || cosigner == null || !KEY.matches(cosigner) || canonicalJson(o) != text) throw IllegalStateException("staging daemon: not a signed tx")
        if (ledger.refuseSubmit) throw IllegalStateException("staging daemon: broadcast refused")
        val txHash = hh(TX_HASH_DOMAIN, setText)
        if (ledger.tx(txHash) != null) throw IllegalStateException("staging daemon: tx already known")
        if (s.inputs.any { i -> ledger.unspent().none { it.txHash == i } }) throw IllegalStateException("staging daemon: double spend")
        ledger.txs += StagingLedger.Tx(txHash, TxStatus.POOL, null, s.inputs, s.outputs, s.fee, hh(TX_KEY_DOMAIN, setText), listOf(s.builder, cosigner))
        txHash
    }

    override suspend fun txStatus(txHash: String): TxStatus = synchronized(ledger) {
        daemon()
        ledger.tx(txHash)?.status ?: TxStatus.NONE
    }

    override suspend fun txSeen(txHash: String): Boolean = synchronized(ledger) {
        daemon()
        ledger.tx(txHash)?.status == TxStatus.BLOCK
    }

    override suspend fun spentBy(txHash: String): Boolean = synchronized(ledger) {
        val t = ledger.tx(txHash)
        t != null && t.status == TxStatus.BLOCK && t.inputs.isNotEmpty() && t.inputs.all { i -> ledger.deposits.any { it.txHash == i } }
    }

    override suspend fun txHeight(txHash: String): Long? = synchronized(ledger) {
        daemon()
        val t = ledger.tx(txHash)
        if (t?.status == TxStatus.BLOCK) t.height else null
    }

    override suspend fun txKey(txHash: String): String? = synchronized(ledger) {
        val t = ledger.tx(txHash)
        if (t != null && own() in t.signers) t.txKey else null
    }

    private fun received(t: StagingLedger.Tx, addresses: List<String>): List<BigInteger> =
        addresses.map { a -> t.outputs.filter { it.first == a }.fold(BigInteger.ZERO) { s, o -> s + o.second } }

    override suspend fun txKeyPays(txHash: String, txKey: String, addresses: List<String>, knownFeeAtomic: BigInteger?): TxKeyPaysResult = synchronized(ledger) {
        if (ledger.down) return TxKeyPaysUnavailable
        val t = ledger.tx(txHash)
        if (t == null || t.txKey != txKey) return TxKeyPaysNone
        TxKeyPaysFound(TxKeyPayment(t.status == TxStatus.POOL, received(t, addresses), knownFeeAtomic ?: t.fee))
    }

    override suspend fun proveTx(txHash: String, txKey: String, addresses: List<String>): TxProof? = synchronized(ledger) {
        daemon()
        val t = ledger.tx(txHash)
        if (t == null || t.txKey != txKey) return null
        TxProof(t.status == TxStatus.BLOCK, t.fee, received(t, addresses), t.inputs.isNotEmpty() && t.inputs.all { i -> ledger.deposits.any { it.txHash == i } })
    }

    override fun toString(): String = "StagingMultisigSession(round=$round)"

    /** A decoded staging tx set. */
    private class StagingSet(
        val builder: String,
        val builderExport: String,
        val cosignerExport: String,
        val fee: BigInteger,
        val inputs: List<String>,
        val outputs: List<Pair<String, BigInteger>>,
    )

    companion object {
        const val SEED_BYTES = 32

        /** Every staging tx's network fee: odd and not a multiple of 3, so fee shares carry a remainder. */
        val STAGING_FEE: BigInteger = BigInteger.valueOf(7_000_001L)

        /** The co-signer's fee bound when it has none saved (stands in for the daemon's estimate): FEE_BOUND_FLOOR. */
        val STAGING_FEE_BOUND: BigInteger = BigInteger.valueOf(200_000_000L)

        private const val R1 = "StagingMsigR1"
        private const val R2 = "StagingMsigR2"
        private const val R3 = "StagingMsigR3"
        private const val SIGNER_DOMAIN = "x2f:staging:msig:signer:v1"
        private const val KEX_DOMAIN = "x2f:staging:msig:kex:v1"
        private const val ADDRESS_DOMAIN = "x2f:staging:msig:address:v1"
        private const val EXPORT_DOMAIN = "x2f:staging:msig:export:v1"
        private const val TX_KEY_DOMAIN = "x2f:staging:tx:key:v1"
        private const val TX_HASH_DOMAIN = "x2f:staging:tx:hash:v1"
        private const val ALPHABET = "123456789ABCDEFGHJKLMNPQRSTUVWXYZabcdefghijkmnopqrstuvwxyz"
        private const val ADDRESS_LEN = 95
        private val KEY = Regex("^[0-9a-f]{64}$")
        private val HEX = Regex("^[0-9a-f]+$")
        private val HEX128 = Regex("^[0-9a-f]{128}$")
        private val DEC = Regex("^(?:0|[1-9][0-9]{0,30})$")
        private val B64_32 = Regex("^[A-Za-z0-9+/]{43}=$")
        private val ROUND = Regex("^[0-3]$")
        private val EXPORTS = Regex("^(?:0|[1-9][0-9]{0,5})$")
        private val HEX_BYTES = Regex("^(?:[0-9a-f]{2})+$")

        /** engine.ts `resume`: `bad-saved-session` for anything [save] cannot write. */
        fun resume(saved: SavedMultisigSession, ledger: StagingLedger = StagingLedger()): StagingMultisigSession {
            fun bad(): Nothing = throw EscrowEngineException(EscrowEngineException.BAD_SAVED_SESSION)
            if (saved.v != 1 || !B64_32.matches(saved.keys)) bad()
            val seed = runCatching { Base64.getDecoder().decode(saved.keys) }.getOrNull()?.takeIf { it.size == SEED_BYTES } ?: bad()
            val text = runCatching { String(Base64.getDecoder().decode(saved.cache), Charsets.UTF_8) }.getOrNull() ?: bad()
            val parts = text.split('|')
            if (parts.size != 5 || !ROUND.matches(parts[0]) || !EXPORTS.matches(parts[3])) bad()
            val round = parts[0].toInt()
            val signers = if (parts[1].isEmpty()) emptyList() else parts[1].split(',')
            val addr = parts[2]
            val exports = parts[3].toInt()
            val imported = if (parts[4].isEmpty()) emptyList() else parts[4].split(',')
            if (signers.any { !KEY.matches(it) } || (round == 0) != signers.isEmpty() || (round > 0 && signers.size != 3)) bad()
            if (if (round == 3) addr != stagingAddress(signers) else addr != "") bad()
            if (imported.any { !HEX128.matches(it) } || imported.size > 2 || (round != 3 && (exports != 0 || imported.isNotEmpty()))) bad()
            return StagingMultisigSession(seed, ledger, round, signers, addr, exports, imported)
        }

        internal fun stagingAddress(signers: List<String>): String {
            val out = StringBuilder("4")
            var counter = 0
            while (out.length < ADDRESS_LEN) {
                for (b in h(ADDRESS_DOMAIN, signers[0], signers[1], signers[2], counter.toString())) {
                    if (out.length >= ADDRESS_LEN) break
                    out.append(ALPHABET[(b.toInt() and 0xFF) % 58])
                }
                counter++
            }
            return out.toString()
        }

        private fun utf8Hex(s: String): String = s.toByteArray(Charsets.UTF_8).toHex()

        /** Strict: hex of well-formed UTF-8 only (malformed bytes are refused, never replaced). */
        private fun hexUtf8(h: String): String? {
            if (h.length > 200_000 || !HEX_BYTES.matches(h)) return null
            val bytes = ByteArray(h.length / 2) { i -> h.substring(2 * i, 2 * i + 2).toInt(16).toByte() }
            return try {
                Charsets.UTF_8.newDecoder().onMalformedInput(CodingErrorAction.REPORT).onUnmappableCharacter(CodingErrorAction.REPORT).decode(ByteBuffer.wrap(bytes)).toString()
            } catch (_: CharacterCodingException) {
                null
            }
        }

        /** A staging tx set's JSON text, or null for anything buildRelease cannot write. */
        private fun decodeSet(text: String): StagingSet? {
            val o = try {
                requireJsonTextDepth(text)
                Json.parseToJsonElement(text)
            } catch (_: IllegalArgumentException) { // SerializationException included
                return null
            } as? JsonObject ?: return null
            fun str(e: JsonElement?): String? = (e as? JsonPrimitive)?.takeIf { it.isString }?.content
            if (o.keys != setOf("v", "builder", "builderExport", "cosignerExport", "fee", "inputs", "outputs")) return null
            val v = o["v"] as? JsonPrimitive
            if (v == null || v.isString || v.content.toDoubleOrNull() != 1.0) return null
            val builder = str(o["builder"])?.takeIf { KEY.matches(it) } ?: return null
            val builderExport = str(o["builderExport"])?.takeIf { HEX128.matches(it) } ?: return null
            val cosignerExport = str(o["cosignerExport"])?.takeIf { HEX128.matches(it) } ?: return null
            val fee = str(o["fee"])?.takeIf { DEC.matches(it) } ?: return null
            val inputs = (o["inputs"] as? JsonArray)?.map { str(it)?.takeIf { x -> KEY.matches(x) } ?: return null } ?: return null
            if (inputs.isEmpty() || inputs.size > 16) return null
            val outputsArr = o["outputs"] as? JsonArray ?: return null
            if (outputsArr.isEmpty() || outputsArr.size > 16) return null
            val outputs = outputsArr.map { x ->
                val out = x as? JsonObject ?: return null
                if (out.keys != setOf("address", "amountAtomic")) return null
                val address = str(out["address"])?.takeIf { it.isNotEmpty() && it.length <= 256 } ?: return null
                val amount = str(out["amountAtomic"])?.takeIf { DEC.matches(it) } ?: return null
                address to BigInteger(amount)
            }
            if (canonicalJson(o) != text) return null
            return StagingSet(builder, builderExport, cosignerExport, BigInteger(fee), inputs, outputs)
        }

        private fun h(vararg parts: String): ByteArray {
            val d = MessageDigest.getInstance("SHA-256")
            for (p in parts) {
                val b = p.toByteArray(Charsets.UTF_8)
                d.update(ByteBuffer.allocate(Int.SIZE_BYTES).putInt(b.size).array())
                d.update(b)
            }
            return d.digest()
        }

        internal fun hh(vararg parts: String): String = h(*parts).toHex()

        private fun ByteArray.toHex(): String = joinToString("") { "%02x".format(it.toInt() and 0xFF) }
    }
}
