package com.x2f.demo.ui.screens

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.AccountBox
import androidx.compose.material.icons.filled.Check
import androidx.compose.material.icons.filled.Person
import androidx.compose.material.icons.filled.Phone
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Switch
import androidx.compose.material3.SwitchDefaults
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.x2f.demo.core.network.SessionEntryDto
import com.x2f.demo.core.network.X2fApiEndpoints
import com.x2f.demo.core.security.AndroidKeystoreDeviceKeyProvider
import com.x2f.demo.core.security.DeviceSessionProofSigner
import com.x2f.demo.core.state.DeviceKind
import com.x2f.demo.core.state.DevicesCopy
import com.x2f.demo.core.state.DevicesViewModel
import com.x2f.demo.core.state.asDevicesApi
import com.x2f.demo.core.state.deviceInitials
import com.x2f.demo.core.state.deviceKind
import com.x2f.demo.core.state.devicesAskText
import com.x2f.demo.core.state.devicesViewOf
import com.x2f.demo.core.state.lastActive
import com.x2f.demo.core.state.memberOfSession
import com.x2f.demo.ui.components.X2fCard
import com.x2f.demo.ui.components.X2fScreenHeader
import com.x2f.demo.ui.components.X2fSecondaryButton
import com.x2f.demo.ui.theme.LocalX2fColors
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob

/**
 * The live Devices route: a new [DevicesViewModel] for each signed-in state and server. [clearLocalSession] is the
 * app's own Log out; it runs when this device's session is found ended.
 */
@Composable
fun LiveDevicesRoute(
    endpoints: X2fApiEndpoints,
    signedIn: Boolean,
    serverUrl: String,
    clearLocalSession: () -> Unit,
    onLogIn: () -> Unit,
    onBack: () -> Unit,
) {
    val appContext = LocalContext.current.applicationContext
    val vm = remember(signedIn, serverUrl) {
        DevicesViewModel(
            endpoints.asDevicesApi(DeviceSessionProofSigner(AndroidKeystoreDeviceKeyProvider(appContext))),
            signedIn,
            clearLocalSession,
            CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate),
        )
    }
    DisposableEffect(vm) { onDispose { vm.close() } }
    LiveDevicesScreen(vm = vm, signedIn = signedIn, onLogIn = onLogIn, onBack = onBack)
}

/**
 * Settings, Devices and sessions, live (web screens/settings/Devices.tsx): the count against the limit, my devices
 * with Log out (asked first), "Log out all other devices", team members' sessions, "One device at a time" and how a
 * new device gets in. This device is marked and has no Log out here, as on the web.
 */
