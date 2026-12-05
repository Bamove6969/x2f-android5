package com.x2f.demo

import com.x2f.demo.core.network.ApiErrorBody
import com.x2f.demo.core.network.X2fApiError
import com.x2f.demo.core.network.X2fApiException
import com.x2f.demo.core.state.BAN_NOTICE_PATH
import com.x2f.demo.core.state.CANT_DO_CODES
import com.x2f.demo.core.state.CANT_DO_DEFAULT_TITLE
import com.x2f.demo.core.state.CantDoSheet
import com.x2f.demo.core.state.CantDoTitle
import com.x2f.demo.core.state.FEEDBACK_LINE
import com.x2f.demo.core.state.LiveTradeStartState
import com.x2f.demo.core.state.LiveTradeStartViewModel
import com.x2f.demo.core.state.PRICE_MOVED
import com.x2f.demo.core.state.QUOTE_BANDS_VIEWS
import com.x2f.demo.core.state.QuoteBandsCopy
import com.x2f.demo.core.state.QuoteOffer
import com.x2f.demo.core.state.RateFirstCopy
import com.x2f.demo.core.state.TAKE_CANT_TITLE
import com.x2f.demo.core.state.TAKE_GENERIC
import com.x2f.demo.core.state.TRADE_BAN_NOTICE_LINE
import com.x2f.demo.core.state.TRADE_BAN_TEXT
import com.x2f.demo.core.state.TakeError
import com.x2f.demo.core.state.TradeBan
import com.x2f.demo.core.state.feedbackHref
import com.x2f.demo.core.state.isCantDoCode
import com.x2f.demo.core.state.liveTradeStartReturnsToQuote
import com.x2f.demo.core.state.minTradeOf
import com.x2f.demo.core.state.refusalExtraOf
import com.x2f.demo.core.state.takeCantDo
import com.x2f.demo.core.state.takeRefusalExtra
import com.x2f.demo.core.state.takeRefusalOf
import com.x2f.demo.core.state.takeRefusalText
import com.x2f.demo.core.state.tradeBanOf
import com.x2f.demo.core.state.tradeBanText
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.jsonObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.math.BigInteger

/** cantDoCodes.ts, takeErrors.ts and CantDoThat.tsx, ported (CantDo.kt, LiveQuoteFlow.kt). */
class CantDoTest {
    /** A hang (a mutant that loops) fails the test instead of holding the build. */
    @get:org.junit.Rule
    val timeout: org.junit.rules.Timeout = org.junit.rules.Timeout.seconds(30)

    private fun j(s: String): JsonObject = Json.parseToJsonElement(s).jsonObject
    private val none = JsonObject(emptyMap())
    private val offer = QuoteOffer(
        id = "o1", side = "sell", currency = "USD", posterTag = "satoshi_ghost", posterStage = "graduated", pricingMode = "market",
        marginBps = 0, amountUnit = "fiat", minAtomic = null, maxAtomic = null, minFiatCents = BigInteger.valueOf(5_000),
        maxFiatCents = BigInteger.valueOf(150_000), minTrades = 2, methodId = "ZELLE", adjustBps = 0, tiers = emptyList(), viewerTrades = null,
    )

    @Test
    fun codes_areTheWebsList_andFaultsOrAMovedPriceAreNotRefusals() {
        assertEquals(49, CANT_DO_CODES.size)
        assertEquals(CANT_DO_CODES.size, CANT_DO_CODES.toSet().size)
        listOf("starter-limit", "review-pending", "trade-ban", "cannot-block", "launch-cap", "below-min-trade", "team-not-empty", "lien")
            .forEach { assertTrue(it, isCantDoCode(it)) }
        listOf("price-changed", "ad-busy", "out-of-range", "network", "trading-paused", "wallet-not-ready", "not-found", "")
            .forEach { assertFalse(it, isCantDoCode(it)) }
        assertFalse(isCantDoCode(null))
        assertEquals("starter-limit", CANT_DO_CODES.first())
        assertEquals("team-not-empty", CANT_DO_CODES.last())
    }

    @Test
    fun feedbackHref_keepsOnlyAUsableCode() {
        assertEquals("/feedback?from=review-pending", feedbackHref("review-pending"))
        assertEquals("/feedback", feedbackHref(null))
        assertEquals("/feedback", feedbackHref("Trade-Ban"))
        assertEquals("/feedback", feedbackHref("a".repeat(41)))
        assertEquals("/feedback?from=${"a".repeat(40)}", feedbackHref("a".repeat(40)))
        assertEquals("/feedback", feedbackHref("x&y=1"))
    }

