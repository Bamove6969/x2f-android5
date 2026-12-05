package com.x2f.demo.core.state

import com.x2f.demo.core.crypto.ChatRole
import com.x2f.demo.core.escrow.LocalEscrowException
import com.x2f.demo.core.escrow.Outcome
import com.x2f.demo.core.escrow.Payout
import com.x2f.demo.core.escrow.SignalsVault
import com.x2f.demo.core.security.normalizeTradeCode
import com.x2f.demo.core.security.requireJsonTextDepth
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import java.math.BigInteger

/*
 * What the escrow runtime keeps per trade between runs (web apps/web/src/escrow/store.ts EscrowRecord, the
 * parts Android runs): the trade identity (its seed: a secret), the attestation as served (verified again on
 * every start), the time to pay first seen, this device's own trade size, the amount it fixed, what it knows
 * of "I've paid", the release binding, the ruling winner it recorded first and the settle intent with its
 * outcome. The party's own state (wallet keys, seq, replay guard) is PartyStateStore's, the signals'
 * SignalsStateStore's; the confirmed trade is LocalEscrowStore's.
 *
 * Stored ONLY through [SignalsVault] (KeystoreVault, Android Keystore AES-256-GCM, written with commit()):
 * never plaintext on disk. Fail closed as the other escrow stores: an entry that is present but cannot be
 * decrypted or parsed, is too deep, or names another trade or role, is `bad-record` (never a fresh run,
 * which would make a new trade identity and register it again).
 */

/** One payout of a stored outcome (amounts as decimal strings). */
@Serializable
data class PayoutRecord(val address: String, val amountAtomic: String, val bearsNetworkFee: Boolean = false) {
    override fun toString(): String = "PayoutRecord(amountAtomic=$amountAtomic)"
}

/** A stored outcome (web StoredIntent.outcome). */
@Serializable
data class OutcomeRecord(val to: List<PayoutRecord>, val builder: String, val cosigner: String) {
    fun toOutcome(): Outcome? {
        val b = ChatRole.of(builder) ?: return null
        val c = ChatRole.of(cosigner) ?: return null
        val payouts = to.map { Payout(it.address, it.amountAtomic.toBigIntegerOrNull() ?: return null, it.bearsNetworkFee) }
        return Outcome(payouts, b, c)
    }

    companion object {
        fun of(o: Outcome) = OutcomeRecord(o.to.map { PayoutRecord(it.address, it.amountAtomic.toString(), it.bearsNetworkFee) }, o.builder.wire, o.cosigner.wire)
    }
}

/**
 * Web StoredIntent: the settle this device works toward. [kind] is a settle kind (`release`, `lapse-refund`,
 * `auto-refund`, `mutual-cancel`, `buyer-cancel`) or `ruling`; [auto] when the runtime chose it itself.
 */
@Serializable
data class IntentRecord(
    val kind: String,
    val outcome: OutcomeRecord? = null,
    val done: Boolean = false,
    val auto: Boolean = true,
    /**
     * Web StoredIntent `prior` (review M2, `ruling` intents only): the intent this ruling replaced. The party may be
     * committed to its outcome, so the close asks whether that one landed too, and a party committed to another
     * builder's outcome gets it back.
     */
    val prior: PriorIntentRecord? = null,
) {
    fun asPrior(): PriorIntentRecord = PriorIntentRecord(kind, outcome, done, auto)
}

/** An intent a ruling replaced (web StoredIntent without its own prior). */
@Serializable
data class PriorIntentRecord(val kind: String, val outcome: OutcomeRecord? = null, val done: Boolean = false, val auto: Boolean = true) {
    fun asIntent(): IntentRecord = IntentRecord(kind, outcome, done, auto)
}

/** Web EscrowRecord `releasePrior` (gap 2): the release bound and outcome before a growth rebind. */
@Serializable
data class ReleasePriorRecord(val boundAtomic: String, val outcome: OutcomeRecord)

/** The buyer's signed trade.paid as the seller received it (amounts as decimal strings). */
@Serializable
data class PaidRecord(val amountAtomic: String, val fiatCents: String)

