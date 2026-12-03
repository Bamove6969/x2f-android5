package com.x2f.demo.ui.screens

import android.app.Activity
import android.content.Context
import android.content.ContextWrapper
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Checkbox
import androidx.compose.material3.CheckboxDefaults
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.OutlinedTextFieldDefaults
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalUriHandler
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.lifecycle.viewmodel.compose.viewModel
import com.x2f.demo.core.auth.AndroidCredentialPasskeyAuthenticator
import com.x2f.demo.core.auth.ForegroundActivity
import com.x2f.demo.core.network.X2fApiEndpoints
import com.x2f.demo.core.security.AndroidKeystoreDeviceKeyProvider
import com.x2f.demo.core.security.DeviceSessionProofSigner
import com.x2f.demo.core.state.LiveAuthErrors
import com.x2f.demo.core.state.LiveAuthPhase
import com.x2f.demo.core.state.LiveAuthUiState
import com.x2f.demo.core.state.LiveAuthViewModel
import com.x2f.demo.model.DemoRoute
import com.x2f.demo.ui.components.X2fBadgePill
import com.x2f.demo.ui.components.X2fCard
import com.x2f.demo.ui.components.X2fNoticeBanner
import com.x2f.demo.ui.components.X2fPrimaryButton
import com.x2f.demo.ui.components.X2fScreenHeader
import com.x2f.demo.ui.components.X2fSecondaryButton
import com.x2f.demo.ui.theme.LocalX2fColors

/*
 * Live (server URL from Settings) sign-up and sign-in, driven by [LiveAuthViewModel]. A phase that
 * shows a secret (TOTP secret, recovery code) is drawn only on its own route, both in
 * SENSITIVE_ROUTES (FLAG_SECURE): [liveAuthRouteFor] names it and MainActivity navigates there.
 */

/** The FLAG_SECURE route a phase's secret must be shown on, or null when it shows none. */
fun liveAuthRouteFor(phase: LiveAuthPhase): DemoRoute? = when (phase) {
    is LiveAuthPhase.TotpEnrol -> DemoRoute.SETUP_AUTHENTICATOR
    is LiveAuthPhase.RecoveryCode -> DemoRoute.RECOVERY_CODE
    else -> null
}

/** The [LiveAuthViewModel] on the app's endpoints and cookie jar, with Credential Manager and the Keystore device key. */
@Composable
fun rememberLiveAuth(endpoints: X2fApiEndpoints): LiveAuthViewModel {
    val context = LocalContext.current
    val activity = context.findActivity()
    DisposableEffect(activity) {
        ForegroundActivity.set(activity)
        onDispose { if (activity != null) ForegroundActivity.clear(activity) }
    }
    val appContext = context.applicationContext
    return viewModel(
        key = "live-auth",
        factory = LiveAuthViewModel.factory(
            api = endpoints,
            authenticator = AndroidCredentialPasskeyAuthenticator(activityProvider = { ForegroundActivity.get() }),
            sessionSigner = DeviceSessionProofSigner(AndroidKeystoreDeviceKeyProvider(appContext)),
        ),
    )
}

private tailrec fun Context.findActivity(): Activity? = when (this) {
    is Activity -> this
    is ContextWrapper -> baseContext.findActivity()
    else -> null
}

