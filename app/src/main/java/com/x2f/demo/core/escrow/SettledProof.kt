package com.x2f.demo.core.escrow

import com.x2f.demo.core.security.SETTLED_STATEMENT_REQUIRED_FROM
import com.x2f.demo.core.security.SettledStatementCheck
import com.x2f.demo.core.security.verifySettledStatement
import kotlinx.coroutines.CancellationException
import kotlinx.serialization.json.JsonElement
import java.math.BigInteger
import java.time.Instant

/*
 * Settled-without-device proof, phase 2 (the device side): a port of Bamove6969/X2F
 * apps/web/src/escrow/settled.ts.
 *
 * When the API shows a trade closed in a way that needed nothing from this device (the seller in a buyer
 * cancel; a buyer that never tapped "I've paid" in an auto or lapse refund; the other trader's co-sign of a
 * ruling this device verified), the device no longer takes the API's closed kind for it:
 * 1. it reads the settled statement and verifies it against the pinned moderation key, its own trade code,
 *    the escrow address its own party derived, and the kinds its own state allows (verifySettledStatement);
 * 2. it proves the statement's tx on its own daemon with the statement's tx key (check_tx_key, the party's
 *    keyPays / keyReceived): the tx is in a block and pays every payout this device itself works out for that
 *    kind over the whole escrow it read (EscrowSettlePolicy.settledPayouts).
 *
 * Threat model (as the web): the API is honest but may be compromised; the moderation key is the root of
 * trust. A false "closed" without a proven statement ends in escrow-failed once the grace runs out; the API
 * cannot make a trade attested at or after SETTLED_STATEMENT_REQUIRED_FROM expect no statement; a statement
 * of another trade, escrow or kind is refused; the tx proof is over this device's own expected payouts.
 */
object SettledProof {
    /** settled.ts SETTLED_RECHECK_EVERY_MS: after the alarm, the proof is asked again at most hourly ... */
    const val RECHECK_EVERY_MS: Long = 60L * 60_000L

    /** ... for SETTLED_RECHECK_WINDOW_MS from the alarm; after it the alarm is final. */
    const val RECHECK_WINDOW_MS: Long = 7L * 24L * 60L * 60_000L

    /**
     * settled.ts statementExpected: the API says so, or the moderation key attested the trade at or after
     * [since] ([attestedAt]: the verified attestation's `issuedAt`, null when none). The API can only add.
     */
    fun statementExpected(apiSays: Boolean, attestedAt: String?, since: String = SETTLED_STATEMENT_REQUIRED_FROM): Boolean {
        if (apiSays) return true
        if (attestedAt == null) return false
        val at = parseTime(attestedAt) ?: return false
        val from = parseTime(since) ?: return false
        return at >= from
    }

    /** Date.parse for the ISO instants these come as; null when not a time. */
    private fun parseTime(s: String): Long? = try {
        Instant.parse(s).toEpochMilli()
    } catch (_: Exception) {
        null
    }

    /**
     * settled.ts settledKindsFor: the kinds this device's own state allows for a close by the other two parties,
     * or null when it is not one. Only the device's own records name a ruling's winner.
     */
    fun settledKindsFor(role: String, state: String, settling: String?, rulingWinner: String?, acceptedAtomic: BigInteger?): List<String>? {
        if (rulingWinner != null && settling == null) {
            if (rulingWinner == "buyer" && state == "released") return listOf("dispute-buyer")
            if (rulingWinner == "seller" && state == "refunded") return listOf("dispute-seller")
        }
        if (state != "refunded") return null
        if (role == "seller" && settling == "buyer-cancel") return listOf("buyer-cancel")
        if (role == "buyer" && (settling == "auto-refund" || settling == "lapse-refund") && acceptedAtomic == null) return listOf("auto-refund", "lapse-refund")
        return null
    }

