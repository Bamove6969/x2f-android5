package com.x2f.demo.core.security

import com.x2f.demo.core.crypto.Ed25519RulingVerifier
import com.x2f.demo.core.crypto.JcaEd25519RulingVerifier
import kotlinx.serialization.SerializationException
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive

/*
 * On-device verification of the moderation service's signed ruling statement: a port of
 * Bamove6969/X2F packages/trade/src/rulingStatement.ts `rulingStatementValid` (used by
 * apps/web/src/escrow/policy.ts before any dispute payout is co-signed), checked against the
 * golden vectors in docs/android-crypto-vectors.json (LiveTradeViewModelTest).
 *
 * The API serves the statement (`GET /v1/trades/:code/ruling-statement`) but is never trusted for it:
 * the bytes signed are UTF-8 of `x2f/ruling-statement/v1\0` + canonical JSON of the whole statement,
 * Ed25519 under the pinned `modSigningPublic` (64 lower-case hex). The trade code and escrow address
 * checked against are this device's own, never the statement's or the API's.
 */

/** One payout of a ruling statement; [amountAtomic] is the decimal string the statement signed. */
data class RulingStatementPayout(val address: String, val amountAtomic: String)

/** A well-formed ruling statement (`RulingStatement`, v 1). */
data class RulingStatement(
    val trade: String,
    val escrowAddress: String,
    val round: Int,
    val rulingId: String,
    /** `release-to-buyer` | `refund-to-seller`. */
    val outcome: String,
    /** `buyer` | `seller` (agrees with [outcome]). */
    val winner: String,
    val payouts: List<RulingStatementPayout>,
    val issuedAt: String,
)

/** The verdict; [Refused.reason] is one of bad-signature, wrong-trade, wrong-escrow, wrong-round, not-winner, wrong-payouts. */
sealed interface RulingStatementCheck {
    data class Ok(val statement: RulingStatement) : RulingStatementCheck
    data class Refused(val reason: String) : RulingStatementCheck
}

private const val RULING_DOMAIN = "x2f/ruling-statement/v1\u0000"
private val RULING_KEYS = setOf("v", "trade", "escrowAddress", "round", "rulingId", "outcome", "winner", "payouts", "issuedAt")
private val PAYOUT_KEYS = setOf("address", "amountAtomic")
private val ATOMIC = Regex("^[1-9][0-9]{0,30}$")
private const val MAX_ADDRESS = 256
private const val MAX_PAYOUTS = 16
private const val MAX_ID = 128
private const val TRADE_CODE_ALPHABET = "0123456789ABCDEFGHJKMNPQRSTVWXYZ"
private const val MAX_TRADE_CODE_INPUT = 64

/**
 * Verifies [statement] / [sig] as served by the API. In order (as the TypeScript verifier): exact
 * shape and signature under [modSigningPublicHex] (`bad-signature`, also for any malformed input);
 * the trade after normalising both (`wrong-trade`); the escrow address exactly (`wrong-escrow`);
 * round 1 or 2 (`wrong-round`); [expectWinner] when given (`not-winner`); the exact ordered
 * [expectPayouts] when given (`wrong-payouts`). Never throws.
 */
