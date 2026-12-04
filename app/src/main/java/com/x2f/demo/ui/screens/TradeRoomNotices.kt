package com.x2f.demo.ui.screens

import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.Checkbox
import androidx.compose.material3.CheckboxDefaults
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.x2f.demo.core.security.EscrowOutcome
import com.x2f.demo.core.state.ReleaseWarningCopy
import com.x2f.demo.core.state.SELF_DESTRUCTED_TEXT
import com.x2f.demo.ui.theme.LocalX2fColors

/*
 * The trade room's small web ports: the self-destruct line and the self-destructed room (web SelfDestruct.tsx), and the
 * seller's release warning (web ReleaseWarning.tsx). Colours only from LocalX2fColors.
 */

/** What the live room needs for the release warning (ReleaseWarnings in core/state/TradeWarnings.kt). */
class ReleaseWarningHook(
    /** The completed hold must open the warning first. */
    val due: (outcome: EscrowOutcome, needsConfirmation: Boolean) -> Boolean,
    val copy: ReleaseWarningCopy,
    /** "It's in my account" (with the tick); the release then goes on. */
    val ack: (dontShow: Boolean) -> Unit,
) {
    /**
     * The card's "It's in my account" (review N3, web `open={warnOpen && warnDue}`): the seller's answer is kept and the
     * release goes on (true) only while the release is still enabled and the warning still due; otherwise nothing.
     */
    fun confirm(dontShow: Boolean, releaseEnabled: Boolean, outcome: EscrowOutcome, needsConfirmation: Boolean): Boolean {
        if (!releaseEnabled || !due(outcome, needsConfirmation)) return false
        ack(dontShow)
        return true
    }
}

/** Web `SelfDestructNotice`: the date the trade self-destructs (a plain note, as the web's `x2f-note`). */
@Composable
internal fun SelfDestructNotice(text: String) {
    val x2f = LocalX2fColors.current
    Text(text = text, color = x2f.inkMuted, fontSize = 13.sp)
}

/** Web `SelfDestructed`: shown in place of the trade once its date has passed and this device's copies are gone. */
@Composable
internal fun SelfDestructedRoom(modifier: Modifier = Modifier) {
    val x2f = LocalX2fColors.current
    Column(modifier = modifier.fillMaxSize().background(x2f.ground).padding(16.dp)) {
        Text(
            text = SELF_DESTRUCTED_TEXT,
            color = x2f.inkMuted,
            fontSize = 14.sp,
            modifier = Modifier.semantics { liveRegion = LiveRegionMode.Polite },
        )
    }
}

/**
 * Web ReleaseWarning: "Before you release / Is the … really in your account?", with the "Do not show again" tick. Drawn
 * in the room itself, not in a dialog window, so the room's FLAG_SECURE covers it too.
 */
@Composable
internal fun ReleaseWarningCard(copy: ReleaseWarningCopy, onOk: (dontShow: Boolean) -> Unit, onBack: () -> Unit) {
    val x2f = LocalX2fColors.current
    var dontShow by remember { mutableStateOf(false) }
    run {
        Surface(
            shape = RoundedCornerShape(16.dp),
            color = x2f.surface,
            border = BorderStroke(1.dp, x2f.caution.copy(alpha = 0.45f)),
            modifier = Modifier.fillMaxWidth(),
        ) {
            Column(modifier = Modifier.padding(18.dp), verticalArrangement = Arrangement.spacedBy(10.dp)) {
                Text(text = copy.eyebrow.uppercase(), fontSize = 11.sp, fontWeight = FontWeight.SemiBold, letterSpacing = 0.8.sp, color = x2f.caution)
                Text(text = copy.title, fontSize = 20.sp, fontWeight = FontWeight.Bold, color = x2f.ink)
                Text(text = copy.strong, fontSize = 14.sp, fontWeight = FontWeight.SemiBold, color = x2f.ink)
                Text(text = copy.check, fontSize = 14.sp, color = x2f.ink)
                Text(text = copy.finality, fontSize = 13.sp, color = x2f.inkMuted)
                Row(verticalAlignment = Alignment.CenterVertically) {
                    Checkbox(
                        checked = dontShow,
                        onCheckedChange = { dontShow = it },
                        colors = CheckboxDefaults.colors(checkedColor = x2f.escrow, uncheckedColor = x2f.inkMuted, checkmarkColor = x2f.ground),
                    )
                    Text(text = ReleaseWarningCopy.DONT_SHOW, fontSize = 13.sp, color = x2f.inkMuted)
                }
                Button(
                    onClick = { onOk(dontShow) },
                    modifier = Modifier.fillMaxWidth(),
                    shape = RoundedCornerShape(10.dp),
                    colors = ButtonDefaults.buttonColors(containerColor = x2f.escrow, contentColor = x2f.ground),
                ) {
                    Text(ReleaseWarningCopy.OK, fontWeight = FontWeight.SemiBold)
                }
                OutlinedButton(
                    onClick = onBack,
                    modifier = Modifier.fillMaxWidth(),
                    shape = RoundedCornerShape(10.dp),
                    border = BorderStroke(1.dp, x2f.line.copy(alpha = 0.6f)),
                ) {
                    Text(ReleaseWarningCopy.BACK, color = x2f.ink, fontWeight = FontWeight.SemiBold)
                }
            }
        }
    }
}
