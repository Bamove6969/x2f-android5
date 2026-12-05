package com.x2f.demo.ui.screens

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.x2f.demo.core.network.TradeListItemDto
import com.x2f.demo.core.state.LIVE_ESCROW_ROUTE_BLOCKED_BODY
import com.x2f.demo.core.state.LIVE_ESCROW_ROUTE_BLOCKED_TITLE
import com.x2f.demo.core.state.TradeRoomPane
import com.x2f.demo.core.state.liveTradeRows
import com.x2f.demo.ui.components.X2fCard
import com.x2f.demo.ui.theme.LocalX2fColors

/** What the live trades list shows: loading, the API's rows, or the error code of the failed load. */
sealed interface LiveTradesListState {
    data object Loading : LiveTradesListState
    data class Loaded(val trades: List<TradeListItemDto>) : LiveTradesListState
    data class Failed(val code: String) : LiveTradesListState
}

/**
 * The caller's trades from `GET /v1/trades` (live API mode): only what the API says (code, role, state,
 * counterparty name, amounts as given). Tapping a row opens its live room (LiveTradeViewModel).
 */
@Composable
fun LiveTradesScreen(
    state: LiveTradesListState,
    onOpenTrade: (String) -> Unit,
    onRetry: () -> Unit,
    modifier: Modifier = Modifier,
) {
    val x2f = LocalX2fColors.current
    LazyColumn(
        modifier = modifier.fillMaxSize(),
        contentPadding = PaddingValues(16.dp),
        verticalArrangement = Arrangement.spacedBy(12.dp),
    ) {
        item {
            Text("My trades", color = x2f.ink, fontWeight = FontWeight.Bold, fontSize = 22.sp)
            Text("Live API", color = x2f.inkMuted, fontSize = 13.sp)
        }
        when (state) {
            LiveTradesListState.Loading -> item { Text("Loading trades…", color = x2f.inkMuted) }
            is LiveTradesListState.Failed -> item {
                Column {
                    Text("Could not load trades (${state.code}).", color = x2f.caution)
                    TextButton(onClick = onRetry) { Text("Retry", color = x2f.escrow) }
                }
            }
            is LiveTradesListState.Loaded -> {
                // Real trade codes only, each once: a row the room could not open is never offered.
                val rows = liveTradeRows(state.trades)
                if (rows.isEmpty()) item { Text("No trades yet.", color = x2f.inkMuted) }
                items(rows, key = { it.code }) { t ->
                    X2fCard(onClick = { onOpenTrade(t.code) }) {
                        Row(
                            modifier = Modifier.fillMaxWidth(),
                            horizontalArrangement = Arrangement.SpaceBetween,
                            verticalAlignment = Alignment.CenterVertically,
                        ) {
                            Text(t.code, color = x2f.inkMuted, fontFamily = FontFamily.Monospace, fontSize = 12.sp)
                            Text("${t.role} · ${t.state}", color = x2f.escrow, fontSize = 12.sp, fontWeight = FontWeight.SemiBold)
                        }
                        Spacer(Modifier.height(8.dp))
                        Text(t.counterparty.displayName, color = x2f.ink, fontWeight = FontWeight.SemiBold, fontSize = 16.sp)
                        Text(
                            "${t.amountAtomic} atomic · ${t.fiatCents} ${t.currency} cents",
                            color = x2f.inkMuted,
                            fontFamily = FontFamily.Monospace,
                            fontSize = 12.sp,
                        )
                    }
                }
                item { TextButton(onClick = onRetry) { Text("Refresh", color = x2f.escrow) } }
            }
        }
    }
}

