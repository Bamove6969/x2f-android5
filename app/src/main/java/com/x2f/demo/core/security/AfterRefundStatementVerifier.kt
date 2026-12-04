package com.x2f.demo.core.security

import com.x2f.demo.core.crypto.Ed25519RulingVerifier
import com.x2f.demo.core.crypto.JcaEd25519RulingVerifier
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import java.math.BigInteger

/*
 * On-device verification of the moderation service's signed after-refund statement (review p4t22 M2): a port of
 * Bamove6969/X2F packages/trade/src/rulingStatement.ts `afterRefundStatementValid`, checked against the golden
 * vectors in docs/android-crypto-vectors.json (`afterRefundStatement`, GoldenCryptoVectorsTest).
 *
 * An after-refund ruling that orders the seller to send the trade's XMR back to the buyer (`seller-sends-xmr`):
 * the escrow is already refunded, so the seller pays by hand, and the seller's app shows the pay form only for a
 * statement that verifies here against the pinned moderation key, for this trade, with this device's own amount
 * and the buyer's attested address. A compromised API cannot invent the order under a moderator's name.
 * Bytes signed: UTF-8 of `x2f/ruling-statement-after-refund/v1\0` + canonical JSON of the whole statement.
 */

/** A well-formed after-refund statement (v 1). */
data class AfterRefundStatement(
    val trade: String,
    val round: Int,
    val rulingId: String,
    /** `seller-sends-xmr` | `seller-returns-fiat` | `no-action`. */
    val outcome: String,
    val amountAtomic: String,
    val buyerPayout: String,
    val issuedAt: String,
) {
    override fun toString(): String = "AfterRefundStatement(round=$round, outcome=$outcome)"
}

/** The verdict; [Refused.reason] is one of bad-signature, wrong-trade, wrong-amount, wrong-address. */
sealed interface AfterRefundStatementCheck {
    data class Ok(val statement: AfterRefundStatement) : AfterRefundStatementCheck
    data class Refused(val reason: String) : AfterRefundStatementCheck
}

/** @x2f/staff AFTER_REFUND_OUTCOMES. */
val AFTER_REFUND_OUTCOMES: Set<String> = setOf("seller-sends-xmr", "seller-returns-fiat", "no-action")

private const val AFTER_REFUND_DOMAIN = "x2f/ruling-statement-after-refund/v1\u0000"
private val AFTER_REFUND_KEYS = setOf("v", "kind", "trade", "round", "rulingId", "outcome", "amountAtomic", "buyerPayout", "issuedAt")
private val AR_ATOMIC = Regex("^[1-9][0-9]{0,30}$")
private val AR_HEX_KEY = Regex("^[0-9a-f]{64}$")
private val AR_HEX_SIG = Regex("^[0-9a-f]{128}$")

/**
 * afterRefundStatementValid. In order: the exact shape and the signature under [modSigningPublicHex]
 * (`bad-signature`, also for any malformed input); the trade after normalising both (`wrong-trade`); exactly
 * [expectAmountAtomic] (`wrong-amount`); exactly [expectBuyerPayout] (`wrong-address`). Never throws.
 */
fun verifyAfterRefundStatement(
    statement: JsonElement?,
    sig: JsonElement?,
    modSigningPublicHex: String,
    expectTrade: String,
    expectAmountAtomic: BigInteger,
    expectBuyerPayout: String,
    verifier: Ed25519RulingVerifier = JcaEd25519RulingVerifier(),
): AfterRefundStatementCheck {
    val bad = AfterRefundStatementCheck.Refused("bad-signature")
    return try {
        val s = parseAfterRefund(statement) ?: return bad
        val sigHex = (sig as? JsonPrimitive)?.takeIf { it.isString }?.content ?: return bad
        if (!AR_HEX_SIG.matches(sigHex) || !AR_HEX_KEY.matches(modSigningPublicHex)) return bad
        val message = (AFTER_REFUND_DOMAIN + canonicalJson(statement!!)).toByteArray(Charsets.UTF_8)
        val key = JcaEd25519RulingVerifier.publicKeyFromRaw32Bytes(arHex(modSigningPublicHex))
        if (!verifier.verify(key, message, arHex(sigHex))) return bad
        val trade = normalizeTradeCode(s.trade)
        val expected = normalizeTradeCode(expectTrade)
        if (trade == null || expected == null || trade != expected) return AfterRefundStatementCheck.Refused("wrong-trade")
        if (expectAmountAtomic.toString() != s.amountAtomic) return AfterRefundStatementCheck.Refused("wrong-amount")
        if (expectBuyerPayout.isEmpty() || expectBuyerPayout != s.buyerPayout) return AfterRefundStatementCheck.Refused("wrong-address")
        AfterRefundStatementCheck.Ok(s)
    } catch (_: Exception) {
        bad
    }
}

/** isAfterRefundStatement: exactly the shape, or null. */
private fun parseAfterRefund(element: JsonElement?): AfterRefundStatement? {
    val o = element as? JsonObject ?: return null
    if (o.keys != AFTER_REFUND_KEYS) return null
    if (!arNumber(o["v"], 1)) return null
    if (arStr(o["kind"]) != "after-refund") return null
    val outcome = arStr(o["outcome"])?.takeIf { it in AFTER_REFUND_OUTCOMES } ?: return null
    val round = when {
        arNumber(o["round"], 1) -> 1
        arNumber(o["round"], 2) -> 2
        else -> return null
    }
    val trade = arShort(o["trade"], 32) ?: return null
    val rulingId = arShort(o["rulingId"], 128) ?: return null
    val buyerPayout = arShort(o["buyerPayout"], 256) ?: return null
    val issuedAt = arShort(o["issuedAt"], 64) ?: return null
    val amount = arStr(o["amountAtomic"])?.takeIf { AR_ATOMIC.matches(it) } ?: return null
    return AfterRefundStatement(trade, round, rulingId, outcome, amount, buyerPayout, issuedAt)
}

private fun arStr(e: JsonElement?): String? = (e as? JsonPrimitive)?.takeIf { it.isString }?.content

private fun arShort(e: JsonElement?, max: Int): String? = arStr(e)?.takeIf { it.isNotEmpty() && it.length <= max }

private fun arNumber(e: JsonElement?, value: Int): Boolean {
    val p = e as? JsonPrimitive ?: return false
    if (p.isString || p is JsonNull) return false
    return p.content.toDoubleOrNull() == value.toDouble()
}

private fun arHex(s: String): ByteArray = ByteArray(s.length / 2) { i -> s.substring(2 * i, 2 * i + 2).toInt(16).toByte() }
