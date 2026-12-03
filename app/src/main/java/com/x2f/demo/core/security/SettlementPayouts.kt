package com.x2f.demo.core.security

/*
 * Who gets what when a trade settles, worked out on this device from its own facts: a port of
 * Bamove6969/X2F packages/trade/src/payouts.ts `payoutsFor`, packages/trade/src/money.ts `escrowPlan`,
 * packages/core/src/fees.ts `feeFor` and packages/trade/src/feeOwed.ts `checkFeeOwed`, as
 * apps/web/src/escrow/policy.ts `expected` uses them before every co-signature.
 *
 * Amounts are piconero `Long`s; any overflow throws (and so refuses), never wraps. Every refusal is
 * an [IllegalArgumentException]; callers treat it as "nothing to settle".
 */

/** One output of a settlement, with who bears the payout's network fee (part of what the tx pays). */
data class SettlementPayout(
    val address: String,
    val amountAtomic: Long,
    val bearsNetworkFee: Boolean = false,
) {
    override fun toString(): String = "SettlementPayout(address=…${address.takeLast(6)}, amountAtomic=$amountAtomic, bearsNetworkFee=$bearsNetworkFee)"
}

/** `SettleKind | RulingKind` of @x2f/trade. */
enum class SettlementKind {
    RELEASE,
    MUTUAL_CANCEL,
    BUYER_CANCEL,
    AUTO_REFUND,
    LAPSE_REFUND,
    DISPUTE_BUYER,
    DISPUTE_SELLER,
}

/** A lien recovery output from the signed terms. */
data class SignedRecovery(val address: String, val amountAtomic: Long) {
    override fun toString(): String = "SignedRecovery(address=…${address.takeLast(6)}, amountAtomic=$amountAtomic)"
}

/** The facts `payoutsFor` takes (everything from this device or its verified signed terms; nothing from the API). */
data class PayoutFacts(
    val kind: SettlementKind,
    val amountAtomic: Long,
    /** `seller` | `buyer`. */
    val poster: String,
    /** The escrow's whole balance, read only while balance == unlocked. */
    val balanceAtomic: Long,
    val buyerPayout: String,
    val sellerRefund: String,
    val feeWallet: String,
    val payrollWallet: String,
    val lienRecovery: SignedRecovery? = null,
    val sellerLienRecovery: SignedRecovery? = null,
    val buyerFeeOwedAtomic: Long = 0,
    val sellerFeeOwedAtomic: Long = 0,
) {
    override fun toString(): String = "PayoutFacts(kind=$kind, amountAtomic=$amountAtomic, poster=$poster, balanceAtomic=$balanceAtomic)"
}

/** X2F's fee in basis points (1%). */
private const val X2F_FEE_BPS = 100L
private const val BPS = 10_000L

/** packages/core/src/fees.ts: the highest network fee a co-signer accepts (0.01 XMR). */
const val MAX_NETWORK_FEE_ATOMIC = 10_000_000_000L

/** The buyer's output always keeps the largest network fee plus 1 atomic unit after a recovery. */
const val LIEN_BUYER_KEEPS_ATOMIC = MAX_NETWORK_FEE_ATOMIC + 1L

/** The smallest recovery a trade pays the creditor (0.01 XMR). */
const val LIEN_RECOVERY_MIN_ATOMIC = 10_000_000_000L

private const val LIEN_RECOVERY_MAX_BPS = 10_000L

/** `feeFor`: 1% of the amount, floored. */
fun feeFor(amountAtomic: Long): Long {
    require(amountAtomic >= 0) { "amount must not be negative" }
    return Math.multiplyExact(amountAtomic, X2F_FEE_BPS) / BPS
}

/** `escrowPlan`: what the seller must fund, and the fee. */
fun escrowPlan(amountAtomic: Long, poster: String, sellerLienRecoveryAtomic: Long = 0, sellerFeeOwedAtomic: Long = 0): Pair<Long, Long> {
    require(amountAtomic > 0) { "amount must be positive" }
    require(poster == "seller" || poster == "buyer") { "unknown poster" }
    require(sellerLienRecoveryAtomic >= 0) { "seller recovery must not be negative" }
    require(sellerFeeOwedAtomic >= 0) { "owed fee must not be negative" }
    val fee = feeFor(amountAtomic)
    val funds = Math.addExact(Math.addExact(Math.addExact(amountAtomic, if (poster == "seller") fee else 0L), sellerLienRecoveryAtomic), sellerFeeOwedAtomic)
    return funds to fee
}

/** `lienRecoveryCap`: 100% of the buyer's proceeds, less what the buyer's output must keep. */
fun lienRecoveryCap(proceedsAtomic: Long): Long {
    if (proceedsAtomic <= LIEN_BUYER_KEEPS_ATOMIC) return 0L
    val byRate = Math.multiplyExact(proceedsAtomic, LIEN_RECOVERY_MAX_BPS) / BPS
    val keep = proceedsAtomic - LIEN_BUYER_KEEPS_ATOMIC
    return minOf(byRate, keep)
}

/** `sellerLienRecoveryCap`: 100% of the trade amount. */
fun sellerLienRecoveryCap(takeAmountAtomic: Long): Long =
    if (takeAmountAtomic <= 0) 0L else Math.multiplyExact(takeAmountAtomic, LIEN_RECOVERY_MAX_BPS) / BPS

