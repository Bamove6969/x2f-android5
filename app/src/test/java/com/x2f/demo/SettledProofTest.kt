package com.x2f.demo

import com.x2f.demo.core.crypto.ChatIdentity
import com.x2f.demo.core.crypto.ChatSodium
import com.x2f.demo.core.crypto.hex
import com.x2f.demo.core.escrow.Incoming
import com.x2f.demo.core.escrow.Payout
import com.x2f.demo.core.escrow.SettledCheck
import com.x2f.demo.core.escrow.SettledExpected
import com.x2f.demo.core.escrow.SettledProof
import com.x2f.demo.core.escrow.TxKeyPaysFound
import com.x2f.demo.core.escrow.TxKeyPaysNone
import com.x2f.demo.core.escrow.TxKeyPaysResult
import com.x2f.demo.core.escrow.TxKeyPayment
import com.x2f.demo.core.network.TradeViewDto
import com.x2f.demo.core.security.SETTLED_STATEMENT_REQUIRED_FROM
import com.x2f.demo.core.security.SettledStatementCheck
import com.x2f.demo.core.security.canonicalJson
import com.x2f.demo.core.security.verifySettledStatement
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.math.BigInteger
import java.security.MessageDigest
import java.time.Instant

/**
 * Port of Bamove6969/X2F apps/web/test/settledProof.test.ts, the pure parts (checkSettled, statementExpected,
 * settledVerdict, settledKindsFor, escrowTotal, boundedPaid, rechecking). The runtime parts are in
 * LiveEscrowRuntimeTest (debug: the staging engine).
 */
class SettledProofTest {
    private fun key(label: String) = ChatIdentity.fromSeed(MessageDigest.getInstance("SHA-256").digest(label.toByteArray()))
    private val mod = key("settled-proof-test/mod")
    private val other = key("settled-proof-test/other")

    private val code = "7K3M-9QXW-4HTP-2RZD"
    private val escrow = "5EscrowAddressOfThisTrade"
    private val buyer = "4BuyerPayout"
    private val seller = "4SellerRefund"
    private val feeWallet = "4FeeWallet"
    private val payroll = "4PayrollWallet"
    private val tx = "d".repeat(64)
    private val txKey = "e".repeat(64)
    private val total = BigInteger.valueOf(1_250_000_000_000L)
    private val sweepHeight = 200L

    private fun n(x: Long) = BigInteger.valueOf(x)
    private fun deposit(amount: BigInteger, height: Long? = 100, txHash: String = "a".repeat(64)) =
        Incoming(txHash, amount, if (height == null) 0 else 12, height != null, height)

    private fun statement(trade: String = code, escrowAddress: String = escrow, kind: String = "buyer-cancel", txHash: String = tx, k: String = txKey) =
        JsonObject(
            mapOf(
                "v" to JsonPrimitive(1),
                "trade" to JsonPrimitive(trade),
                "escrowAddress" to JsonPrimitive(escrowAddress),
                "kind" to JsonPrimitive(kind),
                "txHash" to JsonPrimitive(txHash),
                "txKey" to JsonPrimitive(k),
            ),
        )

    private fun signed(s: JsonObject = statement(), by: ChatIdentity = mod): SettledProof.Got {
        val sig = ChatSodium.ed25519Sign(by.signSecret, ("x2f/settled-statement/v1\u0000" + canonicalJson(s)).toByteArray(Charsets.UTF_8)).hex()
        return SettledProof.Got(s, JsonPrimitive(sig))
    }

    /** A tx that pays [outputs] with network fee [fee]: the party's keyPays rule (payout 0 bears the fee here). */
    private fun txPaying(outputs: Map<String, BigInteger>, fee: BigInteger = n(30_000_000)): (List<Payout>) -> Boolean? = { to ->
        to.withIndex().all { (i, p) ->
            val got = outputs[p.address] ?: BigInteger.ZERO
            got.signum() > 0 && got + (if (i == 0) fee else BigInteger.ZERO) >= p.amountAtomic
        }
    }

    private val refundTo: (String, BigInteger) -> SettledExpected? = { _, t -> SettledExpected.Exact(listOf(Payout(seller, t))) }

    private class Run(val r: SettledCheck, val calls: List<List<Payout>>)

