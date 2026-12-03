package com.x2f.demo.core.escrow

import com.x2f.demo.core.crypto.ChatProtocolV2
import com.x2f.demo.core.crypto.ChatRole
import com.x2f.demo.core.security.PinnedPayout
import com.x2f.demo.core.security.PayoutFacts
import com.x2f.demo.core.security.PayoutOutput
import com.x2f.demo.core.security.RulingStatementCheck
import com.x2f.demo.core.security.SettlementKind
import com.x2f.demo.core.security.SignedRecovery
import com.x2f.demo.core.security.escrowPlan
import com.x2f.demo.core.security.feeFor
import com.x2f.demo.core.security.payoutsFor
import com.x2f.demo.core.security.verifyRulingStatement
import com.x2f.demo.core.state.fiatCentsOf
import kotlinx.serialization.json.JsonElement
import java.math.BigInteger

/*
 * The only gate in front of every [EscrowParty.settle] a trader's app makes: a port of Bamove6969/X2F
 * origin/main apps/web/src/escrow/policy.ts (cosignPolicy, outcomeFor, rulingOutcomeFor, settledPayouts,
 * deviceAmount, signsIn), checked verdict for verdict against the web's own on the policy vectors
 * (tools/party-vectors/android-policy-vectors.mts).
 *
 * An outcome is allowed only when its payouts are exactly (same order, amounts, addresses and network
 * fee bearers) what [payoutsFor] gives for one of the shapes this side may settle, over the escrow
 * balance this device read itself ([EscrowParty.funds], only while balance == unlocked) and the addresses
 * each side signed in its trade.terms. A moderator-built set (a dispute ruling) is co-signed only against
 * the moderation service's signed ruling statement, verified HERE against the pinned modSigningPublic
 * ([verifyRulingStatement]) for this trade, the escrow address this device's own party derived, round 1
 * or 2, the winner, and exactly the set this device works out itself; the API's unsigned dispute view
 * never allows one. A set that pays the buyer's own payout is co-signed by the buyer only when that
 * address is pinned on this device ([PolicyOwn.payout] is set only from a pinned address); a ruling for
 * the seller that does not pay the buyer never depends on the pin (and never prompts for one:
 * shouldPromptPayoutConfirmation).
 */

/** policy.ts PolicyTrade: what the API's TradeView says (untrusted: only cross-checked), plus the fee wallets from the build config. */
data class PolicyTrade(
    /** TradeState wire name (funding, securing, secured, paid, settling, disputed, lapsed, ...). */
    val state: String,
    /** `seller` | `buyer`. */
    val poster: String,
    val amountAtomic: Long,
    /** X2F's fee wallet, from the build config, never from the API. */
    val feeWallet: String,
    /** X2F's payroll wallet, from the build config, never from the API. */
    val payrollWallet: String,
    /** When the buyer marked paid, null before: no cancel of any kind after it. */
    val paidAt: String?,
    /** The settlement in progress: the seller's cancel refund only while it is `auto-refund`. */
    val settling: String?,
)

/** policy.ts PolicyDeal: the trade as this device holds it (signed by both sides, size worked out here). */
data class PolicyDeal(val poster: String, val amountAtomic: Long)

/** policy.ts Deal: what both sides sign in trade.terms, fixed at take. */
data class PolicyTakeDeal(val poster: String, val takeAmountAtomic: Long, val currency: String, val centsPerXmr: BigInteger, val maxFiatCents: BigInteger)

/**
 * policy.ts PolicyContext.own: this device's own address (the buyer's payout, ONLY as a [PinnedPayout]
 * that [com.x2f.demo.core.security.PayoutPinStore.pinned] made, so no API string can stand in for it; the
 * seller's refund) and the figures this side accepted before committing (absent: none).
 */
data class PolicyOwn(
    val payout: PinnedPayout? = null,
    val refund: String? = null,
    val lienRecoveryAtomic: Long? = null,
    val sellerLienRecoveryAtomic: Long? = null,
    val buyerFeeOwedAtomic: Long? = null,
    val sellerFeeOwedAtomic: Long? = null,
) {
    override fun toString(): String = "PolicyOwn(payout=${payout?.let { "…" + it.address.takeLast(6) }}, refund=${refund?.let { "…" + it.takeLast(6) }})"
}