/** `feeSplit`: half to the fee wallet (with the odd unit), half to the payroll wallet. */
fun feeSplit(feeAtomic: Long): Pair<Long, Long> {
    require(feeAtomic >= 0) { "fee must not be negative" }
    val payroll = feeAtomic / 2
    return (feeAtomic - payroll) to payroll
}

/** `payoutsFor`: the exact, ordered payout set of [f]. Throws [IllegalArgumentException] (or [ArithmeticException]) to refuse. */
fun payoutsFor(f: PayoutFacts): List<SettlementPayout> {
    require(f.buyerFeeOwedAtomic >= 0 && f.sellerFeeOwedAtomic >= 0) { "bad owed fee" }
    val (sellerFunds, fee) = escrowPlan(f.amountAtomic, f.poster, f.sellerLienRecovery?.amountAtomic ?: 0L, f.sellerFeeOwedAtomic)
    require(f.balanceAtomic >= 0) { "balance must not be negative" }
    val addresses = listOf(f.buyerPayout, f.sellerRefund, f.feeWallet, f.payrollWallet)
    require(addresses.all { it.isNotEmpty() }) { "missing address" }
    require(addresses.toSet().size == addresses.size) { "duplicate address" }
    val balance = f.balanceAtomic

    return when (f.kind) {
        SettlementKind.RELEASE, SettlementKind.DISPUTE_BUYER -> {
            require(balance >= sellerFunds) { "underfunded" }
            val surplus = balance - sellerFunds
            val toBuyer = if (f.poster == "seller") f.amountAtomic else f.amountAtomic - fee
            val rec = recoveryOf(f.lienRecovery, toBuyer, addresses)
            val sellerRec = sellerRecoveryOf(f.sellerLienRecovery, f.amountAtomic, addresses, rec)
            checkFeeOwed(toBuyer, f.amountAtomic, rec?.amountAtomic ?: 0L, sellerRec?.amountAtomic ?: 0L, f.buyerFeeOwedAtomic, f.sellerFeeOwedAtomic)
            val (feeWalletAtomic, payrollAtomic) = feeSplit(Math.addExact(Math.addExact(fee, f.buyerFeeOwedAtomic), f.sellerFeeOwedAtomic))
            out(
                buildList {
                    add(SettlementPayout(f.buyerPayout, toBuyer - (rec?.amountAtomic ?: 0L) - f.buyerFeeOwedAtomic, bearsNetworkFee = true))
                    add(SettlementPayout(f.feeWallet, feeWalletAtomic, bearsNetworkFee = true))
                    add(SettlementPayout(f.payrollWallet, payrollAtomic, bearsNetworkFee = true))
                    if (rec != null && rec.amountAtomic > 0) add(rec)
                    if (sellerRec != null && sellerRec.amountAtomic > 0) add(sellerRec)
                    add(SettlementPayout(f.sellerRefund, surplus))
                },
            )
        }
        SettlementKind.MUTUAL_CANCEL,
        SettlementKind.BUYER_CANCEL,
        SettlementKind.AUTO_REFUND,
        SettlementKind.LAPSE_REFUND,
        SettlementKind.DISPUTE_SELLER,
        -> out(listOf(SettlementPayout(f.sellerRefund, balance)))
    }
}

private fun out(list: List<SettlementPayout>): List<SettlementPayout> {
    val kept = list.filter { it.amountAtomic != 0L }
    require(kept.isNotEmpty()) { "nothing-to-pay" }
    require(kept.all { it.amountAtomic > 0 }) { "negative output" }
    return kept
}

private fun recoveryOf(r: SignedRecovery?, proceeds: Long, own: List<String>): SettlementPayout? {
    if (r == null) return null
    require(r.address.isNotEmpty() && r.address !in own) { "bad recovery address" }
    require(r.amountAtomic >= LIEN_RECOVERY_MIN_ATOMIC && r.amountAtomic <= lienRecoveryCap(proceeds)) { "bad recovery amount" }
    return SettlementPayout(r.address, r.amountAtomic, bearsNetworkFee = true)
}

private fun sellerRecoveryOf(r: SignedRecovery?, amount: Long, own: List<String>, buyerRecovery: SettlementPayout?): SettlementPayout? {
    if (r == null) return null
    require(r.address.isNotEmpty() && r.address !in own && r.address != buyerRecovery?.address) { "bad recovery address" }
    require(r.amountAtomic >= LIEN_RECOVERY_MIN_ATOMIC && r.amountAtomic <= sellerLienRecoveryCap(amount)) { "bad recovery amount" }
    return SettlementPayout(r.address, r.amountAtomic, bearsNetworkFee = true)
}

/** `checkFeeOwed`: owed fees fit within the same caps as the recoveries. */
private fun checkFeeOwed(proceeds: Long, take: Long, lienRecovery: Long, sellerLienRecovery: Long, buyerOwed: Long, sellerOwed: Long) {
    require(buyerOwed >= 0 && sellerOwed >= 0) { "owed fee must not be negative" }
    if (buyerOwed > 0) require(Math.addExact(lienRecovery, buyerOwed) <= lienRecoveryCap(proceeds)) { "bad owed fee" }
    if (sellerOwed > 0) require(Math.addExact(sellerLienRecovery, sellerOwed) <= sellerLienRecoveryCap(take)) { "bad owed fee" }
}
