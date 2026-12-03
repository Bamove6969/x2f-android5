package com.x2f.demo.ui.components

import android.app.Activity
import android.content.Context
import android.content.ContextWrapper
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.offset
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.Immutable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.movableContentOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.produceState
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.layout.onGloballyPositioned
import androidx.compose.ui.layout.positionInWindow
import androidx.compose.ui.platform.LocalConfiguration
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.tooling.preview.Preview
import androidx.compose.ui.unit.dp
import androidx.window.layout.FoldingFeature
import androidx.window.layout.WindowInfoTracker
import com.x2f.demo.model.DemoRoute
import com.x2f.demo.model.DemoTrade
import com.x2f.demo.ui.theme.LocalX2fColors
import com.x2f.demo.ui.theme.X2fTheme

/*
 * Foldables and tablets (Fold-Notes / Fold-Offers / Fold-MyOffers boards in
 * Bamove6969/X2F/docs/design-boards-inprogress, logic 1:1 with apps/web/src/ui/fold.ts):
 *
 * | layout     | when                                                                   | panes             |
 * | ---------- | ---------------------------------------------------------------------- | ----------------- |
 * | TABLETOP   | a separating horizontal hinge (half folded): top half shows, bottom touches | stacked at hinge |
 * | THREE      | two separating vertical hinges (a tri-fold fully open)                  | split at 1st hinge |
 * | TWO        | one separating vertical hinge, or no hinge and 600-999 dp wide          | split at hinge/middle |
 * | PHONE      | under 600 dp wide (a book fold's cover screen is a phone)               | single, navigates |
 * | WIDE       | no hinge and 1000 dp and wider                                           | 412 dp list + detail |
 *
 * Layouts switch on the width the app gets, never on the phone model. A 16 dp gutter sits on the
 * hinge (or the middle) and nothing is drawn in it. The pane on screen keeps its scroll and typed
 * text when the layout changes: both panes are movable content, and MainActivity handles the
 * orientation / screen-size / screen-layout config changes a fold produces. A config change it
 * does not handle (a density change, e.g. moving to a display with another density) still
 * recreates the activity and resets state held in `remember`.
 * The web's `cover` layout (a flip's small outer screen) is a separate display on Android and is
 * not handled here.
 */

/** Below this the app is a phone: one pane (Fold-Notes "under 600"). */
const val FOLD_PANES_MIN_WIDTH_DP = 600

/** From this width without a hinge the app is wide (Fold-Notes "1000 and up"). */
const val FOLD_WIDE_MIN_WIDTH_DP = 1000

/** Gutter kept clear on the hinge, or on the middle without one (Fold-Notes rule 1). */
const val FOLD_GUTTER_DP = 16f

/** List pane width on WIDE layouts: the phone pane of Fold-MyOffers (412 + 16 + 412). */
const val FOLD_WIDE_LIST_PANE_DP = 412f

enum class FoldLayout { PHONE, TWO, THREE, TABLETOP, WIDE }

/** True for the layouts that show list and detail at the same time. */
// Unlike the web's `hasPanes` (apps/web/src/ui/fold.ts), which is false for `wide` because the
// desktop uses its own rail layout, this deliberately counts WIDE: on Android a tablet or wide
// window shows list and detail side by side here too. Screen security depends on that:
// secureRouteFor() treats My trades as TRADE_ROOM whenever this is true, because the trade room
// (escrow details, SENSITIVE_ROUTES) is on screen beside the list. Excluding WIDE would leave
// FLAG_SECURE off for a visible trade room on tablets.
val FoldLayout.hasPanes: Boolean get() = this != FoldLayout.PHONE

enum class HingeOrientation {
    /** A vertical hinge: panes left and right (book posture). */
    VERTICAL,

    /** A horizontal hinge: panes top and bottom (tabletop posture). */
    HORIZONTAL,
}

/**
 * One fold or hinge as the window reports it, in dp from the window's top-left corner.
 * [isSeparating] is true when the hinge splits the content (half open, or a physical gap);
 * a flat book fold reports false and falls back to the width rules (as on the web).
 */
