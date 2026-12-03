package com.x2f.demo.core.crypto

import com.x2f.demo.core.security.canonicalJson
import com.x2f.demo.core.security.normalizeTradeCode
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.booleanOrNull
import java.math.BigInteger
import java.security.MessageDigest
import java.time.LocalDateTime
import java.time.ZoneOffset

/*
 * On-device verification of the moderation service's signed attestation: who the three parties to a
 * trade (or chat) are, which relay channels it uses and, for a trade, the attested terms. A port of
 * Bamove6969/X2F packages/trade/src/attestation.ts (`verifyAttestation`, `verifyAttestationSignature`,
 * `attestationBytes`, `attestationKeys`, `isAttestedTerms`, `identityProofBytes`/`identityProofValid`,
 * `instructionsSha256`/`instructionsMatch`) with what it imports: canonical JSON
 * (packages/protocol/src/payload.ts, core/security `canonicalJson`), the trade code
 * (packages/core/src/tradeCode.ts), the channel ids (packages/trade/src/channels.ts,
 * [ChatProtocolV2.channelFor]), the lien caps (packages/trade/src/payouts.ts) and the owed-fee checks
 * (packages/trade/src/feeOwed.ts). Golden vectors: app/src/test/resources/attestation-vectors.json,
 * made by running the web's own verifyAttestation (tools/attestation-vectors/).
 *
 * How the web uses the result (apps/web/src/escrow/runtime.ts, apps/web/src/chat/engine.ts
 * `participantsOf`): the attestation is verified on every start (a stored one too), and only then are
 * its participants' keys used (the escrow party, the signals channel, the chat key records) and its
 * terms (the payout set, the counterparty's attested address). A refusal stops the trade:
 * `bad-time` as `escrow-failed` (may be this device's clock, found again on the next start),
 * `wrong-terms` as `deal-mismatch`, anything else as `participants-mismatch` ([escrowFailureFor]).
 *
 * Pure JVM code (Bouncy Castle Ed25519 through [ChatSodium]); never throws, never accepts on error.
 */

/** The web's `AttestationErrorCode`, with its wire spelling. */
enum class AttestationErrorCode(val wire: String) {
    BAD_SIGNATURE("bad-signature"),
    NOT_ME("not-me"),
    WRONG_TRADE("wrong-trade"),
    WRONG_CHANNEL("wrong-channel"),
    WRONG_TERMS("wrong-terms"),
    BAD_TIME("bad-time"),
}

/** Which kind of attestation is expected: a trade gets `escrow` + `signals` and terms, a chat gets `chat` and none. */
enum class AttestationContext(val wire: String) { TRADE("trade"), CHAT("chat") }

/**
 * One moderation attestation key this app trusts, with the `issuedAt` range it signs for (ISO times as
 * `Date.toISOString` writes them, inclusive; null = no bound). See the web's `AttestationKey`.
 */
data class AttestationKey(val signPublic: String, val notBefore: String?, val notAfter: String?)

/** The deal as the user confirmed it on this device (the web's `ConfirmedDeal`); a null figure is "none confirmed". */
data class ConfirmedDeal(
    /** `buyer` | `seller`. */
    val poster: String,
    val takeAmountAtomic: BigInteger,
    val currency: String,
    val centsPerXmr: BigInteger,
    val maxFiatCents: BigInteger,
    /** The buyer's device only: the lien recovery it confirmed at take. */
    val lienRecoveryAtomic: BigInteger? = null,
    /** The seller's device only: the lien extra it confirmed before committing. */
    val sellerLienRecoveryAtomic: BigInteger? = null,
    /** The buyer's device only: the owed fee it confirmed. */
    val buyerFeeOwedAtomic: BigInteger? = null,
    /** The seller's device only: the owed fee it confirmed. */
    val sellerFeeOwedAtomic: BigInteger? = null,
)

