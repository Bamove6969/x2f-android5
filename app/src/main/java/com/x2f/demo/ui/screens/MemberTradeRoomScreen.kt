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
import com.x2f.demo.core.state.memberRoomScreenOf
import com.x2f.demo.ui.components.X2fCard
import java.time.ZoneId
import com.x2f.demo.core.state.memberSlotOf
import com.x2f.demo.core.state.MemberTradeRoomState
import com.x2f.demo.core.state.MemberSlot
import com.x2f.demo.core.state.MemberHeld
import com.x2f.demo.core.state.MemberRoomCopy
import com.x2f.demo.core.state.MemberStep
import com.x2f.demo.core.state.memberStep
import com.x2f.demo.core.state.LiveTradeUiState
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.mutableStateOf
import androidx.compose.material3.TextButton
import androidx.compose.foundation.layout.Row
import androidx.activity.compose.BackHandler
import com.x2f.demo.ui.theme.LocalX2fColors
import kotlinx.coroutines.delay

/*
 * A team member's trade room (web TradeRoom.tsx `MemberRoom`): the room's bare states, then the slot's member screen
 * where one exists (the seller's SellerWaitingMember with Withdraw, SellerCancelConfirm), else the status card with the
 * member's settle line and the waiting notice; then the dispute entry, whose form opens in the room's place. No escrow
 * action, no step, no chat: a member's device never signs. Not ported: FileAppeal and the trader notes (Android has
 * no appeal page or notes API yet). Shown under the TRADE_ROOM route, which is FLAG_SECURE (SENSITIVE_ROUTES).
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

/** web BuyerPay.tsx `SellerWaitingMember`, as plain data: no device total, escrow status or chat. */
data class SellerWaitingMemberUi(
    /** The TradeHeader title. */
    val title: String,
    val waitTitle: String,
    /** "Time to pay {minutes}" while `payBy` is readable; null otherwise. */
    val timeToPay: String?,
    /** SellerCancelControls (the seller's standing proposal); null hides it. */
    val withdrawText: String?,
    val withdrawEnabled: Boolean,
    val errorText: String?,
)

/** web `publicName(view.counterparty)`, as the room's cancel copy reads it. */
private fun counterpartyName(view: TradeViewDto): String = view.counterparty.tradeTag.ifEmpty { view.counterparty.displayName }

/** The member's cancel copy and buttons, from the owner room's own rules ([cancelUiOf]) with no escrow run. */
internal fun memberCancelUiOf(view: TradeViewDto, state: MemberTradeRoomState, nowMs: Long, zone: ZoneId = ZoneId.systemDefault()): TradeRoomCancelUi =
    cancelUiOf(
        LiveTradeUiState(tradeCode = view.code, loading = false, trade = view, cancel = state.cancel, busy = state.busy),
        nowMs,
        zone,
    )

/** web `SellerWaitingMember` for [view] at the server time [nowMs]. */
internal fun sellerWaitingMemberUiOf(view: TradeViewDto, state: MemberTradeRoomState, nowMs: Long): SellerWaitingMemberUi {
    val name = counterpartyName(view)
    val cancel = memberCancelUiOf(view, state, nowMs)
    return SellerWaitingMemberUi(
        title = "Selling to $name",
        waitTitle = "Waiting for $name to pay",
        timeToPay = view.payBy?.let(DisputeOpenRules::ms)?.let { "Time to pay ${minutesText(it - nowMs)}" },
        withdrawText = cancel.withdrawText,
        withdrawEnabled = cancel.withdrawEnabled,
        errorText = cancel.errorText,
    )
}

/** web SellerCancelConfirm for a member: its card and Confirm cancel only (the owner room's [cancelUiOf]). */
internal fun memberCancelConfirmUiOf(view: TradeViewDto, state: MemberTradeRoomState, nowMs: Long, zone: ZoneId = ZoneId.systemDefault()): TradeRoomCancelUi {
    val c = memberCancelUiOf(view, state, nowMs, zone)
    return TradeRoomCancelUi(sellerConfirm = c.sellerConfirm, errorText = c.errorText)
}

