package com.x2f.demo

import com.x2f.demo.core.crypto.AttestationContext
import com.x2f.demo.core.crypto.AttestedDeal
import com.x2f.demo.core.crypto.AttestedTerms
import com.x2f.demo.core.crypto.ChatIdentity
import com.x2f.demo.core.crypto.ChatParticipants
import com.x2f.demo.core.crypto.ChatProtocolV2
import com.x2f.demo.core.crypto.ChatRole
import com.x2f.demo.core.crypto.VerifiedAttestation
import com.x2f.demo.core.escrow.EscrowPartyChannel
import com.x2f.demo.core.escrow.EscrowTransport
import com.x2f.demo.core.escrow.SignalsVault
import com.x2f.demo.core.escrow.StagingEscrowWalletEngine
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test
import java.math.BigInteger
import java.security.MessageDigest

/**
 * [EscrowPartyChannel.forAttestation] builds a party only from a verified trade attestation for a trader
 * whose escrow channel is channelFor(code, 'escrow'): a chat attestation, a moderator, another channel
 * binding or another identity is refused before anything is sent or stored.
 */
class EscrowPartyChannelAttestationTest {
    private val code = "ABCD-EFGH-JKMN-PQRS"
    private val escrowChannel = ChatProtocolV2.channelFor(code, "escrow")
    private val ids = listOf("buyer", "seller", "mod").associateWith { ChatIdentity.fromSeed(MessageDigest.getInstance("SHA-256").digest("for-attestation/$it".toByteArray())) }
    private val participants = ChatParticipants(ids.getValue("buyer").publicKeys, ids.getValue("seller").publicKeys, ids.getValue("mod").publicKeys)
    private val terms = AttestedTerms(
        deal = AttestedDeal("seller", BigInteger("250000000000"), "USD", BigInteger("15234"), BigInteger("4000"), "sepa", "0".repeat(64)),
        payWindowMin = 60,
        buyerPayout = "4" + "B".repeat(94),
        sellerRefund = "8" + "S".repeat(94),
    )

    private fun attestation(
        role: ChatRole = ChatRole.BUYER,
        context: AttestationContext = AttestationContext.TRADE,
        t: AttestedTerms? = terms,
        channels: Map<String, String> = mapOf("escrow" to escrowChannel, "signals" to ChatProtocolV2.channelFor(code, "signals")),
    ) = VerifiedAttestation(
        trade = code, context = context, role = role, participants = participants, channels = channels,
        issuedAt = "2026-12-01T00:00:00.000Z", issuedAtMs = 0, terms = t, attestation = JsonObject(emptyMap()), sig = "",
    )

    private class Vault : SignalsVault {
        val values = mutableMapOf<String, String>()
        override fun read(key: String): String? = values[key]
        override fun contains(key: String): Boolean = values.containsKey(key)
        override fun write(key: String, value: String) { values[key] = value }
    }

    private class Transport : EscrowTransport {
        val sent = mutableListOf<JsonObject>()
        var closed = false
        override fun send(envelope: JsonObject) { sent += envelope }
        override suspend fun next(): JsonElement = error("not read")
        override fun onReconnect(cb: () -> Unit) {}
        override fun close() { closed = true }
    }

    private fun build(a: VerifiedAttestation, me: ChatIdentity = ids.getValue(a.role.wire), vault: Vault = Vault(), transport: Transport = Transport()) =
        EscrowPartyChannel.forAttestation(a, me, StagingEscrowWalletEngine(), vault, transport)

    private fun refused(message: String, a: VerifiedAttestation, me: ChatIdentity = ids.getValue(a.role.wire)) {
        val vault = Vault()
        val transport = Transport()
        try {
            build(a, me, vault, transport)
            fail("expected refusal: $message")
        } catch (e: IllegalArgumentException) {
            assertTrue("${e.message} should contain $message", e.message!!.contains(message))
        }
        assertTrue(vault.values.isEmpty())
        assertTrue(transport.sent.isEmpty())
    }

    @Test
    fun aTradersVerifiedTradeAttestationBuildsItsParty() {
        for (role in listOf(ChatRole.BUYER, ChatRole.SELLER)) {
            val c = build(attestation(role = role))
            assertEquals(role, c.party.role)
            assertEquals(escrowChannel, c.party.channel)
        }
    }

    @Test
    fun aChannelBindingMismatchIsRefused() {
        val signals = ChatProtocolV2.channelFor(code, "signals")
        val otherTrade = ChatProtocolV2.channelFor("WXYZ-2345-6789-ABCD", "escrow")
        refused("channelFor(code, 'escrow')", attestation(channels = mapOf("escrow" to signals, "signals" to signals)))
        refused("channelFor(code, 'escrow')", attestation(channels = mapOf("escrow" to otherTrade, "signals" to signals)))
        refused("channelFor(code, 'escrow')", attestation(channels = mapOf("signals" to signals)))
    }

    @Test
    fun aModeratorRoleIsRefused() {
        refused("a trader's party", attestation(role = ChatRole.MOD))
    }

    @Test
    fun aChatContextAttestationIsRefused() {
        // Even with terms present, a chat-context attestation never runs a party.
        refused("not a trade attestation", attestation(context = AttestationContext.CHAT))
        refused("not a trade attestation", attestation(t = null))
    }

    @Test
    fun anIdentityOtherThanTheAttestedRolesIsRefused() {
        refused("identity is not this role's", attestation(role = ChatRole.BUYER), me = ids.getValue("seller"))
    }
}
