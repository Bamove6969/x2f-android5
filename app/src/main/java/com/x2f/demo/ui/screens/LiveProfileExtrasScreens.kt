package com.x2f.demo.ui.screens

import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.selection.SelectionContainer
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Checkbox
import androidx.compose.material3.CheckboxDefaults
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.OutlinedTextFieldDefaults
import androidx.compose.material3.Switch
import androidx.compose.material3.SwitchDefaults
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
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.semantics.stateDescription
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.x2f.demo.core.state.BadgeCopy
import com.x2f.demo.core.state.BadgeLevel
import com.x2f.demo.core.state.BadgeSettingsFlow
import com.x2f.demo.core.state.CantDoSheet
import com.x2f.demo.core.state.NOTE_MAX
import com.x2f.demo.core.state.NotesCopy
import com.x2f.demo.core.state.NotesLoad
import com.x2f.demo.core.state.PublicRecordFlow
import com.x2f.demo.core.state.PublicRecordLoad
import com.x2f.demo.core.state.RecordCopy
import com.x2f.demo.core.state.RecordExportFlow
import com.x2f.demo.core.state.TraderNotesFlow
import com.x2f.demo.core.state.badgeFromApi
import com.x2f.demo.core.state.formatDateTimeUtc
import com.x2f.demo.core.state.notesCantDoText
import com.x2f.demo.core.state.notesCantDoTitle
import com.x2f.demo.ui.components.BadgeChips
import com.x2f.demo.ui.components.BadgeSeal
import com.x2f.demo.ui.components.CantDoThat
import com.x2f.demo.ui.components.X2fCard
import com.x2f.demo.ui.components.X2fPrimaryButton
import com.x2f.demo.ui.components.X2fScreenHeader
import com.x2f.demo.ui.components.X2fSecondaryButton
import com.x2f.demo.ui.theme.LocalX2fColors
import java.time.LocalDate
import java.time.ZoneOffset

@Composable
private fun fieldColors() = LocalX2fColors.current.let { x2f ->
    OutlinedTextFieldDefaults.colors(
        focusedTextColor = x2f.ink,
        unfocusedTextColor = x2f.ink,
        focusedBorderColor = x2f.monero,
        unfocusedBorderColor = x2f.line,
        cursorColor = x2f.monero,
    )
}

// ── TraderNotes.tsx ─────────────────────────────────────────────

/**
 * TraderNotes.tsx: "Private notes on <name>" as a closed disclosure; opening it reads the notes (with `notes-view`),
 * shows the add box (with `notes-add`) and, for the account owner only, Delete with its question. Nothing at all for a
 * session that may neither read nor add.
 */
