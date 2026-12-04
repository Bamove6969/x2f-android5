package com.x2f.demo

import com.google.zxing.common.BitMatrix
import com.google.zxing.common.BitSource
import com.google.zxing.qrcode.decoder.QrDataStream
import com.google.zxing.qrcode.decoder.Decoder
import com.x2f.demo.core.crypto.AttestedDeal
import com.x2f.demo.core.crypto.AttestedRecovery
import com.x2f.demo.core.crypto.AttestedTerms
import com.x2f.demo.core.escrow.EscrowWalletEngine
import com.x2f.demo.core.escrow.MultisigAddressResult
import com.x2f.demo.core.escrow.MultisigPrepareResult
import com.x2f.demo.core.escrow.SignTxResult
import com.x2f.demo.core.escrow.SignalsVault
import com.x2f.demo.core.escrow.WalletEngineMode
import com.x2f.demo.core.network.ChatEnvelopeDto
import com.x2f.demo.core.network.FundingDto
import com.x2f.demo.core.network.LockedRateDto
import com.x2f.demo.core.network.TradeViewDto
import com.x2f.demo.core.network.TraderSummaryDto
import com.x2f.demo.core.network.X2fApiEndpoints
import com.x2f.demo.core.network.X2fSite
import com.x2f.demo.core.network.X2fStreamSignal
import com.x2f.demo.core.network.X2fStreamState
import com.x2f.demo.core.security.EscrowOutcome
import com.x2f.demo.core.security.PayoutOutput
import com.x2f.demo.core.security.SettlementPayout
import com.x2f.demo.core.security.VerifiedRuling
import com.x2f.demo.core.state.EscrowRunAction
import com.x2f.demo.core.state.EscrowRunHandle
import com.x2f.demo.core.state.EscrowRunPhase
import com.x2f.demo.core.state.EscrowRunSource
import com.x2f.demo.core.state.EscrowRunStatus
import com.x2f.demo.core.state.EscrowRunView
import com.x2f.demo.core.state.FeeWallets
import com.x2f.demo.core.state.FundMark
import com.x2f.demo.core.state.FundMarkStore
import com.x2f.demo.core.state.LiveActionResult
import com.x2f.demo.core.state.LiveChatCodec
import com.x2f.demo.core.state.LiveTradeEscrowSource
import com.x2f.demo.core.state.LiveTradeEventSource
import com.x2f.demo.core.state.LiveTradeUiState
import com.x2f.demo.core.state.LiveTradeViewModel
import com.x2f.demo.core.state.LocalEscrowFacts
import com.x2f.demo.core.state.SellerFundingFacts
import com.x2f.demo.core.state.UnsignedSettlement
import com.x2f.demo.core.state.amountToSend
import com.x2f.demo.core.state.exactXmr
import com.x2f.demo.core.state.formatXmrExact
import com.x2f.demo.core.state.fundedForGood
import com.x2f.demo.core.state.fundingIntegrityFailed
import com.x2f.demo.core.state.moneroUriOrNull
import com.x2f.demo.core.state.sellerFundingOf
import com.x2f.demo.core.state.sellerMayWalkAway
import com.x2f.demo.core.state.verifiedFunding
import com.x2f.demo.core.state.walletName
import com.x2f.demo.ui.screens.QR_QUIET_ZONE
import com.x2f.demo.ui.screens.SellerFundMode
import com.x2f.demo.ui.screens.qrMatrixOf
import com.x2f.demo.ui.screens.sellerFundUiOf
import com.x2f.demo.ui.screens.tradeRoomUiOf
import io.ktor.client.engine.mock.MockEngine
import io.ktor.client.engine.mock.respond
import io.ktor.client.request.HttpRequestData
import io.ktor.http.Headers
import io.ktor.http.HttpHeaders
import io.ktor.http.HttpMethod
import io.ktor.http.HttpStatusCode
import io.ktor.http.content.TextContent
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.math.BigInteger
import java.util.Collections

/** The seller's funding flow (web TradeFund.tsx, fund.ts, FundFallback.tsx, seams.ts; tests fundSeams.test.ts). */
class SellerFundingTest {

    // ----- the amount: escrowPlan over the attested terms ------------------------------------

    private fun terms(poster: String, take: Long, lien: Long? = null, owed: Long? = null) = AttestedTerms(
        deal = AttestedDeal(poster, BigInteger.valueOf(take), "USD", BigInteger.valueOf(33_000), BigInteger.valueOf(100_000), "interac", "00".repeat(32)),
        payWindowMin = 30,
        buyerPayout = "8" + "B".repeat(94),
        sellerRefund = "8" + "C".repeat(94),
        sellerLienRecovery = lien?.let { AttestedRecovery("8" + "E".repeat(94), BigInteger.valueOf(it)) },
        sellerFeeOwedAtomic = owed?.let(BigInteger::valueOf),
    )

