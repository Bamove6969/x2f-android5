package com.x2f.demo.ui.screens

import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableLongStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.x2f.demo.core.network.TradeViewDto
import com.x2f.demo.core.state.DisputeOpenRules
import com.x2f.demo.core.state.MemberRoomScreen
import com.x2f.demo.core.state.MemberTradeRoomModel
import com.x2f.demo.core.state.ServerClock
import com.x2f.demo.core.state.memberRoomScreenOf
import com.x2f.demo.ui.components.X2fCard
import com.x2f.demo.ui.theme.LocalX2fColors
import kotlinx.coroutines.delay

/*
 * A team member's trade room (web TradeRoom.tsx `MemberRoom`, slice 1): the room's bare states, then the status card
 * with the member's settle line and the waiting notice. No escrow action, no step, no chat: a member's device never
 * signs. Shown under the TRADE_ROOM route, which is FLAG_SECURE (SENSITIVE_ROUTES).
 */

/** web settings/teamCopy.ts `MEMBER_TRADE_COPY.roomWaiting`. */
internal const val MEMBER_ROOM_WAITING = "Waiting for the account owner's device. It sets up, secures and releases this trade."

/** web TradeRoom.tsx bare states. */
internal const val MEMBER_ROOM_MISSING = "Trade not found."
internal const val MEMBER_ROOM_FAILED = "Couldn't load this trade. Check your connection and try again."
internal const val MEMBER_ROOM_MISMATCH =
    "Security check failed: X2F answered with a different trade. Nothing is signed or sent from this page. " +
        "Don't fund or release this trade until it shows correctly."

/** How often the settle line's countdown is read again on the server clock. */
private const val MEMBER_TICK_MS = 5_000L

/** web StatusCard: "State: " and the state with its first `_` as a space. */
internal fun memberStateLine(state: String): String = "State: ${state.replaceFirst('_', ' ')}"

/**
 * web settleWait.tsx `SettleWait` with `member`: while settling with a claim, "Release sent" (a release) or "Refund
 * sent" (any other kind), waiting for the network; before one, the neutral "Being signed, {minutes} left" (a member
 * never signs, whatever the trader's role), until `settleBy` on the server clock [nowMs]. Otherwise, past `settleBy`
 * or with an unreadable one, no line.
 */
internal fun memberSettleLine(view: TradeViewDto, nowMs: Long): String? {
    if (view.state != "settling") return null
    if (view.releaseClaimedAt != null) {
        return (if (view.settling == "release") "Release sent" else "Refund sent") + ", waiting for the network"
    }
    val settleBy = view.settleBy ?: return null
    val ends = DisputeOpenRules.ms(settleBy) ?: return null
    if (ends <= nowMs) return null
    return "Being signed, ${minutesText(ends - nowMs)} left"
}

@Composable
fun MemberTradeRoomScreen(viewModel: MemberTradeRoomModel, modifier: Modifier = Modifier) {
    val state by viewModel.state.collectAsStateWithLifecycle()
    val screen = remember(state) { memberRoomScreenOf(state.load, viewModel.tradeCode) }
    MemberTradeRoomContent(screen, modifier)
}

@Composable
internal fun MemberTradeRoomContent(screen: MemberRoomScreen, modifier: Modifier = Modifier) {
    val x2f = LocalX2fColors.current
    Column(
        modifier = modifier
            .fillMaxSize()
            .background(x2f.ground)
            .verticalScroll(rememberScrollState())
            .padding(16.dp),
        verticalArrangement = Arrangement.spacedBy(14.dp),
    ) {
        when (screen) {
            MemberRoomScreen.Loading -> CircularProgressIndicator(color = x2f.moneroInk, modifier = Modifier.align(Alignment.CenterHorizontally))
            MemberRoomScreen.Missing -> Text(MEMBER_ROOM_MISSING, color = x2f.ink, fontSize = 15.sp)
            MemberRoomScreen.Failed -> Text(MEMBER_ROOM_FAILED, color = x2f.ink, fontSize = 15.sp)
            MemberRoomScreen.Mismatch -> Text(MEMBER_ROOM_MISMATCH, color = x2f.danger, fontSize = 15.sp, fontWeight = FontWeight.SemiBold)
            is MemberRoomScreen.Ready -> MemberRoomReady(screen.view)
        }
    }
}

@Composable
private fun MemberRoomReady(view: TradeViewDto) {
    val x2f = LocalX2fColors.current
    val clock = remember(view.serverNow) { ServerClock.of(view.serverNow, System::currentTimeMillis) }
    var nowMs by remember(clock) { mutableLongStateOf(clock?.now() ?: System.currentTimeMillis()) }
    LaunchedEffect(clock) {
        while (true) {
            nowMs = clock?.now() ?: System.currentTimeMillis()
            delay(MEMBER_TICK_MS)
        }
    }
    // web StatusCard(member).
    X2fCard {
        Text("Trade ${view.code}", fontFamily = FontFamily.Monospace, fontSize = 13.sp, color = x2f.inkMuted)
        Text(memberStateLine(view.state), fontSize = 16.sp, fontWeight = FontWeight.SemiBold, color = x2f.ink)
        memberSettleLine(view, nowMs)?.let { Text(it, fontSize = 13.sp, color = x2f.inkMuted, modifier = Modifier.padding(top = 4.dp)) }
    }
    // web `data-part="member-waiting"`.
    X2fCard {
        Text(MEMBER_ROOM_WAITING, fontSize = 14.sp, color = x2f.ink)
    }
}
