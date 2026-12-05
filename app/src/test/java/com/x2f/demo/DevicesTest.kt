package com.x2f.demo

import com.x2f.demo.core.network.AccountMeDto
import com.x2f.demo.core.network.DeviceSettingsDto
import com.x2f.demo.core.network.SessionEntryDto
import com.x2f.demo.core.network.TeamSizeDto
import com.x2f.demo.core.network.X2fApiEndpoints
import com.x2f.demo.core.network.X2fApiError
import com.x2f.demo.core.network.X2fApiException
import com.x2f.demo.core.network.X2fSite
import com.x2f.demo.core.state.DeviceKind
import com.x2f.demo.core.state.DevicesApi
import com.x2f.demo.core.state.DevicesAsk
import com.x2f.demo.core.state.DevicesCopy
import com.x2f.demo.core.state.DevicesState
import com.x2f.demo.core.state.DevicesViewModel
import com.x2f.demo.core.state.deviceInitials
import com.x2f.demo.core.state.deviceKind
import com.x2f.demo.core.state.devicesAskText
import com.x2f.demo.core.state.devicesViewOf
import com.x2f.demo.core.state.lastActive
import io.ktor.client.engine.mock.MockEngine
import io.ktor.client.engine.mock.respond
import io.ktor.http.HttpHeaders
import io.ktor.http.HttpStatusCode
import io.ktor.http.headersOf
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.util.Collections

/** Devices.tsx and devicesCopy.ts, ported (Devices.kt, AccountSessionsApi.kt). */
class DevicesTest {
    @get:org.junit.Rule
    val timeout: org.junit.rules.Timeout = org.junit.rules.Timeout.seconds(30)

    private fun s(id: String, label: String, current: Boolean = false, member: String? = null, seen: String = "2026-12-05T10:00:00Z") =
        SessionEntryDto(id, label, "full", "2026-12-01T00:00:00Z", seen, current, member)

    private fun apiError(status: Int, error: X2fApiError) = X2fApiException(status, error, null, "GET", "/v1/account/sessions")

    private class FakeApi : DevicesApi {
        val calls: MutableList<String> = Collections.synchronizedList(mutableListOf())
        var list: MutableList<SessionEntryDto> = mutableListOf()
        var settings: DeviceSettingsDto? = DeviceSettingsDto(oneDevice = false, maxDevices = 3)
        var me = AccountMeDto(tradeTag = "me", accountType = "trader")
        var team: TeamSizeDto? = null
        /** Thrown by the next call of the named kind ("list", "end", "settings", "me", "team"), once. */
        val failNext = mutableMapOf<String, Exception>()
        var renewed = 0
        var renewOk = true

        private fun maybeFail(kind: String) {
            failNext.remove(kind)?.let { throw it }
        }

        override suspend fun sessions(): List<SessionEntryDto> {
            calls += "list"
            maybeFail("list")
            return list.toList()
        }

        override suspend fun end(id: String) {
            calls += "end $id"
            maybeFail("end")
            list.removeAll { it.id == id }
        }

        override suspend fun settings(): DeviceSettingsDto {
            calls += "settings"
            maybeFail("settings")
            return settings ?: throw X2fApiException(403, X2fApiError.OwnerOnly, null, "GET", "/v1/account/security/devices")
        }

        override suspend fun me(): AccountMeDto {
            calls += "me"
            maybeFail("me")
            return me
        }

        override suspend fun teamSize(): TeamSizeDto {
            calls += "team"
            maybeFail("team")
            return team ?: throw X2fApiException(403, X2fApiError.OwnerOnly, null, "GET", "/v1/team")
        }