@Serializable
data class EscrowRunRecord(
    val v: Int = VERSION,
    /** Normalised trade code. */
    val code: String,
    /** `buyer` | `seller`. */
    val role: String,
    /** Base64 of the trade identity's 32-byte seed: a secret, KeystoreVault only. */
    val identitySeed: String,
    /** When this device made the identity (its own clock, ms): the attestation must not predate it. */
    val identityCreatedAt: Long,
    val registered: Boolean = false,
    /** The attestation and signature as served; verified again on every start. */
    val attestation: JsonObject? = null,
    val sig: String? = null,
    val payWindowMin: Int? = null,
    /** This device's own trade size (atomic, decimal), from the amount at take and its own escrow readings. */
    val sizeAtomic: String,
    val acceptedAtomic: String? = null,
    val paidSeen: Boolean = false,
    val paidPending: PaidRecord? = null,
    val paidRefused: Boolean = false,
    val releaseBoundAtomic: String? = null,
    val rulingWinner: String? = null,
    /**
     * The first verified ruling (round 1 or 2) went to the seller and pays this buyer's address nothing: the buyer
     * is never prompted for its payout again, also after a restart with no statement served (web sellerRuling).
     */
    val sellerRulingPaysBuyerNothing: Boolean = false,
    val intent: IntentRecord? = null,
    /**
     * Web EscrowRecord `securedSeen` (re-verify R1): some view showed this escrow secured (`securedAt` set, or a
     * state past securing). From then on every view must carry the payment instructions, whatever a later one says.
     */
    val securedSeen: Boolean = false,
    /**
     * Web EscrowRecord `settledWithoutDevice`: the trade was closed by the other two parties and this device proved
     * it (settled statement verified, its tx proven on this device's own daemon: core/escrow/SettledProof.kt).
     */
    val settledWithoutDevice: Boolean = false,
    /** Web EscrowRecord `failed`: `escrow-failed` once a settlement could not be proven (kept across restarts). */
    val failed: String? = null,
    /** Web `settledRecheckFrom`: when that alarm was raised (ms); the proof is rechecked for SettledProof.RECHECK_WINDOW_MS. */
    val settledRecheckFrom: Long? = null,
    /** Web `settledRecoveredAt`: when a recheck proved the settlement after all (ms). */
    val settledRecoveredAt: Long? = null,
    /** Web `afterRefundRound` (review p4t22 residual (a)): the highest after-refund round verified here; a lower one never shows the pay form. */
    val afterRefundRound: Int? = null,
    /**
     * Web `fundedSeen`: this device's wallet ever read coins in the escrow (a balance or any incoming tx). Made false
     * with the record; a record without it is unknown (null), never "never funded" (fail closed).
     */
    val fundedSeen: Boolean? = null,
    /** Web `closedSeenAt`: when this device first saw the trade closed (ms); the record is kept 30 days from then. */
    val closedSeenAt: Long? = null,
    /** Web `settleSeenAt`: when this device first saw its own settle done with the escrow empty and in a block (ms). */
    val settleSeenAt: Long? = null,
    /**
     * Web `rulingLost` (records from before 26 Nov): a verified ruling went to the other side. Read as the winner only
     * when no [rulingWinner] is recorded; set with every winner this device records that is not its own side.
     */
    val rulingLost: Boolean = false,
    /** Web `releasePrior` (gap 2): the bound and outcome before the latest growth rebind, until the party takes the new one. */
    val releasePrior: ReleasePriorRecord? = null,
    /** Web `releaseRebound`: a growth rebind happened (a later tap then needs a party committed to nothing). */
    val releaseRebound: Boolean = false,
    /**
     * Web `releaseRebindRefused`: the party refused the rebound release (it is committed to the prior one): no sum, no
     * tap, and the prior goes back to the party.
     */
    val releaseRebindRefused: Boolean = false,
    /**
     * Web EscrowRecord `restored` (Plan 6 Task 18): this record came from a backup (core/escrow/EscrowBackup.kt
     * restoreInto) and has not run on this device yet. The runtime's first start makes it safe to resume
     * (restoredForRun: a fresh export/import round before any build or co-sign, R26), then clears it.
     */
    val restored: Boolean = false,
    /**
     * Web EscrowRecord `chatPrepared` (gap 9): this device registered its identity for the trade's chat (or found nothing
     * left to do), so a resume does not ask again (runtime `prepareChat`).
     */
    val chatPrepared: Boolean = false,
    /**
     * The keep rules were met and this device began forgetting the trade (saved before the first erase). A run that
     * loads it only finishes the forget: no identity, attestation, party or signals, and no API call, so a forget cut
     * short (after the party state went) never builds a fresh party on a closed trade. Defaulted: older records decode.
     */
    val forgetting: Boolean = false,
    /**
     * Android (N5): restoredForRun applied a restored trade's fresh round, and its stored party may still hold its
     * wallet's keys only (a backup never carries the cache). Only then may the party's wallet open with an empty cache
     * (NativeMoneroWalletEngine.resumeMultisigSession); cleared at the first start that finds a cache stored.
     * Defaulted: older records decode.
     */
    val restoredKeysOnly: Boolean = false,
) {
    override fun toString(): String = "EscrowRunRecord(code=$code, role=$role, registered=$registered, attested=${attestation != null}, intent=${intent?.kind})"

    companion object {
        const val VERSION = 1
    }
}