@Composable
fun LiveDevicesScreen(vm: DevicesViewModel, signedIn: Boolean, onLogIn: () -> Unit, onBack: () -> Unit, modifier: Modifier = Modifier) {
    val x2f = LocalX2fColors.current
    val s by vm.state.collectAsState()
    val v = devicesViewOf(s)
    // The "Last active" lines are read against the time the list was drawn (re-drawn with each list).
    val now = remember(s.sessions) { System.currentTimeMillis() }
    Column(
        modifier = modifier.fillMaxSize().verticalScroll(rememberScrollState()).padding(16.dp),
        verticalArrangement = Arrangement.spacedBy(12.dp),
    ) {
        X2fScreenHeader(title = DevicesCopy.TITLE, subtitle = DevicesCopy.BACK, onBack = onBack)
        if (!signedIn || s.signedOut) {
            X2fCard {
                Text(DevicesCopy.SIGNED_OUT, color = x2f.inkMuted, fontSize = 14.sp)
                Spacer(Modifier.size(8.dp))
                X2fSecondaryButton("Log in", onClick = onLogIn)
            }
            return@Column
        }
        if (s.member) {
            X2fCard { Text(DevicesCopy.OWNER_ONLY, color = x2f.ink, fontSize = 14.sp) }
            return@Column
        }
        Text(DevicesCopy.DEVICES_TITLE, color = x2f.ink, fontWeight = FontWeight.Bold, fontSize = 18.sp)
        s.error?.let { e ->
            Text(e, color = x2f.danger, fontSize = 13.sp, modifier = Modifier.semantics { liveRegion = LiveRegionMode.Assertive })
            if (e == DevicesCopy.LOAD_FAILED) X2fSecondaryButton("Try again", onClick = vm::load, accent = x2f.monero)
        }
        val max = v.max
        if (max != null && v.countLine != null) {
            X2fCard {
                Text(v.countLine, color = x2f.ink, fontWeight = FontWeight.SemiBold)
                Spacer(Modifier.size(8.dp))
                LinearProgressIndicator(
                    progress = { if (max <= 0) 1f else (v.used.toFloat() / max).coerceIn(0f, 1f) },
                    color = if (v.over) x2f.danger else x2f.monero,
                    trackColor = x2f.line,
                    modifier = Modifier.fillMaxWidth(),
                )
                v.meterNote?.let {
                    Spacer(Modifier.size(6.dp))
                    Text(it, color = x2f.inkMuted, fontSize = 13.sp)
                }
            }
        }
        s.note?.let { StatusLine(it) }
        X2fCard {
            Text(DevicesCopy.MINE_TITLE, color = x2f.ink, fontWeight = FontWeight.SemiBold)
            v.mine.forEachIndexed { i, d ->
                if (i > 0) HorizontalDivider(color = x2f.line)
                MyDeviceRow(d, now, busy = s.busy, onLogOut = { vm.askOne(d) })
            }
            Spacer(Modifier.size(8.dp))
            X2fSecondaryButton(DevicesCopy.LOG_OUT_ALL, onClick = vm::askAll, enabled = !s.busy && v.others.isNotEmpty())
        }
        if (v.showTeam) {
            X2fCard(borderColor = x2f.team) {
                Row(verticalAlignment = Alignment.CenterVertically) {
                    Icon(Icons.Filled.Person, contentDescription = null, tint = x2f.team, modifier = Modifier.size(20.dp))
                    Spacer(Modifier.width(6.dp))
                    Text(DevicesCopy.TEAM_TITLE, color = x2f.ink, fontWeight = FontWeight.SemiBold)
                }
                Text(DevicesCopy.TEAM_NOT_YOURS, color = x2f.inkMuted, fontSize = 13.sp)
                val size = v.teamSize
                if (v.teamEmpty && size != null) {
                    Spacer(Modifier.size(6.dp))
                    Text(DevicesCopy.TEAM_EMPTY_TITLE, color = x2f.ink, fontWeight = FontWeight.SemiBold, fontSize = 14.sp)
                    Text(DevicesCopy.teamEmpty(size.max), color = x2f.inkMuted, fontSize = 13.sp)
                }
                if (v.teamAllOut) Text(DevicesCopy.TEAM_ALL_OUT, color = x2f.inkMuted, fontSize = 13.sp)
                v.team.forEachIndexed { i, t ->
                    if (i > 0) HorizontalDivider(color = x2f.line)
                    TeamRow(t, now, busy = s.busy, onLogOut = { vm.askOne(t) })
                }
                if (v.showEndTeam) {
                    Spacer(Modifier.size(8.dp))
                    X2fSecondaryButton(DevicesCopy.LOG_OUT_TEAM, onClick = vm::askTeam, accent = x2f.team, enabled = !s.busy && v.team.isNotEmpty())
                }
                Spacer(Modifier.size(6.dp))
                Text(DevicesCopy.TEAM_ALL_COVERS, color = x2f.inkMuted, fontSize = 12.sp)
            }
        }
        Text(DevicesCopy.OPTIONS_TITLE, color = x2f.ink, fontWeight = FontWeight.Bold, fontSize = 18.sp)
        s.settings?.let { st ->
            X2fCard {
                Row(verticalAlignment = Alignment.CenterVertically) {
                    Column(modifier = Modifier.weight(1f)) {
                        Text(DevicesCopy.ONE_DEVICE, color = x2f.ink, fontWeight = FontWeight.SemiBold)
                        Text(DevicesCopy.ONE_DEVICE_HINT, color = x2f.inkMuted, fontSize = 13.sp)
                    }
                    // Devices.tsx without `prove`: shown, never changed here (no confirm-it's-you sheet on Android yet).
                    Switch(
                        checked = st.oneDevice,
                        onCheckedChange = null,
                        enabled = false,
                        colors = SwitchDefaults.colors(
                            disabledCheckedTrackColor = x2f.monero.copy(alpha = 0.5f),
                            disabledCheckedThumbColor = x2f.onMonero,
                            disabledUncheckedTrackColor = x2f.surfaceRaised,
                            disabledUncheckedThumbColor = x2f.inkMuted,
                            disabledUncheckedBorderColor = x2f.line,
                        ),
                        modifier = Modifier.semantics { contentDescription = DevicesCopy.ONE_DEVICE },
                    )
                }
            }
        }
        Text(DevicesCopy.HOW_TITLE, color = x2f.ink, fontWeight = FontWeight.Bold, fontSize = 18.sp)
        X2fCard {
            Text(DevicesCopy.HOW_APPROVE_TITLE, color = x2f.ink, fontWeight = FontWeight.SemiBold)
            Text(DevicesCopy.HOW_APPROVE, color = x2f.inkMuted, fontSize = 13.sp)
        }
        Text(DevicesCopy.NO_IP, color = x2f.inkMuted, fontSize = 13.sp)
    }
    s.ask?.let { a ->
        val t = devicesAskText(a)
        AlertDialog(
            onDismissRequest = vm::cancelAsk,
            containerColor = x2f.surface,
            title = { Text(t.title, color = x2f.ink) },
            text = { Text(t.text, color = x2f.ink) },
            confirmButton = {
                OutlinedButton(onClick = vm::confirmAsk) { Text(t.confirm, color = x2f.danger) }
            },
            dismissButton = {
                TextButton(onClick = vm::cancelAsk) { Text(t.cancel, color = x2f.inkMuted) }
            },
        )
    }
    // The screen signed out because this device's session ended: nothing stays open over it.
    LaunchedEffect(s.signedOut) { if (s.signedOut) vm.cancelAsk() }
}

