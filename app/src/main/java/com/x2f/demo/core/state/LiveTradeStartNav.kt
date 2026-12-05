package com.x2f.demo.core.state

import com.x2f.demo.model.DemoRoute
import kotlinx.serialization.json.JsonObject

/*
 * Navigation around the live trade start ([LiveTradeStartViewModel], LiveTradeStartScreen), as the web
 * moves between the quote and the trade room. Web, read-only reference:
 *
 *  - apps/web/src/App.tsx: the quote lives at `/buy|sell/:methodId/:offerId` (OffersRoute → Quote) and
 *    the room at `/trade/:code` (TradeRoom), both behind the front door (BehindTheDoor: a signed-in,
 *    set-up trader). There is no page in between: the take runs on the quote.
 *  - apps/web/src/screens/quote/useTake.tsx: Trade signed out → `/setup?returnTo=<the quote>`; a 401
 *    from the take → the same; a refused take stays on the quote (a moved price re-quotes); a locked
 *    take is stored (storeConfirmed) and the room opens with `navigate('/trade/:code')` (a push: back
 *    from the room is the quote).
 *  - apps/web/src/api/client.ts `api()`: 403 `terms-required` → `/terms`, 403 `banned` → `/account/banned`,
 *    409 `no-wallet` → `/wallets?add=1`, each from any call, the take's included.
 *  - apps/api/src/banState.ts `siteBanAllows`: a site-banned account's take is refused 403 `banned` (the
 *    gate allows nothing that starts anything new); the Terms gate answers 403 `terms-required`.
 *
 * Android shows the steps after the take (record, trade-view check, hand-off) on [DemoRoute.LIVE_TRADE_START]
 * instead of inside the room, then hands over to the room exactly where the web opens it.
 */

/** What Trade on a quote does. */
sealed interface LiveTradeStartEntry {
    /** Demo mode: the fixture trade and the demo Fund Escrow screen (unchanged). */
    data object DemoEscrow : LiveTradeStartEntry

    /** Live, no trader session: log in first (web: `/setup?returnTo=<quote>`); nothing is taken. */
    data object LogIn : LiveTradeStartEntry

    /** Live and signed in, but the quote on screen cannot name a take (no live quote on Android yet): no button. */
    data object NoLiveQuote : LiveTradeStartEntry

    /** Live, signed in, a takeable quote: open [DemoRoute.LIVE_TRADE_START] and send the take for [quote]. */
    data class Open(val quote: TakeQuote) : LiveTradeStartEntry
}

/**
 * Trade on a quote: demo mode keeps the demo trade. A quote that names no take has no Trade at all
 * (NoLiveQuote, the "isn't available" banner), signed in or not, since signing in could not make it
 * takeable. On a takeable quote, the web's order (useTake.tsx `take`): signed out goes to log in before
 * anything is sent; signed in opens the start. The ban and Terms gates are the server's (siteBanAllows,
 * terms-required): the take's refusal is routed by [liveTradeStartRedirectOf].
 */
fun liveTradeStartEntryOf(liveMode: Boolean, signedIn: Boolean, quote: TakeQuote?): LiveTradeStartEntry = when {
    !liveMode -> LiveTradeStartEntry.DemoEscrow
    quote == null -> LiveTradeStartEntry.NoLiveQuote
    !signedIn -> LiveTradeStartEntry.LogIn
    else -> LiveTradeStartEntry.Open(quote)
}

/** Where the web sends the person when the take is refused for who they are (not for the quote). */
enum class LiveTradeStartRedirect {
    /** 401: the session ended (useTake.tsx → `/setup?returnTo`). */
    LogIn,

    /** 403 `terms-required` (client.ts → `/terms`). */
    Terms,

    /** 403 `banned`: the site ban (siteBanAllows) refused the take (client.ts → `/account/banned`). */
    Banned,

    /** 409 `no-wallet` (client.ts → `/wallets?add=1`). */
    AddWallet,
}

