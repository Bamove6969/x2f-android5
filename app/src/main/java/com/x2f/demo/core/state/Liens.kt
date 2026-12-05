package com.x2f.demo.core.state

import com.x2f.demo.core.crypto.ChatIdentity
import com.x2f.demo.core.crypto.ChatSodium
import com.x2f.demo.core.network.X2fApiEndpoints
import com.x2f.demo.core.network.X2fApiException
import com.x2f.demo.core.security.canonicalJson
import com.x2f.demo.core.security.normalizeTradeCode
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.intOrNull
import java.math.BigDecimal
import java.math.BigInteger
import java.time.Instant
import java.time.OffsetDateTime
import java.time.ZoneId
import java.time.ZoneOffset
import java.time.format.DateTimeFormatter
import java.time.format.FormatStyle
import java.util.Base64

/*
 * Settings → What you owe (web screens/liens/Liens.tsx, liensApi.ts, liensCopy.ts; owner 16 Nov 2026,
 * docs/lien-recovery.md): the debtor's notice (owed, paid back so far, still to pay, the rate) and, for a lien owed to
 * this account, the totals only, "I've been paid" for a grace lien, and the wallet recoveries go to, which this device
 * signs with its own identity from the disputed trade (Q2). Figures come from the API only and are refused whole when
 * they do not add up; nothing here moves money.
 */

// ------------------------------------------------------------------------------------------------- parse

/** liensApi.ts `LienGrace`: a lien given 7 days to pay the agreed way. */
data class LienGrace(val mode: String, val method: String, val graceUntil: String, val lapsed: Boolean, val paidOffPlatform: Boolean)

/** liensApi.ts `OwedLien`: what this account owes. */
data class OwedLien(
    val id: String,
    /** `active` | `suspended` | `uncollectible`. */
    val status: String,
    val amountAtomic: BigInteger,
    val recoveredAtomic: BigInteger,
    val remainingAtomic: BigInteger,
    val rateBps: Int,
    val fromCode: String,
    val grace: LienGrace? = null,
    val paidOffPlatform: Boolean = false,
)

/** liensApi.ts `OwedToMe`: a lien owed to this account (totals only). */
data class OwedToMe(
    val id: String,
    /** `active` | `suspended` | `repaid` | `uncollectible`. */
    val status: String,
    val amountAtomic: BigInteger,
    val recoveredAtomic: BigInteger,
    val remainingAtomic: BigInteger,
    val fromCode: String,
    val recoveryAddressSet: Boolean,
    val grace: LienGrace? = null,
    val paidOffPlatform: Boolean = false,
)

data class MyLiens(val owes: List<OwedLien>, val owedTo: List<OwedToMe>)

/** liensApi.ts `LiensShapeError`: the answer is refused whole. */
class LiensShapeException(what: String) : IllegalArgumentException("liens: $what")

private val ATOMIC = Regex("^(0|[1-9]\\d{0,29})$")

private fun rec(v: JsonElement?): JsonObject = v as? JsonObject ?: throw LiensShapeException("liens")
private fun big(o: JsonObject, k: String): BigInteger =
    (o[k] as? JsonPrimitive)?.takeIf { it.isString && ATOMIC.matches(it.content) }?.content?.let(::BigInteger) ?: throw LiensShapeException(k)
private fun str(o: JsonObject, k: String): String =
    (o[k] as? JsonPrimitive)?.takeIf { it.isString && it.content.isNotEmpty() }?.content ?: throw LiensShapeException(k)
private fun bool(o: JsonObject, k: String): Boolean? = (o[k] as? JsonPrimitive)?.takeIf { !it.isString }?.booleanOrNull
private fun list(v: JsonElement?): JsonArray = v as? JsonArray ?: throw LiensShapeException("list")
private fun readsAsTime(s: String): Boolean = runCatching { OffsetDateTime.parse(s) }.isSuccess

private data class GraceOf(val grace: LienGrace?, val paidOffPlatform: Boolean)