    /**
     * settled.ts escrowTotal: every payment into the escrow in a block below the sweep's ([sweepHeight]), the
     * sweep's own outputs left out; payments in the sweep's block or later, or still in the pool, are late coins.
     * Null when a payment's block is unknown, or nothing arrived before the sweep.
     *
     * Android's [Incoming.height] is null for a tx in the pool (wallet2 gives no block); a null height on a tx
     * with confirmations is no reading the engine gives, so it is taken as the web's unknown block (fail closed).
     */
    fun escrowTotal(incoming: List<Incoming>, sweepTx: String, sweepHeight: Long): BigInteger? {
        var total = BigInteger.ZERO
        for (x in incoming) {
            if (x.txHash == sweepTx) continue
            val h = x.height
            if (h == null) {
                if (x.confirmations > 0) return null
                continue // in the pool: late coins
            }
            if (h >= sweepHeight) continue
            total += x.amountAtomic
        }
        return if (total.signum() > 0) total else null
    }

    /** Q6's bounded check (see [SettledExpected.Bounded]), given what each of [addresses] received. Pure. */
    fun boundedPaid(b: SettledExpected.Bounded, total: BigInteger, addresses: List<String>, received: List<BigInteger>, feeAtomic: BigInteger): Boolean {
        if (received.size != addresses.size || feeAtomic.signum() < 0 || feeAtomic > ReleaseMath.MAX_NETWORK_FEE) return false
        fun at(a: String): BigInteger = addresses.indexOf(a).let { i -> if (i < 0) BigInteger.ZERO else received[i] }
        fun owed(set: List<Payout>, a: String): BigInteger = set.filter { it.address == a }.fold(BigInteger.ZERO) { x, p -> x + p.amountAtomic }
        // The payout that bears the network fee gets its share less that fee (payoutsFor).
        fun least(set: List<Payout>, a: String): BigInteger = owed(set, a) - (if (set.any { it.address == a && it.bearsNetworkFee }) feeAtomic else BigInteger.ZERO)
        val paid = received.fold(BigInteger.ZERO) { x, r -> x + r }
        // Every other output (fee / payroll wallets, a lien creditor) gets no more than the largest size owes it.
        val others = addresses.all { a -> a == b.buyer || a == b.seller || at(a) <= owed(b.maxSet, a) }
        return paid + feeAtomic >= total && others &&
            at(b.buyer) >= least(b.minSet, b.buyer) && at(b.buyer) <= owed(b.maxSet, b.buyer) &&
            at(b.seller) >= least(b.maxSet, b.seller) && at(b.seller) <= owed(b.minSet, b.seller)
    }

