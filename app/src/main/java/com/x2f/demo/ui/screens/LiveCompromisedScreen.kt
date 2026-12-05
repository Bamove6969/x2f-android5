package com.x2f.demo.ui.screens

import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Checkbox
import androidx.compose.material3.CheckboxDefaults
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.OutlinedTextFieldDefaults
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalUriHandler
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.KeyboardCapitalization
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.x2f.demo.core.state.COMPROMISED_METHODS
import com.x2f.demo.core.state.COMPROMISED_METHOD_LABEL
import com.x2f.demo.core.state.CompromisedCopy
import com.x2f.demo.core.state.CompromisedStep
import com.x2f.demo.core.state.CompromisedViewModel
import com.x2f.demo.core.state.compromisedTicketLabel
import com.x2f.demo.ui.components.CantDoThat
import com.x2f.demo.ui.components.X2fCard
import com.x2f.demo.ui.components.X2fPrimaryButton
import com.x2f.demo.ui.components.X2fScreenHeader
import com.x2f.demo.ui.components.X2fSecondaryButton
import com.x2f.demo.ui.theme.LocalX2fColors

/**
 * "My account has been compromised" in live mode (web screens/auth/Compromised.tsx), opened from the live
 * log-in without a session. The form has no field for a secret; colours only from LocalX2fColors.
 */