    @Test
    fun sheet_aTradeBanOnTakeGetsTheBansTitleAndLine_elsewhereTheFeedbackLine() {
        val ban = CantDoSheet(TAKE_CANT_TITLE, "b", "trade-ban", banNotice = true)
        assertEquals(CantDoTitle.TRADE_BAN, ban.shownTitle)
        assertEquals(TRADE_BAN_NOTICE_LINE, ban.line)
        assertEquals(BAN_NOTICE_PATH, ban.lineHref)
        val noNotice = CantDoSheet(TAKE_CANT_TITLE, "b", "trade-ban")
        assertEquals(TAKE_CANT_TITLE, noNotice.shownTitle)
        assertEquals(FEEDBACK_LINE, noNotice.line)
        assertEquals("/feedback?from=trade-ban", noNotice.lineHref)
        val other = CantDoSheet(TAKE_CANT_TITLE, "b", "lien", banNotice = true)
        assertEquals("This trade can't start", other.shownTitle)
        assertEquals(FEEDBACK_LINE, other.line)
        assertEquals("/feedback?from=lien", other.lineHref)
        assertEquals(CANT_DO_DEFAULT_TITLE, CantDoSheet(null, "b", "lien").shownTitle)
        assertEquals("If you feel this feature can be improved please leave feedback", FEEDBACK_LINE.before + FEEDBACK_LINE.link + FEEDBACK_LINE.after)
    }

    @Test
    fun tradeBan_readsOnlyAKnownReasonAndAnExactEnd() {
        assertEquals(TradeBan("abuse", null), tradeBanOf(j("""{"reasonCode":"abuse","until":null}""")))
        assertEquals(TradeBan("terms", "2026-12-06T15:00:00.000Z"), tradeBanOf(j("""{"reasonCode":"terms","until":"2026-12-06T15:00:00.000Z"}""")))
        assertNull(tradeBanOf(j("""{"reasonCode":"abuse"}""")))
        assertNull(tradeBanOf(j("""{"reasonCode":"spite","until":null}""")))
        assertNull(tradeBanOf(j("""{"reasonCode":"terms","until":"2026-12-06T15:00:00Z"}""")))
        assertNull(tradeBanOf(j("""{"reasonCode":"terms","until":"2026-13-06T15:00:00.000Z"}""")))
        assertNull(tradeBanOf(j("""{"reasonCode":"terms","until":5}""")))
        assertNull(tradeBanOf(j("""{"reasonCode":7,"until":null}""")))
        assertEquals(TRADE_BAN_TEXT, tradeBanText(null))
        assertEquals(
            "Your account is permanently banned from trading. Reason: Abuse of other traders. Trades you already started carry on.",
            tradeBanText(TradeBan("abuse", null)),
        )
        assertEquals(
            "Your account is banned from trading until 6 Dec 2026, 15:00 UTC. Reason: Breaking the Terms of Service. Trades you already started carry on.",
            tradeBanText(TradeBan("terms", "2026-12-06T15:00:00.000Z")),
        )
    }

    @Test
    fun minTrade_readsAtMostOneXmrOfAtomicUnits() {
        assertEquals("0.004 XMR", minTradeOf(j("""{"minAtomic":"4000000000"}""")))
        assertEquals("1 XMR", minTradeOf(j("""{"minAtomic":"1000000000000"}""")))
        assertNull(minTradeOf(j("""{"minAtomic":"1000000000001"}""")))
        assertNull(minTradeOf(j("""{"minAtomic":"0"}""")))
        assertNull(minTradeOf(j("""{"minAtomic":"04"}""")))
        assertNull(minTradeOf(j("""{"minAtomic":4000000000}""")))
        assertNull(minTradeOf(none))
    }

    @Test
    fun takeWords_everyRuleTheTakeCarries_andTheRestStaysInline() {
        assertEquals(
            "Your account is permanently banned from trading. Reason: Problems in trades. Trades you already started carry on.",
            takeRefusalText("trade-ban", j("""{"reasonCode":"trade-problems","until":null}"""), offer),
        )
        assertEquals(TRADE_BAN_TEXT, takeRefusalText("trade-ban", none, offer))
        assertEquals("For now, one trade can be worth at most $5,000. Try a smaller amount.", takeRefusalText("launch-cap", none, offer))
        assertEquals("The smallest trade on X2F is 0.004 XMR. Enter a larger amount.", takeRefusalText("below-min-trade", j("""{"minAtomic":"4000000000"}"""), offer))
        assertEquals("This is below X2F's smallest trade size. Enter a larger amount.", takeRefusalText("below-min-trade", none, offer))
        assertEquals(RateFirstCopy.INLINE, takeRefusalText("review-pending", none, offer))
        assertEquals("Your team role doesn't include this. The account owner can change your roles.", takeRefusalText("forbidden", none, offer))
        assertTrue(takeRefusalText("owner-only", none, offer).startsWith("Only the account owner can do this."))
        assertTrue(takeRefusalText("member-cannot-sign", none, offer).startsWith("Starting or accepting a trade stays on the account owner's device"))
        assertEquals("This offer needs at least 2 completed trades.", takeRefusalText("not-enough-trades", none, offer))
        // A rule with no take words of its own: the text map's default. A fault: the generic line.
        assertEquals("Your account cannot start this trade right now.", takeRefusalText("too-many-offers", none, offer))
        assertEquals(TAKE_GENERIC, takeRefusalText("network", none, offer))
        assertEquals(TAKE_GENERIC, takeRefusalText("not-found", none, offer))
        assertEquals(PRICE_MOVED, takeRefusalText("price-changed", none, offer))
    }

