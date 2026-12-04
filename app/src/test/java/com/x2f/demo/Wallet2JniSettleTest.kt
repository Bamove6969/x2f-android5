package com.x2f.demo

import com.x2f.demo.core.escrow.EscrowEngineException
import com.x2f.demo.core.escrow.JniMoneroNativeBridge
import com.x2f.demo.core.escrow.MoneroNetwork
import com.x2f.demo.core.escrow.MultisigChainProofs
import com.x2f.demo.core.escrow.MultisigSession
import com.x2f.demo.core.escrow.NativeLoadState
import com.x2f.demo.core.escrow.NativeMoneroException
import com.x2f.demo.core.escrow.NativeMoneroWalletEngine
import com.x2f.demo.core.escrow.NativeWalletPasswords
import com.x2f.demo.core.escrow.Payout
import com.x2f.demo.core.escrow.ReleaseMath
import com.x2f.demo.core.escrow.CheckedTxSet
import com.x2f.demo.core.escrow.NATIVE_ERR_BAD_TX_SET
import com.x2f.demo.core.escrow.NativeCallResult
import com.x2f.demo.core.escrow.NativeMultisigSession
import com.x2f.demo.core.escrow.TxSetCheckResult
import com.x2f.demo.core.escrow.TxSetDescription
import com.x2f.demo.core.escrow.TxKeyPayment
import com.x2f.demo.core.escrow.TxKeyPaysFound
import com.x2f.demo.core.escrow.TxKeyPaysNone
import com.x2f.demo.core.escrow.TxKeyPaysUnavailable
import com.x2f.demo.core.escrow.TxStatus
import com.x2f.demo.core.security.PayoutOutput
import java.math.BigInteger
import java.net.HttpURLConnection
import java.net.Proxy
import java.net.URL
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Assume.assumeTrue
import org.junit.Before
import org.junit.Test

/**
 * A whole release on REAL wallet2 (host libx2f_monero.so, contract v3) against a REAL monerod --regtest: three
 * NativeMultisigSessions make a 2-of-3, the escrow is mined to, the seller builds, the buyer checks, signs and
 * broadcasts, and the tx lands. Skipped unless the unit tests run with `-Px2f.nativeTestLibDir=<dir>` AND
 * `-Px2f.regtestDaemon=http://127.0.0.1:<port>` (app/src/main/cpp/README.md, "Host regtest settlement test").
 */
class Wallet2JniSettleTest {
    private lateinit var daemon: String
    private lateinit var engine: NativeMoneroWalletEngine

    @Before
    fun needsTheLibraryAndADaemon() {
        assumeTrue("run with -Px2f.nativeTestLibDir", System.getProperty("x2f.nativeTestLibDir") != null)
        daemon = System.getProperty("x2f.regtestDaemon") ?: ""
        assumeTrue("run with -Px2f.regtestDaemon", daemon.isNotEmpty())
        assertEquals(NativeLoadState.Loaded, JniMoneroNativeBridge.loadState())
        engine = NativeMoneroWalletEngine(walletPasswords = NativeWalletPasswords(MemoryPasswordVault()), network = MoneroNetwork.REGTEST, daemonUri = daemon)
    }

    private fun rpc(method: String, params: String): String {
        val body = """{"jsonrpc":"2.0","id":"0","method":"$method","params":$params}"""
        val c = URL("$daemon/json_rpc").openConnection(Proxy.NO_PROXY) as HttpURLConnection
        c.requestMethod = "POST"
        c.doOutput = true
        c.setRequestProperty("content-type", "application/json")
        c.outputStream.use { it.write(body.toByteArray()) }
        val res = c.inputStream.use { String(it.readBytes()) }
        assertTrue(res, res.contains("\"OK\""))
        return res
    }

    private fun mine(blocks: Int, to: String) {
        rpc("generateblocks", """{"amount_of_blocks":$blocks,"wallet_address":"$to","starting_nonce":0}""")
    }

