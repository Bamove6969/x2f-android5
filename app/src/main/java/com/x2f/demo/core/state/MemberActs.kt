package com.x2f.demo.core.state

import com.x2f.demo.core.network.AccountMeDto
import com.x2f.demo.core.network.TradeEventRequest
import com.x2f.demo.core.network.TradeViewDto
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.booleanOrNull

/*
 * A team member's actions in the account's trades: a port of web apps/web/src/screens/trade/memberActs.ts and
 * session/member.ts (owner Jess, 26 Nov 2026). Each act is a separate box the lead grants, read from
 * `GET /v1/team/me`:
 *  - `trades-fund`: fund the escrow when the account sells;
 *  - `trades-release`: release the coins when the account sells;
 *  - `trades-upload-proof`: upload the payment proof when the account buys;
 *  - `trades-mark-paid`: "I've paid" when the account buys.
 * Each also needs the account's escrow keys on the member's device ("Hold trade keys", [MEMBER_KEYS_BOX]). If a
 * box is missing, that action is not shown at all.
 */

/** web memberKey.ts `MEMBER_KEYS_BOX`: the box that makes a member a reader of the account's trade keys. */
const val MEMBER_KEYS_BOX = "trades-escrow-keys"

/** web memberActs.ts `MEMBER_ACT_BOXES`. */
object MemberActBoxes {
    const val FUND = "trades-fund"
    const val RELEASE = "trades-release"
    const val UPLOAD_PROOF = "trades-upload-proof"
    const val MARK_PAID = "trades-mark-paid"
}

/** web `MemberActs`: what the member's boxes allow; [keys] is "Hold trade keys". */
data class MemberActs(
    val fund: Boolean = false,
    val release: Boolean = false,
    val uploadProof: Boolean = false,
    val markPaid: Boolean = false,
    val keys: Boolean = false,
) {
    companion object {
        /** web `NO_ACTS`. */
        val NONE = MemberActs()
    }
}

/** web `actsOf`: the acts the boxes allow. Without "Hold trade keys" there are none: every one needs the escrow here. */
fun actsOf(boxes: Collection<String>): MemberActs {
    if (MEMBER_KEYS_BOX !in boxes) return MemberActs.NONE
    return MemberActs(
        fund = MemberActBoxes.FUND in boxes,
        release = MemberActBoxes.RELEASE in boxes,
        uploadProof = MemberActBoxes.UPLOAD_PROOF in boxes,
        markPaid = MemberActBoxes.MARK_PAID in boxes,
        keys = true,
    )
}

/**
 * web `boxesOf`: the boxes in a `GET /v1/team/me` answer (any group), read defensively. A box marked not ready
 * (`ready: false`) is left out, and anything that is not the expected shape gives no box.
 */
fun boxesOf(raw: JsonElement?): List<String> {
    val groups = (raw as? JsonObject)?.get("groups") as? JsonArray ?: return emptyList()
    val out = mutableListOf<String>()
    for (g in groups) {
        val boxes = (g as? JsonObject)?.get("boxes") as? JsonArray ?: continue
        for (b in boxes) {
            val r = b as? JsonObject ?: continue
            val id = (r["id"] as? JsonPrimitive)?.takeIf { it.isString }?.content ?: continue
            if ((r["ready"] as? JsonPrimitive)?.takeIf { !it.isString }?.booleanOrNull == false) continue
            out += id
        }
    }
    return out
}

/** web `MemberStep`. */
enum class MemberStep { FUND, RELEASE, PAY }

/**
 * web `memberStep`: the step of this trade that a member's boxes let them take on this device, or null (the member
 * room's plain view). The seller funds in setup, funding and securing, and releases in `paid` and in a release's
 * `settling`. The buyer pays in securing, secured and paid, with I've paid or the proof upload.
 */
fun memberStep(role: String, state: String, settling: String?, acts: MemberActs): MemberStep? {
    if (!acts.keys) return null
    if (role == "seller") {
        if (acts.fund && (state == "setup" || state == "funding" || state == "securing")) return MemberStep.FUND
        if (acts.release && (state == "paid" || (state == "settling" && settling == "release"))) return MemberStep.RELEASE
        return null
    }
    if ((acts.markPaid || acts.uploadProof) && (state == "securing" || state == "secured" || state == "paid")) return MemberStep.PAY
    return null
}

/** web session/member.ts `TeamMemberSession`. */
data class TeamMemberSession(val name: String, val roles: List<String>)

