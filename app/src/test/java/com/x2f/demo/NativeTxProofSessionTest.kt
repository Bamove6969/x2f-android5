package com.x2f.demo

import com.x2f.demo.core.escrow.BuiltRelease
import com.x2f.demo.core.escrow.CheckedTxSet
import com.x2f.demo.core.escrow.MoneroNativeBridge
import com.x2f.demo.core.escrow.MultisigChainProofs
import com.x2f.demo.core.escrow.MultisigSession
import com.x2f.demo.core.escrow.NATIVE_ERR_BAD_ARGUMENT
import com.x2f.demo.core.escrow.NATIVE_ERR_DAEMON_UNAVAILABLE
import com.x2f.demo.core.escrow.NATIVE_ERR_NOT_BUILT
import com.x2f.demo.core.escrow.NATIVE_ERR_TX_NOT_FOUND
import com.x2f.demo.core.escrow.NATIVE_ERR_WALLET
import com.x2f.demo.core.escrow.NativeCallResult
import com.x2f.demo.core.escrow.NativeLoadState
import com.x2f.demo.core.escrow.NativeMoneroException
import com.x2f.demo.core.escrow.NativeMoneroWalletEngine
import com.x2f.demo.core.escrow.NativeWalletPasswords
import com.x2f.demo.core.escrow.Outgoing
import com.x2f.demo.core.escrow.Payout
import com.x2f.demo.core.escrow.ReleaseMath
import com.x2f.demo.core.escrow.SignedRelease
import com.x2f.demo.core.escrow.TxKeyPayment
import com.x2f.demo.core.escrow.TxKeyPaysFound
import com.x2f.demo.core.escrow.TxKeyPaysNone
import com.x2f.demo.core.escrow.TxKeyPaysUnavailable
import com.x2f.demo.core.escrow.nativeSessionError
import java.math.BigInteger
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test

/**
 * NativeMultisigSession's chain proofs (MultisigChainProofs, JNI contract v4) over the wallet2-modelling fake bridge:
 * the builder's tx key proves what a landed release paid (check_tx_key), the submitter's wallet stores the key
 * (get_tx_key), the outgoing view, and the fail-closed rules: inputs bound before any native call, every native
 * refusal never a payment, off-contract answers refused, the key never in an error.
 */
class NativeTxProofSessionTest {
    private val bridge = FakeWallet2Bridge()
    private var ids = 0

    private fun engine() = NativeMoneroWalletEngine(
        bridge = bridge,
        walletPasswords = NativeWalletPasswords(MemoryPasswordVault()),
        newWalletId = { "p${ids++}" },
        daemonUri = "http://127.0.0.1:18081",
    )

    private fun <T> others(all: List<T>, i: Int) = all.filterIndexed { j, _ -> j != i }

    private val a = "4" + "A".repeat(94)
    private val b = "4" + "B".repeat(94)
    private val total = BigInteger("1000000000000")
    private val payouts = listOf(Payout(a, BigInteger("600000000000"), bearsNetworkFee = true), Payout(b, BigInteger("400000000000")))

    private class Landed(val buyer: MultisigSession, val seller: MultisigSession, val built: BuiltRelease, val signed: SignedRelease)

    /** A 2-of-3 holding [total]; the seller builds, the buyer co-signs and broadcasts (in the pool until mined). */
    private suspend fun released(): Landed {
        val e = engine()
        val s = (0..2).map { e.createMultisigSession() }
        val r1 = s.map { it.prepare() }
        val r2 = s.mapIndexed { i, x -> x.make(others(r1, i)) }
        val r3 = s.mapIndexed { i, x -> x.exchange(others(r2, i)).hex }
        s.forEachIndexed { i, x -> assertTrue(x.exchange(others(r3, i)).ready) }
        bridge.chain.balances[bridge.escrowAddress()] = total
        val (buyer, seller) = s
        buyer.sync()
        seller.sync()
        val se = seller.exportState()
        val be = buyer.exportState()
        seller.importState(listOf(be))
        buyer.importState(listOf(se))
        val built = seller.buildRelease(payouts)
        val signed = buyer.signRelease(built.txSet, payouts)
        assertEquals(signed.txHash, buyer.submit(signed.signedHex))
        return Landed(buyer, seller, built, signed)
    }

    private fun MultisigSession.proofs(): MultisigChainProofs = this as MultisigChainProofs

    private fun received(r: Any): List<BigInteger> = (r as TxKeyPaysFound).payment.received