/** liensApi.ts `graceOf`: the optional grace, strictly; `paidOffPlatform` is absent or `true`. */
private fun graceOf(l: JsonObject): GraceOf {
    val paidRaw = l["paidOffPlatform"]
    if (paidRaw != null && bool(l, "paidOffPlatform") != true) throw LiensShapeException("paidOffPlatform")
    val paid = paidRaw != null
    val gRaw = l["grace"] ?: return GraceOf(null, paid)
    val g = rec(gRaw)
    val mode = (g["mode"] as? JsonPrimitive)?.takeIf { it.isString }?.content
    if (mode != "grace" && mode != "collect") throw LiensShapeException("grace")
    val method = str(g, "method")
    val until = str(g, "graceUntil")
    val lapsed = bool(g, "lapsed")
    val gPaid = bool(g, "paidOffPlatform")
    if (!readsAsTime(until) || lapsed == null || gPaid == null) throw LiensShapeException("grace")
    return GraceOf(LienGrace(mode, method, until, lapsed, gPaid), paid)
}

/** liensApi.ts `figuresOk`: recovered + remaining is what is owed, or nothing is left once paid off or written off. */
private fun figuresOk(status: String, amount: BigInteger, recovered: BigInteger, remaining: BigInteger, g: GraceOf): Boolean =
    if (status == "uncollectible" || g.grace?.paidOffPlatform == true || g.paidOffPlatform) {
        remaining.signum() == 0 && recovered <= amount
    } else {
        recovered + remaining == amount
    }

/** liensApi.ts `parseLiens`: any malformed field refuses the whole answer ([LiensShapeException]). */
fun parseLiens(raw: JsonElement?): MyLiens {
    val o = rec(raw)
    val owes = list(o["owes"]).map { x ->
        val l = rec(x)
        val status = (l["status"] as? JsonPrimitive)?.takeIf { it.isString }?.content
        if (status != "active" && status != "suspended" && status != "uncollectible") throw LiensShapeException("status")
        val rate = (l["rateBps"] as? JsonPrimitive)?.takeIf { !it.isString }?.intOrNull
        if (rate == null || rate < 1 || rate > 10_000) throw LiensShapeException("rateBps")
        val amount = big(l, "amountAtomic")
        val recovered = big(l, "recoveredAtomic")
        val remaining = big(l, "remainingAtomic")
        val g = graceOf(l)
        if (!figuresOk(status, amount, recovered, remaining, g)) throw LiensShapeException("figures")
        OwedLien(str(l, "id"), status, amount, recovered, remaining, rate, str(l, "fromCode"), g.grace, g.paidOffPlatform)
    }
    val owedTo = list(o["owedTo"]).map { x ->
        val l = rec(x)
        val status = (l["status"] as? JsonPrimitive)?.takeIf { it.isString }?.content
        if (status != "active" && status != "suspended" && status != "repaid" && status != "uncollectible") throw LiensShapeException("status")
        val amount = big(l, "amountAtomic")
        val recovered = big(l, "recoveredAtomic")
        val remaining = big(l, "remainingAtomic")
        val g = graceOf(l)
        if (!figuresOk(status, amount, recovered, remaining, g)) throw LiensShapeException("figures")
        val set = bool(l, "recoveryAddressSet") ?: throw LiensShapeException("recoveryAddressSet")
        OwedToMe(str(l, "id"), status, amount, recovered, remaining, str(l, "fromCode"), set, g.grace, g.paidOffPlatform)
    }
    return MyLiens(owes, owedTo)
}

// ------------------------------------------------------------------------------------------------- copy