    @Test
    fun takeError_aRuleIsCantDoThats_aMovedQuoteOrAFaultIsInline() {
        assertEquals("lien", takeCantDo(TakeError(1, "lien")))
        assertEquals("review-pending", takeCantDo(TakeError(1, "review-pending")))
        assertNull(takeCantDo(TakeError(1, "ad-busy")))
        assertNull(takeCantDo(TakeError(1, "network")))
        assertNull(takeCantDo(TakeError(1, null, moved = true)))
        assertNull(takeCantDo(TakeError(1, "lien", moved = true)))
        assertNull(takeCantDo(null))
        assertEquals(PRICE_MOVED, takeRefusalOf(TakeError(1, null, moved = true), offer))
        assertEquals(TAKE_GENERIC, takeRefusalOf(TakeError(1, null), offer))
        assertEquals(PRICE_MOVED, takeRefusalOf(TakeError(1, "price-changed"), null))
        assertEquals(TAKE_GENERIC, takeRefusalOf(TakeError(1, "lien"), null))
        assertEquals(RateFirstCopy.INLINE, takeRefusalOf(TakeError(1, "review-pending"), offer))
        // Each error is its own: the same code twice is a second error (its popup opens again).
        assertFalse(TakeError(1, "lien") == TakeError(2, "lien"))
    }

    @Test
    fun theStartKeepsOnlyTheFieldsTheWordsRead_andGoesBackToTheQuoteForARefusal() {
        val raw = j("""{"error":"trade-ban","reasonCode":"abuse","until":null,"walletAddress":"4abc","stage":"starter","capUsdCents":"100","maxOpen":2,"minAtomic":"4","note":"x"}""")
        assertEquals(setOf("reasonCode", "until", "stage", "capUsdCents", "maxOpen", "minAtomic"), takeRefusalExtra(raw).keys)
        assertEquals(none, takeRefusalExtra(null))
        val e = X2fApiException(409, X2fApiError.from(ApiErrorBody(error = "trade-ban", raw = raw), null), ApiErrorBody(error = "trade-ban", raw = raw), "POST", "/v1/offers/o1/take")
        val refused = LiveTradeStartViewModel.refusalOf(e) as LiveTradeStartState.Refused
        assertEquals("trade-ban", refused.errorCode)
        assertFalse(refused.extra.containsKey("walletAddress"))
        assertEquals(takeRefusalExtra(raw), refusalExtraOf(refused))
        assertEquals(none, refusalExtraOf(LiveTradeStartState.QuoteMoved("price-changed")))
        // An older-style refusal body with only the code compares equal to the plain state.
        assertEquals(LiveTradeStartState.Refused("offer-busy"), LiveTradeStartState.Refused("offer-busy", takeRefusalExtra(j("""{"error":"offer-busy"}"""))))

        assertTrue(liveTradeStartReturnsToQuote(LiveTradeStartState.Refused("lien")))
        assertTrue(liveTradeStartReturnsToQuote(LiveTradeStartState.Refused("network")))
        assertTrue(liveTradeStartReturnsToQuote(LiveTradeStartState.QuoteMoved("price-changed")))
        // Banned and Terms have no live Android screen: the quote shows why instead.
        assertTrue(liveTradeStartReturnsToQuote(LiveTradeStartState.Refused("banned")))
        // 409 no-wallet goes to Your wallets in add mode instead.
        assertFalse(liveTradeStartReturnsToQuote(LiveTradeStartState.Refused("no-wallet")))
        assertFalse(liveTradeStartReturnsToQuote(LiveTradeStartState.SignedOut))
        assertFalse(liveTradeStartReturnsToQuote(LiveTradeStartState.Taking))
        assertFalse(liveTradeStartReturnsToQuote(LiveTradeStartState.Ready))
        assertFalse(liveTradeStartReturnsToQuote(LiveTradeStartState.NotRecorded("locked-rate")))
    }

    @Test
    fun bands_viewsAreTheWebsChips_withMarkupFirst() {
        assertEquals(listOf(true to "With markup", false to "Without"), QUOTE_BANDS_VIEWS)
        assertEquals("Amounts in XMR", QuoteBandsCopy.VIEWS_LABEL)
    }
}