    @Test
    fun theBuildersTxKeyProvesWhatTheReleasePaysInThePoolThenInABlock() = runBlocking {
        val l = released()
        val key = l.built.txKey!!
        assertTrue(ReleaseMath.isTxKey(key))
        val seller = l.seller.proofs()
        val fee = bridge.chain.fee
        // wallet2's fee split: the bearer pays it all.
        val paid = listOf(payouts[0].amountAtomic - fee, payouts[1].amountAtomic)
        assertEquals(TxKeyPaysFound(TxKeyPayment(true, paid, fee)), seller.txKeyPays(l.signed.txHash, key, listOf(a, b)))
        bridge.chain.mine()
        assertEquals(TxKeyPaysFound(TxKeyPayment(false, paid, fee)), seller.txKeyPays(l.signed.txHash, key, listOf(a, b)))
        // The builder's saved fee is used as given (web review r-m1); the daemon's is not taken over it.
        assertEquals(TxKeyPaysFound(TxKeyPayment(false, paid.reversed(), BigInteger.ONE)), seller.txKeyPays(l.signed.txHash, key, listOf(b, a), BigInteger.ONE))
        // The session hands wallet2 exactly the key and the addresses in order.
        assertEquals(key to listOf(b, a), bridge.checkedKeys.last())
    }

    @Test
    fun aKeyThatDoesNotFitProvesNothingAndAnUnknownTxOrADownDaemonIsUnavailable() = runBlocking {
        val l = released()
        bridge.chain.mine()
        val seller = l.seller.proofs()
        val other = FakeWallet2Bridge.txKeyOf("another set")
        assertEquals(listOf(BigInteger.ZERO, BigInteger.ZERO), received(seller.txKeyPays(l.signed.txHash, other, listOf(a, b))))
        // As the web (wallet2's "Failed to get transaction from daemon"): a tx the daemon does not have is asked again.
        assertEquals(TxKeyPaysUnavailable, seller.txKeyPays("c".repeat(64), l.built.txKey!!, listOf(a)))
        bridge.overrides["checkTxKey"] = NativeCallResult.Err(NATIVE_ERR_DAEMON_UNAVAILABLE, "tx lookup: no OK answer")
        assertEquals(TxKeyPaysUnavailable, seller.txKeyPays(l.signed.txHash, l.built.txKey!!, listOf(a)))
        // Every other refusal is no payment, never a pass.
        for (code in listOf(NATIVE_ERR_BAD_ARGUMENT, NATIVE_ERR_WALLET, NATIVE_ERR_NOT_BUILT, "SOMETHING_NEW")) {
            bridge.overrides["checkTxKey"] = NativeCallResult.Err(code, "refused")
            assertEquals(code, TxKeyPaysNone, seller.txKeyPays(l.signed.txHash, l.built.txKey!!, listOf(a)))
        }
        // A bridge built against contract v3 has no proof call at all.
        val v3 = object : MoneroNativeBridge {
            override fun loadState() = NativeLoadState.Loaded
            override fun prepareMultisig(tradeCode: String) = error("unused")
            override fun makeMultisig(tradeCode: String, peerMultisigInfos: List<String>, threshold: Int) = error("unused")
            override fun describeMultisigTxSet(tradeCode: String, unsignedTxHex: String) = error("unused")
            override fun signMultisigTxHex(tradeCode: String, escrowAddress: String, txSet: CheckedTxSet) = error("unused")
        }
        for (r in listOf(v3.outgoingTransfers("w"), v3.txKey("w", "c".repeat(64)), v3.checkTxKey("w", "c".repeat(64), other, listOf(a)), v3.daemonInfo("w"))) {
            assertEquals(NATIVE_ERR_NOT_BUILT, (r as NativeCallResult.Err).code)
        }
        assertEquals("native-error:$NATIVE_ERR_TX_NOT_FOUND", (nativeSessionError(NATIVE_ERR_TX_NOT_FOUND, "") as NativeMoneroException).code)
    }

    @Test
    fun inputsOffShapeAreRefusedBeforeTheNativeCheck() = runBlocking {
        val l = released()
        val seller = l.seller.proofs()
        val h = l.signed.txHash
        val key = l.built.txKey!!
        bridge.calls.clear()
        val order = "edd3f55c1a631258d69cf7a2def9de1400000000000000000000000000000010" // l itself (little-endian)
        val badKeys = listOf(
            "", key.uppercase(), key.dropLast(1), key + "0", "0".repeat(64), order, "f".repeat(64),
            key + "0".repeat(64), // an additional key that is zero
            key.repeat(18), // more than 1 + 16 keys
        )
        for (k in badKeys) assertEquals(k, TxKeyPaysNone, seller.txKeyPays(h, k, listOf(a)))
        for (bad in listOf("", "C".repeat(64), "c".repeat(63), " " + "c".repeat(63))) assertEquals(TxKeyPaysNone, seller.txKeyPays(bad, key, listOf(a)))
        val badAddresses = listOf(emptyList(), List(17) { a }, listOf(a, ""), listOf("4" + "0".repeat(94)), listOf("4" + "A".repeat(120)), listOf("$a\n"))
        for (list in badAddresses) assertEquals(list.toString(), TxKeyPaysNone, seller.txKeyPays(h, key, list))
        assertEquals(TxKeyPaysNone, seller.txKeyPays(h, key, listOf(a), BigInteger.ONE.negate()))
        assertEquals(TxKeyPaysNone, seller.txKeyPays(h, key, listOf(a), BigInteger.ONE.shiftLeft(64)))
        assertFalse("reached native: ${bridge.calls}", bridge.calls.contains("checkTxKey"))
        // The bounds themselves pass: 16 addresses, 1 + 16 keys, l - 1.
        assertTrue(seller.txKeyPays(h, key, List(16) { a }) is TxKeyPaysFound)
        val lMinus1 = "ecd3f55c1a631258d69cf7a2def9de1400000000000000000000000000000010"
        assertTrue(ReleaseMath.isTxKey(key + lMinus1.repeat(16)))
        assertFalse(ReleaseMath.isTxKey(key + order))
        assertTrue(bridge.calls.contains("checkTxKey"))
    }

