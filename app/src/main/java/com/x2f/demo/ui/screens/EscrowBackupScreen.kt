package com.x2f.demo.ui.screens

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.text.selection.SelectionContainer
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.OutlinedTextFieldDefaults
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.KeyboardCapitalization
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.x2f.demo.core.security.fingerprintEnd
import com.x2f.demo.core.security.fingerprintFull
import com.x2f.demo.core.state.EscrowBackupModel
import com.x2f.demo.core.state.EscrowBackupView
import com.x2f.demo.core.state.EscrowRestoreNote
import com.x2f.demo.ui.components.X2fCard
import com.x2f.demo.ui.components.X2fPrimaryButton
import com.x2f.demo.ui.components.X2fScreenHeader
import com.x2f.demo.ui.components.X2fSecondaryButton
import com.x2f.demo.ui.theme.LocalX2fColors
import kotlinx.coroutines.launch

/**
 * Web apps/web/src/screens/settings/escrowBackupCopy.ts. No board has this card yet; the plan gives the "No backup"
 * sentence and "Back up to your PGP key ending ..." word for word. Every sentence is COPY-UNSIGNED until the owner
 * signs it off; [PASSWORD_DIFFERS] is Android's own (its wallets share one password per install).
 */
object EscrowBackupCopy {
    const val TITLE = "Trade backup" // COPY-UNSIGNED
    const val NO_KEY = "No backup: add a PGP key in Settings to back up trades in progress." // COPY-UNSIGNED
    const val CONFIRM_INTRO = "X2F can back up the escrow keys of your trades in progress, encrypted on this device so only your PGP key can open them." // COPY-UNSIGNED
    const val USE_KEY = "Use this key" // COPY-UNSIGNED
    const val STOPPED = "Backups stopped: the PGP key they went to is no longer on your account. Choose a key to back up to." // COPY-UNSIGNED
    fun pinned(end: String) = "Trades in progress are backed up to your PGP key ending $end." // COPY-UNSIGNED
    fun failed(codes: List<String>) = "Backup failed for ${if (codes.size == 1) "trade" else "trades"} ${codes.joinToString(", ")}: it is not backed up. X2F tries again the next time the trade changes." // COPY-UNSIGNED
    fun confirmKey(fingerprint: String) = "Back up to your PGP key $fingerprint?" // COPY-UNSIGNED
    const val RESTORE_TITLE = "Restore a trade on this device" // COPY-UNSIGNED
    const val RESTORE_INTRO = "Lost the device a trade was running on? Get its backup, decrypt it with your PGP key, then paste the text below." // COPY-UNSIGNED
    const val CODE_LABEL = "Trade code" // COPY-UNSIGNED
    const val GET_BACKUP = "Get backup" // COPY-UNSIGNED
    const val NO_BACKUP = "There is no backup of that trade." // COPY-UNSIGNED
    const val BACKUP_LABEL = "Encrypted backup" // COPY-UNSIGNED
    const val PASTE_LABEL = "Decrypted backup" // COPY-UNSIGNED
    const val RESTORE = "Restore" // COPY-UNSIGNED
    const val RESTORED = "Trade restored. It carries on from the backup on this device." // COPY-UNSIGNED
    const val BAD_BACKUP = "This is not a decrypted X2F backup. Paste the whole decrypted text." // COPY-UNSIGNED
    const val EXISTS = "This device already has that trade." // COPY-UNSIGNED
    const val PASSWORD_DIFFERS = "This device already runs other trades, so it cannot open this trade's wallet. Restore it on a device with no trades in progress." // COPY-UNSIGNED
    const val FAILED = "Could not restore the trade on this device. Try again." // COPY-UNSIGNED
    const val LOAD_FAILED = "Could not load your backup settings. Try again." // COPY-UNSIGNED

    fun note(n: EscrowRestoreNote): String = when (n) {
        EscrowRestoreNote.RESTORED -> RESTORED
        EscrowRestoreNote.NO_BACKUP -> NO_BACKUP
        EscrowRestoreNote.BAD_BACKUP -> BAD_BACKUP
        EscrowRestoreNote.EXISTS -> EXISTS
        EscrowRestoreNote.PASSWORD_DIFFERS -> PASSWORD_DIFFERS
        EscrowRestoreNote.FAILED -> FAILED
    }
}

/**
 * The Trade backup screen (web EscrowBackup.tsx; FLAG_SECURE: SENSITIVE_ROUTES). The pasted plaintext lives only in
 * this composition until it is handed over, and is cleared once restored; its field never autocorrects or learns.
 */
