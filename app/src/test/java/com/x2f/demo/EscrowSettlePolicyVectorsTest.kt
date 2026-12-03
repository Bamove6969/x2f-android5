package com.x2f.demo

import com.x2f.demo.core.crypto.ChatProtocolV2
import com.x2f.demo.core.crypto.ChatRole
import com.x2f.demo.core.escrow.DerivedEscrowAddress
import com.x2f.demo.core.escrow.EscrowSettlePolicy
import com.x2f.demo.core.escrow.Outcome
import com.x2f.demo.core.escrow.Payout
import com.x2f.demo.core.escrow.PolicyContext
import com.x2f.demo.core.escrow.PolicyDeal
import com.x2f.demo.core.escrow.PolicyOwn
import com.x2f.demo.core.escrow.PolicyRuling
import com.x2f.demo.core.escrow.PolicySignedTerms
import com.x2f.demo.core.escrow.PolicyTakeDeal
import com.x2f.demo.core.escrow.PolicyTrade
import com.x2f.demo.core.security.PayoutOutput
import com.x2f.demo.core.security.PinnedPayout
import com.x2f.demo.core.security.SettlementKind
import com.x2f.demo.core.security.SignedRecovery
import com.x2f.demo.core.security.VerifiedRuling
import com.x2f.demo.core.security.shouldPromptPayoutConfirmation
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.boolean
import kotlinx.serialization.json.int
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.math.BigInteger

/**
 * [EscrowSettlePolicy] verdict for verdict against the web's own apps/web/src/escrow/policy.ts
 * (`policy-vectors.json`, tools/party-vectors/android-policy-vectors.mts): every candidate outcome of
 * every context (cosignPolicy), outcomeFor, rulingOutcomeFor, settledPayouts and deviceAmount. Ruling
 * statements are signed with a fixed moderation key; the wrong-key, tampered-signature, wrong-trade,
 * wrong-escrow, round-3 and wrong-payout statements must all be refused exactly as the web refuses them.
 */
class EscrowSettlePolicyVectorsTest {
    private val root: JsonObject = Json.parseToJsonElement(
        javaClass.classLoader!!.getResourceAsStream("policy-vectors.json")!!.bufferedReader().readText(),
    ).jsonObject

    private val routes: List<Pair<ChatRole, ChatRole>> = root.getValue("routes").jsonArray.map { r ->
        val a = r.jsonArray
        ChatRole.of(a[0].jsonPrimitive.content)!! to ChatRole.of(a[1].jsonPrimitive.content)!!
    }
    private val sets: List<List<Payout>> = root.getValue("sets").jsonArray.map { s ->
        s.jsonArray.map { p ->
            val o = p.jsonObject
            Payout(o.str("address"), BigInteger(o.str("amountAtomic")), o.getValue("bearsNetworkFee").jsonPrimitive.boolean)
        }
    }
    private val contexts = root.getValue("contexts").jsonArray.map { it.jsonObject }

    private fun JsonObject.str(k: String) = getValue(k).jsonPrimitive.content
    private fun JsonObject.optStr(k: String) = (get(k) as? JsonPrimitive)?.takeIf { it !is JsonNull }?.content
    private fun JsonObject.optLong(k: String) = optStr(k)?.toLong()
    private fun recovery(o: JsonObject, k: String) = (o[k] as? JsonObject)?.let { SignedRecovery(it.str("address"), it.str("amountAtomic").toLong()) }

    private fun contextOf(c: JsonObject): PolicyContext {
        val own = c.getValue("own").jsonObject
        val trade = c.getValue("trade").jsonObject
        val deal = c.getValue("deal").jsonObject
        val terms = c.getValue("signedTerms").jsonObject
        val ruling = c["ruling"]?.takeIf { it !is JsonNull }?.jsonObject
        return PolicyContext(
            role = ChatRole.of(c.str("role"))!!,
            own = PolicyOwn(own.optStr("payout")?.let { PinnedPayout(it) }, own.optStr("refund"), own.optLong("lienRecoveryAtomic"), own.optLong("sellerLienRecoveryAtomic"), own.optLong("buyerFeeOwedAtomic"), own.optLong("sellerFeeOwedAtomic")),
            balance = BigInteger(c.str("balance")),
            trade = PolicyTrade(trade.str("state"), trade.str("poster"), trade.str("amountAtomic").toLong(), trade.str("feeWallet"), trade.str("payrollWallet"), trade.optStr("paidAt"), trade.optStr("settling")),
            deal = PolicyDeal(deal.str("poster"), deal.str("amountAtomic").toLong()),
            signedTerms = PolicySignedTerms(
                terms.str("payout"), terms.str("refund"), recovery(terms, "lienRecovery"), recovery(terms, "sellerLienRecovery"),
                terms.optLong("buyerFeeOwedAtomic"), terms.optLong("sellerFeeOwedAtomic"),
            ),
            ruling = ruling?.let {
                // The party's own derived address, for this trade's escrow channel and this side's role (review N2).
                val escrow = DerivedEscrowAddress(ChatProtocolV2.channelFor(it.str("code"), "escrow"), ChatRole.of(c.str("role"))!!, it.str("escrowAddress"))
                PolicyRuling(it.str("code"), escrow, it.str("modSigningPublic"), it["statement"], it["sig"])
            },
        )
    }

