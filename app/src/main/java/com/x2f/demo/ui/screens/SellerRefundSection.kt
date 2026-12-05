package com.x2f.demo.ui.screens

import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.CheckCircle
import androidx.compose.material.icons.filled.Info
import androidx.compose.material.icons.filled.Notifications
import androidx.compose.material.icons.filled.Warning
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.Icon
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.x2f.demo.core.state.CantDoSheet
import com.x2f.demo.core.state.LiveTradeUiState
import com.x2f.demo.core.state.RefundBusy
import com.x2f.demo.core.state.RefundCantDo
import com.x2f.demo.core.state.SellerRefundController
import com.x2f.demo.ui.components.CantDoThat
import com.x2f.demo.ui.theme.LocalX2fColors
import kotlinx.coroutines.delay

/*
 * The seller's refund screens inside the live trade room (web SellerRefund.tsx, SellerCancelled.tsx). Every colour
 * comes from LocalX2fColors; icons are material-icons-core only. The room is TRADE_ROOM (SENSITIVE_ROUTES).
 */

/** Ticks the server clock every second (web `useServerNow`) and renders the refund screen for the room's trade. */
@Composable
fun SellerRefundSlotContent(room: LiveTradeUiState, controller: SellerRefundController) {
    val s by controller.state.collectAsStateWithLifecycle()
    val notHere by controller.escrowNotHere.collectAsStateWithLifecycle()
    var tick by remember { mutableStateOf(0L) }
    LaunchedEffect(controller) {
        while (true) {
            delay(1_000)
            tick += 1
        }
    }
    val serverNow = tick.let { controller.serverNowMs() }
    val ui = sellerRefundUiOf(room.trade, room.escrowRun, s, serverNow, controller.deviceNowMs(), room.sessionProblem != null, roomBusy = room.busy != null, escrowNotHere = notHere) ?: return
    SellerRefundSection(
        ui = ui,
        onCancel = controller::onCancelAndRefund,
        onExtend = controller::onExtend,
        onNudge = controller::onNudge,
        onRetry = controller::onRetryRefund,
        onCloseExtendRefused = controller::dismissExtendRefused,
        onCloseNudgeLimit = controller::dismissNudgeLimit,
    )
}

@Composable
fun SellerRefundSection(
    ui: SellerRefundUi,
    onCancel: () -> Unit,
    onExtend: () -> Unit,
    onNudge: () -> Unit,
    onRetry: () -> Unit,
    onCloseExtendRefused: () -> Unit,
    onCloseNudgeLimit: () -> Unit,
) {
    val x2f = LocalX2fColors.current
    Column(modifier = Modifier.fillMaxWidth(), verticalArrangement = Arrangement.spacedBy(10.dp)) {
        when (ui) {
            is SellerRefundUi.WindowEnded -> {
                Chip("Payment window ended", x2f.caution)
                Title("${ui.name} didn't mark the payment in time")
                Lead(
                    "Your ${ui.heldXmr} XMR is still safe in escrow. You can cancel now and get it back, or give ${ui.name} more time. " +
                        "Until you cancel, ${ui.name} can still pay and tap I've paid.",
                )
                LateDisputeCard(ui.name, ui.owedXmr)
                Notice("Check your bank account first. If ${ui.name}'s ${ui.methodName} payment did arrive, release instead of cancelling.", x2f.escrow, Icons.Filled.Info)
                if (ui.error) Notice(com.x2f.demo.core.state.SellerRefundCopy.TRY_AGAIN, x2f.danger, Icons.Filled.Warning)
                ui.cancelLockedText?.let { Notice(it, x2f.caution, Icons.Filled.Warning) }
                ui.busyLine?.let { Notice(it, x2f.caution, Icons.Filled.Info) }
                Button(
                    onClick = onCancel,
                    enabled = ui.cancelEnabled,
                    modifier = Modifier.fillMaxWidth(),
                    shape = RoundedCornerShape(10.dp),
                    colors = ButtonDefaults.buttonColors(containerColor = x2f.monero, contentColor = x2f.onMonero),
                ) {
                    Text(if (ui.busy == RefundBusy.REFUND) "Cancelling…" else "Cancel and get refund", fontWeight = FontWeight.SemiBold)
                }
                Row(modifier = Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    if (ui.offerExtend) {
                        OutlinedButton(onClick = onExtend, enabled = ui.extendEnabled, modifier = Modifier.weight(1f), shape = RoundedCornerShape(10.dp)) {
                            Text("Give 30 more min", color = if (ui.extendEnabled) x2f.ink else x2f.inkMuted, fontSize = 13.sp)
                        }
                    }
                    OutlinedButton(onClick = onNudge, modifier = Modifier.weight(1f), shape = RoundedCornerShape(10.dp)) {
                        Icon(Icons.Filled.Notifications, contentDescription = null, tint = x2f.ink, modifier = Modifier.size(18.dp))
                        Text(" Nudge ${ui.name}", color = x2f.ink, fontSize = 13.sp)
                    }
                }
                Small(
                    "No word from ${ui.name}? A nudge before you cancel often saves starting a new trade with someone else. " +
                        "You can nudge every 15 min, as often as you need. Cancelling starts your refund at once.",
                )
                ui.nudgeLine?.let { Small(it) }
                ui.extendRefused?.let { CantDoThat(sheetOf(it), onClose = onCloseExtendRefused) }
                ui.nudgeLimit?.let { CantDoThat(sheetOf(it), onClose = onCloseNudgeLimit) }
            }
            is SellerRefundUi.Refunding -> {
                Chip("Refund in progress", x2f.caution)
                Title("Your XMR is on its way back")
                Lead(
                    "You cancelled after the time to pay. The refund of your ${ui.heldXmr} XMR to your wallet has started. " +
                        "The trade is complete once it has 10 confirmations.",
                )
                HandOffLine(ui.handOff)
                LateDisputeCard(ui.name, ui.owedXmr)
                if (ui.retry) {
                    Notice(com.x2f.demo.core.state.SellerRefundCopy.TRY_AGAIN, x2f.danger, Icons.Filled.Warning)
                    ui.busyLine?.let { Notice(it, x2f.caution, Icons.Filled.Info) }
                    Button(
                        onClick = onRetry,
                        enabled = ui.retryEnabled,
                        modifier = Modifier.fillMaxWidth(),
                        shape = RoundedCornerShape(10.dp),
                        colors = ButtonDefaults.buttonColors(containerColor = x2f.monero, contentColor = x2f.onMonero),
                    ) { Text("Retry", fontWeight = FontWeight.SemiBold) }
                }
            }
            is SellerRefundUi.Refunded -> {
                Chip(if (ui.done) "Trade complete" else "Refund sent", if (ui.done) x2f.good else x2f.caution)
                Title(if (ui.done) "Your XMR is back" else "Your refund is confirming")
                Lead(ui.confirmationsLine)
                ui.handOff?.let { HandOffLine(it) }
                LateDisputeCard(ui.name, ui.owedXmr, titled = false)
            }
            is SellerRefundUi.SellerCancelled -> {
                Chip("Cancelled by the seller", x2f.caution)
                Title("${ui.name} cancelled the trade")
                Lead("The time to pay ended before you tapped I've paid, so the XMR is going back to ${ui.name}. Please don't send a payment now.")
                Card("Did you pay already?") {
                    Small(
                        "Open a dispute now. A moderator checks both sides, and if your payment reached ${ui.name}, they are asked to send you the XMR as agreed.",
                    )
                }
                Notice("Keep your payment receipt: the moderator will ask for it.", x2f.escrow, Icons.Filled.Info)
            }
        }
    }
}

