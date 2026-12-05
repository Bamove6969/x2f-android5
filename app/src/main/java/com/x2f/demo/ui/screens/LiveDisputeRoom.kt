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
import androidx.compose.material.icons.filled.Lock
import androidx.compose.material.icons.filled.Warning
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.Icon
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableLongStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.x2f.demo.core.network.DisputeViewDto
import com.x2f.demo.core.network.TradeViewDto
import com.x2f.demo.core.state.DisputeOpenRules
import com.x2f.demo.core.state.DisputeRoomRules
import com.x2f.demo.core.state.DisputeRoomRules.Appeal
import com.x2f.demo.core.state.DisputeRoomRules.RulingTrust
import com.x2f.demo.core.state.DisputeRoomState
import com.x2f.demo.core.state.LiveActionResult
import com.x2f.demo.ui.theme.LocalX2fColors
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch

/**
 * The dispute part of the live trade room (web DisputeSlot.tsx): DisputeRoom.tsx while the dispute is open (or the
 * trader asked for the chat view), DisputeRuling.tsx once there is a ruling, DoNotPay.tsx for the buyer who has not
 * paid, and FileAppeal.tsx on a trade that is no longer disputed while an appeal can still be filed. The chat is the
 * room's own (web TradeChatPanel), right under this. The outcome of a ruling shows only as [trust] allows
 * ([DisputeRoomRules.rulingTrust]). [serverNow] is the server's clock; this section reads it every second while a
 * countdown shows.
 */
@Composable
internal fun LiveDisputeSection(
    trade: TradeViewDto,
    room: DisputeRoomState,
    trust: (DisputeViewDto) -> RulingTrust,
    serverNow: () -> Long?,
    onAppeal: suspend (why: String) -> LiveActionResult,
    /** Web DisputeScreen's POLL_MS re-read, run while the room shows a disputed trade. */
    onPoll: suspend () -> Unit = {},
    /** Reads the trade and the dispute again now (the dispute page's "Try again"). */
    onRetry: () -> Unit = {},
    modifier: Modifier = Modifier,
) {
    var now by remember { mutableLongStateOf(serverNow() ?: 0L) }
    LaunchedEffect(trade.code) {
        while (true) {
            serverNow()?.let { now = it }
            delay(1_000)
        }
    }
    val disputed = trade.state == "disputed"
    if (disputed) LaunchedEffect(trade.code) { onPoll() }
    if (serverNow() == null) return
    var chatView by rememberSaveable(trade.code) { mutableStateOf(false) }
    var writing by rememberSaveable(trade.code) { mutableStateOf(false) }
    // FileAppeal.tsx opens the dispute page; here "File appeal" opens the ruling card with its form in place.
    var appealOpened by rememberSaveable(trade.code) { mutableStateOf(false) }
    Column(modifier = modifier.fillMaxWidth(), verticalArrangement = Arrangement.spacedBy(12.dp)) {
        val until = trade.appealUntil
        if (!disputed && !appealOpened) {
            // FileAppeal.tsx: on the trade page once it is no longer disputed, while the trade view's window is open.
            // The ruling card (and its "Appeal this ruling") is the dispute page's, so it does not show here as well.
            if (until != null && DisputeRoomRules.appealOpen(until, now)) {
                DisputeRoomRules.fileAppealLine(until)?.let { Text(it, fontSize = 13.sp, color = LocalX2fColors.current.inkMuted) }
                OutlinedButton(
                    onClick = {
                        chatView = false
                        writing = true
                        appealOpened = true
                        if (room.dispute == null) onRetry()
                    },
                    shape = RoundedCornerShape(10.dp),
                ) {
                    Text("File appeal", color = LocalX2fColors.current.ink) // COPY-UNSIGNED
                }
            }
        } else if (DisputeRoomRules.hasDispute(trade) && !room.read) {
            // A disputed trade waits for its first dispute read (web: the room busy); never the open form.
            Text("Loading the dispute…", fontSize = 13.sp, color = LocalX2fColors.current.inkMuted) // COPY-UNSIGNED
        } else if (!disputed && room.dispute == null) {
            // The dispute page whose dispute could not be read (web DisputeScreen's failed load).
            Row(verticalAlignment = Alignment.CenterVertically) {
                Text("This trade couldn't be loaded. ", fontSize = 13.sp, color = LocalX2fColors.current.danger) // COPY-UNSIGNED
                TextButton(onClick = onRetry) { Text("Try again", color = LocalX2fColors.current.escrow) }
            }
        } else {
            when (val screen = DisputeRoomRules.screenFor(trade, room.dispute, chatView)) {
                is DisputeRoomRules.Screen.Room -> DisputeRoomPanel(trade, screen.dispute, now, onSeeRuling = { chatView = false })
                is DisputeRoomRules.Screen.Ruling -> DisputeRulingCard(
                    trade = trade,
                    d = screen.dispute,
                    trust = trust(screen.dispute),
                    nowMs = now,
                    room = room,
                    writing = writing,
                    onWriting = { writing = it },
                    onAppeal = onAppeal,
                    onChat = { chatView = true },
                )
                null -> Unit
            }
        }
        if (DisputeRoomRules.mustNotPay(trade)) DoNotPayBlock(trade)
    }
}