fun verifyRulingStatement(
    statement: JsonElement?,
    sig: JsonElement?,
    modSigningPublicHex: String,
    expectTrade: String,
    expectEscrowAddress: String,
    expectWinner: String? = null,
    expectPayouts: List<PayoutOutput>? = null,
    verifier: Ed25519RulingVerifier = JcaEd25519RulingVerifier(),
): RulingStatementCheck {
    val bad = RulingStatementCheck.Refused("bad-signature")
    return try {
        val parsed = parseRulingStatement(statement) ?: return bad
        val sigHex = (sig as? JsonPrimitive)?.takeIf { it.isString }?.content ?: return bad
        if (!isLowerHex(sigHex, 128) || !isLowerHex(modSigningPublicHex, 64)) return bad
        val message = (RULING_DOMAIN + canonicalJson(statement!!)).toByteArray(Charsets.UTF_8)
        val key = JcaEd25519RulingVerifier.publicKeyFromRaw32Bytes(hexToBytes(modSigningPublicHex))
        if (!verifier.verify(key, message, hexToBytes(sigHex))) return bad

        val trade = normalizeTradeCode(parsed.trade)
        val expected = normalizeTradeCode(expectTrade)
        if (trade == null || expected == null || trade != expected) return RulingStatementCheck.Refused("wrong-trade")
        if (expectEscrowAddress.isEmpty() || parsed.escrowAddress != expectEscrowAddress) {
            return RulingStatementCheck.Refused("wrong-escrow")
        }
        if (parsed.round != 1 && parsed.round != 2) return RulingStatementCheck.Refused("wrong-round")
        if (expectWinner != null && parsed.winner != expectWinner) return RulingStatementCheck.Refused("not-winner")
        if (expectPayouts != null) {
            val same = expectPayouts.size == parsed.payouts.size &&
                expectPayouts.indices.all { i ->
                    expectPayouts[i].address == parsed.payouts[i].address &&
                        expectPayouts[i].atomicAmount.toString() == parsed.payouts[i].amountAtomic
                }
            if (!same) return RulingStatementCheck.Refused("wrong-payouts")
        }
        RulingStatementCheck.Ok(parsed)
    } catch (_: Exception) {
        bad
    }
}

/**
 * The [VerifiedRuling] that [evaluateCosign] takes, for a statement [verifyRulingStatement] accepted
 * for [tradeCode] and [escrowAddress] (this device's own). Null when an amount does not fit in a
 * piconero `Long` (nothing is co-signed against a set this device cannot represent exactly).
 */
fun RulingStatement.toVerifiedRuling(tradeCode: String, escrowAddress: String): VerifiedRuling? {
    val outputs = payouts.map { p ->
        PayoutOutput(address = p.address, atomicAmount = p.amountAtomic.toLongOrNull() ?: return null)
    }
    return VerifiedRuling(
        tradeCode = tradeCode,
        escrowAddress = escrowAddress,
        round = round,
        winner = winner,
        signatureVerified = true,
        payouts = outputs,
    )
}

/** Exactly the `RulingStatement` shape (`isRulingStatement`), or null. */
private fun parseRulingStatement(element: JsonElement?): RulingStatement? {
    val o = element as? JsonObject ?: return null
    if (o.keys != RULING_KEYS) return null
    if (!isNumber(o["v"], 1)) return null
    val round = when {
        isNumber(o["round"], 1) -> 1
        isNumber(o["round"], 2) -> 2
        else -> return null
    }
    val trade = shortString(o["trade"], 32) ?: return null
    val escrow = shortString(o["escrowAddress"], MAX_ADDRESS) ?: return null
    val rulingId = shortString(o["rulingId"], MAX_ID) ?: return null
    val issuedAt = shortString(o["issuedAt"], 64) ?: return null
    val outcome = string(o["outcome"]) ?: return null
    val winner = string(o["winner"]) ?: return null
    val agrees = (outcome == "release-to-buyer" && winner == "buyer") || (outcome == "refund-to-seller" && winner == "seller")
    if (!agrees) return null
    val list = o["payouts"] as? JsonArray ?: return null
    if (list.isEmpty() || list.size > MAX_PAYOUTS) return null
    val payouts = list.map { p ->
        val po = p as? JsonObject ?: return null
        if (po.keys != PAYOUT_KEYS) return null
        val address = shortString(po["address"], MAX_ADDRESS) ?: return null
        val amount = string(po["amountAtomic"])?.takeIf { ATOMIC.matches(it) } ?: return null
        RulingStatementPayout(address, amount)
    }
    return RulingStatement(trade, escrow, round, rulingId, outcome, winner, payouts, issuedAt)
}

