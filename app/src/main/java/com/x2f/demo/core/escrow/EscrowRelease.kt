package com.x2f.demo.core.escrow

import com.x2f.demo.core.crypto.ChatRole
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import java.math.BigInteger

/*
 * What a release pays and how its fee is split, ported from Bamove6969/X2F origin/main:
 *  - packages/escrow/src/engine.ts   Payout, Incoming, Outgoing, TxStatus, UNBUILDABLE
 *  - packages/escrow/src/party.ts    Outcome, outcomeDigest / releaseTag, Funds, MAX_LATER_RELEASES
 *  - packages/escrow/src/verify.ts   checkPayouts, feeBearers, sumPayouts, checkTxSet
 *  - packages/core/src/fees.ts       MAX_NETWORK_FEE, wallet2PayOrder, feeSplitLayout, networkFeeShares
 * Amounts are BigInteger piconero (the web's bigint): exact, never wrapped.
 */

/** engine.ts `Payout`: one output of a release. [bearsNetworkFee] marks the outputs the network fee comes off. */
data class Payout(val address: String, val amountAtomic: BigInteger, val bearsNetworkFee: Boolean = false) {
    override fun toString(): String = "Payout(address=…${address.takeLast(6)}, amountAtomic=$amountAtomic, bearsNetworkFee=$bearsNetworkFee)"
}

/**
 * party.ts `Outcome` (kind 'release'): who builds, who co-signs, what the tx pays; [after] (64 lower-case
 * hex) only for a later release, which the moderator builds after the tx that last emptied the escrow.
 */
data class Outcome(val to: List<Payout>, val builder: ChatRole, val cosigner: ChatRole, val after: String? = null) {
    /** party.ts outcomeDigest: digestOf('outcome', {builder, cosigner, to: [{address, amount, bearsFee?}], after?}). */
    fun digest(): String = PartySchema.digestOf(
        "outcome",
        JsonObject(
            buildMap {
                put("builder", JsonPrimitive(builder.wire))
                put("cosigner", JsonPrimitive(cosigner.wire))
                put(
                    "to",
                    JsonArray(
                        to.map { p ->
                            JsonObject(
                                buildMap {
                                    put("address", JsonPrimitive(p.address))
                                    put("amount", JsonPrimitive(p.amountAtomic.toString()))
                                    if (p.bearsNetworkFee) put("bearsFee", JsonPrimitive("1"))
                                },
                            )
                        },
                    ),
                )
                if (after != null) put("after", JsonPrimitive(after))
            },
        ),
    )

    /** party.ts `releaseTag`: the first 16 hex of [digest], carried by every release message key. */
    fun tag(): String = digest().substring(0, 16)
}

/** engine.ts `TxStatus`. */
enum class TxStatus(val wire: String) { NONE("none"), POOL("pool"), BLOCK("block") }

/** engine.ts `Incoming`: one tx paying the escrow, as the escrow's own wallet sees it. */
data class Incoming(val txHash: String, val amountAtomic: BigInteger, val confirmations: Long, val unlocked: Boolean, val height: Long?)

/** engine.ts `Outgoing`: a tx this wallet records as spending the escrow. */
data class Outgoing(val txHash: String, val height: Long?, val spentAtomic: BigInteger, val feeAtomic: BigInteger? = null)

/** engine.ts sync(): the escrow's balance and the unlocked part of it. */
data class EscrowBalance(val balance: BigInteger, val unlocked: BigInteger)

/** engine.ts buildRelease(): the set, and (when the engine gives them) the tx's secret key and network fee. */
data class BuiltRelease(val txSet: String, val payouts: List<Payout>, val txKey: String? = null, val feeAtomic: BigInteger? = null) {
    override fun toString(): String = "BuiltRelease(payouts=${payouts.size})"
}

/** engine.ts signRelease(). */
data class SignedRelease(val signedHex: String, val txHash: String) {
    override fun toString(): String = "SignedRelease(txHash=$txHash)"
}

/** engine.ts txKeyPays(): what each address received, whether the tx is still in the pool, its fee. */
data class TxKeyPayment(val inPool: Boolean, val received: List<BigInteger>, val feeAtomic: BigInteger)

/** engine.ts proveTx(). */
data class TxProof(val inBlock: Boolean, val feeAtomic: BigInteger, val received: List<BigInteger>, val spendsEscrow: Boolean)