    /**
     * A fresh regtest chain has too few outputs for a ring (create_transactions_2: "not enough outputs to use"):
     * mine it to at least [PRE_MINE_HEIGHT] first (the README recipe does the same).
     */
    private fun preMine(to: String) {
        val height = Regex("\"height\"\\s*:\\s*([0-9]+)").find(rpc("get_info", "{}"))!!.groupValues[1].toInt()
        if (height < PRE_MINE_HEIGHT) mine(PRE_MINE_HEIGHT - height, to)
    }

    private fun checked(hex: String, d: TxSetDescription): CheckedTxSet =
        when (val c = CheckedTxSet.check(hex, d, d.destinations, ReleaseMath.MAX_NETWORK_FEE.toLong())) {
            is TxSetCheckResult.Passed -> c.txSet
            is TxSetCheckResult.Rejected -> throw AssertionError("the forged description must pass Kotlin's check: ${c.reason}")
        }

    /** The native sign gate's answer: only `BAD_TX_SET` is a refusal by the gate (anything else got past it). */
    private fun gate(walletId: String, escrow: String, set: CheckedTxSet): String =
        when (val r = JniMoneroNativeBridge.signMultisigTxHex(walletId, escrow, set)) {
            is NativeCallResult.Err -> r.code
            is NativeCallResult.Ok -> "signed"
        }

    private suspend fun code(block: suspend () -> Unit): String = try {
        block()
        "ok"
    } catch (e: EscrowEngineException) {
        e.code
    } catch (e: NativeMoneroException) {
        e.code
    }

    private fun <T> others(all: List<T>, i: Int) = all.filterIndexed { j, _ -> j != i }

    private suspend fun trio(): Pair<List<MultisigSession>, String> {
        val s = (0..2).map { engine.createMultisigSession() }
        val r1 = s.map { it.prepare() }
        val r2 = s.mapIndexed { i, x -> x.make(others(r1, i)) }
        val r3 = s.mapIndexed { i, x -> x.exchange(others(r2, i)).hex }
        val r4 = s.mapIndexed { i, x -> x.exchange(others(r3, i)) }
        assertTrue(r4.all { it.ready })
        val address = s.map { it.address() }.toSet().single()
        return s to address
    }

