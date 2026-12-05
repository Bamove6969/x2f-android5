package com.x2f.demo.core.state

import com.x2f.demo.model.DemoRoute
import com.x2f.demo.model.DemoSection

/*
 * Live API mode must never render demo escrow data. The demo escrow screens show fixture trades with a
 * hard-coded, real-looking Monero deposit address (DemoFixtures.initialTrade.escrowAddress) behind
 * "SEND EXACT AMOUNT" and a copy button: reached from a real offer, a user could send real XMR to it.
 *
 * In live mode:
 *  - Trade on a quote never builds a demo trade from a real offer: it opens the live trade start for a
 *    takeable live quote, or shows the "isn't available" notice ([liveTradeStartEntryOf]);
 *  - every demo escrow route renders a non-actionable placeholder (escrowRouteGateOf), whichever way it
 *    was reached (a stale back stack, the screen directory, a mode switch while on the screen).
 * Demo mode is unchanged.
 */

/**
 * Routes that render demo escrow state ([com.x2f.demo.model.DemoFixtures] trades, deposit addresses,
 * rulings, refunds, liens): every Escrow-section route except [DemoRoute.TRADE_ROOM], which has its own
 * live pane ([tradeRoomPaneOf]). Section-derived so a new escrow route is blocked in live mode by default.
 * [DemoRoute.LIENS] is not one: in live mode it is the live lien screen (LiveLiensScreen, gaps row 6), never the
 * fixture balances.
 */
val DEMO_ESCROW_ROUTES: Set<DemoRoute> =
    DemoRoute.entries.filterTo(mutableSetOf()) { it.section == DemoSection.ESCROW && it != DemoRoute.TRADE_ROOM }

/** What a route renders with respect to demo escrow data. */
enum class EscrowRouteGate {
    /** Render the route's screen as usual. */
    Show,

    /** Live mode on a demo escrow route: a non-actionable placeholder, never the demo screen. */
    BlockedInLiveMode,
}

/** The gate for [route] in [liveMode]: demo escrow routes are blocked in live mode, nothing else changes. */
fun escrowRouteGateOf(route: DemoRoute, liveMode: Boolean): EscrowRouteGate =
    if (liveMode && route in DEMO_ESCROW_ROUTES) EscrowRouteGate.BlockedInLiveMode else EscrowRouteGate.Show

/** Shown instead of the start button, and on blocked escrow routes, in live mode. */
const val LIVE_TRADE_START_UNAVAILABLE_TITLE = "Trade start isn't available in this build yet"
const val LIVE_TRADE_START_UNAVAILABLE_BODY =
    "Starting a live trade from Android is not supported yet, so no escrow address is shown. " +
        "Do not send XMR based on anything in this app. Start the trade on the X2F website instead."
const val LIVE_ESCROW_ROUTE_BLOCKED_TITLE = "Not available in live mode"
const val LIVE_ESCROW_ROUTE_BLOCKED_BODY =
    "This escrow screen only exists in demo mode and shows sample data. It is hidden while connected to a " +
        "live server so no sample deposit address or escrow state is mistaken for a real one. " +
        "Open your real trades from My Trades."
