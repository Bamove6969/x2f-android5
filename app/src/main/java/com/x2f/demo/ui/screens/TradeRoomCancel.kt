package com.x2f.demo.ui.screens

import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.x2f.demo.core.state.EscrowRunPhase
import com.x2f.demo.core.state.LiveTradeCancelFlow
import com.x2f.demo.core.state.LiveTradeUiState
import com.x2f.demo.core.state.TradeCancelRules
import com.x2f.demo.ui.theme.LocalX2fColors
import java.time.Instant
import java.time.ZoneId
import java.time.format.DateTimeFormatter
import java.util.Locale

/*
 * What the live room shows of the buyer's cancel and the mutual cancel (TradeCancel.kt), as plain data for tests, and
 * the Compose section that draws it. Copy is the web's (CancelFinalSheet.tsx, CancelSheet.tsx, BuyerPay.tsx
 * BuyerCancelling, TradeFund.tsx BuyerWaitFund, SellerCancelConfirm.tsx, Refunded.tsx), COPY-UNSIGNED where it is there.
 * Shown inside the live trade room (TRADE_ROOM, in SENSITIVE_ROUTES).
 */

/** "Cancelling is likely final" (CancelFinalSheet): [text] names what comes back, or that nothing is held yet. */
data class CancelFinalSheetUi(val text: String)

/** The buyer's room while the cancel's refund is built (BuyerCancelling). */
data class BuyerCancellingUi(
    val title: String,
    val headline: String,
    /** "Your device hasn't signed this cancel yet…" while Try again is offered; null otherwise. */
    val unsignedText: String?,
    val stoppedText: String?,
    val refusalText: String?,
    val canRetry: Boolean,
    /** The disabled button's words when [canRetry] is false. */
    val waitLabel: String,
)

/** The seller's Confirm cancel after a buyer's cancel (SellerCancelConfirm). */
data class SellerCancelConfirmUi(
    val confirmed: Boolean,
    val chip: String,
    val title: String,
    val body: String,
    /** The return's progress line; null once confirmed. */
    val progress: String?,
    /** "Your input is needed…" (with the automatic close) once ready and unconfirmed; null otherwise. */
    val inputNeeded: String?,
    val showButton: Boolean,
    val buttonEnabled: Boolean,
    val hint: String?,
)

data class TradeRoomCancelUi(
    /** The buyer's quiet "Cancel trade", opening [sheet]. */
    val showBuyerCancel: Boolean = false,
    val buyerCancelEnabled: Boolean = false,
    val sheet: CancelFinalSheetUi? = null,
    /** BuyerWaitFund: the time to fund is over and X2F is cancelling. */
    val fundOverText: String? = null,
    /** CancelProposalCard's text; null hides the card. */
    val proposalText: String? = null,
    val acceptEnabled: Boolean = false,
    /** SellerCancelControls: the seller's standing proposal; null hides it. */
    val withdrawText: String? = null,
    val withdrawEnabled: Boolean = false,
    val buyerCancelling: BuyerCancellingUi? = null,
    val sellerConfirm: SellerCancelConfirmUi? = null,
    /** Refunded.tsx "Cancelling" for the buyer: chip, title and lead. */
    val buyerRefundCancelling: Triple<String, String, String>? = null,
    val errorText: String? = null,
) {
    val visible: Boolean
        get() = showBuyerCancel || fundOverText != null || proposalText != null || withdrawText != null || buyerCancelling != null ||
            sellerConfirm != null || buyerRefundCancelling != null || errorText != null
}

/** Web Countdown `durationParts` in the 'minutes' format: "52 min", "1 h 52 min", "3 d 23 h". */
internal fun minutesText(ms: Long): String {
    val min = (maxOf(0L, ms) + 59_999L) / 60_000L
    val h = min / 60
    val m = min % 60
    if (h == 0L) return "$m min"
    if (h > 48 || (h == 48L && m > 0)) {
        val d = h / 24
        return if (h % 24 == 0L) "$d d" else "$d d ${h % 24} h"
    }
    return if (m == 0L) "$h h" else "$h h $m min"
}