    @Test
    fun theAmountIsEscrowPlanOverTheAttestedTerms() {
        // Buyer's ad: the seller funds the amount (the fee comes out of the buyer's payout).
        assertEquals(BigInteger.valueOf(1_250_000_000_000), sellerFundingOf(terms("buyer", 1_250_000_000_000))!!.fundsAtomic)
        // Seller's ad: amount + 1%.
        val own = sellerFundingOf(terms("seller", 1_250_000_000_000))!!
        assertEquals(BigInteger.valueOf(1_262_500_000_000), own.fundsAtomic)
        assertEquals(BigInteger.valueOf(12_500_000_000), own.feeAtomic)
        // fundSeams.test.ts: + the lien extra, + the owed fee.
        assertEquals(BigInteger.valueOf(1_375_000_000_000), sellerFundingOf(terms("buyer", 1_250_000_000_000, lien = 125_000_000_000))!!.fundsAtomic)
        assertEquals(BigInteger.valueOf(1_254_000_000_000), sellerFundingOf(terms("buyer", 1_250_000_000_000, owed = 4_000_000_000))!!.fundsAtomic)
        assertEquals(BigInteger.valueOf(1_254_000_000_001), sellerFundingOf(terms("buyer", 1_250_000_000_000, lien = 1, owed = 4_000_000_000))!!.fundsAtomic)
        // A fee that truncates: 1% of 616_024_783_000 + 1 atomic.
        assertEquals(BigInteger.valueOf(616_024_783_001 + 6_160_247_830), sellerFundingOf(terms("seller", 616_024_783_001))!!.fundsAtomic)
        // Fail closed: no terms, a bad poster, a non-positive amount.
        assertNull(sellerFundingOf(null))
        assertNull(sellerFundingOf(terms("mod", 1_000)))
        assertNull(sellerFundingOf(terms("seller", 0)))
    }

    @Test
    fun amountsAreFormattedTheWebsWay() {
        // fund.ts exactXmr: trailing zeros trimmed (the link and "Copy amount").
        assertEquals("1.25", exactXmr(BigInteger.valueOf(1_250_000_000_000)))
        assertEquals("5", exactXmr(BigInteger.valueOf(5_000_000_000_000)))
        assertEquals("0.610529733574", exactXmr(BigInteger.valueOf(610_529_733_574)))
        assertEquals("0.000000000001", exactXmr(BigInteger.ONE))
        // money.ts formatXmrExact: at least 6 places (what is shown).
        assertEquals("1.250000", formatXmrExact(BigInteger.valueOf(1_250_000_000_000)))
        assertEquals("0.610529733574", formatXmrExact(BigInteger.valueOf(610_529_733_574)))
        assertEquals("1.0000009", formatXmrExact(BigInteger.valueOf(1_000_000_900_000)))
        // moneroUri.ts: base58 address only, positive amount only.
        assertEquals("monero:$ESCROW?tx_amount=1.2625", moneroUriOrNull(ESCROW, BigInteger.valueOf(1_262_500_000_000)))
        assertNull(moneroUriOrNull("$ESCROW&tx_amount=9", BigInteger.ONE))
        assertNull(moneroUriOrNull(ESCROW.replace('A', '0'), BigInteger.ONE))
        assertNull(moneroUriOrNull(ESCROW, BigInteger.ZERO))
        assertEquals("Cake Wallet", walletName("cake"))
        assertEquals("your wallet", walletName("other"))
        assertEquals("your wallet", walletName(null))
    }

    @Test
    fun amountToSendMatchesTheWebVectors() {
        val funds = BigInteger.valueOf(1_250_000_000_000)
        fun b(v: Long) = BigInteger.valueOf(v)
        assertEquals(funds, amountToSend(funds, null, b(0)))
        assertEquals(funds, amountToSend(funds, b(0), b(0)))
        assertEquals(b(250_000_000_000), amountToSend(funds, b(1_000_000_000_000), b(0)))
        assertEquals(b(250_000_000_000), amountToSend(funds, b(1_000_000_000_000), b(1_000_000_000_000)))
        assertNull(amountToSend(funds, null, b(1_000_000_000_000)))
        assertNull(amountToSend(funds, b(0), b(1_000_000_000_000)))
        assertNull(amountToSend(funds, funds, b(0)))
        assertNull(amountToSend(funds, b(500_000_000_000), b(1_000_000_000_000)))
        assertNull(amountToSend(funds, b(500_000_000_000), funds))
        assertEquals(b(250_000_000_000), amountToSend(funds, b(1_000_000_000_000), b(500_000_000_000)))
    }

