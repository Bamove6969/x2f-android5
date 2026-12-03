package com.x2f.demo

import com.x2f.demo.core.state.DEMO_ESCROW_ROUTES
import com.x2f.demo.core.state.EscrowRouteGate
import com.x2f.demo.core.state.StartTradeAction
import com.x2f.demo.core.state.escrowRouteGateOf
import com.x2f.demo.core.state.startTradeOf
import com.x2f.demo.model.DemoRoute
import com.x2f.demo.model.DemoSection
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/** Live API mode must never render a demo escrow screen (fixture deposit address, escrow state). */
class LiveDemoEscrowGuardTest {

    @Test
    fun startTrade_isUnavailableInLiveMode() {
        assertEquals(StartTradeAction.UnavailableInLiveMode, startTradeOf(liveMode = true))
        assertEquals(StartTradeAction.DemoEscrow, startTradeOf(liveMode = false))
    }

    @Test
    fun fundAndDepositRoutes_areBlockedInLiveMode() {
        // The routes the reported bug reaches, and every one that shows the fixture deposit address.
        listOf(
            DemoRoute.TRADE_FUND,
            DemoRoute.BUYER_PAY,
            DemoRoute.BUYER_PAID_WAITING,
            DemoRoute.WARN_PAID,
            DemoRoute.SELLER_CONFIRM,
            DemoRoute.WARN_RELEASE,
            DemoRoute.CANCEL_REQUEST,
            DemoRoute.SELLER_REFUND,
            DemoRoute.DISPUTE_OPEN,
            DemoRoute.DISPUTE_ROOM,
            DemoRoute.DISPUTE_RULING,
            DemoRoute.APPEAL_NOTICE,
            DemoRoute.LIEN_NOTICE,
            DemoRoute.TRADE_TECH_ISSUE,
            DemoRoute.REFUNDED,
            DemoRoute.REVIEW,
            DemoRoute.LIENS,
        ).forEach { route ->
            assertEquals(route.name, EscrowRouteGate.BlockedInLiveMode, escrowRouteGateOf(route, liveMode = true))
        }
    }

    @Test
    fun everyEscrowSectionRouteButTheRoom_isBlockedInLiveMode() {
        DemoRoute.entries.filter { it.section == DemoSection.ESCROW && it != DemoRoute.TRADE_ROOM }.forEach { route ->
            assertTrue(route.name, route in DEMO_ESCROW_ROUTES)
            assertEquals(route.name, EscrowRouteGate.BlockedInLiveMode, escrowRouteGateOf(route, liveMode = true))
        }
    }

    @Test
    fun demoMode_isUnchanged() {
        DemoRoute.entries.forEach { route ->
            assertEquals(route.name, EscrowRouteGate.Show, escrowRouteGateOf(route, liveMode = false))
        }
    }

    @Test
    fun liveMode_leavesNonEscrowRoutesAndTheLiveRoomAlone() {
        // TRADE_ROOM has its own live pane (tradeRoomPaneOf); Browse, quotes and the trades list are live.
        assertFalse(DemoRoute.TRADE_ROOM in DEMO_ESCROW_ROUTES)
        listOf(DemoRoute.TRADE_ROOM, DemoRoute.BROWSE, DemoRoute.OFFER_QUOTE, DemoRoute.MY_TRADES, DemoRoute.SETTINGS)
            .forEach { route ->
                assertEquals(route.name, EscrowRouteGate.Show, escrowRouteGateOf(route, liveMode = true))
            }
    }
}
