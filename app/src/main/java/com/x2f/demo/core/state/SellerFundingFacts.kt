package com.x2f.demo.core.state

import com.x2f.demo.core.crypto.AttestedTerms
import java.math.BigInteger

/*
 * What the escrow run tells the seller to fund (web TradeFund `planOf(escrow.deal, sellerLien, sellerOwed)`), worked out
 * from the attestation this device VERIFIED (whose deal, lien recovery and owed fee equal the ones it confirmed at take).
 * Never from the API's `funding.sellerFundsAtomic`, which is only compared with it (SellerFunding.kt).
 */

/** What the seller funds, from the verified attested terms (web `escrowPlan(deal, sellerLien, sellerOwed)`). */
data class SellerFundingFacts(
    /** `seller` | `buyer`: the attested deal's poster. */
    val poster: String,
    /** The whole amount the escrow must hold: amount at take + the poster's 1% fee (seller's ad) + lien extra + owed fee. */
    val fundsAtomic: BigInteger,
    val feeAtomic: BigInteger,
    val sellerLienRecoveryAtomic: BigInteger,
    val sellerFeeOwedAtomic: BigInteger,
)

/** escrowPlan over attested [terms] (packages/trade money.ts); null without terms or for a plan it refuses (fail closed). */
fun sellerFundingOf(terms: AttestedTerms?): SellerFundingFacts? {
    terms ?: return null
    val d = terms.deal
    val take = d.takeAmountAtomic
    val lien = terms.sellerLienRecovery?.amountAtomic ?: BigInteger.ZERO
    val owed = terms.sellerFeeOwedAtomic ?: BigInteger.ZERO
    if (take.signum() <= 0 || lien.signum() < 0 || owed.signum() < 0) return null
    if (d.poster != "seller" && d.poster != "buyer") return null
    val fee = feeFor(take)
    val funds = take + (if (d.poster == "seller") fee else BigInteger.ZERO) + lien + owed
    return SellerFundingFacts(d.poster, funds, fee, lien, owed)
}