    @Test
    fun fundedForGoodOnlyFromConfirmedCoins() {
        val funds = BigInteger.valueOf(AMOUNT)
        assertFalse(fundedForGood(trade(), BigInteger.ZERO, funds))
        assertFalse(fundedForGood(trade(), null, funds))
        assertTrue(fundedForGood(trade(), funds, funds))
        assertTrue(fundedForGood(trade(received = FUNDS, confirmations = 1), null, null))
        assertFalse(fundedForGood(trade(received = FUNDS, confirmations = 0), null, null))
        // The API's full amount is the funding's, not the trade amount's.
        assertFalse(fundedForGood(trade(received = AMOUNT, confirmations = 1), null, null))
        assertTrue(fundedForGood(trade(state = "securing", funding = null), null, null))
    }

    @Test
    fun walkAwayOnlyBeforeFundStartedAndBeforeAnyCoins() {
        assertTrue(sellerMayWalkAway(trade(state = "setup")))
        assertTrue(sellerMayWalkAway(trade()))
        assertFalse(sellerMayWalkAway(trade().copy(fundStartedAt = "t")))
        assertFalse(sellerMayWalkAway(trade(received = 1)))
        assertFalse(sellerMayWalkAway(trade().copy(fundingSeenAt = "t")))
        assertFalse(sellerMayWalkAway(trade(state = "securing")))
    }

    // ----- integrity: the API's address and amount are only compared ---------------------------

    @Test
    fun theApisFundingIsOnlyComparedWithTheDevices() {
        val run = run()
        assertFalse(fundingIntegrityFailed(run, trade()))
        assertNotNull(verifiedFunding(run, trade()))
        // Another address, another amount, a malformed amount, another poster: integrity failure, nothing to fund.
        for (t in listOf(
            trade(apiAddress = OTHER),
            trade(apiFunds = "1262500000001"),
            trade(apiFunds = "1250000000000"),
            trade(apiFunds = "1.2625"),
            trade(apiFunds = "1".repeat(31)),
            trade().copy(poster = "buyer"),
        )) {
            assertTrue("$t", fundingIntegrityFailed(run, t))
            assertNull(verifiedFunding(run, t))
        }
        // The runtime's integrity codes; a seller run with its address but no funding it accepts.
        assertTrue(fundingIntegrityFailed(run.copy(error = "deal-mismatch", phase = EscrowRunPhase.ERROR), trade()))
        assertTrue(fundingIntegrityFailed(run.copy(sellerFunding = null), trade()))
        // Not ready, or no API funding: not verified (setting up), and no integrity failure.
        assertNull(verifiedFunding(run.copy(phase = EscrowRunPhase.SETTING_UP), trade()))
        assertNull(verifiedFunding(run, trade(funding = null)))
        assertNull(verifiedFunding(null, trade()))
    }

    // ----- the card ---------------------------------------------------------------------------

    private fun ui(trade: TradeViewDto, run: EscrowRunView?, opened: Boolean = false, fundedMark: Boolean = false) =
        sellerFundUiOf(LiveTradeUiState(tradeCode = CODE, loading = false, trade = trade, escrowRun = run, fundOpened = opened, fundFundedMark = fundedMark))

    @Test
    fun theCardShowsTheDevicesAddressAndExactAmountWithALinkBuiltHere() {
        val u = ui(trade(), run())!!
        assertEquals(SellerFundMode.FUNDING, u.mode)
        assertEquals(ESCROW, u.address)
        assertEquals("monero:$ESCROW?tx_amount=1.2625", u.send!!.uri)
        assertEquals("1.2625", u.send!!.copyText)
        assertEquals("1.262500", u.send!!.shownXmr)
        assertFalse(u.send!!.rest)
        assertEquals("1.262500", u.fundsXmr)
        assertEquals("Includes X2F fee (1%, your ad) · 0.012500 XMR", u.feeLine)
        assertEquals("Waiting for you to fund", u.chip)
        assertEquals("Cake Wallet", u.walletName)
        assertFalse(u.addressOnly)
        // The API's own link (another address and amount) is never used.
        assertEquals(u, ui(trade().copy(funding = trade().funding!!.copy(uri = "monero:$OTHER?tx_amount=99")), run()))
        // An API that names no address yet: the device's address still shows (the API's is only ever compared).
        assertEquals(ESCROW, ui(trade(apiAddress = null), run())!!.address)
        // No card for the buyer, nor on a state past securing.
        assertNull(ui(trade().copy(role = "buyer"), run()))
        assertNull(ui(trade(state = "secured", funding = null), run()))
    }