/** Plain-language text for an error code (the server's list grows: unknown codes are shown as is). */
fun liveAuthErrorText(code: String, retryAfterSeconds: Long? = null): String {
    val wait = retryAfterSeconds?.let { " Try again in $it s." } ?: ""
    return when (code) {
        LiveAuthErrors.NETWORK -> "Could not reach the server. Check the server URL in Settings (it must be https)."
        LiveAuthErrors.TERMS_NOT_TICKED -> "Tick the Terms box to continue."
        LiveAuthErrors.NAMES_MISSING -> "Fill in both fields."
        LiveAuthErrors.APPROVAL_BLOCKED -> "The login was refused on your other device."
        LiveAuthErrors.APPROVAL_EXPIRED -> "The approval request expired. Sign in again."
        LiveAuthErrors.SESSION_PROOF_FAILED -> "This device could not prove its session key. Sign in again."
        LiveAuthErrors.UNSUPPORTED_LOGIN -> "This account cannot sign in from the trader app."
        "origin-refused" -> "The server refused this app's Origin. The server URL must be the site's web origin (X2F_ORIGINS)."
        "webauthn-failed" -> "The server did not accept the passkey. It must list this build's signing key in X2F_ANDROID_APK_KEY_HASHES."
        "challenge-expired" -> "That took too long. Try again."
        "trade-tag-invalid" -> "That Trade Tag is not allowed."
        "trade-tag-reserved" -> "That Trade Tag is reserved."
        "trade-tag-taken", "names-unavailable" -> "That name is not available."
        "login-name-invalid" -> "That username is not allowed."
        "names-same" -> "Your username must differ from your Trade Tag."
        "terms-not-accepted" -> "The Terms changed. Try again."
        "code-invalid" -> "That code is wrong. Check the app's current code."
        "credentials-invalid" -> "Username or recovery code is wrong."
        "slow-down", "locked", "busy" -> "Too many tries.$wait"
        "maintenance" -> "The site is in maintenance."
        "banned" -> "This account is banned."
        "account-disabled" -> "This account is disabled."
        else -> when {
            code == LiveAuthErrors.PASSKEY_PREFIX + "no-credential" -> "No passkey for this site on this device."
            code == LiveAuthErrors.PASSKEY_PREFIX + "already-registered" -> "This device already holds a passkey for that account."
            code == LiveAuthErrors.PASSKEY_PREFIX + "dom-NotAllowedError" ->
                "Android refused the passkey request. The RP ID host must serve /.well-known/assetlinks.json for this app."
            code.startsWith(LiveAuthErrors.PASSKEY_PREFIX) -> "Passkeys are not available here ($code)."
            else -> "Something went wrong ($code).$wait"
        }
    }
}

@Composable
private fun ErrorBanner(state: LiveAuthUiState, onDismiss: () -> Unit) {
    val x2f = LocalX2fColors.current
    val e = state.error ?: return
    X2fNoticeBanner(
        title = "Not done",
        body = liveAuthErrorText(e.code, e.retryAfterSeconds),
        accent = x2f.danger,
        modifier = Modifier.clickable(onClick = onDismiss),
    )
}

@Composable
private fun LiveColumn(content: @Composable () -> Unit) {
    Column(
        modifier = Modifier
            .fillMaxSize()
            .verticalScroll(rememberScrollState())
            .padding(horizontal = 18.dp, vertical = 16.dp),
        verticalArrangement = Arrangement.spacedBy(16.dp),
    ) { content() }
}

@Composable
private fun LiveField(
    value: String,
    onValueChange: (String) -> Unit,
    label: String,
    secret: Boolean = false,
    minLines: Int = 1,
) {
    val x2f = LocalX2fColors.current
    OutlinedTextField(
        value = value,
        onValueChange = onValueChange,
        singleLine = minLines == 1,
        minLines = minLines,
        label = { Text(label) },
        keyboardOptions = if (secret) KeyboardOptions(autoCorrectEnabled = false, keyboardType = KeyboardType.Password) else KeyboardOptions(autoCorrectEnabled = false),
        textStyle = TextStyle(fontFamily = FontFamily.Monospace, fontSize = 15.sp, color = x2f.ink),
        colors = OutlinedTextFieldDefaults.colors(
            focusedBorderColor = x2f.monero,
            unfocusedBorderColor = x2f.line.copy(alpha = 0.5f),
            focusedLabelColor = x2f.monero,
            unfocusedLabelColor = x2f.inkMuted,
            cursorColor = x2f.monero,
            focusedContainerColor = x2f.surfaceRaised.copy(alpha = 0.45f),
            unfocusedContainerColor = x2f.surfaceRaised.copy(alpha = 0.25f),
        ),
        shape = RoundedCornerShape(12.dp),
        modifier = Modifier.fillMaxWidth(),
    )
}