/** What the verifying device knows about itself, from its own state, never from the attestation (`AttestationSelf`). */
data class AttestationSelf(
    /** The trade (or chat) code this device is in. */
    val trade: String,
    /** [ChatRole.BUYER] or [ChatRole.SELLER]. */
    val role: ChatRole,
    val signPublic: String,
    val boxPublic: String,
    val context: AttestationContext = AttestationContext.TRADE,
    /** Trade context: required (fail closed). */
    val deal: ConfirmedDeal? = null,
    /** Trade context: this device's own address (the buyer's payout, the seller's refund). Required. */
    val ownAddress: String? = null,
    /** Trade context, optional: the time to pay the trade view showed; the attested one must equal it. */
    val payWindowMin: Int? = null,
    /** Trade context, optional: the payment method the trade view showed; the attested one must equal it. */
    val methodId: String? = null,
    /** This device's clock (ms). */
    val nowMs: Long,
    /**
     * When this device made the identity named in its slot (ms, its own clock), kept since before the
     * API saw it. Null only for a record written before the time was kept: then accepted only with a
     * key that has no bounds.
     */
    val identityCreatedAtMs: Long?,
    /** Trade context, optional, an extra check only: the take time the (unsigned) trade view showed. */
    val takenAt: String? = null,
)

/** A lien recovery of the attested terms. */
data class AttestedRecovery(val address: String, val amountAtomic: BigInteger)

/** The attested deal (`AttestedTerms.deal`). */
data class AttestedDeal(
    val poster: String,
    val takeAmountAtomic: BigInteger,
    val currency: String,
    val centsPerXmr: BigInteger,
    val maxFiatCents: BigInteger,
    val methodId: String,
    /** Lower-case hex SHA-256 of the payment instructions locked at take ([instructionsMatch]). */
    val instructionsSha256: String,
)

/** The attested terms (`AttestedTerms`), the decimal strings as [BigInteger]. */
data class AttestedTerms(
    val deal: AttestedDeal,
    val payWindowMin: Int,
    val buyerPayout: String,
    val sellerRefund: String,
    val lienRecovery: AttestedRecovery? = null,
    val sellerLienRecovery: AttestedRecovery? = null,
    val buyerFeeOwedAtomic: BigInteger? = null,
    val sellerFeeOwedAtomic: BigInteger? = null,
    val buyerFeeOwedRateBps: Int? = null,
    val sellerFeeOwedRateBps: Int? = null,
)

/**
 * An attestation [verifyAttestation] accepted for this device: the only place the participants' keys
 * and the terms may be taken from. [attestation] and [sig] are what to keep and verify again on every start.
 */
data class VerifiedAttestation(
    /** The normalised trade (or chat) code. */
    val trade: String,
    val context: AttestationContext,
    /** The verifying device's role. */
    val role: ChatRole,
    val participants: ChatParticipants,
    /** Exactly the expected channel set (trade: escrow, signals; chat: chat). */
    val channels: Map<String, String>,
    val issuedAt: String,
    val issuedAtMs: Long,
    /** Present for a trade, null for a chat. */
    val terms: AttestedTerms?,
    val attestation: JsonObject,
    val sig: String,
) {
    /** The counterparty's attested address (the seller's refund for a buyer, the buyer's payout for a seller); null for a chat. */
    val attestedTheirAddress: String?
        get() = terms?.let { if (role == ChatRole.BUYER) it.sellerRefund else it.buyerPayout }

    override fun toString(): String = "VerifiedAttestation(trade=$trade, context=$context, role=$role, issuedAt=$issuedAt)"
}

/** The verdict: [Verified] or [Refused] with the web's error code. */
sealed interface AttestationVerdict {
    data class Verified(val attestation: VerifiedAttestation) : AttestationVerdict
    data class Refused(val code: AttestationErrorCode) : AttestationVerdict
}

object ModAttestation {
    const val DOMAIN = "x2f/attestation/v1\u0000"
    const val IDENTITY_DOMAIN = "x2f/trade-identity/v1\u0000"

    /** ATTESTATION_CLOCK_SKEW_MS: how far apart the moderation service's clock and this device's may be. */
    const val CLOCK_SKEW_MS = 10L * 60_000L

    /** MAX_PAY_WINDOW_MIN (packages/trade/src/machine.ts). */
    const val MAX_PAY_WINDOW_MIN = 1440

    /** LIEN_RECOVERY_MIN_ATOMIC: the smallest recovery a trade pays the creditor, 0.01 XMR. */
    val LIEN_RECOVERY_MIN_ATOMIC: BigInteger = BigInteger.valueOf(10_000_000_000L)