@Composable
fun MemberTradeRoomScreen(viewModel: MemberTradeRoomModel, modifier: Modifier = Modifier) {
    val state by viewModel.state.collectAsStateWithLifecycle()
    val screen = remember(state) { memberRoomScreenOf(state.load, viewModel.tradeCode) }
    // The server's clock, read again every MEMBER_TICK_MS and on each new state.
    var nowMs by remember { mutableLongStateOf(viewModel.serverNowMs()) }
    LaunchedEffect(state) {
        while (true) {
            nowMs = viewModel.serverNowMs()
            delay(MEMBER_TICK_MS)
        }
    }
    // The open form (web /trade/:code/dispute) in the room's place, under the room's FLAG_SECURE route.
    var disputing by rememberSaveable(viewModel.tradeCode) { mutableStateOf(false) }
    val view = (screen as? MemberRoomScreen.Ready)?.view
    if (disputing && view != null) {
        BackHandler { disputing = false }
        LiveDisputeOpenForm(
            trade = view,
            nowMs = nowMs,
            escrowRun = null,
            busy = state.busy != null,
            onOpen = viewModel::onOpenDispute,
            onBack = { disputing = false },
            modifier = modifier,
        )
        return
    }
    MemberTradeRoomContent(
        screen = screen,
        state = state,
        nowMs = nowMs,
        actions = MemberRoomActions(
            onWithdraw = viewModel::onWithdraw,
            onConfirmCancel = viewModel::onConfirmCancel,
            onOpenDispute = { disputing = true },
        ),
        modifier = modifier,
    )
}

/** The member room's callbacks. */
class MemberRoomActions(
    val onWithdraw: () -> Unit = {},
    val onConfirmCancel: () -> Unit = {},
    val onOpenDispute: () -> Unit = {},
)

@Composable
internal fun MemberTradeRoomContent(
    screen: MemberRoomScreen,
    state: MemberTradeRoomState,
    nowMs: Long,
    actions: MemberRoomActions,
    modifier: Modifier = Modifier,
) {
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
            is MemberRoomScreen.Ready -> MemberRoomReady(screen.view, state, nowMs, actions)
        }
    }
}

/** What the member room shows for a loaded view (web MemberRoom's three-way pick). */
internal sealed interface MemberRoomBody {
    /** web MemberStepRoom: the member's step, behind the device-holds check. */
    data class Step(val step: MemberStep, val held: MemberHeld) : MemberRoomBody

    /** The slot's `forMembers` screen (SellerWaitingMember, SellerCancelConfirm). */
    data class Slot(val slot: MemberSlot) : MemberRoomBody

    /** StatusCard(member) and the waiting notice. */
    data object Status : MemberRoomBody
}

/**
 * web MemberRoom: a step the member's boxes allow wins (MemberStepRoom), then the slot's `forMembers`
 * screen, then the plain status. No step while the boxes load ([MemberTradeRoomState.boxes] null).
 */
internal fun memberRoomBodyOf(view: TradeViewDto, state: MemberTradeRoomState, nowMs: Long): MemberRoomBody {
    val step = if (state.boxes == null) null else memberStep(view.role, view.state, view.settling, state.acts)
    if (step != null) return MemberRoomBody.Step(step, state.held)
    return memberSlotOf(view, nowMs)?.let { MemberRoomBody.Slot(it) } ?: MemberRoomBody.Status
}

