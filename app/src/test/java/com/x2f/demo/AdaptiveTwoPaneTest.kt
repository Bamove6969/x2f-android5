package com.x2f.demo

import com.x2f.demo.model.DemoFixtures
import com.x2f.demo.model.DemoRoute
import com.x2f.demo.model.EscrowStage
import com.x2f.demo.ui.components.FOLD_GUTTER_DP
import com.x2f.demo.ui.components.FOLD_WIDE_LIST_PANE_DP
import com.x2f.demo.ui.components.FoldLayout
import com.x2f.demo.ui.components.FoldSignals
import com.x2f.demo.ui.components.HingeOrientation
import com.x2f.demo.ui.components.HingeSignal
import com.x2f.demo.ui.components.PaneSplit
import com.x2f.demo.ui.components.SinglePane
import com.x2f.demo.ui.components.foldLayoutOf
import com.x2f.demo.ui.components.hasPanes
import com.x2f.demo.ui.components.paneSplitOf
import com.x2f.demo.ui.components.secureRouteFor
import com.x2f.demo.ui.components.tradeRoomKey
import com.x2f.demo.ui.components.visiblePaneOf
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/** Pane decisions for foldables/tablets; breakpoints 1:1 with apps/web/src/ui/fold.ts (Fold-Notes). */
class AdaptiveTwoPaneTest {

    private fun vertical(left: Float, right: Float = left, separating: Boolean = true) =
        HingeSignal(HingeOrientation.VERTICAL, separating, left, 0f, right, 900f)

    private fun horizontal(top: Float, bottom: Float = top, separating: Boolean = true) =
        HingeSignal(HingeOrientation.HORIZONTAL, separating, 0f, top, 1000f, bottom)

    // ---- Width rules (no hinge) ----

    @Test fun phoneUnder600() {
        assertEquals(FoldLayout.PHONE, foldLayoutOf(FoldSignals(360, 780)))
        assertEquals(FoldLayout.PHONE, foldLayoutOf(FoldSignals(599, 900)))
    }

    @Test fun twoPanesFrom600To999() {
        assertEquals(FoldLayout.TWO, foldLayoutOf(FoldSignals(600, 900)))
        assertEquals(FoldLayout.TWO, foldLayoutOf(FoldSignals(840, 900)))
        assertEquals(FoldLayout.TWO, foldLayoutOf(FoldSignals(999, 900)))
    }

    @Test fun wideFrom1000() {
        assertEquals(FoldLayout.WIDE, foldLayoutOf(FoldSignals(1000, 800)))
        assertEquals(FoldLayout.WIDE, foldLayoutOf(FoldSignals(1280, 800)))
    }

    // ---- Hinges win over width ----

    @Test fun horizontalSeparatingHingeIsTabletop() {
        assertEquals(FoldLayout.TABLETOP, foldLayoutOf(FoldSignals(1000, 840, listOf(horizontal(420f)))))
        // Even on a narrow window: posture first, as on the web.
        assertEquals(FoldLayout.TABLETOP, foldLayoutOf(FoldSignals(400, 840, listOf(horizontal(420f)))))
    }

    @Test fun verticalSeparatingHingeIsTwoEvenWhenWide() {
        assertEquals(FoldLayout.TWO, foldLayoutOf(FoldSignals(1100, 900, listOf(vertical(550f)))))
    }

    @Test fun twoVerticalHingesIsThree() {
        assertEquals(
            FoldLayout.THREE,
            foldLayoutOf(FoldSignals(1280, 900, listOf(vertical(426f), vertical(853f)))),
        )
    }

    @Test fun flatFoldFallsBackToWidthRules() {
        // A book fold lying flat reports a non-separating hinge.
        assertEquals(FoldLayout.TWO, foldLayoutOf(FoldSignals(840, 900, listOf(vertical(420f, separating = false)))))
        assertEquals(FoldLayout.PHONE, foldLayoutOf(FoldSignals(500, 900, listOf(horizontal(420f, separating = false)))))
    }

    @Test fun hasPanesOnlyOffPhone() {
        assertFalse(FoldLayout.PHONE.hasPanes)
        FoldLayout.entries.filter { it != FoldLayout.PHONE }.forEach { assertTrue(it.name, it.hasPanes) }
    }

    // ---- Where the split goes ----

    @Test fun phoneHasNoSplit() {
        assertNull(paneSplitOf(FoldLayout.PHONE, 412f))
    }