    /** MAX_NETWORK_FEE (packages/core/src/fees.ts). */
    private val MAX_NETWORK_FEE: BigInteger = BigInteger.valueOf(10_000_000_000L)

    /** LIEN_BUYER_KEEPS_ATOMIC = MAX_NETWORK_FEE + LIEN_BUYER_MARGIN_ATOMIC (1). */
    val LIEN_BUYER_KEEPS_ATOMIC: BigInteger = MAX_NETWORK_FEE + BigInteger.ONE

    private const val LIEN_RECOVERY_MAX_BPS = 10_000L
    private const val FEE_OWED_RATE_MAX_BPS = 10_000
    private val X2F_FEE_BPS = BigInteger.valueOf(100)
    private val BPS = BigInteger.valueOf(10_000)

    private val DECIMAL = Regex("^[1-9][0-9]{0,30}$")
    private const val MAX_ADDRESS = 256
    private const val MAX_CURRENCY = 16
    private const val MAX_METHOD_ID = 64
    private val SHA256_HEX = Regex("^[0-9a-f]{64}$")
    private val HEX_KEY = Regex("^[0-9a-f]{64}$")
    private val PROOF_HEX = Regex("^[0-9a-f]{128}$")
    private val ISO_TIME = Regex("^([0-9]{4})-([0-9]{2})-([0-9]{2})T([0-9]{2}):([0-9]{2}):([0-9]{2})\\.([0-9]{3})Z$")
    private const val MAX_SAFE_INTEGER = 9_007_199_254_740_991.0

    private val ROLES = listOf("buyer", "seller", "mod")
    private val CHANNEL_KINDS = listOf("escrow", "signals", "chat")
    private val TOP_KEYS = setOf("v", "trade", "channels", "participants", "issuedAt")
    private val TERMS_BASE = listOf("deal", "payWindowMin", "buyerPayout", "sellerRefund")
    private val DEAL_KEYS = setOf("poster", "takeAmountAtomic", "currency", "centsPerXmr", "maxFiatCents", "methodId", "instructionsSha256")
    private val RECOVERY_KEYS = setOf("address", "amountAtomic")

    /** The exact channel set an attestation must carry for its context (`CHANNELS_FOR`). */
    private fun channelsFor(context: AttestationContext): List<String> = when (context) {
        AttestationContext.TRADE -> listOf("escrow", "signals")
        AttestationContext.CHAT -> listOf("chat")
    }

    /** `attestationKeys`: the keys built into this app; today exactly the build's `modSigningPublic`, without bounds. */
    fun attestationKeys(modSigningPublic: String): List<AttestationKey> = listOf(AttestationKey(modSigningPublic, null, null))

    /** `attestationBytes`: the domain, then canonical JSON of the whole attestation, as UTF-8. */
    fun attestationBytes(attestation: JsonElement): ByteArray = (DOMAIN + canonicalJson(attestation)).toByteArray(Charsets.UTF_8)

    // ── verifyAttestation ─────────────────────────────────────────────────

    /** As [verifyAttestation] with the signature as served (a non-string signature is `bad-signature`). */
    fun verifyAttestation(attestation: JsonElement?, sig: JsonElement?, keys: List<AttestationKey>, me: AttestationSelf): AttestationVerdict {
        val s = (sig as? JsonPrimitive)?.takeIf { it.isString }?.content ?: return refused(AttestationErrorCode.BAD_SIGNATURE)
        return verifyAttestation(attestation, s, keys, me)
    }

    /**
     * `verifyAttestation`. In order, as the web: shape and the moderation signature over
     * [attestationBytes] by a pinned key whose range holds `issuedAt` (`bad-signature`, also for any
     * malformed input); [me]'s slot holds both of its keys (`not-me`); the trade (`wrong-trade`);
     * exactly the channel set for the context, each `channelFor(trade, kind)` (`wrong-channel`); for a
     * trade the terms against the confirmed deal, the own address, the shown time to pay and method,
     * the lien caps and floors, the owed-fee caps and pinned rates, and each debtor's own confirmed
     * figures; for a chat no terms (`wrong-terms`); last `issuedAt` against [AttestationSelf.nowMs],
     * [AttestationSelf.identityCreatedAtMs] and [AttestationSelf.takenAt] (`bad-time`). Never throws:
     * any unexpected failure is a refusal.
     */
    fun verifyAttestation(attestation: JsonElement?, sig: String?, keys: List<AttestationKey>, me: AttestationSelf): AttestationVerdict =
        try {
            verifyOrRefuse(attestation, sig, keys, me)
        } catch (e: Refusal) {
            refused(e.code)
        } catch (_: Exception) {
            refused(AttestationErrorCode.BAD_SIGNATURE)
        }