/**
 * web `memberOf`: the team member a signed-in session belongs to, or null for the account owner. `GET
 * /v1/account/me` sends `member` (`{ name, roles }`) for a member's session and null for the owner's. As on the web,
 * a `member` that is not an object (or array) is no member.
 */
fun memberOf(me: AccountMeDto): TeamMemberSession? {
    // web `typeof m !== 'object'`: an array is an object there too (a member with no name and no roles).
    if (me.member is JsonArray) return TeamMemberSession("", emptyList())
    val m = me.member as? JsonObject ?: return null
    val name = (m["name"] as? JsonPrimitive)?.takeIf { it.isString }?.content ?: ""
    val roles = (m["roles"] as? JsonArray)?.mapNotNull { (it as? JsonPrimitive)?.takeIf { p -> p.isString }?.content }.orEmpty()
    return TeamMemberSession(name, roles)
}

// ── slice 4: the member's steps ──────────────────────────────────────────────

/** web memberActs.ts `TradeConfirmAction`: the confirm a member's `fund-started` / `release-started` spends. */
sealed interface TradeConfirmAction : ConfirmAction {
    val tradeCode: String

    override fun json(): JsonObject = JsonObject(mapOf("kind" to JsonPrimitive(kind), "tradeCode" to JsonPrimitive(tradeCode)))

    /** confirmAction.ts `{ kind: 'fund-trade', tradeCode }`. */
    data class FundTrade(override val tradeCode: String) : TradeConfirmAction {
        override val kind = "fund-trade"
    }

    /** confirmAction.ts `{ kind: 'release-trade', tradeCode }`. */
    data class ReleaseTrade(override val tradeCode: String) : TradeConfirmAction {
        override val kind = "release-trade"
    }
}

/** confirmAction.ts `describeAction`, the trade kinds (COPY-UNSIGNED there). */
fun describeTradeConfirm(a: TradeConfirmAction): String = when (a) {
    is TradeConfirmAction.FundTrade -> "fund the escrow on trade ${a.tradeCode}"
    is TradeConfirmAction.ReleaseTrade -> "release the coins on trade ${a.tradeCode}"
}

/** `POST /v1/trades/:code/events` (a seam: tests pass a fake). */
fun interface TradeEventCall {
    suspend fun post(code: String, event: TradeEventRequest): TradeViewDto
}

/**
 * web memberActs.ts `confirmedEvent`: [type] (`fund-started` or `release-started`) sent once without a token; on
 * the API's 403 `confirm-required` for [action]'s kind, [prove] (the member's own passkey, security key or PGP key)
 * earns the token and the event goes again with it ([withConfirm]: never a loop, never another action's proof).
 */
suspend fun confirmedEvent(
    call: TradeEventCall,
    code: String,
    action: TradeConfirmAction,
    type: String,
    prove: suspend (TradeConfirmAction) -> String,
): TradeViewDto {
    require(type == "fund-started" || type == "release-started") { "not a confirmed event" }
    return withConfirm(action, { token -> call.post(code, TradeEventRequest(type = type, confirmToken = token)) }, prove)
}

/** web memberCopy.ts `MEMBER_ROOM_COPY`, the parts the Android step room shows (COPY-UNSIGNED there). */
object MemberRoomCopy {
    const val KEYS_TITLE = "Trade keys on this device"
    const val KEYS_ABOUT = "To act on this trade, load the account's trade keys on this device. Unlock them with your own passkey, security key or PGP key."
    const val KEYS_CHECKING = "Checking this device…"

    /**
     * Android only (COPY-UNSIGNED): the web's load (MemberKeys' Unlocker over keySync.ts) is not in the app yet, so
     * the card says where it can be done instead of offering a button that cannot work.
     */
    const val KEYS_NOT_ON_ANDROID = "Loading the trade keys isn't in the Android app yet. Load them in X2F on the web, or ask the account owner to do this step."

    /**
     * Android only (COPY-UNSIGNED): this device holds the trade's keys, but the member's escrow step (web
     * MemberEscrowRoom: the fund gate, the release, I've paid) does not run in the Android app yet.
     */
    const val STEP_NOT_ON_ANDROID = "Taking this step isn't in the Android app yet. Take it in X2F on the web, or ask the account owner to do it."
}

/** web MemberKeys.tsx `useDeviceHolds`: whether this device's escrow store holds the trade. */
enum class MemberHeld { CHECKING, YES, NO }