    @Test
    fun noAddressWhileSettingUpOrOnAnIntegrityFailure() {
        val setup = ui(trade(state = "setup"), run().copy(phase = EscrowRunPhase.SETTING_UP, escrowAddress = null, sellerFunding = null))!!
        assertEquals(SellerFundMode.SETTING_UP, setup.mode)
        assertNull(setup.address)
        assertNull(setup.send)
        assertTrue(setup.keepOpen)
        assertNull(setup.cancelLabel) // the web offers cancel during setup only once the escrow stopped for good
        val ready = ui(trade(), run().copy(phase = EscrowRunPhase.SETTING_UP))!!
        assertEquals("Time to fund", ready.chip)
        assertNull(ready.address)

        val bad = ui(trade(apiFunds = "1262500000001"), run())!!
        assertEquals(SellerFundMode.INTEGRITY_FAILED, bad.mode)
        assertNull(bad.address)
        assertNull(bad.send)
        assertNull(bad.fundsXmr)
        assertEquals("Cancel", bad.cancelLabel) // walk-away still possible
        val badAddress = ui(trade(apiAddress = OTHER), run())!!
        assertEquals(SellerFundMode.INTEGRITY_FAILED, badAddress.mode)
        assertNull(badAddress.address)

        val stopped = ui(trade(), run().copy(phase = EscrowRunPhase.ERROR, error = "escrow-failed", retryable = false))!!
        assertEquals(SellerFundMode.SETTING_UP, stopped.mode)
        assertEquals("Cancel", stopped.cancelLabel)
        assertFalse(stopped.keepOpen)
        val retryable = ui(trade(), run().copy(phase = EscrowRunPhase.ERROR, error = "escrow-failed", retryable = true))!!
        assertNull(retryable.cancelLabel)
        val proposing = ui(trade().copy(fundStartedAt = "t"), run().copy(phase = EscrowRunPhase.ERROR, error = "escrow-failed"))!!
        assertEquals("Propose cancel", proposing.cancelLabel)
        val proposed = ui(trade().copy(fundStartedAt = "t", cancelProposedBy = "seller"), run().copy(phase = EscrowRunPhase.ERROR, error = "escrow-failed"))!!
        assertNull(proposed.cancelLabel)
        assertTrue(proposed.cancelProposed)
    }

    @Test
    fun afterAShortPaymentOnlyTheRemainderTheDeviceSawOrTheAddressAlone() {
        val part = BigInteger.valueOf(1_000_000_000_000)
        val rest = ui(trade(received = 1_000_000_000_000), run().copy(receivedAtomic = part))!!
        assertEquals("monero:$ESCROW?tx_amount=0.2625", rest.send!!.uri)
        assertTrue(rest.send!!.rest)
        assertEquals("Received 1.000000 of 1.262500 XMR, send the rest", rest.shortNotice)
        // Only the API saw it: the address alone, the rest as text.
        val apiOnly = ui(trade(received = 1_000_000_000_000), run().copy(receivedAtomic = BigInteger.ZERO))!!
        assertNull(apiOnly.send)
        assertEquals(ESCROW, apiOnly.address)
        assertTrue(apiOnly.addressOnly)
        assertEquals("0.262500", apiOnly.restXmr)
    }

    @Test
    fun onceFundedTheAddressIsNeverShownAgain() {
        val funds = BigInteger.valueOf(FUNDS)
        // The device's 0-conf reading covers it: funded now (not for good).
        val zeroConf = ui(trade(), run().copy(receivedAtomic = funds, confirmedAtomic = BigInteger.ZERO))!!
        assertEquals(SellerFundMode.FUNDED, zeroConf.mode)
        assertNull(zeroConf.address)
        assertNull(zeroConf.send)
        assertEquals("Securing escrow · confirmations 0 of 10. Neither of you can take it alone now.", zeroConf.lead)
        // The API sees all of it.
        assertNull(ui(trade(received = FUNDS), run())!!.address)
        // The mark kept from an earlier reading: never again, whatever the readings say now.
        assertNull(ui(trade(), run(), fundedMark = true)!!.address)
        // The room's party card drops the address while the funding card shows.
        val room = tradeRoomUiOf(LiveTradeUiState(tradeCode = CODE, loading = false, trade = trade(), escrowRun = run(), fundFundedMark = true))
        assertNull(room.escrowParty!!.address)
        assertNotNull(room.sellerFund)
    }

