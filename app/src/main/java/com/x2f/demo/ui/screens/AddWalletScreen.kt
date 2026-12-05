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
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.OutlinedTextFieldDefaults
import androidx.compose.material3.RadioButton
import androidx.compose.material3.RadioButtonDefaults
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
import androidx.compose.ui.platform.LocalClipboardManager
import androidx.compose.ui.text.AnnotatedString
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.text.input.KeyboardCapitalization
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.lifecycle.ViewModel
import androidx.lifecycle.ViewModelProvider
import androidx.lifecycle.viewmodel.compose.viewModel
import com.x2f.demo.core.auth.AndroidCredentialPasskeyAuthenticator
import com.x2f.demo.core.auth.ForegroundActivity
import com.x2f.demo.core.auth.PasskeyServerFlow
import com.x2f.demo.core.network.X2fApiEndpoints
import com.x2f.demo.core.security.TypedAddressRecords
import com.x2f.demo.core.state.AddWalletDone
import com.x2f.demo.core.state.AddWalletViewModel
import com.x2f.demo.core.state.ConfirmUi
import com.x2f.demo.core.state.NewAddressCopy
import com.x2f.demo.core.state.addressRuleText
import com.x2f.demo.core.state.asAddWalletApi
import com.x2f.demo.core.state.describeAction
import com.x2f.demo.core.state.formatDateTimeUtc
import com.x2f.demo.core.state.ruleNote
import com.x2f.demo.core.state.walletWaitNote
import com.x2f.demo.core.state.WalletConfirmAction
import com.x2f.demo.ui.components.X2fCard
import com.x2f.demo.ui.components.X2fPrimaryButton
import com.x2f.demo.ui.components.X2fScreenHeader
import com.x2f.demo.ui.components.X2fSecondaryButton
import com.x2f.demo.ui.theme.LocalX2fColors

/**
 * The one [AddWalletViewModel] of the Activity (it survives a rotation; nothing typed goes in a Bundle).
 * The caller calls [AddWalletViewModel.reset] when it opens the screen.
 */
@Composable
fun rememberAddWalletViewModel(endpoints: X2fApiEndpoints, records: TypedAddressRecords): AddWalletViewModel {
    val appContext = androidx.compose.ui.platform.LocalContext.current.applicationContext
    return viewModel(
        key = "live-add-wallet",
        factory = object : ViewModelProvider.Factory {
            @Suppress("UNCHECKED_CAST")
            override fun <T : ViewModel> create(modelClass: Class<T>): T {
                val passkeys = PasskeyServerFlow(endpoints.webauthn, AndroidCredentialPasskeyAuthenticator(activityProvider = { ForegroundActivity.get() }))
                val signer = com.x2f.demo.core.security.DeviceSessionProofSigner(
                    com.x2f.demo.core.security.AndroidKeystoreDeviceKeyProvider(appContext),
                )
                return AddWalletViewModel(endpoints.asAddWalletApi(passkeys, signer), records) as T
            }
        },
    )
}

/** The confirm-it's-you's calls for Your wallets' add ([com.x2f.demo.core.state.WalletsViewModel]), as the quote's add builds them. */
@Composable
fun rememberWalletConfirmApi(endpoints: X2fApiEndpoints): com.x2f.demo.core.state.AddWalletApi {
    val appContext = androidx.compose.ui.platform.LocalContext.current.applicationContext
    return remember(endpoints) {
        val passkeys = PasskeyServerFlow(endpoints.webauthn, AndroidCredentialPasskeyAuthenticator(activityProvider = { ForegroundActivity.get() }))
        val signer = com.x2f.demo.core.security.DeviceSessionProofSigner(com.x2f.demo.core.security.AndroidKeystoreDeviceKeyProvider(appContext))
        endpoints.asAddWalletApi(passkeys, signer)
    }
}

/**
 * Add a new address (web NewAddressSheet.tsx), opened from the live quote's wallet picker and its
 * Add a wallet button. [onUsable] gets a wallet that works now (the quote picks it); a wallet that
 * waits stays here with the time it starts working. Behind FLAG_SECURE (DemoRoute.LIVE_ADD_WALLET):
 * the full address typed here.
 */
