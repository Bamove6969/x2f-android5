package com.x2f.demo.core.state

import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import com.x2f.demo.core.network.AccountMeDto
import com.x2f.demo.core.network.DeviceSettingsDto
import com.x2f.demo.core.network.SessionEntryDto
import com.x2f.demo.core.network.SessionProofResult
import com.x2f.demo.core.network.TeamSizeDto
import com.x2f.demo.core.network.X2fApiEndpoints
import com.x2f.demo.core.network.X2fApiError
import com.x2f.demo.core.network.X2fApiException
import com.x2f.demo.core.security.DeviceSessionProofSigner
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import java.time.Instant
import java.time.OffsetDateTime

/*
 * Settings, Devices and sessions, live (web apps/web/src/screens/settings/Devices.tsx and devicesCopy.ts, Task 30,
 * Plan 2 Tasks 16 and 18): the count against the limit with a meter, my devices with Log out (asked first),
 * "Log out all other devices" (my own devices only), team members' sessions in their own card with "Log out all team
 * members", the "One device at a time" switch and how a new device gets in. The current device is marked and has no
 * Log out here (that is the Log out button elsewhere), as on the web.
 *
 * Not ported here: the switch's confirm-it's-you (the web's `prove`): this app has no general confirm sheet yet, so the
 * switch shows its state and is disabled, which is what Devices.tsx renders without `prove`. The session length
 * field ("Stay logged in for") is gap row 10's (SessionLength), and the two links to Team are left out while Team is
 * demo-only on Android.
 */

// ------------------------------------------------------------------------------------------------ copy

/** Devices.tsx `C` and devicesCopy.ts (COPY-UNSIGNED there too). */
object DevicesCopy {
    const val TITLE = "Devices and sessions"
    const val BACK = "Back to settings"
    const val DEVICES_TITLE = "Devices"
    const val AT_LIMIT = "You're at the limit. To let a new device in, you'll pick one to log out."
    const val ONE_MORE = "One more device can log in."
    fun overCount(used: Int, max: Int) = "$used logged in · your limit is $max"
    fun count(used: Int, max: Int) = "$used of $max devices logged in"
    const val OVER = "Log one out to keep going."
    fun more(n: Int) = "$n more devices can log in."
    const val MINE_TITLE = "Your devices"
    const val THIS_DEVICE = "This device"
    const val ACTIVE_NOW = "Active now"
    const val LOG_OUT = "Log out"
    fun logOutLabel(name: String) = "Log out $name"
    const val LOG_OUT_ALL = "Log out all other devices"
    const val TEAM_TITLE = "Team members logged in"
    const val TEAM_NOT_YOURS = "These are your team members' logins, not yours."
    const val TEAM_EMPTY_TITLE = "No team members yet"
    fun teamEmpty(max: Int) = "Add up to $max people to help with your trades. You choose what each one can do."
    const val TEAM_ALL_OUT = "No team members are logged in."
    const val TEAM_MEMBER = "Team member"
    fun teamLogOutLabel(member: String, device: String) = "Log out $member on $device"
    const val LOG_OUT_TEAM = "Log out all team members"
    const val TEAM_ALL_COVERS = "\"Log out all other devices\" covers only your own devices. Use \"Log out all team members\" for your team."
    const val OPTIONS_TITLE = "Options"
    const val ONE_DEVICE = "One device at a time"
    const val ONE_DEVICE_HINT = "When on, approving a new device logs out the one you were using."
    const val HOW_TITLE = "How a new device gets in"
    const val HOW_APPROVE_TITLE = "Approve it on a logged-in device"
    const val HOW_APPROVE = "Your other devices ask \"Is this you?\". Tap the 2-digit number the new device shows. Say no and the login is blocked."
    const val NO_IP = "X2F doesn't log IP addresses, so devices are named only by browser and system."
    const val LOAD_FAILED = "Could not load your devices."
    const val END_FAILED = "Could not log that device out. Try again."

