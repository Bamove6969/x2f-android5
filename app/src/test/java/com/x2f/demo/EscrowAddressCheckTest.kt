package com.x2f.demo

import com.x2f.demo.core.crypto.AttestationContext
import com.x2f.demo.core.crypto.AttestedDeal
import com.x2f.demo.core.crypto.AttestedRecovery
import com.x2f.demo.core.crypto.AttestedTerms
import com.x2f.demo.core.crypto.ChatIdentity
import com.x2f.demo.core.crypto.ChatParticipants
import com.x2f.demo.core.crypto.ChatProtocolV2
import com.x2f.demo.core.crypto.ChatRole
import com.x2f.demo.core.crypto.VerifiedAttestation
import com.x2f.demo.core.escrow.ConfirmedDealRecord
import com.x2f.demo.core.escrow.ConfirmedTradeRecord
import com.x2f.demo.core.escrow.DerivedEscrowAddress
import com.x2f.demo.core.escrow.EscrowAddressCheck
import com.x2f.demo.core.escrow.EscrowAddressException
import com.x2f.demo.core.escrow.LocalEscrowRecord
import com.x2f.demo.core.escrow.LocalEscrowStore
import com.x2f.demo.core.escrow.LocalEscrowVault
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.JsonObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test
import java.math.BigInteger
import java.security.MessageDigest

/**
 * [EscrowAddressCheck]: the escrow address is written to [LocalEscrowRecord] only after the address this
 * device's own party derived is checked against the verified attestation and the confirmed trade, and only
 * once: a record naming another escrow address is never replaced.
 */
class EscrowAddressCheckTest {
    private val code = "ABCD-EFGH-JKMN-PQRS"
    private val channel = ChatProtocolV2.channelFor(code, "escrow")
    private val ids = listOf("buyer", "seller", "mod").map { ChatIdentity.fromSeed(MessageDigest.getInstance("SHA-256").digest("addr-check/$it".toByteArray())) }
    private val participants = ChatParticipants(ids[0].publicKeys, ids[1].publicKeys, ids[2].publicKeys)
    // Real checksummed standard addresses (apps/api/src/wallets/address.ts KNOWN_GOOD and monero-project vectors):
    // EscrowAddressCheck verifies the base58 Keccak checksum, so a made-up "4" + "J" * 94 is refused.
    private val escrow = MAINNET_A
    private val buyerPayout = MAINNET_C
    private val sellerRefund = "8" + "S".repeat(94)

    private fun terms(lien: String? = null) = AttestedTerms(
        deal = AttestedDeal("seller", BigInteger("250000000000"), "USD", BigInteger("15234"), BigInteger("4000"), "sepa", "0".repeat(64)),
        payWindowMin = 60,
        buyerPayout = buyerPayout,
        sellerRefund = sellerRefund,
        lienRecovery = lien?.let { AttestedRecovery(it, BigInteger("20000000000")) },
    )

    private fun attestation(role: ChatRole = ChatRole.BUYER, t: AttestedTerms? = terms(), context: AttestationContext = AttestationContext.TRADE, channels: Map<String, String>? = null) =
        VerifiedAttestation(
            trade = code, context = context, role = role, participants = participants,
            channels = channels ?: mapOf("escrow" to channel, "signals" to ChatProtocolV2.channelFor(code, "signals")),
            issuedAt = "2026-12-01T00:00:00.000Z", issuedAtMs = 0, terms = t, attestation = JsonObject(emptyMap()), sig = "",
        )

    private fun confirmed(role: String = "buyer", own: String = buyerPayout, c: String = code) =
        ConfirmedTradeRecord(code = c, role = role, ownAddress = own, deal = ConfirmedDealRecord("seller", "250000000000", "USD", "15234", "4000"))

    private fun derived(address: String = escrow, role: ChatRole = ChatRole.BUYER, ch: String = channel) = DerivedEscrowAddress(ch, role, address)

