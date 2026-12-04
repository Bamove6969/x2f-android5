package com.x2f.demo.core.security

import com.x2f.demo.core.crypto.Ed25519RulingVerifier
import com.x2f.demo.core.crypto.JcaEd25519RulingVerifier
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive

/*
 * On-device verification of the moderation service's signed settled statement: a port of
 * Bamove6969/X2F packages/trade/src/settledStatement.ts (`settledStatementValid`), checked against the
 * golden vectors in docs/android-crypto-vectors.json (`settledStatement`, GoldenCryptoVectorsTest).
 *
 * The statement says only that the moderation service saw a sweep settle this trade's escrow as `kind`;
 * the device still proves its tx on its own daemon with `txKey` (core/escrow/SettledProof.kt). The bytes
 * signed are UTF-8 of `x2f/settled-statement/v1\0` + canonical JSON of the whole statement, Ed25519 under
 * the pinned `modSigningPublic`. The trade, escrow address and kinds checked against are this device's own.
 */

/**
 * settledStatement.ts SETTLED_STATEMENT_REQUIRED_FROM: a trade whose moderator-signed attestation was issued at
 * or after this time expects a settled statement whatever the API says (SettledProof.statementExpected).
 */
const val SETTLED_STATEMENT_REQUIRED_FROM = "2026-12-16T00:00:00.000Z"

/** payouts.ts SETTLE_KINDS + RULING_KINDS: the kinds a settled statement may name (wire names). */
val SETTLED_KINDS: Set<String> = setOf("release", "mutual-cancel", "buyer-cancel", "auto-refund", "lapse-refund", "dispute-buyer", "dispute-seller")

/** A well-formed settled statement (v 1). [txKey] is a secret of the sweep: [toString] never shows it. */
data class SettledStatement(
    val trade: String,
    val escrowAddress: String,
    val kind: String,
    val txHash: String,
    val txKey: String,
) {
    override fun toString(): String = "SettledStatement(kind=$kind)"
}

/** The verdict; [Refused.reason] is one of bad-signature, wrong-trade, wrong-escrow, wrong-kind. */
sealed interface SettledStatementCheck {
    data class Ok(val statement: SettledStatement) : SettledStatementCheck
    data class Refused(val reason: String) : SettledStatementCheck
}

private const val SETTLED_DOMAIN = "x2f/settled-statement/v1\u0000"
private val SETTLED_KEYS = setOf("v", "trade", "escrowAddress", "kind", "txHash", "txKey")
private val SETTLED_TX_HASH = Regex("^[0-9a-f]{64}$")
private val SETTLED_TX_KEY = Regex("^(?:[0-9a-f]{64}){1,17}$")
private val SETTLED_HEX_KEY = Regex("^[0-9a-f]{64}$")
private val SETTLED_HEX_SIG = Regex("^[0-9a-f]{128}$")
private const val SETTLED_MAX_ADDRESS = 256

/**
 * settledStatementValid. In order: the exact shape and the signature under [modSigningPublicHex]
 * (`bad-signature`, also for any malformed input); the trade after normalising both (`wrong-trade`); the
 * escrow address exactly (`wrong-escrow`); the kind, when [expectKinds] is given (`wrong-kind`). Never throws.
 */
fun verifySettledStatement(
    statement: JsonElement?,
    sig: JsonElement?,
    modSigningPublicHex: String,
    expectTrade: String,
    expectEscrowAddress: String,
    expectKinds: Collection<String>? = null,
    verifier: Ed25519RulingVerifier = JcaEd25519RulingVerifier(),
): SettledStatementCheck {
    val bad = SettledStatementCheck.Refused("bad-signature")
    return try {
        val s = parseSettledStatement(statement) ?: return bad
        val sigHex = (sig as? JsonPrimitive)?.takeIf { it.isString }?.content ?: return bad
        if (!SETTLED_HEX_SIG.matches(sigHex) || !SETTLED_HEX_KEY.matches(modSigningPublicHex)) return bad
        val message = (SETTLED_DOMAIN + canonicalJson(statement!!)).toByteArray(Charsets.UTF_8)
        val key = JcaEd25519RulingVerifier.publicKeyFromRaw32Bytes(hexBytes(modSigningPublicHex))
        if (!verifier.verify(key, message, hexBytes(sigHex))) return bad
        val trade = normalizeTradeCode(s.trade)
        val expected = normalizeTradeCode(expectTrade)
        if (trade == null || expected == null || trade != expected) return SettledStatementCheck.Refused("wrong-trade")
        if (expectEscrowAddress.isEmpty() || s.escrowAddress != expectEscrowAddress) return SettledStatementCheck.Refused("wrong-escrow")
        if (expectKinds != null && s.kind !in expectKinds) return SettledStatementCheck.Refused("wrong-kind")
        SettledStatementCheck.Ok(s)
    } catch (_: Exception) {
        bad
    }
}

/** isSettledStatement: exactly the shape, or null. */
private fun parseSettledStatement(element: JsonElement?): SettledStatement? {
    val o = element as? JsonObject ?: return null
    if (o.keys != SETTLED_KEYS) return null
    val v = o["v"] as? JsonPrimitive ?: return null
    if (v.isString || v is JsonNull || v.content.toDoubleOrNull() != 1.0) return null
    val kind = str(o["kind"])?.takeIf { it in SETTLED_KINDS } ?: return null
    val trade = str(o["trade"])?.takeIf { it.isNotEmpty() && it.length <= 32 } ?: return null
    val escrow = str(o["escrowAddress"])?.takeIf { it.isNotEmpty() && it.length <= SETTLED_MAX_ADDRESS } ?: return null
    val txHash = str(o["txHash"])?.takeIf { SETTLED_TX_HASH.matches(it) } ?: return null
    val txKey = str(o["txKey"])?.takeIf { SETTLED_TX_KEY.matches(it) } ?: return null
    return SettledStatement(trade, escrow, kind, txHash, txKey)
}

private fun str(e: JsonElement?): String? = (e as? JsonPrimitive)?.takeIf { it.isString }?.content

private fun hexBytes(s: String): ByteArray = ByteArray(s.length / 2) { i -> s.substring(2 * i, 2 * i + 2).toInt(16).toByte() }