/** The web's redirect for [state], or null when the refusal stays on screen (a moved quote, any other refusal). */
fun liveTradeStartRedirectOf(state: LiveTradeStartState): LiveTradeStartRedirect? = when {
    state == LiveTradeStartState.SignedOut -> LiveTradeStartRedirect.LogIn
    state is LiveTradeStartState.Refused -> when (state.errorCode) {
        "terms-required" -> LiveTradeStartRedirect.Terms
        "banned" -> LiveTradeStartRedirect.Banned
        "no-wallet" -> LiveTradeStartRedirect.AddWallet
        else -> null
    }
    else -> null
}

/**
 * The Android screen for [redirect] in live mode, or null when Android has no live screen for it yet:
 * Add a wallet is Your wallets in add mode (MainActivity sets it, as `/wallets?add=1`); Terms and the ban
 * notice are demo-fixture screens, so a live refusal stays on the start
 * screen (its code shown) instead of sending the person to sample data.
 */
fun liveRouteOf(redirect: LiveTradeStartRedirect): DemoRoute? = when (redirect) {
    LiveTradeStartRedirect.LogIn -> DemoRoute.LOGIN
    LiveTradeStartRedirect.AddWallet -> DemoRoute.WALLETS
    LiveTradeStartRedirect.Terms, LiveTradeStartRedirect.Banned -> null
}

/** What back (or the header's back) does on the start screen. */
enum class LiveTradeStartBack {
    /** No trade exists: back to the quote it came from (the web's quote, where Trade can be tapped again). */
    ToQuote,

    /** The take is in flight: back is held, so no second take can start before the answer is known. */
    Hold,

    /**
     * The flow holds a trade that is not handed to the room yet: back goes to My Trades (where the trade
     * is listed), not to the quote. Once handed off the start screen is gone; back from the room is the
     * quote, as the web's push, and a Trade there is a new take ([LiveTradeGraph.openTradeStart] keeps a
     * flow that is still busy, so a fast tap cannot send a second take for it).
     */
    ToMyTrades,
}

/** Back on the start screen in [state]. */
fun liveTradeStartBackOf(state: LiveTradeStartState): LiveTradeStartBack = when (state) {
    LiveTradeStartState.Taking -> LiveTradeStartBack.Hold
    is LiveTradeStartState.Recording, is LiveTradeStartState.StoreFailed,
    is LiveTradeStartState.CheckingTrade, is LiveTradeStartState.TradeUnreadable,
    is LiveTradeStartState.DealMismatch, is LiveTradeStartState.HandingOff,
    is LiveTradeStartState.EscrowFailed, is LiveTradeStartState.Started -> LiveTradeStartBack.ToMyTrades
    LiveTradeStartState.Ready, is LiveTradeStartState.Unavailable, is LiveTradeStartState.Invalid,
    LiveTradeStartState.SignedOut, is LiveTradeStartState.QuoteMoved, is LiveTradeStartState.Refused,
    is LiveTradeStartState.NotRecorded -> LiveTradeStartBack.ToQuote
}

/** The trade code to hand to the room once setup completed, else null (only [LiveTradeStartState.Started]). */
fun liveTradeStartHandoffOf(state: LiveTradeStartState): String? =
    (state as? LiveTradeStartState.Started)?.summary?.code

/**
 * The back stack once the start hands over to the room: the start screen is replaced by
 * [DemoRoute.TRADE_ROOM], so back from the room is the quote, as the web's push from the quote to
 * `/trade/:code`. Only while the start screen is on top: when the person has gone elsewhere (the bottom
 * bar, the directory) the stack is left as it is (null), and the trade is only selected for the room.
 */
fun backStackAfterHandoff(stack: List<DemoRoute>): List<DemoRoute>? =
    if (stack.lastOrNull() == DemoRoute.LIVE_TRADE_START) stack.dropLast(1) + DemoRoute.TRADE_ROOM else null

/**
 * The back stack once the start redirects to [target] ([liveRouteOf]): the start screen is replaced by
 * it, so back from there is the quote, as the web's `returnTo=<the quote>`.
 */