    /**
     * `verifyAttestationSignature`: the signature alone, for a reader who is not a participant (a staff
     * device reading a disputed chat). True only for a well-formed attestation signed by a pinned key
     * whose range holds `issuedAt`.
     */
    fun verifyAttestationSignature(attestation: JsonElement?, sig: String?, keys: List<AttestationKey>): Boolean =
        try {
            val a = wellFormed(attestation)
            a != null && sig != null && signedBy(a, sig, keys) != null
        } catch (_: Exception) {
            false
        }

    private class Refusal(val code: AttestationErrorCode) : Exception(code.wire, null, false, false)

    private fun refused(code: AttestationErrorCode) = AttestationVerdict.Refused(code)

    private fun fail(code: AttestationErrorCode): Nothing = throw Refusal(code)

    private fun verifyOrRefuse(attestation: JsonElement?, sig: String?, keys: List<AttestationKey>, me: AttestationSelf): AttestationVerdict {
        val a = wellFormed(attestation) ?: fail(AttestationErrorCode.BAD_SIGNATURE)
        if (sig == null) fail(AttestationErrorCode.BAD_SIGNATURE)
        val issuedMs = a.issuedAtMs
        val signer = signedBy(a, sig, keys) ?: fail(AttestationErrorCode.BAD_SIGNATURE)

        // not-me: this device's slot holds BOTH of its keys.
        if (me.role == ChatRole.MOD) fail(AttestationErrorCode.NOT_ME)
        val slot = a.participants[me.role]
        if (slot.signPublic != me.signPublic.lowercase() || slot.boxPublic != me.boxPublic.lowercase()) fail(AttestationErrorCode.NOT_ME)

        // wrong-trade: both codes normalised.
        val trade = normalizeTradeCode(a.trade)
        val expected = normalizeTradeCode(me.trade)
        if (trade == null || expected == null || trade != expected) fail(AttestationErrorCode.WRONG_TRADE)

        // wrong-channel: exactly the set for the context, each derived from the trade.
        val want = channelsFor(me.context)
        val have = a.channels.keys
        if (have.size != want.size || !want.all { it in have }) fail(AttestationErrorCode.WRONG_CHANNEL)
        for (kind in want) if (a.channels[kind] != ChatProtocolV2.channelFor(trade, kind)) fail(AttestationErrorCode.WRONG_CHANNEL)

        if (me.context == AttestationContext.CHAT) {
            if (a.terms != null) fail(AttestationErrorCode.WRONG_TERMS)
        } else {
            checkTerms(a.terms, me)
        }

        // bad-time, last: not in this device's future, not older than its identity, nor than the take.
        if (issuedMs > me.nowMs + CLOCK_SKEW_MS) fail(AttestationErrorCode.BAD_TIME)
        val made = me.identityCreatedAtMs
        if (made == null) {
            if (signer.notBefore != null || signer.notAfter != null) fail(AttestationErrorCode.BAD_TIME)
        } else if (made < 0 || issuedMs < made - CLOCK_SKEW_MS) {
            fail(AttestationErrorCode.BAD_TIME)
        }
        if (me.takenAt != null) {
            val taken = isoMs(me.takenAt) ?: fail(AttestationErrorCode.BAD_TIME)
            if (issuedMs < taken - CLOCK_SKEW_MS) fail(AttestationErrorCode.BAD_TIME)
        }

        return AttestationVerdict.Verified(
            VerifiedAttestation(
                trade = trade,
                context = me.context,
                role = me.role,
                participants = a.participants,
                channels = a.channels,
                issuedAt = a.issuedAt,
                issuedAtMs = issuedMs,
                terms = a.terms,
                attestation = a.raw,
                sig = sig,
            ),
        )
    }