private fun string(e: JsonElement?): String? = (e as? JsonPrimitive)?.takeIf { it.isString }?.content

private fun shortString(e: JsonElement?, max: Int): String? = string(e)?.takeIf { it.isNotEmpty() && it.length <= max }

private fun isNumber(e: JsonElement?, value: Int): Boolean {
    val p = e as? JsonPrimitive ?: return false
    if (p.isString || p is JsonNull) return false
    return p.content.toDoubleOrNull() == value.toDouble()
}

/**
 * `normalizeTradeCode` of packages/core/src/tradeCode.ts: ASCII only, at most 64 characters,
 * uppercased, whitespace and dashes dropped, O→0 and I/L→1, exactly 16 Crockford base32 symbols;
 * returns the grouped `XXXX-XXXX-XXXX-XXXX` or null.
 */
fun normalizeTradeCode(input: String): String? {
    if (input.length > MAX_TRADE_CODE_INPUT) return null
    if (input.any { it.code > 0x7F }) return null
    val cleaned = StringBuilder(16)
    for (ch in input.uppercase()) {
        if (ch == '-' || ch == ' ' || ch in '\t'..'\r') continue
        val mapped = when (ch) {
            'O' -> '0'
            'I', 'L' -> '1'
            else -> ch
        }
        if (mapped !in TRADE_CODE_ALPHABET) return null
        cleaned.append(mapped)
    }
    if (cleaned.length != 16) return null
    val s = cleaned.toString()
    return "${s.substring(0, 4)}-${s.substring(4, 8)}-${s.substring(8, 12)}-${s.substring(12, 16)}"
}

/**
 * The deepest nesting of arrays and objects [canonicalJson] writes (the outermost container is depth 1).
 * The deepest legitimate input is a chat plaintext: `{type, payload}` around a payload of at most
 * payload.ts `MAX_DEPTH` (64), so 65; every signed statement, attestation, key record and envelope is
 * at most 4. Anything deeper is hostile: kotlinx.serialization parses it without recursion, and
 * writing it recursively would throw StackOverflowError, an Error that no verifier's
 * `catch (e: Exception)` sees. The web's recursive canonicalJson throws a catchable RangeError there.
 */
const val CANONICAL_JSON_MAX_DEPTH = 128

/**
 * Refuses JSON text whose arrays and objects nest deeper than [max] (SerializationException, an
 * IllegalArgumentException), before it is parsed. kotlinx.serialization 1.7.3's JsonTreeReader reads
 * objects past 200 deep without recursion but arrays always recursively, so `[[[[…` 100k deep
 * overflows the stack inside `parseToJsonElement` / `decodeFromString` (any `JsonElement` field),
 * before a verifier sees it. Counts brackets outside strings only; it validates nothing else.
 */
fun requireJsonTextDepth(text: String, max: Int = CANONICAL_JSON_MAX_DEPTH) {
    var depth = 0
    var inString = false
    var escaped = false
    for (c in text) {
        if (inString) {
            when {
                escaped -> escaped = false
                c == '\\' -> escaped = true
                c == '"' -> inString = false
            }
            continue
        }
        when (c) {
            '"' -> inString = true
            '[', '{' -> if (++depth > max) throw SerializationException("JSON nested too deeply")
            ']', '}' -> depth--
        }
    }
}

/**
 * `canonicalJson` of packages/protocol/src/payload.ts: keys sorted by UTF-16 code units, no whitespace.
 * Throws IllegalArgumentException for a non-finite number or nesting deeper than
 * [CANONICAL_JSON_MAX_DEPTH], which every verifier maps to its refusal.
 */
fun canonicalJson(element: JsonElement): String = StringBuilder().also { writeCanonical(element, it, 0) }.toString()