    fun askOneTitle(name: String) = "Log out $name?"
    const val ASK_ONE_TEXT = "It's logged out right away. To use it again, approve it from a device you're still logged in on."
    fun askMemberTitle(member: String) = "Log out $member?"
    fun askMemberText(member: String, device: String) = "$member's session on $device ends right away."
    fun askAllTitle(n: Int) = if (n == 1) "Log out 1 other device?" else "Log out $n other devices?"
    fun askAllText(names: List<String>) = "${names.joinToString(" and ")} ${if (names.size == 1) "is" else "are"} logged out right away. Only this device stays logged in."
    const val ASK_TEAM_TITLE = "Log out all team members?"
    const val ASK_TEAM_TEXT = "Every team member is logged out right away."
    const val ASK_TEAM_CANCEL = "Keep them logged in"
    const val ASK_CANCEL = "Cancel"

    fun doneOne(name: String) = "$name was logged out."
    fun doneMember(member: String, device: String) = "$member was logged out of $device."
    const val DONE_ALL = "All other devices were logged out."
    const val DONE_TEAM = "All team members were logged out."

    /** OwnerOnly.tsx: cantDoCodes.ts `teamCantDoText('owner-only')`, for a team member's session. */
    const val OWNER_ONLY = "Only the account owner can do this. Team members work on offers or trades, as their roles allow."

    /** This app's own line (the web's route needs a session): the screen signed out. */
    const val SIGNED_OUT = "Log in to see the devices logged in to your account."
}

/** devicesCopy.ts `initials`: "DA" for desk_ana, "BA" for Basil. */
fun deviceInitials(name: String): String {
    val parts = name.split(Regex("[^\\p{L}\\p{N}]+")).filter { it.isNotEmpty() }
    val s = if (parts.size >= 2) "${parts[0][0]}${parts[1][0]}" else (parts.firstOrNull() ?: name).take(2)
    return s.uppercase()
}

/** devicesCopy.ts `deviceKind`: the board's phone or computer icon, from the coarse browser-and-system label. */
enum class DeviceKind { PHONE, COMPUTER }

private val PHONE_LABEL = Regex("android|iphone|ipad|ios|mobile|phone|pixel", RegexOption.IGNORE_CASE)

fun deviceKind(label: String): DeviceKind = if (PHONE_LABEL.containsMatchIn(label)) DeviceKind.PHONE else DeviceKind.COMPUTER

private fun parseMs(iso: String): Long? =
    runCatching { Instant.parse(iso).toEpochMilli() }.getOrNull() ?: runCatching { OffsetDateTime.parse(iso).toInstant().toEpochMilli() }.getOrNull()

/** ui/lastActive.ts `lastActive`: "Last active 25 min ago", "… 2 h ago", "… 3 days ago"; under a minute "Active now". */
fun lastActive(iso: String, nowMs: Long): String {
    val at = parseMs(iso) ?: return DevicesCopy.ACTIVE_NOW
    val min = Math.floorDiv(nowMs - at, 60_000L)
    if (min < 1) return DevicesCopy.ACTIVE_NOW
    if (min < 60) return "Last active $min min ago"
    val h = min / 60
    if (h < 48) return "Last active $h h ago"
    return "Last active ${h / 24} days ago"
}

/** Devices.tsx `memberOfSession`: the member's name of a member's session, else null. */
fun memberOfSession(s: SessionEntryDto): String? = s.member?.takeIf { it.isNotEmpty() }

// ------------------------------------------------------------------------------------------------ view

/** Devices.tsx `Ask`: the log-out the sheet asks about. */
sealed interface DevicesAsk {
    data class One(val s: SessionEntryDto) : DevicesAsk
    data class All(val ids: List<String>, val names: List<String>) : DevicesAsk
    data class Team(val ids: List<String>) : DevicesAsk
}

/** The sheet's words for [a] (Devices.tsx `askTitle` / `askText` / `askConfirm` / `askCancel`). */
data class DevicesAskText(val title: String, val text: String, val confirm: String, val cancel: String)