/** liensCopy.ts `LIENS_COPY` (the screen's lines). COPY-UNSIGNED */
object LiensCopy {
    const val TITLE = "What you owe after a dispute"
    const val NONE = "You do not owe anything from a dispute."
    fun owesIntro(pct: String) = if (pct == "100%") {
        "A moderator decided you owe this amount to the other trader. You can keep trading. Each time you buy XMR, all of it goes to them until it is paid in full, except a small amount kept to pay the network fee."
    } else {
        "A moderator decided you owe this amount to the other trader. You can keep trading. Each time you buy XMR, $pct of what you receive goes to them until it is paid in full."
    }
    const val OWED = "Owed"
    const val RECOVERED = "Paid back so far"
    const val REMAINING = "Still to pay"
    const val RATE = "Taken from each purchase"
    const val SUSPENDED = "On hold while your appeal is decided."
    fun sellNote(pct: String) = if (pct == "100%") {
        "Each time you sell XMR, you also send extra into the escrow, as much again as you sell, until it is paid in full. The extra goes to them when the trade completes. You get it back if the trade is refunded."
    } else {
        "Each time you sell XMR, you also send extra into the escrow, $pct of what you sell, until it is paid in full. The extra goes to them when the trade completes. You get it back if the trade is refunded."
    }
    fun fromTrade(code: String) = "From trade $code"
    const val OWED_TO_TITLE = "Owed to you after a dispute"
    const val OWED_TO_INTRO = "What this trader receives when they buy XMR, and extra they send when they sell XMR, is paid to you until the amount is paid in full."
    const val RECEIVED = "Received"
    const val REPAID = "Paid in full."
    const val ADDRESS_NEEDED = "Choose the wallet these payments go to. Nothing is paid to you until you do."
    const val ADDRESS_SET = "Payments go to the wallet you chose."
    const val ADDRESS_PICK = "Your wallets"
    const val ADDRESS_USE = "Send these payments to this wallet"
    const val ADDRESS_CHANGE = "Change wallet"
    fun addressNoRecord(code: String) = "Open this on the device you used for trade $code. That device confirms the wallet."
    const val ADDRESS_TAKEN = "That wallet cannot be used for this. Pick another one."
    const val ADDRESS_FAILED = "That did not work. Try again."
    const val LOAD_FAILED = "Could not load this. Try again later."
    const val TRY_AGAIN = "Try again"
    fun graceOwes(method: String, until: String) =
        "A moderator gave you until $until to pay this the way you both agreed: $method. Nothing is taken from your trades until then. The person you owe must confirm they have been paid."
    fun graceOwesLapsed(method: String) =
        "The time to pay the agreed way ($method) has passed and the person you owe has not confirmed payment. A moderator will decide what happens next; from then on what you receive in later trades may go to them."
    fun graceOwedTo(method: String, until: String) =
        "A moderator gave them until $until to pay you the way you both agreed: $method. Nothing is taken from their trades until then. Confirm here once you have received it."
    fun graceOwedToLapsed(method: String) =
        "The time to pay the agreed way ($method) has passed. A moderator has been told. If you have been paid, confirm it here."
    const val GRACE_COLLECTING = "A moderator started collecting this from their later trades, since it was not paid the agreed way."
    const val GRACE_CONFIRM = "I've been paid"
    const val GRACE_CONFIRM_CHECK = "Only confirm once the money is in your account. This ends what they owe you for good."
    const val GRACE_CONFIRM_YES = "Yes, I have been paid in full"
    const val GRACE_CONFIRM_NO = "Not yet"
    const val GRACE_PAID = "This was paid outside X2F. Nothing more is owed to you."
    const val GRACE_PAID_DEBTOR = "This was paid outside X2F. You owe nothing more."
    const val WRITTEN_OFF = "Written off"
}

/** liensCopy.ts `pctOf`: basis points as a percentage, 10000 → "100%", 2550 → "25.5%". */
fun pctOf(bps: Int): String = BigDecimal(bps).movePointLeft(2).stripTrailingZeros().toPlainString() + "%"

/** liensCopy.ts `deadlineText`: the deadline in the reader's own time zone (medium date, short time). */
fun deadlineText(iso: String, zone: ZoneId = ZoneId.systemDefault()): String = runCatching {
    OffsetDateTime.parse(iso).atZoneSameInstant(zone).format(DateTimeFormatter.ofLocalizedDateTime(FormatStyle.MEDIUM, FormatStyle.SHORT))
}.getOrDefault(iso)

