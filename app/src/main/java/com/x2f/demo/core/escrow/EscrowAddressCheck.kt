package com.x2f.demo.core.escrow

import com.x2f.demo.core.crypto.AttestationContext
import com.x2f.demo.core.crypto.ChatProtocolV2
import com.x2f.demo.core.crypto.ChatRole
import com.x2f.demo.core.crypto.VerifiedAttestation
import com.x2f.demo.core.crypto.MoneroAddressPrefixes
import com.x2f.demo.core.crypto.isChecksummedMoneroStandardAddress
import com.x2f.demo.core.crypto.isValidMoneroAddress

/**
 * The gate between the escrow party and [LocalEscrowRecord]: the escrow address this device's own wallet
 * derived ([DerivedEscrowAddress], only [EscrowParty] makes one, after both peers confirmed it) is checked
 * against the moderator-attested terms this device verified and the trade the user confirmed, and only then
 * written. Nothing here reads a peer's message, the API's trade view or any other address source: the
 * attestation carries no escrow address (the web shows check words over the attested participants and the
 * derived address instead, packages/trade/src/checkWords.ts), so what can be checked is that the address
 * belongs to THIS trade's party and is a real escrow, not someone's payout wallet.
 */
class EscrowAddressException(val code: String) : Exception(code) {
    companion object {
        /** A chat attestation, or one without terms. */
        const val NOT_A_TRADE = "not-a-trade"
        /** The party ran on another trade's escrow channel, or the confirmed trade is another code. */
        const val WRONG_TRADE = "wrong-trade"
        /** The party's, the attestation's and the confirmed trade's roles differ, or not a trader. */
        const val WRONG_ROLE = "wrong-role"
        /** The confirmed own address is not the attested one (buyer payout / seller refund). */
        const val OWN_ADDRESS_MISMATCH = "own-address-mismatch"
        /** Not a standard (primary) Monero address of the build's network, as a 2-of-3 multisig wallet's is. */
        const val BAD_ESCROW_ADDRESS = "bad-escrow-address"
        /** The escrow address is one of the attested payout, refund or lien addresses. */
        const val ESCROW_IS_PAYOUT = "escrow-is-payout"
        /** A record for the trade already names another escrow address (or role, or own address): never replaced. */
        const val ESCROW_DIFFERS = "escrow-address-differs"
    }
}

object EscrowAddressCheck {
    private const val STANDARD_ADDRESS_LEN = 95

    /**
     * The record to write for [derived], or throws [EscrowAddressException] with the first refusal. The escrow
     * address must be a standard (primary) address of [network], the network the build's wallets are made for, whose
     * Base58 payload carries that network's standard tag and a valid Keccak-256 checksum: a subaddress, an integrated
     * address, an address of another network or one with a typo is [EscrowAddressException.BAD_ESCROW_ADDRESS].
     */
    fun check(
        derived: DerivedEscrowAddress,
        attestation: VerifiedAttestation,
        confirmed: ConfirmedTradeRecord,
        network: MoneroNetwork = MoneroNetwork.MAINNET,
    ): LocalEscrowRecord {
        fun refuse(code: String): Nothing = throw EscrowAddressException(code)
        val terms = attestation.terms
        if (attestation.context != AttestationContext.TRADE || terms == null) refuse(EscrowAddressException.NOT_A_TRADE)
        val channel = ChatProtocolV2.channelFor(attestation.trade, "escrow")
        if (confirmed.code != attestation.trade || derived.channel != channel || attestation.channels["escrow"] != channel) refuse(EscrowAddressException.WRONG_TRADE)
        val role = derived.role
        if ((role != ChatRole.BUYER && role != ChatRole.SELLER) || role != attestation.role || confirmed.role != role.wire) refuse(EscrowAddressException.WRONG_ROLE)
        val attestedOwn = if (role == ChatRole.BUYER) terms.buyerPayout else terms.sellerRefund
        if (confirmed.ownAddress != attestedOwn) refuse(EscrowAddressException.OWN_ADDRESS_MISMATCH)
        val address = derived.address
        val primary = MoneroAddressPrefixes.of(network).standard
        // Beyond the web (party.ts only requires the three parties to agree on the address): the address must also
        // decode to the build network's standard tag with a valid Keccak checksum (fail closed).
        if (address.length != STANDARD_ADDRESS_LEN || address[0] != primary || !isValidMoneroAddress(address, network) ||
            !isChecksummedMoneroStandardAddress(address, network)
        ) {
            refuse(EscrowAddressException.BAD_ESCROW_ADDRESS)
        }
        val payouts = listOfNotNull(terms.buyerPayout, terms.sellerRefund, terms.lienRecovery?.address, terms.sellerLienRecovery?.address, confirmed.ownAddress)
        if (address in payouts) refuse(EscrowAddressException.ESCROW_IS_PAYOUT)
        return LocalEscrowRecord(code = confirmed.code, role = role.wire, escrowAddress = address, ownAddress = confirmed.ownAddress)
    }

    /**
     * [check] (on [network]), then write the record, once: an existing record for the trade with the same role, escrow and
     * own address is kept as it is (its paid / ruling marks included); one with any other is refused
     * ([EscrowAddressException.ESCROW_DIFFERS]) and nothing is written. Store failures throw
     * [LocalEscrowException].
     */
    suspend fun commit(
        store: LocalEscrowStore,
        derived: DerivedEscrowAddress,
        attestation: VerifiedAttestation,
        confirmed: ConfirmedTradeRecord,
        network: MoneroNetwork = MoneroNetwork.MAINNET,
    ): LocalEscrowRecord {
        val record = check(derived, attestation, confirmed, network)
        // The read and the write happen under the store's lock: of two commits, one writes and the other
        // sees its record (never an overwrite).
        val existing = store.putIfAbsent(record) ?: return record
        if (existing.role == record.role && existing.escrowAddress == record.escrowAddress && existing.ownAddress == record.ownAddress) return existing
        throw EscrowAddressException(EscrowAddressException.ESCROW_DIFFERS)
    }
}
