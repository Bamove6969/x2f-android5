package com.x2f.demo.core.network

import io.ktor.http.HttpMethod
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.intOrNull

/*
 * Devices and sessions (web screens/settings/Devices.tsx over packages/auth-client/src/api.ts):
 * - `GET /v1/account/sessions` and `DELETE /v1/account/sessions/:id`: apps/api/src/routes/account.ts (the list is
 *   the account's live sessions, a team member's among them; the delete ends any one of them, 204, 404 `not-found`).
 * - `GET /v1/account/security/devices`: the device limit and "One device at a time" (403 for staff and owner accounts).
 * - `GET /v1/team`: the team's size, read only for its length and `max` (Devices.tsx `getTeam`).
 */

/** auth-client `SessionEntry` (Task 11): one signed-in device. */
@Serializable
data class SessionEntryDto(
    val id: String,
    val deviceLabel: String,
    val level: String = "full",
    val createdAt: String = "",
    val lastSeenAt: String = "",
    val current: Boolean = false,
    /** Plan 2 Task 18: the team member's name for a member's session, else null (optional on older builds). */
    val member: String? = null,
)

/** auth-client `DeviceSettings` (Task 16): the device limit and "One device at a time". */
@Serializable
data class DeviceSettingsDto(val oneDevice: Boolean, val maxDevices: Int)

/** Devices.tsx `teamReply`: how many members the team has and how many it may have. */
data class TeamSizeDto(val members: Int, val max: Int)

class AccountSessionsApi internal constructor(private val t: X2fTransport) {
    /** `GET /v1/account/sessions` (auth-client `listSessions`). */
    suspend fun list(): List<SessionEntryDto> =
        t.get(listOf("v1", "account", "sessions"), kotlinx.serialization.builtins.ListSerializer(SessionEntryDto.serializer()))

    /** `DELETE /v1/account/sessions/:id` (auth-client `endSession`): 204. */
    suspend fun end(id: String) = t.sendUnit(HttpMethod.Delete, listOf("v1", "account", "sessions", id))

    /** `GET /v1/account/security/devices` (auth-client `getDeviceSettings`). */
    suspend fun settings(): DeviceSettingsDto = t.get(listOf("v1", "account", "security", "devices"), DeviceSettingsDto.serializer())

    /** `GET /v1/team` (auth-client `getTeam`): only `members.length` and `max` are read; anything else fails the read. */
    suspend fun teamSize(): TeamSizeDto {
        val raw = t.get(listOf("v1", "team"), JsonElement.serializer()) as? JsonObject ?: throw IllegalArgumentException("team: not an object")
        val members = raw["members"] as? JsonArray ?: throw IllegalArgumentException("team: no members")
        val max = (raw["max"] as? JsonPrimitive)?.takeIf { !it.isString }?.intOrNull ?: throw IllegalArgumentException("team: no max")
        return TeamSizeDto(members.size, max)
    }
}