    @Test
    fun theBuyerNeverSeesTheEscrowAddress() {
        // The buyer's run has its committed address; the room shows the party card without it, in every state.
        val buyerRun = EscrowRunView.of(runStatus().copy(role = "buyer", sellerFunding = null))
        for (state in listOf("setup", "funding", "securing", "secured", "paid", "settling", "disputed", "released")) {
            val room = tradeRoomUiOf(LiveTradeUiState(tradeCode = CODE, loading = false, trade = trade(state = state, funding = null).copy(role = "buyer"), escrowRun = buyerRun))
            assertNotNull(state, room.escrowParty)
            assertNull(state, room.escrowParty!!.address)
            assertNull(state, room.sellerFund)
        }
        // Nor does the seller outside the funding card: once secured, the address is gone for good.
        val sellerRoom = tradeRoomUiOf(LiveTradeUiState(tradeCode = CODE, loading = false, trade = trade(state = "secured", funding = null), escrowRun = run()))
        assertNull(sellerRoom.sellerFund)
        assertNull(sellerRoom.escrowParty!!.address)
        // While funding, the seller's address is in the funding card only.
        val funding = tradeRoomUiOf(LiveTradeUiState(tradeCode = CODE, loading = false, trade = trade(), escrowRun = run()))
        assertNull(funding.escrowParty!!.address)
        assertEquals(ESCROW, funding.sellerFund!!.address)
    }

    @Test
    fun aLapsedTradeSaysWhatHappensToTheCoins() {
        assertEquals(SellerFundMode.LAPSED, ui(trade(state = "lapsed", funding = null), null)!!.mode)
        assertTrue(ui(trade(state = "lapsed", funding = null, received = 5), null)!!.lead!!.contains("goes back to your refund address"))
        assertNull(ui(trade(state = "lapsed", funding = null), null)!!.address)
    }

    @Test
    fun theQrCodeEncodesExactlyTheLinkWithAQuietZone() {
        val uri = moneroUriOrNull(ESCROW, BigInteger.valueOf(FUNDS))!!
        val qr = qrMatrixOf(uri)!!
        assertEquals(0, (qr.size - 2 * QR_QUIET_ZONE - 17) % 4) // version sizes are 17 + 4v
        assertTrue(qr.isDark(QR_QUIET_ZONE, QR_QUIET_ZONE)) // the top-left finder starts at the quiet zone's edge
        for (i in 0 until qr.size) {
            assertFalse(qr.isDark(i, 0))
            assertFalse(qr.isDark(0, i))
            assertFalse(qr.isDark(i, qr.size - 1))
        }
        // Decodes back to the same link.
        val n = qr.size - 2 * QR_QUIET_ZONE
        val bits = BitMatrix(n)
        for (y in 0 until n) for (x in 0 until n) if (qr.isDark(x + QR_QUIET_ZONE, y + QR_QUIET_ZONE)) bits.set(x, y)
        assertEquals(uri, Decoder().decode(bits).text)
    }

    @Test
    fun theQrCodeIsPlainByteModeWithNoEciSegment() {
        val uri = moneroUriOrNull(ESCROW, BigInteger.valueOf(FUNDS))!!
        fun stream(qr: com.x2f.demo.ui.screens.QrMatrix): Pair<Int, BitSource> {
            val n = qr.size - 2 * QR_QUIET_ZONE
            val bits = BitMatrix(n)
            for (y in 0 until n) for (x in 0 until n) if (qr.isDark(x + QR_QUIET_ZONE, y + QR_QUIET_ZONE)) bits.set(x, y)
            val (version, data) = QrDataStream.of(bits)
            return version to BitSource(data)
        }
        val (version, src) = stream(qrMatrixOf(uri)!!)
        // One byte-mode segment (0100), never an ECI header (0111): what qrcode-generator writes for the web.
        assertEquals(0b0100, src.readBits(4))
        assertEquals(uri.length, src.readBits(if (version <= 9) 8 else 16))
        assertEquals(uri, String(ByteArray(uri.length) { src.readBits(8).toByte() }, Charsets.US_ASCII))
        if (src.available() >= 4) assertEquals(0, src.readBits(4)) // the terminator: no second segment
        // The probe tells them apart: a character-set hint makes ZXing write an ECI header first.
        val hinted = com.google.zxing.qrcode.encoder.Encoder.encode(
            uri,
            com.google.zxing.qrcode.decoder.ErrorCorrectionLevel.M,
            mapOf(com.google.zxing.EncodeHintType.CHARACTER_SET to "UTF-8"),
        ).matrix
        val hb = BitMatrix(hinted.width)
        for (y in 0 until hinted.width) for (x in 0 until hinted.width) if (hinted.get(x, y).toInt() == 1) hb.set(x, y)
        assertEquals(0b0111, BitSource(QrDataStream.of(hb).second).readBits(4))
    }

