package com.x2f.demo.ui.screens

import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.selection.selectable
import androidx.compose.foundation.selection.selectableGroup
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.RadioButton
import androidx.compose.material3.RadioButtonDefaults
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.x2f.demo.core.network.TradeViewDto
import com.x2f.demo.core.state.DisputeOpenRules
import com.x2f.demo.core.state.EscrowRunPhase
import com.x2f.demo.core.state.EscrowRunView
import com.x2f.demo.core.state.LiveActionResult
import com.x2f.demo.ui.theme.LocalX2fColors
import kotlinx.coroutines.delay

/**
 * The room's way into a dispute (web DisputeEntry.tsx, with trade/DisputeLocked.tsx for the paid wait): "Open dispute"
 * ("Open a dispute" on a refunded trade) while the trade allows one now by the server's clock; in `paid` before the
 * confirm window ends, the button locked with when it opens and why. Nothing while the state machine would refuse a
 * dispute, or once one is open (the room shows the dispute itself).
 */
@Composable
internal fun LiveDisputeEntry(trade: TradeViewDto, entry: DisputeOpenRules.Entry, nowMs: Long, onOpen: () -> Unit, modifier: Modifier = Modifier) {
    val x2f = LocalX2fColors.current
    when (entry) {
        DisputeOpenRules.Entry.Open -> OutlinedButton(
            onClick = onOpen,
            modifier = modifier,
            shape = RoundedCornerShape(10.dp),
            border = BorderStroke(1.dp, x2f.danger.copy(alpha = 0.6f)),
        ) {
            Text(
                text = if (trade.state == "refunded") "Open a dispute" else "Open dispute",
                color = x2f.danger,
                fontSize = 13.sp,
                fontWeight = FontWeight.SemiBold,
            )
        }
        is DisputeOpenRules.Entry.Wait -> Column(modifier = modifier, verticalArrangement = Arrangement.spacedBy(4.dp)) {
            OutlinedButton(onClick = {}, enabled = false, modifier = Modifier.fillMaxWidth(), shape = RoundedCornerShape(10.dp)) {
                Text("Open dispute", color = x2f.inkMuted, fontSize = 13.sp)
            }
            Text(text = DisputeOpenRules.lockedLine(entry.untilMs, nowMs), fontFamily = FontFamily.Monospace, fontSize = 12.sp, color = x2f.inkMuted)
            Text(text = entry.text, fontSize = 12.sp, color = x2f.inkMuted)
        }
        DisputeOpenRules.Entry.Opened, DisputeOpenRules.Entry.None -> Unit
    }
}

/**
 * web DisputeOpen.tsx (board DisputeOpen.dc.html): the trader picks what went wrong and tells the moderator; the screen
 * says plainly that a moderator will read the whole chat. Before the trade allows a dispute it explains when and sends
 * nothing. [nowMs] is the server's clock. [onOpen] runs the view model's checked open; its refusal is shown here.
 *
 * Not ported yet: the chat's proofs listed as included evidence and the evidence upload (web Plan 5 seams), and the
 * buyer's "Finish marking as paid" lock (payModel `disputeNeedsFinish`), since Android has no Finish step yet.
 */