@Composable
fun TraderNotesPanel(flow: TraderNotesFlow, name: String, onLink: ((String) -> Unit)? = null) {
    if (!flow.shown) return
    val x2f = LocalX2fColors.current
    val s by flow.state.collectAsState()
    val access = flow.access
    X2fCard {
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .clickable(role = Role.Button) { flow.toggle() }
                .semantics { stateDescription = if (s.open) "Expanded" else "Collapsed" }
                .padding(vertical = 8.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Text(NotesCopy.summary(name), color = x2f.ink, fontWeight = FontWeight.SemiBold, fontSize = 15.sp, modifier = Modifier.weight(1f))
            Text(if (s.open) "▴" else "▾", color = x2f.inkMuted)
        }
        if (!s.open) return@X2fCard
        Column(verticalArrangement = Arrangement.spacedBy(10.dp)) {
            Text(NotesCopy.PRIVACY, color = x2f.inkMuted, fontSize = 13.sp)
            val load = s.load
            if (access.view && load == NotesLoad.Loading) Text(NotesCopy.LOADING, color = x2f.inkMuted, fontSize = 13.sp)
            if (access.view && load == NotesLoad.Failed && s.cantDo == null) {
                Text(NotesCopy.LOAD_FAILED, color = x2f.danger, fontSize = 13.sp)
                X2fSecondaryButton(NotesCopy.RETRY, onClick = { flow.reload() }, modifier = Modifier.fillMaxWidth())
            }
            if (access.view && load is NotesLoad.Ok) {
                if (load.notes.isEmpty()) {
                    Text(NotesCopy.NONE, color = x2f.inkMuted, fontSize = 13.sp)
                } else {
                    load.notes.forEach { n ->
                        Column(modifier = Modifier.fillMaxWidth()) {
                            Text(n.text, color = x2f.ink, fontSize = 14.sp)
                            Text(NotesCopy.by(n.by, n.byLead, n.at), color = x2f.inkMuted, fontSize = 12.sp)
                            if (access.remove) {
                                if (s.asking == n.id) {
                                    Text(NotesCopy.DELETE_ASK, color = x2f.ink, fontSize = 13.sp)
                                    Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                                        TextButton(onClick = { flow.delete(n.id) }, enabled = !s.busy) { Text(NotesCopy.DELETE_YES, color = x2f.danger) }
                                        TextButton(onClick = { flow.keep() }) { Text(NotesCopy.DELETE_NO, color = x2f.inkMuted) }
                                    }
                                } else {
                                    val label = NotesCopy.deleteLabel(formatDateTimeUtc(n.at))
                                    TextButton(onClick = { flow.askDelete(n.id) }, modifier = Modifier.semantics { contentDescription = label }) {
                                        Text(NotesCopy.DELETE, color = x2f.inkMuted)
                                    }
                                }
                            }
                        }
                    }
                }
            }
            if (access.add) {
                OutlinedTextField(
                    value = s.text,
                    onValueChange = { flow.setText(it) },
                    label = { Text(NotesCopy.ADD_LABEL) },
                    supportingText = { Text(NotesCopy.addHint(NOTE_MAX)) },
                    minLines = 3,
                    colors = fieldColors(),
                    modifier = Modifier.fillMaxWidth(),
                )
                X2fSecondaryButton(NotesCopy.SAVE, onClick = { flow.save() }, enabled = !s.busy, modifier = Modifier.fillMaxWidth())
            }
            s.error?.let { Text(it, color = x2f.danger, fontSize = 13.sp) }
            if (s.said.isNotEmpty()) Text(s.said, color = x2f.ink, fontSize = 13.sp)
        }
    }
    s.cantDo?.let { c ->
        CantDoThat(CantDoSheet(notesCantDoTitle(c.code), notesCantDoText(c.code, c.max), c.code), onClose = { flow.cantDoClosed() }, onLink = onLink)
    }
}

// ── BadgeSettings.tsx ───────────────────────────────────────────