/** Liens.tsx `xmr`: exact to the atomic unit. */
fun lienXmr(a: BigInteger): String = "${formatXmrExact(a)} XMR"

/** What the debtor's card says first (Liens.tsx's chain for a lien this account owes). */
fun owesLead(l: OwedLien): String = when {
    l.status == "uncollectible" -> LiensCopy.WRITTEN_OFF
    l.paidOffPlatform || l.grace?.paidOffPlatform == true -> LiensCopy.GRACE_PAID_DEBTOR
    else -> l.grace?.takeIf { it.mode == "grace" }?.let { g ->
        if (g.lapsed) LiensCopy.graceOwesLapsed(g.method) else LiensCopy.graceOwes(g.method, deadlineText(g.graceUntil))
    } ?: LiensCopy.owesIntro(pctOf(l.rateBps))
}

/** What a lien owed to this account shows under its totals (Liens.tsx's chain). */
sealed interface OwedToPart {
    data object WrittenOff : OwedToPart
    data object PaidOffPlatform : OwedToPart
    data object Repaid : OwedToPart
    /** "I've been paid" ([GraceConfirmModel]). */
    data object Grace : OwedToPart
    /** The wallet recoveries go to ([RecoveryAddressModel]); [collecting]: a grace the moderator switched to collecting. */
    data class Recovery(val collecting: Boolean) : OwedToPart
}

fun owedToPart(l: OwedToMe): OwedToPart = when {
    l.status == "uncollectible" -> OwedToPart.WrittenOff
    l.paidOffPlatform || l.grace?.paidOffPlatform == true -> OwedToPart.PaidOffPlatform
    l.status == "repaid" -> OwedToPart.Repaid
    l.grace?.mode == "grace" -> OwedToPart.Grace
    else -> OwedToPart.Recovery(collecting = l.grace?.mode == "collect")
}

/** Liens.tsx: the owed-to intro shows while any lien is still being collected. */
fun showOwedToIntro(owedTo: List<OwedToMe>): Boolean = owedTo.any { it.status == "active" || it.status == "suspended" }

// ------------------------------------------------------------------------------------------------- recovery address

/** A wallet the person owed may pick (web quote/api.ts `PickWallet`, usable only, with its whole address). */
data class LienWallet(val id: String, val label: String, val address: String) {
    override fun toString(): String = "LienWallet($id, …${addressEnd(address.trim())})"
}

/** lienStatement.ts `RecoveryAddressStatement` as signed: the statement and the creditor device's signature (hex). */
data class SignedRecoveryAddress(val statement: JsonObject, val sig: String)

/** The escrow side of Q2: signs "pay my recoveries to [address]" with this device's identity from trade [code]. */
fun interface RecoveryAddressSigner {
    /** Null when this device holds no record of that trade (or the inputs are not well formed). */
    suspend fun sign(code: String, address: String, issuedAt: String): SignedRecoveryAddress?
}

const val RECOVERY_ADDRESS_DOMAIN = "x2f/lien-recovery-address/v1\u0000"
private const val MAX_ADDRESS = 256

/** lienStatement.ts `isRecoveryAddressStatement` + the statement: null for anything not well formed. */
fun recoveryAddressStatement(code: String, creditorSide: String, address: String, issuedAt: String): JsonObject? {
    if (normalizeTradeCode(code) != code) return null
    if (creditorSide != "buyer" && creditorSide != "seller") return null
    if (address.isEmpty() || address.length > MAX_ADDRESS) return null
    if (issuedAt.isEmpty() || issuedAt.length > 64 || !readsAsTime(issuedAt)) return null
    return JsonObject(
        mapOf(
            "v" to JsonPrimitive(1),
            "fromCode" to JsonPrimitive(code),
            "creditorSide" to JsonPrimitive(creditorSide),
            "address" to JsonPrimitive(address),
            "issuedAt" to JsonPrimitive(issuedAt),
        ),
    )
}