    private fun check(
        got: SettledProof.Got? = signed(),
        kinds: List<String> = listOf("buyer-cancel"),
        incoming: List<Incoming> = listOf(deposit(total)),
        pays: (List<Payout>) -> Boolean? = txPaying(mapOf(seller to total - n(30_000_000))),
        payouts: (String, BigInteger) -> SettledExpected? = refundTo,
        pub: String = mod.signPublic,
        height: () -> Long? = { sweepHeight },
        walletHeight: Long? = sweepHeight + 10,
        keyReceived: (suspend (String, String, List<String>) -> TxKeyPaysResult)? = null,
    ): Run = runBlocking {
        val calls = mutableListOf<List<Payout>>()
        val r = SettledProof.checkSettled(
            got = got,
            modSigningPublicHex = pub,
            trade = code,
            escrowAddress = escrow,
            kinds = kinds,
            incoming = incoming,
            walletHeight = walletHeight,
            payouts = { k, t -> payouts(k, t) },
            txHeight = { height() },
            keyPays = { h, k, to ->
                calls += to
                assertEquals(listOf(tx, txKey), listOf(h, k))
                pays(to)
            },
            keyReceived = keyReceived,
        )
        Run(r, calls)
    }

    private val notPaid = SettledCheck.Failed("not-paid")

    // ── checkSettled (pure): the statement, then the tx on this device's own daemon ──

    @Test
    fun goodStatementWhoseTxPaysTheWholeEscrowIsOk() {
        val run = check()
        assertEquals(SettledCheck.Ok("buyer-cancel", tx), run.r)
        assertEquals(listOf(listOf(Payout(seller, total))), run.calls)
    }

    @Test
    fun noStatementIsMissingAndTheTxIsNeverAsked() {
        val run = check(got = null)
        assertEquals(SettledCheck.Failed("missing"), run.r)
        assertTrue(run.calls.isEmpty())
    }

    @Test
    fun refusalsComeBeforeAnyProof() {
        val cases = listOf(
            Triple(signed(by = other), listOf("buyer-cancel"), "bad-signature"),
            Triple(SettledProof.Got(statement(), JsonPrimitive("0".repeat(128))), listOf("buyer-cancel"), "bad-signature"),
            Triple(SettledProof.Got(statement(), null), listOf("buyer-cancel"), "bad-signature"),
            Triple(signed(statement(trade = "ABCD-EFGH-JKMN-PQRS")), listOf("buyer-cancel"), "wrong-trade"),
            Triple(signed(statement(escrowAddress = "5AnotherEscrow")), listOf("buyer-cancel"), "wrong-escrow"),
            Triple(signed(statement(kind = "auto-refund")), listOf("buyer-cancel"), "wrong-kind"),
            Triple(signed(statement(kind = "release")), listOf("auto-refund", "lapse-refund"), "wrong-kind"),
            // Shape: a kind no statement may name, a short tx key, an extra field.
            Triple(signed(statement(kind = "settled")), listOf("buyer-cancel"), "bad-signature"),
            Triple(signed(statement(k = "e".repeat(63))), listOf("buyer-cancel"), "bad-signature"),
            Triple(signed(JsonObject(statement() + ("extra" to JsonPrimitive(1)))), listOf("buyer-cancel"), "bad-signature"),
        )
        for ((got, kinds, reason) in cases) {
            val run = check(got = got, kinds = kinds)
            assertEquals(reason, SettledCheck.Failed(reason), run.r)
            assertTrue(reason, run.calls.isEmpty())
        }
    }

    @Test
    fun aTxThatPaysLessOrElsewhereIsNotPaid() {
        assertEquals(notPaid, check(pays = txPaying(mapOf(seller to total - n(30_000_001) - n(30_000_000)))).r)
        assertEquals(notPaid, check(pays = txPaying(mapOf(buyer to total))).r)
    }

    @Test
    fun theEscrowNotEmptiedByThatTxIsNotPaid() {
        val short = check(incoming = listOf(deposit(total), deposit(n(5_000_000_000), sweepHeight - 1, "b".repeat(64))))
        assertEquals(notPaid, short.r)
        assertEquals(listOf(listOf(Payout(seller, total + n(5_000_000_000)))), short.calls)
        // The sweep's own output back to the escrow is never counted as a deposit.
        assertTrue(check(incoming = listOf(deposit(total), deposit(BigInteger.ZERO, sweepHeight, tx))).r is SettledCheck.Ok)
    }