private val WHEN = DateTimeFormatter.ofPattern("d MMM yyyy, HH:mm", Locale.ENGLISH)

internal fun whenText(ms: Long, zone: ZoneId = ZoneId.systemDefault()): String = WHEN.format(Instant.ofEpochMilli(ms).atZone(zone))

/** Pure: what the cancel shows for [s] at the server time [nowMs]. Decides nothing about money. */
fun cancelUiOf(s: LiveTradeUiState, nowMs: Long, zone: ZoneId = ZoneId.systemDefault()): TradeRoomCancelUi {
    val t = s.trade ?: return TradeRoomCancelUi()
    val idle = s.busy == null && s.sessionProblem == null
    val name = t.counterparty.tradeTag.ifEmpty { t.counterparty.displayName }
    val run = s.escrowRun
    val showCancel = TradeCancelRules.buyerMayCancel(t, nowMs)
    val sheet = if (showCancel) {
        val held = if (TradeCancelRules.nothingHeld(t)) {
            "Nothing is in escrow yet, so nothing needs refunding. "
        } else {
            "The ${TradeCancelRules.heldXmr(t)} XMR in escrow is returned and this trade closes. "
        }
        CancelFinalSheetUi(held + "Be sure before you cancel. Don't send any money after you cancel. Already paid? Don't cancel: tap I've paid instead.")
    } else {
        null
    }
    val proposal = TradeCancelRules.showProposal(t) && !s.cancel.declined
    val buyerCancelling = if (TradeCancelRules.buyerCancelling(t)) {
        val done = LiveTradeCancelFlow.cancelDone(run)
        val stopped = run != null && (run.error != null || run.phase == EscrowRunPhase.ERROR)
        val canRetry = LiveTradeCancelFlow.canRetry(t, run)
        val settleEnds = t.settleBy?.let(TradeCancelRules::parseMs)
        val signLeft = settleEnds != null && settleEnds > nowMs
        BuyerCancellingUi(
            title = "Cancelling with $name",
            headline = if (done) "The XMR is on its way back to $name." else "Returning the XMR to $name. Keep this page open.",
            unsignedText = if (canRetry) {
                "Your device hasn't signed this cancel yet. Tap Try again to sign it" +
                    if (signLeft) " in the next ${minutesText(settleEnds!! - nowMs)}, or the cancel lapses." else " now."
            } else {
                null
            },
            stoppedText = if (stopped) escrowErrorText(run!!.error ?: "escrow-failed", run.retryable) else null,
            refusalText = if (done || stopped) null else payRefusalText(run?.refusal),
            canRetry = canRetry,
            waitLabel = if (done) "Refund sent" else "Returning the XMR…",
        )
    } else {
        null
    }
    val sellerConfirm = if (TradeCancelRules.sellerConfirms(t)) {
        val got = s.cancel.confirmations
        val target = got?.target ?: TradeCancelRules.DEFAULT_TARGET
        val count = got?.confirmations
        val confirmed = t.cancelConfirmedAt != null
        val ready = TradeCancelRules.sellerConfirmReady(t, got)
        val closesAt = TradeCancelRules.closesAtMs(t)
        SellerCancelConfirmUi(
            confirmed = confirmed,
            chip = if (confirmed) "Cancelled" else "Cancelling",
            title = if (confirmed) "Trade cancelled" else "Cancelling: returning the XMR to you",
            body = if (confirmed) {
                "$name cancelled before paying. All the XMR is back at your refund address."
            } else {
                "$name cancelled before paying, so the XMR in escrow is going back to your refund address. Confirm the cancel once it has all its confirmations."
            },
            progress = when {
                confirmed -> null
                t.state != "refunded" -> "Waiting for the refund to be sent"
                count == null -> "Confirmations: checking…"
                else -> "Confirmations ${minOf(count, target)} of $target"
            },
            inputNeeded = if (!confirmed && ready) {
                "Your input is needed to cancel this trade." +
                    (closesAt?.let { " If you don't confirm, it closes as cancelled by itself on ${whenText(it, zone)}." } ?: "")
            } else {
                null
            },
            showButton = !confirmed,
            buttonEnabled = !confirmed && ready && idle,
            hint = if (!confirmed && !ready) "You can confirm once the returned XMR has all $target confirmations." else null,
        )
    } else {
        null
    }
    return TradeRoomCancelUi(
        showBuyerCancel = showCancel,
        buyerCancelEnabled = showCancel && idle,
        sheet = sheet,
        fundOverText = if (TradeCancelRules.buyerWaitsForFunding(t) && TradeCancelRules.fundTimeOver(t, nowMs)) {
            "The time to fund ran out. The seller didn't fund the escrow in time, so X2F is cancelling this trade. Don't send any money."
        } else {
            null
        },
        proposalText = if (proposal) "$name proposed cancelling this trade." else null,
        acceptEnabled = proposal && idle && TradeCancelRules.acceptReady(run),
        withdrawText = if (TradeCancelRules.sellerMayWithdraw(t)) "You proposed cancelling. Waiting for $name." else null,
        withdrawEnabled = TradeCancelRules.sellerMayWithdraw(t) && idle,
        buyerCancelling = buyerCancelling,
        sellerConfirm = sellerConfirm,
        buyerRefundCancelling = if (TradeCancelRules.buyerRefundCancelling(t)) {
            Triple(
                "Cancelling",
                "Cancelling: returning the XMR to the seller",
                "You cancelled, so all the XMR is going back to the seller. The trade is cancelled once the seller confirms it has arrived.",
            )
        } else {
            null
        },
        errorText = s.cancel.error,
    )
}