    private fun kindOf(wire: String) = SettlementKind.valueOf(wire.uppercase().replace('-', '_'))

    private fun want(e: JsonElement?): Outcome? = (e as? JsonObject)?.let {
        Outcome(sets[it.getValue("set").jsonPrimitive.int], ChatRole.of(it.str("builder"))!!, ChatRole.of(it.str("cosigner"))!!)
    }

    @Test
    fun everyVerdictIsTheWebs() {
        assertTrue("contexts", contexts.size >= 400)
        var allowed = 0
        for (v in contexts) {
            val name = v.str("name")
            val c = contextOf(v.getValue("context").jsonObject)
            val verdicts = v.str("verdicts")
            val cands = v.getValue("candidates").jsonArray
            assertEquals(name, cands.size, verdicts.length)
            cands.forEachIndexed { i, cand ->
                val (s, r) = cand.jsonArray.map { it.jsonPrimitive.int }
                val (builder, cosigner) = routes[r]
                val got = EscrowSettlePolicy.cosignPolicy(c, Outcome(sets[s], builder, cosigner))
                assertEquals("$name: set $s ${builder.wire}->${cosigner.wire}", verdicts[i] == '1', got)
                if (got) allowed++
            }
            for ((k, e) in v.getValue("outcomeFor").jsonObject) assertEquals("$name outcomeFor $k", want(e), EscrowSettlePolicy.outcomeFor(kindOf(k), c))
            val ro = v.getValue("rulingOutcomeFor").jsonObject
            assertEquals("$name rulingOutcomeFor", want(ro["default"]), EscrowSettlePolicy.rulingOutcomeFor(c))
            assertEquals("$name rulingOutcomeFor buyer", want(ro["buyer"]), EscrowSettlePolicy.rulingOutcomeFor(c, ChatRole.BUYER))
            assertEquals("$name rulingOutcomeFor seller", want(ro["seller"]), EscrowSettlePolicy.rulingOutcomeFor(c, ChatRole.SELLER))
            for ((k, e) in v.getValue("settledPayouts").jsonObject) {
                val w = (e as? JsonPrimitive)?.takeIf { it !is JsonNull }?.int?.let { sets[it] }
                assertEquals("$name settledPayouts $k", w, EscrowSettlePolicy.settledPayouts(kindOf(k), c))
            }
        }
        assertTrue("allowed verdicts", allowed > 500)
    }

    @Test
    fun deviceAmountIsTheWebs() {
        for (d in root.getValue("deviceAmount").jsonArray.map { it.jsonObject }) {
            val deal = d.getValue("deal").jsonObject
            val take = PolicyTakeDeal(deal.str("poster"), deal.str("takeAmountAtomic").toLong(), deal.str("currency"), BigInteger(deal.str("centsPerXmr")), BigInteger(deal.str("maxFiatCents")))
            val got = try {
                EscrowSettlePolicy.deviceAmount(take, d.str("current").toLong(), d.str("balance").toLong(), d.str("unlocked").toLong(), d.str("sellerLienRecoveryAtomic").toLong(), d.str("sellerFeeOwedAtomic").toLong()).toString()
            } catch (_: Exception) {
                "error"
            }
            assertEquals(d.toString(), d.str("result"), got)
        }
    }

    private fun ctx(name: String): PolicyContext = contextOf(contexts.single { it.str("name") == name }.getValue("context").jsonObject)