@Composable
fun AddWalletScreen(
    vm: AddWalletViewModel,
    /** This opening ([AddWalletViewModel.open]): a form left from another opening is never shown or handed on. */
    session: Int,
    onUsable: (walletId: String) -> Unit,
    onWaits: () -> Unit,
    onBack: () -> Unit,
    modifier: Modifier = Modifier,
) {
    val x2f = LocalX2fColors.current
    val s by vm.state.collectAsState()

    Column(
        modifier = modifier.fillMaxSize().verticalScroll(rememberScrollState()).padding(16.dp),
        verticalArrangement = Arrangement.spacedBy(12.dp),
    ) {
        X2fScreenHeader(title = NewAddressCopy.TITLE, onBack = onBack)
        // Until open(session) has reset the form, what is held belongs to an earlier opening: show none of it.
        if (s.session != session) return@Column
        when (val done = s.done) {
            is AddWalletDone.Usable -> {
                // Handed to the quote once (picked there for this trade), never again for a later opening.
                androidx.compose.runtime.LaunchedEffect(session, done.walletId) {
                    if (vm.consumeDone(session, done.walletId)) onUsable(done.walletId)
                }
                return@Column
            }
            is AddWalletDone.Waits -> {
                Text(NewAddressCopy.waits(formatDateTimeUtc(done.usableFrom)), color = x2f.ink)
                X2fPrimaryButton("Back to the quote", onClick = onWaits, modifier = Modifier.fillMaxWidth())
                return@Column
            }
            null -> Unit
        }
        if (s.owner == false) {
            // A team member: wallets are the lead's (Quote.tsx never offers the sheet then).
            Text(addressRuleText(canAddHere = false), color = x2f.inkMuted)
            return@Column
        }
        if (s.loaded && s.owner == null) {
            // The account could not be read: Save stays off until it is (the API decides who may add).
            Text("Your account could not be checked right now. Try again in a moment.", color = x2f.inkMuted)
            TextButton(onClick = vm::retryLoad) { Text("Try again", color = x2f.moneroInk) }
        }

        val confirm = s.confirm
        val fieldColors = OutlinedTextFieldDefaults.colors(
            focusedTextColor = x2f.ink,
            unfocusedTextColor = x2f.ink,
            focusedBorderColor = x2f.monero,
            unfocusedBorderColor = x2f.line,
            errorBorderColor = x2f.danger,
            cursorColor = x2f.monero,
        )
        OutlinedTextField(
            value = s.label,
            onValueChange = vm::setLabel,
            label = { Text(NewAddressCopy.NAME) },
            placeholder = { Text(com.x2f.demo.core.state.DEFAULT_NEW_NAME, color = x2f.inkMuted) },
            singleLine = true,
            isError = s.nameHelp != null,
            enabled = confirm == null && !s.saving,
            keyboardOptions = KeyboardOptions(autoCorrectEnabled = false, imeAction = ImeAction.Next),
            colors = fieldColors,
            modifier = Modifier.fillMaxWidth(),
        )
        s.nameHelp?.let { Text(it, color = x2f.danger, fontSize = 13.sp) }
        Text(NewAddressCopy.NAME_HINT, color = x2f.inkMuted, fontSize = 13.sp)
        OutlinedTextField(
            value = s.address,
            onValueChange = vm::setAddress,
            label = { Text(NewAddressCopy.ADDRESS) },
            placeholder = { Text("4… or 8…", color = x2f.inkMuted) },
            singleLine = true,
            enabled = confirm == null && !s.saving,
            textStyle = androidx.compose.ui.text.TextStyle(fontFamily = FontFamily.Monospace),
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
        Text(NewAddressCopy.KEEP_LEGEND, color = x2f.ink, fontWeight = FontWeight.SemiBold)
        KeepChoice(NewAddressCopy.ONE_TIME, NewAddressCopy.ONE_TIME_NOTE, selected = s.oneTime) { vm.setOneTime(true) }
        KeepChoice(NewAddressCopy.SAVED, NewAddressCopy.SAVED_NOTE, selected = !s.oneTime) { vm.setOneTime(false) }
        Text(ruleNote(s.rule), color = x2f.inkMuted, fontSize = 13.sp)
        s.error?.let { Text(it, color = x2f.danger) }
        if (confirm == null) {
            X2fPrimaryButton(NewAddressCopy.SAVE, onClick = vm::save, enabled = s.canSave, modifier = Modifier.fillMaxWidth())
        } else {
            WalletConfirmCard(vm, confirm, rule = s.rule)
        }
    }
}

@Composable
private fun KeepChoice(title: String, note: String, selected: Boolean, onPick: () -> Unit) {
    val x2f = LocalX2fColors.current
    Row(verticalAlignment = Alignment.CenterVertically, modifier = Modifier.fillMaxWidth().clickable(onClick = onPick)) {
        RadioButton(selected = selected, onClick = onPick, colors = RadioButtonDefaults.colors(selectedColor = x2f.monero, unselectedColor = x2f.inkMuted))
        Column {
            Text(title, color = x2f.ink)
            Text(note, color = x2f.inkMuted, fontSize = 12.sp)
        }
    }
}

/** ConfirmSheet.tsx: the action, what the add will do, and the account's own login methods (the quote's add and Your wallets). */
@Composable
fun WalletConfirmCard(vm: com.x2f.demo.core.state.WalletConfirmControls, c: ConfirmUi, rule: com.x2f.demo.core.network.WalletRuleDto?) {
    val x2f = LocalX2fColors.current
    val clipboard = LocalClipboardManager.current
    var copied by remember(c.pgp?.challengeId) { mutableStateOf(false) }
    X2fCard {
        Text("Confirm it's you", color = x2f.ink, fontWeight = FontWeight.SemiBold)
        Text("To ${describeAction(c.action)}, confirm it's you.", color = x2f.ink)
        if (rule != null) Text(walletWaitNote(rule, batch = c.action is WalletConfirmAction.AddWallets), color = x2f.ink, fontSize = 17.sp)
        c.error?.let { Text(it, color = x2f.danger) }
        val idle = c.busy == null
        if ("passkey" in c.methods) X2fSecondaryButton("Use your passkey", onClick = { if (idle) vm.confirmWithKey("passkey") }, modifier = Modifier.fillMaxWidth())
        if ("security-key" in c.methods) {
            X2fSecondaryButton("Use your security key", onClick = { if (idle) vm.confirmWithKey("security-key") }, modifier = Modifier.fillMaxWidth())
        }
        if ("pgp" in c.methods) {
            val pgp = c.pgp
            if (pgp == null) {
                X2fSecondaryButton("Use your PGP key", onClick = { if (idle) vm.startPgp() }, modifier = Modifier.fillMaxWidth())
            } else {
                Text("Decrypt this message and paste the code", color = x2f.ink)
                Text(pgp.encryptedMessage, color = x2f.inkMuted, fontFamily = FontFamily.Monospace, fontSize = 11.sp)
                X2fSecondaryButton(if (copied) "Copied" else "Copy message", onClick = {
                    clipboard.setText(AnnotatedString(pgp.encryptedMessage))
                    copied = true
                }, modifier = Modifier.fillMaxWidth())
                OutlinedTextField(
                    value = c.pgpCode,
                    onValueChange = vm::setPgpCode,
                    label = { Text("Login code") },
                    singleLine = true,
                    // A login code: no suggestions, no learning, never shown in the keyboard's history.
                    keyboardOptions = KeyboardOptions(autoCorrectEnabled = false, keyboardType = KeyboardType.Password),
                    modifier = Modifier.fillMaxWidth(),
                )
                X2fPrimaryButton("Confirm", onClick = vm::finishPgp, enabled = idle && c.pgpCode.isNotBlank(), modifier = Modifier.fillMaxWidth())
                TextButton(onClick = { if (idle) vm.startPgp() }) { Text("Get a new message", color = x2f.moneroInk) }
            }
        }
        if (c.methods.isEmpty()) Text("This account has no login method that can confirm this here.", color = x2f.inkMuted)
        TextButton(onClick = vm::cancelConfirm) { Text("Cancel", color = x2f.inkMuted) }
    }
}

/** [com.x2f.demo.model.DemoRoute.LIVE_ADD_WALLET] with no live quote to add an address for ([AddWalletPlaceholderCopy]). */
@Composable
fun LiveAddWalletPlaceholder(onBack: () -> Unit, modifier: Modifier = Modifier) {
    val x2f = com.x2f.demo.ui.theme.LocalX2fColors.current
    androidx.compose.foundation.layout.Column(
        modifier = modifier.fillMaxSize().padding(16.dp),
        verticalArrangement = androidx.compose.foundation.layout.Arrangement.spacedBy(12.dp),
    ) {
        com.x2f.demo.ui.components.X2fScreenHeader(title = com.x2f.demo.core.state.AddWalletPlaceholderCopy.TITLE, subtitle = "Live API", onBack = onBack)
        com.x2f.demo.ui.components.X2fNoticeBanner(
            title = com.x2f.demo.core.state.AddWalletPlaceholderCopy.NOTICE_TITLE,
            body = com.x2f.demo.core.state.AddWalletPlaceholderCopy.NOTICE_BODY,
            accent = x2f.caution,
        )
    }
}