    /**
     * settled.ts checkSettled: verifies a served statement and proves its tx: the sweep's block on this device's
     * own daemon ([txHeight]), the escrow it emptied ([escrowTotal]), then this device's own expected set for that
     * kind over that total ([payouts]): an exact set through [keyPays], a bounded one through [keyReceived]. Never
     * throws (cancellation aside): a daemon that did not answer is `unavailable`, to be asked again.
     */
    suspend fun checkSettled(
        got: Got?,
        modSigningPublicHex: String,
        trade: String,
        escrowAddress: String,
        kinds: List<String>,
        incoming: List<Incoming>,
        /** Funds.chainHeight when [incoming] was read (blocks scanned); null when the engine gives none. */
        walletHeight: Long?,
        payouts: suspend (kind: String, total: BigInteger) -> SettledExpected?,
        txHeight: suspend (txHash: String) -> Long?,
        /** true / false, or null for 'unavailable'. */
        keyPays: suspend (txHash: String, txKey: String, to: List<Payout>) -> Boolean?,
        keyReceived: (suspend (txHash: String, txKey: String, addresses: List<String>) -> TxKeyPaysResult)? = null,
    ): SettledCheck {
        if (got == null) return SettledCheck.Failed("missing")
        val s = when (val v = verifySettledStatement(got.statement, got.sig, modSigningPublicHex, trade, escrowAddress, kinds)) {
            is SettledStatementCheck.Refused -> return SettledCheck.Failed(v.reason)
            is SettledStatementCheck.Ok -> v.statement
        }
        return try {
            val height = txHeight(s.txHash) ?: return SettledCheck.Failed("not-in-block")
            // Review (b): `incoming` is complete below the sweep's block only once the wallet scanned that block.
            if (walletHeight == null || walletHeight <= height) return SettledCheck.Failed("not-synced")
            val total = escrowTotal(incoming, s.txHash, height) ?: return SettledCheck.Failed("escrow-unknown")
            when (val want = payouts(s.kind, total) ?: return SettledCheck.Failed("no-payouts")) {
                is SettledExpected.Exact -> {
                    // The whole escrow, and nothing but it: the expected set sweeps exactly the total.
                    if (want.to.isEmpty() || want.to.fold(BigInteger.ZERO) { a, p -> a + p.amountAtomic } != total) return SettledCheck.Failed("no-payouts")
                    when (keyPays(s.txHash, s.txKey, want.to)) {
                        null -> SettledCheck.Failed("unavailable")
                        true -> SettledCheck.Ok(s.kind, s.txHash)
                        false -> SettledCheck.Failed("not-paid")
                    }
                }
                is SettledExpected.Bounded -> {
                    val received = keyReceived ?: return SettledCheck.Failed("no-payouts")
                    val addresses = LinkedHashSet<String>().apply {
                        (want.minSet + want.maxSet).forEach { add(it.address) }
                        add(want.buyer)
                        add(want.seller)
                    }.toList()
                    when (val r = received(s.txHash, s.txKey, addresses)) {
                        TxKeyPaysUnavailable -> SettledCheck.Failed("unavailable")
                        TxKeyPaysNone -> SettledCheck.Failed("not-paid")
                        is TxKeyPaysFound ->
                            if (boundedPaid(want, total, addresses, r.payment.received, r.payment.feeAtomic)) SettledCheck.Ok(s.kind, s.txHash)
                            else SettledCheck.Failed("not-paid")
                    }
                }
            }
        } catch (e: CancellationException) {
            throw e
        } catch (_: Exception) {
            SettledCheck.Failed("unavailable")
        }
    }

    /** settled.ts settledVerdict: `settled` once a check passed; else `wait` until [graceMs] after [since], then `failed`. */
    fun settledVerdict(check: SettledCheck?, since: Long, now: Long, graceMs: Long): Verdict {
        if (check is SettledCheck.Ok) return Verdict.SETTLED
        return if (now - since >= graceMs) Verdict.FAILED else Verdict.WAIT
    }

    /** settled.ts rechecking: whether an alarm raised at [failedAt] is still rechecked at [now]; never without one. */
    fun rechecking(failedAt: Long?, now: Long): Boolean = failedAt != null && now < failedAt + RECHECK_WINDOW_MS

    enum class Verdict { SETTLED, WAIT, FAILED }

    /** The statement as the API served it: untrusted JSON. */
    class Got(val statement: JsonElement?, val sig: JsonElement?) {
        override fun toString(): String = "SettledProof.Got(<untrusted>)"
    }
}

/** settled.ts SettledExpected: what this device checks a sweep of one kind against. */
sealed interface SettledExpected {
    /** The set it would build or approve itself over the whole escrow; every payout must be paid. */
    data class Exact(val to: List<Payout>) : SettledExpected

    /** A buyer ruling whose amount this device never fixed: between the take amount's set and its largest size's. */
    data class Bounded(val minSet: List<Payout>, val maxSet: List<Payout>, val buyer: String, val seller: String) : SettledExpected
}

/** settled.ts SettledCheck. [Failed.reason]: missing, a statement refusal, not-in-block, not-synced, escrow-unknown, no-payouts, not-paid, unavailable. */
sealed interface SettledCheck {
    data class Ok(val kind: String, val txHash: String) : SettledCheck
    data class Failed(val reason: String) : SettledCheck
}