/** Settings → Your badges (BadgeSettings.tsx): the preview, the earned badges with where each shows, the next milestones. */
@OptIn(ExperimentalLayoutApi::class)
@Composable
fun LiveBadgeSettingsScreen(flow: BadgeSettingsFlow, name: String, onBack: () -> Unit, modifier: Modifier = Modifier) {
    val x2f = LocalX2fColors.current
    val s by flow.state.collectAsState()
    Column(
        modifier = modifier.fillMaxSize().verticalScroll(rememberScrollState()).padding(16.dp),
        verticalArrangement = Arrangement.spacedBy(12.dp),
    ) {
        X2fScreenHeader(title = BadgeCopy.TITLE, onBack = onBack)
        s.error?.let { e ->
            Text(e, color = x2f.danger, fontSize = 13.sp)
            if (e == BadgeCopy.LOAD_FAILED) X2fPrimaryButton(NotesCopy.RETRY, onClick = { flow.start() }, modifier = Modifier.fillMaxWidth())
        }
        val settings = s.settings ?: return@Column
        X2fCard {
            Text(BadgeCopy.PREVIEW, color = x2f.ink, fontWeight = FontWeight.SemiBold, fontSize = 16.sp)
            Text(name, color = x2f.ink, fontSize = 14.sp)
            BadgeChips(name, s.shown, s.featuredDrawn)
            Text(BadgeCopy.featuredCount(settings.featured.size), color = x2f.inkMuted, fontSize = 13.sp)
        }
        Text(s.notice.orEmpty(), color = x2f.ink, fontSize = 13.sp)
        X2fCard {
            Text(BadgeCopy.EARNED, color = x2f.ink, fontWeight = FontWeight.SemiBold, fontSize = 16.sp)
            if (settings.earned.isEmpty()) Text(BadgeCopy.NONE, color = x2f.inkMuted, fontSize = 13.sp)
            settings.earned.forEach { e ->
                val b = badgeFromApi(e.id) ?: return@forEach
                Column(verticalArrangement = Arrangement.spacedBy(8.dp), modifier = Modifier.padding(vertical = 6.dp)) {
                    Row(horizontalArrangement = Arrangement.spacedBy(12.dp), verticalAlignment = Alignment.CenterVertically) {
                        BadgeSeal(b, 40)
                        Column {
                            Text(b.name, color = x2f.ink, fontWeight = FontWeight.SemiBold, fontSize = 14.sp)
                            Text(b.meaning, color = x2f.inkMuted, fontSize = 13.sp)
                        }
                    }
                    if (flow.choosable(e.id)) {
                        val group = BadgeCopy.levelsLabel(b.name)
                        FlowRow(
                            horizontalArrangement = Arrangement.spacedBy(6.dp),
                            modifier = Modifier.semantics { contentDescription = group },
                        ) {
                            BadgeLevel.entries.forEach { l ->
                                val on = l == e.level
                                Text(
                                    l.label,
                                    color = if (on) x2f.onMonero else x2f.ink,
                                    fontSize = 13.sp,
                                    modifier = Modifier
                                        .border(1.dp, if (on) x2f.monero else x2f.line, RoundedCornerShape(8.dp))
                                        .background(if (on) x2f.monero else x2f.surface, RoundedCornerShape(8.dp))
                                        .clickable(role = Role.RadioButton, enabled = s.busy == null) { flow.choose(e.id, l) }
                                        .semantics { stateDescription = if (on) "Selected" else "Not selected" }
                                        .padding(horizontal = 12.dp, vertical = 10.dp),
                                )
                            }
                        }
                    }
                }
            }
        }
        if (settings.nextMilestones.isNotEmpty()) {
            X2fCard {
                Text(BadgeCopy.NEXT, color = x2f.ink, fontWeight = FontWeight.SemiBold, fontSize = 16.sp)
                settings.nextMilestones.forEach { m ->
                    Row(modifier = Modifier.fillMaxWidth()) {
                        Text(m.label, color = x2f.ink, fontSize = 13.sp, modifier = Modifier.weight(1f))
                        Text(BadgeCopy.progress(m.have, m.need), color = x2f.inkMuted, fontFamily = FontFamily.Monospace, fontSize = 13.sp)
                    }
                }
            }
        }
        Text(BadgeCopy.NEW_FIXED, color = x2f.inkMuted, fontSize = 13.sp)
    }
}

// ── Record.tsx ──────────────────────────────────────────────────