/** policy.ts PolicyContext.signedTerms: what each side signed in its trade.terms (verified attestation only). */
data class PolicySignedTerms(
    val payout: String,
    val refund: String,
    val lienRecovery: SignedRecovery? = null,
    val sellerLienRecovery: SignedRecovery? = null,
    val buyerFeeOwedAtomic: Long? = null,
    val sellerFeeOwedAtomic: Long? = null,
) {
    override fun toString(): String = "PolicySignedTerms(payout=…${payout.takeLast(6)}, refund=…${refund.takeLast(6)})"
}

/**
 * policy.ts PolicyContext.ruling: the statement and signature as the API served them (untrusted, verified
 * here), with what this device knows itself: the trade code, the escrow address its own party derived
 * ([DerivedEscrowAddress]: only [EscrowParty] makes one, so no API string can stand in for it; it must be
 * this trade's escrow channel and this side's role, or no ruling is honoured) and the pinned moderation
 * key (build config).
 */
data class PolicyRuling(val code: String, val escrow: DerivedEscrowAddress, val modSigningPublic: String, val statement: JsonElement?, val sig: JsonElement?) {
    override fun toString(): String = "PolicyRuling(code=$code, escrow=$escrow)"
}

/** policy.ts PolicyContext. [balance] is this device's own [Funds.balance], only when balance == unlocked. */
data class PolicyContext(
    val role: ChatRole,
    val own: PolicyOwn,
    val balance: BigInteger,
    val trade: PolicyTrade,
    val deal: PolicyDeal,
    val signedTerms: PolicySignedTerms,
    val ruling: PolicyRuling? = null,
)

object EscrowSettlePolicy {
    private class Route(val builder: ChatRole, val cosigner: ChatRole)

    /** Who builds and who co-signs each settle kind (spec 2.3, 3.1, 3.3). */
    private val ROUTE: Map<SettlementKind, Route> = mapOf(
        SettlementKind.RELEASE to Route(ChatRole.SELLER, ChatRole.BUYER),
        SettlementKind.LAPSE_REFUND to Route(ChatRole.SELLER, ChatRole.BUYER),
        SettlementKind.AUTO_REFUND to Route(ChatRole.SELLER, ChatRole.MOD),
        SettlementKind.BUYER_CANCEL to Route(ChatRole.BUYER, ChatRole.MOD),
        SettlementKind.MUTUAL_CANCEL to Route(ChatRole.BUYER, ChatRole.SELLER),
    )

    private val BUYER_CANCEL_STATES = setOf("funding", "securing", "secured", "settling")
    private val RELEASE_STATES = setOf("secured", "paid", "settling")
    private const val BPS = 10_000L

    /** policy.ts signsIn: whether this trader builds or co-signs the settlement of [kind] (a settle kind, not a ruling). */
    fun signsIn(kind: SettlementKind, role: ChatRole): Boolean {
        val r = ROUTE[kind] ?: return false
        return r.builder == role || r.cosigner == role
    }

    /**
     * policy.ts deviceAmount: the trade's size from this device's own escrow reading, by the growth rule:
     * worked out again from the amount at take; only releasable coins grow it; while some are locked it
     * keeps at most its current size; a grown fiat total above the offer maximum keeps the current size.
     * The seller's signed lien extra and owed fee are never growth. Throws on bad facts (as the web).
     */
    fun deviceAmount(d: PolicyTakeDeal, currentAtomic: Long, balance: Long, unlocked: Long, sellerLienRecoveryAtomic: Long = 0, sellerFeeOwedAtomic: Long = 0): Long {
        val releasable = balance > 0 && balance == unlocked
        val currentFunds = escrowPlan(currentAtomic, d.poster, sellerLienRecoveryAtomic, sellerFeeOwedAtomic).first
        val basis = Math.subtractExact(
            Math.subtractExact(if (releasable) balance else if (balance < currentFunds) balance else currentFunds, sellerLienRecoveryAtomic),
            sellerFeeOwedAtomic,
        )
        if (basis <= escrowPlan(d.takeAmountAtomic, d.poster).first) return d.takeAmountAtomic
        val candidate = amountForFunds(basis, d.poster)
        if (candidate <= d.takeAmountAtomic) return d.takeAmountAtomic
        return if (fiatCentsOf(BigInteger.valueOf(candidate), d.centsPerXmr) <= d.maxFiatCents) candidate else currentAtomic
    }