    @Test
    fun lateCoinsAreNotPartOfThatSweep() {
        for (late in listOf(deposit(n(5_000_000_000), sweepHeight, "b".repeat(64)), deposit(n(5_000_000_000), sweepHeight + 40, "b".repeat(64)), deposit(n(5_000_000_000), null, "b".repeat(64)))) {
            val run = check(incoming = listOf(deposit(total), late))
            assertEquals(late.height.toString(), SettledCheck.Ok("buyer-cancel", tx), run.r)
            assertEquals(listOf(listOf(Payout(seller, total))), run.calls)
        }
    }

    @Test
    fun notInABlockUnknownBlockOrNoDaemonProveNothing() {
        assertEquals(SettledCheck.Failed("not-in-block"), check(height = { null }).r)
        // A tx with confirmations and no block: the engine gave no block for it (fail closed).
        assertEquals(SettledCheck.Failed("escrow-unknown"), check(incoming = listOf(Incoming("a".repeat(64), total, 12, true, null))).r)
        assertEquals(SettledCheck.Failed("unavailable"), check(height = { throw IllegalStateException("daemon-unavailable") }).r)
    }

    @Test
    fun aWalletBehindTheSweepsBlockIsNotSynced() {
        for (wh in listOf(null, sweepHeight - 5, sweepHeight)) {
            val run = check(walletHeight = wh)
            assertEquals(wh.toString(), SettledCheck.Failed("not-synced"), run.r)
            assertTrue(run.calls.isEmpty())
        }
        assertTrue(check(walletHeight = sweepHeight + 1).r is SettledCheck.Ok)
    }

    @Test
    fun theBuyerInARefundIsOkOnlyWhenTheWholeEscrowWentToTheSeller() {
        for (kind in listOf("auto-refund", "lapse-refund")) {
            val ok = check(got = signed(statement(kind = kind)), kinds = listOf("auto-refund", "lapse-refund"))
            assertEquals(SettledCheck.Ok(kind, tx), ok.r)
            assertEquals(listOf(listOf(Payout(seller, total))), ok.calls)
        }
        val half = check(got = signed(statement(kind = "auto-refund")), kinds = listOf("auto-refund", "lapse-refund"), pays = txPaying(mapOf(seller to total.divide(n(2)))))
        assertEquals(notPaid, half.r)
    }

    @Test
    fun noExpectedSetOrOneNotSweepingTheTotalIsNoPayouts() {
        assertEquals(SettledCheck.Failed("no-payouts"), check(payouts = { _, _ -> null }).r)
        assertEquals(SettledCheck.Failed("no-payouts"), check(payouts = { _, t -> SettledExpected.Exact(listOf(Payout(seller, t - BigInteger.ONE))) }).r)
        assertEquals(SettledCheck.Failed("no-payouts"), check(payouts = { _, _ -> SettledExpected.Exact(emptyList()) }).r)
        // A bounded set with no keyReceived on the party: nothing proven.
        assertEquals(SettledCheck.Failed("no-payouts"), check(payouts = { _, _ -> SettledExpected.Bounded(emptyList(), emptyList(), buyer, seller) }).r)
        assertEquals(SettledCheck.Failed("unavailable"), check(pays = { null }).r)
        assertEquals(SettledCheck.Failed("unavailable"), check(pays = { throw IllegalStateException("daemon-unavailable") }).r)
    }

    @Test
    fun aBoundedSetIsProvenThroughKeyReceived() {
        val maxSet = listOf(Payout(buyer, n(900), true), Payout(feeWallet, n(50)), Payout(seller, n(50)))
        val minSet = listOf(Payout(buyer, n(700), true), Payout(feeWallet, n(40)), Payout(seller, n(260)))
        val asked = mutableListOf<List<String>>()
        val got = { received: List<Long> ->
            check(
                incoming = listOf(deposit(n(1000))),
                payouts = { _, _ -> SettledExpected.Bounded(minSet, maxSet, buyer, seller) },
                keyReceived = { _, _, a ->
                    asked += a
                    TxKeyPaysFound(TxKeyPayment(false, received.map(::n), n(10)))
                },
            ).r
        }
        assertEquals(SettledCheck.Ok("buyer-cancel", tx), got(listOf(790, 40, 160)))
        assertEquals(listOf(buyer, feeWallet, seller), asked.last())
        assertEquals(notPaid, got(listOf(901, 40, 50)))
        val none = check(incoming = listOf(deposit(n(1000))), payouts = { _, _ -> SettledExpected.Bounded(minSet, maxSet, buyer, seller) }, keyReceived = { _, _, _ -> TxKeyPaysNone })
        assertEquals(notPaid, none.r)
    }