/** party.ts `Funds` (PartyHandle.funds): moderator-only fields are null for a trader. */
data class Funds(
    val balance: BigInteger,
    val unlocked: BigInteger,
    val incoming: List<Incoming>,
    val chainHeight: Long? = null,
    val outgoing: List<Outgoing>? = null,
    val spendClaims: List<ChatRole>? = null,
    val ownTxs: List<String>? = null,
    val spendProofs: List<SpendProof>? = null,
)

/** party.ts Funds.spendProofs: a trade party's imported spend.info: its tx and the tx key it sent ('' when none). */
data class SpendProof(val from: ChatRole, val txHash: String, val txKey: String)

/** party.ts currentRelease(). */
data class CurrentRelease(val tag: String, val counterpart: ChatRole, val committed: Boolean)

object ReleaseMath {
    /** fees.ts MAX_NETWORK_FEE: the highest network fee a co-signer accepts (0.01 XMR). */
    val MAX_NETWORK_FEE: BigInteger = BigInteger.valueOf(10_000_000_000L)

    /** party.ts MAX_LATER_RELEASES. */
    const val MAX_LATER_RELEASES = 10

    /** party.ts SPEND_INFO_MAX_HEX. */
    const val SPEND_INFO_MAX_HEX = 60_000

    /** party.ts SPEND_IMPORT_RETRY_MS. */
    const val SPEND_IMPORT_RETRY_MS = 30_000L

    /** engine.ts UNBUILDABLE: wallet2's refusal of a fee bearer that cannot bear its share. */
    val UNBUILDABLE = Regex("destination amount is zero", RegexOption.IGNORE_CASE)

    val TX_HASH = Regex("^[0-9a-f]{64}$")

    /** party.ts TX_KEY: a tx secret key with up to 16 additional keys. */
    val TX_KEY = Regex("^(?:[0-9a-f]{64}){1,17}$")

    /** ed25519 group order l = 2^252 + 27742317777372353535851937790883648493 (monero.ts GROUP_ORDER). */
    private val GROUP_ORDER: BigInteger = BigInteger.ONE.shiftLeft(252) + BigInteger("27742317777372353535851937790883648493")

    /** monero.ts isScalar(): 64 lower-case hex chars of a little-endian scalar that is reduced (< l) and non-zero. */
    fun isScalar(hex: String): Boolean {
        if (!TX_HASH.matches(hex)) return false
        val le = ByteArray(32) { i -> hex.substring(2 * i, 2 * i + 2).toInt(16).toByte() }
        val v = BigInteger(1, le.reversedArray())
        return v.signum() != 0 && v < GROUP_ORDER
    }

    /**
     * monero.ts isTxKey(): a [TX_KEY] whose every 32-byte chunk is a reduced, non-zero scalar. wallet2's
     * generate_key_derivation asserts a reduced key, so nothing else ever reaches a tx-key check.
     */
    fun isTxKey(hex: String): Boolean = TX_KEY.matches(hex) && hex.chunked(64).all(::isScalar)

    /** fees.ts wallet2PayOrder. */
    fun wallet2PayOrder(n: Int): List<Int> {
        val left = MutableList(n) { it }
        val order = ArrayList<Int>()
        while (left.isNotEmpty()) {
            order += left[0]
            val last = left.removeAt(left.size - 1)
            if (left.isNotEmpty()) left[0] = last
        }
        return order
    }

    /** fees.ts feeSplitLayout; IllegalArgumentException where the web throws RangeError. */
    fun feeSplitLayout(bearers: List<Boolean>): Pair<List<Int>, List<Int>> {
        val n = bearers.size
        require(n in 1..6 && bearers.any { it }) { "bad fee bearers" }
        val pay = wallet2PayOrder(n)
        val lowest = bearers.indexOf(true)
        var fallback: Pair<List<Int>, List<Int>>? = null
        for (order in permutations((0 until n).toList())) {
            val passed = order.indices.filter { k -> bearers[order[k]] }
            val paid = pay.indices.filter { pos -> bearers[order[pay[pos]]] }
            if (passed != paid) continue
            val layout = order to passed
            if (order[pay[paid[0]]] == lowest) return layout
            if (fallback == null) fallback = layout
        }
        return fallback ?: throw IllegalArgumentException("no wallet2 layout")
    }