    /** money.ts amountForFunds: the largest amount whose seller funding fits in [fundsAtomic]. */
    internal fun amountForFunds(fundsAtomic: Long, poster: String): Long {
        require(fundsAtomic > 0) { "funds must be positive" }
        if (poster == "buyer") return fundsAtomic
        require(poster == "seller") { "unknown poster" }
        fun funds(a: Long): Long = Math.addExact(a, feeFor(a))
        var a = Math.multiplyExact(fundsAtomic, BPS) / (BPS + 100)
        while (a > 0 && funds(a) > fundsAtomic) a -= 1
        while (funds(a + 1) <= fundsAtomic) a += 1
        return a
    }

    /** policy.ts cosignPolicy: true only for an outcome this side may settle. Never throws. */
    fun cosignPolicy(c: PolicyContext, o: Outcome): Boolean = try {
        check(c, o)
    } catch (_: Exception) {
        false
    }

    /**
     * policy.ts rulingOutcomeFor: the moderator-built set this side co-signs for [winner] (this side by
     * default; the other side when this side lost), worked out from this side's own facts, or null when
     * [cosignPolicy] refuses it. Never built from the statement's own list.
     */
    fun rulingOutcomeFor(c: PolicyContext, winner: ChatRole = if (c.role == ChatRole.SELLER) ChatRole.SELLER else ChatRole.BUYER): Outcome? {
        val kind = if (winner == ChatRole.BUYER) SettlementKind.DISPUTE_BUYER else SettlementKind.DISPUTE_SELLER
        val to = try {
            expected(kind, c)
        } catch (_: Exception) {
            return null
        }
        val o = Outcome(to, ChatRole.MOD, c.role)
        return if (cosignPolicy(c, o)) o else null
    }

    /** policy.ts outcomeFor: the outcome for the settle [kind] from this side's facts, or null when [cosignPolicy] refuses it. */
    fun outcomeFor(kind: SettlementKind, c: PolicyContext): Outcome? {
        val r = ROUTE[kind] ?: return null
        val to = try {
            expected(kind, c)
        } catch (_: Exception) {
            return null
        }
        val o = Outcome(to, r.builder, r.cosigner)
        return if (cosignPolicy(c, o)) o else null
    }

    /**
     * policy.ts settledPayouts: the payouts a sweep of [kind] must make over [PolicyContext.balance], worked
     * out exactly as this device builds or approves that settlement, or null when it cannot work them out.
     */
    fun settledPayouts(kind: SettlementKind, c: PolicyContext): List<Payout>? = try {
        val mine = if (c.role == ChatRole.BUYER) c.signedTerms.payout else c.signedTerms.refund
        if (mine.isEmpty() || c.balance.signum() <= 0) null else expected(kind, c)
    } catch (_: Exception) {
        null
    }

    private fun expected(kind: SettlementKind, c: PolicyContext): List<Payout> = payoutsFor(
        PayoutFacts(
            kind = kind,
            amountAtomic = c.deal.amountAtomic,
            poster = c.deal.poster,
            balanceAtomic = c.balance.longValueExact(),
            buyerPayout = c.signedTerms.payout,
            sellerRefund = c.signedTerms.refund,
            feeWallet = c.trade.feeWallet,
            payrollWallet = c.trade.payrollWallet,
            lienRecovery = c.signedTerms.lienRecovery,
            sellerLienRecovery = c.signedTerms.sellerLienRecovery,
            buyerFeeOwedAtomic = c.signedTerms.buyerFeeOwedAtomic ?: 0L,
            sellerFeeOwedAtomic = c.signedTerms.sellerFeeOwedAtomic ?: 0L,
        ),
    ).map { Payout(it.address, BigInteger.valueOf(it.amountAtomic), it.bearsNetworkFee) }

    private fun samePayouts(a: List<Payout>, b: List<Payout>): Boolean =
        a.size == b.size && a.indices.all { i -> a[i].address == b[i].address && a[i].amountAtomic == b[i].amountAtomic && a[i].bearsNetworkFee == b[i].bearsNetworkFee }