/** Settings → Signed record (Record.tsx `RecordExport`): make it, save the file as it came, Show on my profile. */
@Composable
fun LiveRecordExportScreen(flow: RecordExportFlow, onBack: () -> Unit, modifier: Modifier = Modifier) {
    val x2f = LocalX2fColors.current
    val s by flow.state.collectAsState()
    val context = LocalContext.current
    var saveFailed by remember { mutableStateOf(false) }
    // The file is written byte for byte as the API sent it, so the X2F signature still checks.
    val save = rememberLauncherForActivityResult(ActivityResultContracts.CreateDocument("text/plain")) { uri ->
        val text = flow.state.value.text
        if (uri != null && text != null) {
            saveFailed = runCatching {
                context.contentResolver.openOutputStream(uri, "wt")?.use { it.write(text.toByteArray(Charsets.UTF_8)) } ?: error("no stream")
            }.isFailure
        }
    }
    Column(
        modifier = modifier.fillMaxSize().verticalScroll(rememberScrollState()).padding(16.dp),
        verticalArrangement = Arrangement.spacedBy(12.dp),
    ) {
        X2fScreenHeader(title = RecordCopy.TITLE, onBack = onBack)
        X2fCard {
            Column(verticalArrangement = Arrangement.spacedBy(10.dp)) {
                Text(RecordCopy.INTRO, color = x2f.ink, fontSize = 14.sp)
                Row(verticalAlignment = Alignment.CenterVertically, modifier = Modifier.clickable(role = Role.Checkbox) { flow.setWithPgp(!s.withPgp) }) {
                    Checkbox(
                        checked = s.withPgp,
                        onCheckedChange = { flow.setWithPgp(it) },
                        colors = CheckboxDefaults.colors(checkedColor = x2f.monero, checkmarkColor = x2f.onMonero, uncheckedColor = x2f.line),
                    )
                    Text(RecordCopy.INCLUDE_PGP, color = x2f.ink, fontSize = 14.sp)
                }
                Text(RecordCopy.INCLUDE_PGP_NOTE, color = x2f.inkMuted, fontSize = 13.sp)
                X2fPrimaryButton(RecordCopy.MAKE_RECORD, onClick = { flow.make() }, enabled = !s.busy, modifier = Modifier.fillMaxWidth())
                s.error?.let { Text(it, color = x2f.danger, fontSize = 13.sp) }
                val text = s.text
                if (text != null) {
                    Text(RecordCopy.READY, color = x2f.ink, fontSize = 14.sp)
                    X2fSecondaryButton(
                        RecordCopy.SAVE,
                        onClick = { save.launch(RecordCopy.fileName(LocalDate.now(ZoneOffset.UTC).toString())) },
                        modifier = Modifier.fillMaxWidth(),
                    )
                    if (saveFailed) Text(RecordCopy.FAILED, color = x2f.danger, fontSize = 13.sp)
                    SelectionContainer {
                        Text(text, color = x2f.ink, fontFamily = FontFamily.Monospace, fontSize = 11.sp, modifier = Modifier.border(1.dp, x2f.line, RoundedCornerShape(8.dp)).padding(10.dp))
                    }
                }
                Text(RecordCopy.PGP_HINT, color = x2f.inkMuted, fontSize = 13.sp)
            }
        }
        X2fCard {
            Row(verticalAlignment = Alignment.CenterVertically) {
                Text(RecordCopy.SHOW, color = x2f.ink, fontSize = 14.sp, modifier = Modifier.weight(1f))
                Switch(
                    checked = s.shown == true,
                    enabled = s.shown != null,
                    onCheckedChange = { flow.toggleShown() },
                    colors = SwitchDefaults.colors(
                        checkedThumbColor = x2f.onMonero,
                        checkedTrackColor = x2f.monero,
                        uncheckedThumbColor = x2f.inkMuted,
                        uncheckedTrackColor = x2f.surfaceRaised,
                        uncheckedBorderColor = x2f.line,
                    ),
                )
            }
            Text(RecordCopy.SHOW_NOTE, color = x2f.inkMuted, fontSize = 13.sp)
        }
    }
}

/**
 * `/u/:name/record` (Record.tsx `PublicRecord`): the public copy, as X2F signed it, then the trader's name back to the
 * profile. The web's "Check a signed record" (/verify) is not on Android yet: checking needs an OpenPGP library.
 */
@Composable
fun LivePublicRecordScreen(flow: PublicRecordFlow, name: String, onOpenProfile: () -> Unit, onBack: () -> Unit, modifier: Modifier = Modifier) {
    val x2f = LocalX2fColors.current
    val load by flow.state.collectAsState()
    Column(
        modifier = modifier.fillMaxSize().verticalScroll(rememberScrollState()).padding(16.dp),
        verticalArrangement = Arrangement.spacedBy(12.dp),
    ) {
        X2fScreenHeader(title = RecordCopy.publicTitle(name), onBack = onBack)
        when (val l = load) {
            PublicRecordLoad.Loading -> Unit
            PublicRecordLoad.Missing -> Text(RecordCopy.PUBLIC_MISSING, color = x2f.inkMuted, fontSize = 14.sp)
            is PublicRecordLoad.Ok -> X2fCard {
                Text(RecordCopy.PUBLIC_NOTE, color = x2f.inkMuted, fontSize = 13.sp)
                SelectionContainer {
                    Text(l.text, color = x2f.ink, fontFamily = FontFamily.Monospace, fontSize = 11.sp)
                }
            }
        }
        TextButton(onClick = onOpenProfile) { Text(name, color = x2f.monero) }
    }
}