/** lienStatement.ts `recoveryAddressBytes`: the domain, then the statement's canonical JSON. */
fun recoveryAddressBytes(statement: JsonObject): ByteArray = (RECOVERY_ADDRESS_DOMAIN + canonicalJson(statement)).toByteArray(Charsets.UTF_8)

/**
 * runtime.ts `signRecoveryAddress`: the trade's stored escrow record (KeystoreVault) gives this device's role and its
 * trade identity; the statement is signed with that identity's secret. No record: null (another device took part).
 */
class VaultRecoveryAddressSigner(private val store: EscrowRunStore) : RecoveryAddressSigner {
    override suspend fun sign(code: String, address: String, issuedAt: String): SignedRecoveryAddress? {
        val c = normalizeTradeCode(code) ?: return null
        if (address.isEmpty() || address.length > MAX_ADDRESS) return null
        val rec = store.loadEitherRole(c) ?: return null
        val statement = recoveryAddressStatement(c, rec.role, address, issuedAt) ?: return null
        val me = ChatIdentity.fromSeed(Base64.getDecoder().decode(rec.identitySeed))
        return SignedRecoveryAddress(statement, ChatSodium.ed25519Sign(me.signSecret, recoveryAddressBytes(statement)).hex())
    }
}

private fun ByteArray.hex(): String = joinToString("") { "%02x".format(it) }

/** `new Date().toISOString()`: UTC with milliseconds. */
fun isoNow(now: Long = System.currentTimeMillis()): String =
    DateTimeFormatter.ofPattern("yyyy-MM-dd'T'HH:mm:ss.SSS'Z'").withZone(ZoneOffset.UTC).format(Instant.ofEpochMilli(now))

// ------------------------------------------------------------------------------------------------- api

/** What the lien screen calls (a fake in tests; [asLiensScreenApi] in production). */
interface LiensScreenApi {
    suspend fun liens(): MyLiens
    suspend fun confirmPaid(id: String)
    suspend fun wallets(): List<LienWallet>
    suspend fun setRecoveryAddress(id: String, signed: SignedRecoveryAddress)
}

fun X2fApiEndpoints.asLiensScreenApi(): LiensScreenApi {
    val api = this
    return object : LiensScreenApi {
        override suspend fun liens() = parseLiens(api.liens.listRaw())
        override suspend fun confirmPaid(id: String) {
            api.liens.markPaid(id)
        }
        override suspend fun wallets() = api.wallets.list().mapNotNull { w ->
            w.address?.takeIf { w.usable && it.isNotBlank() }?.let { LienWallet(w.id, w.label, it) }
        }
        override suspend fun setRecoveryAddress(id: String, signed: SignedRecoveryAddress) =
            api.liens.setRecoveryAddress(id, com.x2f.demo.core.network.RecoveryAddressRequest(signed.statement, signed.sig))
    }
}

// ------------------------------------------------------------------------------------------------- models

data class LiensState(val data: MyLiens? = null, val failed: Boolean = false)

/** Liens.tsx `Liens`: loads the liens; a failure says so with Try again. */
class LiensModel(private val api: LiensScreenApi, private val scope: CoroutineScope) {
    private val _state = MutableStateFlow(LiensState())
    val state: StateFlow<LiensState> = _state.asStateFlow()

    fun load() {
        _state.update { it.copy(failed = false) }
        scope.launch {
            try {
                val d = api.liens()
                _state.update { LiensState(data = d) }
            } catch (e: CancellationException) {
                throw e
            } catch (_: Exception) {
                _state.update { it.copy(failed = true) }
            }
        }
    }

    fun close() = scope.cancel()
}

data class GraceConfirmState(val asking: Boolean = false, val busy: Boolean = false, val failed: Boolean = false)

/**
 * Liens.tsx `GraceOwedTo`: "I've been paid" ends what they owe for good, so it asks first; only [yes] after [ask]
 * sends it, one at a time. [onPaid] reloads the screen.
 */