fun devicesAskText(a: DevicesAsk): DevicesAskText = when (a) {
    is DevicesAsk.All -> DevicesAskText(DevicesCopy.askAllTitle(a.ids.size), DevicesCopy.askAllText(a.names), DevicesCopy.LOG_OUT_ALL, DevicesCopy.ASK_CANCEL)
    is DevicesAsk.Team -> DevicesAskText(DevicesCopy.ASK_TEAM_TITLE, DevicesCopy.ASK_TEAM_TEXT, DevicesCopy.LOG_OUT_TEAM, DevicesCopy.ASK_TEAM_CANCEL)
    is DevicesAsk.One -> {
        val m = memberOfSession(a.s)
        if (m != null) {
            DevicesAskText(DevicesCopy.askMemberTitle(m), DevicesCopy.askMemberText(m, a.s.deviceLabel), DevicesCopy.LOG_OUT, DevicesCopy.ASK_CANCEL)
        } else {
            DevicesAskText(DevicesCopy.askOneTitle(a.s.deviceLabel), DevicesCopy.ASK_ONE_TEXT, DevicesCopy.LOG_OUT, DevicesCopy.ASK_CANCEL)
        }
    }
}

data class DevicesState(
    /** Null until the list is read. */
    val sessions: List<SessionEntryDto>? = null,
    /** Null for staff and owner accounts (403) and until read: the screen then shows the list only. */
    val settings: DeviceSettingsDto? = null,
    val busy: Boolean = false,
    val error: String? = null,
    val note: String? = null,
    val ask: DevicesAsk? = null,
    /** GET /v1/team's size, or null (refused, or not answered). */
    val teamReply: TeamSizeDto? = null,
    /** me() says the account is a vendor (only a vendor has a team). */
    val vendor: Boolean = false,
    /** me() says this session is a team member's (OwnerOnly: the owner-only refusal instead of the screen). */
    val member: Boolean = false,
    /** This device's own session ended (a 401, or its own Log out): the local session was cleared. */
    val signedOut: Boolean = false,
) {
    override fun toString(): String = "DevicesState(sessions=${sessions?.size}, busy=$busy, error=${error != null}, ask=${ask != null}, signedOut=$signedOut)"
}

/** What the screen draws from [DevicesState] (Devices.tsx's derived values). */
data class DevicesView(
    val used: Int,
    val mine: List<SessionEntryDto>,
    val team: List<SessionEntryDto>,
    val others: List<SessionEntryDto>,
    /** The limit, or null without settings (no count panel). */
    val max: Int?,
    val over: Boolean,
    val countLine: String?,
    val meterNote: String?,
    val showTeam: Boolean,
    val teamEmpty: Boolean,
    val teamAllOut: Boolean,
    val showEndTeam: Boolean,
    val teamSize: TeamSizeDto?,
)

fun devicesViewOf(s: DevicesState): DevicesView {
    val list = s.sessions.orEmpty()
    val used = list.count { it.level == "full" }
    val mine = list.filter { memberOfSession(it) == null }
    val team = list.filter { memberOfSession(it) != null }
    // "Log out all other devices" covers only your own devices (owner, 2 Nov, Devices board).
    val others = mine.filter { !it.current }
    val settings = s.settings
    val max = if (settings == null) null else if (settings.oneDevice) 1 else settings.maxDevices
    val over = max != null && used > max
    val meterNote = when {
        over -> DevicesCopy.OVER
        max == null || settings?.oneDevice == true -> null
        used >= max -> DevicesCopy.AT_LIMIT
        max - used == 1 -> DevicesCopy.ONE_MORE
        else -> DevicesCopy.more(max - used)
    }
    val teamSize = if (s.vendor) s.teamReply else null
    val countLine = if (max != null && s.sessions != null) (if (over) DevicesCopy.overCount(used, max) else DevicesCopy.count(used, max)) else null
    return DevicesView(
        used = used,
        mine = mine,
        team = team,
        others = others,
        max = max,
        over = over,
        countLine = countLine,
        meterNote = meterNote,
        showTeam = team.isNotEmpty() || teamSize != null,
        teamEmpty = team.isEmpty() && teamSize != null && teamSize.members == 0,
        teamAllOut = team.isEmpty() && teamSize != null && teamSize.members > 0,
        showEndTeam = !(teamSize != null && teamSize.members == 0 && team.isEmpty()),
        teamSize = teamSize,
    )
}