/** DisputeRoom.tsx: the status hero, the moderator's banner, the evidence and the server's own system cards. */
@Composable
private fun DisputeRoomPanel(trade: TradeViewDto, d: DisputeViewDto, nowMs: Long, onSeeRuling: () -> Unit) {
    val x2f = LocalX2fColors.current
    Card(border = x2f.danger) {
        Pill("In dispute", x2f.danger)
        when (val h = DisputeRoomRules.hourglass(d, nowMs)) {
            is DisputeRoomRules.Hourglass.Running -> {
                Text("Until a moderator steps in", fontSize = 12.sp, color = x2f.inkMuted)
                Text(
                    DisputeRoomRules.heroParts(h.msLeft).joinToString(" ") { "${it.first} ${it.second}" },
                    fontFamily = FontFamily.Monospace,
                    fontSize = 28.sp,
                    color = x2f.ink,
                )
                Text(DisputeOpenRules.HOURGLASS_LINE, fontSize = 13.sp, color = x2f.inkMuted)
            }
            DisputeRoomRules.Hourglass.Over -> {
                Text("Taking longer than usual", fontSize = 14.sp, fontWeight = FontWeight.SemiBold, color = x2f.ink)
                Text("A moderator will step in as soon as they can.", fontSize = 13.sp, color = x2f.inkMuted)
            }
            null -> Unit
        }
        DisputeRoomRules.queueLine(d)?.let { if (DisputeRoomRules.hourglassShows(d)) Text(it, fontSize = 12.sp, color = x2f.inkMuted) }
        if (DisputeRoomRules.amountShows(d)) {
            Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                Icon(Icons.Filled.Lock, contentDescription = null, tint = x2f.inkMuted, modifier = Modifier.size(14.dp))
                Text("Locked in escrow", fontSize = 12.sp, color = x2f.inkMuted)
            }
            Text("${formatXmr(trade.amountAtomic) ?: trade.amountAtomic} XMR", fontFamily = FontFamily.Monospace, fontSize = 18.sp, color = x2f.ink)
        }
        DisputeRoomRules.deadlineLine(d)?.let { Text(it, fontSize = 13.sp, color = x2f.inkMuted) }
    }

    d.moderator?.let { m ->
        Card(border = x2f.mod) {
            Text("Moderator ${m.name} joined this dispute", fontSize = 14.sp, fontWeight = FontWeight.SemiBold, color = x2f.ink)
            Text(
                "They can read this whole chat, including messages from before the trade. Moderators only ever contact you here.",
                fontSize = 13.sp,
                color = x2f.inkMuted,
            )
            // D-069 (build spec j31b). COPY-UNSIGNED
            Text(
                "They may ask either of you questions. Please answer them here: if someone doesn't help, the ruling can go against them.",
                fontSize = 13.sp,
                color = x2f.ink,
            )
        }
    }

    if (d.ruling != null) {
        TextButton(onClick = onSeeRuling) { Text("See the moderator's ruling", color = x2f.escrow) } // COPY-UNSIGNED
    }

    Text("EVIDENCE IN THIS DISPUTE", fontSize = 11.sp, fontWeight = FontWeight.SemiBold, letterSpacing = 0.8.sp, color = x2f.inkMuted)
    if (DisputeRoomRules.videoEvidenceShows(d, nowMs)) {
        // Owner rule 28 Nov; this build has no proof upload, so the recording stays on the device. COPY-UNSIGNED
        Card(border = x2f.caution) {
            Text(DisputeOpenRules.VIDEO_TITLE, fontSize = 14.sp, fontWeight = FontWeight.SemiBold, color = x2f.ink)
            Text(DisputeOpenRules.VIDEO_BODY, fontSize = 13.sp, color = x2f.ink)
            Text(DisputeOpenRules.VIDEO_KEEP_ON_DEVICE, fontSize = 13.sp, color = x2f.ink)
        }
    }
    Pill("Trade chat", x2f.inkMuted)

    if (d.moderator == null) {
        // The side that did not open the dispute never saw DisputeOpen's notice. COPY-UNSIGNED
        Text("A dispute is open. A moderator can read this whole chat, including messages from before the trade.", fontSize = 13.sp, color = x2f.inkMuted)
    }
    DisputeRoomRules.systemCards(trade, d).forEach { (at, text) ->
        val time = DisputeOpenRules.ms(at)?.let { DisputeOpenRules.formatDateTime(it).substringAfter(", ") } ?: ""
        Text("$time · $text", fontFamily = FontFamily.Monospace, fontSize = 12.sp, color = x2f.inkMuted)
    }
}