    @Test
    fun aMalformedApiReceivedAmountFailsClosed() {
        for (bad in listOf("", "-1", "1e12", "0x10", "1.5", " 1", "1".repeat(31))) {
            val t = trade().copy(receivedAtomic = bad)
            assertTrue(bad, fundingIntegrityFailed(run(), t))
            assertTrue(bad, fundingIntegrityFailed(null, t))
            assertNull(bad, verifiedFunding(run(), t))
            for (r in listOf(run(), null)) {
                val u = ui(t, r)!!
                assertEquals(bad, SellerFundMode.INTEGRITY_FAILED, u.mode)
                assertNull(bad, u.address)
                assertNull(bad, u.send)
                assertNull(bad, u.restXmr)
            }
        }
        // A plain amount is fine.
        assertFalse(fundingIntegrityFailed(run(), trade().copy(receivedAtomic = "0")))
    }

    @Test
    fun fundMarksAreKeptInTheVaultAndSurviveAFailingOne() {
        val vault = MapVault()
        FundMarkStore(vault).set(CODE, FundMark.OPENED)
        assertTrue(FundMarkStore(vault).has(CODE, FundMark.OPENED))
        assertFalse(FundMarkStore(vault).has(CODE, FundMark.FUNDED))
        assertFalse(FundMarkStore(vault).has("ZZZZ-EFGH-JKMN-PQRS", FundMark.OPENED))
        val broken = object : SignalsVault {
            override fun read(key: String): String? = throw IllegalStateException("locked")
            override fun contains(key: String) = false
            override fun write(key: String, value: String) = throw IllegalStateException("locked")
        }
        val s = FundMarkStore(broken)
        assertFalse(s.has(CODE, FundMark.FUNDED))
        s.set(CODE, FundMark.FUNDED)
        assertTrue(s.has(CODE, FundMark.FUNDED))
    }

    // ----- the room: fund-started, the hold, cancel -------------------------------------------

