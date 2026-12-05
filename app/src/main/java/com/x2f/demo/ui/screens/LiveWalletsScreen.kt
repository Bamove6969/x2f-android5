package com.x2f.demo.ui.screens

import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Close
import androidx.compose.material3.FilterChip
import androidx.compose.material3.FilterChipDefaults
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.OutlinedTextFieldDefaults
import androidx.compose.material3.RadioButton
import androidx.compose.material3.RadioButtonDefaults
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.text.input.KeyboardCapitalization
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.x2f.demo.core.state.APP_LABELS
import com.x2f.demo.core.state.CantDoSheet
import com.x2f.demo.core.state.EDGE_TIP
import com.x2f.demo.core.state.OwnerOnlyCopy
import com.x2f.demo.core.state.RenameCopy
import com.x2f.demo.core.state.WALLET_LABEL_MAX
import com.x2f.demo.core.state.WALLET_APPS
import com.x2f.demo.core.state.WalletRow
import com.x2f.demo.core.state.WalletsAddCopy
import com.x2f.demo.core.state.WalletsCopy
import com.x2f.demo.core.state.WalletsState
import com.x2f.demo.core.state.WalletsViewModel
import com.x2f.demo.core.state.nameSuggestions
import com.x2f.demo.core.state.popupLines
import com.x2f.demo.core.state.ruleNote
import com.x2f.demo.ui.components.CantDoThat
import com.x2f.demo.ui.components.X2fCard
import com.x2f.demo.ui.components.X2fPrimaryButton
import com.x2f.demo.ui.components.X2fScreenHeader
import com.x2f.demo.ui.components.X2fSecondaryButton
import com.x2f.demo.ui.components.X2fSheet
import com.x2f.demo.ui.theme.LocalX2fColors

/**
 * Settings, Your wallets in live mode (web Wallets.tsx, WalletRename.tsx). Under the WALLETS route, which is in
 * SENSITIVE_ROUTES (FLAG_SECURE): the list shows only address endings; the add form holds the whole address typed. Colours only from LocalX2fColors.
 */
@Composable
fun LiveWalletsScreen(
    vm: WalletsViewModel,
    onBack: () -> Unit,
    /** `?add=1`: every new wallet works now; back to the quote (Wallets.tsx `navigate(returnTo, { replace })`). */
    onDone: () -> Unit = onBack,
    modifier: Modifier = Modifier,
) {
    val x2f = LocalX2fColors.current
    val s by vm.state.collectAsState()
    LaunchedEffect(s.done) { if (s.done) onDone() }
    Column(
        modifier = modifier.fillMaxSize().verticalScroll(rememberScrollState()).padding(16.dp),
        verticalArrangement = Arrangement.spacedBy(12.dp),
    ) {
        X2fScreenHeader(title = WalletsCopy.TITLE, subtitle = "Settings", onBack = onBack)
        Text(WalletsCopy.INTRO, color = x2f.inkMuted, fontSize = 14.sp)
        s.notice?.let {
            Text(it, color = x2f.ink, fontSize = 14.sp, modifier = Modifier.semantics { liveRegion = LiveRegionMode.Polite })
        }
        if (s.loadFailed) {
            Text(WalletsCopy.LOAD_FAILED, color = x2f.danger, fontSize = 13.sp)
            X2fSecondaryButton("Try again", onClick = vm::load)
        }
        val rows = s.rows
        if (!rows.isNullOrEmpty()) {
            X2fCard {
                Text(WalletsCopy.SECTION, color = x2f.inkMuted, fontWeight = FontWeight.SemiBold, fontSize = 13.sp)
                rows.forEachIndexed { i, r ->
                    if (i > 0) HorizontalDivider(color = x2f.line)
                    WalletRowView(r, onMakeDefault = { vm.makeDefault(r.wallet.id) }, onRename = { vm.openRename(r.wallet.id) }, onRemove = { vm.remove(r.wallet.id) })
                }
            }
        }
        if (s.adding) AddForm(vm, s)
        Text(
            s.error.orEmpty(),
            color = x2f.danger,
            fontSize = 13.sp,
            modifier = Modifier.semantics { liveRegion = LiveRegionMode.Polite },
        )
        // The footer's one action (Wallets.tsx WalletsFoot), or the confirm while it is open.
        val confirm = s.confirm
        when {
            confirm != null -> WalletConfirmCard(vm, confirm, rule = s.rule)
            s.adding -> X2fPrimaryButton(WalletsAddCopy.save(s.count), onClick = vm::save, enabled = s.canSave, modifier = Modifier.fillMaxWidth())
            else -> X2fPrimaryButton(WalletsAddCopy.ADD, onClick = vm::openAdd, modifier = Modifier.fillMaxWidth())
        }
    }
    if (s.popup) {
        // Wallets.tsx RulePopup: what adding wallets will do for this account, before anything is entered.
        X2fSheet(title = WalletsAddCopy.POPUP_TITLE, onClose = vm::closePopup) {
            popupLines(s.rule).forEach { Text(it, color = x2f.ink, fontSize = 15.sp) }
            X2fPrimaryButton(WalletsAddCopy.CONTINUE, onClick = vm::continueAdd, modifier = Modifier.fillMaxWidth())
        }
    }
    s.cantDo?.let { CantDoThat(it, onClose = vm::closeCantDo) }
    s.rename?.let { r ->
        X2fSheet(title = RenameCopy.TITLE, onClose = vm::closeRename, dismissible = !r.saving) {
            OutlinedTextField(
                value = r.name,
                onValueChange = { if (it.length <= WALLET_LABEL_MAX * 4) vm.typeRename(it) },
                label = { Text(RenameCopy.FIELD) },
                singleLine = true,
                isError = s.renameHelp != null,
                keyboardOptions = KeyboardOptions(capitalization = KeyboardCapitalization.Sentences),
                colors = OutlinedTextFieldDefaults.colors(
                    focusedTextColor = x2f.ink,
                    unfocusedTextColor = x2f.ink,
                    focusedBorderColor = x2f.monero,
                    unfocusedBorderColor = x2f.line,
                    errorBorderColor = x2f.danger,
                    focusedLabelColor = x2f.inkMuted,
                    unfocusedLabelColor = x2f.inkMuted,
                ),
                modifier = Modifier.fillMaxWidth(),
            )
            s.renameHelp?.let { Text(it, color = x2f.danger, fontSize = 13.sp) }
            Text(RenameCopy.HELP, color = x2f.inkMuted, fontSize = 13.sp)
            r.error?.let { Text(it, color = x2f.danger, fontSize = 13.sp) }
            X2fPrimaryButton(RenameCopy.SAVE, onClick = vm::saveRename, enabled = s.canSaveRename)
            TextButton(onClick = vm::closeRename, enabled = !r.saving) { Text(RenameCopy.CANCEL, color = x2f.inkMuted) }
        }
    }
}