    /** The trade context's terms checks, in the web's order; any failure is `wrong-terms`. */
    private fun checkTerms(t: AttestedTerms?, me: AttestationSelf) {
        val deal = me.deal
        val own = me.ownAddress
        if (t == null || deal == null || own == null || own.isEmpty()) fail(AttestationErrorCode.WRONG_TERMS)
        val d = t.deal
        val sameDeal = d.poster == deal.poster && d.currency == deal.currency &&
            d.takeAmountAtomic == deal.takeAmountAtomic && d.centsPerXmr == deal.centsPerXmr && d.maxFiatCents == deal.maxFiatCents
        if (!sameDeal) fail(AttestationErrorCode.WRONG_TERMS)
        if ((if (me.role == ChatRole.BUYER) t.buyerPayout else t.sellerRefund) != own) fail(AttestationErrorCode.WRONG_TERMS)
        if (me.payWindowMin != null && t.payWindowMin != me.payWindowMin) fail(AttestationErrorCode.WRONG_TERMS)
        if (me.methodId != null && d.methodId != me.methodId) fail(AttestationErrorCode.WRONG_TERMS)

        val proceeds = buyerProceeds(d.poster, d.takeAmountAtomic)
        // Neither device accepts a recovery an honest release could not pay.
        t.lienRecovery?.let { r ->
            if (r.amountAtomic < LIEN_RECOVERY_MIN_ATOMIC || r.amountAtomic > lienRecoveryCap(proceeds)) fail(AttestationErrorCode.WRONG_TERMS)
            if (r.address == t.buyerPayout || r.address == t.sellerRefund) fail(AttestationErrorCode.WRONG_TERMS)
        }
        t.sellerLienRecovery?.let { r ->
            if (r.amountAtomic < LIEN_RECOVERY_MIN_ATOMIC || r.amountAtomic > sellerLienRecoveryCap(d.takeAmountAtomic)) fail(AttestationErrorCode.WRONG_TERMS)
            if (r.address == t.buyerPayout || r.address == t.sellerRefund || r.address == t.lienRecovery?.address) fail(AttestationErrorCode.WRONG_TERMS)
        }
        // Owed fees: the combined caps (checkFeeOwed) and each figure within its pinned rate (checkFeeOwedRates).
        val lien = t.lienRecovery?.amountAtomic ?: BigInteger.ZERO
        val sellerLien = t.sellerLienRecovery?.amountAtomic ?: BigInteger.ZERO
        val buyerOwed = t.buyerFeeOwedAtomic ?: BigInteger.ZERO
        val sellerOwed = t.sellerFeeOwedAtomic ?: BigInteger.ZERO
        if (buyerOwed.signum() > 0 && lien + buyerOwed > lienRecoveryCap(proceeds)) fail(AttestationErrorCode.WRONG_TERMS)
        if (sellerOwed.signum() > 0 && sellerLien + sellerOwed > sellerLienRecoveryCap(d.takeAmountAtomic)) fail(AttestationErrorCode.WRONG_TERMS)
        if (buyerOwed.signum() > 0) {
            val rate = t.buyerFeeOwedRateBps
            if (rate == null || !isFeeOwedRate(rate) || buyerOwed > feeOwedShare(proceeds, rate)) fail(AttestationErrorCode.WRONG_TERMS)
        }
        if (sellerOwed.signum() > 0) {
            val rate = t.sellerFeeOwedRateBps
            if (rate == null || !isFeeOwedRate(rate) || sellerOwed > feeOwedShare(d.takeAmountAtomic, rate)) fail(AttestationErrorCode.WRONG_TERMS)
        }
        // Each debtor accepts exactly the figures it confirmed, and none when it confirmed none (fail closed).
        val confirmedOwed = (if (me.role == ChatRole.BUYER) deal.buyerFeeOwedAtomic else deal.sellerFeeOwedAtomic) ?: BigInteger.ZERO
        if ((if (me.role == ChatRole.BUYER) buyerOwed else sellerOwed) != confirmedOwed) fail(AttestationErrorCode.WRONG_TERMS)
        if (me.role == ChatRole.BUYER && lien != (deal.lienRecoveryAtomic ?: BigInteger.ZERO)) fail(AttestationErrorCode.WRONG_TERMS)
        if (me.role == ChatRole.SELLER && sellerLien != (deal.sellerLienRecoveryAtomic ?: BigInteger.ZERO)) fail(AttestationErrorCode.WRONG_TERMS)
    }