@Composable
private fun StatusLine(text: String) {
    val x2f = LocalX2fColors.current
    Row(verticalAlignment = Alignment.CenterVertically, modifier = Modifier.semantics { liveRegion = LiveRegionMode.Polite }) {
        Icon(Icons.Filled.Check, contentDescription = null, tint = x2f.good, modifier = Modifier.size(18.dp))
        Spacer(Modifier.width(6.dp))
        Text(text, color = x2f.ink, fontSize = 14.sp)
    }
}

@Composable
private fun MyDeviceRow(d: SessionEntryDto, now: Long, busy: Boolean, onLogOut: () -> Unit) {
    val x2f = LocalX2fColors.current
    Row(modifier = Modifier.fillMaxWidth().padding(vertical = 8.dp), verticalAlignment = Alignment.CenterVertically) {
        Icon(
            if (deviceKind(d.deviceLabel) == DeviceKind.PHONE) Icons.Filled.Phone else Icons.Filled.AccountBox,
            contentDescription = null,
            tint = x2f.inkMuted,
            modifier = Modifier.size(20.dp),
        )
        Spacer(Modifier.width(10.dp))
        Column(modifier = Modifier.weight(1f)) {
            Text(d.deviceLabel, color = x2f.ink, fontWeight = FontWeight.SemiBold)
            if (d.current) Text(DevicesCopy.THIS_DEVICE, color = x2f.escrow, fontSize = 12.sp, fontWeight = FontWeight.SemiBold)
            Text(if (d.current) DevicesCopy.ACTIVE_NOW else lastActive(d.lastSeenAt, now), color = x2f.inkMuted, fontSize = 12.sp)
        }
        if (!d.current) {
            OutlinedButton(
                onClick = onLogOut,
                enabled = !busy,
                modifier = Modifier.semantics { contentDescription = DevicesCopy.logOutLabel(d.deviceLabel) },
            ) { Text(DevicesCopy.LOG_OUT, color = x2f.ink) }
        }
    }
}

@Composable
private fun TeamRow(t: SessionEntryDto, now: Long, busy: Boolean, onLogOut: () -> Unit) {
    val x2f = LocalX2fColors.current
    val m = memberOfSession(t) ?: return
    Row(modifier = Modifier.fillMaxWidth().padding(vertical = 8.dp), verticalAlignment = Alignment.CenterVertically) {
        Text(deviceInitials(m), color = x2f.team, fontWeight = FontWeight.Bold, modifier = Modifier.width(32.dp))
        Spacer(Modifier.width(6.dp))
        Column(modifier = Modifier.weight(1f)) {
            Text(m, color = x2f.ink, fontWeight = FontWeight.SemiBold)
            Text(DevicesCopy.TEAM_MEMBER, color = x2f.team, fontSize = 12.sp)
            Text("${t.deviceLabel} · ${lastActive(t.lastSeenAt, now)}", color = x2f.inkMuted, fontSize = 12.sp)
        }
        OutlinedButton(
            onClick = onLogOut,
            enabled = !busy,
            modifier = Modifier.semantics { contentDescription = DevicesCopy.teamLogOutLabel(m, t.deviceLabel) },
        ) { Text(DevicesCopy.LOG_OUT, color = x2f.ink) }
    }
}