// ------------------------------------------------------------------------------------------------ calls

/** What the screen calls (a fake in tests; [asDevicesApi] in the app). */
interface DevicesApi {
    suspend fun sessions(): List<SessionEntryDto>
    suspend fun end(id: String)
    suspend fun settings(): DeviceSettingsDto
    suspend fun me(): AccountMeDto
    suspend fun teamSize(): TeamSizeDto

    /** Answers a 401 `session-proof-required` (as AddWalletApi): true when the bound cookie was renewed. */
    suspend fun renewSessionProof(): Boolean
}

fun X2fApiEndpoints.asDevicesApi(signer: DeviceSessionProofSigner?): DevicesApi {
    val e = this
    return object : DevicesApi {
        override suspend fun sessions() = e.sessions.list()
        override suspend fun end(id: String) = e.sessions.end(id)
        override suspend fun settings() = e.sessions.settings()
        override suspend fun me() = e.account.me()
        override suspend fun teamSize() = e.sessions.teamSize()
        override suspend fun renewSessionProof(): Boolean = signer != null && e.sessionProof.renew(signer::sign) is SessionProofResult.Renewed
    }
}

/** A 401 `not-authenticated`: this device's own session is over (ended from another device, or expired). */
fun isSessionGone(e: Throwable): Boolean = e is X2fApiException && e.status == 401 && e.error == X2fApiError.NotAuthenticated

// ------------------------------------------------------------------------------------------------ view model

/**
 * Devices.tsx as a state holder. [signedIn] false: nothing is read (the screen asks to log in). [clearLocalSession]
 * is the app's own Log out (LiveAuthViewModel `logout`: `POST /v1/logout` and the logged-out state): it runs once,
 * when this device's session is found ended (any call's 401 `not-authenticated`) or this device's own session is
 * logged out from here, so the phone never keeps acting on a session that is gone. The VM owns [scope] when one is
 * passed (tests); else viewModelScope.
 */