    // ── the signature ─────────────────────────────────────────────────────

    /** The key list entry that verifies [sig] over [a] (well-formed, its range holding issuedAt), or null. */
    private fun signedBy(a: Parsed, sig: String, keys: List<AttestationKey>): AttestationKey? {
        val sigBytes = try {
            sig.unhex()
        } catch (_: IllegalArgumentException) {
            return null
        }
        if (sigBytes.isEmpty() || sigBytes.size != ChatSodium.SIGNATURE_BYTES) return null
        val bytes = attestationBytes(a.raw)
        for (k in keys) {
            if (keyCovers(k, a.issuedAtMs) && ChatSodium.ed25519Verify(sigBytes, bytes, k.signPublic.unhex())) return k
        }
        return null
    }

    /** A key list entry of the right shape whose range holds [issuedMs] (`keyCovers`). */
    private fun keyCovers(k: AttestationKey, issuedMs: Long): Boolean {
        if (!HEX_KEY.matches(k.signPublic)) return false
        val nb = k.notBefore?.let { isoMs(it) ?: return false }
        val na = k.notAfter?.let { isoMs(it) ?: return false }
        if (nb != null && issuedMs < nb) return false
        if (na != null && issuedMs > na) return false
        return true
    }

    // ── shape (wellFormed, isAttestedTerms) ───────────────────────────────

    private class Parsed(
        val raw: JsonObject,
        val trade: String,
        val channels: Map<String, String>,
        val participants: ChatParticipants,
        val issuedAt: String,
        val issuedAtMs: Long,
        val terms: AttestedTerms?,
    )

    /** `wellFormed`: shape, key encodings, no two roles sharing a signing key, and well-formed terms; null otherwise. */
    private fun wellFormed(e: JsonElement?): Parsed? {
        val o = e as? JsonObject ?: return null
        if (number(o["v"]) != 1.0) return null
        val trade = string(o["trade"]) ?: return null
        val issuedAt = string(o["issuedAt"]) ?: return null
        val issuedMs = isoMs(issuedAt) ?: return null
        val parts = o["participants"] as? JsonObject ?: return null
        if (parts.size != ROLES.size) return null
        val seen = HashSet<String>()
        val keys = ROLES.map { r ->
            val p = parts[r] as? JsonObject ?: return null
            val sp = string(p["signPublic"])?.takeIf { HEX_KEY.matches(it) } ?: return null
            val bp = string(p["boxPublic"])?.takeIf { HEX_KEY.matches(it) } ?: return null
            if (!seen.add(sp)) return null
            ChatPublicKeys(sp, bp)
        }
        val ch = o["channels"] as? JsonObject ?: return null
        val channels = LinkedHashMap<String, String>()
        for ((kind, value) in ch) {
            if (kind !in CHANNEL_KINDS) return null
            channels[kind] = string(value) ?: return null
        }
        if (o.keys != TOP_KEYS && o.keys != TOP_KEYS + "terms") return null
        val terms = if ("terms" in o) parseTerms(o["terms"]) ?: return null else null
        return Parsed(o, trade, channels, ChatParticipants(keys[0], keys[1], keys[2]), issuedAt, issuedMs, terms)
    }

