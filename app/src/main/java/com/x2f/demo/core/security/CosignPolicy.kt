package com.x2f.demo.core.security

/**
 * Settlement and dispute outcomes evaluated by the on-device co-signing gate.
 */
enum class EscrowOutcome {
    RELEASE,
    MUTUAL_CANCEL,
    REFUND,
    DISPUTE_BUYER,
    DISPUTE_SELLER,
    DISPUTE_SPLIT,
}

/**
 * A single Monero payout destination and atomic amount (piconero).
 */
data class PayoutOutput(
    val address: String,
    val atomicAmount: Long,
)

/**
 * Moderation ruling statement after on-device Ed25519 signature verification against
 * the pinned moderation public key, bound to trade code, escrow address, and round (1 or 2).
 */
data class VerifiedRuling(
    val tradeCode: String,
    val escrowAddress: String,
    val round: Int,
    val winner: String,
    val signatureVerified: Boolean,
    val payouts: List<PayoutOutput>,
)

/**
 * Result of evaluating whether this device may co-sign a settlement transaction.
 */
sealed class CosignDecision {
    data object Allow : CosignDecision()
    data class Reject(val reason: String) : CosignDecision()
}

private const val ROLE_BUYER = "buyer"
private const val ROLE_SELLER = "seller"
private const val WINNER_SPLIT = "split"

/**
 * On-device co-signing policy gate porting X2F's fail-closed invariants:
 * - Buyer-paying outcomes (RELEASE, DISPUTE_BUYER, or any split paying buyer) require
 *   `payoutPinned == true` and an output paying `ownPayoutAddress`.
 * - Seller-refund outcomes (MUTUAL_CANCEL, REFUND, DISPUTE_SELLER) never depend on the
 *   buyer's payout pin.
 * - Dispute outcomes require a device-verified ruling (`signatureVerified == true`),
 *   matching `expectedTradeCode` and `expectedEscrowAddress`, valid round (1 or 2),
 *   no winner flip relative to `firstRecordedWinner`, and exact payout output equality.
 */
fun evaluateCosign(
    outcome: EscrowOutcome,
    ownRole: String,
    ownPayoutAddress: String,
    payoutPinned: Boolean,
    outputs: List<PayoutOutput>,
    ruling: VerifiedRuling?,
    expectedTradeCode: String,
    expectedEscrowAddress: String,
    firstRecordedWinner: String?,
): CosignDecision {
    if (ownRole != ROLE_BUYER && ownRole != ROLE_SELLER) {
        return CosignDecision.Reject("invalid-role")
    }
    if (ownPayoutAddress.isBlank()) {
        return CosignDecision.Reject("missing-own-address")
    }
    if (outputs.isEmpty() || outputs.any { it.address.isBlank() || it.atomicAmount <= 0L }) {
        return CosignDecision.Reject("invalid-outputs")
    }

    return when (outcome) {
        EscrowOutcome.RELEASE -> evaluateRelease(ownRole, ownPayoutAddress, payoutPinned, outputs)
        EscrowOutcome.MUTUAL_CANCEL,
        EscrowOutcome.REFUND,
        -> evaluateSellerRefund(ownRole, ownPayoutAddress, outputs)

        EscrowOutcome.DISPUTE_BUYER,
        EscrowOutcome.DISPUTE_SELLER,
        EscrowOutcome.DISPUTE_SPLIT,
        -> evaluateDispute(
            outcome = outcome,
            ownRole = ownRole,
            ownPayoutAddress = ownPayoutAddress,
            payoutPinned = payoutPinned,
            outputs = outputs,
            ruling = ruling,
            expectedTradeCode = expectedTradeCode,
            expectedEscrowAddress = expectedEscrowAddress,
            firstRecordedWinner = firstRecordedWinner,
        )
    }
}

private fun evaluateRelease(
    ownRole: String,
    ownPayoutAddress: String,
    payoutPinned: Boolean,
    outputs: List<PayoutOutput>,
): CosignDecision {
    if (ownRole == ROLE_BUYER) {
        if (outputs.none { it.address == ownPayoutAddress }) {
            return CosignDecision.Reject("missing-buyer-payout")
        }
        if (!payoutPinned) {
            return CosignDecision.Reject("payout-not-confirmed")
        }
    }
    return CosignDecision.Allow
}

