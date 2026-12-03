package com.x2f.demo

import com.x2f.demo.core.escrow.EscrowEngineException
import com.x2f.demo.core.escrow.JniMoneroNativeBridge
import com.x2f.demo.core.escrow.MoneroNetwork
import com.x2f.demo.core.escrow.MultisigSession
import com.x2f.demo.core.escrow.NativeLoadState
import com.x2f.demo.core.escrow.NativeMoneroException
import com.x2f.demo.core.escrow.NativeMoneroWalletEngine
import com.x2f.demo.core.escrow.NativeWalletPasswords
import com.x2f.demo.core.escrow.Payout
import com.x2f.demo.core.escrow.ReleaseMath
import com.x2f.demo.core.escrow.TxStatus
import java.math.BigInteger
import java.net.HttpURLConnection
import java.net.Proxy
import java.net.URL
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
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
            // The same signed set again (the party resubmits until the tx is in a block): never another tx.
            runCatching { buyer.submit(signed.signedHex) }.onSuccess { assertEquals(signed.txHash, it) }
            assertEquals(TxStatus.BLOCK, buyer.txStatus(signed.txHash))
        } finally {
            s.forEach { it.close() }
            payee.forEach { it.close() }
            other.forEach { it.close() }
        }
    }
}