@Composable
internal fun LiveDisputeOpenForm(
    trade: TradeViewDto,
    nowMs: Long,
    escrowRun: EscrowRunView?,
    busy: Boolean,
    /** Runs the view model's checked open in its own scope (it completes even if this form leaves); [done] gets the result. */
    onOpen: (reason: String, note: String, done: (LiveActionResult) -> Unit) -> Unit,
    onBack: () -> Unit,
    modifier: Modifier = Modifier,
) {
    val x2f = LocalX2fColors.current
    var reason by rememberSaveable(trade.code) { mutableStateOf("paid") }
    // The note lives in [remember] only, never rememberSaveable (as the tx-key form, PaymentProofForm): it can hold
    // account details and must never reach the saved-state Bundle.
    var note by remember(trade.code) { mutableStateOf("") }
    // Not saveable either: a send is the view model's (it finishes whatever the screen does), so a rotation mid-send
    // never brings the button back dead.
    var sending by remember(trade.code) { mutableStateOf(false) }
    var error by rememberSaveable(trade.code) { mutableStateOf<String?>(null) }
    // web DisputeScreen DEVICE_WAIT_MS: the buyer's paid trade waits a moment for this device's escrow record.
    val holdable = trade.role == "buyer" && trade.state == "paid"
    var waited by rememberSaveable(trade.code) { mutableStateOf(false) }
    LaunchedEffect(holdable) {
        if (holdable) {
            delay(DisputeOpenRules.DEVICE_WAIT_MS)
            waited = true
        }
    }
    val checking = holdable && !waited && (escrowRun == null || escrowRun.phase == EscrowRunPhase.IDLE)
    val entry = DisputeOpenRules.entry(trade, nowMs)
    val allowed = entry == DisputeOpenRules.Entry.Open && !checking
    val counterparty = trade.counterparty.displayName

    Column(
        modifier = modifier
            .fillMaxSize()
            .background(x2f.ground)
            .verticalScroll(rememberScrollState())
            .padding(16.dp),
        verticalArrangement = Arrangement.spacedBy(14.dp),
    ) {
        Column {
            Text(text = "Trade ${trade.code}", fontFamily = FontFamily.Monospace, fontSize = 13.sp, color = x2f.inkMuted)
            Text(
                text = (if (trade.role == "buyer") "Buying from " else "Selling to ") + counterparty,
                fontSize = 15.sp,
                color = x2f.ink,
            )
        }
        if (DisputeOpenRules.sellerTimedOut(trade, nowMs)) {
            Text(text = "Seller's time to confirm ran out", color = x2f.caution, fontSize = 13.sp, fontWeight = FontWeight.SemiBold)
        }
        Text(text = "Open a dispute", fontSize = 24.sp, fontWeight = FontWeight.Bold, color = x2f.ink)
        Text(text = DisputeOpenRules.lead(trade), fontSize = 14.sp, color = x2f.ink)

        // Owner Q20: talk to the other trader first. A nudge, never a block. COPY-UNSIGNED
        FormNote(title = "Talk to $counterparty first") {
            Text(
                text = "Most problems are sorted out in the trade chat. Tell them what went wrong and give them a chance to put it right. If you still don't agree, open a dispute.",
                fontSize = 13.sp,
                color = x2f.ink,
            )
            TextButton(onClick = onBack) { Text("Go to the chat", color = x2f.escrow, fontSize = 13.sp) }
        }

        when {
            checking && entry == DisputeOpenRules.Entry.Open ->
                // COPY-UNSIGNED: a second or two while this device loads its record of the trade.
                Text(text = "Checking this trade on your device…", fontSize = 13.sp, color = x2f.inkMuted)
            entry is DisputeOpenRules.Entry.Wait -> Text(text = entry.text, fontSize = 13.sp, color = x2f.caution)
            else -> Unit
        }

        Text(text = "What went wrong?", fontSize = 16.sp, fontWeight = FontWeight.SemiBold, color = x2f.ink)
        Column(modifier = Modifier.selectableGroup()) {
            DisputeOpenRules.reasonsFor(trade.role).forEach { (id, label) ->
                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .selectable(selected = reason == id, enabled = allowed, role = Role.RadioButton, onClick = { reason = id })
                        .padding(vertical = 4.dp),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    RadioButton(
                        selected = reason == id,
                        onClick = null,
                        enabled = allowed,
                        colors = RadioButtonDefaults.colors(selectedColor = x2f.escrow, unselectedColor = x2f.inkMuted),
                    )
                    Text(text = label, fontSize = 14.sp, color = if (allowed) x2f.ink else x2f.inkMuted, modifier = Modifier.padding(start = 8.dp))
                }
            }
        }

        Text(text = "Tell the moderator what happened", fontSize = 16.sp, fontWeight = FontWeight.SemiBold, color = x2f.ink)
        OutlinedTextField(
            value = note,
            onValueChange = { note = it.take(DisputeOpenRules.NOTE_MAX) },
            enabled = allowed,
            minLines = 4,
            placeholder = { Text(DisputeOpenRules.notePlaceholder(trade.role), color = x2f.inkMuted, fontSize = 13.sp) },
            modifier = Modifier.fillMaxWidth(),
        )
        Text(text = "${note.length} / ${DisputeOpenRules.NOTE_MAX}", fontSize = 12.sp, color = x2f.inkMuted)

        Text(text = "Evidence", fontSize = 16.sp, fontWeight = FontWeight.SemiBold, color = x2f.ink)
        // Owner rule 28 Nov: video, not only photos. This build has no proof upload: keep it on the device. COPY-UNSIGNED
        FormNote(title = DisputeOpenRules.VIDEO_TITLE) {
            Text(text = DisputeOpenRules.VIDEO_BODY, fontSize = 13.sp, color = x2f.ink)
            Text(text = DisputeOpenRules.VIDEO_KEEP_ON_DEVICE, fontSize = 13.sp, color = x2f.ink)
        }

        FormNote(title = "A moderator will read this trade's chat to decide") {
            Text(
                text = "That includes your messages from before the trade started. They may also ask you for an unblurred copy of your proof. ${DisputeOpenRules.HOURGLASS_LINE}",
                fontSize = 13.sp,
                color = x2f.inkMuted,
            )
        }

        error?.let { Text(text = it, color = x2f.danger, fontSize = 13.sp) }

        Button(
            onClick = {
                if (!allowed || sending || busy) return@Button
                sending = true
                error = null
                onOpen(reason, note) { r ->
                    sending = false
                    when (r) {
                        LiveActionResult.Done -> onBack()
                        is LiveActionResult.Refused -> error = DisputeOpenRules.refusalText(r.reason)
                        is LiveActionResult.Failed -> error = DisputeOpenRules.refusalText(r.code)
                    }
                }
            },
            enabled = allowed && !sending && !busy,
            modifier = Modifier.fillMaxWidth(),
            shape = RoundedCornerShape(10.dp),
            colors = ButtonDefaults.buttonColors(containerColor = x2f.danger, contentColor = x2f.ground),
        ) {
            Text("Open dispute", fontWeight = FontWeight.SemiBold)
        }
        TextButton(onClick = onBack, modifier = Modifier.fillMaxWidth()) {
            Text("Not now, back to the trade", color = x2f.inkMuted, fontSize = 13.sp)
        }
    }
}

@Composable
private fun FormNote(title: String, content: @Composable () -> Unit) {
    val x2f = LocalX2fColors.current
    Surface(
        shape = RoundedCornerShape(12.dp),
        color = x2f.surface,
        border = BorderStroke(1.dp, x2f.line.copy(alpha = 0.28f)),
        modifier = Modifier.fillMaxWidth(),
    ) {
        Column(modifier = Modifier.padding(14.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
            Text(text = title, fontSize = 14.sp, fontWeight = FontWeight.SemiBold, color = x2f.ink)
            content()
        }
    }
}