/** Sign-up: public Trade Tag, private username (login name), Terms tick, then a passkey. */
@Composable
fun LiveSignupScreen(vm: LiveAuthViewModel, state: LiveAuthUiState, onBack: () -> Unit) {
    val x2f = LocalX2fColors.current
    var tradeTag by remember { mutableStateOf("") }
    var loginName by remember { mutableStateOf("") }
    var terms by remember { mutableStateOf(false) }
    LiveColumn {
        X2fScreenHeader(title = "Create account", subtitle = "Live server · passkey", onBack = onBack, badge = "LIVE", badgeColor = x2f.good)
        ErrorBanner(state, vm::dismissError)
        if (state.phase is LiveAuthPhase.LoggedOut || state.phase is LiveAuthPhase.Unknown) {
            X2fCard {
                LiveField(tradeTag, { if (it.length <= 32) tradeTag = it }, "Trade Tag (public)")
                Spacer(Modifier.height(10.dp))
                LiveField(loginName, { if (it.length <= 64) loginName = it }, "Username (private, to log in)")
                Spacer(Modifier.height(10.dp))
                Row(verticalAlignment = Alignment.CenterVertically, modifier = Modifier.clickable { terms = !terms }) {
                    Checkbox(
                        checked = terms,
                        onCheckedChange = { terms = it },
                        colors = CheckboxDefaults.colors(checkedColor = x2f.monero, checkmarkColor = x2f.onMonero, uncheckedColor = x2f.line),
                    )
                    Text("I accept the current Terms of Service", color = x2f.ink, fontSize = 14.sp)
                }
            }
            X2fPrimaryButton(
                text = if (state.busy) "Working…" else "Create account with a passkey",
                enabled = !state.busy && terms && tradeTag.isNotBlank() && loginName.isNotBlank(),
                onClick = { vm.launch { signUp(tradeTag, loginName, terms) } },
            )
        } else {
            LiveAuthStatus(vm, state)
        }
    }
}

/** Sign-in: a discoverable passkey (username optional), or username plus recovery code. */
@Composable
fun LiveLoginScreen(vm: LiveAuthViewModel, state: LiveAuthUiState, onBack: () -> Unit) {
    val x2f = LocalX2fColors.current
    var loginName by remember { mutableStateOf("") }
    var recovery by remember { mutableStateOf("") }
    var showRecovery by remember { mutableStateOf(false) }
    LaunchedEffect(Unit) { if (state.phase is LiveAuthPhase.Unknown) vm.launch { refresh() } }
    LiveColumn {
        X2fScreenHeader(title = "Sign in", subtitle = "Live server", onBack = onBack, badge = "LIVE", badgeColor = x2f.good)
        ErrorBanner(state, vm::dismissError)
        if (state.phase is LiveAuthPhase.LoggedOut || state.phase is LiveAuthPhase.Unknown) {
            X2fCard {
                LiveField(loginName, { if (it.length <= 64) loginName = it }, "Username (optional for a passkey)")
                Spacer(Modifier.height(12.dp))
                X2fPrimaryButton(
                    text = if (state.busy) "Working…" else "Continue with passkey",
                    enabled = !state.busy,
                    onClick = { vm.launch { signInWithPasskey(loginName) } },
                )
            }
            X2fCard(onClick = { showRecovery = !showRecovery }) {
                Text("Use recovery code instead", color = x2f.ink, fontWeight = FontWeight.SemiBold, fontSize = 15.sp)
                if (showRecovery) {
                    Spacer(Modifier.height(10.dp))
                    LiveField(recovery, { recovery = it }, "Recovery code (16 words)", secret = true, minLines = 3)
                    Spacer(Modifier.height(10.dp))
                    X2fSecondaryButton(
                        text = "Sign in with recovery code",
                        accent = x2f.escrow,
                        onClick = { if (!state.busy) vm.launch { signInWithRecoveryCode(loginName, recovery) } },
                    )
                    Text("It logs out every other device and gives you a new code.", color = x2f.inkMuted, fontSize = 12.sp)
                }
            }
        } else {
            LiveAuthStatus(vm, state)
        }
    }
}