/** DisputeRuling.tsx: the ruling card (verified outcomes only), the payout wait, the owed fee and the appeal. */
@Composable
private fun DisputeRulingCard(
    trade: TradeViewDto,
    d: DisputeViewDto,
    trust: RulingTrust,
    nowMs: Long,
    room: DisputeRoomState,
    writing: Boolean,
    onWriting: (Boolean) -> Unit,
    onAppeal: suspend (String) -> LiveActionResult,
    onChat: () -> Unit,
) {
    val x2f = LocalX2fColors.current
    val r = d.ruling ?: return
    val shown = trust is RulingTrust.Shown
    Card(border = if (shown) x2f.mod else x2f.danger) {
        Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween, verticalAlignment = Alignment.CenterVertically) {
            Pill("Moderator", x2f.mod)
            val at = DisputeOpenRules.ms(r.ruledAt)?.let(DisputeOpenRules::formatDateTime) ?: ""
            Text("${r.moderatorName} · $at", fontSize = 12.sp, color = x2f.inkMuted)
        }
        if (trust is RulingTrust.Shown) {
            val copy = DisputeRoomRules.rulingCopy(d, trade, trust.verifiedAmountAtomic)
            Text(copy.label, fontSize = 13.sp, fontWeight = FontWeight.SemiBold, color = x2f.mod)
            Text(copy.title, fontSize = 22.sp, fontWeight = FontWeight.Bold, color = x2f.ink)
            trust.destinationEnd?.let { Text(DisputeRoomRules.destinationLine(copy.sent, it), fontSize = 14.sp, color = x2f.inkMuted) }
            DisputeRoomRules.complyLine(d, trade)?.let { Text(it, fontSize = 14.sp, color = x2f.inkMuted) }
            Text("Reason", fontSize = 15.sp, fontWeight = FontWeight.SemiBold, color = x2f.ink)
            Text(r.reason, fontSize = 14.sp, color = x2f.ink)
            if (r.evidence.isNotEmpty()) {
                Text("Evidence used", fontSize = 15.sp, fontWeight = FontWeight.SemiBold, color = x2f.ink)
                r.evidence.forEach { Text("· $it", fontSize = 13.sp, color = x2f.ink) }
            }
        } else {
            Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                Icon(Icons.Filled.Warning, contentDescription = null, tint = x2f.danger, modifier = Modifier.size(18.dp))
                Text(DisputeRoomRules.trustText(trust) ?: "", fontSize = 13.sp, color = x2f.ink)
            }
        }
        TextButton(onClick = onChat) { Text("Chat", color = x2f.escrow) }
    }
    if (shown) {
        DisputeRoomRules.waitingForWinner(d, trade)?.let { Notice(it, x2f.escrow) }
        d.feeOwedAtomic?.let(DisputeRoomRules::feeOwedLine)?.let { Notice(it, x2f.caution) }
    }
    AppealSection(trade, d, DisputeRoomRules.verifiedOutcome(d, trust), nowMs, room, writing, onWriting, onAppeal)
    if (shown) Text(DisputeRoomRules.rulingCopy(d, trade).footer, fontSize = 12.sp, color = x2f.inkMuted)
}