@Immutable
data class HingeSignal(
    val orientation: HingeOrientation,
    val isSeparating: Boolean,
    val leftDp: Float,
    val topDp: Float,
    val rightDp: Float,
    val bottomDp: Float,
)

/** What the layout decision reads: the window size in dp and the hinges in it. */
@Immutable
data class FoldSignals(
    val widthDp: Int,
    val heightDp: Int,
    val hinges: List<HingeSignal> = emptyList(),
)

/** The layout for a window: hinges first, then the width rules (apps/web/src/ui/fold.ts `foldLayoutOf`). */
fun foldLayoutOf(signals: FoldSignals): FoldLayout {
    val separating = signals.hinges.filter { it.isSeparating }
    if (separating.any { it.orientation == HingeOrientation.HORIZONTAL }) return FoldLayout.TABLETOP
    val vertical = separating.count { it.orientation == HingeOrientation.VERTICAL }
    if (vertical >= 2) return FoldLayout.THREE
    if (vertical == 1) return FoldLayout.TWO
    if (signals.widthDp < FOLD_PANES_MIN_WIDTH_DP) return FoldLayout.PHONE
    return if (signals.widthDp >= FOLD_WIDE_MIN_WIDTH_DP) FoldLayout.WIDE else FoldLayout.TWO
}

/**
 * Where the panes go along the split axis (x for side by side, y for tabletop), in dp from the
 * start of the scaffold: the first pane ends at [firstEndDp], the second starts at [secondStartDp].
 */
@Immutable
data class PaneSplit(val firstEndDp: Float, val secondStartDp: Float)

/**
 * The split for a layout. [extentDp] is the scaffold's size along the split axis, [originDp] its
 * position in the window along that axis (hinges are reported in window coordinates). Returns
 * null for PHONE (one pane). The gutter is at least [FOLD_GUTTER_DP] and covers the hinge
 * (apps/web/src/styles/fold.css `--x2f-fold-a` / `--x2f-fold-b`).
 */
fun paneSplitOf(
    layout: FoldLayout,
    extentDp: Float,
    hinges: List<HingeSignal> = emptyList(),
    originDp: Float = 0f,
): PaneSplit? {
    val half = FOLD_GUTTER_DP / 2f
    fun middle(): PaneSplit = PaneSplit(extentDp / 2f - half, extentDp / 2f + half)
    fun around(start: Float, end: Float): PaneSplit? {
        val a = start - originDp
        val b = end - originDp
        if (b <= 0f || a >= extentDp) return null // hinge is outside the scaffold
        val mid = (a + b) / 2f
        return PaneSplit(
            firstEndDp = minOf(a, mid - half).coerceIn(0f, extentDp),
            secondStartDp = maxOf(b, mid + half).coerceIn(0f, extentDp),
        )
    }
    val separating = hinges.filter { it.isSeparating }
    return when (layout) {
        FoldLayout.PHONE -> null
        FoldLayout.WIDE -> {
            val listEnd = minOf(FOLD_WIDE_LIST_PANE_DP, extentDp / 2f - half)
            PaneSplit(listEnd, listEnd + FOLD_GUTTER_DP)
        }
        FoldLayout.TABLETOP -> separating.firstOrNull { it.orientation == HingeOrientation.HORIZONTAL }
            ?.let { around(it.topDp, it.bottomDp) } ?: middle()
        FoldLayout.TWO, FoldLayout.THREE -> separating
            .filter { it.orientation == HingeOrientation.VERTICAL }
            .minByOrNull { it.leftDp }
            ?.let { around(it.leftDp, it.rightDp) } ?: middle()
    }
}

/** Which pane is on screen in the PHONE layout. Both are on screen in every other layout. */
enum class SinglePane { LIST, DETAIL }

fun visiblePaneOf(layout: FoldLayout, showDetail: Boolean): SinglePane? = when {
    layout.hasPanes -> null
    showDetail -> SinglePane.DETAIL
    else -> SinglePane.LIST
}

