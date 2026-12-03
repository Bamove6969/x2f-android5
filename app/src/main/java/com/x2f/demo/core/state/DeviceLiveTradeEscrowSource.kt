package com.x2f.demo.core.state

import com.x2f.demo.core.escrow.LocalEscrowStore
import com.x2f.demo.core.escrow.SignTxResult
import com.x2f.demo.core.security.EscrowOutcome

/**
 * [LiveTradeEscrowSource] over this device's own escrow records ([LocalEscrowStore], KeystoreVault).
 *
 * Follows web apps/web/src/escrow/runtime.ts as far as Android holds the data:
 *  - [localFacts]: the record's escrow address, own address, fiat total and first recorded winner; null
 *    when this device holds no record for the trade, or holds it for the other role. `payoutPinned` is
 *    always false here: the buyer's comes only from PayoutPinStore (LiveTradeViewModel), as on the web
 *    (`payoutPins.isPinned(rec.ownAddress)`), and nothing else may claim a pin.
 *  - `settlement` is always null: the payout set needs the signed trade.terms from a verified attestation
 *    (web runtime `verifyAttestation`, policy.ts `PolicyContext`) and the wallet's balance, and Android
 *    has neither yet. With no [SettlementFacts] the room signs nothing (`no-settlement-facts`).
 *  - [pendingSettlement] is always null and [handOff] refuses: the unsigned tx set comes from the party's
 *    multisig session over the relay (packages/escrow party.ts), which Android does not run.
 *  - [recordPaid] / [recordRulingWinner]: the web's `paidSeen = true` and `rulingWinner` (first one wins).
 */
class DeviceLiveTradeEscrowSource(private val store: LocalEscrowStore) : LiveTradeEscrowSource {

    override suspend fun localFacts(tradeCode: String, role: String): LocalEscrowFacts? {
        val r = store.read(tradeCode) ?: return null
        if (r.role != role) return null
        return LocalEscrowFacts(
            escrowAddress = r.escrowAddress,
            ownPayoutAddress = r.ownAddress,
            payoutPinned = false,
            firstRecordedWinner = r.rulingWinner,
            deviceFiatCents = r.deviceFiatCents,
            settlement = null,
        )
    }

    override suspend fun pendingSettlement(tradeCode: String, outcome: EscrowOutcome): UnsignedSettlement? = null

    override suspend fun handOff(tradeCode: String, outcome: EscrowOutcome, signed: SignTxResult.Signed) {
        throw UnsupportedOperationException("no multisig session on this device")
    }

    override suspend fun recordPaid(tradeCode: String, fiatCents: String) = store.recordPaid(tradeCode, fiatCents)

    override suspend fun recordRulingWinner(tradeCode: String, winner: String) = store.recordRulingWinner(tradeCode, winner)

    override fun toString(): String = "DeviceLiveTradeEscrowSource"
}