private fun sheetOf(c: RefundCantDo) = CantDoSheet(title = c.title, body = c.text, from = c.code)

@Composable
private fun HandOffLine(h: RefundHandOffUi) {
    val x2f = LocalX2fColors.current
    val (tint, icon) = when (h.kind) {
        RefundHandOffKind.STOPPED_RETRYABLE, RefundHandOffKind.STOPPED_FOR_GOOD -> x2f.danger to Icons.Filled.Warning
        RefundHandOffKind.DONE -> x2f.good to Icons.Filled.CheckCircle
        else -> x2f.escrow to Icons.Filled.Info
    }
    Notice(h.text, tint, icon)
}

/** Web LateDispute (spec 2.3): shown before the tap, above the one primary. */
@Composable
private fun LateDisputeCard(name: String, owedXmr: String, titled: Boolean = true) {
    val body = "Even after your refund, $name can still open a dispute if they sent the money anyway. A moderator can pause your account " +
        "from trading until it's resolved, then reviews it fairly. If their payment reached you, you'll be asked to send $name the " +
        "$owedXmr XMR as agreed. Refusing leads to an account suspension and a possible lifetime ban."
    Card(if (titled) "If $name paid after all" else null) { Small(body) }
}

@Composable
private fun Card(title: String?, content: @Composable () -> Unit) {
    val x2f = LocalX2fColors.current
    Surface(shape = RoundedCornerShape(12.dp), color = x2f.surface, border = BorderStroke(1.dp, x2f.line.copy(alpha = 0.4f)), modifier = Modifier.fillMaxWidth()) {
        Column(modifier = Modifier.padding(14.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
            title?.let { Text(it, fontSize = 14.sp, fontWeight = FontWeight.SemiBold, color = x2f.ink) }
            content()
        }
    }
}

@Composable
private fun Chip(label: String, tint: Color) {
    Surface(shape = RoundedCornerShape(50), color = tint.copy(alpha = 0.13f), border = BorderStroke(1.dp, tint.copy(alpha = 0.45f))) {
        Text(label.uppercase(), modifier = Modifier.padding(horizontal = 10.dp, vertical = 4.dp), fontSize = 11.sp, fontWeight = FontWeight.SemiBold, color = tint, fontFamily = FontFamily.Monospace)
    }
}

@Composable
private fun Title(text: String) {
    Text(text, fontSize = 20.sp, fontWeight = FontWeight.SemiBold, color = LocalX2fColors.current.ink)
}

@Composable
private fun Lead(text: String) {
    Text(text, fontSize = 14.sp, lineHeight = 20.sp, color = LocalX2fColors.current.ink)
}

@Composable
private fun Small(text: String) {
    Text(text, fontSize = 12.sp, lineHeight = 17.sp, color = LocalX2fColors.current.inkMuted)
}

@Composable
private fun Notice(text: String, tint: Color, icon: androidx.compose.ui.graphics.vector.ImageVector) {
    Surface(shape = RoundedCornerShape(10.dp), color = tint.copy(alpha = 0.10f), border = BorderStroke(1.dp, tint.copy(alpha = 0.4f)), modifier = Modifier.fillMaxWidth()) {
        Row(modifier = Modifier.padding(horizontal = 10.dp, vertical = 8.dp), verticalAlignment = Alignment.Top) {
            Icon(icon, contentDescription = null, tint = tint, modifier = Modifier.size(16.dp))
            Text("  $text", color = LocalX2fColors.current.ink, fontSize = 12.sp, lineHeight = 16.sp)
        }
    }
}
