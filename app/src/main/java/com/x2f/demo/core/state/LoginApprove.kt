package com.x2f.demo.core.state

import com.x2f.demo.core.network.X2fApiEndpoints
import com.x2f.demo.core.network.X2fApiException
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
import java.time.OffsetDateTime

/*
 * The logged-in device's side of new-device approval (web screens/auth/LoginApprove.tsx, Plan 2 Task 16; API
 * apps/api/src/auth/approval.ts): "Someone is logging in on <device>. Is this you?" with three numbers. The right one
 * lets the new device in; a wrong one or "No, block it" blocks it. At the device limit "Yes" opens the chooser of
 * the device to log out. Opened by the live `login-approval` event and on load for any approval still open.
 *
 * Fail closed: an answer leaves only from the person's own tap (approve, confirm the device to log out, or block),
 * with a number this approval offered, before it ends; an approval or session list that does not read is never shown
 * as one; and a decision answer other than `approved` or `blocked` is never shown as either. The server decides
 * whether the tapped number is right: this device is never told which one is.
 */

/** approval.ts `ApprovalView`: one open approval, as this device may show it. */
data class LoginApproval(
    val id: String,
    val deviceLabel: String,
    val choices: List<Int>,
    val createdAt: String,
    val expiresAtMs: Long,
    val atLimit: Boolean,
    val oneDevice: Boolean,
)

/** The 409 `too-many-devices` session list: a full session of the account the approval may log out. */
data class ApprovalSession(val id: String, val deviceLabel: String, val lastSeenAt: String, val current: Boolean)

/** What the person answered: a number (and, at the device limit, the session to log out), or a block. */
sealed interface ApprovalAnswer {
    data class Choice(val choice: Int, val logOut: String? = null) : ApprovalAnswer
    data object Block : ApprovalAnswer
}

private val UUID_RE = Regex("^[0-9a-fA-F]{8}-[0-9a-fA-F]{4}-[0-9a-fA-F]{4}-[0-9a-fA-F]{4}-[0-9a-fA-F]{12}$")

private fun JsonObject.str(k: String): String? = (this[k] as? JsonPrimitive)?.takeIf { it.isString }?.content
private fun JsonObject.bool(k: String): Boolean? = (this[k] as? JsonPrimitive)?.takeIf { !it.isString }?.booleanOrNull
private fun isoMs(s: String?): Long? = s?.let { runCatching { OffsetDateTime.parse(it).toInstant().toEpochMilli() }.getOrNull() }

/**
 * One approval as the API sends it, or null when anything is off: an id that is no UUID, a blank label, choices that
 * are not three distinct numbers from 10 to 99 (approval.ts `drawNumbers`), or times that do not read. Such an
 * approval is never shown, so nothing can be answered on it.
 */
fun parseApproval(e: JsonElement): LoginApproval? {
    val o = e as? JsonObject ?: return null
    val id = o.str("id")?.takeIf { UUID_RE.matches(it) } ?: return null
    val label = o.str("deviceLabel")?.trim()?.takeIf { it.isNotEmpty() && it.length <= 200 } ?: return null
    val raw = o["choices"] as? JsonArray ?: return null
    val choices = raw.map { c -> (c as? JsonPrimitive)?.takeIf { !it.isString }?.intOrNull ?: return null }
    if (choices.size != 3 || choices.toSet().size != 3 || choices.any { it !in 10..99 }) return null
    val created = o.str("createdAt")?.takeIf { isoMs(it) != null } ?: return null
    val expires = isoMs(o.str("expiresAt")) ?: return null
    val atLimit = o.bool("atLimit") ?: return null
    val oneDevice = o.bool("oneDevice") ?: return null
    return LoginApproval(id.lowercase(), label, choices, created, expires, atLimit, oneDevice)
}

/** `GET /v1/account/approvals`: the approvals that read (others are dropped). Throws when the answer is no list. */
fun parseApprovals(raw: JsonElement): List<LoginApproval> {
    val list = raw as? JsonArray ?: throw IllegalArgumentException("approvals: not a list")
    return list.mapNotNull(::parseApproval)
}