/** The trade-room pane in live mode when no live room is open ([TradeRoomPane.PickATrade] / [TradeRoomPane.UnconfiguredBuild]). */
@Composable
fun LiveTradeRoomPlaceholder(pane: TradeRoomPane, modifier: Modifier = Modifier) {
    val x2f = LocalX2fColors.current
    val (title, body) = when (pane) {
        TradeRoomPane.UnconfiguredBuild -> "Unconfigured build" to
            "This build has no pinned moderation key or X2F wallets, so live trade rooms are not opened. " +
            "Rebuild with -Px2f.modSigningPublic, -Px2f.feeWallet and -Px2f.payrollWallet."
        else -> "No trade open" to "Pick one of your trades to open its room."
    }
    Column(modifier = modifier.fillMaxSize().padding(24.dp), verticalArrangement = Arrangement.Center) {
        Text(title, color = x2f.ink, fontWeight = FontWeight.Bold, fontSize = 18.sp)
        Spacer(Modifier.height(8.dp))
        Text(body, color = x2f.inkMuted, fontSize = 14.sp)
    }
}

/** The WAIT pane's text when the one session read failed (liveRoomWaitFailed). */
const val LIVE_ROOM_WAIT_FAILED_TEXT = "Your session could not be checked, so this trade's room is not open."

/** The NONE pane: a live trade picked without a full session. No room starts from here. */
const val LIVE_ROOM_NO_SESSION_TITLE = "Not signed in"
const val LIVE_ROOM_NO_SESSION_BODY = "Finish signing in to open this trade's room."

/**
 * A live trade picked while the session is not known yet (LiveRoomKind.WAIT): no room starts until it is.
 * When the session read failed ([failed]) a retry is offered instead of the spinner.
 */
@Composable
fun LiveTradeRoomWaiting(failed: Boolean, onRetry: () -> Unit, modifier: Modifier = Modifier) {
    val x2f = LocalX2fColors.current
    Column(modifier = modifier.fillMaxSize().padding(24.dp), verticalArrangement = Arrangement.Center) {
        if (failed) {
            Text(LIVE_ROOM_WAIT_FAILED_TEXT, color = x2f.inkMuted, fontSize = 14.sp)
            Spacer(Modifier.height(12.dp))
            TextButton(onClick = onRetry) { Text("Try again", color = x2f.moneroInk) }
        } else {
            CircularProgressIndicator(color = x2f.moneroInk)
        }
    }
}

/** A live trade picked without a full session (LiveRoomKind.NONE): neither room starts. */
@Composable
fun LiveTradeRoomNoSession(modifier: Modifier = Modifier) {
    val x2f = LocalX2fColors.current
    Column(modifier = modifier.fillMaxSize().padding(24.dp), verticalArrangement = Arrangement.Center) {
        Text(LIVE_ROOM_NO_SESSION_TITLE, color = x2f.ink, fontWeight = FontWeight.Bold, fontSize = 18.sp)
        Spacer(Modifier.height(8.dp))
        Text(LIVE_ROOM_NO_SESSION_BODY, color = x2f.inkMuted, fontSize = 14.sp)
    }
}

/**
 * Live API mode on a demo escrow route (escrowRouteGateOf): a non-actionable placeholder in place of the
 * demo screen. No address, amount, counterparty or escrow action from the fixtures is shown.
 */
@Composable
fun LiveEscrowRouteBlocked(onOpenMyTrades: () -> Unit, modifier: Modifier = Modifier) {
    val x2f = LocalX2fColors.current
    Column(modifier = modifier.fillMaxSize().padding(24.dp), verticalArrangement = Arrangement.Center) {
        Text(LIVE_ESCROW_ROUTE_BLOCKED_TITLE, color = x2f.ink, fontWeight = FontWeight.Bold, fontSize = 18.sp)
        Spacer(Modifier.height(8.dp))
        Text(LIVE_ESCROW_ROUTE_BLOCKED_BODY, color = x2f.inkMuted, fontSize = 14.sp)
        Spacer(Modifier.height(12.dp))
        TextButton(onClick = onOpenMyTrades) { Text("Open My Trades", color = x2f.moneroInk) }
    }
}