// ---------------------------------------------------------------------------
// Reading the window (androidx.window)
// ---------------------------------------------------------------------------

private tailrec fun Context.findActivity(): Activity? = when (this) {
    is Activity -> this
    is ContextWrapper -> baseContext.findActivity()
    else -> null
}

/** The window's size and hinges; updates when the phone folds, unfolds or the window resizes. */
@Composable
fun rememberFoldSignals(): FoldSignals {
    val configuration = LocalConfiguration.current
    val density = LocalDensity.current
    val activity = LocalContext.current.findActivity()
    val hinges by produceState(initialValue = emptyList<HingeSignal>(), activity, density) {
        if (activity == null) return@produceState
        WindowInfoTracker.getOrCreate(activity).windowLayoutInfo(activity).collect { info ->
            value = info.displayFeatures.filterIsInstance<FoldingFeature>().map { f ->
                with(density) {
                    HingeSignal(
                        orientation = if (f.orientation == FoldingFeature.Orientation.HORIZONTAL) {
                            HingeOrientation.HORIZONTAL
                        } else {
                            HingeOrientation.VERTICAL
                        },
                        isSeparating = f.isSeparating,
                        leftDp = f.bounds.left.toDp().value,
                        topDp = f.bounds.top.toDp().value,
                        rightDp = f.bounds.right.toDp().value,
                        bottomDp = f.bounds.bottom.toDp().value,
                    )
                }
            }
        }
    }
    return FoldSignals(configuration.screenWidthDp, configuration.screenHeightDp, hinges)
}

// ---------------------------------------------------------------------------
// The scaffold
// ---------------------------------------------------------------------------

/**
 * List/detail scaffold for phones, foldables and tablets (Browse + Quote, My trades + Trade room).
 *
 * PHONE: one pane; [showDetail] picks which one, and the caller's navigation moves between them.
 * TWO / THREE / WIDE: list on the left, detail on the right, a clear gutter on the hinge.
 * TABLETOP: list in the top half, detail in the bottom half, since the detail holds the actions
 * ("top half shows, bottom half touches").
 *
 * Both panes are movable content: folding or unfolding keeps the visible pane's state (see the
 * file header for the config changes that still recreate the activity).
 */
@Composable
fun AdaptiveTwoPane(
    showDetail: Boolean,
    list: @Composable () -> Unit,
    detail: @Composable () -> Unit,
    modifier: Modifier = Modifier,
    signals: FoldSignals = rememberFoldSignals(),
) {
    val x2f = LocalX2fColors.current
    val layout = foldLayoutOf(signals)
    val currentList by rememberUpdatedState(list)
    val currentDetail by rememberUpdatedState(detail)
    val listContent = remember { movableContentOf { currentList() } }
    val detailContent = remember { movableContentOf { currentDetail() } }
    var originDp by remember { mutableStateOf(Offset.Zero) }
    val density = LocalDensity.current

    BoxWithConstraints(
        modifier = modifier
            .fillMaxSize()
            .background(x2f.ground)
            .onGloballyPositioned { coords ->
                val p = coords.positionInWindow()
                originDp = with(density) { Offset(p.x.toDp().value, p.y.toDp().value) }
            },
    ) {
        when (visiblePaneOf(layout, showDetail)) {
            SinglePane.LIST -> Box(Modifier.fillMaxSize()) { listContent() }
            SinglePane.DETAIL -> Box(Modifier.fillMaxSize()) { detailContent() }
            null -> {
                val stacked = layout == FoldLayout.TABLETOP
                val extent = if (stacked) maxHeight.value else maxWidth.value
                val split = paneSplitOf(
                    layout = layout,
                    extentDp = extent,
                    hinges = signals.hinges,
                    originDp = if (stacked) originDp.y else originDp.x,
                ) ?: PaneSplit(extent / 2f - FOLD_GUTTER_DP / 2f, extent / 2f + FOLD_GUTTER_DP / 2f)
                val second = (extent - split.secondStartDp).coerceAtLeast(0f)
                if (stacked) {
                    Box(Modifier.fillMaxWidth().height(split.firstEndDp.dp)) { listContent() }
                    Box(
                        Modifier
                            .fillMaxWidth()
                            .offset(y = split.secondStartDp.dp)
                            .height(second.dp),
                    ) { detailContent() }
                } else {
                    Box(Modifier.fillMaxHeight().width(split.firstEndDp.dp)) { listContent() }
                    Box(
                        Modifier
                            .fillMaxHeight()
                            .offset(x = split.secondStartDp.dp)
                            .width(second.dp),
                    ) { detailContent() }
                }
            }
        }
    }
}