/** The 409 `too-many-devices` body's `sessions`, or null when it does not read whole or names none (no chooser). */
fun parseApprovalSessions(body: JsonObject?): List<ApprovalSession>? {
    val list = body?.get("sessions") as? JsonArray ?: return null
    val out = list.map { e ->
        val o = e as? JsonObject ?: return null
        ApprovalSession(
            id = o.str("id")?.takeIf { UUID_RE.matches(it) }?.lowercase() ?: return null,
            deviceLabel = o.str("deviceLabel")?.takeIf { it.isNotBlank() } ?: return null,
            lastSeenAt = o.str("lastSeenAt")?.takeIf { isoMs(it) != null } ?: return null,
            current = o.bool("current") ?: return null,
        )
    }
    return out.takeIf { it.isNotEmpty() && it.map { s -> s.id }.toSet().size == it.size }
}

/** approval.ts `decisionBody`: exactly `{ choice }`, `{ choice, logOut }` or `{ block: true }`, nothing else. */
fun decisionBody(a: ApprovalAnswer): JsonObject = when (a) {
    ApprovalAnswer.Block -> JsonObject(mapOf("block" to JsonPrimitive(true)))
    is ApprovalAnswer.Choice -> JsonObject(
        buildMap {
            put("choice", JsonPrimitive(a.choice))
            a.logOut?.let { put("logOut", JsonPrimitive(it)) }
        },
    )
}

/** The decision's `{ outcome }`: `approved` or `blocked`; anything else throws (never shown as either). */
fun parseOutcome(raw: JsonElement): String {
    val o = (raw as? JsonObject)?.str("outcome")
    return o?.takeIf { it == OUTCOME_APPROVED || it == OUTCOME_BLOCKED } ?: throw IllegalArgumentException("approval: outcome")
}

const val OUTCOME_APPROVED = "approved"
const val OUTCOME_BLOCKED = "blocked"

/** What the approval screens call (a fake in tests; [asLoginApproveApi] in production). */
interface LoginApproveApi {
    suspend fun list(): List<LoginApproval>

    /** `approved` or `blocked`; throws the API's refusals. */
    suspend fun decide(id: String, answer: ApprovalAnswer): String

    /** The account's device limit, or null when it cannot be read (the chooser then leaves the sentence out). */
    suspend fun maxDevices(): Int?
}

fun X2fApiEndpoints.asLoginApproveApi(): LoginApproveApi {
    val api = this
    return object : LoginApproveApi {
        override suspend fun list() = parseApprovals(api.account.approvals())
        override suspend fun decide(id: String, answer: ApprovalAnswer) = parseOutcome(api.account.decideApproval(id, decisionBody(answer)))
        override suspend fun maxDevices(): Int? = try {
            ((api.account.deviceSettings() as? JsonObject)?.get("maxDevices") as? JsonPrimitive)?.takeIf { !it.isString }?.intOrNull?.takeIf { it > 0 }
        } catch (e: CancellationException) {
            throw e
        } catch (_: Exception) {
            null
        }
    }
}

/** LoginApprove.tsx's lines (and cantDoCodes.ts for the hourly cap). */
object LoginApproveCopy {
    const val KICKER = "New login"
    fun askTitle(label: String) = "Someone is logging in on $label. Is this you?"
    const val FACT_DEVICE = "Device"
    const val FACT_TIME = "Time"
    const val FACT_WHERE = "Where"
    const val WHERE = "Not shown. X2F doesn't log IP addresses, so we can't show where."
    const val NUMBERS = "If it's you, tap the number shown on the new device"
    const val ONE_DEVICE = "One device at a time is on, so letting them in logs this device out."
    const val AT_LIMIT = "You're logged in on the most devices allowed. Next you'll choose one to log out."
    const val YES = "Yes, let them in"
    const val BLOCK = "No, block it"
    fun countdown(left: String) = "If you do nothing, the request ends in $left and they stay out."
    const val CHOOSE_TITLE = "Choose a device to log out"
    fun chooseKicker(label: String) = "New login · $label"
    fun chooseBody(max: Int?, label: String) = (if (max != null) "You can be logged in on $max devices at once. " else "") +
        "To let $label in, one of these has to be logged out."
    const val CHOOSE_LABEL = "Device to log out"
    const val THIS_DEVICE = "This device · active now"
    const val LOG_OUT_YES = "Log it out and let them in"
    fun approvedTitle(label: String) = "$label is logged in"
    const val SELF_OUT_ONE_DEVICE = "This device is now logged out, because One device at a time is on."
    const val SELF_OUT_CHOSEN = "You chose this device, so it is now logged out."
    fun otherOut(label: String) = "$label has been logged out."
    const val DEVICES_LINE = "You can see your devices and log any of them out in Devices."
    const val DEVICES = "Devices"
    const val OK = "OK"
    const val DONE = "Done"
    const val WRONG_TITLE = "Wrong number, so we blocked it"
    const val BLOCKED_TITLE = "Login blocked"
    const val WRONG_BODY =
        "The number you tapped didn't match the one on the new device, so that login was blocked to be safe. If it was you, start again on the new device. Nobody else is affected."
    fun blockedBody(label: String) = "$label was not let in. It can't log in, and nothing else changes: you and your team stay logged in."
    const val CHANGE_TITLE = "Change your login method"
    const val CHANGE_BODY = "If you didn't try to log in, someone else may have your login details. Change how you log in now so they can't try again."
    const val CHANGE = "Change login method"
    const val NOT_NOW = "Not now"
    const val ENDED_TITLE = "This request has ended"
    const val ENDED_BODY = "Nobody was let in."
    const val SEND_FAILED = "Could not send your answer. Try again."
    const val CANT_DO_TITLE = "This login can't be let in"
    const val TOO_MANY_APPROVALS =
        "Your account has asked for too many login approvals in the last hour. Wait a while, then log in again, or use a backup."
}