private fun writeCanonical(element: JsonElement, sb: StringBuilder, depth: Int) {
    if (element is JsonArray || element is JsonObject) {
        require(depth < CANONICAL_JSON_MAX_DEPTH) { "canonicalJson: nested too deeply" }
    }
    when (element) {
        is JsonNull -> sb.append("null")
        is JsonPrimitive -> when {
            element.isString -> writeCanonicalString(element.content, sb)
            element.content == "true" || element.content == "false" -> sb.append(element.content)
            else -> sb.append(jsNumber(element.content))
        }
        is JsonArray -> {
            sb.append('[')
            element.forEachIndexed { i, e ->
                if (i > 0) sb.append(',')
                writeCanonical(e, sb, depth + 1)
            }
            sb.append(']')
        }
        is JsonObject -> {
            sb.append('{')
            element.keys.sorted().forEachIndexed { i, k ->
                if (i > 0) sb.append(',')
                writeCanonicalString(k, sb)
                sb.append(':')
                writeCanonical(element.getValue(k), sb, depth + 1)
            }
            sb.append('}')
        }
    }
}

/**
 * `JSON.stringify` of a number (ECMAScript Number::toString): the shortest digits that read back as
 * the same double, plain from 1e-6 up to (not including) 1e21, exponent form (`1.5e-7`, `1e+21`)
 * outside. Non-finite values throw (canonicalJson refuses them).
 */
internal fun jsNumber(literal: String): String {
    val d = literal.toDouble()
    require(d.isFinite()) { "canonicalJson: non-finite number" }
    if (d == 0.0) return "0"
    val neg = d < 0
    val a = kotlin.math.abs(d)
    // Shortest round-tripping digits: %.Ne rounds the exact binary value correctly at each precision.
    var digits = ""
    var exp = 0
    for (p in 1..17) {
        val e = String.format(java.util.Locale.ROOT, "%.${p - 1}e", a)
        if (e.toDouble() == a) {
            val (mant, ex) = e.split('e')
            digits = mant.replace(".", "").trimEnd('0').ifEmpty { "0" }
            exp = ex.toInt()
            break
        }
    }
    val k = digits.length
    val n = exp + 1
    val body = when {
        n in k..21 -> digits + "0".repeat(n - k)
        n in 1..21 -> digits.substring(0, n) + "." + digits.substring(n)
        n in -5..0 -> "0." + "0".repeat(-n) + digits
        else -> {
            val e = n - 1
            val m = if (k == 1) digits else digits[0] + "." + digits.substring(1)
            m + "e" + (if (e > 0) "+" else "-") + kotlin.math.abs(e)
        }
    }
    return if (neg) "-$body" else body
}

/** `JSON.stringify` of a string: the short escapes, `\u00xx` for other controls and lone surrogates. */
private fun writeCanonicalString(s: String, sb: StringBuilder) {
    sb.append('"')
    var i = 0
    while (i < s.length) {
        val ch = s[i]
        when {
            ch == '"' -> sb.append("\\\"")
            ch == '\\' -> sb.append("\\\\")
            ch == '\b' -> sb.append("\\b")
            ch == '\u000C' -> sb.append("\\f")
            ch == '\n' -> sb.append("\\n")
            ch == '\r' -> sb.append("\\r")
            ch == '\t' -> sb.append("\\t")
            ch.code < 0x20 -> sb.append("\\u%04x".format(ch.code))
            ch.isHighSurrogate() && i + 1 < s.length && s[i + 1].isLowSurrogate() -> {
                sb.append(ch).append(s[i + 1])
                i++
            }
            ch.isSurrogate() -> sb.append("\\u%04x".format(ch.code))
            else -> sb.append(ch)
        }
        i++
    }
    sb.append('"')
}

private fun isLowerHex(s: String, len: Int): Boolean = s.length == len && s.all { it in '0'..'9' || it in 'a'..'f' }

private fun hexToBytes(s: String): ByteArray = ByteArray(s.length / 2) { i ->
    ((Character.digit(s[i * 2], 16) shl 4) or Character.digit(s[i * 2 + 1], 16)).toByte()
}
