package com.x2f.demo.core.state

import com.x2f.demo.core.network.TradeViewDto
import com.x2f.demo.core.network.X2fApiEndpoints
import com.x2f.demo.core.network.X2fApiException
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.delay

/*
 * Chat preparation (regtest e2e gap 5; web apps/web/src/chat/prepare.ts and escrow/runtime.ts `prepareChat`).
 *
 * The moderation service attests a trade chat only once BOTH traders registered a chat identity for it, and a device
 * used to register one only on its first chat read, i.e. when its trader opened the chat. So neither side could send
 * before the other had opened the chat. The escrow run now asks for it once its trade identity is registered: it opens
 * the trade's chat (`POST /v1/trades/:code/chat`, as the room does) and runs the identity step of a chat read alone
 * ([ApiLiveChatSessionSource.prepare]). No new key or format: the identity, its proof and its registration are exactly
 * the first read's. Only while the trade is open: each try reads the trade view first and asks nothing for a released,
 * refunded, cancelled or lapsed trade, or one the API answers 404 or 410 for.
 */

/** What [ApiLiveChatSessionSource.prepare] did (web engine.ts `prepare`). */
object ChatPrepared {
    const val REGISTERED = "registered"

    /** Another device of the account holds the role: nothing was made. */
    const val OTHER_DEVICE = "other-device"
}

private val PASSING = setOf(401, 408, 429)

/** Web prepare.ts `isFinal`: a 4xx other than 401, 408 and 429 (no such chat, a block, a purge, a chat the trade cannot have). */
fun isFinalChatRefusal(e: Throwable): Boolean = e is X2fApiException && e.status in 400..499 && e.status !in PASSING

/**
 * Web prepare.ts `tradeChatPreparer`: returns when done or nothing is left to do (registered, another device holds the
 * role, or a final refusal); throws for anything that may pass (no answer, 5xx, 401, 408, 429, a broken local record), so
 * the run tries again.
 */
fun tradeChatPreparer(openTradeChat: suspend (String) -> String, prepare: suspend (String) -> String): suspend (String) -> Unit = { code ->
    try {
        prepare(openTradeChat(code))
    } catch (e: CancellationException) {
        throw e
    } catch (e: Exception) {
        if (!isFinalChatRefusal(e)) throw e
    }
}

/** The production preparer: the app's API and the graph's one chat codec (its one lock, its 410 erase). */
fun X2fApiEndpoints.tradeChatPreparer(codec: LiveTradeChatCodec): suspend (String) -> Unit =
    tradeChatPreparer(openTradeChat = { code -> chat.forTrade(code).chat }, prepare = { c -> codec.prepare(c) })

/** Web runtime.ts `CHAT_CLOSED`. */
private val CHAT_CLOSED = setOf("released", "refunded", "cancelled", "lapsed")

/**
 * Web runtime.ts `prepareChat`: asks [ask] for [code], again every [pollMs] while it throws, until it is done or the run
 * [stopped]. Returns true only when it asked and the run still runs (the run then marks `chatPrepared`); false when there
 * was nothing to do (a closed trade, a 404 or 410) or the run stopped.
 */
suspend fun prepareTradeChat(
    code: String,
    readTrade: suspend (String) -> TradeViewDto,
    ask: suspend (String) -> Unit,
    pollMs: Long,
    stopped: () -> Boolean,
): Boolean {
    while (!stopped()) {
        try {
            if (readTrade(code).state in CHAT_CLOSED) return false
            ask(code)
            return !stopped()
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            if (e is X2fApiException && (e.status == 404 || e.status == 410)) return false
            delay(pollMs)
        }
    }
    return false
}