@Composable
fun EscrowBackupScreen(model: EscrowBackupModel, onBack: () -> Unit, modifier: Modifier = Modifier) {
    val x2f = LocalX2fColors.current
    val view by model.view.collectAsState()
    val armored by model.armored.collectAsState()
    val note by model.note.collectAsState()
    val busy by model.busy.collectAsState()
    val failed by model.failed.collectAsState()
    val scope = rememberCoroutineScope()
    var code by remember { mutableStateOf("") }
    var text by remember { mutableStateOf("") }
    LaunchedEffect(model) { model.load() }
    val fieldColors = OutlinedTextFieldDefaults.colors(
        focusedTextColor = x2f.ink,
        unfocusedTextColor = x2f.ink,
        focusedBorderColor = x2f.monero,
        unfocusedBorderColor = x2f.line,
        focusedLabelColor = x2f.monero,
        unfocusedLabelColor = x2f.inkMuted,
        cursorColor = x2f.monero,
    )
    val noLearning = KeyboardOptions(capitalization = KeyboardCapitalization.None, autoCorrectEnabled = false, keyboardType = KeyboardType.Password)

    Column(
        modifier = modifier.fillMaxSize().verticalScroll(rememberScrollState()).padding(16.dp),
        verticalArrangement = Arrangement.spacedBy(12.dp),
    ) {
        X2fScreenHeader(title = EscrowBackupCopy.TITLE, onBack = onBack)
        X2fCard {
            Column(verticalArrangement = Arrangement.spacedBy(10.dp)) {
                val stopped = (view as? EscrowBackupView.NoKey)?.stopped == true || (view as? EscrowBackupView.Confirm)?.stopped == true
                if (stopped) Text(EscrowBackupCopy.STOPPED, color = x2f.danger)
                when (val v = view) {
                    EscrowBackupView.Loading -> Unit
                    EscrowBackupView.Failed -> Text(EscrowBackupCopy.LOAD_FAILED, color = x2f.danger)
                    is EscrowBackupView.NoKey -> Text(EscrowBackupCopy.NO_KEY, color = x2f.inkMuted)
                    is EscrowBackupView.Confirm -> {
                        Text(EscrowBackupCopy.CONFIRM_INTRO, color = x2f.inkMuted)
                        // Every key of the account, each with its whole fingerprint; none is picked for the user.
                        v.keys.forEach { key ->
                            Text(EscrowBackupCopy.confirmKey(fingerprintFull(key.fingerprint)), color = x2f.ink, fontFamily = FontFamily.Monospace, fontSize = 14.sp)
                            X2fSecondaryButton(EscrowBackupCopy.USE_KEY, onClick = { model.usePinned(key) })
                        }
                    }
                    is EscrowBackupView.Pinned -> {
                        Text(EscrowBackupCopy.pinned(fingerprintEnd(v.fingerprint)), color = x2f.ink)
                        // A trade whose backup failed for good is named, never covered by "backed up".
                        if (failed.isNotEmpty()) Text(EscrowBackupCopy.failed(failed.sorted()), color = x2f.danger)
                    }
                }
            }
        }
        X2fCard {
            Column(verticalArrangement = Arrangement.spacedBy(10.dp)) {
                Text(EscrowBackupCopy.RESTORE_TITLE, color = x2f.ink, fontWeight = FontWeight.SemiBold)
                Text(EscrowBackupCopy.RESTORE_INTRO, color = x2f.inkMuted)
                OutlinedTextField(
                    value = code,
                    onValueChange = { code = it },
                    label = { Text(EscrowBackupCopy.CODE_LABEL) },
                    singleLine = true,
                    keyboardOptions = KeyboardOptions(capitalization = KeyboardCapitalization.Characters, autoCorrectEnabled = false),
                    colors = fieldColors,
                    modifier = Modifier.fillMaxWidth(),
                )
                X2fSecondaryButton(EscrowBackupCopy.GET_BACKUP, onClick = { if (!busy && code.isNotBlank()) scope.launch { model.fetchBackup(code) } })
                armored?.let { a ->
                    Text(EscrowBackupCopy.BACKUP_LABEL, color = x2f.inkMuted, fontSize = 13.sp)
                    // Ciphertext only: selectable to copy into the user's own PGP tool.
                    SelectionContainer { Text(a, color = x2f.ink, style = TextStyle(fontFamily = FontFamily.Monospace, fontSize = 11.sp)) }
                }
                OutlinedTextField(
                    value = text,
                    onValueChange = { text = it },
                    label = { Text(EscrowBackupCopy.PASTE_LABEL) },
                    minLines = 4,
                    keyboardOptions = noLearning,
                    textStyle = TextStyle(fontFamily = FontFamily.Monospace),
                    colors = fieldColors,
                    modifier = Modifier.fillMaxWidth(),
                )
                X2fPrimaryButton(
                    EscrowBackupCopy.RESTORE,
                    enabled = !busy && text.isNotBlank(),
                    onClick = { scope.launch { if (model.restore(text)) text = "" } },
                )
                note?.let { n -> Text(EscrowBackupCopy.note(n), color = if (n == EscrowRestoreNote.RESTORED) x2f.good else x2f.danger) }
            }
        }
    }
}