    @Test
    fun anOffContractCheckAnswerIsRefusedAndNeverCarriesTheKey() = runBlocking {
        val l = released()
        val seller = l.seller.proofs()
        val key = l.built.txKey!!
        val answers = listOf(
            listOf("0", "1"), // no received field
            listOf("0", "1", "5", "6"), // one too many
            listOf("2", "1", "5"), // pool flag
            listOf("0", "-1", "5"), // fee
            listOf("0", "1", "05"), // leading zero
            listOf("0", "1", "18446744073709551616"), // 2^64
            listOf("0", "1", key), // the key echoed back as an amount
        )
        for (f in answers) {
            bridge.overrides["checkTxKey"] = NativeCallResult.Ok(f)
            try {
                seller.txKeyPays(l.signed.txHash, key, listOf(a))
                fail("passed: $f")
            } catch (e: NativeMoneroException.MalformedResult) {
                assertFalse(e.message.orEmpty().contains(key))
                assertFalse(e.toString().contains(key))
            }
        }
    }

    @Test
    fun theSubmittersWalletStoresTheTxKeyAndTheBuildersDoesNot() = runBlocking {
        val l = released()
        val h = l.signed.txHash
        assertEquals(l.built.txKey, l.buyer.proofs().txKey(h))
        assertNull(l.seller.proofs().txKey(h))
        bridge.calls.clear()
        assertNull(l.buyer.proofs().txKey("not a hash"))
        assertFalse(bridge.calls.contains("txKey"))
        // Anything but a key of the contract's shape is no key (as the web: any failure is null).
        val answers = listOf(
            NativeCallResult.Ok(listOf("f".repeat(64))), // not a reduced scalar
            NativeCallResult.Ok(listOf(l.built.txKey!!.uppercase())),
            NativeCallResult.Ok(listOf(l.built.txKey!!, "extra")),
            NativeCallResult.Err(NATIVE_ERR_WALLET, "x"),
            NativeCallResult.Err(NATIVE_ERR_NOT_BUILT, "x"),
        )
        for (r in answers) {
            bridge.overrides["txKey"] = r
            assertNull(r.toString(), l.buyer.proofs().txKey(h))
        }
    }

    @Test
    fun theOutgoingViewChainHeightAndTxHeightAreTheWalletsAndTheDaemons() = runBlocking {
        val l = released()
        val h = l.signed.txHash
        val fee = bridge.chain.fee
        // In the pool: only the submitter records it, with no height; the daemon has no height for it.
        assertEquals(listOf(Outgoing(h, null, total, fee)), l.buyer.proofs().outgoing())
        assertEquals(emptyList<Outgoing>(), l.seller.proofs().outgoing())
        assertNull(l.seller.proofs().txHeight(h))
        bridge.chain.mine()
        val height = bridge.chain.height
        assertEquals(listOf(Outgoing(h, height, total, fee)), l.seller.proofs().outgoing())
        assertEquals(height, l.seller.proofs().txHeight(h))
        assertEquals(height, l.seller.proofs().chainHeight())
        assertNull(l.seller.proofs().txHeight("c".repeat(64)))
        assertNull(l.seller.proofs().txHeight("nope"))
        // proveTx is the moderator's: never ported, so it proves nothing.
        assertNull(l.seller.proofs().proveTx(h, l.built.txKey!!, listOf(a, b)))
        // Off-contract outgoing rows are refused, never shown.
        val bad = listOf(
            listOf("1", h, "", total.toString()), // field count
            listOf("1", "C".repeat(64), "", total.toString(), ""), // hash
            listOf("1", h, "0", total.toString(), ""), // a block height of 0
            listOf("1", h, "", "-1", ""), // amount
            listOf("2", h, "", total.toString(), ""), // count
            listOf("x"),
        )
        for (f in bad) {
            bridge.overrides["outgoing"] = NativeCallResult.Ok(f)
            try {
                l.seller.proofs().outgoing()
                fail("passed: $f")
            } catch (_: NativeMoneroException.MalformedResult) {
            }
        }
        bridge.overrides["outgoing"] = NativeCallResult.Ok(listOf("1", h, "", total.toString(), ""))
        assertEquals(listOf(Outgoing(h, null, total, null)), l.seller.proofs().outgoing())
    }
}