    // ── the other pure parts ──

    @Test
    fun statementExpectedTheApiCanOnlyAdd() {
        val at = Instant.parse(SETTLED_STATEMENT_REQUIRED_FROM).toEpochMilli()
        assertTrue(SettledProof.statementExpected(false, Instant.ofEpochMilli(at).toString()))
        assertFalse(SettledProof.statementExpected(false, Instant.ofEpochMilli(at - 1).toString())) // legacy
        assertTrue(SettledProof.statementExpected(true, Instant.ofEpochMilli(at - 1).toString()))
        assertTrue(SettledProof.statementExpected(true, null))
        assertFalse(SettledProof.statementExpected(false, null))
        assertFalse(SettledProof.statementExpected(false, "not a time"))
        assertTrue(SettledProof.statementExpected(false, "2026-12-16T00:00:00Z"))
    }

    @Test
    fun theViewsFieldCountsOnlyAJsonTrue() {
        val json = Json { ignoreUnknownKeys = true }
        val base = """{"code":"$code","role":"seller","poster":"seller","state":"refunded","counterparty":{"handle":"x"},"methodId":"m","amountAtomic":"1","fiatCents":"1","lockedRate":{"currency":"USD","centsPerXmr":"1"},"maxFiatCents":"1","receivedAtomic":"0","takenAt":"2026-12-01T00:00:00.000Z","serverNow":"2026-12-01T00:00:00.000Z""""
        fun of(extra: String): Boolean = runCatching { json.decodeFromString(TradeViewDto.serializer(), "$base$extra}").settledStatementExpected }.getOrElse { throw AssertionError(extra, it) }
        assertTrue(of(""","settledStatementExpected":true"""))
        assertFalse(of(""))
        assertFalse(of(""","settledStatementExpected":false"""))
        assertFalse(of(""","settledStatementExpected":"true""""))
        assertFalse(of(""","settledStatementExpected":1"""))
        assertFalse(of(""","settledStatementExpected":null"""))
    }

    @Test
    fun settledVerdictWaitsForTheGraceThenFails() {
        val no = SettledCheck.Failed("missing")
        assertEquals(SettledProof.Verdict.SETTLED, SettledProof.settledVerdict(SettledCheck.Ok("buyer-cancel", tx), 0, 10_000_000, 60_000))
        assertEquals(SettledProof.Verdict.WAIT, SettledProof.settledVerdict(no, 1000, 60_999, 60_000))
        assertEquals(SettledProof.Verdict.FAILED, SettledProof.settledVerdict(null, 1000, 61_000, 60_000))
        assertEquals(SettledProof.Verdict.FAILED, SettledProof.settledVerdict(no, 1000, 61_000, 60_000))
    }

    @Test
    fun settledKindsForOnlyTheDevicesOwnStateNamesTheKinds() {
        val amount = n(1_000_000_000_000)
        assertEquals(listOf("buyer-cancel"), SettledProof.settledKindsFor("seller", "refunded", "buyer-cancel", null, null))
        assertNull(SettledProof.settledKindsFor("buyer", "refunded", "buyer-cancel", null, null))
        assertEquals(listOf("auto-refund", "lapse-refund"), SettledProof.settledKindsFor("buyer", "refunded", "auto-refund", null, null))
        assertEquals(listOf("auto-refund", "lapse-refund"), SettledProof.settledKindsFor("buyer", "refunded", "lapse-refund", null, null))
        assertNull(SettledProof.settledKindsFor("buyer", "refunded", "auto-refund", null, amount)) // it tapped paid
        assertNull(SettledProof.settledKindsFor("seller", "refunded", "auto-refund", null, null))
        assertEquals(listOf("dispute-buyer"), SettledProof.settledKindsFor("seller", "released", null, "buyer", null))
        assertEquals(listOf("dispute-seller"), SettledProof.settledKindsFor("buyer", "refunded", null, "seller", null))
        assertNull(SettledProof.settledKindsFor("buyer", "released", null, "seller", null))
        assertNull(SettledProof.settledKindsFor("buyer", "released", null, null, null)) // no verified ruling
        assertNull(SettledProof.settledKindsFor("seller", "cancelled", "buyer-cancel", null, null))
    }

    @Test
    fun escrowTotalLeavesOutTheSweepAndLateCoins() {
        val b = "b".repeat(64)
        assertEquals(n(12), SettledProof.escrowTotal(listOf(deposit(n(5)), deposit(n(7), 150, b)), tx, sweepHeight))
        assertEquals(n(5), SettledProof.escrowTotal(listOf(deposit(n(5)), deposit(n(7), null, b)), tx, sweepHeight))
        assertEquals(n(5), SettledProof.escrowTotal(listOf(deposit(n(5)), deposit(n(7), sweepHeight, b)), tx, sweepHeight))
        assertEquals(n(5), SettledProof.escrowTotal(listOf(deposit(n(5)), deposit(n(9), 150, tx)), tx, sweepHeight))
        assertNull(SettledProof.escrowTotal(listOf(deposit(n(5)), Incoming(b, n(7), 3, false, null)), tx, sweepHeight)) // block unknown
        assertNull(SettledProof.escrowTotal(listOf(deposit(n(5), sweepHeight + 1)), tx, sweepHeight))
        assertNull(SettledProof.escrowTotal(emptyList(), tx, sweepHeight))
    }

    @Test
    fun boundedPaidEachSideBetweenItsSharesAtTheTakeAmountAndTheLargestSize() {
        val maxSet = listOf(Payout(buyer, n(900), true), Payout(feeWallet, n(50)), Payout(seller, n(50)))
        val minSet = listOf(Payout(buyer, n(700), true), Payout(feeWallet, n(40)), Payout(seller, n(260)))
        val b = SettledExpected.Bounded(minSet, maxSet, buyer, seller)
        val addrs = listOf(buyer, feeWallet, seller)
        fun paid(received: List<Long>, fee: Long, a: List<String> = addrs) = SettledProof.boundedPaid(b, n(1000), a, received.map(::n), n(fee))
        assertTrue(paid(listOf(790, 40, 160), 10))
        assertTrue(paid(listOf(890, 50, 50), 10)) // exactly the largest
        assertFalse(paid(listOf(901, 40, 50), 9)) // buyer above its largest share
        assertFalse(paid(listOf(880, 50, 49), 21)) // seller short of its surplus
        assertFalse(paid(listOf(700, 40, 160), 10)) // part of the escrow went elsewhere
        assertFalse(paid(listOf(790, 40, 160), 20_000_000_000)) // a fee above the cap
        assertFalse(paid(listOf(790, 40, 160), -1)) // a negative fee
        assertFalse(paid(listOf(790, 40), 10))
        assertTrue(paid(listOf(690, 50, 250), 10)) // the take amount's share, less the fee it bears
        assertFalse(paid(listOf(680, 60, 250), 10)) // buyer below its share at the take amount
        assertFalse(paid(listOf(700, 30, 261), 9)) // seller above its surplus at the take amount
        // Every other output is capped at what the largest size owes it.
        assertFalse(paid(listOf(800, 100, 90), 10)) // fee wallet above its largest share
        assertTrue(paid(listOf(800, 50, 140), 10))
        val withPayroll = addrs + payroll
        assertFalse(paid(listOf(800, 50, 130, 10), 10, withPayroll)) // owed nothing in the set
        assertTrue(paid(listOf(800, 50, 140, 0), 10, withPayroll))
    }

    @Test
    fun recheckingOnlyForAnAlarmThatNamesItsTimeForTheWindow() {
        assertEquals(60L * 60_000L, SettledProof.RECHECK_EVERY_MS)
        assertTrue(SettledProof.rechecking(1000, 1000 + SettledProof.RECHECK_WINDOW_MS - 1))
        assertFalse(SettledProof.rechecking(1000, 1000 + SettledProof.RECHECK_WINDOW_MS))
        assertFalse(SettledProof.rechecking(null, 0))
    }

    @Test
    fun theStatementNeverShowsItsTxKey() {
        val ok = verifySettledStatement(statement(), signed().sig, mod.signPublic, code, escrow, listOf("buyer-cancel"))
        assertTrue(ok is SettledStatementCheck.Ok)
        assertFalse(ok.toString().contains(txKey))
        // A trade code compared after normalising both (lower case, no dashes).
        assertTrue(verifySettledStatement(statement(), signed().sig, mod.signPublic, code.lowercase().replace("-", ""), escrow) is SettledStatementCheck.Ok)
        assertEquals(SettledStatementCheck.Refused("wrong-escrow"), verifySettledStatement(statement(), signed().sig, mod.signPublic, code, ""))
        assertEquals(SettledStatementCheck.Refused("bad-signature"), verifySettledStatement(statement(), signed().sig, mod.signPublic.uppercase(), code, escrow))
    }
}