    /** `isAttestedTerms`: exact key sets, positive decimal strings, a valid time to pay, bounded strings; null otherwise. */
    private fun parseTerms(e: JsonElement?): AttestedTerms? {
        val t = e as? JsonObject ?: return null
        val optional = listOf("lienRecovery", "sellerLienRecovery").filter { it in t }
        val owed = listOf("buyerFeeOwedAtomic", "sellerFeeOwedAtomic").filter { it in t }
        val rates = listOf("buyerFeeOwedRateBps", "sellerFeeOwedRateBps").filter { it in t }
        if (t.keys != (TERMS_BASE + optional + owed + rates).toSet()) return null
        val owedValues = owed.associateWith { k -> decimal(t[k]) ?: return null }
        for (side in listOf("buyer", "seller")) if (("${side}FeeOwedAtomic" in t) != ("${side}FeeOwedRateBps" in t)) return null
        val rateValues = rates.associateWith { k -> rate(t[k]) ?: return null }
        val payWindow = number(t["payWindowMin"])
            ?.takeIf { it == Math.floor(it) && Math.abs(it) <= MAX_SAFE_INTEGER && it >= 1 && it <= MAX_PAY_WINDOW_MIN } ?: return null
        val recoveries = optional.associateWith { k ->
            val r = t[k] as? JsonObject ?: return null
            if (r.keys != RECOVERY_KEYS) return null
            val address = string(r["address"])?.takeIf { it.isNotEmpty() && it.length <= MAX_ADDRESS } ?: return null
            AttestedRecovery(address, decimal(r["amountAtomic"]) ?: return null)
        }
        val buyerPayout = string(t["buyerPayout"])?.takeIf { it.isNotEmpty() && it.length <= MAX_ADDRESS } ?: return null
        val sellerRefund = string(t["sellerRefund"])?.takeIf { it.isNotEmpty() && it.length <= MAX_ADDRESS } ?: return null
        val d = t["deal"] as? JsonObject ?: return null
        if (d.keys != DEAL_KEYS) return null
        val poster = string(d["poster"])?.takeIf { it == "buyer" || it == "seller" } ?: return null
        val methodId = string(d["methodId"])?.takeIf { it.isNotEmpty() && it.length <= MAX_METHOD_ID } ?: return null
        val sha = string(d["instructionsSha256"])?.takeIf { SHA256_HEX.matches(it) } ?: return null
        val currency = string(d["currency"])?.takeIf { it.isNotEmpty() && it.length <= MAX_CURRENCY } ?: return null
        val deal = AttestedDeal(
            poster = poster,
            takeAmountAtomic = decimal(d["takeAmountAtomic"]) ?: return null,
            currency = currency,
            centsPerXmr = decimal(d["centsPerXmr"]) ?: return null,
            maxFiatCents = decimal(d["maxFiatCents"]) ?: return null,
            methodId = methodId,
            instructionsSha256 = sha,
        )
        return AttestedTerms(
            deal = deal,
            payWindowMin = payWindow.toInt(),
            buyerPayout = buyerPayout,
            sellerRefund = sellerRefund,
            lienRecovery = recoveries["lienRecovery"],
            sellerLienRecovery = recoveries["sellerLienRecovery"],
            buyerFeeOwedAtomic = owedValues["buyerFeeOwedAtomic"],
            sellerFeeOwedAtomic = owedValues["sellerFeeOwedAtomic"],
            buyerFeeOwedRateBps = rateValues["buyerFeeOwedRateBps"],
            sellerFeeOwedRateBps = rateValues["sellerFeeOwedRateBps"],
        )
    }

    private fun string(e: JsonElement?): String? = (e as? JsonPrimitive)?.takeIf { it.isString }?.content

    /** A JSON number as JS reads it (a double), or null for anything else. */
    private fun number(e: JsonElement?): Double? {
        val p = e as? JsonPrimitive ?: return null
        if (p is JsonNull || p.isString || p.booleanOrNull != null) return null
        return p.content.toDoubleOrNull()
    }

    private fun decimal(e: JsonElement?): BigInteger? = string(e)?.takeIf { DECIMAL.matches(it) }?.let { BigInteger(it) }

    /** `isFeeOwedRateBps` of a JSON value: a whole number from 1 to 10000. */
    private fun rate(e: JsonElement?): Int? {
        val n = number(e) ?: return null
        if (!n.isFinite() || n != Math.floor(n) || n < 1 || n > FEE_OWED_RATE_MAX_BPS) return null
        return n.toInt()
    }

    private fun isFeeOwedRate(r: Int): Boolean = r in 1..FEE_OWED_RATE_MAX_BPS

    /** `isoMs`: an ISO time exactly as `Date.prototype.toISOString` writes it, as epoch ms; null otherwise. */
    fun isoMs(t: String): Long? {
        val m = ISO_TIME.matchEntire(t) ?: return null
        val g = m.groupValues
        return try {
            val dt = LocalDateTime.of(g[1].toInt(), g[2].toInt(), g[3].toInt(), g[4].toInt(), g[5].toInt(), g[6].toInt(), g[7].toInt() * 1_000_000)
            dt.toInstant(ZoneOffset.UTC).toEpochMilli()
        } catch (_: java.time.DateTimeException) {
            null
        }
    }