/** DisputeRuling.tsx AppealSection. [outcome] is the verified outcome, or null (then no lien sentence). */
@Composable
private fun AppealSection(
    trade: TradeViewDto,
    d: DisputeViewDto,
    outcome: String?,
    nowMs: Long,
    room: DisputeRoomState,
    writing: Boolean,
    onWriting: (Boolean) -> Unit,
    onAppeal: suspend (String) -> LiveActionResult,
) {
    val x2f = LocalX2fColors.current
    val scope = rememberCoroutineScope()
    var why by rememberSaveable(trade.code) { mutableStateOf("") }
    val other = DisputeRoomRules.nameOf(trade)
    val a = DisputeRoomRules.appeal(d, trade.role, other, nowMs, outcome)
    // A refusal shows with the form; one that arrives once the form is gone shows here.
    if (!(a is Appeal.Open && writing)) room.appealError?.let { Text(it, fontSize = 13.sp, color = x2f.danger) }
    when (a) {
        is Appeal.Sent -> Card(border = x2f.line) {
            Text(a.text, fontSize = 14.sp, color = x2f.ink)
            a.waiting?.let { Text(it, fontSize = 13.sp, color = x2f.inkMuted) }
        }
        Appeal.Final -> Text("This ruling is final.", fontSize = 13.sp, color = x2f.inkMuted) // COPY-UNSIGNED
        is Appeal.Closed -> Card(border = x2f.line) {
            Text("Appeal window", fontSize = 16.sp, fontWeight = FontWeight.SemiBold, color = x2f.ink)
            Text("The appeal window closed on ${a.closedAt}.", fontSize = 13.sp, color = x2f.inkMuted) // COPY-UNSIGNED
        }
        is Appeal.Open -> Card(border = x2f.line) {
            Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween) {
                Text("Appeal window", fontSize = 16.sp, fontWeight = FontWeight.SemiBold, color = x2f.ink)
                Text("Open · ${DisputeRoomRules.durationText(a.untilMs - nowMs)} left", fontFamily = FontFamily.Monospace, fontSize = 12.sp, color = x2f.good)
            }
            Text(DisputeRoomRules.appealWindowText(a.untilMs, a.hours, outcome, trade.role, other), fontSize = 13.sp, color = x2f.inkMuted)
            if (writing) {
                Text("Why should it be looked at again?", fontSize = 15.sp, fontWeight = FontWeight.SemiBold, color = x2f.ink)
                OutlinedTextField(
                    value = why,
                    onValueChange = { why = it.take(DisputeRoomRules.APPEAL_MAX) },
                    minLines = 3,
                    enabled = !room.appealing,
                    placeholder = { Text("What the moderator missed, and any new evidence", color = x2f.inkMuted, fontSize = 13.sp) },
                    modifier = Modifier.fillMaxWidth(),
                )
                Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    OutlinedButton(onClick = { onWriting(false); why = "" }, modifier = Modifier.weight(1f), shape = RoundedCornerShape(10.dp)) {
                        Text("Cancel", color = x2f.ink)
                    }
                    Button(
                        onClick = {
                            if (!DisputeRoomRules.appealReady(why) || room.appealing) return@Button
                            scope.launch {
                                if (onAppeal(why) == LiveActionResult.Done) {
                                    onWriting(false)
                                    why = ""
                                }
                            }
                        },
                        enabled = DisputeRoomRules.appealReady(why) && !room.appealing,
                        modifier = Modifier.weight(1f),
                        shape = RoundedCornerShape(10.dp),
                        colors = ButtonDefaults.buttonColors(containerColor = x2f.monero, contentColor = x2f.onMonero),
                    ) {
                        Text("Send appeal", fontWeight = FontWeight.SemiBold)
                    }
                }
                room.appealError?.let { Text(it, fontSize = 13.sp, color = x2f.danger) }
            } else {
                OutlinedButton(onClick = { onWriting(true) }, shape = RoundedCornerShape(10.dp)) {
                    Text("Appeal this ruling", color = x2f.ink)
                }
            }
        }
    }
}