class GraceConfirmModel(private val lien: OwedToMe, private val api: LiensScreenApi, private val scope: CoroutineScope, private val onPaid: () -> Unit) {
    private val _state = MutableStateFlow(GraceConfirmState())
    val state: StateFlow<GraceConfirmState> = _state.asStateFlow()

    val text: String
        get() = lien.grace?.let { g -> if (g.lapsed) LiensCopy.graceOwedToLapsed(g.method) else LiensCopy.graceOwedTo(g.method, deadlineText(g.graceUntil)) }.orEmpty()

    fun ask() = _state.update { it.copy(asking = true) }

    fun notYet() {
        if (_state.value.busy) return
        _state.update { it.copy(asking = false) }
    }

    fun yes() {
        val s = _state.value
        if (!s.asking || s.busy || owedToPart(lien) != OwedToPart.Grace) return
        _state.update { it.copy(busy = true, failed = false) }
        scope.launch {
            try {
                api.confirmPaid(lien.id)
                _state.update { it.copy(busy = false) }
                onPaid()
            } catch (e: CancellationException) {
                throw e
            } catch (_: Exception) {
                _state.update { it.copy(busy = false, failed = true) }
            }
        }
    }

    fun close() = scope.cancel()
}

data class RecoveryAddressState(
    val open: Boolean,
    val wallets: List<LienWallet>? = null,
    val picked: String? = null,
    val busy: Boolean = false,
    val note: String? = null,
)

/**
 * Liens.tsx `RecoveryAddress` (Q2): where recoveries on a lien owed to this account go. The picked wallet's whole
 * address (the API's, a usable wallet) is signed on this device with its identity from the disputed trade; a device
 * without that trade's record cannot and says which can. Nothing is sent without a signature.
 */
class RecoveryAddressModel(
    private val lien: OwedToMe,
    private val api: LiensScreenApi,
    private val signer: RecoveryAddressSigner,
    private val scope: CoroutineScope,
    private val onSet: () -> Unit,
    private val now: () -> String = { isoNow() },
) {
    private val _state = MutableStateFlow(RecoveryAddressState(open = !lien.recoveryAddressSet))
    val state: StateFlow<RecoveryAddressState> = _state.asStateFlow()

    init {
        if (_state.value.open) loadWallets()
    }

    /** "Change wallet". */
    fun change() {
        if (_state.value.open) return
        _state.update { it.copy(open = true) }
        loadWallets()
    }

    private fun loadWallets() {
        scope.launch {
            try {
                val all = api.wallets()
                _state.update { it.copy(wallets = all) }
            } catch (e: CancellationException) {
                throw e
            } catch (_: Exception) {
                _state.update { it.copy(note = LiensCopy.ADDRESS_FAILED) }
            }
        }
    }

    fun pick(id: String) {
        if (_state.value.wallets?.any { it.id == id } != true) return
        _state.update { it.copy(picked = id) }
    }

    /** "Send these payments to this wallet". */
    fun use() {
        val s = _state.value
        val w = s.wallets?.firstOrNull { it.id == s.picked } ?: return
        if (s.busy || !s.open) return
        _state.update { it.copy(busy = true, note = null) }
        scope.launch {
            try {
                val signed = signer.sign(lien.fromCode, w.address, now())
                if (signed == null) {
                    _state.update { it.copy(busy = false, note = LiensCopy.addressNoRecord(lien.fromCode)) }
                    return@launch
                }
                api.setRecoveryAddress(lien.id, signed)
                _state.update { it.copy(busy = false, open = false) }
                onSet()
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                val taken = (e as? X2fApiException)?.error?.code == "recovery-address-refused"
                _state.update { it.copy(busy = false, note = if (taken) LiensCopy.ADDRESS_TAKEN else LiensCopy.ADDRESS_FAILED) }
            }
        }
    }

    fun close() = scope.cancel()
}