class DevicesViewModel(
    private val api: DevicesApi,
    private val signedIn: Boolean,
    private val clearLocalSession: () -> Unit,
    scope: CoroutineScope? = null,
) : ViewModel() {
    private val scope: CoroutineScope = scope ?: viewModelScope
    private val _state = MutableStateFlow(DevicesState())
    val state: StateFlow<DevicesState> = _state.asStateFlow()

    init {
        load()
    }

    /** Devices.tsx's first effect (also the retry after a failed list): the list, the settings, me() and the team. */
    fun load() {
        if (!signedIn || _state.value.signedOut) return
        _state.update { if (it.error == DevicesCopy.LOAD_FAILED) it.copy(error = null) else it }
        scope.launch {
            try {
                refresh()
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                if (!gone(e)) _state.update { it.copy(error = DevicesCopy.LOAD_FAILED) }
            }
        }
        // Staff and owner accounts have no device setting (403): the screen then shows the list only.
        scope.launch {
            quiet { api.settings() }?.let { d -> _state.update { it.copy(settings = d) } }
        }
        scope.launch {
            quiet { api.me() }?.let { m -> _state.update { it.copy(vendor = m.accountType == "vendor", member = !m.isOwner) } }
        }
        scope.launch {
            quiet { api.teamSize() }?.let { t -> _state.update { it.copy(teamReply = t) } }
        }
    }

    /** [block] with one session-proof renewal on a 401 `session-proof-required` (as AddWalletViewModel). */
    private suspend fun <T> withProof(block: suspend () -> T): T = try {
        block()
    } catch (e: X2fApiException) {
        if (!isSessionProofRequired(e) || !api.renewSessionProof()) throw e
        block()
    }

    /** A read whose failure leaves its part of the screen out; a 401 `not-authenticated` still signs out. */
    private suspend fun <T> quiet(block: suspend () -> T): T? = try {
        withProof(block)
    } catch (e: CancellationException) {
        throw e
    } catch (e: Exception) {
        gone(e)
        null
    }

    /** True for a 401 `not-authenticated`: this device's session is over, so the local session is cleared. */
    private fun gone(e: Throwable): Boolean {
        if (!isSessionGone(e)) return false
        signOutHere()
        return true
    }

    private fun signOutHere() {
        var first = false
        _state.update {
            first = !it.signedOut
            it.copy(signedOut = true, ask = null)
        }
        if (first) clearLocalSession()
    }

    private suspend fun refresh() {
        val list = withProof { api.sessions() }
        _state.update { it.copy(sessions = list) }
    }

    /** A row's Log out (asked first). */
    fun askOne(s: SessionEntryDto) {
        if (_state.value.busy) return
        _state.update { it.copy(ask = DevicesAsk.One(s)) }
    }

    /** "Log out all other devices": my own devices but this one (asked first). */
    fun askAll() {
        val st = _state.value
        if (st.busy) return
        val others = devicesViewOf(st).others
        if (others.isEmpty()) return
        _state.update { it.copy(ask = DevicesAsk.All(others.map { o -> o.id }, others.map { o -> o.deviceLabel })) }
    }

    /** "Log out all team members" (asked first). */
    fun askTeam() {
        val st = _state.value
        if (st.busy) return
        val team = devicesViewOf(st).team
        if (team.isEmpty()) return
        _state.update { it.copy(ask = DevicesAsk.Team(team.map { t -> t.id })) }
    }

    fun cancelAsk() = _state.update { it.copy(ask = null) }

    /** The sheet's confirm (Devices.tsx `confirmAsk`). */
    fun confirmAsk() {
        val a = _state.value.ask ?: return
        _state.update { it.copy(ask = null) }
        when (a) {
            is DevicesAsk.All -> end(a.ids, DevicesCopy.DONE_ALL)
            is DevicesAsk.Team -> end(a.ids, DevicesCopy.DONE_TEAM)
            is DevicesAsk.One -> {
                val m = memberOfSession(a.s)
                end(listOf(a.s.id), if (m != null) DevicesCopy.doneMember(m, a.s.deviceLabel) else DevicesCopy.doneOne(a.s.deviceLabel))
            }
        }
    }

    /** Devices.tsx `end`: one DELETE after another, then the list again; a refusal says why and reads the list again. */
    private fun end(ids: List<String>, done: String) {
        if (_state.value.busy || _state.value.signedOut) return
        val current = _state.value.sessions.orEmpty().filter { it.current }.map { it.id }.toSet()
        _state.update { it.copy(busy = true, error = null, note = null) }
        scope.launch {
            try {
                for (id in ids) {
                    withProof { api.end(id) }
                    // This device's own session: it is over, so the local session goes as on Log out.
                    if (id in current) {
                        signOutHere()
                        return@launch
                    }
                }
                _state.update { it.copy(note = done) }
                refresh()
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                if (gone(e)) return@launch
                _state.update { it.copy(error = refusalText(e, DevicesCopy.END_FAILED)) }
                try {
                    refresh()
                } catch (c: CancellationException) {
                    throw c
                } catch (r: Exception) {
                    gone(r)
                }
            } finally {
                _state.update { it.copy(busy = false) }
            }
        }
    }

    /** Stops every read and write in flight (the screen left): its scope is cancelled. */
    fun close() {
        scope.cancel()
    }

    override fun onCleared() {
        close()
        super.onCleared()
    }
}