@Composable
private fun MemberRoomReady(view: TradeViewDto, state: MemberTradeRoomState, nowMs: Long, actions: MemberRoomActions) {
    when (val body = memberRoomBodyOf(view, state, nowMs)) {
        is MemberRoomBody.Step -> MemberStepRoom(body.held)
        is MemberRoomBody.Slot -> when (body.slot) {
            MemberSlot.SELLER_WAITING -> SellerWaitingMember(sellerWaitingMemberUiOf(view, state, nowMs), view, actions)
            MemberSlot.SELLER_CANCEL_CONFIRM -> {
                MemberHeader("Selling to ${counterpartyName(view)}", view)
                TradeRoomCancelSection(memberCancelConfirmUiOf(view, state, nowMs), TradeRoomCancelActions(onConfirm = actions.onConfirmCancel))
            }
        }
        MemberRoomBody.Status -> MemberStatus(view, nowMs)
    }
    // web `data-part="member-dispute"`: Open dispute (or the wait before one) whenever the state machine allows it.
    LiveDisputeEntry(view, DisputeOpenRules.entry(view, nowMs), nowMs, onOpen = actions.onOpenDispute)
}

/**
 * web MemberKeys.tsx MemberStepRoom: while this device's store is read, a note; without the trade's keys, the keys
 * card (MemberKeys; the web's Unlocker is not in the app, so it says where the keys can be loaded); with them, the
 * web runs the escrow here (MemberEscrowRoom), which the app does not yet: a card says so. No escrow starts here.
 */
@Composable
private fun MemberStepRoom(held: MemberHeld) {
    val x2f = LocalX2fColors.current
    when (held) {
        MemberHeld.CHECKING -> Text(MemberRoomCopy.KEYS_CHECKING, color = x2f.inkMuted, fontSize = 14.sp)
        MemberHeld.NO -> X2fCard {
            Text(MemberRoomCopy.KEYS_TITLE, fontSize = 16.sp, fontWeight = FontWeight.SemiBold, color = x2f.ink)
            Text(MemberRoomCopy.KEYS_ABOUT, fontSize = 13.sp, color = x2f.inkMuted, modifier = Modifier.padding(top = 4.dp))
            Text(MemberRoomCopy.KEYS_NOT_ON_ANDROID, fontSize = 13.sp, color = x2f.ink, modifier = Modifier.padding(top = 8.dp))
        }
        MemberHeld.YES -> X2fCard {
            Text(MemberRoomCopy.STEP_NOT_ON_ANDROID, fontSize = 14.sp, color = x2f.ink)
        }
    }
}

/** web TradeHeader: the title and the trade's code. */
@Composable
private fun MemberHeader(title: String, view: TradeViewDto) {
    val x2f = LocalX2fColors.current
    Column {
        Text("Trade ${view.code}", fontFamily = FontFamily.Monospace, fontSize = 13.sp, color = x2f.inkMuted)
        Text(title, fontSize = 22.sp, fontWeight = FontWeight.Bold, color = x2f.ink)
    }
}

@Composable
private fun SellerWaitingMember(ui: SellerWaitingMemberUi, view: TradeViewDto, actions: MemberRoomActions) {
    val x2f = LocalX2fColors.current
    MemberHeader(ui.title, view)
    X2fCard {
        Text(ui.waitTitle, fontSize = 16.sp, fontWeight = FontWeight.SemiBold, color = x2f.ink)
        ui.timeToPay?.let { Text(it, fontSize = 13.sp, color = x2f.inkMuted, modifier = Modifier.padding(top = 4.dp)) }
    }
    Text(MEMBER_ROOM_WAITING, fontSize = 13.sp, color = x2f.inkMuted)
    ui.errorText?.let { Text(it, color = x2f.danger, fontSize = 13.sp) }
    ui.withdrawText?.let { text ->
        Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            Text(text, color = x2f.ink, fontSize = 13.sp, modifier = Modifier.weight(1f).padding(top = 12.dp))
            TextButton(onClick = actions.onWithdraw, enabled = ui.withdrawEnabled) { Text("Withdraw", color = x2f.inkMuted) }
        }
    }
}

/** web MemberRoom's plain view: StatusCard(member) and the waiting notice. */
@Composable
private fun MemberStatus(view: TradeViewDto, nowMs: Long) {
    val x2f = LocalX2fColors.current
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