    @Test
    fun aSellerBuiltReleaseIsCheckedSignedAndBroadcastByTheBuyerAndLands() = runBlocking {
        val (s, escrow) = trio()
        val (payee, payeeAddress) = trio() // a second escrow only to have two real payout addresses
        val (other, otherAddress) = trio()
        val buyer = s[0]
        val seller = s[1]
        try {
            preMine(otherAddress)
            // Funds: one coinbase output to the escrow, then 70 blocks elsewhere (decoys, and the 60-block unlock).
            mine(1, escrow)
            mine(70, otherAddress)
            val balance = seller.sync().balance
            assertEquals(balance, buyer.sync().balance)
            assertTrue(balance.signum() > 0)
            assertEquals(balance, seller.sync().unlocked)
            assertEquals(1, buyer.incoming().size)

            // Nonces: each exports, each imports the other's.
            val sellerInfo = seller.exportState()
            val buyerInfo = buyer.exportState()
            seller.importState(listOf(buyerInfo))
            buyer.importState(listOf(sellerInfo))

            val half = balance.divide(BigInteger.TWO)
            val payouts = listOf(Payout(payeeAddress, half, bearsNetworkFee = true), Payout(otherAddress, balance - half))
            // Not a sweep: refused before wallet2 builds.
            assertEquals(EscrowEngineException.BAD_PAYOUTS, code { seller.buildRelease(listOf(Payout(payeeAddress, half))) })
            val built = seller.buildRelease(payouts)
            assertTrue(built.feeAtomic!!.signum() > 0)
            assertTrue(built.txKey == null || ReleaseMath.TX_KEY.matches(built.txKey!!))

            // The co-signer refuses a set that does not pay its outcome, and a tampered one, before signing anything.
            val swapped = listOf(Payout(payeeAddress, half), Payout(otherAddress, balance - half, bearsNetworkFee = true))
            val wrong = listOf(Payout(otherAddress, half, bearsNetworkFee = true), Payout(payeeAddress, balance - half))
            assertEquals(EscrowEngineException.PAYOUT_MISMATCH, code { buyer.signRelease(built.txSet, wrong) })
            assertEquals(EscrowEngineException.PAYOUT_MISMATCH, code { buyer.checkRelease(built.txSet, swapped) })
            val tampered = built.txSet.dropLast(2) + (if (built.txSet.endsWith("00")) "01" else "00")
            assertEquals(EscrowEngineException.PAYOUT_MISMATCH, code { buyer.signRelease(tampered, payouts) })
            assertEquals(EscrowEngineException.PAYOUT_MISMATCH, code { buyer.signRelease("zz", payouts) })

            val bound = buyer.checkRelease(built.txSet, payouts)
            assertTrue(bound >= built.feeAtomic!!)

            // The C++ sign gate on its own, below every Kotlin check: each forged input is BAD_TX_SET there, and
            // nothing is signed (the real sign below still works with the same nonces).
            val buyerId = (buyer as NativeMultisigSession).walletId
            val sellerId = (seller as NativeMultisigSession).walletId
            val real = TxSetDescription.fromFields((JniMoneroNativeBridge.describeMultisigTxSet(buyerId, built.txSet) as NativeCallResult.Ok).fields)!!
            assertEquals(built.feeAtomic!!.toLong(), real.fee)
            val (d0, d1) = real.destinations
            // A CheckedTxSet whose destinations are not the hex's (amounts moved between the payees).
            val moved = real.copy(destinations = listOf(PayoutOutput(d0.address, d0.atomicAmount - 1), PayoutOutput(d1.address, d1.atomicAmount + 1)))
            assertEquals(NATIVE_ERR_BAD_TX_SET, gate(buyerId, escrow, checked(built.txSet, moved)))
            // The right set for another escrow's wallet.
            assertEquals(NATIVE_ERR_BAD_TX_SET, gate(buyerId, payeeAddress, checked(built.txSet, real)))
            // The right destinations with another fee (and the input sum that fee implies).
            val feePlus = real.copy(fee = real.fee + 1, inputSum = real.inputSum + 1)
            assertEquals(NATIVE_ERR_BAD_TX_SET, gate(buyerId, escrow, checked(built.txSet, feePlus)))
            // B1: change_dts pointed at the first payee (amount 0) makes wallet2 derive that payout with the escrow's
            // view key, so the payee would never see it: describe and sign both refuse it.
            for (mode in listOf("change-to-first-dest", "change-amount", "unlock-time")) {
                val forged = Wallet2TestHooks.tamper(sellerId, built.txSet, mode)
                val described = JniMoneroNativeBridge.describeMultisigTxSet(buyerId, forged)
                if (mode == "change-to-first-dest") {
                    assertEquals(mode, NATIVE_ERR_BAD_TX_SET, (described as NativeCallResult.Err).code)
                } else {
                    // Described as it is (Kotlin's check refuses it); the gate must refuse it too.
                    val d = TxSetDescription.fromFields((described as NativeCallResult.Ok).fields)!!
                    assertTrue(mode, d.changeAmount != 0L || d.unlockTime != 0L)
                    assertEquals(EscrowEngineException.PAYOUT_MISMATCH, code { buyer.signRelease(forged, payouts, bound) })
                }
                assertEquals(mode, NATIVE_ERR_BAD_TX_SET, gate(buyerId, escrow, checked(forged, real)))
            }
            // An input whose key image is not the one of the output this wallet holds at that index.
            val unbound = Wallet2TestHooks.tamper(sellerId, built.txSet, "source-key-image")
            assertEquals(NATIVE_ERR_BAD_TX_SET, (JniMoneroNativeBridge.describeMultisigTxSet(buyerId, unbound) as NativeCallResult.Err).code)
            assertEquals(NATIVE_ERR_BAD_TX_SET, gate(buyerId, escrow, checked(unbound, real)))
            val signed = buyer.signRelease(built.txSet, payouts, bound)
            assertEquals(signed.txHash, buyer.submit(signed.signedHex))
            assertEquals(TxStatus.POOL, buyer.txStatus(signed.txHash))
            mine(1, otherAddress)
            assertEquals(TxStatus.BLOCK, seller.txStatus(signed.txHash))
            assertTrue(seller.txSeen(signed.txHash))
            assertEquals(BigInteger.ZERO, buyer.sync().balance)
            assertEquals(BigInteger.ZERO, seller.sync().balance)
            assertTrue(buyer.spentBy(signed.txHash))
            assertTrue(seller.spentBy(signed.txHash))
            assertFalse(seller.spentBy("0".repeat(64)))
            assertEquals(TxStatus.NONE, seller.txStatus("1".repeat(64)))
            // The payees' own wallets see what the release paid them.
            val paidPayee = payee.first().let { it.sync(); it.incoming().single().amountAtomic }
            assertEquals(half - built.feeAtomic!!, paidPayee)

            // JNI v4, tx-key proofs on real wallet2: the builder's key (or the one the submitter's wallet stored)
            // proves what each payee received, through check_tx_key_helper over the daemon's copy of the tx.
            val sp = seller as MultisigChainProofs
            val bp = buyer as MultisigChainProofs
            val stored = bp.txKey(signed.txHash)
            assertTrue(stored == null || ReleaseMath.isTxKey(stored))
            if (built.txKey != null && stored != null) assertEquals(built.txKey, stored)
            val key = built.txKey ?: stored
            assertNotNull("neither the builder nor the submitter has the tx key", key)
            val paid = sp.txKeyPays(signed.txHash, key!!, listOf(payeeAddress, otherAddress), built.feeAtomic)
            assertEquals(TxKeyPaysFound(TxKeyPayment(false, listOf(half - built.feeAtomic!!, balance - half), built.feeAtomic!!)), paid)
            // Without the saved fee, the tx's own rct fee from the daemon.
            assertEquals(built.feeAtomic, (sp.txKeyPays(signed.txHash, key, listOf(payeeAddress)) as TxKeyPaysFound).payment.feeAtomic)
            // Another key (the scalar 1) receives nothing; an unknown tx is asked again.
            val one = "01" + "00".repeat(31)
            assertEquals(listOf(BigInteger.ZERO, BigInteger.ZERO), (sp.txKeyPays(signed.txHash, one, listOf(payeeAddress, otherAddress)) as TxKeyPaysFound).payment.received)
            assertEquals(TxKeyPaysUnavailable, sp.txKeyPays("1".repeat(64), key, listOf(payeeAddress)))
            // A key off shape never reaches wallet2 (it would abort on an unreduced scalar).
            assertEquals(TxKeyPaysNone, sp.txKeyPays(signed.txHash, "f".repeat(64), listOf(payeeAddress)))
            val height = sp.txHeight(signed.txHash)
            assertTrue(height != null && height > 0)
            assertTrue(sp.chainHeight() > height!!)
            assertTrue(bp.outgoing().any { it.txHash == signed.txHash && it.height == height && it.spentAtomic == balance })
            // The same signed set again (the party resubmits until the tx is in a block): never another tx.
            runCatching { buyer.submit(signed.signedHex) }.onSuccess { assertEquals(signed.txHash, it) }
            assertEquals(TxStatus.BLOCK, buyer.txStatus(signed.txHash))
        } finally {
            s.forEach { it.close() }
            payee.forEach { it.close() }
            other.forEach { it.close() }
        }
    }

    private companion object {
        const val PRE_MINE_HEIGHT = 300
    }
}