    private fun check(c: PolicyContext, o: Outcome): Boolean {
        if (c.role != ChatRole.BUYER && c.role != ChatRole.SELLER) return false
        if (c.balance.signum() <= 0) return false
        // The API's view must agree with the deal this device holds, or nothing is settled.
        if (c.trade.poster != c.deal.poster || c.trade.amountAtomic != c.deal.amountAtomic) return false
        if (o.builder == o.cosigner || (o.builder != c.role && o.cosigner != c.role)) return false
        val mine = if (c.role == ChatRole.BUYER) c.signedTerms.payout else c.signedTerms.refund
        if (mine.isEmpty()) return false
        // Each side co-signs only the recovery and owed fee it accepted before committing (none accepted: none).
        if (c.role == ChatRole.BUYER && (c.signedTerms.lienRecovery?.amountAtomic ?: 0L) != (c.own.lienRecoveryAtomic ?: 0L)) return false
        if (c.role == ChatRole.SELLER && (c.signedTerms.sellerLienRecovery?.amountAtomic ?: 0L) != (c.own.sellerLienRecoveryAtomic ?: 0L)) return false
        if (c.role == ChatRole.BUYER && (c.signedTerms.buyerFeeOwedAtomic ?: 0L) != (c.own.buyerFeeOwedAtomic ?: 0L)) return false
        if (c.role == ChatRole.SELLER && (c.signedTerms.sellerFeeOwedAtomic ?: 0L) != (c.own.sellerFeeOwedAtomic ?: 0L)) return false

        val state = c.trade.state
        val sellerFunds = escrowPlan(c.deal.amountAtomic, c.deal.poster, c.signedTerms.sellerLienRecovery?.amountAtomic ?: 0L, c.signedTerms.sellerFeeOwedAtomic ?: 0L).first
        fun isShape(kind: SettlementKind, builder: ChatRole, cosigner: ChatRole): Boolean {
            if (o.builder != builder || o.cosigner != cosigner) return false
            val want = try {
                expected(kind, c)
            } catch (_: Exception) {
                return false // underfunded release, bad facts: nothing to settle
            }
            return samePayouts(o.to, want)
        }
        fun route(kind: SettlementKind): Boolean = ROUTE.getValue(kind).let { isShape(kind, it.builder, it.cosigner) }
        val balance = c.balance.longValueExact()

        if (c.role == ChatRole.BUYER) {
            // Plan 6 Task 17: a set paying the buyer's own payout only when this device pinned that address.
            val payoutPinned = c.own.payout?.address == c.signedTerms.payout
            if (route(SettlementKind.RELEASE)) return payoutPinned
            if (route(SettlementKind.LAPSE_REFUND)) return state == "lapsed" && balance < sellerFunds
            if (route(SettlementKind.BUYER_CANCEL)) return state in BUYER_CANCEL_STATES && c.trade.paidAt == null
            if (route(SettlementKind.MUTUAL_CANCEL)) return state == "settling" && c.trade.settling == "mutual-cancel" && c.trade.paidAt == null
            if (state == "disputed" && isShape(SettlementKind.DISPUTE_BUYER, ChatRole.MOD, ChatRole.BUYER) && ruled(c, o, ChatRole.BUYER)) return payoutPinned
            // Owner 26 Nov: the losing side may co-sign too, but only the exact set the ruling fixed (no pin: it pays the seller).
            return state == "disputed" && isShape(SettlementKind.DISPUTE_SELLER, ChatRole.MOD, ChatRole.BUYER) && ruled(c, o, ChatRole.SELLER)
        }
        if (route(SettlementKind.RELEASE)) return state in RELEASE_STATES
        if (route(SettlementKind.LAPSE_REFUND)) return state == "lapsed"
        if (route(SettlementKind.AUTO_REFUND)) return state == "settling" && c.trade.settling == "auto-refund" && c.trade.paidAt == null
        if (route(SettlementKind.MUTUAL_CANCEL)) return true
        if (state == "disputed" && isShape(SettlementKind.DISPUTE_SELLER, ChatRole.MOD, ChatRole.SELLER) && ruled(c, o, ChatRole.SELLER)) return true
        return state == "disputed" && isShape(SettlementKind.DISPUTE_BUYER, ChatRole.MOD, ChatRole.SELLER) && ruled(c, o, ChatRole.BUYER)
    }

    /**
     * Haveno finding 2: the outcome is the verified statement's own payout set, for this trade, escrow,
     * round 1 or 2 and this winner, signed under the pinned moderation key.
     */
    private fun ruled(c: PolicyContext, o: Outcome, winner: ChatRole): Boolean {
        val r = c.ruling ?: return false
        // Review N2: the escrow address is this side's own party's, on this trade's escrow channel.
        val channel = runCatching { ChatProtocolV2.channelFor(r.code, "escrow") }.getOrNull() ?: return false
        if (r.escrow.channel != channel || r.escrow.role != c.role) return false
        val payouts = o.to.map { PayoutOutput(it.address, it.amountAtomic.longValueExact()) }
        return verifyRulingStatement(r.statement, r.sig, r.modSigningPublic, r.code, r.escrow.address, winner.wire, payouts) is RulingStatementCheck.Ok
    }
}