@Composable
fun LiveCompromisedScreen(vm: CompromisedViewModel, onBack: () -> Unit, modifier: Modifier = Modifier) {
    val x2f = LocalX2fColors.current
    val s by vm.state.collectAsState()
    val f = s.form
    Column(
        modifier = modifier.fillMaxSize().verticalScroll(rememberScrollState()).padding(16.dp),
        verticalArrangement = Arrangement.spacedBy(12.dp),
    ) {
        when (val step = s.step) {
            is CompromisedStep.Frozen -> {
                X2fScreenHeader(title = CompromisedCopy.FROZEN_LABEL, onBack = onBack)
                Text(CompromisedCopy.frozenTitle(f.user), color = x2f.ink, fontWeight = FontWeight.SemiBold, fontSize = 20.sp)
                Text(CompromisedCopy.FROZEN_LEAD, color = x2f.inkMuted)
                X2fCard {
                    Text(CompromisedCopy.TICKET, color = x2f.inkMuted, fontSize = 13.sp)
                    Text(compromisedTicketLabel(step.number), color = x2f.ink, fontFamily = FontFamily.Monospace, fontWeight = FontWeight.Bold, fontSize = 18.sp)
                }
                Text(CompromisedCopy.NEXT, color = x2f.ink, fontWeight = FontWeight.SemiBold)
                CompromisedCopy.STEPS.forEachIndexed { i, line -> Text("${i + 1}. $line", color = x2f.ink) }
                Text(CompromisedCopy.REACH, color = x2f.ink, fontWeight = FontWeight.SemiBold)
                val url = step.moderatorUrl
                if (url != null) {
                    val uri = LocalUriHandler.current
                    TextButton(onClick = { runCatching { uri.openUri(url) } }) { Text(CompromisedCopy.CONTACT, color = x2f.moneroInk) }
                } else {
                    Text(CompromisedCopy.NO_CONTACT, color = x2f.inkMuted)
                }
            }
            CompromisedStep.Confirm -> {
                X2fScreenHeader(title = CompromisedCopy.CHECK_LABEL, onBack = { if (!s.busy) vm.edit() })
                Text(CompromisedCopy.confirmTitle(f.user), color = x2f.ink, fontWeight = FontWeight.SemiBold, fontSize = 20.sp)
                CompromisedCopy.EFFECTS.forEach { Text("• $it", color = x2f.ink) }
                Text(CompromisedCopy.TOLD, color = x2f.ink, fontWeight = FontWeight.SemiBold)
                X2fCard {
                    Fact(CompromisedCopy.USERNAME, f.user, mono = true)
                    Fact(CompromisedCopy.STILL_HAVE, f.stillHave)
                    Fact(CompromisedCopy.COMMENT, f.commentShown)
                }
                s.fault?.let { Text(it, color = x2f.danger, modifier = Modifier.semantics { liveRegion = LiveRegionMode.Polite }) }
                X2fSecondaryButton(CompromisedCopy.YES, onClick = vm::freeze, accent = x2f.danger, enabled = !s.busy, modifier = Modifier.fillMaxWidth())
                TextButton(onClick = vm::edit, enabled = !s.busy) { Text(CompromisedCopy.EDIT, color = x2f.inkMuted) }
            }
            CompromisedStep.Form -> {
                X2fScreenHeader(title = CompromisedCopy.TITLE, onBack = onBack)
                Text(CompromisedCopy.LEAD, color = x2f.inkMuted)
                val fieldColors = OutlinedTextFieldDefaults.colors(
                    focusedTextColor = x2f.ink,
                    unfocusedTextColor = x2f.ink,
                    focusedBorderColor = x2f.monero,
                    unfocusedBorderColor = x2f.line,
                    focusedLabelColor = x2f.inkMuted,
                    unfocusedLabelColor = x2f.inkMuted,
                    cursorColor = x2f.monero,
                )
                OutlinedTextField(
                    value = f.name,
                    onValueChange = vm::setName,
                    label = { Text(CompromisedCopy.USERNAME) },
                    singleLine = true,
                    keyboardOptions = KeyboardOptions(capitalization = KeyboardCapitalization.None, autoCorrectEnabled = false),
                    colors = fieldColors,
                    modifier = Modifier.fillMaxWidth(),
                )
                Text(CompromisedCopy.METHODS, color = x2f.ink, fontWeight = FontWeight.SemiBold)
                Text(CompromisedCopy.METHODS_HINT, color = x2f.inkMuted, fontSize = 13.sp)
                COMPROMISED_METHODS.forEach { m ->
                    CheckRow(COMPROMISED_METHOD_LABEL.getValue(m), m in f.have) { vm.toggle(m, it) }
                }
                CheckRow(CompromisedCopy.NONE, f.none, vm::pickNone)
                OutlinedTextField(
                    value = f.note,
                    onValueChange = vm::setNote,
                    label = { Text(CompromisedCopy.NOTE) },
                    placeholder = { Text(CompromisedCopy.NOTE_PLACEHOLDER, color = x2f.inkMuted) },
                    minLines = 4,
                    keyboardOptions = KeyboardOptions(capitalization = KeyboardCapitalization.Sentences),
                    colors = fieldColors,
                    modifier = Modifier.fillMaxWidth(),
                )
                f.hint?.let { Text(it, color = x2f.inkMuted, fontSize = 13.sp, modifier = Modifier.semantics { liveRegion = LiveRegionMode.Polite }) }
                X2fPrimaryButton(CompromisedCopy.SEND, onClick = vm::next, enabled = f.hint == null, modifier = Modifier.fillMaxWidth())
                TextButton(onClick = onBack) { Text(CompromisedCopy.BACK, color = x2f.moneroInk) }
            }
        }
    }
    s.refusal?.let { CantDoThat(it, onClose = vm::closeRefusal) }
}

@Composable
private fun CheckRow(title: String, checked: Boolean, onChange: (Boolean) -> Unit) {
    val x2f = LocalX2fColors.current
    Row(verticalAlignment = Alignment.CenterVertically, modifier = Modifier.fillMaxWidth().clickable { onChange(!checked) }) {
        Checkbox(checked = checked, onCheckedChange = onChange, colors = CheckboxDefaults.colors(checkedColor = x2f.monero, uncheckedColor = x2f.inkMuted, checkmarkColor = x2f.onMonero))
        Text(title, color = x2f.ink)
    }
}

@Composable
private fun Fact(key: String, value: String, mono: Boolean = false) {
    val x2f = LocalX2fColors.current
    Column(modifier = Modifier.padding(vertical = 4.dp)) {
        Text(key, color = x2f.inkMuted, fontSize = 12.sp)
        Text(value, color = x2f.ink, fontFamily = if (mono) FontFamily.Monospace else null)
    }
}