/** The non-secret phases: approval wait, Terms, second method, signed in. */
@Composable
fun LiveAuthStatus(vm: LiveAuthViewModel, state: LiveAuthUiState) {
    val x2f = LocalX2fColors.current
    when (val p = state.phase) {
        is LiveAuthPhase.AwaitingApproval -> X2fCard(borderColor = x2f.caution.copy(alpha = 0.4f)) {
            Text("Approve on your other device", color = x2f.ink, fontWeight = FontWeight.Bold, fontSize = 16.sp)
            Spacer(Modifier.height(8.dp))
            Text("Pick this number there:", color = x2f.inkMuted, fontSize = 13.sp)
            Text(p.number?.toString() ?: "—", color = x2f.moneroInk, fontFamily = FontFamily.Monospace, fontWeight = FontWeight.Bold, fontSize = 40.sp)
            Spacer(Modifier.height(8.dp))
            X2fSecondaryButton(text = "Cancel", onClick = { vm.launch { cancelApproval() } })
        }
        is LiveAuthPhase.TermsRequired -> X2fCard {
            Text("The Terms of Service changed", color = x2f.ink, fontWeight = FontWeight.Bold, fontSize = 16.sp)
            Text("Version ${p.version}. Accept it to keep using your account.", color = x2f.inkMuted, fontSize = 13.sp)
            Spacer(Modifier.height(10.dp))
            X2fPrimaryButton(text = "Accept the Terms", enabled = !state.busy, onClick = { vm.launch { acceptTerms() } })
            X2fSecondaryButton(text = "Log out", onClick = { vm.launch { logout() } })
        }
        is LiveAuthPhase.SecondMethodRequired -> X2fCard {
            Text("Add a second way to log in", color = x2f.ink, fontWeight = FontWeight.Bold, fontSize = 16.sp)
            Text(
                "X2F accounts need two different kinds of login method. Add an authenticator app (a second passkey does not count).",
                color = x2f.inkMuted,
                fontSize = 13.sp,
            )
            Spacer(Modifier.height(10.dp))
            X2fPrimaryButton(text = "Add an authenticator app", enabled = !state.busy, onClick = { vm.launch { startTotp() } })
            X2fSecondaryButton(text = "Log out", onClick = { vm.launch { logout() } })
        }
        is LiveAuthPhase.SignedIn -> X2fCard {
            Text("Signed in as ${p.me.tradeTag}", color = x2f.ink, fontWeight = FontWeight.Bold, fontSize = 16.sp)
            Spacer(Modifier.height(10.dp))
            X2fSecondaryButton(text = "Log out", onClick = { vm.launch { logout() } })
        }
        is LiveAuthPhase.TotpEnrol, is LiveAuthPhase.RecoveryCode ->
            // Never drawn here: the secret belongs on its FLAG_SECURE route (liveAuthRouteFor).
            Text("Opening a secure screen…", color = x2f.inkMuted)
        LiveAuthPhase.LoggedOut, LiveAuthPhase.Unknown -> Text(if (state.busy) "Working…" else "Not signed in.", color = x2f.inkMuted)
    }
}

