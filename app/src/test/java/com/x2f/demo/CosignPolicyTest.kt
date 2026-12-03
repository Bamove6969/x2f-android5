package com.x2f.demo

import com.x2f.demo.core.security.CosignDecision
import com.x2f.demo.core.security.EscrowOutcome
import com.x2f.demo.core.security.PayoutOutput
import com.x2f.demo.core.security.VerifiedRuling
import com.x2f.demo.core.security.evaluateCosign
import com.x2f.demo.core.security.shouldPromptPayoutConfirmation
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class CosignPolicyTest {

    private val tradeCode = "AB12-CD34-EF56-GH78"
    private val escrowAddress = "4EscrowMultisigAddress1111111111111111111111111111111111111111111111111111111111111111111111111"
    private val buyerAddress = "8BuyerPayoutSubaddress1111111111111111111111111111111111111111111111111111111111111111111111111"
    private val sellerAddress = "4SellerRefundAddress111111111111111111111111111111111111111111111111111111111111111111111111111"
    private val feeAddress = "4FeeWalletAddress111111111111111111111111111111111111111111111111111111111111111111111111111111"

    private val buyerReleaseOutputs = listOf(
        PayoutOutput(buyerAddress, 1_250_000_000_000L),
        PayoutOutput(feeAddress, 12_500_000_000L),
    )

    private val sellerRefundOutputs = listOf(
        PayoutOutput(sellerAddress, 1_262_500_000_000L),
    )

    private val splitOutputs = listOf(
        PayoutOutput(buyerAddress, 625_000_000_000L),
        PayoutOutput(sellerAddress, 625_000_000_000L),
        PayoutOutput(feeAddress, 12_500_000_000L),
    )

    private fun verifiedRuling(
        tradeCode: String = this.tradeCode,
        escrowAddress: String = this.escrowAddress,
        round: Int = 1,
        winner: String = "buyer",
        signatureVerified: Boolean = true,
        payouts: List<PayoutOutput> = buyerReleaseOutputs,
    ) = VerifiedRuling(
        tradeCode = tradeCode,
        escrowAddress = escrowAddress,
        round = round,
        winner = winner,
        signatureVerified = signatureVerified,
        payouts = payouts,
    )

    // --- Release & Seller Refunds ---

    @Test
    fun buyerAllowsReleaseWhenPayoutPinned() {
        val decision = evaluateCosign(
            outcome = EscrowOutcome.RELEASE,
            ownRole = "buyer",
            ownPayoutAddress = buyerAddress,
            payoutPinned = true,
            outputs = buyerReleaseOutputs,
            ruling = null,
            expectedTradeCode = tradeCode,
            expectedEscrowAddress = escrowAddress,
            firstRecordedWinner = null,
        )
        assertEquals(CosignDecision.Allow, decision)
    }

    @Test
    fun buyerRejectsReleaseWhenPayoutNotPinned() {
        val decision = evaluateCosign(
            outcome = EscrowOutcome.RELEASE,
            ownRole = "buyer",
            ownPayoutAddress = buyerAddress,
            payoutPinned = false,
            outputs = buyerReleaseOutputs,
            ruling = null,
            expectedTradeCode = tradeCode,
            expectedEscrowAddress = escrowAddress,
            firstRecordedWinner = null,
        )
        assertEquals(CosignDecision.Reject("payout-not-confirmed"), decision)
    }

    @Test
    fun buyerRejectsReleaseWhenOwnAddressNotPaid() {
        val decision = evaluateCosign(
            outcome = EscrowOutcome.RELEASE,
            ownRole = "buyer",
            ownPayoutAddress = buyerAddress,
            payoutPinned = true,
            outputs = sellerRefundOutputs,
            ruling = null,
            expectedTradeCode = tradeCode,
            expectedEscrowAddress = escrowAddress,
            firstRecordedWinner = null,
        )
        assertEquals(CosignDecision.Reject("missing-buyer-payout"), decision)
    }

    @Test
    fun sellerAllowsReleaseRegardlessOfBuyerPin() {
        val decision = evaluateCosign(
            outcome = EscrowOutcome.RELEASE,
            ownRole = "seller",
            ownPayoutAddress = sellerAddress,
            payoutPinned = false,
            outputs = buyerReleaseOutputs,
            ruling = null,
            expectedTradeCode = tradeCode,
            expectedEscrowAddress = escrowAddress,
            firstRecordedWinner = null,
        )
        assertEquals(CosignDecision.Allow, decision)
    }

    @Test
    fun buyerAllowsMutualCancelAndRefundWithoutPinnedPayout() {
        for (outcome in listOf(EscrowOutcome.MUTUAL_CANCEL, EscrowOutcome.REFUND)) {
            val decision = evaluateCosign(
                outcome = outcome,
                ownRole = "buyer",
                ownPayoutAddress = buyerAddress,
                payoutPinned = false,
                outputs = sellerRefundOutputs,
                ruling = null,
                expectedTradeCode = tradeCode,
                expectedEscrowAddress = escrowAddress,
                firstRecordedWinner = null,
            )
            assertEquals("Expected Allow for $outcome", CosignDecision.Allow, decision)
        }
    }

    @Test
    fun sellerRejectsRefundNotPayingSellerAddress() {
        val decision = evaluateCosign(
            outcome = EscrowOutcome.REFUND,
            ownRole = "seller",
            ownPayoutAddress = sellerAddress,
            payoutPinned = false,
            outputs = buyerReleaseOutputs,
            ruling = null,
            expectedTradeCode = tradeCode,
            expectedEscrowAddress = escrowAddress,
            firstRecordedWinner = null,
        )
        assertEquals(CosignDecision.Reject("missing-seller-payout"), decision)
    }

    // --- Dispute Rulings ---

    @Test
    fun buyerAllowsVerifiedDisputeBuyerWhenPinned() {
        val ruling = verifiedRuling(winner = "buyer", payouts = buyerReleaseOutputs)
        val decision = evaluateCosign(
            outcome = EscrowOutcome.DISPUTE_BUYER,
            ownRole = "buyer",
            ownPayoutAddress = buyerAddress,
            payoutPinned = true,
            outputs = buyerReleaseOutputs,
            ruling = ruling,
            expectedTradeCode = tradeCode,
            expectedEscrowAddress = escrowAddress,
            firstRecordedWinner = null,
        )
        assertEquals(CosignDecision.Allow, decision)
    }

    @Test
    fun buyerRejectsVerifiedDisputeBuyerWhenNotPinned() {
        val ruling = verifiedRuling(winner = "buyer", payouts = buyerReleaseOutputs)
        val decision = evaluateCosign(
            outcome = EscrowOutcome.DISPUTE_BUYER,
            ownRole = "buyer",
            ownPayoutAddress = buyerAddress,
            payoutPinned = false,
            outputs = buyerReleaseOutputs,
            ruling = ruling,
            expectedTradeCode = tradeCode,
            expectedEscrowAddress = escrowAddress,
            firstRecordedWinner = null,
        )
        assertEquals(CosignDecision.Reject("payout-not-confirmed"), decision)
    }

    @Test
    fun losingBuyerAllowsVerifiedDisputeSellerWithoutPinnedPayoutInRound1AndRound2() {
        for (round in listOf(1, 2)) {
            val ruling = verifiedRuling(round = round, winner = "seller", payouts = sellerRefundOutputs)
            val decision = evaluateCosign(
                outcome = EscrowOutcome.DISPUTE_SELLER,
                ownRole = "buyer",
                ownPayoutAddress = buyerAddress,
                payoutPinned = false,
                outputs = sellerRefundOutputs,
                ruling = ruling,
                expectedTradeCode = tradeCode,
                expectedEscrowAddress = escrowAddress,
                firstRecordedWinner = "seller",
            )
            assertEquals("Expected Allow for round $round", CosignDecision.Allow, decision)
        }
    }

    @Test
    fun disputeSplitRequiresPinForBuyerWhenPaidAndAllowsWhenPinned() {
        val ruling = verifiedRuling(winner = "split", payouts = splitOutputs)
        val rejected = evaluateCosign(
            outcome = EscrowOutcome.DISPUTE_SPLIT,
            ownRole = "buyer",
            ownPayoutAddress = buyerAddress,
            payoutPinned = false,
            outputs = splitOutputs,
            ruling = ruling,
            expectedTradeCode = tradeCode,
            expectedEscrowAddress = escrowAddress,
            firstRecordedWinner = null,
        )
        assertEquals(CosignDecision.Reject("payout-not-confirmed"), rejected)

        val allowed = evaluateCosign(
            outcome = EscrowOutcome.DISPUTE_SPLIT,
            ownRole = "buyer",
            ownPayoutAddress = buyerAddress,
            payoutPinned = true,
            outputs = splitOutputs,
            ruling = ruling,
            expectedTradeCode = tradeCode,
            expectedEscrowAddress = escrowAddress,
            firstRecordedWinner = null,
        )
        assertEquals(CosignDecision.Allow, allowed)
    }

    // --- Hard Rejections ---

    @Test
    fun hardRejectsMissingRulingForDispute() {
        val decision = evaluateCosign(
            outcome = EscrowOutcome.DISPUTE_BUYER,
            ownRole = "buyer",
            ownPayoutAddress = buyerAddress,
            payoutPinned = true,
            outputs = buyerReleaseOutputs,
            ruling = null,
            expectedTradeCode = tradeCode,
            expectedEscrowAddress = escrowAddress,
            firstRecordedWinner = null,
        )
        assertEquals(CosignDecision.Reject("missing-ruling"), decision)
    }

    @Test
    fun hardRejectsUnverifiedRulingSignature() {
        val ruling = verifiedRuling(signatureVerified = false, winner = "buyer", payouts = buyerReleaseOutputs)
        val decision = evaluateCosign(
            outcome = EscrowOutcome.DISPUTE_BUYER,
            ownRole = "buyer",
            ownPayoutAddress = buyerAddress,
            payoutPinned = true,
            outputs = buyerReleaseOutputs,
            ruling = ruling,
            expectedTradeCode = tradeCode,
            expectedEscrowAddress = escrowAddress,
            firstRecordedWinner = null,
        )
        assertEquals(CosignDecision.Reject("unverified-ruling-signature"), decision)
    }

    @Test
    fun hardRejectsMismatchedTradeCode() {
        val ruling = verifiedRuling(tradeCode = "ZZZZ-YYYY-XXXX-WWWW", winner = "buyer", payouts = buyerReleaseOutputs)
        val decision = evaluateCosign(
            outcome = EscrowOutcome.DISPUTE_BUYER,
            ownRole = "buyer",
            ownPayoutAddress = buyerAddress,
            payoutPinned = true,
            outputs = buyerReleaseOutputs,
            ruling = ruling,
            expectedTradeCode = tradeCode,
            expectedEscrowAddress = escrowAddress,
            firstRecordedWinner = null,
        )
        assertEquals(CosignDecision.Reject("trade-code-mismatch"), decision)
    }

    @Test
    fun hardRejectsMismatchedEscrowAddress() {
        val ruling = verifiedRuling(escrowAddress = "4WrongEscrowAddress", winner = "buyer", payouts = buyerReleaseOutputs)
        val decision = evaluateCosign(
            outcome = EscrowOutcome.DISPUTE_BUYER,
            ownRole = "buyer",
            ownPayoutAddress = buyerAddress,
            payoutPinned = true,
            outputs = buyerReleaseOutputs,
            ruling = ruling,
            expectedTradeCode = tradeCode,
            expectedEscrowAddress = escrowAddress,
            firstRecordedWinner = null,
        )
        assertEquals(CosignDecision.Reject("escrow-address-mismatch"), decision)
    }

    @Test
    fun hardRejectsWinnerFlipAgainstFirstRecordedWinner() {
        val ruling = verifiedRuling(round = 2, winner = "seller", payouts = sellerRefundOutputs)
        val decision = evaluateCosign(
            outcome = EscrowOutcome.DISPUTE_SELLER,
            ownRole = "buyer",
            ownPayoutAddress = buyerAddress,
            payoutPinned = false,
            outputs = sellerRefundOutputs,
            ruling = ruling,
            expectedTradeCode = tradeCode,
            expectedEscrowAddress = escrowAddress,
            firstRecordedWinner = "buyer",
        )
        assertEquals(CosignDecision.Reject("ruling-winner-flip"), decision)
    }

    @Test
    fun hardRejectsInvalidRoundAndTamperedOutputs() {
        val badRound = verifiedRuling(round = 3, winner = "buyer", payouts = buyerReleaseOutputs)
        assertEquals(
            CosignDecision.Reject("invalid-ruling-round"),
            evaluateCosign(
                outcome = EscrowOutcome.DISPUTE_BUYER,
                ownRole = "buyer",
                ownPayoutAddress = buyerAddress,
                payoutPinned = true,
                outputs = buyerReleaseOutputs,
                ruling = badRound,
                expectedTradeCode = tradeCode,
                expectedEscrowAddress = escrowAddress,
                firstRecordedWinner = null,
            ),
        )

        val ruling = verifiedRuling(winner = "buyer", payouts = buyerReleaseOutputs)
        val tamperedOutputs = listOf(
            PayoutOutput(buyerAddress, 1_249_999_999_999L),
            PayoutOutput(feeAddress, 12_500_000_001L),
        )
        assertEquals(
            CosignDecision.Reject("ruling-outputs-mismatch"),
            evaluateCosign(
                outcome = EscrowOutcome.DISPUTE_BUYER,
                ownRole = "buyer",
                ownPayoutAddress = buyerAddress,
                payoutPinned = true,
                outputs = tamperedOutputs,
                ruling = ruling,
                expectedTradeCode = tradeCode,
                expectedEscrowAddress = escrowAddress,
                firstRecordedWinner = null,
            ),
        )
    }

    @Test
    fun hardRejectsInvalidRoleBlankAddressAndNonPositiveOutputs() {
        assertEquals(
            CosignDecision.Reject("invalid-role"),
            evaluateCosign(
                outcome = EscrowOutcome.RELEASE,
                ownRole = "mod",
                ownPayoutAddress = buyerAddress,
                payoutPinned = true,
                outputs = buyerReleaseOutputs,
                ruling = null,
                expectedTradeCode = tradeCode,
                expectedEscrowAddress = escrowAddress,
                firstRecordedWinner = null,
            ),
        )
        assertEquals(
            CosignDecision.Reject("missing-own-address"),
            evaluateCosign(
                outcome = EscrowOutcome.RELEASE,
                ownRole = "buyer",
                ownPayoutAddress = "   ",
                payoutPinned = true,
                outputs = buyerReleaseOutputs,
                ruling = null,
                expectedTradeCode = tradeCode,
                expectedEscrowAddress = escrowAddress,
                firstRecordedWinner = null,
            ),
        )
        assertEquals(
            CosignDecision.Reject("invalid-outputs"),
            evaluateCosign(
                outcome = EscrowOutcome.RELEASE,
                ownRole = "buyer",
                ownPayoutAddress = buyerAddress,
                payoutPinned = true,
                outputs = listOf(PayoutOutput(buyerAddress, 0L)),
                ruling = null,
                expectedTradeCode = tradeCode,
                expectedEscrowAddress = escrowAddress,
                firstRecordedWinner = null,
            ),
        )
    }

    // --- shouldPromptPayoutConfirmation ---

    @Test
    fun payoutPromptFalseForRound1AndRound2VerifiedSellerRulingsNotPayingBuyer() {
        val round1Seller = verifiedRuling(round = 1, winner = "seller", payouts = sellerRefundOutputs)
        val round2Seller = verifiedRuling(round = 2, winner = "seller", payouts = sellerRefundOutputs)

        assertFalse(
            shouldPromptPayoutConfirmation(
                ownRole = "buyer",
                ownPayoutAddress = buyerAddress,
                payoutPinned = false,
                ruling = round1Seller,
            ),
        )
        assertFalse(
            shouldPromptPayoutConfirmation(
                ownRole = "buyer",
                ownPayoutAddress = buyerAddress,
                payoutPinned = false,
                ruling = round2Seller,
            ),
        )
    }

    @Test
    fun payoutPromptTrueForUnverifiedSellerRulingFailClosed() {
        val unverifiedSeller = verifiedRuling(
            round = 2,
            winner = "seller",
            signatureVerified = false,
            payouts = sellerRefundOutputs,
        )
        assertTrue(
            shouldPromptPayoutConfirmation(
                ownRole = "buyer",
                ownPayoutAddress = buyerAddress,
                payoutPinned = false,
                ruling = unverifiedSeller,
            ),
        )
    }

    @Test
    fun payoutPromptTrueForBuyerPayingRulingsAndNormalReleaseWhenNotPinned() {
        val buyerRuling = verifiedRuling(round = 1, winner = "buyer", payouts = buyerReleaseOutputs)
        val splitPayingBuyer = verifiedRuling(round = 1, winner = "split", payouts = splitOutputs)
        val sellerRulingPayingBuyer = verifiedRuling(round = 2, winner = "seller", payouts = splitOutputs)

        assertTrue(shouldPromptPayoutConfirmation("buyer", buyerAddress, payoutPinned = false, ruling = null))
        assertTrue(shouldPromptPayoutConfirmation("buyer", buyerAddress, payoutPinned = false, ruling = buyerRuling))
        assertTrue(shouldPromptPayoutConfirmation("buyer", buyerAddress, payoutPinned = false, ruling = splitPayingBuyer))
        assertTrue(shouldPromptPayoutConfirmation("buyer", buyerAddress, payoutPinned = false, ruling = sellerRulingPayingBuyer))
    }

    @Test
    fun payoutPromptFalseWhenAlreadyPinnedOrSellerRole() {
        val buyerRuling = verifiedRuling(round = 1, winner = "buyer", payouts = buyerReleaseOutputs)

        assertFalse(shouldPromptPayoutConfirmation("buyer", buyerAddress, payoutPinned = true, ruling = null))
        assertFalse(shouldPromptPayoutConfirmation("buyer", buyerAddress, payoutPinned = true, ruling = buyerRuling))
        assertFalse(shouldPromptPayoutConfirmation("seller", sellerAddress, payoutPinned = false, ruling = null))
        assertFalse(shouldPromptPayoutConfirmation("buyer", "", payoutPinned = false, ruling = null))
    }
}