/** Wallets.tsx's add section: the batch, the app, the name, the address, what it is for, and Add another. */
@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun AddForm(vm: WalletsViewModel, s: WalletsState) {
    val x2f = LocalX2fColors.current
    val fieldColors = OutlinedTextFieldDefaults.colors(
        focusedTextColor = x2f.ink,
        unfocusedTextColor = x2f.ink,
        focusedBorderColor = x2f.monero,
        unfocusedBorderColor = x2f.line,
        errorBorderColor = x2f.danger,
        focusedLabelColor = x2f.inkMuted,
        unfocusedLabelColor = x2f.inkMuted,
        cursorColor = x2f.monero,
    )
    val open = s.confirm == null && !s.saving
    X2fCard {
        Text(WalletsAddCopy.FORM_TITLE, color = x2f.ink, fontWeight = FontWeight.SemiBold, fontSize = 15.sp)
        Text(WalletsAddCopy.APP_HINT, color = x2f.inkMuted, fontSize = 13.sp)
        s.batch.forEach { d ->
            Row(verticalAlignment = Alignment.CenterVertically, modifier = Modifier.fillMaxWidth()) {
                Text(
                    buildString {
                        append(d.label).append(" · ").append(APP_LABELS[d.app] ?: d.app).append(" · …").append(d.address.takeLast(6))
                        if (d.oneTime == true) append(" · ").append(WalletsCopy.ONE_TIME_TAG)
                    },
                    color = x2f.ink,
                    fontSize = 13.sp,
                    modifier = Modifier.weight(1f),
                )
                IconButton(onClick = { vm.removeFromBatch(d.address) }, enabled = open) {
                    Icon(Icons.Filled.Close, contentDescription = WalletsAddCopy.takeOut(d.label), tint = x2f.inkMuted)
                }
            }
        }
        FlowRow(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
            WALLET_APPS.forEach { code ->
                FilterChip(
                    selected = s.app == code,
                    onClick = { vm.setApp(code) },
                    label = { Text(APP_LABELS.getValue(code)) },
                    colors = FilterChipDefaults.filterChipColors(
                        labelColor = x2f.ink,
                        selectedLabelColor = x2f.onMonero,
                        selectedContainerColor = x2f.monero,
                    ),
                )
            }
        }
        if (s.app == "edge") Text(EDGE_TIP, color = x2f.inkMuted, fontSize = 13.sp)

        OutlinedTextField(
            value = s.label,
            onValueChange = vm::setLabel,
            label = { Text(WalletsAddCopy.NAME) },
            placeholder = { Text(s.nextName, color = x2f.inkMuted) },
            singleLine = true,
            isError = s.nameHelp != null,
            keyboardOptions = KeyboardOptions(autoCorrectEnabled = false, capitalization = KeyboardCapitalization.Sentences, imeAction = ImeAction.Next),
            colors = fieldColors,
            modifier = Modifier.fillMaxWidth(),
        )
        s.nameHelp?.let { Text(it, color = x2f.danger, fontSize = 13.sp, modifier = Modifier.semantics { liveRegion = LiveRegionMode.Polite }) }
        FlowRow(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
            nameSuggestions(s.known).forEach { name ->
                FilterChip(selected = false, onClick = { vm.setLabel(name) }, label = { Text(name) }, colors = FilterChipDefaults.filterChipColors(labelColor = x2f.ink))
            }
        }
        Text(WalletsAddCopy.NAME_NOTE, color = x2f.inkMuted, fontSize = 13.sp)

        OutlinedTextField(
            value = s.address,
            onValueChange = vm::setAddress,
            label = { Text(WalletsAddCopy.addressField(s.app)) },
            placeholder = { Text(WalletsAddCopy.ADDRESS_PLACEHOLDER, color = x2f.inkMuted) },
            singleLine = true,
            isError = s.repeated,
            textStyle = TextStyle(fontFamily = FontFamily.Monospace),
            // No autocorrect, suggestions or capitalisation: the keyboard must not learn or alter an address.
            keyboardOptions = KeyboardOptions(
                capitalization = KeyboardCapitalization.None,
                autoCorrectEnabled = false,
                keyboardType = KeyboardType.Password,
                imeAction = ImeAction.Done,
            ),
            colors = fieldColors,
            modifier = Modifier.fillMaxWidth(),
        )
        if (s.repeated) {
            Text(WalletsAddCopy.ADDRESS_REPEATED, color = x2f.danger, fontSize = 13.sp, modifier = Modifier.semantics { liveRegion = LiveRegionMode.Polite })
        }
        Text(WalletsAddCopy.ADDRESS_NOTE, color = x2f.inkMuted, fontSize = 13.sp)

        Text(WalletsAddCopy.KEEP_LEGEND, color = x2f.ink, fontWeight = FontWeight.SemiBold)
        KeepFor(WalletsAddCopy.KEEP_SAVED, WalletsAddCopy.KEEP_SAVED_NOTE, selected = !s.oneTime) { vm.setOneTime(false) }
        KeepFor(WalletsAddCopy.KEEP_ONE_TIME, WalletsAddCopy.KEEP_ONE_TIME_NOTE, selected = s.oneTime) { vm.setOneTime(true) }

        X2fSecondaryButton(WalletsAddCopy.ADD_ANOTHER, onClick = vm::addAnother, enabled = s.canAddAnother && open, modifier = Modifier.fillMaxWidth())
        Text(ruleNote(s.rule), color = x2f.inkMuted, fontSize = 13.sp)
    }
}