    @Test fun twoWithoutHingeSplitsInTheMiddleWith16Gutter() {
        // Fold-MyOffers: 412 + 16 + 412 at 840.
        assertEquals(PaneSplit(412f, 428f), paneSplitOf(FoldLayout.TWO, 840f))
    }

    @Test fun zeroWidthHingeGetsTheFullGutterCentredOnIt() {
        val split = paneSplitOf(FoldLayout.TWO, 840f, listOf(vertical(400f)))!!
        assertEquals(392f, split.firstEndDp, 0.001f)
        assertEquals(408f, split.secondStartDp, 0.001f)
    }

    @Test fun wideHingeIsCoveredByTheGutter() {
        val split = paneSplitOf(FoldLayout.TWO, 900f, listOf(vertical(430f, 470f)))!!
        assertEquals(430f, split.firstEndDp, 0.001f)
        assertEquals(470f, split.secondStartDp, 0.001f)
        assertTrue(split.secondStartDp - split.firstEndDp >= FOLD_GUTTER_DP)
    }

    @Test fun hingeIsTranslatedIntoScaffoldCoordinates() {
        // Tabletop: hinge at y=420 in the window, scaffold starts 64dp down (under the top bar).
        val split = paneSplitOf(FoldLayout.TABLETOP, 700f, listOf(horizontal(420f)), originDp = 64f)!!
        assertEquals(348f, split.firstEndDp, 0.001f)
        assertEquals(364f, split.secondStartDp, 0.001f)
    }

    @Test fun hingeOutsideScaffoldFallsBackToMiddle() {
        val split = paneSplitOf(FoldLayout.TABLETOP, 300f, listOf(horizontal(20f)), originDp = 64f)!!
        assertEquals(PaneSplit(142f, 158f), split)
    }

    @Test fun threeSplitsAtTheFirstHinge() {
        val split = paneSplitOf(FoldLayout.THREE, 1280f, listOf(vertical(853f), vertical(426f)))!!
        assertEquals(418f, split.firstEndDp, 0.001f)
        assertEquals(434f, split.secondStartDp, 0.001f)
    }

    @Test fun wideKeepsAPhoneWidthList() {
        assertEquals(
            PaneSplit(FOLD_WIDE_LIST_PANE_DP, FOLD_WIDE_LIST_PANE_DP + FOLD_GUTTER_DP),
            paneSplitOf(FoldLayout.WIDE, 1280f),
        )
    }

    // ---- Single pane and screen security ----

    @Test fun phoneShowsOnePaneByRoute() {
        assertEquals(SinglePane.LIST, visiblePaneOf(FoldLayout.PHONE, showDetail = false))
        assertEquals(SinglePane.DETAIL, visiblePaneOf(FoldLayout.PHONE, showDetail = true))
        assertNull(visiblePaneOf(FoldLayout.TWO, showDetail = false))
        assertNull(visiblePaneOf(FoldLayout.TABLETOP, showDetail = true))
    }

    @Test fun myTradesWithPanesIsSecuredLikeTheTradeRoom() {
        assertEquals(DemoRoute.TRADE_ROOM, secureRouteFor(DemoRoute.MY_TRADES, FoldLayout.TWO))
        assertEquals(DemoRoute.TRADE_ROOM, secureRouteFor(DemoRoute.MY_TRADES, FoldLayout.TABLETOP))
        assertEquals(DemoRoute.TRADE_ROOM, secureRouteFor(DemoRoute.MY_TRADES, FoldLayout.WIDE))
        assertEquals(DemoRoute.TRADE_ROOM, secureRouteFor(DemoRoute.MY_TRADES, FoldLayout.THREE))
        assertEquals(DemoRoute.MY_TRADES, secureRouteFor(DemoRoute.MY_TRADES, FoldLayout.PHONE))
        assertEquals(DemoRoute.BROWSE, secureRouteFor(DemoRoute.BROWSE, FoldLayout.WIDE))
        assertEquals(DemoRoute.TRADE_ROOM, secureRouteFor(DemoRoute.TRADE_ROOM, FoldLayout.PHONE))
    }

    @Test fun tradeRoomKeyChangesWithTheTradeNotItsStage() {
        val a = DemoFixtures.initialTrade
        val b = a.copy(code = a.code + "-B")
        assertNotEquals(tradeRoomKey(a), tradeRoomKey(b))
        assertEquals(tradeRoomKey(a), tradeRoomKey(a.copy(stage = EscrowStage.RELEASED, sellerSigned = true)))
    }
}