    private fun refused(code: String, block: () -> Unit) {
        try {
            block()
            fail("expected $code")
        } catch (e: EscrowAddressException) {
            assertEquals(code, e.code)
        }
    }

    private class FakeVault : LocalEscrowVault {
        val values = mutableMapOf<String, String>()
        override fun read(key: String): String? = values[key]
        override fun contains(key: String): Boolean = values.containsKey(key)
        override fun write(key: String, value: String) {
            values[key] = value
        }
    }

    @Test
    fun theDerivedAddressOfThisTradeIsAccepted() {
        val r = EscrowAddressCheck.check(derived(), attestation(), confirmed())
        assertEquals(LocalEscrowRecord(code = code, role = "buyer", escrowAddress = escrow, ownAddress = buyerPayout), r)
        val s = EscrowAddressCheck.check(derived(role = ChatRole.SELLER), attestation(ChatRole.SELLER), confirmed("seller", sellerRefund))
        assertEquals("seller", s.role)
        assertEquals(sellerRefund, s.ownAddress)
    }

    @Test
    fun theEscrowMustBeAPrimaryAddressOfTheBuildsNetwork() = runBlocking {
        val stagenet = com.x2f.demo.core.escrow.MoneroNetwork.STAGENET
        val mainnet = com.x2f.demo.core.escrow.MoneroNetwork.MAINNET
        val stagenetEscrow = STAGENET_A
        val r = EscrowAddressCheck.check(derived(stagenetEscrow), attestation(), confirmed(), stagenet)
        assertEquals(stagenetEscrow, r.escrowAddress)
        // A mainnet escrow on a stagenet build, and the reverse: refused.
        refused(EscrowAddressException.BAD_ESCROW_ADDRESS) { EscrowAddressCheck.check(derived(escrow), attestation(), confirmed(), stagenet) }
        refused(EscrowAddressException.BAD_ESCROW_ADDRESS) { EscrowAddressCheck.check(derived(stagenetEscrow), attestation(), confirmed(), mainnet) }
        refused(EscrowAddressException.BAD_ESCROW_ADDRESS) { EscrowAddressCheck.check(derived(stagenetEscrow), attestation(), confirmed()) }
        // Still never a subaddress or an integrated address of the build's own network.
        refused(EscrowAddressException.BAD_ESCROW_ADDRESS) { EscrowAddressCheck.check(derived("7" + "J".repeat(94)), attestation(), confirmed(), stagenet) }
        refused(EscrowAddressException.BAD_ESCROW_ADDRESS) { EscrowAddressCheck.check(derived("5" + "J".repeat(105)), attestation(), confirmed(), stagenet) }
        refused(EscrowAddressException.BAD_ESCROW_ADDRESS) { EscrowAddressCheck.check(derived("5" + "0".repeat(94)), attestation(), confirmed(), stagenet) }
        refused(EscrowAddressException.BAD_ESCROW_ADDRESS) { EscrowAddressCheck.check(derived("8" + "J".repeat(94)), attestation(), confirmed(), mainnet) }
        // commit checks on the network it is given, and writes only then.
        val store = LocalEscrowStore(FakeVault())
        refused(EscrowAddressException.BAD_ESCROW_ADDRESS) { runBlocking { EscrowAddressCheck.commit(store, derived(escrow), attestation(), confirmed(), stagenet) } }
        assertEquals(null, store.read(code))
        assertEquals(stagenetEscrow, EscrowAddressCheck.commit(store, derived(stagenetEscrow), attestation(), confirmed(), stagenet).escrowAddress)
        assertEquals(stagenetEscrow, store.read(code)!!.escrowAddress)
    }