fun backStackAfterRedirect(stack: List<DemoRoute>, target: DemoRoute): List<DemoRoute> {
    val base = if (stack.lastOrNull() == DemoRoute.LIVE_TRADE_START) stack.dropLast(1) else stack
    return if (base.lastOrNull() == target) base else base + target
}

/** What [DemoRoute.LIVE_TRADE_START] renders. */
enum class LiveTradeStartPane {
    /** Live mode with a start flow: [LiveTradeStartViewModel]'s screen. */
    Flow,

    /** Demo mode, or no start flow open (the screen directory, a stale back stack): nothing is taken from here. */
    NoFlow,
}

fun liveTradeStartPaneOf(liveMode: Boolean, hasFlow: Boolean): LiveTradeStartPane =
    if (liveMode && hasFlow) LiveTradeStartPane.Flow else LiveTradeStartPane.NoFlow

/** Which live offers the list shows: [adSide] `sell` (the person buys XMR) or `buy`, one currency, one method. */
data class LiveOffersQuery(val adSide: String = "sell", val currency: String = "USD", val methodId: String? = null)

/** The live quote open now: [offerId] from [adSide] ads, taken with [methodId] in [currency] (web `/buy|sell/:methodId/:offerId?currency`). */
data class LiveQuoteTarget(val adSide: String, val methodId: String, val currency: String, val offerId: String)

/** The quote the start screen goes back to: a moved price, lien or owed fee re-reads before a fresh tap (useTake.tsx). */
fun requoteCodeOf(state: LiveTradeStartState): String? = when (state) {
    is LiveTradeStartState.QuoteMoved -> state.errorCode
    is LiveTradeStartState.Refused -> state.errorCode
    else -> null
}

/** The refused take's fields for the quote's words ([LiveTradeStartState.Refused.extra]), else none. */
fun refusalExtraOf(state: LiveTradeStartState): JsonObject = (state as? LiveTradeStartState.Refused)?.extra ?: JsonObject(emptyMap())

/**
 * The start goes back to the quote by itself (useTake.tsx: a refused take stays on the quote, which shows why:
 * CantDoThat for a rule, the rate-first sheet, a moved price inline) when the take was refused or the quote
 * moved and no live screen takes the person elsewhere ([liveTradeStartRedirectOf] with [liveRouteOf]).
 */
fun liveTradeStartReturnsToQuote(state: LiveTradeStartState): Boolean =
    (state is LiveTradeStartState.Refused || state is LiveTradeStartState.QuoteMoved) &&
        liveTradeStartRedirectOf(state)?.let(::liveRouteOf) == null

/**
 * The live quote's target is kept while [DemoRoute.LIVE_QUOTE] is in [stack] (so back to the quote, or a
 * recreation, finds it), and cleared once the quote has left the stack (back from it, the bottom bar, a root).
 */
fun liveQuoteTargetKept(stack: List<DemoRoute>): Boolean = DemoRoute.LIVE_QUOTE in stack

/**
 * The live quote's view model runs (its price and site loops) only while the quote or the trade start it
 * opened is on top: the start needs it for takeRefused. Anywhere else (the room after a hand-off, My Trades,
 * demo mode) it is closed, and made again from the target and the saved draft on the way back.
 */
fun liveQuoteActive(stack: List<DemoRoute>, liveMode: Boolean): Boolean =
    liveMode && liveQuoteTargetKept(stack) && stack.lastOrNull().let { it == DemoRoute.LIVE_QUOTE || it == DemoRoute.LIVE_TRADE_START }

/**
 * The back stack once a live sign-in or sign-up finishes (web setup's `returnTo`): back to the live quote the
 * person left to log in, when one is in [stack] (everything above it, the onboarding screens, goes), so its
 * pending take resumes there; else Browse, as before.
 */
fun backStackAfterSignIn(stack: List<DemoRoute>): List<DemoRoute> {
    val i = stack.lastIndexOf(DemoRoute.LIVE_QUOTE)
    return if (i >= 0) stack.subList(0, i + 1).toList() else listOf(DemoRoute.BROWSE)
}