/** DoNotPay.tsx: "I've paid" paused with the line under it, and the alert that opens at once. */
@Composable
private fun DoNotPayBlock(trade: TradeViewDto) {
    val x2f = LocalX2fColors.current
    var open by rememberSaveable(trade.code) { mutableStateOf(true) }
    val opener = DisputeRoomRules.openerOf(trade)
    val p = DisputeRoomRules.DoNotPay
    OutlinedButton(onClick = {}, enabled = false, modifier = Modifier.fillMaxWidth(), shape = RoundedCornerShape(10.dp)) {
        Text("I've paid", color = x2f.inkMuted)
    }
    Text(p.paused(opener), fontSize = 13.sp, color = x2f.danger)
    if (open) {
        AlertDialog(
            onDismissRequest = { open = false },
            containerColor = x2f.surface,
            title = {
                Column {
                    Text(p.EYEBROW, fontSize = 11.sp, letterSpacing = 0.8.sp, color = x2f.danger)
                    Text(p.TITLE, color = x2f.ink)
                }
            },
            text = { Text(p.body(opener, DisputeRoomRules.nameOf(trade), DisputeRoomRules.methodName(trade.methodId)), color = x2f.ink) },
            // The dispute is on this same screen: going to it closes the alert.
            confirmButton = { TextButton(onClick = { open = false }) { Text(p.GOT_IT, color = x2f.ink) } },
            dismissButton = { TextButton(onClick = { open = false }) { Text(p.TO_DISPUTE, color = x2f.escrow) } },
        )
    }
}

@Composable
private fun Card(border: Color, content: @Composable () -> Unit) {
    val x2f = LocalX2fColors.current
    Surface(
        shape = RoundedCornerShape(12.dp),
        color = x2f.surface,
        border = BorderStroke(1.dp, border.copy(alpha = 0.35f)),
        modifier = Modifier.fillMaxWidth(),
    ) {
        Column(modifier = Modifier.padding(14.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) { content() }
    }
}

@Composable
private fun Pill(text: String, tint: Color) {
    Surface(shape = RoundedCornerShape(999.dp), color = tint.copy(alpha = 0.16f)) {
        Text(text, fontSize = 12.sp, fontWeight = FontWeight.SemiBold, color = tint, modifier = Modifier.padding(horizontal = 10.dp, vertical = 4.dp))
    }
}

@Composable
private fun Notice(text: String, tint: Color) {
    Surface(shape = RoundedCornerShape(10.dp), color = tint.copy(alpha = 0.13f), modifier = Modifier.fillMaxWidth()) {
        Text(text, fontSize = 13.sp, color = LocalX2fColors.current.ink, modifier = Modifier.padding(12.dp))
    }
}