        override suspend fun renewSessionProof(): Boolean {
            renewed++
            return renewOk
        }
    }

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Unconfined)

    private fun vm(api: FakeApi, signedIn: Boolean = true, cleared: MutableList<String> = mutableListOf()) =
        DevicesViewModel(api, signedIn, { cleared += "logout" }, scope)

    // ------------------------------------------------------------------------ the routes

    @Test
    fun endpoints_callTheWebsRoutes() = runBlocking {
        val requests = Collections.synchronizedList(mutableListOf<String>())
        val api = X2fApiEndpoints(
            trader = X2fSite(baseUrlProvider = { "https://x2f.example" }),
            engine = MockEngine { req ->
                requests += "${req.method.value} ${req.url.encodedPath}"
                val (status, text) = when ("${req.method.value} ${req.url.encodedPath}") {
                    "GET /v1/account/sessions" ->
                        HttpStatusCode.OK to """[{"id":"s1","deviceLabel":"Firefox on Linux","level":"full","createdAt":"a","lastSeenAt":"b","current":true},{"id":"s2","deviceLabel":"Pixel","level":"full","createdAt":"a","lastSeenAt":"b","current":false,"member":"desk_ana","extra":1}]"""
                    "DELETE /v1/account/sessions/s%2F2" -> HttpStatusCode.NoContent to ""
                    "GET /v1/account/security/devices" -> HttpStatusCode.OK to """{"oneDevice":true,"maxDevices":5}"""
                    "GET /v1/team" -> HttpStatusCode.OK to """{"members":[{"name":"a"},{"name":"b"}],"max":3}"""
                    else -> HttpStatusCode.NotFound to """{"error":"not-found"}"""
                }
                respond(text, status, headersOf(HttpHeaders.ContentType, "application/json"))
            },
        )
        val list = api.sessions.list()
        assertEquals(listOf(s("s1", "Firefox on Linux", current = true).copy(createdAt = "a", lastSeenAt = "b"), s("s2", "Pixel", member = "desk_ana").copy(createdAt = "a", lastSeenAt = "b")), list)
        api.sessions.end("s/2")
        assertEquals(DeviceSettingsDto(true, 5), api.sessions.settings())
        assertEquals(TeamSizeDto(2, 3), api.sessions.teamSize())
        assertEquals(
            listOf("GET /v1/account/sessions", "DELETE /v1/account/sessions/s%2F2", "GET /v1/account/security/devices", "GET /v1/team"),
            requests.toList(),
        )
        api.close()
    }

    // ------------------------------------------------------------------------ helpers

    @Test
    fun helpers_matchDevicesCopyAndLastActive() {
        assertEquals("DA", deviceInitials("desk_ana"))
        assertEquals("BA", deviceInitials("Basil"))
        assertEquals("ÉL", deviceInitials("élan lune"))
        assertEquals(DeviceKind.PHONE, deviceKind("Chrome on Android"))
        assertEquals(DeviceKind.PHONE, deviceKind("Safari on iPhone"))
        assertEquals(DeviceKind.COMPUTER, deviceKind("Firefox on Linux"))
        val now = java.time.Instant.parse("2026-12-05T12:00:00Z").toEpochMilli()
        assertEquals("Active now", lastActive("2026-12-05T11:59:30Z", now))
        assertEquals("Last active 25 min ago", lastActive("2026-12-05T11:35:00Z", now))
        assertEquals("Last active 59 min ago", lastActive("2026-12-05T11:00:01Z", now))
        assertEquals("Last active 1 h ago", lastActive("2026-12-05T11:00:00Z", now))
        assertEquals("Last active 47 h ago", lastActive("2026-12-03T13:00:00Z", now))
        assertEquals("Last active 2 days ago", lastActive("2026-12-03T12:00:00Z", now))
        assertEquals("Active now", lastActive("not a date", now))
        assertEquals("Active now", lastActive("2026-12-06T00:00:00Z", now))
    }

    @Test
    fun theCountTheMeterNoteAndTheTeamCardFollowDevicesTsx() {
        val mine = listOf(s("a", "This", current = true), s("b", "Other"))
        fun view(sessions: List<SessionEntryDto>, settings: DeviceSettingsDto?, vendor: Boolean = false, team: TeamSizeDto? = null) =
            devicesViewOf(DevicesState(sessions = sessions, settings = settings, vendor = vendor, teamReply = team))

        val two = view(mine, DeviceSettingsDto(false, 3))
        assertEquals(2, two.used)
        assertEquals(3, two.max)
        assertEquals("2 of 3 devices logged in", two.countLine)
        assertEquals(DevicesCopy.ONE_MORE, two.meterNote)
        assertEquals(listOf("b"), two.others.map { it.id })
        assertEquals(DevicesCopy.more(3), view(mine.take(0), DeviceSettingsDto(false, 3)).meterNote)
        assertEquals(DevicesCopy.AT_LIMIT, view(mine, DeviceSettingsDto(false, 2)).meterNote)
        // One device at a time: the limit is 1, and over it the count says so.
        val one = view(mine, DeviceSettingsDto(true, 3))
        assertEquals(1, one.max)
        assertTrue(one.over)
        assertEquals("2 logged in · your limit is 1", one.countLine)
        assertEquals(DevicesCopy.OVER, one.meterNote)
        assertNull(view(mine.take(1), DeviceSettingsDto(true, 3)).meterNote)
        // No settings (staff, owner): no count panel at all.
        assertNull(view(mine, null).countLine)
        assertNull(view(mine, null).max)
        // A team member's session counts toward the limit, is not "mine", and "Log out all other devices" leaves it.
        val withMember = view(mine + s("m", "Pixel", member = "desk_ana"), DeviceSettingsDto(false, 3))
        assertEquals(3, withMember.used)
        assertEquals(listOf("m"), withMember.team.map { it.id })
        assertEquals(listOf("b"), withMember.others.map { it.id })
        assertTrue(withMember.showTeam)
        // The team card: only a vendor's team reply counts.
        assertFalse(view(mine, null, vendor = false, team = TeamSizeDto(0, 3)).showTeam)
        val empty = view(mine, null, vendor = true, team = TeamSizeDto(0, 3))
        assertTrue(empty.showTeam && empty.teamEmpty && !empty.teamAllOut && !empty.showEndTeam)
        val allOut = view(mine, null, vendor = true, team = TeamSizeDto(2, 3))
        assertTrue(allOut.showTeam && !allOut.teamEmpty && allOut.teamAllOut && allOut.showEndTeam)
    }

    @Test
    fun theSheetsWordsFollowTheAsk() {
        val one = devicesAskText(DevicesAsk.One(s("b", "Firefox on Linux")))
        assertEquals("Log out Firefox on Linux?", one.title)
        assertEquals(DevicesCopy.ASK_ONE_TEXT, one.text)
        val member = devicesAskText(DevicesAsk.One(s("m", "Pixel", member = "desk_ana")))
        assertEquals("Log out desk_ana?", member.title)
        assertEquals("desk_ana's session on Pixel ends right away.", member.text)
        val all = devicesAskText(DevicesAsk.All(listOf("b", "c"), listOf("Pixel", "Mac")))
        assertEquals("Log out 2 other devices?", all.title)
        assertEquals("Pixel and Mac are logged out right away. Only this device stays logged in.", all.text)
        assertEquals("Log out 1 other device?", devicesAskText(DevicesAsk.All(listOf("b"), listOf("Pixel"))).title)
        assertEquals("Pixel is logged out right away. Only this device stays logged in.", devicesAskText(DevicesAsk.All(listOf("b"), listOf("Pixel"))).text)
        val team = devicesAskText(DevicesAsk.Team(listOf("m")))
        assertEquals(DevicesCopy.ASK_TEAM_CANCEL, team.cancel)
        assertEquals(DevicesCopy.LOG_OUT_TEAM, team.confirm)
    }

    // ------------------------------------------------------------------------ the view model

    @Test
    fun signedOut_readsNothing() {
        val api = FakeApi()
        vm(api, signedIn = false)
        assertEquals(emptyList<String>(), api.calls.toList())
    }

    @Test
    fun theLoadReadsTheListTheSettingsMeAndTheTeam() {
        val api = FakeApi().apply {
            list = mutableListOf(s("a", "This", current = true), s("b", "Other"))
            me = AccountMeDto(tradeTag = "me", accountType = "vendor")
            team = TeamSizeDto(1, 3)
        }
        val v = vm(api)
        val st = v.state.value
        assertEquals(listOf("a", "b"), st.sessions?.map { it.id })
        assertEquals(DeviceSettingsDto(false, 3), st.settings)
        assertTrue(st.vendor)
        assertEquals(TeamSizeDto(1, 3), st.teamReply)
        assertFalse(st.member)
        assertNull(st.error)
    }

    @Test
    fun aFailedListSaysSoAndTryAgainReadsItAgain() {
        val api = FakeApi().apply {
            list = mutableListOf(s("a", "This", current = true))
            failNext["list"] = apiError(500, X2fApiError.from(com.x2f.demo.core.network.ApiErrorBody(error = "internal"), null))
        }
        val v = vm(api)
        assertEquals(DevicesCopy.LOAD_FAILED, v.state.value.error)
        v.load()
        assertNull(v.state.value.error)
        assertEquals(listOf("a"), v.state.value.sessions?.map { it.id })
    }

    @Test
    fun aTeamMembersSessionGetsTheOwnerOnlyLine() {
        val api = FakeApi().apply { me = AccountMeDto(tradeTag = "me", member = kotlinx.serialization.json.JsonPrimitive("desk_ana")) }
        assertTrue(vm(api).state.value.member)
    }

    @Test
    fun logOutAllOtherDevices_endsMyOtherDevicesOnlyThenReadsTheListAgain() {
        val api = FakeApi().apply {
            list = mutableListOf(s("a", "This", current = true), s("b", "Pixel"), s("c", "Mac"), s("m", "Tablet", member = "desk_ana"))
        }
        val cleared = mutableListOf<String>()
        val v = vm(api, cleared = cleared)
        api.calls.clear()
        v.askAll()
        assertEquals(DevicesAsk.All(listOf("b", "c"), listOf("Pixel", "Mac")), v.state.value.ask)
        v.confirmAsk()
        assertEquals(listOf("end b", "end c", "list"), api.calls.toList())
        assertEquals(DevicesCopy.DONE_ALL, v.state.value.note)
        assertEquals(listOf("a", "m"), v.state.value.sessions?.map { it.id })
        assertNull(v.state.value.ask)
        assertFalse(v.state.value.busy)
        assertEquals(emptyList<String>(), cleared)
    }

    @Test
    fun logOutOne_andATeamMember_sayWhoWasLoggedOut() {
        val api = FakeApi().apply {
            list = mutableListOf(s("a", "This", current = true), s("b", "Pixel"), s("m", "Tablet", member = "desk_ana"))
        }
        val v = vm(api)
        v.askOne(api.list[1])
        v.confirmAsk()
        assertEquals("Pixel was logged out.", v.state.value.note)
        v.askOne(api.list.first { it.id == "m" })
        v.confirmAsk()
        assertEquals("desk_ana was logged out of Tablet.", v.state.value.note)
        assertEquals(listOf("a"), v.state.value.sessions?.map { it.id })
    }

    @Test
    fun logOutAllTeamMembers_endsOnlyMembersSessions() {
        val api = FakeApi().apply {
            list = mutableListOf(s("a", "This", current = true), s("b", "Pixel"), s("m", "Tablet", member = "desk_ana"), s("n", "Mac", member = "basil"))
        }
        val v = vm(api)
        api.calls.clear()
        v.askTeam()
        assertEquals(DevicesAsk.Team(listOf("m", "n")), v.state.value.ask)
        v.confirmAsk()
        assertEquals(listOf("end m", "end n", "list"), api.calls.toList())
        assertEquals(DevicesCopy.DONE_TEAM, v.state.value.note)
    }

    @Test
    fun aRefusedLogOutSaysWhyAndReadsTheListAgain() {
        val api = FakeApi().apply {
            list = mutableListOf(s("a", "This", current = true), s("b", "Pixel"), s("c", "Mac"))
            failNext["end"] = X2fApiException(404, X2fApiError.from(com.x2f.demo.core.network.ApiErrorBody(error = "not-found"), null), null, "DELETE", "/x")
        }
        val v = vm(api)
        api.calls.clear()
        v.askAll()
        v.confirmAsk()
        // The first refusal stops the run (as the web's for…await): the second device is not tried.
        assertEquals(listOf("end b", "list"), api.calls.toList())
        assertEquals(DevicesCopy.END_FAILED, v.state.value.error)
        assertNull(v.state.value.note)
        assertFalse(v.state.value.busy)
    }

    @Test
    fun aWaitIsWordedAsTheWebWordsIt() {
        val api = FakeApi().apply {
            list = mutableListOf(s("a", "This", current = true), s("b", "Pixel"))
            failNext["end"] = X2fApiException(
                429,
                X2fApiError.from(com.x2f.demo.core.network.ApiErrorBody(error = "slow-down"), null),
                com.x2f.demo.core.network.ApiErrorBody(error = "slow-down", retryAfterSeconds = 120),
                "DELETE",
                "/x",
            )
        }
        val v = vm(api)
        v.askOne(api.list[1])
        v.confirmAsk()
        assertEquals("Too many tries. Try again in 2 minutes.", v.state.value.error)
    }

    @Test
    fun thisDevicesSessionEndedElsewhere_clearsTheLocalSessionOnceLikeLogOut() {
        val api = FakeApi().apply {
            failNext["list"] = apiError(401, X2fApiError.NotAuthenticated)
            failNext["settings"] = apiError(401, X2fApiError.NotAuthenticated)
            failNext["me"] = apiError(401, X2fApiError.NotAuthenticated)
        }
        val cleared = mutableListOf<String>()
        val v = vm(api, cleared = cleared)
        assertEquals(listOf("logout"), cleared)
        assertTrue(v.state.value.signedOut)
        // Not a load failure: the screen asks to log in instead.
        assertNull(v.state.value.error)
        api.calls.clear()
        v.load()
        assertEquals("nothing is read once signed out", emptyList<String>(), api.calls.toList())
    }

    @Test
    fun aLogOutAnsweredNotAuthenticated_clearsTheLocalSession() {
        val api = FakeApi().apply { list = mutableListOf(s("a", "This", current = true), s("b", "Pixel")) }
        val cleared = mutableListOf<String>()
        val v = vm(api, cleared = cleared)
        api.failNext["end"] = apiError(401, X2fApiError.NotAuthenticated)
        v.askOne(api.list[1])
        v.confirmAsk()
        assertEquals(listOf("logout"), cleared)
        assertTrue(v.state.value.signedOut)
        assertNull(v.state.value.error)
    }

    @Test
    fun loggingOutThisDevicesOwnSession_clearsTheLocalSessionAndStops() {
        val api = FakeApi().apply { list = mutableListOf(s("a", "This", current = true), s("b", "Pixel")) }
        val cleared = mutableListOf<String>()
        val v = vm(api, cleared = cleared)
        api.calls.clear()
        // The screen offers no Log out on this device (as the web); the VM still clears the session if it is ended.
        v.askOne(api.list[0])
        v.confirmAsk()
        assertEquals(listOf("end a"), api.calls.toList())
        assertEquals(listOf("logout"), cleared)
        assertTrue(v.state.value.signedOut)
        assertFalse(v.state.value.busy)
    }

    @Test
    fun aSessionProofRefusalIsRenewedOnceThenRetried() {
        val api = FakeApi().apply {
            list = mutableListOf(s("a", "This", current = true))
            failNext["list"] = apiError(401, X2fApiError.SessionProofRequired)
        }
        val cleared = mutableListOf<String>()
        val v = vm(api, cleared = cleared)
        assertEquals(1, api.renewed)
        assertEquals(listOf("a"), v.state.value.sessions?.map { it.id })
        assertEquals(emptyList<String>(), cleared)
        // A renewal that fails: the read fails, and it is not taken for a logged-out session.
        api.renewOk = false
        api.failNext["list"] = apiError(401, X2fApiError.SessionProofRequired)
        v.load()
        assertEquals(DevicesCopy.LOAD_FAILED, v.state.value.error)
        assertEquals(emptyList<String>(), cleared)
    }

    @Test
    fun nothingIsAskedWhileBusyOrWithNothingToEnd() {
        val api = FakeApi().apply { list = mutableListOf(s("a", "This", current = true)) }
        val v = vm(api)
        v.askAll()
        assertNull("no other device", v.state.value.ask)
        v.askTeam()
        assertNull("no team session", v.state.value.ask)
        v.confirmAsk()
        assertNull(v.state.value.note)
    }
}