    @Test
    fun theEscrowAddressMustCarryItsBase58KeccakChecksum() = runBlocking {
        val stagenet = com.x2f.demo.core.escrow.MoneroNetwork.STAGENET
        val regtest = com.x2f.demo.core.escrow.MoneroNetwork.REGTEST
        // Real addresses of each network: accepted (regtest shares the mainnet tag 18; stagenet is 24).
        for (a in listOf(MAINNET_A, MAINNET_B, MAINNET_D)) assertEquals(a, EscrowAddressCheck.check(derived(a), attestation(), confirmed()).escrowAddress)
        assertEquals(MAINNET_A, EscrowAddressCheck.check(derived(MAINNET_A), attestation(), confirmed(), regtest).escrowAddress)
        assertEquals(STAGENET_A, EscrowAddressCheck.check(derived(STAGENET_A), attestation(), confirmed(), stagenet).escrowAddress)
        // One character off, still a '4', 95 chars, base58: the checksum refuses it, and nothing is written.
        val i = 50
        val typo = escrow.substring(0, i) + (if (escrow[i] == 'A') 'B' else 'A') + escrow.substring(i + 1)
        assertTrue(com.x2f.demo.core.crypto.isValidMoneroAddress(typo))
        refused(EscrowAddressException.BAD_ESCROW_ADDRESS) { EscrowAddressCheck.check(derived(typo), attestation(), confirmed()) }
        val stagenetTypo = STAGENET_A.substring(0, i) + (if (STAGENET_A[i] == 'A') 'B' else 'A') + STAGENET_A.substring(i + 1)
        refused(EscrowAddressException.BAD_ESCROW_ADDRESS) { EscrowAddressCheck.check(derived(stagenetTypo), attestation(), confirmed(), stagenet) }
        // Shaped like an address of the build's network, but made up: refused.
        refused(EscrowAddressException.BAD_ESCROW_ADDRESS) { EscrowAddressCheck.check(derived("4" + "J".repeat(94)), attestation(), confirmed()) }
        refused(EscrowAddressException.BAD_ESCROW_ADDRESS) { EscrowAddressCheck.check(derived("5" + "J".repeat(94)), attestation(), confirmed(), stagenet) }
        // The staging fake's multisig address (tools/party-vectors, "4" + base58 of a hash) has no checksum: refused.
        refused(EscrowAddressException.BAD_ESCROW_ADDRESS) {
            EscrowAddressCheck.check(derived("4JRoLkNUyLEh13panY9gvhW7WiVdf8s79fu6E6cDzoPvMCGaYpFFS3iYHzzDfs7y5DWJSTcS3bgA9M1x79YPYnEUDagFoLo"), attestation(), confirmed())
        }
        // A real subaddress of the build's network is still not an escrow address.
        refused(EscrowAddressException.BAD_ESCROW_ADDRESS) {
            EscrowAddressCheck.check(derived("8Bdb75y2MhvbkvaBnG7vYP6DCNneLWcXqNmfPmyyDkavAUUgrHQEAhTNK3jEq69kGPDrd3i5inPivCwTvvA12eQ4SJk9iyy"), attestation(), confirmed())
        }
        val store = LocalEscrowStore(FakeVault())
        refused(EscrowAddressException.BAD_ESCROW_ADDRESS) { runBlocking { EscrowAddressCheck.commit(store, derived(typo), attestation(), confirmed()) } }
        assertNull(store.read(code))
    }