/** lastActive.ts: "Active now", "Last active 25 min ago", "Last active 2 h ago", "Last active 3 days ago". */
fun lastActive(iso: String, now: Long = System.currentTimeMillis()): String {
    val at = isoMs(iso) ?: return "Active now"
    val min = (now - at) / 60_000
    if (min < 1) return "Active now"
    if (min < 60) return "Last active $min min ago"
    val h = min / 60
    if (h < 48) return "Last active $h h ago"
    return "Last active ${h / 24} days ago"
}

/** Countdown.tsx `remainingParts(ms, 'clock')` as text: "4 min 12 s", "12 s", "1 h 5 min". */
fun remainingClock(ms: Long): String {
    val s = (maxOf(0L, ms) + 999) / 1000
    if (s >= 3600) {
        val m = s / 60
        val h = m / 60
        return if (m % 60 == 0L) "$h h" else "$h h ${m % 60} min"
    }
    val m = s / 60
    return if (m == 0L) "${s % 60} s" else "$m min ${s % 60} s"
}

/** LoginApprove.tsx `Stage`. */
sealed interface ApproveStage {
    data object Ask : ApproveStage
    data class Choose(val sessions: List<ApprovalSession>, val max: Int?) : ApproveStage
    data class Approved(val out: ApprovalSession?) : ApproveStage
    data class Blocked(val wrong: Boolean) : ApproveStage
    data object Ended : ApproveStage
}

data class LoginApproveState(
    val stage: ApproveStage = ApproveStage.Ask,
    val pick: Int? = null,
    val out: String? = null,
    val busy: Boolean = false,
    val error: String? = null,
    /** A refusal for CantDoThat (the hourly cap): its sentence. */
    val cantDo: String? = null,
    val leftMs: Long = 0,
)

/**
 * One approval's sheet (LoginApprove.tsx). Every answer is a tap: [approve], [confirmLogOut] or [block]; each sends at
 * most one decision at a time, and only while the approval is open by this device's clock.
 */