class EscrowRunStore(private val vault: SignalsVault) {
    private val json = Json { ignoreUnknownKeys = false }

    private fun key(code: String): String = KEY_PREFIX + (normalizeTradeCode(code) ?: throw IllegalArgumentException("not a trade code"))

    /**
     * The stored record of [code] whichever role this device had (lien recovery, web runtime.ts `signRecoveryAddress`
     * reads `store.load(code)`), null only when none exists. Throws `bad-record`, or a transient vault failure.
     */
    fun loadEitherRole(code: String): EscrowRunRecord? {
        val role = peekRole(code) ?: return null
        return load(code, role)
    }

    private fun peekRole(code: String): String? {
        val k = key(code)
        val text = vault.read(k)
        if (text == null) {
            if (vault.contains(k)) throw LocalEscrowException(LocalEscrowException.BAD_RECORD)
            return null
        }
        val role = try {
            requireJsonTextDepth(text)
            ((Json.parseToJsonElement(text) as? kotlinx.serialization.json.JsonObject)?.get("role") as? kotlinx.serialization.json.JsonPrimitive)
                ?.takeIf { it.isString }?.content
        } catch (_: IllegalArgumentException) {
            null
        }
        // Anything but a known role is a bad record (load checks the rest, as for a run).
        return role?.takeIf { it == "buyer" || it == "seller" } ?: throw LocalEscrowException(LocalEscrowException.BAD_RECORD)
    }

    /** The stored record of [code], null only when none exists. Throws `bad-record`, or a transient vault failure. */
    fun load(code: String, role: String): EscrowRunRecord? {
        val k = key(code)
        val text = vault.read(k)
        if (text == null) {
            if (vault.contains(k)) throw LocalEscrowException(LocalEscrowException.BAD_RECORD)
            return null
        }
        val r = try {
            requireJsonTextDepth(text)
            json.decodeFromString(EscrowRunRecord.serializer(), text)
        } catch (_: IllegalArgumentException) { // SerializationException included
            throw LocalEscrowException(LocalEscrowException.BAD_RECORD)
        }
        if (r.v != EscrowRunRecord.VERSION || r.code != normalizeTradeCode(code) || r.role != role || !wellFormed(r)) {
            throw LocalEscrowException(LocalEscrowException.BAD_RECORD)
        }
        return r
    }

    /** Stores [r]; returns only once the write landed. */
    fun save(r: EscrowRunRecord) {
        vault.write(key(r.code), json.encodeToString(EscrowRunRecord.serializer(), r))
    }

    private fun wellFormed(r: EscrowRunRecord): Boolean {
        fun figure(s: String?) = s == null || (s.toBigIntegerOrNull()?.signum() ?: -1) > 0
        return (r.role == "buyer" || r.role == "seller") && figure(r.sizeAtomic) && figure(r.acceptedAtomic) && figure(r.releaseBoundAtomic) &&
            figure(r.releasePrior?.boundAtomic) && (r.releasePrior == null || r.role == "buyer") && (!r.releaseRebindRefused || r.releasePrior != null) &&
            r.identitySeed.isNotEmpty() && (r.rulingWinner == null || r.rulingWinner == "buyer" || r.rulingWinner == "seller") &&
            (!r.sellerRulingPaysBuyerNothing || (r.role == "buyer" && r.rulingWinner == "seller"))
    }

    override fun toString(): String = "EscrowRunStore"

    companion object {
        const val KEY_PREFIX = "escrow_run_v1_"

        internal fun big(s: String?): BigInteger? = s?.toBigIntegerOrNull()
    }
}