    @Test
    fun everyRefusal() {
        refused(EscrowAddressException.NOT_A_TRADE) { EscrowAddressCheck.check(derived(), attestation(t = null), confirmed()) }
        refused(EscrowAddressException.NOT_A_TRADE) { EscrowAddressCheck.check(derived(), attestation(context = AttestationContext.CHAT), confirmed()) }
        refused(EscrowAddressException.WRONG_TRADE) { EscrowAddressCheck.check(derived(ch = ChatProtocolV2.channelFor("WXYZ-2345-6789-ABCD", "escrow")), attestation(), confirmed()) }
        refused(EscrowAddressException.WRONG_TRADE) { EscrowAddressCheck.check(derived(ch = ChatProtocolV2.channelFor(code, "signals")), attestation(), confirmed()) }
        refused(EscrowAddressException.WRONG_TRADE) { EscrowAddressCheck.check(derived(), attestation(), confirmed(c = "WXYZ-2345-6789-ABCD")) }
        refused(EscrowAddressException.WRONG_TRADE) { EscrowAddressCheck.check(derived(), attestation(channels = mapOf("escrow" to "X")), confirmed()) }
        refused(EscrowAddressException.WRONG_ROLE) { EscrowAddressCheck.check(derived(role = ChatRole.SELLER), attestation(), confirmed()) }
        refused(EscrowAddressException.WRONG_ROLE) { EscrowAddressCheck.check(derived(), attestation(), confirmed(role = "seller")) }
        refused(EscrowAddressException.WRONG_ROLE) { EscrowAddressCheck.check(derived(role = ChatRole.MOD), attestation(ChatRole.MOD), confirmed(role = "mod")) }
        refused(EscrowAddressException.OWN_ADDRESS_MISMATCH) { EscrowAddressCheck.check(derived(), attestation(), confirmed(own = "4" + "X".repeat(94))) }
        refused(EscrowAddressException.BAD_ESCROW_ADDRESS) { EscrowAddressCheck.check(derived("8" + "J".repeat(94)), attestation(), confirmed()) }
        refused(EscrowAddressException.BAD_ESCROW_ADDRESS) { EscrowAddressCheck.check(derived("4" + "J".repeat(105)), attestation(), confirmed()) }
        refused(EscrowAddressException.BAD_ESCROW_ADDRESS) { EscrowAddressCheck.check(derived("4" + "0".repeat(94)), attestation(), confirmed()) }
        refused(EscrowAddressException.BAD_ESCROW_ADDRESS) { EscrowAddressCheck.check(derived(""), attestation(), confirmed()) }
        refused(EscrowAddressException.ESCROW_IS_PAYOUT) { EscrowAddressCheck.check(derived(buyerPayout), attestation(), confirmed()) }
        refused(EscrowAddressException.ESCROW_IS_PAYOUT) { EscrowAddressCheck.check(derived(escrow), attestation(t = terms(lien = escrow)), confirmed()) }
        val sellerTerms = terms().copy(sellerRefund = escrow)
        refused(EscrowAddressException.ESCROW_IS_PAYOUT) { EscrowAddressCheck.check(derived(), attestation(t = sellerTerms), confirmed()) }
    }

    @Test
    fun commitWritesOnlyAfterTheCheckAndOnlyOnce() = runBlocking {
        val vault = FakeVault()
        val store = LocalEscrowStore(vault, Dispatchers.Unconfined)
        // A refused address writes nothing.
        try {
            EscrowAddressCheck.commit(store, derived(buyerPayout), attestation(), confirmed())
            fail()
        } catch (e: EscrowAddressException) {
            assertEquals(EscrowAddressException.ESCROW_IS_PAYOUT, e.code)
        }
        assertNull(store.read(code))
        assertTrue(vault.values.isEmpty())
        // The checked one is written.
        EscrowAddressCheck.commit(store, derived(), attestation(), confirmed())
        assertEquals(escrow, store.read(code)!!.escrowAddress)
        // Its marks survive a second commit of the same address.
        store.recordPaid(code, "3809")
        assertTrue(EscrowAddressCheck.commit(store, derived(), attestation(), confirmed()).paidSeen)
        // Another escrow address for the same trade is refused; the record is unchanged.
        val other = MAINNET_B
        try {
            EscrowAddressCheck.commit(store, derived(other), attestation(), confirmed())
            fail()
        } catch (e: EscrowAddressException) {
            assertEquals(EscrowAddressException.ESCROW_DIFFERS, e.code)
        }
        assertEquals(escrow, store.read(code)!!.escrowAddress)
        assertTrue(store.read(code)!!.paidSeen)
    }