class LoginApproveModel(
    val approval: LoginApproval,
    private val api: LoginApproveApi,
    private val scope: CoroutineScope,
    private val now: () -> Long = System::currentTimeMillis,
) {
    private val _state = MutableStateFlow(LoginApproveState(leftMs = approval.expiresAtMs - now()))
    val state: StateFlow<LoginApproveState> = _state.asStateFlow()

    private val open: Boolean get() = _state.value.stage.let { it == ApproveStage.Ask || it is ApproveStage.Choose }

    /** The 1-second countdown: the request ends at `expiresAt` (nothing was let in). */
    fun tick() {
        if (!open) return
        val left = approval.expiresAtMs - now()
        _state.update { it.copy(leftMs = left) }
        if (left <= 0) _state.update { it.copy(stage = ApproveStage.Ended) }
    }

    /** A number tile: only one this approval offered. */
    fun pick(n: Int) {
        if (!open || n !in approval.choices) return
        _state.update { it.copy(pick = n) }
    }

    /** A device card in the chooser: only one the server listed. */
    fun chooseOut(id: String) {
        val st = _state.value.stage as? ApproveStage.Choose ?: return
        if (st.sessions.none { it.id == id }) return
        _state.update { it.copy(out = id) }
    }

    /** "Yes, let them in": the picked number. */
    fun approve() {
        val s = _state.value
        val pick = s.pick?.takeIf { it in approval.choices } ?: return
        if (s.stage != ApproveStage.Ask) return
        send(ApprovalAnswer.Choice(pick))
    }

    /** "Log it out and let them in": the picked number and the chosen device. */
    fun confirmLogOut() {
        val s = _state.value
        val st = s.stage as? ApproveStage.Choose ?: return
        val pick = s.pick?.takeIf { it in approval.choices } ?: return
        val out = s.out?.takeIf { id -> st.sessions.any { it.id == id } } ?: return
        send(ApprovalAnswer.Choice(pick, out))
    }

    /** "No, block it". */
    fun block() = send(ApprovalAnswer.Block)

    /** The sheet left the screen: a decision in flight is dropped here (the server still records it). */
    fun close() = scope.cancel()

    /** The cap's CantDoThat was closed. */
    fun closeCantDo() = _state.update { it.copy(cantDo = null) }

    /** Approved, and this device's own session was ended (One device at a time, or it chose itself). */
    val loggedThisDeviceOut: Boolean
        get() = (_state.value.stage as? ApproveStage.Approved)?.let { approval.oneDevice || it.out?.current == true } == true

    private fun send(answer: ApprovalAnswer) {
        val s = _state.value
        if (s.busy || !open) return
        if (approval.expiresAtMs - now() <= 0) {
            _state.update { it.copy(stage = ApproveStage.Ended, leftMs = 0) }
            return
        }
        _state.update { it.copy(busy = true, error = null) }
        scope.launch {
            try {
                val outcome = api.decide(approval.id, answer)
                _state.update { st ->
                    if (outcome == OUTCOME_APPROVED && answer is ApprovalAnswer.Choice) {
                        val out = (st.stage as? ApproveStage.Choose)?.sessions?.firstOrNull { it.id == answer.logOut }
                        st.copy(stage = ApproveStage.Approved(out), busy = false)
                    } else if (outcome == OUTCOME_BLOCKED) {
                        st.copy(stage = ApproveStage.Blocked(wrong = answer != ApprovalAnswer.Block), busy = false)
                    } else {
                        // `approved` for a block is no answer this screen can stand behind.
                        st.copy(busy = false, error = LoginApproveCopy.SEND_FAILED)
                    }
                }
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                refused(e)
            }
        }
    }

    private suspend fun refused(e: Exception) {
        val api = e as? X2fApiException
        when {
            api?.error?.code == "too-many-devices" -> {
                val sessions = parseApprovalSessions(api.body?.raw)
                if (sessions == null) {
                    _state.update { it.copy(busy = false, error = LoginApproveCopy.SEND_FAILED) }
                    return
                }
                _state.update { it.copy(stage = ApproveStage.Choose(sessions, null), out = null, busy = false) }
                val max = this.api.maxDevices()
                _state.update { st -> (st.stage as? ApproveStage.Choose)?.let { st.copy(stage = it.copy(max = max)) } ?: st }
            }
            api?.status == 429 && (api.body?.reason as? JsonPrimitive)?.content == "approvals" ->
                _state.update { it.copy(busy = false, cantDo = LoginApproveCopy.TOO_MANY_APPROVALS) }
            api?.error?.code == "approval-ended" -> _state.update { it.copy(busy = false, stage = ApproveStage.Ended) }
            else -> _state.update { it.copy(busy = false, error = LoginApproveCopy.SEND_FAILED) }
        }
    }
}

/**
 * LoginApprove.tsx `useLoginApprovals`: the open approvals for this trader session, loaded on [refresh] (on start, on
 * each live `login-approval` event, and when the app comes back). [current] is the newest one not closed here; closing
 * one without an answer leaves it to expire.
 */
class LoginApprovalsModel(private val api: LoginApproveApi, private val scope: CoroutineScope) {
    private val list = MutableStateFlow<List<LoginApproval>>(emptyList())
    private val dismissed = MutableStateFlow<Set<String>>(emptySet())
    private val _current = MutableStateFlow<LoginApproval?>(null)
    val current: StateFlow<LoginApproval?> = _current.asStateFlow()

    fun refresh() {
        scope.launch {
            try {
                list.value = api.list()
                update()
            } catch (e: CancellationException) {
                throw e
            } catch (_: Exception) {
                // Kept as it was: the next event or return tries again.
            }
        }
    }

    /** The sheet of [id] was closed (answered or not): it does not come back in this session. */
    fun dismiss(id: String) {
        dismissed.update { it + id }
        update()
    }

    private fun update() {
        val d = dismissed.value
        _current.value = list.value.firstOrNull { it.id !in d }
    }

    fun close() = scope.cancel()
}