private fun evaluateSellerRefund(
    ownRole: String,
    ownPayoutAddress: String,
    outputs: List<PayoutOutput>,
): CosignDecision {
    if (ownRole == ROLE_SELLER && outputs.none { it.address == ownPayoutAddress }) {
        return CosignDecision.Reject("missing-seller-payout")
    }
    return CosignDecision.Allow
}

private fun evaluateDispute(
    outcome: EscrowOutcome,
    ownRole: String,
    ownPayoutAddress: String,
    payoutPinned: Boolean,
    outputs: List<PayoutOutput>,
    ruling: VerifiedRuling?,
    expectedTradeCode: String,
    expectedEscrowAddress: String,
    firstRecordedWinner: String?,
): CosignDecision {
    if (ruling == null) {
        return CosignDecision.Reject("missing-ruling")
    }
    if (!ruling.signatureVerified) {
        return CosignDecision.Reject("unverified-ruling-signature")
    }
    if (expectedTradeCode.isBlank() || ruling.tradeCode != expectedTradeCode) {
        return CosignDecision.Reject("trade-code-mismatch")
    }
    if (expectedEscrowAddress.isBlank() || ruling.escrowAddress != expectedEscrowAddress) {
        return CosignDecision.Reject("escrow-address-mismatch")
    }
    if (ruling.round !in 1..2) {
        return CosignDecision.Reject("invalid-ruling-round")
    }
    if (firstRecordedWinner != null && firstRecordedWinner != ruling.winner) {
        return CosignDecision.Reject("ruling-winner-flip")
    }

    val expectedWinner = when (outcome) {
        EscrowOutcome.DISPUTE_BUYER -> ROLE_BUYER
        EscrowOutcome.DISPUTE_SELLER -> ROLE_SELLER
        EscrowOutcome.DISPUTE_SPLIT -> WINNER_SPLIT
        else -> return CosignDecision.Reject("invalid-dispute-outcome")
    }
    if (ruling.winner != expectedWinner) {
        return CosignDecision.Reject("ruling-winner-mismatch")
    }
    if (outputs != ruling.payouts) {
        return CosignDecision.Reject("ruling-outputs-mismatch")
    }

    val paysOwnAddress = outputs.any { it.address == ownPayoutAddress }
    when (outcome) {
        EscrowOutcome.DISPUTE_BUYER -> {
            if (ownRole == ROLE_BUYER) {
                if (!paysOwnAddress) return CosignDecision.Reject("missing-buyer-payout")
                if (!payoutPinned) return CosignDecision.Reject("payout-not-confirmed")
            }
        }
        EscrowOutcome.DISPUTE_SELLER -> {
            if (ownRole == ROLE_SELLER && !paysOwnAddress) {
                return CosignDecision.Reject("missing-seller-payout")
            }
            if (ownRole == ROLE_BUYER && paysOwnAddress && !payoutPinned) {
                return CosignDecision.Reject("payout-not-confirmed")
            }
        }
        EscrowOutcome.DISPUTE_SPLIT -> {
            if (ownRole == ROLE_BUYER && paysOwnAddress && !payoutPinned) {
                return CosignDecision.Reject("payout-not-confirmed")
            }
        }
        else -> Unit
    }

    return CosignDecision.Allow
}

/**
 * Determines whether the buyer should be prompted to confirm/pin their payout address on this device.
 *
 * Returns `false` for:
 * - non-buyer roles, blank addresses, or already-pinned payout addresses
 * - both round-1 and round-2 device-verified seller rulings whose outputs do NOT pay `ownPayoutAddress`
 *
 * Returns `true` when `payoutPinned == false` for normal release, buyer-paying rulings,
 * or any unverified ruling (fail closed).
 */
fun shouldPromptPayoutConfirmation(
    ownRole: String,
    ownPayoutAddress: String,
    payoutPinned: Boolean,
    ruling: VerifiedRuling?,
): Boolean {
    if (ownRole != ROLE_BUYER || ownPayoutAddress.isBlank() || payoutPinned) {
        return false
    }
    if (ruling != null) {
        val verifiedSellerRulingNotPayingBuyer =
            ruling.signatureVerified &&
                ruling.winner == ROLE_SELLER &&
                ruling.round in 1..2 &&
                ruling.payouts.none { it.address == ownPayoutAddress }
        if (verifiedSellerRulingNotPayingBuyer) {
            return false
        }
    }
    return true
}