@Composable
private fun KeepFor(title: String, note: String, selected: Boolean, onPick: () -> Unit) {
    val x2f = LocalX2fColors.current
    Row(verticalAlignment = Alignment.CenterVertically, modifier = Modifier.fillMaxWidth().clickable(onClick = onPick)) {
        RadioButton(selected = selected, onClick = onPick, colors = RadioButtonDefaults.colors(selectedColor = x2f.monero, unselectedColor = x2f.inkMuted))
        Column {
            Text(title, color = x2f.ink)
            Text(note, color = x2f.inkMuted, fontSize = 12.sp)
        }
    }
}

@Composable
private fun WalletRowView(r: WalletRow, onMakeDefault: () -> Unit, onRename: () -> Unit, onRemove: () -> Unit) {
    val x2f = LocalX2fColors.current
    val status = r.status
    Row(modifier = Modifier.fillMaxWidth().padding(vertical = 6.dp), verticalAlignment = Alignment.Top) {
        Column(modifier = Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(2.dp)) {
            // The name on its own line, apart from the address end and the tags (security review, Medium 1).
            Text(r.wallet.label, color = x2f.ink, fontWeight = FontWeight.SemiBold, fontSize = 15.sp)
            Text(r.addressLine, color = x2f.inkMuted, fontFamily = FontFamily.Monospace, fontSize = 13.sp)
            if (!r.matches) Text(WalletsCopy.NOT_MATCHING, color = x2f.danger, fontSize = 13.sp)
            Row(horizontalArrangement = Arrangement.spacedBy(4.dp)) {
                if (r.canMakeDefault) TextButton(onClick = onMakeDefault) { Text(WalletsCopy.MAKE_DEFAULT, color = x2f.moneroInk, fontSize = 13.sp) }
                if (r.canRename) TextButton(onClick = onRename) { Text(RenameCopy.ACTION, color = x2f.moneroInk, fontSize = 13.sp) }
            }
        }
        Column(horizontalAlignment = Alignment.End, modifier = Modifier.weight(0.6f)) {
            Text(status.label, color = if (status.waiting) x2f.caution else x2f.escrow, fontWeight = FontWeight.SemiBold, fontSize = 13.sp)
            status.note?.let { Text(it, color = x2f.inkMuted, fontSize = 12.sp) }
        }
        IconButton(onClick = onRemove) {
            Icon(Icons.Filled.Close, contentDescription = WalletsCopy.removeLabel(r.wallet.label), tint = x2f.inkMuted)
        }
    }
}

/** settings/OwnerOnly.tsx: a team member gets the owner-only refusal on this screen, never a blank one. */
@Composable
fun WalletsOwnerOnly(onClose: () -> Unit) {
    CantDoThat(CantDoSheet(OwnerOnlyCopy.TITLE, OwnerOnlyCopy.TEXT, OwnerOnlyCopy.CODE), onClose = onClose)
}