    @Test
    fun aRulingIsCosignedOnlyUnderTheModerationKey() {
        val good = ctx("""{"role":"buyer","poster":"seller","state":"disputed","ruling":"valid"}""")
        val ruled = EscrowSettlePolicy.rulingOutcomeFor(good)
        assertNotNull(ruled)
        // The same set, signed by another key, or a tampered signature: never co-signed.
        for (bad in listOf("wrong-key", "bad-sig", "wrong-trade", "wrong-escrow", "round-3", "extra-key", "sig-number", "none")) {
            val c = ctx("""{"role":"buyer","poster":"seller","state":"disputed","ruling":"$bad"}""")
            assertFalse(bad, EscrowSettlePolicy.cosignPolicy(c, ruled!!))
            assertEquals(bad, null, EscrowSettlePolicy.rulingOutcomeFor(c))
        }
        // The API's unsigned "disputed" never allows a mod-built set outside a dispute either.
        assertFalse(EscrowSettlePolicy.cosignPolicy(ctx("""{"role":"buyer","poster":"seller","state":"secured","ruling":"valid"}"""), ruled!!))
    }

    @Test
    fun aBuyerPaysOutOnlyToItsPinnedAddressButASellerRulingNeedsNoPin() {
        val pinned = ctx("""{"role":"buyer","poster":"seller","state":"paid","paidAt":null}""")
        val release = EscrowSettlePolicy.outcomeFor(SettlementKind.RELEASE, pinned)!!
        assertTrue(release.to[0].address == pinned.signedTerms.payout)
        for (own in listOf("unpinned", "other")) {
            val c = ctx("""{"role":"buyer","poster":"seller","state":"paid","own":"$own","balance":"funds"}""")
            assertFalse(own, EscrowSettlePolicy.cosignPolicy(c, release))
        }
        // A buyer win pays the buyer: only with the pin. A verified seller win does not: no pin, and no prompt.
        val unpinned = ctx("""{"role":"buyer","poster":"seller","state":"disputed","ruling":"valid","own":"unpinned"}""")
        assertEquals(null, EscrowSettlePolicy.rulingOutcomeFor(unpinned, ChatRole.BUYER))
        val lost = ctx("""{"role":"buyer","poster":"seller","state":"disputed","ruling":"other-winner","own":"unpinned"}""")
        val sellerWin = EscrowSettlePolicy.rulingOutcomeFor(lost, ChatRole.SELLER)
        assertNotNull(sellerWin)
        assertTrue(sellerWin!!.to.none { it.address == lost.signedTerms.payout })
        val verified = VerifiedRuling("AB12-CD34-EF56-GH78", "5EscrowMultisigAddress", 1, "seller", true, sellerWin.to.map { PayoutOutput(it.address, it.amountAtomic.toLong()) })
        assertFalse(shouldPromptPayoutConfirmation("buyer", lost.signedTerms.payout, payoutPinned = false, ruling = verified))
    }

    @Test
    fun aRulingIsHonouredOnlyForThisSidesOwnDerivedEscrowAddressOnThisTrade() {
        // Review N2: the derived address must be this trade's escrow channel and this side's role.
        val good = ctx("""{"role":"buyer","poster":"seller","state":"disputed","ruling":"valid"}""")
        val ruled = EscrowSettlePolicy.rulingOutcomeFor(good)!!
        val r = good.ruling!!
        val otherRole = good.copy(ruling = r.copy(escrow = DerivedEscrowAddress(r.escrow.channel, ChatRole.SELLER, r.escrow.address)))
        assertFalse(EscrowSettlePolicy.cosignPolicy(otherRole, ruled))
        val signals = good.copy(ruling = r.copy(escrow = DerivedEscrowAddress(ChatProtocolV2.channelFor(r.code, "signals"), ChatRole.BUYER, r.escrow.address)))
        assertFalse(EscrowSettlePolicy.cosignPolicy(signals, ruled))
        val otherTrade = good.copy(ruling = r.copy(escrow = DerivedEscrowAddress(ChatProtocolV2.channelFor("WXYZ-2345-6789-ABCD", "escrow"), ChatRole.BUYER, r.escrow.address)))
        assertFalse(EscrowSettlePolicy.cosignPolicy(otherTrade, ruled))
        assertTrue(EscrowSettlePolicy.cosignPolicy(good, ruled))
    }

    @Test
    fun theBuyersPayoutCountsOnlyAsThePinnedPayoutOfTheSignedAddress() {
        val pinned = ctx("""{"role":"buyer","poster":"seller","state":"paid","paidAt":null}""")
        val release = EscrowSettlePolicy.outcomeFor(SettlementKind.RELEASE, pinned)!!
        assertFalse(EscrowSettlePolicy.cosignPolicy(pinned.copy(own = pinned.own.copy(payout = null)), release))
        assertFalse(EscrowSettlePolicy.cosignPolicy(pinned.copy(own = pinned.own.copy(payout = PinnedPayout("4" + "Z".repeat(94)))), release))
        assertFalse(pinned.own.toString().contains(pinned.signedTerms.payout))
    }
}