    private val requests = Collections.synchronizedList(mutableListOf<HttpRequestData>())
    private val posted = Collections.synchronizedList(mutableListOf<String>())
    @Volatile private var tradeNow = trade()
    @Volatile private var eventStatus = HttpStatusCode.OK
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Unconfined)

    @After
    fun tearDown() = scope.cancel()

    private fun api(): X2fApiEndpoints {
        val engine = MockEngine { req ->
            requests += req
            val path = req.url.encodedPath
            val json = Headers.build { append(HttpHeaders.ContentType, "application/json") }
            fun view() = Json.encodeToString(TradeViewDto.serializer(), tradeNow)
            when {
                path == "/v1/trades/$CODE" -> respond(view(), HttpStatusCode.OK, json)
                path == "/v1/trades/$CODE/events" -> {
                    val type = Json.parseToJsonElement((req.body as TextContent).text).jsonObject["type"]!!.jsonPrimitive.content
                    posted += type
                    if (eventStatus != HttpStatusCode.OK) return@MockEngine respond("""{"error":"wrong-state"}""", eventStatus, json)
                    tradeNow = when (type) {
                        "fund-started" -> tradeNow.copy(fundStartedAt = "2026-11-01T00:31:00.000Z")
                        "walk-away" -> tradeNow.copy(state = "cancelled", funding = null)
                        "propose-cancel" -> tradeNow.copy(cancelProposedBy = "seller")
                        else -> tradeNow
                    }
                    respond(view(), HttpStatusCode.OK, json)
                }
                path == "/v1/trades/$CODE/chat" -> respond("""{"chat":"chat1","role":"seller"}""", HttpStatusCode.OK, json)
                path == "/v1/chats/chat1/envelopes" -> respond("""{"envelopes":[],"more":false}""", HttpStatusCode.OK, json)
                else -> respond("""{"error":"not-found"}""", HttpStatusCode.NotFound, json)
            }
        }
        return X2fApiEndpoints(trader = X2fSite(baseUrlProvider = { "https://x2f.example" }), engine = engine)
    }

    private fun vm(status: EscrowRunStatus = runStatus(), marks: FundMarkStore = FundMarkStore(MapVault())) = LiveTradeViewModel(
        CODE, api(), Events(), Wallet(), NoEscrow(), Codec(), "00".repeat(32), FeeWallets("4" + "D".repeat(94), "4" + "F".repeat(94)),
        scope = scope, escrowRuns = Runs(status), fundMarks = marks,
    )

    private fun await(vm: LiveTradeViewModel, what: String, ok: (LiveTradeUiState) -> Boolean) = runBlocking {
        try {
            withTimeout(5_000) { while (!ok(vm.state.value)) delay(10) }
        } catch (e: Exception) {
            throw AssertionError("timed out waiting for $what; state=${vm.state.value}", e)
        }
    }

    private fun ready(vm: LiveTradeViewModel) = await(vm, "the funding card") { sellerFundUiOf(it)?.send != null }

    @Test
    fun theHoldOpensTheWalletOncePerTradeAndPostsFundStartedOnce() {
        val marks = FundMarkStore(MapVault())
        val vm = vm(marks = marks)
        ready(vm)
        assertTrue(vm.claimWalletOpen())
        assertFalse(vm.claimWalletOpen())
        await(vm, "fund-started recorded") { it.trade?.fundStartedAt != null }
        assertEquals(listOf("fund-started"), posted.toList())
        assertTrue(vm.state.value.fundOpened)
        assertTrue(marks.has(CODE, FundMark.OPENED))
        // Copying afterwards sends nothing more: the API has it.
        assertFalse(runBlocking { vm.fundStarted() })
        assertEquals(1, posted.size)
        // A new room for the same trade: the hold never opens the wallet again.
        assertFalse(vm(marks = marks).also { ready(it) }.claimWalletOpen())
    }

    @Test
    fun aLostFundStartedIsSentAgainOnALaterReadWhileTheDeviceRemembersTheHold() {
        val marks = FundMarkStore(MapVault())
        eventStatus = HttpStatusCode.ServiceUnavailable
        val vm = vm(marks = marks)
        ready(vm)
        assertTrue(vm.claimWalletOpen())
        runBlocking { withTimeout(5_000) { while (posted.isEmpty()) delay(10) } }
        assertNull(vm.state.value.trade!!.fundStartedAt)
        eventStatus = HttpStatusCode.OK
        // A later read (the failed answer may still be on its way back when the first one runs).
        runBlocking {
            withTimeout(5_000) {
                while (vm.state.value.trade?.fundStartedAt == null) {
                    vm.refresh()
                    delay(50)
                }
            }
        }
        assertEquals("fund-started", posted.last())
    }

    @Test
    fun fundStartedOnlyForTheSellerInFunding() {
        tradeNow = trade(state = "setup")
        val vm = vm()
        await(vm, "loaded") { it.trade != null }
        assertFalse(runBlocking { vm.fundStarted() })
        assertTrue(posted.isEmpty())
    }

    @Test
    fun cancelWalksAwayBeforeFundStartedAndProposesAfter() {
        val vm = vm()
        ready(vm)
        assertEquals(LiveActionResult.Done, runBlocking { vm.cancelTrade() })
        assertEquals(listOf("walk-away"), posted.toList())

        posted.clear()
        tradeNow = trade().copy(fundStartedAt = "t")
        val after = vm()
        await(after, "loaded") { it.trade?.fundStartedAt != null }
        assertEquals(LiveActionResult.Done, runBlocking { after.cancelTrade() })
        assertEquals(listOf("propose-cancel"), posted.toList())
        assertEquals(LiveActionResult.Refused("cannot-cancel"), runBlocking { after.cancelTrade() })
        assertEquals(1, posted.size)
    }

    @Test
    fun aCancelTheTradeOutranIsSaidSo() {
        eventStatus = HttpStatusCode.Conflict
        val vm = vm()
        ready(vm)
        assertEquals(LiveActionResult.Failed("cancel-too-late"), runBlocking { vm.cancelTrade() })
        assertEquals("This trade can't be cancelled from here any more.", tradeRoomUiOf(vm.state.value).errorText)
    }

    @Test
    fun confirmedCoinsSetTheFundedMarkForGood() {
        val marks = FundMarkStore(MapVault())
        val funds = BigInteger.valueOf(FUNDS)
        vm(runStatus().copy(receivedAtomic = funds, confirmedAtomic = funds), marks).also { v -> await(v, "funded mark") { it.fundFundedMark } }
        assertTrue(marks.has(CODE, FundMark.FUNDED))
        // A 0-conf reading sets none.
        val other = FundMarkStore(MapVault())
        vm(runStatus().copy(receivedAtomic = funds, confirmedAtomic = BigInteger.ZERO), other).also { v -> await(v, "loaded") { it.escrowRun != null && it.trade != null } }
        assertFalse(other.has(CODE, FundMark.FUNDED))
    }

    // ----- fakes and fixtures -----------------------------------------------------------------

    private class MapVault : SignalsVault {
        val map = java.util.concurrent.ConcurrentHashMap<String, String>()
        override fun read(key: String): String? = map[key]
        override fun contains(key: String) = map.containsKey(key)
        override fun write(key: String, value: String) { map[key] = value }
    }

    private class Events : LiveTradeEventSource {
        override val state = MutableStateFlow<X2fStreamState>(X2fStreamState.Connected)
        override val signals = MutableSharedFlow<X2fStreamSignal>(extraBufferCapacity = 16)
        override val resync = MutableStateFlow<X2fStreamSignal.Resync?>(X2fStreamSignal.Resync(reconnect = false, connection = 1))
    }

    private class Wallet : EscrowWalletEngine {
        override val mode = WalletEngineMode.STAGING_TEST
        override suspend fun prepareMultisig(tradeCode: String) = MultisigPrepareResult(tradeCode, "info", "pk")
        override suspend fun makeMultisig(tradeCode: String, peerMultisigInfos: List<String>) = MultisigAddressResult(tradeCode, ESCROW)
        override suspend fun cosignTransaction(
            tradeCode: String, escrowAddress: String, outcome: EscrowOutcome, ownRole: String, ownPayoutAddress: String, payoutPinned: Boolean,
            outputs: List<PayoutOutput>, ruling: VerifiedRuling?, firstRecordedWinner: String?, unsignedTxHex: String,
        ): SignTxResult = SignTxResult.Refused("not-in-this-test")
    }

    private class NoEscrow : LiveTradeEscrowSource {
        override suspend fun localFacts(tradeCode: String, role: String): LocalEscrowFacts? = null
        override suspend fun pendingSettlement(tradeCode: String, outcome: EscrowOutcome): UnsignedSettlement? = null
        override suspend fun handOff(tradeCode: String, outcome: EscrowOutcome, signed: SignTxResult.Signed) = Unit
        override suspend fun recordPaid(tradeCode: String, fiatCents: String) = Unit
        override suspend fun recordRulingWinner(tradeCode: String, winner: String) = Unit
    }

    private class Codec : LiveChatCodec {
        override suspend fun seal(chat: String, text: String): JsonObject = buildJsonObject { put("box", text) }
        override suspend fun open(chat: String, envelope: ChatEnvelopeDto): String? = null
    }

    private class Runs(status: EscrowRunStatus) : EscrowRunSource {
        private val handle = object : EscrowRunHandle {
            override val status = MutableStateFlow(status)
            override suspend fun act(action: EscrowRunAction) = Unit
        }
        override suspend fun open(code: String): EscrowRunHandle = handle
        override fun close(code: String) = Unit
    }

    private companion object {
        const val CODE = "ABCD-EFGH-JKMN-PQRS"
        const val AMOUNT = 1_250_000_000_000L
        const val FUNDS = 1_262_500_000_000L // a seller's ad: amount + 1%
        val ESCROW = "5" + "A".repeat(94)
        val OTHER = "5" + "B".repeat(94)
        val FACTS = SellerFundingFacts("seller", BigInteger.valueOf(FUNDS), BigInteger.valueOf(12_500_000_000), BigInteger.ZERO, BigInteger.ZERO)

        fun runStatus() = EscrowRunStatus(
            phase = EscrowRunPhase.READY, role = "seller", escrowAddress = ESCROW,
            receivedAtomic = BigInteger.ZERO, confirmedAtomic = BigInteger.ZERO, sellerFunding = FACTS,
        )

        fun run() = EscrowRunView.of(runStatus())

        fun trade(
            state: String = "funding",
            received: Long = 0,
            confirmations: Int = 0,
            apiAddress: String? = ESCROW,
            apiFunds: String = FUNDS.toString(),
            funding: FundingDto? = FundingDto(apiFunds, apiAddress, "monero:$apiAddress?tx_amount=1.2625", "cake"),
        ) = TradeViewDto(
            code = CODE, role = "seller", poster = "seller", state = state, counterparty = TraderSummaryDto(tradeTag = "bob"),
            methodId = "interac", amountAtomic = AMOUNT.toString(), fiatCents = "41250", lockedRate = LockedRateDto("USD", "33000"),
            maxFiatCents = "100000", receivedAtomic = received.toString(), confirmations = confirmations, funding = funding,
            fundBy = "2026-11-01T01:00:00.000Z", takenAt = "2026-11-01T00:00:00.000Z", serverNow = "2026-11-01T00:30:00.000Z",
        )
    }
}
