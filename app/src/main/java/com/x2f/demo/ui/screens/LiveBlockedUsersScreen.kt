package com.x2f.demo.ui.screens

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.OutlinedTextFieldDefaults
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.x2f.demo.core.state.BLOCK_NOTE_MAX
import com.x2f.demo.core.state.BlockedCopy
import com.x2f.demo.core.state.BlockedRow
import com.x2f.demo.core.state.BlockedUsersViewModel
import com.x2f.demo.ui.components.X2fCard
import com.x2f.demo.ui.components.X2fScreenHeader
import com.x2f.demo.ui.components.X2fSecondaryButton
import com.x2f.demo.ui.theme.LocalX2fColors

/**
 * Settings, Blocked users, live (web screens/settings/Blocked.tsx): what blocking does, then the people I
 * blocked with when, my private note (Add a note / Edit note, Save, Cancel) and Unblock, which keeps the row
 * with Undo. Signed out, it asks to log in.
 */
@Composable
fun LiveBlockedUsersScreen(vm: BlockedUsersViewModel, signedIn: Boolean, onLogIn: () -> Unit, onBack: () -> Unit, modifier: Modifier = Modifier) {
    val x2f = LocalX2fColors.current
    val s by vm.state.collectAsState()
    Column(
        modifier = modifier.fillMaxSize().verticalScroll(rememberScrollState()).padding(16.dp),
        verticalArrangement = Arrangement.spacedBy(12.dp),
    ) {
        X2fScreenHeader(title = BlockedCopy.TITLE, subtitle = "Settings", onBack = onBack)
        X2fCard {
            Text(BlockedCopy.WHAT_TITLE, color = x2f.ink, fontWeight = FontWeight.SemiBold)
            BlockedCopy.WHAT.forEach { Text("• $it", color = x2f.ink, fontSize = 14.sp) }
            Text(BlockedCopy.WHAT_NOTE, color = x2f.inkMuted, fontSize = 13.sp)
        }
        X2fCard {
            if (!signedIn) {
                Text(BlockedCopy.SIGNED_OUT, color = x2f.inkMuted, fontSize = 14.sp)
                X2fSecondaryButton("Log in", onClick = onLogIn)
            }
            if (s.loadFailed) {
                Text(BlockedCopy.LOAD_FAILED, color = x2f.danger, fontSize = 13.sp)
                X2fSecondaryButton("Try again", onClick = vm::load)
            }
            s.error?.let { Text(it, color = x2f.danger, fontSize = 13.sp) }
            // Always there, so a screen reader reads it when its text changes (role="status").
            Text(
                s.said,
                color = x2f.inkMuted,
                fontSize = 13.sp,
                modifier = Modifier.semantics { liveRegion = LiveRegionMode.Polite },
            )
            val rows = s.rows
            if (rows != null && rows.isEmpty()) Text(BlockedCopy.EMPTY, color = x2f.inkMuted, fontSize = 14.sp)
            if (!rows.isNullOrEmpty()) {
                Text(BlockedCopy.count(s.still), color = x2f.ink, fontWeight = FontWeight.SemiBold)
                rows.forEachIndexed { i, r ->
                    if (i > 0) HorizontalDivider(color = x2f.line)
                    BlockedRowView(r, busy = s.busy != null, onToggle = { vm.toggle(r.tradeTag) }, save = vm::saveNote)
                }
            }
        }
    }
}

@Composable
private fun BlockedRowView(r: BlockedRow, busy: Boolean, onToggle: () -> Unit, save: (String, String, (Boolean) -> Unit) -> Unit) {
    val x2f = LocalX2fColors.current
    Row(modifier = Modifier.fillMaxWidth().padding(vertical = 6.dp), verticalAlignment = Alignment.Top) {
        Column(modifier = Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(4.dp)) {
            Text(r.tradeTag, color = x2f.ink, fontFamily = FontFamily.Monospace, fontWeight = FontWeight.SemiBold)
            Text(if (r.unblocked) BlockedCopy.UNBLOCKED_ROW else BlockedCopy.blockedOn(r.blockedAt), color = x2f.inkMuted, fontSize = 12.sp)
            if (!r.unblocked) BlockNote(r.tradeTag, r.note, save)
        }
        androidx.compose.foundation.layout.Spacer(Modifier.width(8.dp))
        // Not disabled while another row is busy (web: aria-disabled), so focus stays; the VM ignores the tap.
        OutlinedButton(
            onClick = { if (!busy) onToggle() },
            modifier = Modifier.semantics {
                contentDescription = if (r.unblocked) BlockedCopy.undo(r.tradeTag) else BlockedCopy.unblock(r.tradeTag)
            },
        ) {
            Text(if (r.unblocked) BlockedCopy.UNDO_BUTTON else BlockedCopy.UNBLOCK_BUTTON, color = x2f.ink)
        }
    }
}

/** Blocked.tsx `BlockNote`: the note shown, or edited in place (Save stores it; Cancel keeps it as it was). */
@Composable
private fun BlockNote(name: String, note: String?, save: (String, String, (Boolean) -> Unit) -> Unit) {
    val x2f = LocalX2fColors.current
    var editing by remember(name) { mutableStateOf(false) }
    var text by remember(name) { mutableStateOf("") }
    var saving by remember(name) { mutableStateOf(false) }
    if (editing) {
        OutlinedTextField(
            value = text,
            onValueChange = { text = it.take(BLOCK_NOTE_MAX) },
            label = { Text(BlockedCopy.noteLabel(name)) },
            minLines = 3,
            colors = OutlinedTextFieldDefaults.colors(
                focusedTextColor = x2f.ink,
                unfocusedTextColor = x2f.ink,
                focusedBorderColor = x2f.monero,
                unfocusedBorderColor = x2f.line,
                cursorColor = x2f.monero,
            ),
            modifier = Modifier.fillMaxWidth(),
        )
        Text(BlockedCopy.NOTE_PRIVATE, color = x2f.inkMuted, fontSize = 12.sp)
        Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            OutlinedButton(
                onClick = {
                    if (!saving) {
                        saving = true
                        save(name, text) { ok ->
                            saving = false
                            if (ok) editing = false
                        }
                    }
                },
                modifier = Modifier.semantics { contentDescription = BlockedCopy.noteSaveFor(name) },
            ) { Text(BlockedCopy.NOTE_SAVE, color = x2f.ink) }
            TextButton(onClick = { editing = false }) { Text(BlockedCopy.NOTE_CANCEL, color = x2f.inkMuted) }
        }
        return
    }
    if (note != null) {
        Text(note, color = x2f.ink, fontSize = 13.sp)
        Text(BlockedCopy.NOTE_PRIVATE, color = x2f.inkMuted, fontSize = 12.sp)
        Text(BlockedCopy.NOTE_GOES_ON_UNBLOCK, color = x2f.inkMuted, fontSize = 12.sp)
    }
    TextButton(onClick = {
        text = note ?: ""
        editing = true
    }) { Text(if (note == null) BlockedCopy.NOTE_ADD else BlockedCopy.NOTE_EDIT, color = x2f.inkMuted) }
}