    /** A thread-safe vault whose reads are slow, so two unlocked read-then-write commits would both read "none". */
    private class SlowVault : LocalEscrowVault {
        val values = java.util.concurrent.ConcurrentHashMap<String, String>()
        val writes = java.util.concurrent.atomic.AtomicInteger()
        override fun read(key: String): String? = values[key].also { Thread.sleep(100) }
        override fun contains(key: String): Boolean = values.containsKey(key)
        override fun write(key: String, value: String) {
            writes.incrementAndGet()
            values[key] = value
        }
    }

    private suspend fun commitOutcome(store: LocalEscrowStore, address: String): Any = try {
        EscrowAddressCheck.commit(store, derived(address), attestation(), confirmed())
    } catch (e: EscrowAddressException) {
        e.code
    }

    @Test
    fun twoConcurrentCommitsOfDifferentAddressesOneWinsTheOtherIsRefused() = runBlocking(Dispatchers.Default) {
        val vault = SlowVault()
        val store = LocalEscrowStore(vault, Dispatchers.IO)
        val other = MAINNET_B
        val outcomes = listOf(escrow, other).map { a -> async { commitOutcome(store, a) } }.awaitAll()
        assertEquals(1, vault.writes.get())
        val stored = store.read(code)!!
        val winner = outcomes.single { it is LocalEscrowRecord } as LocalEscrowRecord
        assertEquals(stored, winner)
        assertEquals(listOf(EscrowAddressException.ESCROW_DIFFERS), outcomes.filter { it !is LocalEscrowRecord })
    }

    @Test
    fun twoConcurrentCommitsOfTheSameAddressWriteOnceAndBothGetTheRecord() = runBlocking(Dispatchers.Default) {
        val vault = SlowVault()
        val store = LocalEscrowStore(vault, Dispatchers.IO)
        val outcomes = List(2) { async { commitOutcome(store, escrow) } }.awaitAll()
        assertEquals(1, vault.writes.get())
        val stored = store.read(code)!!
        assertEquals(listOf(stored, stored), outcomes)
    }

    @Test
    fun putIfAbsentNeverReplacesARecord() = runBlocking {
        val store = LocalEscrowStore(FakeVault(), Dispatchers.Unconfined)
        val first = LocalEscrowRecord(code = code, role = "buyer", escrowAddress = escrow, ownAddress = buyerPayout)
        assertNull(store.putIfAbsent(first))
        assertEquals(first, store.putIfAbsent(first.copy(escrowAddress = MAINNET_B)))
        assertEquals(first, store.read(code))
    }

    companion object {
        const val MAINNET_A = "45jbUykptBnFdRdx6S1dYkY8pjefaP2B58TAP6QkBiRXPeMWEJQaN2sjHgyThrvPehRjCgZsLLwhNTZQxLcuW1U97m3N3vS"
        const val MAINNET_B = "44AFFq5kSiGBoZ4NMDwYtN18obc8AemS33DBLWs3H7otXft3XjrpDtQGv7SqSsaBYBb98uNbr2VBBEt7f2wfn3RVGQBEP3A"
        const val MAINNET_C = "48edfHu7V9Z84YzzMa6fUueoELZ9ZRXq9VetWzYGzKt52XU5xvqgzYnDK9URnRoJMk1j8nLwEVsaSWJ4fhdUyZijBGUicoD"
        const val MAINNET_D = "4AdUndXHHZ6cfufTMvppY6JwXNouMBzSkbLYfpAV5Usx3skxNgYeYTRj5UzqtReoS44qo9mtmXCqY45DJ852K5Jv2684Rge"
        const val STAGENET_A = "53dxXP3XQ8XG2xyKwxE71xMz3twFhBZXXbgPpuhXe8SgQAaqqWhXfnQRv9mLjhiWrZWZbpm9iJtw3D9Z4geYNMVGLfbcDiA"
    }
}