// ---------------------------------------------------------------------------
// Previews
// ---------------------------------------------------------------------------

@Composable
private fun PreviewPane(label: String) {
    val x2f = LocalX2fColors.current
    Column(
        modifier = Modifier
            .fillMaxSize()
            .background(x2f.surface)
            .padding(16.dp),
        verticalArrangement = Arrangement.spacedBy(8.dp),
    ) {
        Text(text = label, color = x2f.ink)
    }
}

@Preview(name = "Phone 412", widthDp = 412, heightDp = 860)
@Composable
private fun AdaptiveTwoPanePhonePreview() {
    X2fTheme(night = true) {
        AdaptiveTwoPane(
            showDetail = false,
            list = { PreviewPane("Browse offers") },
            detail = { PreviewPane("Quote") },
            signals = FoldSignals(412, 860),
        )
    }
}

@Preview(name = "Fold open 840", widthDp = 840, heightDp = 900)
@Composable
private fun AdaptiveTwoPaneFoldPreview() {
    X2fTheme(night = true) {
        AdaptiveTwoPane(
            showDetail = true,
            list = { PreviewPane("Browse offers") },
            detail = { PreviewPane("Quote") },
            signals = FoldSignals(840, 900),
        )
    }
}

@Preview(name = "Tabletop 1000x840", widthDp = 1000, heightDp = 840)
@Composable
private fun AdaptiveTwoPaneTabletopPreview() {
    X2fTheme(night = false) {
        AdaptiveTwoPane(
            showDetail = true,
            list = { PreviewPane("My trades") },
            detail = { PreviewPane("Trade room") },
            signals = FoldSignals(
                widthDp = 1000,
                heightDp = 840,
                hinges = listOf(HingeSignal(HingeOrientation.HORIZONTAL, true, 0f, 420f, 1000f, 420f)),
            ),
        )
    }
}

@Preview(name = "Tablet 1280", widthDp = 1280, heightDp = 800)
@Composable
private fun AdaptiveTwoPaneWidePreview() {
    X2fTheme(night = true) {
        AdaptiveTwoPane(
            showDetail = true,
            list = { PreviewPane("My trades") },
            detail = { PreviewPane("Trade room") },
            signals = FoldSignals(1280, 800),
        )
    }
}

// ---------------------------------------------------------------------------
// Routes on screen
// ---------------------------------------------------------------------------

/**
 * The route whose screen-security rules apply. With panes, My trades shows the trade room beside
 * the list, so it is secured like TRADE_ROOM (escrow details on screen; SENSITIVE_ROUTES).
 * Browse + Quote shows nothing sensitive in either pane.
 */
fun secureRouteFor(route: DemoRoute, layout: FoldLayout): DemoRoute =
    if (layout.hasPanes && route == DemoRoute.MY_TRADES) {
        DemoRoute.TRADE_ROOM
    } else {
        route
    }

/**
 * The composition key for the trade room detail pane. With panes, the room stays composed while
 * the list picks another trade, so it must be keyed to the trade's identity (its code) to reset
 * per-trade state; stage changes of the same trade keep the key so the room is not torn down
 * mid-release.
 */
fun tradeRoomKey(trade: DemoTrade): String = trade.code
