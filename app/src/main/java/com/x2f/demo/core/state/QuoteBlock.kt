package com.x2f.demo.core.state

import com.x2f.demo.core.network.X2fApiException

/*
 * "Block <name>" on the quote (apps/web/src/screens/settings/BlockAction.tsx, blockCopy.ts, Plan 3 Task 37):
 * asks once, then blocks; an optional private note is saved after the block lands (if only the note fails,
 * the block stands). Once the poster is blocked this offer is gone for the person: Trade stays off
 * (Quote.tsx `blockedPoster` in `canTrade`; the take would 404).
 */

/** BlockAction.tsx `State`. */
sealed interface BlockUi {
    data object Idle : BlockUi
    data object Asking : BlockUi
    data object Busy : BlockUi
    data class Done(val noteFailed: Boolean) : BlockUi

    /** The API refused the block (400 yourself, 404 a closed account): cantDoCodes.ts CANNOT_BLOCK. */
    data object Refused : BlockUi

    /** Network or server failure: blockCopy.ts `failed`. */
    data object Failed : BlockUi
}

/** BlockAction.tsx: a refusal is a 400 or 404; anything else is a failure. */
fun blockRefused(e: Throwable): Boolean = e is X2fApiException && (e.status == 400 || e.status == 404)

/** blockApi.ts BLOCK_NOTE_MAX. */
const val BLOCK_NOTE_MAX = 500

/** blockCopy.ts `BLOCK_COPY`, the parts the quote shows (COPY-UNSIGNED on the web). */
object BlockCopy {
    fun action(name: String) = "Block $name"
    fun confirmTitle(name: String) = "Block $name?"
    fun confirmLead(name: String) = "Once blocked, while they're signed in, $name can't:"
    val cant = listOf("see or take your offers", "message you or nudge you", "see when you're online")
    const val SILENT = "They won't be told you blocked them."
    const val OPEN_TRADES = "Open trades with them aren't affected. They finish normally."
    const val LATER = "You can unblock them any time in Settings, Blocked users."
    const val NOTE_LABEL = "Note (only you see it)"
    const val NOTE_PLACEHOLDER = "Optional: why you blocked them"
    const val NOTE_FAILED = "The note wasn't saved. Add it in Blocked users."
    const val CANCEL = "Cancel"
    fun done(name: String) =
        "You blocked $name. While signed in, they can't see or take your offers, message you, or see when you're online."
    fun failed(name: String) = "Could not block $name. Try again."

    /** cantDoCodes.ts CANNOT_BLOCK. */
    const val CANNOT_BLOCK = "That trader cannot be blocked."

    /** blockCopy.ts `manage`: the done line's link to Settings, Blocked users (BlockAction.tsx BLOCKED_PATH). */
    const val MANAGE = "Blocked users"
}

/** Quote.tsx: Block is offered to a signed-in trader whose own Trade Tag is known and is not the poster's. */
fun blockOffered(signedIn: Boolean, myTradeTag: String?, posterTag: String?): Boolean =
    signedIn && myTradeTag != null && posterTag != null && myTradeTag != posterTag