/** [DemoRoute.SETUP_AUTHENTICATOR] (FLAG_SECURE): the TOTP secret, then the app's 6-digit code. */
@Composable
fun LiveTotpScreen(vm: LiveAuthViewModel, state: LiveAuthUiState, onBack: () -> Unit) {
    val x2f = LocalX2fColors.current
    val uri = LocalUriHandler.current
    var code by remember { mutableStateOf("") }
    LiveColumn {
        X2fScreenHeader(title = "Authenticator app", subtitle = "Your second login method", onBack = onBack, badge = "SECURE", badgeColor = x2f.caution)
        ErrorBanner(state, vm::dismissError)
        val p = state.phase as? LiveAuthPhase.TotpEnrol
        if (p == null) {
            LiveAuthStatus(vm, state)
            return@LiveColumn
        }
        X2fCard(borderColor = x2f.caution.copy(alpha = 0.4f)) {
            Text("SECRET KEY", style = MaterialTheme.typography.labelMedium, color = x2f.caution)
            Spacer(Modifier.height(8.dp))
            Text(p.secret.chunked(4).joinToString(" "), color = x2f.ink, fontFamily = FontFamily.Monospace, fontWeight = FontWeight.Bold, fontSize = 15.sp)
            Spacer(Modifier.height(10.dp))
            X2fSecondaryButton(
                text = "Open in authenticator app",
                accent = x2f.escrow,
                onClick = { runCatching { uri.openUri(p.otpauthUri) } },
            )
        }
        LiveField(code, { if (it.length <= 10) code = it.filter(Char::isDigit) }, "6-digit code from the app")
        X2fPrimaryButton(text = if (state.busy) "Checking…" else "Confirm", enabled = !state.busy && code.length >= 6, onClick = { vm.launch { finishTotp(code) } })
        X2fSecondaryButton(text = "Not now", onClick = vm::cancelTotp)
    }
}

/**
 * [DemoRoute.RECOVERY_CODE] (FLAG_SECURE): the recovery code, shown once. No copy button (the
 * clipboard is readable by other apps); the code is dropped from memory on "I wrote it down".
 */
@Composable
fun LiveRecoveryCodeScreen(vm: LiveAuthViewModel, state: LiveAuthUiState) {
    val x2f = LocalX2fColors.current
    var confirmed by remember { mutableStateOf(false) }
    LiveColumn {
        X2fScreenHeader(title = "Recovery code", subtitle = "Shown once. Write it down offline.", badge = "SECURE", badgeColor = x2f.caution)
        ErrorBanner(state, vm::dismissError)
        val p = state.phase as? LiveAuthPhase.RecoveryCode
        if (p == null) {
            LiveAuthStatus(vm, state)
            return@LiveColumn
        }
        val words = p.code.trim().split(Regex("\\s+"))
        X2fCard(borderColor = x2f.caution.copy(alpha = 0.4f)) {
            words.chunked(2).forEachIndexed { row, pair ->
                Row(modifier = Modifier.fillMaxWidth().padding(vertical = 3.dp), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    pair.forEachIndexed { i, word ->
                        Surface(
                            shape = RoundedCornerShape(10.dp),
                            color = x2f.surfaceRaised,
                            border = BorderStroke(1.dp, x2f.line.copy(alpha = 0.25f)),
                            modifier = Modifier.weight(1f),
                        ) {
                            Row(modifier = Modifier.padding(horizontal = 10.dp, vertical = 8.dp)) {
                                Text("%02d".format(row * 2 + i + 1), color = x2f.inkMuted, fontFamily = FontFamily.Monospace, fontSize = 12.sp)
                                Spacer(Modifier.width(8.dp))
                                Text(word, color = x2f.ink, fontFamily = FontFamily.Monospace, fontWeight = FontWeight.Bold, fontSize = 13.sp)
                            }
                        }
                    }
                }
            }
        }
        X2fNoticeBanner(
            title = "Never share it",
            body = "Anyone with this code can log in and change everything on your account. X2F staff will never ask for it.",
            accent = x2f.caution,
        )
        Row(verticalAlignment = Alignment.CenterVertically, modifier = Modifier.clickable { confirmed = !confirmed }) {
            Checkbox(
                checked = confirmed,
                onCheckedChange = { confirmed = it },
                colors = CheckboxDefaults.colors(checkedColor = x2f.monero, checkmarkColor = x2f.onMonero, uncheckedColor = x2f.line),
            )
            Text("I wrote it down offline", color = x2f.ink, fontWeight = FontWeight.SemiBold, fontSize = 14.sp)
        }
        X2fBadgePill(text = "${words.size} words", accent = x2f.inkMuted)
        X2fPrimaryButton(text = "Continue", enabled = confirmed && !state.busy, onClick = { vm.launch { recoveryCodeSaved() } })
    }
}