    private fun permutations(rest: List<Int>): List<List<Int>> =
        if (rest.isEmpty()) listOf(emptyList()) else rest.flatMap { x -> permutations(rest.filter { it != x }).map { listOf(x) + it } }

    /** fees.ts networkFeeShares: each payout's share of [fee], exactly as wallet2 subtracts it. */
    fun networkFeeShares(fee: BigInteger, bearers: List<Boolean>): List<BigInteger> {
        require(fee.signum() >= 0) { "fee must not be negative" }
        val (order, subtractFrom) = feeSplitLayout(bearers)
        val pay = wallet2PayOrder(bearers.size)
        val passed = subtractFrom.toSet()
        val inPayOrder = pay.filter { it in passed }.map { order[it] }
        val n = BigInteger.valueOf(inPayOrder.size.toLong())
        val rest = fee.mod(n).toInt()
        val shares = MutableList(bearers.size) { BigInteger.ZERO }
        inPayOrder.forEachIndexed { j, orig -> shares[orig] = fee.divide(n) + (if (j < rest) BigInteger.ONE else BigInteger.ZERO) }
        return shares
    }

    /** verify.ts feeBearers: the marked payouts, or payout 0 alone when none is marked. */
    fun feeBearers(payouts: List<Payout>): List<Boolean> {
        val marked = payouts.map { it.bearsNetworkFee }
        return if (marked.any { it }) marked else payouts.indices.map { it == 0 }
    }

    fun sumPayouts(payouts: List<Payout>): BigInteger = payouts.fold(BigInteger.ZERO) { s, p -> s + p.amountAtomic }

    /** verify.ts checkPayouts: non-empty, positive amounts, distinct non-empty addresses (`bad-payouts`). */
    fun checkPayouts(payouts: List<Payout>) {
        fun bad(d: String): Nothing = throw EscrowEngineException(EscrowEngineException.BAD_PAYOUTS, d)
        if (payouts.isEmpty()) bad("no payouts")
        val seen = HashSet<String>()
        for (p in payouts) {
            if (p.address.isEmpty()) bad("missing address")
            if (p.amountAtomic.signum() <= 0) bad("amount must be positive")
            if (!seen.add(p.address)) bad("duplicate address")
        }
    }

    /** verify.ts FEE_ESTIMATE_MULTIPLIER: how many times the normal-priority fee for the tx's weight a co-signer accepts. */
    val FEE_ESTIMATE_MULTIPLIER: BigInteger = BigInteger.valueOf(4)

    /** verify.ts FEE_BOUND_FLOOR (0.0002 XMR): the least the fee bound ever is. */
    val FEE_BOUND_FLOOR: BigInteger = BigInteger.valueOf(200_000_000L)

    /** verify.ts MAX_QUANTIZATION_MASK: the largest quantization mask taken from the daemon. */
    val MAX_QUANTIZATION_MASK: BigInteger = BigInteger.valueOf(100_000_000L)

    private const val RING_SIZE = 16

    /** verify.ts `FeeEstimate`: the normal-priority fee per byte and the rounding mask (already capped). */
    data class FeeEstimate(val perByteNormal: BigInteger, val quantizationMask: BigInteger)

    /**
     * verify.ts parseFeeEstimate over monerod's get_fee_estimate fields: [low] (`fee`), [normal] (`fees[1]`, null when
     * absent: 4 x low), [mask] (null or not positive: 1). `daemon-unavailable` unless low (and a given normal) is positive.
     */
    fun feeEstimate(low: BigInteger?, normal: BigInteger?, mask: BigInteger?): FeeEstimate {
        if (low == null || low.signum() <= 0) throw EscrowEngineException(EscrowEngineException.DAEMON_UNAVAILABLE, "fee estimate: malformed answer")
        val n = normal ?: (BigInteger.valueOf(4) * low)
        if (n.signum() <= 0) throw EscrowEngineException(EscrowEngineException.DAEMON_UNAVAILABLE, "fee estimate: malformed answer")
        val m = mask?.takeIf { it.signum() > 0 } ?: BigInteger.ONE
        return FeeEstimate(n, m.min(MAX_QUANTIZATION_MASK))
    }

