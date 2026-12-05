package com.x2f.demo.ui.screens

import androidx.compose.foundation.layout.Arrangement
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
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.OutlinedTextFieldDefaults
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.KeyboardCapitalization
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.x2f.demo.core.state.CantDoSheet
import com.x2f.demo.core.state.OwnerOnlyCopy
import com.x2f.demo.core.state.RenameCopy
import com.x2f.demo.core.state.WALLET_LABEL_MAX
import com.x2f.demo.core.state.WalletRow
import com.x2f.demo.core.state.WalletsCopy
import com.x2f.demo.core.state.WalletsViewModel
import com.x2f.demo.ui.components.CantDoThat
import com.x2f.demo.ui.components.X2fCard
import com.x2f.demo.ui.components.X2fPrimaryButton
import com.x2f.demo.ui.components.X2fScreenHeader
import com.x2f.demo.ui.components.X2fSecondaryButton
import com.x2f.demo.ui.components.X2fSheet
import com.x2f.demo.ui.theme.LocalX2fColors

/**
 * Settings, Your wallets in live mode (web Wallets.tsx, WalletRename.tsx). Under the WALLETS route, which is in
 * SENSITIVE_ROUTES (FLAG_SECURE). Only address endings are shown. Colours only from LocalX2fColors.
 */
@Composable
fun LiveWalletsScreen(vm: WalletsViewModel, onBack: () -> Unit, modifier: Modifier = Modifier) {
    val x2f = LocalX2fColors.current
    val s by vm.state.collectAsState()
    Column(
        modifier = modifier.fillMaxSize().verticalScroll(rememberScrollState()).padding(16.dp),
        verticalArrangement = Arrangement.spacedBy(12.dp),
    ) {
        X2fScreenHeader(title = WalletsCopy.TITLE, subtitle = "Settings", onBack = onBack)
        Text(WalletsCopy.INTRO, color = x2f.inkMuted, fontSize = 14.sp)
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
        Text(
            s.error.orEmpty(),
            color = x2f.danger,
            fontSize = 13.sp,
            modifier = Modifier.semantics { liveRegion = LiveRegionMode.Polite },
        )
        Text(WalletsCopy.ADD_HERE_LATER, color = x2f.inkMuted, fontSize = 13.sp)
    }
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