    // ── money (payouts.ts, money.ts, feeOwed.ts) ──────────────────────────

    /** `buyerProceeds`: what a completed trade pays the buyer before any recovery (a buyer's ad pays the 1% out of it). */
    fun buyerProceeds(poster: String, takeAmountAtomic: BigInteger): BigInteger {
        require(takeAmountAtomic.signum() > 0) { "amount must be positive" }
        return if (poster == "seller") takeAmountAtomic else takeAmountAtomic - takeAmountAtomic * X2F_FEE_BPS / BPS
    }

    /** `lienRecoveryCap`: 100% of the proceeds less what the buyer keeps; 0 when nothing fits. */
    fun lienRecoveryCap(proceedsAtomic: BigInteger): BigInteger {
        if (proceedsAtomic <= LIEN_BUYER_KEEPS_ATOMIC) return BigInteger.ZERO
        val byRate = proceedsAtomic * BigInteger.valueOf(LIEN_RECOVERY_MAX_BPS) / BPS
        val keep = proceedsAtomic - LIEN_BUYER_KEEPS_ATOMIC
        return byRate.min(keep)
    }

    /** `sellerLienRecoveryCap`: 100% of the amount at take. */
    fun sellerLienRecoveryCap(takeAmountAtomic: BigInteger): BigInteger =
        if (takeAmountAtomic.signum() <= 0) BigInteger.ZERO else takeAmountAtomic * BigInteger.valueOf(LIEN_RECOVERY_MAX_BPS) / BPS

    /** `feeOwedShare`: floor(basis × rate / 10000). */
    fun feeOwedShare(basisAtomic: BigInteger, rateBps: Int): BigInteger = basisAtomic * BigInteger.valueOf(rateBps.toLong()) / BPS

    // ── identity proofs and instructions ──────────────────────────────────

    /** `identityProofBytes`: `x2f/trade-identity/v1\0` + code + `\0` + role + `\0` + signPublic + boxPublic. */
    fun identityProofBytes(code: String, role: ChatRole, signPublic: String, boxPublic: String): ByteArray =
        "$IDENTITY_DOMAIN$code\u0000${role.wire}\u0000$signPublic$boxPublic".toByteArray(Charsets.UTF_8)

    /** `identityProofValid`: the proof verifies under [signPublic] and [boxPublic] is its X25519 conversion. Never throws. */
    fun identityProofValid(code: String, role: ChatRole, signPublic: String, boxPublic: String, proof: String): Boolean = try {
        HEX_KEY.matches(signPublic) && HEX_KEY.matches(boxPublic) && PROOF_HEX.matches(proof) &&
            ChatSodium.ed25519PublicToX25519(signPublic.unhex()).hex() == boxPublic &&
            ChatSodium.ed25519Verify(proof.unhex(), identityProofBytes(code, role, signPublic, boxPublic), signPublic.unhex())
    } catch (_: Exception) {
        false
    }

    /** `identityProofBytes` signed with this device's per-trade identity: the proof for identity registration. */
    fun signIdentityProof(code: String, role: ChatRole, me: ChatIdentity): String =
        ChatSodium.ed25519Sign(me.signSecret, identityProofBytes(code, role, me.signPublic, me.boxPublic)).hex()

    /** `instructionsSha256`: lower-case hex SHA-256 of the UTF-8 text, exactly. */
    fun instructionsSha256(text: String): String = MessageDigest.getInstance("SHA-256").digest(text.toByteArray(Charsets.UTF_8)).hex()

    /** `instructionsMatch`: the instructions shown are exactly the attested ones. */
    fun instructionsMatch(text: String, terms: AttestedTerms): Boolean =
        SHA256_HEX.matches(terms.deal.instructionsSha256) && instructionsSha256(text) == terms.deal.instructionsSha256

    /**
     * How the web runtime stops a trade on a refusal: `bad-time` → `escrow-failed` (not kept, may be
     * this device's clock), `wrong-terms` → `deal-mismatch`, anything else → `participants-mismatch`.
     */
    fun escrowFailureFor(code: AttestationErrorCode): String = when (code) {
        AttestationErrorCode.BAD_TIME -> "escrow-failed"
        AttestationErrorCode.WRONG_TERMS -> "deal-mismatch"
        else -> "participants-mismatch"
    }
}