    /** verify.ts estimateTxWeight: wallet2's weight estimate for a CLSAG + BP+ tx with view tags (v0.18). */
    fun estimateTxWeight(inputs: Int, outputs: Int): BigInteger {
        if (inputs < 1 || outputs < 1 || inputs > 1000 || outputs > 16) {
            throw EscrowEngineException(EscrowEngineException.PAYOUT_MISMATCH, "no fee bound for this tx shape")
        }
        val extra = 1 + 32 + 2 + 32 * outputs + 11
        var log = 0
        while (1 shl log < outputs) log++
        var size = 1L + 6
        size += inputs.toLong() * (1 + 6 + RING_SIZE * 2 + 32)
        size += outputs.toLong() * (6 + 32 + 1)
        size += extra
        size += 1
        size += (2L * (6 + log) + 6) * 32 + 3
        size += inputs.toLong() * (32 * RING_SIZE + 64)
        size += 32L * inputs
        size += 8L * outputs
        size += 32L * outputs
        size += 4
        if (outputs > 2) {
            var padded = 2
            while (1 shl padded < outputs) padded++
            val base = (32 * (6 + 7 * 2)) / 2
            val proof = 32 * (6 + 2 * (6 + padded))
            size += Math.floorDiv((base.toLong() * (1 shl padded) - proof) * 4, 5L)
        }
        return BigInteger.valueOf(size)
    }

    /** verify.ts feeCeiling: 4 x the normal fee for the weight, rounded up by the mask, in [FEE_BOUND_FLOOR, MAX_NETWORK_FEE]. */
    fun feeCeiling(estimate: FeeEstimate, inputs: Int, outputs: Int): BigInteger {
        val mask = estimate.quantizationMask.min(MAX_QUANTIZATION_MASK)
        val normal = (estimateTxWeight(inputs, outputs) * estimate.perByteNormal + mask - BigInteger.ONE).divide(mask) * mask
        val est = FEE_ESTIMATE_MULTIPLIER * normal
        return est.max(FEE_BOUND_FLOOR).min(MAX_NETWORK_FEE)
    }

    /** verify.ts `DescribedTx`. */
    data class DescribedTx(
        val fee: BigInteger?,
        val unlockTime: BigInteger?,
        val changeAmount: BigInteger?,
        val inputSum: BigInteger?,
        val outputSum: BigInteger?,
        val destinations: List<Payout>,
    )

    /**
     * verify.ts checkTxSet: exactly one tx sweeping the whole escrow to [expected] (every amount exact but
     * the fee bearers', each short by exactly its share), no change, no unlock time, fee within [maxFee]
     * and MAX_NETWORK_FEE. `payout-mismatch` otherwise (`bad-payouts` for a bad [expected]).
     */
    fun checkTxSet(txs: List<DescribedTx>, expected: List<Payout>, escrowBalance: BigInteger, maxFee: BigInteger = MAX_NETWORK_FEE) {
        fun fail(d: String): Nothing = throw EscrowEngineException(EscrowEngineException.PAYOUT_MISMATCH, d)
        checkPayouts(expected)
        if (txs.size != 1) fail("expected 1 transaction, got ${txs.size}")
        val tx = txs[0]
        val fee = tx.fee
        if (fee == null || fee.signum() <= 0) fail("missing network fee")
        if (fee > MAX_NETWORK_FEE) fail("network fee too high")
        if (fee > maxFee) fail("network fee too high for the network's fee estimate")
        if (tx.changeAmount != BigInteger.ZERO) fail("change output present")
        if (tx.unlockTime != BigInteger.ZERO) fail("unlock time set")
        if (sumPayouts(expected) != escrowBalance) fail("payouts do not sweep the escrow")
        if (tx.inputSum != escrowBalance) fail("inputs are not the escrow balance")
        if (tx.destinations.size != expected.size) fail("wrong number of outputs")
        val byAddress = tx.destinations.associate { it.address to it.amountAtomic }
        if (byAddress.size != tx.destinations.size) fail("duplicate output address")
        val shares = networkFeeShares(fee, feeBearers(expected))
        var total = BigInteger.ZERO
        expected.forEachIndexed { i, p ->
            val got = byAddress[p.address] ?: fail("missing payout address")
            if (got != p.amountAtomic - shares[i]) fail("payout amount differs")
            total += got
        }
        if (tx.outputSum != total || total + fee != tx.inputSum) fail("amounts do not balance")
    }
}