/** The room's callbacks for the cancel section. */
class TradeRoomCancelActions(
    val onBuyerCancel: () -> Unit = {},
    val onAccept: () -> Unit = {},
    val onDecline: () -> Unit = {},
    val onRetry: () -> Unit = {},
    val onWithdraw: () -> Unit = {},
    val onConfirm: () -> Unit = {},
)

@Composable
internal fun TradeRoomCancelSection(ui: TradeRoomCancelUi, actions: TradeRoomCancelActions) {
    val x2f = LocalX2fColors.current
    var sheetOpen by remember { mutableStateOf(false) }

    @Composable
    fun card(tint: androidx.compose.ui.graphics.Color, content: @Composable () -> Unit) {
        Surface(
            shape = RoundedCornerShape(12.dp),
            color = tint.copy(alpha = 0.10f),
            border = BorderStroke(1.dp, tint.copy(alpha = 0.40f)),
            modifier = Modifier.fillMaxWidth(),
        ) {
            Column(modifier = Modifier.padding(14.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) { content() }
        }
    }

    ui.buyerRefundCancelling?.let { (chip, title, lead) ->
        card(x2f.caution) {
            Text(chip.uppercase(), color = x2f.caution, fontSize = 11.sp, fontWeight = FontWeight.SemiBold)
            Text(title, color = x2f.ink, fontSize = 16.sp, fontWeight = FontWeight.Bold)
            Text(lead, color = x2f.ink, fontSize = 13.sp)
        }
    }

    ui.fundOverText?.let { Text(it, color = x2f.caution, fontSize = 13.sp) }

    ui.proposalText?.let { text ->
        card(x2f.caution) {
            Text(text, color = x2f.ink, fontSize = 14.sp, fontWeight = FontWeight.SemiBold)
            Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                OutlinedButton(onClick = actions.onAccept, enabled = ui.acceptEnabled, shape = RoundedCornerShape(10.dp)) {
                    Text("Accept", color = if (ui.acceptEnabled) x2f.ink else x2f.inkMuted)
                }
                TextButton(onClick = actions.onDecline) { Text("Decline", color = x2f.inkMuted) }
            }
        }
    }

    ui.withdrawText?.let { text ->
        Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            Text(text, color = x2f.ink, fontSize = 13.sp, modifier = Modifier.weight(1f).padding(top = 12.dp))
            TextButton(onClick = actions.onWithdraw, enabled = ui.withdrawEnabled) { Text("Withdraw", color = x2f.inkMuted) }
        }
    }

    ui.buyerCancelling?.let { c ->
        card(x2f.escrow) {
            Text(c.title, color = x2f.inkMuted, fontSize = 12.sp)
            Text(c.headline, color = x2f.ink, fontSize = 15.sp, fontWeight = FontWeight.Bold)
            c.unsignedText?.let { Text(it, color = x2f.caution, fontSize = 13.sp) }
            c.stoppedText?.let { Text(it, color = x2f.danger, fontSize = 13.sp) }
            c.refusalText?.let { Text(it, color = x2f.caution, fontSize = 13.sp) }
            Button(
                onClick = actions.onRetry,
                enabled = c.canRetry,
                shape = RoundedCornerShape(10.dp),
                colors = ButtonDefaults.buttonColors(containerColor = x2f.escrow, contentColor = x2f.ground),
                modifier = Modifier.fillMaxWidth(),
            ) {
                Text(if (c.canRetry) "Try again" else c.waitLabel, fontWeight = FontWeight.SemiBold)
            }
        }
    }

    ui.sellerConfirm?.let { c ->
        val tint = if (c.confirmed) x2f.escrow else x2f.caution
        card(tint) {
            Text(c.chip.uppercase(), color = tint, fontSize = 11.sp, fontWeight = FontWeight.SemiBold)
            Text(c.title, color = x2f.ink, fontSize = 15.sp, fontWeight = FontWeight.Bold)
            Text(c.body, color = x2f.ink, fontSize = 13.sp)
            c.progress?.let { Text(it, color = x2f.inkMuted, fontSize = 13.sp) }
            c.inputNeeded?.let { Text(it, color = x2f.caution, fontSize = 13.sp) }
            if (c.showButton) {
                Button(
                    onClick = actions.onConfirm,
                    enabled = c.buttonEnabled,
                    shape = RoundedCornerShape(10.dp),
                    colors = ButtonDefaults.buttonColors(containerColor = x2f.escrow, contentColor = x2f.ground),
                    modifier = Modifier.fillMaxWidth(),
                ) { Text("Confirm cancel", fontWeight = FontWeight.SemiBold) }
            }
            c.hint?.let { Text(it, color = x2f.inkMuted, fontSize = 12.sp) }
        }
    }

    ui.errorText?.let { Text(it, color = x2f.danger, fontSize = 13.sp) }

    val sheet = ui.sheet
    if (ui.showBuyerCancel && sheet != null) {
        TextButton(onClick = { sheetOpen = true }, enabled = ui.buyerCancelEnabled) {
            Text("Cancel trade", color = if (ui.buyerCancelEnabled) x2f.inkMuted else x2f.line)
        }
    }
    // Opens only while a cancel is still offered (web `open={cancelSheet && cancelMode !== 'none'}`).
    if (sheetOpen && ui.showBuyerCancel && sheet != null) {
        AlertDialog(
            onDismissRequest = { sheetOpen = false },
            containerColor = x2f.surface,
            title = { Text("Cancelling is likely final", color = x2f.ink, fontWeight = FontWeight.Bold) },
            text = { Text(sheet.text, color = x2f.ink, fontSize = 14.sp) },
            // "Keep trading" is the safe action, so it is the confirm slot's prominent button.
            confirmButton = {
                Button(
                    onClick = { sheetOpen = false },
                    colors = ButtonDefaults.buttonColors(containerColor = x2f.escrow, contentColor = x2f.ground),
                ) { Text("Keep trading") }
            },
            dismissButton = {
                OutlinedButton(
                    onClick = {
                        sheetOpen = false
                        actions.onBuyerCancel()
                    },
                    enabled = ui.buyerCancelEnabled,
                    border = BorderStroke(1.dp, x2f.danger.copy(alpha = 0.7f)),
                ) { Text("Cancel trade", color = x2f.danger) }
            },
        )
    }
}
