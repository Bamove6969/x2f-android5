package com.x2f.demo.ui.screens

import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.KeyboardArrowRight
import androidx.compose.material.icons.filled.Check
import androidx.compose.material.icons.filled.CheckCircle
import androidx.compose.material.icons.filled.Close
import androidx.compose.material.icons.filled.Info
import androidx.compose.material.icons.filled.Lock
import androidx.compose.material.icons.filled.Refresh
import androidx.compose.material.icons.filled.Warning
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.OutlinedTextFieldDefaults
import androidx.compose.material3.Slider
import androidx.compose.material3.SliderDefaults
import androidx.compose.material3.Surface
import androidx.compose.material3.Switch
import androidx.compose.material3.SwitchDefaults
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateListOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.x2f.demo.core.crypto.ChainVerificationResult
import com.x2f.demo.core.crypto.GENESIS_PREV_HASH_HEX
import com.x2f.demo.core.crypto.LogEntry
import com.x2f.demo.core.crypto.computeEntryHash
import com.x2f.demo.core.crypto.verifyChain
import com.x2f.demo.model.DemoRoute
import com.x2f.demo.ui.components.X2fAvatar
import com.x2f.demo.ui.components.X2fBadgePill
import com.x2f.demo.ui.components.X2fCard
import com.x2f.demo.ui.components.X2fFactRow
import com.x2f.demo.ui.components.X2fHoldButton
import com.x2f.demo.ui.components.X2fNoticeBanner
import com.x2f.demo.ui.components.X2fPrimaryButton
import com.x2f.demo.ui.components.X2fScreenHeader
import com.x2f.demo.ui.components.X2fSecondaryButton
import com.x2f.demo.ui.theme.LocalX2fColors
import kotlin.math.roundToInt

// ---------------------------------------------------------------------------
// Private helpers & local fixtures
// ---------------------------------------------------------------------------

@Composable
private fun StaffFilterChip(
    label: String,
    selected: Boolean,
    accent: Color,
    onClick: () -> Unit,
) {
    val x2f = LocalX2fColors.current
    Surface(
        shape = RoundedCornerShape(999.dp),
        color = if (selected) accent.copy(alpha = 0.18f) else x2f.surfaceRaised,
        border = BorderStroke(
            width = 1.dp,
            color = if (selected) accent else x2f.line.copy(alpha = 0.30f),
        ),
        modifier = Modifier.clickable(onClick = onClick),
    ) {
        Text(
            text = label,
            color = if (selected) accent else x2f.inkMuted,
            fontSize = 12.sp,
            fontWeight = if (selected) FontWeight.Bold else FontWeight.Medium,
            modifier = Modifier.padding(horizontal = 12.dp, vertical = 7.dp),
        )
    }
}

@Composable
private fun staffTextFieldColors(accent: Color) = OutlinedTextFieldDefaults.colors(
    focusedBorderColor = accent,
    unfocusedBorderColor = LocalX2fColors.current.line.copy(alpha = 0.45f),
    focusedTextColor = LocalX2fColors.current.ink,
    unfocusedTextColor = LocalX2fColors.current.ink,
    focusedLabelColor = accent,
    unfocusedLabelColor = LocalX2fColors.current.inkMuted,
    cursorColor = accent,
)

@Composable
private fun staffSwitchColors(accent: Color) = SwitchDefaults.colors(
    checkedThumbColor = LocalX2fColors.current.onMonero,
    checkedTrackColor = accent,
    uncheckedThumbColor = LocalX2fColors.current.inkMuted,
    uncheckedTrackColor = LocalX2fColors.current.surfaceRaised,
    uncheckedBorderColor = LocalX2fColors.current.line.copy(alpha = 0.4f),
)

private data class StaffMemberEntry(
    val handle: String,
    val initials: String,
    val role: String,
    val roleFilter: String,
    val onShift: Boolean,
    val shiftWindow: String,
    val activeCases: Int,
    val keyFingerprint: String,
)

private data class ActivityLogEntry(
    val entry: LogEntry,
    val category: String,
    val summary: String,
    val timestamp: String,
)

private fun buildDemoStaffActivityChain(): List<ActivityLogEntry> {
    data class Seed(
        val event: String,
        val actorKind: String,
        val actorId: String,
        val payloadJson: String,
        val category: String,
        val summary: String,
        val timestamp: String,
    )

    val seeds = listOf(
        Seed(
            event = "shift.clocked-out",
            actorKind = "staff",
            actorId = "kai_mod",
            payloadJson = """{"shift_hours":8,"cases_resolved":6,"handoff":"signed"}""",
            category = "Shifts",
            summary = "Completed 8h shift · 6 cases resolved · handoff signed cleanly.",
            timestamp = "08:02 UTC",
        ),
        Seed(
            event = "account.banned",
            actorKind = "staff",
            actorId = "mira_senior",
            payloadJson = """{"target":"harbor_lin_overseas1","action":"suspend_trading","reason":"forged_interac_receipt"}""",
            category = "Bans",
            summary = "Suspended trading for harbor_lin_overseas1 (forged Interac receipt).",
            timestamp = "11:37 UTC",
        ),
        Seed(
            event = "staff.invited",
            actorKind = "owner",
            actorId = "alex_owner",
            payloadJson = """{"candidate":"sora_mod","role":"moderator","shift":"08:00-16:00 UTC"}""",
            category = "Shifts",
            summary = "Issued signed Moderator invite token for sora_mod (08:00–16:00 UTC).",
            timestamp = "13:18 UTC",
        ),
        Seed(
            event = "lien.created",
            actorKind = "staff",
            actorId = "devon_mod",
            payloadJson = """{"lien_id":"LN-104","amount_xmr":"0.6000","withhold_pct":20}""",
            category = "Rulings",
            summary = "Created recovery lien LN-104 (0.6000 XMR @ 20% auto-withhold).",
            timestamp = "14:52 UTC",
        ),
        Seed(
            event = "dispute.ruled",
            actorKind = "staff",
            actorId = "mira_senior",
            payloadJson = """{"trade":"X2F-9D4W-3A","winner":"seller","amount_xmr":"3.2000"}""",
            category = "Rulings",
            summary = "Ruled trade X2F-9D4W-3A in favor of seller (3.2000 XMR released).",
            timestamp = "15:44 UTC",
        ),
        Seed(
            event = "shift.clocked-in",
            actorKind = "staff",
            actorId = "mira_senior",
            payloadJson = """{"key":"ed25519:9F4A..C21E","shift":"16:00-00:00 UTC"}""",
            category = "Shifts",
            summary = "Clocked in via FIDO2 key ed25519:9F4A…C21E (16:00–00:00 UTC).",
            timestamp = "16:01 UTC",
        ),
    )

    var prevHash = GENESIS_PREV_HASH_HEX
    return seeds.mapIndexed { index, seed ->
        val seq = (index + 1).toLong()
        val hashHex = computeEntryHash(
            seq = seq,
            event = seed.event,
            actorKind = seed.actorKind,
            actorId = seed.actorId,
            payloadJson = seed.payloadJson,
            prevHashHex = prevHash,
        )
        val entry = LogEntry(
            seq = seq,
            event = seed.event,
            actorKind = seed.actorKind,
            actorId = seed.actorId,
            payloadJson = seed.payloadJson,
            prevHashHex = prevHash,
            hashHex = hashHex,
        )
        prevHash = hashHex
        ActivityLogEntry(
            entry = entry,
            category = seed.category,
            summary = seed.summary,
            timestamp = seed.timestamp,
        )
    }
}

private fun String.shortHash(): String =
    if (length <= 12) this else "${take(6)}…${takeLast(4)}"

private data class TeamChatItem(
    val sender: String,
    val roleTag: String,
    val body: String,
    val time: String,
    val isMe: Boolean,
)

private data class JoinRequestEntry(
    val id: String,
    val handle: String,
    val initials: String,
    val proposedRole: String,
    val tradesCount: Int,
    val cleanRecord: String,
    val pgpFingerprint: String,
    val requestedAt: String,
)

// ---------------------------------------------------------------------------
// 1. StaffLoginScreen
// ---------------------------------------------------------------------------

@Composable
fun StaffLoginScreen(
    onNavigate: (DemoRoute) -> Unit,
    onBack: () -> Unit,
) {
    val x2f = LocalX2fColors.current
    var authMethod by remember { mutableStateOf("Hardware Security Key") }
    var staffHandle by remember { mutableStateOf("mira_senior") }
    var pgpSignedReply by remember { mutableStateOf("") }
    var keyTapped by remember { mutableStateOf(false) }

    Column(
        modifier = Modifier
            .fillMaxSize()
            .background(x2f.ground)
            .verticalScroll(rememberScrollState())
            .padding(horizontal = 16.dp, vertical = 14.dp),
        verticalArrangement = Arrangement.spacedBy(14.dp),
    ) {
        X2fScreenHeader(
            title = "Staff Sign-In",
            subtitle = "Hardware-backed 2FA for moderation consoles",
            onBack = onBack,
            badge = "Staff",
            badgeColor = x2f.mod,
        )

        X2fCard(borderColor = x2f.good.copy(alpha = 0.45f)) {
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Row(
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                ) {
                    Box(
                        modifier = Modifier
                            .size(10.dp)
                            .clip(CircleShape)
                            .background(x2f.good),
                    )
                    Text(
                        text = "Shift Gate Check",
                        color = x2f.ink,
                        fontWeight = FontWeight.SemiBold,
                        fontSize = 14.sp,
                    )
                }
                X2fBadgePill(text = "Inside scheduled shift", accent = x2f.good)
            }
            Spacer(Modifier.height(8.dp))
            X2fFactRow(label = "Assigned window", value = "16:00 – 00:00 UTC", mono = true)
            X2fFactRow(label = "Session ceiling", value = "4 hours · auto-lock", valueColor = x2f.mod)
        }

        X2fCard {
            Text(
                text = "Staff handle",
                color = x2f.inkMuted,
                fontSize = 12.sp,
                fontWeight = FontWeight.SemiBold,
            )
            Spacer(Modifier.height(6.dp))
            OutlinedTextField(
                value = staffHandle,
                onValueChange = { staffHandle = it },
                singleLine = true,
                label = { Text("Staff username") },
                colors = staffTextFieldColors(x2f.mod),
                modifier = Modifier.fillMaxWidth(),
            )

            Spacer(Modifier.height(14.dp))
            Text(
                text = "Second-factor challenge",
                color = x2f.inkMuted,
                fontSize = 12.sp,
                fontWeight = FontWeight.SemiBold,
            )
            Spacer(Modifier.height(8.dp))
            Row(
                modifier = Modifier.horizontalScroll(rememberScrollState()),
                horizontalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                listOf("Hardware Security Key", "PGP Challenge").forEach { method ->
                    StaffFilterChip(
                        label = method,
                        selected = authMethod == method,
                        accent = x2f.mod,
                        onClick = {
                            authMethod = method
                            keyTapped = false
                        },
                    )
                }
            }

            Spacer(Modifier.height(14.dp))
            if (authMethod == "Hardware Security Key") {
                Surface(
                    shape = RoundedCornerShape(12.dp),
                    color = x2f.surfaceRaised,
                    border = BorderStroke(
                        1.dp,
                        if (keyTapped) x2f.good.copy(alpha = 0.6f) else x2f.mod.copy(alpha = 0.4f),
                    ),
                    modifier = Modifier.fillMaxWidth(),
                ) {
                    Column(
                        modifier = Modifier.padding(14.dp),
                        verticalArrangement = Arrangement.spacedBy(8.dp),
                    ) {
                        Row(
                            verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.spacedBy(8.dp),
                        ) {
                            Icon(
                                imageVector = if (keyTapped) Icons.Filled.CheckCircle else Icons.Filled.Lock,
                                contentDescription = null,
                                tint = if (keyTapped) x2f.good else x2f.mod,
                                modifier = Modifier.size(20.dp),
                            )
                            Text(
                                text = if (keyTapped) {
                                    "YubiKey 5C NFC assertion verified"
                                } else {
                                    "Touch your registered FIDO2 security key"
                                },
                                color = x2f.ink,
                                fontWeight = FontWeight.SemiBold,
                                fontSize = 14.sp,
                            )
                        }
                        Text(
                            text = "Key ID: ed25519:9F4A…C21E · WebAuthn RP: staff.x2f.onion",
                            color = x2f.inkMuted,
                            fontFamily = FontFamily.Monospace,
                            fontSize = 11.sp,
                        )
                        X2fSecondaryButton(
                            text = if (keyTapped) "Re-verify hardware key" else "Simulate security key tap",
                            onClick = { keyTapped = true },
                            accent = if (keyTapped) x2f.good else x2f.mod,
                        )
                    }
                }
            } else {
                Surface(
                    shape = RoundedCornerShape(12.dp),
                    color = x2f.surfaceRaised,
                    modifier = Modifier.fillMaxWidth(),
                ) {
                    Column(
                        modifier = Modifier.padding(12.dp),
                        verticalArrangement = Arrangement.spacedBy(6.dp),
                    ) {
                        Text(
                            text = "Nonce challenge (expires in 180s)",
                            color = x2f.mod,
                            fontWeight = FontWeight.SemiBold,
                            fontSize = 12.sp,
                        )
                        Text(
                            text = "x2f-staff-login:mira_senior:20261203:8e9a4c11f7b2",
                            color = x2f.ink,
                            fontFamily = FontFamily.Monospace,
                            fontSize = 11.sp,
                        )
                    }
                }
                Spacer(Modifier.height(10.dp))
                OutlinedTextField(
                    value = pgpSignedReply,
                    onValueChange = { pgpSignedReply = it },
                    minLines = 2,
                    label = { Text("Paste clearsigned PGP response") },
                    placeholder = { Text("-----BEGIN PGP SIGNED MESSAGE-----") },
                    colors = staffTextFieldColors(x2f.mod),
                    modifier = Modifier.fillMaxWidth(),
                )
            }
        }

        X2fNoticeBanner(
            title = "Signed session audit",
            body = "Every staff sign-in appends an immutable entry to the hash-chained activity_log and binds rulings to your active signing key.",
            accent = x2f.mod,
        )

        val ready = staffHandle.isNotBlank() && (
            (authMethod == "Hardware Security Key" && keyTapped) ||
                (authMethod == "PGP Challenge" && pgpSignedReply.trim().length >= 8)
            )
        X2fPrimaryButton(
            text = if (ready) "Enter Staff Console" else "Verify 2FA to continue",
            onClick = { onNavigate(DemoRoute.STAFF_OVERVIEW) },
            enabled = staffHandle.isNotBlank(),
        )

        Spacer(Modifier.height(12.dp))
    }
}

// ---------------------------------------------------------------------------
// 2. StaffListScreen
// ---------------------------------------------------------------------------

@Composable
fun StaffListScreen(
    onNavigate: (DemoRoute) -> Unit,
    onBack: () -> Unit,
) {
    val x2f = LocalX2fColors.current
    var selectedRole by remember { mutableStateOf("All") }

    val staffDirectory = remember {
        listOf(
            StaffMemberEntry(
                handle = "alex_owner",
                initials = "AO",
                role = "Owner",
                roleFilter = "Owner",
                onShift = true,
                shiftWindow = "On-call · Root quorum",
                activeCases = 1,
                keyFingerprint = "ed25519:A71C…09FE",
            ),
            StaffMemberEntry(
                handle = "mira_senior",
                initials = "MS",
                role = "Senior Mod",
                roleFilter = "Senior Mod",
                onShift = true,
                shiftWindow = "16:00 – 00:00 UTC",
                activeCases = 4,
                keyFingerprint = "ed25519:9F4A…C21E",
            ),
            StaffMemberEntry(
                handle = "devon_mod",
                initials = "DM",
                role = "Mod",
                roleFilter = "Mod",
                onShift = true,
                shiftWindow = "14:00 – 22:00 UTC",
                activeCases = 3,
                keyFingerprint = "ed25519:4B82…77D1",
            ),
            StaffMemberEntry(
                handle = "kai_mod",
                initials = "KM",
                role = "Mod",
                roleFilter = "Mod",
                onShift = false,
                shiftWindow = "00:00 – 08:00 UTC",
                activeCases = 0,
                keyFingerprint = "ed25519:1E09…8A5C",
            ),
        )
    }

    val filtered = remember(selectedRole, staffDirectory) {
        if (selectedRole == "All") staffDirectory else staffDirectory.filter { it.roleFilter == selectedRole }
    }
    val onShiftCount = staffDirectory.count { it.onShift }

    Column(
        modifier = Modifier
            .fillMaxSize()
            .background(x2f.ground)
            .verticalScroll(rememberScrollState())
            .padding(horizontal = 16.dp, vertical = 14.dp),
        verticalArrangement = Arrangement.spacedBy(14.dp),
    ) {
        X2fScreenHeader(
            title = "Staff Directory",
            subtitle = "Active moderators, roles & live shift presence",
            onBack = onBack,
            badge = "$onShiftCount on shift",
            badgeColor = x2f.good,
        )

        Row(
            modifier = Modifier.horizontalScroll(rememberScrollState()),
            horizontalArrangement = Arrangement.spacedBy(8.dp),
        ) {
            listOf("All", "Owner", "Senior Mod", "Mod").forEach { role ->
                StaffFilterChip(
                    label = role,
                    selected = selectedRole == role,
                    accent = x2f.mod,
                    onClick = { selectedRole = role },
                )
            }
        }

        filtered.forEach { member ->
            val roleAccent = when (member.role) {
                "Owner" -> x2f.moneroInk
                "Senior Mod" -> x2f.mod
                else -> x2f.escrow
            }
            X2fCard(
                borderColor = if (member.onShift) roleAccent.copy(alpha = 0.42f) else null,
            ) {
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.SpaceBetween,
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    Row(
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(10.dp),
                        modifier = Modifier.weight(1f),
                    ) {
                        Box {
                            X2fAvatar(initials = member.initials, accent = roleAccent)
                            Box(
                                modifier = Modifier
                                    .size(11.dp)
                                    .align(Alignment.BottomEnd)
                                    .clip(CircleShape)
                                    .background(if (member.onShift) x2f.good else x2f.line),
                            )
                        }
                        Column {
                            Text(
                                text = member.handle,
                                color = x2f.ink,
                                fontWeight = FontWeight.Bold,
                                fontSize = 15.sp,
                            )
                            Text(
                                text = if (member.onShift) "On shift · ${member.shiftWindow}" else "Off shift · ${member.shiftWindow}",
                                color = x2f.inkMuted,
                                fontSize = 12.sp,
                            )
                        }
                    }
                    X2fBadgePill(text = member.role, accent = roleAccent)
                }

                Spacer(Modifier.height(10.dp))
                X2fFactRow(label = "Active queue", value = "${member.activeCases} cases", mono = true)
                X2fFactRow(label = "Signing key", value = member.keyFingerprint, mono = true)
            }
        }

        X2fPrimaryButton(
            text = "Invite new staff member",
            onClick = { onNavigate(DemoRoute.STAFF_INVITE) },
        )

        Spacer(Modifier.height(12.dp))
    }
}

// ---------------------------------------------------------------------------
// 3. StaffInviteScreen
// ---------------------------------------------------------------------------

@Composable
fun StaffInviteScreen(
    onNavigate: (DemoRoute) -> Unit,
    onBack: () -> Unit,
) {
    val x2f = LocalX2fColors.current
    var handle by remember { mutableStateOf("") }
    var selectedRole by remember { mutableStateOf("Moderator") }
    var selectedShift by remember { mutableStateOf("08:00 – 16:00 UTC") }
    var generatedToken by remember { mutableStateOf<String?>(null) }
    var copied by remember { mutableStateOf(false) }

    val shiftWindows = listOf(
        "00:00 – 08:00 UTC",
        "08:00 – 16:00 UTC",
        "16:00 – 00:00 UTC",
    )

    Column(
        modifier = Modifier
            .fillMaxSize()
            .background(x2f.ground)
            .verticalScroll(rememberScrollState())
            .padding(horizontal = 16.dp, vertical = 14.dp),
        verticalArrangement = Arrangement.spacedBy(14.dp),
    ) {
        X2fScreenHeader(
            title = "Invite Staff Member",
            subtitle = "Issue a signed one-time onboarding token",
            onBack = onBack,
            badge = "Signed Invite",
            badgeColor = x2f.mod,
        )

        X2fCard {
            OutlinedTextField(
                value = handle,
                onValueChange = {
                    handle = it
                    generatedToken = null
                    copied = false
                },
                singleLine = true,
                label = { Text("Candidate handle") },
                placeholder = { Text("e.g. sora_mod") },
                colors = staffTextFieldColors(x2f.mod),
                modifier = Modifier.fillMaxWidth(),
            )

            Spacer(Modifier.height(14.dp))
            Text(
                text = "Role assignment",
                color = x2f.inkMuted,
                fontSize = 12.sp,
                fontWeight = FontWeight.SemiBold,
            )
            Spacer(Modifier.height(8.dp))
            Row(
                modifier = Modifier.horizontalScroll(rememberScrollState()),
                horizontalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                listOf("Moderator", "Senior Moderator", "Support").forEach { role ->
                    StaffFilterChip(
                        label = role,
                        selected = selectedRole == role,
                        accent = x2f.mod,
                        onClick = { selectedRole = role },
                    )
                }
            }

            Spacer(Modifier.height(14.dp))
            Text(
                text = "Scheduled shift window",
                color = x2f.inkMuted,
                fontSize = 12.sp,
                fontWeight = FontWeight.SemiBold,
            )
            Spacer(Modifier.height(8.dp))
            Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                shiftWindows.forEach { window ->
                    val active = selectedShift == window
                    Surface(
                        shape = RoundedCornerShape(10.dp),
                        color = if (active) x2f.mod.copy(alpha = 0.14f) else x2f.surfaceRaised,
                        border = BorderStroke(
                            1.dp,
                            if (active) x2f.mod else x2f.line.copy(alpha = 0.25f),
                        ),
                        modifier = Modifier
                            .fillMaxWidth()
                            .clickable { selectedShift = window },
                    ) {
                        Row(
                            modifier = Modifier.padding(horizontal = 12.dp, vertical = 10.dp),
                            horizontalArrangement = Arrangement.SpaceBetween,
                            verticalAlignment = Alignment.CenterVertically,
                        ) {
                            Text(
                                text = window,
                                color = if (active) x2f.ink else x2f.inkMuted,
                                fontFamily = FontFamily.Monospace,
                                fontWeight = if (active) FontWeight.Bold else FontWeight.Medium,
                                fontSize = 13.sp,
                            )
                            if (active) {
                                Icon(
                                    imageVector = Icons.Filled.Check,
                                    contentDescription = "Selected",
                                    tint = x2f.mod,
                                    modifier = Modifier.size(18.dp),
                                )
                            }
                        }
                    }
                }
            }
        }

        X2fPrimaryButton(
            text = "Generate signed invite",
            onClick = {
                val target = handle.trim().ifBlank { "new_staff" }
                val roleCode = when (selectedRole) {
                    "Senior Moderator" -> "SRMOD"
                    "Support" -> "SUPP"
                    else -> "MOD"
                }
                generatedToken = "X2F-INV-$roleCode-${target.uppercase().take(6)}-9F4A7C2E1B"
                copied = false
            },
        )

        generatedToken?.let { token ->
            X2fCard(borderColor = x2f.good.copy(alpha = 0.55f)) {
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.SpaceBetween,
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    Text(
                        text = "One-time signed token",
                        color = x2f.good,
                        fontWeight = FontWeight.Bold,
                        fontSize = 14.sp,
                    )
                    X2fBadgePill(text = "Expires in 24h", accent = x2f.caution)
                }
                Spacer(Modifier.height(8.dp))
                Surface(
                    shape = RoundedCornerShape(10.dp),
                    color = x2f.surfaceRaised,
                    modifier = Modifier.fillMaxWidth(),
                ) {
                    Text(
                        text = token,
                        color = x2f.ink,
                        fontFamily = FontFamily.Monospace,
                        fontWeight = FontWeight.Bold,
                        fontSize = 13.sp,
                        modifier = Modifier.padding(12.dp),
                    )
                }
                Spacer(Modifier.height(8.dp))
                X2fFactRow(label = "Role", value = selectedRole, valueColor = x2f.mod)
                X2fFactRow(label = "Shift window", value = selectedShift, mono = true)
                Spacer(Modifier.height(10.dp))
                X2fSecondaryButton(
                    text = if (copied) "Copied invite token" else "Copy invite token",
                    onClick = { copied = true },
                    accent = if (copied) x2f.good else x2f.mod,
                )
            }
        }

        X2fSecondaryButton(
            text = "Back to Staff Directory",
            onClick = { onNavigate(DemoRoute.STAFF_LIST) },
            accent = x2f.escrow,
        )

        Spacer(Modifier.height(12.dp))
    }
}

// ---------------------------------------------------------------------------
// 4. StaffBanScreen
// ---------------------------------------------------------------------------

@Composable
fun StaffBanScreen(
    onNavigate: (DemoRoute) -> Unit,
    onBack: () -> Unit,
) {
    val x2f = LocalX2fColors.current
    var targetUser by remember { mutableStateOf("harbor_lin_overseas1") }
    var selectedAction by remember { mutableStateOf("Suspend trading") }
    var reason by remember { mutableStateOf("") }
    var appliedLogId by remember { mutableStateOf<String?>(null) }

    val actions = listOf(
        Triple("Restrict offers", "Hide all public listings while open trades finish", x2f.caution),
        Triple("24h cooldown", "Temporary pause on opening new trades or messages", x2f.caution),
        Triple("Suspend trading", "Freeze new escrows; active trades remain recoverable", x2f.danger),
        Triple("Permanent ban", "Revoke account access & trigger lien recovery sweep", x2f.danger),
    )

    Column(
        modifier = Modifier
            .fillMaxSize()
            .background(x2f.ground)
            .verticalScroll(rememberScrollState())
            .padding(horizontal = 16.dp, vertical = 14.dp),
        verticalArrangement = Arrangement.spacedBy(14.dp),
    ) {
        X2fScreenHeader(
            title = "Staff Ban & Limits",
            subtitle = "Signed account enforcement with audit trail",
            onBack = onBack,
            badge = "Mod Action",
            badgeColor = x2f.danger,
        )

        X2fCard {
            OutlinedTextField(
                value = targetUser,
                onValueChange = {
                    targetUser = it
                    appliedLogId = null
                },
                singleLine = true,
                label = { Text("Target username") },
                colors = staffTextFieldColors(x2f.mod),
                modifier = Modifier.fillMaxWidth(),
            )
            Spacer(Modifier.height(12.dp))
            Text(
                text = "Enforcement level",
                color = x2f.inkMuted,
                fontSize = 12.sp,
                fontWeight = FontWeight.SemiBold,
            )
            Spacer(Modifier.height(8.dp))
            Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                actions.forEach { (title, desc, accent) ->
                    val isSelected = selectedAction == title
                    Surface(
                        shape = RoundedCornerShape(12.dp),
                        color = if (isSelected) accent.copy(alpha = 0.14f) else x2f.surfaceRaised,
                        border = BorderStroke(
                            width = if (isSelected) 1.5.dp else 1.dp,
                            color = if (isSelected) accent else x2f.line.copy(alpha = 0.28f),
                        ),
                        modifier = Modifier
                            .fillMaxWidth()
                            .clickable {
                                selectedAction = title
                                appliedLogId = null
                            },
                    ) {
                        Row(
                            modifier = Modifier.padding(12.dp),
                            horizontalArrangement = Arrangement.SpaceBetween,
                            verticalAlignment = Alignment.CenterVertically,
                        ) {
                            Column(modifier = Modifier.weight(1f)) {
                                Text(
                                    text = title,
                                    color = if (isSelected) accent else x2f.ink,
                                    fontWeight = FontWeight.Bold,
                                    fontSize = 14.sp,
                                )
                                Spacer(Modifier.height(2.dp))
                                Text(
                                    text = desc,
                                    color = x2f.inkMuted,
                                    fontSize = 12.sp,
                                    lineHeight = 16.sp,
                                )
                            }
                            if (isSelected) {
                                Spacer(Modifier.width(8.dp))
                                Icon(
                                    imageVector = Icons.Filled.CheckCircle,
                                    contentDescription = "Selected",
                                    tint = accent,
                                    modifier = Modifier.size(20.dp),
                                )
                            }
                        }
                    }
                }
            }

            Spacer(Modifier.height(12.dp))
            OutlinedTextField(
                value = reason,
                onValueChange = { reason = it },
                minLines = 3,
                label = { Text("Required reason (logged publicly to user)") },
                placeholder = { Text("Cite dispute code, evidence hash, or policy rule…") },
                colors = staffTextFieldColors(x2f.danger),
                modifier = Modifier.fillMaxWidth(),
            )
        }

        if (appliedLogId != null) {
            X2fNoticeBanner(
                title = "Action signed & logged (${appliedLogId})",
                body = "$selectedAction applied to ${targetUser.ifBlank { "target" }}. Hash-chained entry appended to activity_log and user notified.",
                accent = x2f.good,
            )
            X2fSecondaryButton(
                text = "View in Signed Activity Log",
                onClick = { onNavigate(DemoRoute.STAFF_LOG) },
                accent = x2f.mod,
            )
        } else {
            if (reason.trim().length < 6) {
                X2fNoticeBanner(
                    title = "Reason required before signing",
                    body = "Enter a brief policy justification above (at least 6 characters) to unlock the signed hold-to-apply button.",
                    accent = x2f.caution,
                )
            } else {
                X2fHoldButton(
                    idleLabel = "Hold to sign & apply action",
                    holdingLabel = "Signing with staff key…",
                    accent = x2f.danger,
                    onConfirmed = {
                        appliedLogId = "LOG-1483 · sha256:7d3c…a91b"
                    },
                )
            }
        }

        Spacer(Modifier.height(12.dp))
    }
}

// ---------------------------------------------------------------------------
// 5. StaffLogScreen
// ---------------------------------------------------------------------------

@Composable
fun StaffLogScreen(
    onNavigate: (DemoRoute) -> Unit,
    onBack: () -> Unit,
) {
    val x2f = LocalX2fColors.current
    var selectedFilter by remember { mutableStateOf("All") }
    var reverifyPulse by remember { mutableIntStateOf(0) }
    var simulateTamper by remember { mutableStateOf(false) }

    val baseChain = remember { buildDemoStaffActivityChain() }

    val activeChain = remember(baseChain, simulateTamper) {
        if (!simulateTamper) {
            baseChain
        } else {
            baseChain.map { item ->
                if (item.entry.seq == 5L) {
                    item.copy(
                        entry = item.entry.copy(
                            payloadJson = item.entry.payloadJson.replace("3.2000", "9.2000"),
                        ),
                        summary = "Ruled trade X2F-9D4W-3A in favor of seller (9.2000 XMR released) · 1 payload byte flipped.",
                    )
                } else {
                    item
                }
            }
        }
    }

    val verificationResult = remember(activeChain, reverifyPulse) {
        verifyChain(activeChain.map { it.entry })
    }
    val isChainIntact = verificationResult is ChainVerificationResult.Valid
    val brokenSeq = (verificationResult as? ChainVerificationResult.Broken)?.seq
    val statusAccent = if (isChainIntact) x2f.good else x2f.danger
    val statusLabel = when (verificationResult) {
        is ChainVerificationResult.Valid -> "Chain verified · SHA-256 intact"
        is ChainVerificationResult.Broken -> "Tamper detected at seq #${verificationResult.seq}"
    }
    val headHash = activeChain.lastOrNull()?.entry?.hashHex ?: GENESIS_PREV_HASH_HEX

    val filtered = remember(selectedFilter, activeChain) {
        val newestFirst = activeChain.asReversed()
        if (selectedFilter == "All") newestFirst else newestFirst.filter { it.category == selectedFilter }
    }

    Column(
        modifier = Modifier
            .fillMaxSize()
            .background(x2f.ground)
            .verticalScroll(rememberScrollState())
            .padding(horizontal = 16.dp, vertical = 14.dp),
        verticalArrangement = Arrangement.spacedBy(14.dp),
    ) {
        X2fScreenHeader(
            title = "Signed Activity Log",
            subtitle = "Tamper-evident hash-chained activity_log",
            onBack = onBack,
            badge = "Audit",
            badgeColor = x2f.mod,
        )

        X2fCard(borderColor = statusAccent.copy(alpha = if (isChainIntact) 0.45f else 0.75f)) {
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically,
            ) {
                X2fBadgePill(text = statusLabel, accent = statusAccent)
            }
            Spacer(Modifier.height(10.dp))
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.spacedBy(8.dp),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Surface(
                    shape = RoundedCornerShape(8.dp),
                    color = if (simulateTamper) x2f.danger.copy(alpha = 0.16f) else x2f.surfaceRaised,
                    border = BorderStroke(
                        1.dp,
                        if (simulateTamper) x2f.danger else x2f.line.copy(alpha = 0.35f),
                    ),
                    modifier = Modifier.clickable { simulateTamper = !simulateTamper },
                ) {
                    Row(
                        modifier = Modifier.padding(horizontal = 10.dp, vertical = 6.dp),
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(5.dp),
                    ) {
                        Icon(
                            imageVector = if (simulateTamper) Icons.Filled.Warning else Icons.Filled.CheckCircle,
                            contentDescription = "Simulate tamper",
                            tint = if (simulateTamper) x2f.danger else x2f.inkMuted,
                            modifier = Modifier.size(14.dp),
                        )
                        Text(
                            text = if (simulateTamper) "Simulate tamper: ON" else "Simulate tamper",
                            color = if (simulateTamper) x2f.danger else x2f.ink,
                            fontSize = 11.sp,
                            fontWeight = FontWeight.SemiBold,
                        )
                    }
                }
                Surface(
                    shape = RoundedCornerShape(8.dp),
                    color = x2f.surfaceRaised,
                    border = BorderStroke(1.dp, x2f.line.copy(alpha = 0.30f)),
                    modifier = Modifier.clickable { reverifyPulse++ },
                ) {
                    Row(
                        modifier = Modifier.padding(horizontal = 10.dp, vertical = 6.dp),
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(4.dp),
                    ) {
                        Icon(
                            imageVector = Icons.Filled.Refresh,
                            contentDescription = "Re-verify chain",
                            tint = statusAccent,
                            modifier = Modifier.size(14.dp),
                        )
                        Text(
                            text = if (reverifyPulse == 0) "Re-verify" else "Verified ×$reverifyPulse",
                            color = statusAccent,
                            fontSize = 11.sp,
                            fontWeight = FontWeight.SemiBold,
                        )
                    }
                }
            }
            Spacer(Modifier.height(10.dp))
            X2fFactRow(label = "Entries verified", value = "${activeChain.size} chained", mono = true)
            X2fFactRow(label = "Head hash", value = "sha256:${headHash.shortHash()}", mono = true)
            X2fFactRow(label = "Genesis anchor", value = "sha256:${GENESIS_PREV_HASH_HEX.shortHash()}", mono = true)
            if (verificationResult is ChainVerificationResult.Broken) {
                X2fFactRow(
                    label = "Failure reason",
                    value = verificationResult.reason,
                    valueColor = x2f.danger,
                    mono = true,
                )
            }
        }

        Row(
            modifier = Modifier.horizontalScroll(rememberScrollState()),
            horizontalArrangement = Arrangement.spacedBy(8.dp),
        ) {
            listOf("All", "Shifts", "Rulings", "Bans").forEach { filter ->
                StaffFilterChip(
                    label = filter,
                    selected = selectedFilter == filter,
                    accent = x2f.mod,
                    onClick = { selectedFilter = filter },
                )
            }
        }

        filtered.forEach { item ->
            val logEntry = item.entry
            val isBrokenEntry = brokenSeq == logEntry.seq
            val accent = when {
                isBrokenEntry -> x2f.danger
                item.category == "Bans" -> x2f.danger
                item.category == "Rulings" -> x2f.escrow
                else -> x2f.mod
            }
            X2fCard(
                borderColor = if (isBrokenEntry) x2f.danger.copy(alpha = 0.80f) else null,
            ) {
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.SpaceBetween,
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    Text(
                        text = "#${logEntry.seq} · ${logEntry.event}",
                        color = if (isBrokenEntry) x2f.danger else x2f.ink,
                        fontFamily = FontFamily.Monospace,
                        fontWeight = FontWeight.Bold,
                        fontSize = 13.sp,
                    )
                    X2fBadgePill(
                        text = if (isBrokenEntry) "Hash mismatch" else item.timestamp,
                        accent = accent,
                    )
                }
                Spacer(Modifier.height(6.dp))
                Text(
                    text = item.summary,
                    color = x2f.ink,
                    fontSize = 13.sp,
                    lineHeight = 19.sp,
                )
                Spacer(Modifier.height(8.dp))
                X2fFactRow(label = "Actor", value = "${logEntry.actorId} (${logEntry.actorKind})", valueColor = x2f.mod)
                X2fFactRow(
                    label = "Chain link",
                    value = "${logEntry.prevHashHex.shortHash()} → ${logEntry.hashHex.shortHash()}",
                    valueColor = if (isBrokenEntry) x2f.danger else x2f.ink,
                    mono = true,
                )
            }
        }

        X2fSecondaryButton(
            text = "Open Staff Overview",
            onClick = { onNavigate(DemoRoute.STAFF_OVERVIEW) },
            accent = x2f.mod,
        )

        Spacer(Modifier.height(12.dp))
    }
}

// ---------------------------------------------------------------------------
// 6. StaffMyPayScreen
// ---------------------------------------------------------------------------

@Composable
fun StaffMyPayScreen(
    onNavigate: (DemoRoute) -> Unit,
    onBack: () -> Unit,
) {
    val x2f = LocalX2fColors.current
    var showPaidHistory by remember { mutableStateOf(false) }

    val shifts = listOf(
        Triple("Dec 02 · 16:00–00:00 UTC", "8.0h · 9 cases", "0.6400 XMR"),
        Triple("Dec 01 · 16:00–00:00 UTC", "8.0h · 7 cases", "0.6400 XMR"),
        Triple("Nov 30 · 16:00–00:00 UTC", "6.5h · 5 cases", "0.5200 XMR"),
        Triple("Nov 29 · Appeal bonus", "Round 2 panel", "0.1800 XMR"),
    )

    Column(
        modifier = Modifier
            .fillMaxSize()
            .background(x2f.ground)
            .verticalScroll(rememberScrollState())
            .padding(horizontal = 16.dp, vertical = 14.dp),
        verticalArrangement = Arrangement.spacedBy(14.dp),
    ) {
        X2fScreenHeader(
            title = "My Shift Pay",
            subtitle = "Accrued XMR stipends & verified payout ledger",
            onBack = onBack,
            badge = "Senior Mod",
            badgeColor = x2f.mod,
        )

        X2fCard(borderColor = x2f.monero.copy(alpha = 0.5f)) {
            Text(
                text = "CURRENT PERIOD ACCRUED",
                color = x2f.inkMuted,
                fontSize = 11.sp,
                fontWeight = FontWeight.Bold,
                letterSpacing = 0.6.sp,
            )
            Spacer(Modifier.height(4.dp))
            Text(
                text = "1.9800 XMR",
                color = x2f.moneroInk,
                fontSize = 32.sp,
                fontWeight = FontWeight.Bold,
                fontFamily = FontFamily.Monospace,
            )
            Spacer(Modifier.height(4.dp))
            Text(
                text = "≈ $491.83 CAD · Next scheduled payout: Sunday 00:00 UTC",
                color = x2f.inkMuted,
                fontSize = 12.sp,
            )
            Spacer(Modifier.height(10.dp))
            X2fFactRow(label = "Verified shift hours", value = "22.5 hrs", mono = true)
            X2fFactRow(label = "Base rate", value = "0.0800 XMR / hr", mono = true)
        }

        X2fCard {
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Text(
                    text = "Shift breakdown",
                    color = x2f.ink,
                    fontWeight = FontWeight.Bold,
                    fontSize = 15.sp,
                )
                X2fBadgePill(text = "4 entries", accent = x2f.mod)
            }
            Spacer(Modifier.height(10.dp))
            shifts.forEachIndexed { idx, (label, meta, amount) ->
                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(vertical = 7.dp),
                    horizontalArrangement = Arrangement.SpaceBetween,
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    Column(modifier = Modifier.weight(1f)) {
                        Text(text = label, color = x2f.ink, fontSize = 13.sp, fontWeight = FontWeight.SemiBold)
                        Text(text = meta, color = x2f.inkMuted, fontSize = 12.sp)
                    }
                    Text(
                        text = amount,
                        color = x2f.good,
                        fontFamily = FontFamily.Monospace,
                        fontWeight = FontWeight.Bold,
                        fontSize = 13.sp,
                    )
                }
                if (idx < shifts.lastIndex) {
                    HorizontalDivider(color = x2f.line.copy(alpha = 0.2f))
                }
            }
        }

        X2fCard(borderColor = x2f.escrow.copy(alpha = 0.42f)) {
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Text(
                    text = "Pinned payout wallet",
                    color = x2f.ink,
                    fontWeight = FontWeight.Bold,
                    fontSize = 14.sp,
                )
                X2fBadgePill(text = "Weekly auto", accent = x2f.good)
            }
            Spacer(Modifier.height(8.dp))
            Text(
                text = "888tNkZrPN6JsEgekjMnABU4TBzc2Dt29EPAvkRxbANsAnjyPbb3iQ1YBRk1UXcdRsiKc9dhwMVgN5S9cQUiyoogDavup3H",
                color = x2f.inkMuted,
                fontFamily = FontFamily.Monospace,
                fontSize = 11.sp,
                maxLines = 2,
                overflow = TextOverflow.Ellipsis,
            )
            Spacer(Modifier.height(10.dp))
            X2fPrimaryButton(
                text = "Configure payout wallet",
                onClick = { onNavigate(DemoRoute.STAFF_PAY_SETUP) },
            )
        }

        X2fSecondaryButton(
            text = if (showPaidHistory) "Hide previous payouts" else "Show previous payouts (2)",
            onClick = { showPaidHistory = !showPaidHistory },
            accent = x2f.mod,
        )

        if (showPaidHistory) {
            X2fCard {
                X2fFactRow(label = "Nov 24 · tx 8f2a…91e4", value = "2.5600 XMR", mono = true, valueColor = x2f.good)
                X2fFactRow(label = "Nov 17 · tx 3c19…44d2", value = "2.4000 XMR", mono = true, valueColor = x2f.good)
            }
        }

        Spacer(Modifier.height(12.dp))
    }
}

/** The staff payout screen's sample (a mainnet subaddress). */
private const val STAFF_DEMO_MAINNET_SUBADDRESS =
    "888tNkZrPN6JsEgekjMnABU4TBzc2Dt29EPAvkRxbANsAnjyPbb3iQ1YBRk1UXcdRsiKc9dhwMVgN5S9cQUiyoogDavup3H"

// ---------------------------------------------------------------------------
// 7. StaffPaySetupScreen
// ---------------------------------------------------------------------------

@Composable
fun StaffPaySetupScreen(
    onNavigate: (DemoRoute) -> Unit,
    onBack: () -> Unit,
    /** The build's Monero network (`-Px2f.moneroNetwork`); mainnet when the build names none. */
    network: com.x2f.demo.core.escrow.MoneroNetwork = com.x2f.demo.core.escrow.EscrowDaemonConfig.buildNetwork(),
) {
    val x2f = LocalX2fColors.current
    val sub = com.x2f.demo.core.crypto.MoneroAddressPrefixes.of(network).subaddress
    val netName = network.name.lowercase(java.util.Locale.ROOT)
    var subaddress by remember(network) {
        // The demo's sample subaddress is a mainnet one: another network starts empty.
        mutableStateOf(if (network == com.x2f.demo.core.escrow.MoneroNetwork.MAINNET) STAFF_DEMO_MAINNET_SUBADDRESS else "")
    }
    var cadence by remember { mutableStateOf("Weekly") }
    var saved by remember { mutableStateOf(false) }

    val trimmed = subaddress.trim()
    // Decoded: the network tag and the Keccak checksum, not only the prefix and the alphabet.
    val isValid = com.x2f.demo.core.crypto.isChecksummedMoneroSubaddress(trimmed, network)

    Column(
        modifier = Modifier
            .fillMaxSize()
            .background(x2f.ground)
            .verticalScroll(rememberScrollState())
            .padding(horizontal = 16.dp, vertical = 14.dp),
        verticalArrangement = Arrangement.spacedBy(14.dp),
    ) {
        X2fScreenHeader(
            title = "Staff Payout Wallet",
            subtitle = "Configure Monero subaddress & payout cadence",
            onBack = onBack,
            badge = if (isValid) "Valid $sub…" else "Check addr",
            badgeColor = if (isValid) x2f.good else x2f.caution,
        )

        X2fCard {
            OutlinedTextField(
                value = subaddress,
                onValueChange = {
                    subaddress = it
                    saved = false
                },
                minLines = 3,
                label = { Text("Monero $netName subaddress (starts with $sub, 95 chars)") },
                colors = staffTextFieldColors(if (isValid) x2f.good else x2f.caution),
                modifier = Modifier.fillMaxWidth(),
            )
            Spacer(Modifier.height(8.dp))
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Text(
                    text = if (isValid) "Valid $netName subaddress (95 chars)" else "Must be a 95-char $netName subaddress starting with $sub",
                    color = if (isValid) x2f.good else x2f.caution,
                    fontSize = 12.sp,
                    fontWeight = FontWeight.SemiBold,
                )
                Text(
                    text = "${trimmed.length}/95",
                    color = x2f.inkMuted,
                    fontFamily = FontFamily.Monospace,
                    fontSize = 11.sp,
                )
            }

            Spacer(Modifier.height(14.dp))
            Text(
                text = "Auto-payout cadence",
                color = x2f.inkMuted,
                fontSize = 12.sp,
                fontWeight = FontWeight.SemiBold,
            )
            Spacer(Modifier.height(8.dp))
            Row(
                modifier = Modifier.horizontalScroll(rememberScrollState()),
                horizontalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                listOf("Weekly", "Bi-weekly", "Manual").forEach { option ->
                    StaffFilterChip(
                        label = option,
                        selected = cadence == option,
                        accent = x2f.mod,
                        onClick = {
                            cadence = option
                            saved = false
                        },
                    )
                }
            }
        }

        if (saved) {
            X2fNoticeBanner(
                title = "Payout configuration saved",
                body = "Subaddress pinned with $cadence cadence. Address changes undergo a 24h security cooldown before treasury disbursement.",
                accent = x2f.good,
            )
        }

        X2fPrimaryButton(
            text = "Save payout wallet",
            onClick = { saved = true },
            enabled = isValid,
        )

        X2fSecondaryButton(
            text = "Back to My Shift Pay",
            onClick = { onNavigate(DemoRoute.STAFF_MY_PAY) },
            accent = x2f.mod,
        )

        Spacer(Modifier.height(12.dp))
    }
}

// ---------------------------------------------------------------------------
// 8. StaffPerformanceScreen
// ---------------------------------------------------------------------------

@Composable
fun StaffPerformanceScreen(
    onNavigate: (DemoRoute) -> Unit,
    onBack: () -> Unit,
) {
    val x2f = LocalX2fColors.current
    var windowRange by remember { mutableStateOf("Last 30d") }

    val weeklyBars = remember(windowRange) {
        if (windowRange == "Last 30d") {
            listOf(
                Triple("Wk 1", 32, 0.72f),
                Triple("Wk 2", 38, 0.86f),
                Triple("Wk 3", 29, 0.65f),
                Triple("Wk 4", 43, 0.96f),
            )
        } else {
            listOf(
                Triple("Sep", 118, 0.78f),
                Triple("Oct", 131, 0.87f),
                Triple("Nov", 142, 0.95f),
                Triple("Dec", 48, 0.42f),
            )
        }
    }

    Column(
        modifier = Modifier
            .fillMaxSize()
            .background(x2f.ground)
            .verticalScroll(rememberScrollState())
            .padding(horizontal = 16.dp, vertical = 14.dp),
        verticalArrangement = Arrangement.spacedBy(14.dp),
    ) {
        X2fScreenHeader(
            title = "Mod Performance",
            subtitle = "Resolution speed, accuracy & shift reliability",
            onBack = onBack,
            badge = "Top 10%",
            badgeColor = x2f.good,
        )

        Row(
            modifier = Modifier.horizontalScroll(rememberScrollState()),
            horizontalArrangement = Arrangement.spacedBy(8.dp),
        ) {
            listOf("Last 30d", "Quarter").forEach { range ->
                StaffFilterChip(
                    label = range,
                    selected = windowRange == range,
                    accent = x2f.mod,
                    onClick = { windowRange = range },
                )
            }
        }

        // 2x2 KPI tiles
        Row(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.spacedBy(10.dp),
        ) {
            PerformanceKpiTile(
                label = "Cases resolved",
                value = "142",
                delta = "+12% vs avg",
                accent = x2f.mod,
                modifier = Modifier.weight(1f),
            )
            PerformanceKpiTile(
                label = "Median ruling",
                value = "19m",
                delta = "SLA target <30m",
                accent = x2f.escrow,
                modifier = Modifier.weight(1f),
            )
        }
        Row(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.spacedBy(10.dp),
        ) {
            PerformanceKpiTile(
                label = "Appeal overturn",
                value = "1.4%",
                delta = "2 of 142 rulings",
                accent = x2f.good,
                modifier = Modifier.weight(1f),
            )
            PerformanceKpiTile(
                label = "On-time shifts",
                value = "99%",
                delta = "0 missed handoffs",
                accent = x2f.good,
                modifier = Modifier.weight(1f),
            )
        }

        X2fCard {
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Text(
                    text = "Weekly ruling breakdown",
                    color = x2f.ink,
                    fontWeight = FontWeight.Bold,
                    fontSize = 15.sp,
                )
                X2fBadgePill(text = windowRange, accent = x2f.mod)
            }
            Spacer(Modifier.height(12.dp))
            Column(verticalArrangement = Arrangement.spacedBy(10.dp)) {
                weeklyBars.forEach { (label, count, ratio) ->
                    Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
                        Row(
                            modifier = Modifier.fillMaxWidth(),
                            horizontalArrangement = Arrangement.SpaceBetween,
                        ) {
                            Text(text = label, color = x2f.inkMuted, fontSize = 12.sp, fontWeight = FontWeight.SemiBold)
                            Text(
                                text = "$count rulings",
                                color = x2f.ink,
                                fontFamily = FontFamily.Monospace,
                                fontWeight = FontWeight.Bold,
                                fontSize = 12.sp,
                            )
                        }
                        Box(
                            modifier = Modifier
                                .fillMaxWidth()
                                .height(10.dp)
                                .clip(RoundedCornerShape(999.dp))
                                .background(x2f.surfaceRaised),
                        ) {
                            Box(
                                modifier = Modifier
                                    .fillMaxWidth(ratio)
                                    .height(10.dp)
                                    .clip(RoundedCornerShape(999.dp))
                                    .background(x2f.mod),
                            )
                        }
                    }
                }
            }
        }

        X2fSecondaryButton(
            text = "Open Mod Queue",
            onClick = { onNavigate(DemoRoute.MOD_QUEUE) },
            accent = x2f.mod,
        )

        Spacer(Modifier.height(12.dp))
    }
}

@Composable
private fun PerformanceKpiTile(
    label: String,
    value: String,
    delta: String,
    accent: Color,
    modifier: Modifier = Modifier,
) {
    val x2f = LocalX2fColors.current
    X2fCard(
        modifier = modifier,
        borderColor = accent.copy(alpha = 0.35f),
    ) {
        Text(text = label, color = x2f.inkMuted, fontSize = 12.sp, fontWeight = FontWeight.Medium)
        Spacer(Modifier.height(6.dp))
        Text(
            text = value,
            color = accent,
            fontSize = 26.sp,
            fontWeight = FontWeight.Bold,
            fontFamily = FontFamily.Monospace,
        )
        Spacer(Modifier.height(4.dp))
        Text(text = delta, color = x2f.inkMuted, fontSize = 11.sp)
    }
}

// ---------------------------------------------------------------------------
// 9. StaffSettingsScreen
// ---------------------------------------------------------------------------

@Composable
fun StaffSettingsScreen(
    onNavigate: (DemoRoute) -> Unit,
    onBack: () -> Unit,
) {
    val x2f = LocalX2fColors.current
    var acceptingAssignments by remember { mutableStateOf(true) }
    var weekendBackup by remember { mutableStateOf(false) }
    var jabberEscalations by remember { mutableStateOf(true) }
    var queueCap by remember { mutableFloatStateOf(5f) }
    var saved by remember { mutableStateOf(false) }

    Column(
        modifier = Modifier
            .fillMaxSize()
            .background(x2f.ground)
            .verticalScroll(rememberScrollState())
            .padding(horizontal = 16.dp, vertical = 14.dp),
        verticalArrangement = Arrangement.spacedBy(14.dp),
    ) {
        X2fScreenHeader(
            title = "Staff Shift Settings",
            subtitle = "Availability, queue caps & escalation alerts",
            onBack = onBack,
            badge = "On-Shift",
            badgeColor = x2f.mod,
        )

        X2fCard {
            StaffSettingToggleRow(
                title = "Accept shift auto-assignments",
                subtitle = "Route new disputes to your queue during 16:00–00:00 UTC",
                checked = acceptingAssignments,
                accent = x2f.mod,
                onCheckedChange = {
                    acceptingAssignments = it
                    saved = false
                },
            )
            HorizontalDivider(color = x2f.line.copy(alpha = 0.2f), modifier = Modifier.padding(vertical = 8.dp))
            StaffSettingToggleRow(
                title = "Weekend overflow standby",
                subtitle = "Allow Round-2 appeal panel invitations on weekends",
                checked = weekendBackup,
                accent = x2f.mod,
                onCheckedChange = {
                    weekendBackup = it
                    saved = false
                },
            )
            HorizontalDivider(color = x2f.line.copy(alpha = 0.2f), modifier = Modifier.padding(vertical = 8.dp))
            StaffSettingToggleRow(
                title = "Jabber urgent-escalation alerts",
                subtitle = "Ping OMEMO XMPP when high-value disputes exceed 20m SLA",
                checked = jabberEscalations,
                accent = x2f.escrow,
                onCheckedChange = {
                    jabberEscalations = it
                    saved = false
                },
            )
        }

        X2fCard {
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Text(
                    text = "Auto-assign queue cap",
                    color = x2f.ink,
                    fontWeight = FontWeight.Bold,
                    fontSize = 15.sp,
                )
                X2fBadgePill(
                    text = "${queueCap.roundToInt()} active cases",
                    accent = x2f.mod,
                )
            }
            Spacer(Modifier.height(6.dp))
            Text(
                text = "Pause automatic case routing once your active dispute count reaches this ceiling.",
                color = x2f.inkMuted,
                fontSize = 12.sp,
            )
            Spacer(Modifier.height(8.dp))
            Slider(
                value = queueCap,
                onValueChange = {
                    queueCap = it
                    saved = false
                },
                valueRange = 1f..10f,
                steps = 8,
                colors = SliderDefaults.colors(
                    thumbColor = x2f.mod,
                    activeTrackColor = x2f.mod,
                    inactiveTrackColor = x2f.surfaceRaised,
                ),
            )
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.SpaceBetween,
            ) {
                Text("1 case", color = x2f.inkMuted, fontSize = 11.sp)
                Text("10 active cases", color = x2f.inkMuted, fontSize = 11.sp)
            }
        }

        if (saved) {
            X2fNoticeBanner(
                title = "Staff shift preferences saved",
                body = "Queue cap set to ${queueCap.roundToInt()} active cases. Jabber urgent escalations ${if (jabberEscalations) "enabled" else "paused"}.",
                accent = x2f.good,
            )
        }

        X2fPrimaryButton(
            text = "Save shift settings",
            onClick = { saved = true },
        )

        X2fSecondaryButton(
            text = "Manage Jabber / XMPP Setup",
            onClick = { onNavigate(DemoRoute.JABBER_SETUP) },
            accent = x2f.escrow,
        )

        Spacer(Modifier.height(12.dp))
    }
}

@Composable
private fun StaffSettingToggleRow(
    title: String,
    subtitle: String,
    checked: Boolean,
    accent: Color,
    onCheckedChange: (Boolean) -> Unit,
) {
    val x2f = LocalX2fColors.current
    Row(
        modifier = Modifier.fillMaxWidth(),
        horizontalArrangement = Arrangement.SpaceBetween,
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Column(modifier = Modifier.weight(1f).padding(end = 12.dp)) {
            Text(text = title, color = x2f.ink, fontWeight = FontWeight.SemiBold, fontSize = 14.sp)
            Spacer(Modifier.height(2.dp))
            Text(text = subtitle, color = x2f.inkMuted, fontSize = 12.sp, lineHeight = 16.sp)
        }
        Switch(
            checked = checked,
            onCheckedChange = onCheckedChange,
            colors = staffSwitchColors(accent),
        )
    }
}

// ---------------------------------------------------------------------------
// 10. StaffImportVerifyScreen
// ---------------------------------------------------------------------------

@Composable
fun StaffImportVerifyScreen(
    onNavigate: (DemoRoute) -> Unit,
    onBack: () -> Unit,
) {
    val x2f = LocalX2fColors.current
    var activated by remember { mutableStateOf(false) }

    Column(
        modifier = Modifier
            .fillMaxSize()
            .background(x2f.ground)
            .verticalScroll(rememberScrollState())
            .padding(horizontal = 16.dp, vertical = 14.dp),
        verticalArrangement = Arrangement.spacedBy(14.dp),
    ) {
        X2fScreenHeader(
            title = "Verify Key Import",
            subtitle = "Confirm Ed25519 staff signing key & quorum attestation",
            onBack = onBack,
            badge = if (activated) "Active" else "Quorum Ready",
            badgeColor = if (activated) x2f.good else x2f.mod,
        )

        X2fCard(borderColor = x2f.mod.copy(alpha = 0.45f)) {
            Text(
                text = "ED25519 SIGNING KEY FINGERPRINT",
                color = x2f.inkMuted,
                fontSize = 11.sp,
                fontWeight = FontWeight.Bold,
                letterSpacing = 0.5.sp,
            )
            Spacer(Modifier.height(8.dp))
            Surface(
                shape = RoundedCornerShape(10.dp),
                color = x2f.surfaceRaised,
                modifier = Modifier.fillMaxWidth(),
            ) {
                Text(
                    text = "ed25519:9F4A 7C2E 1B08 4D31\n88E2 A104 6B90 C21E",
                    color = x2f.ink,
                    fontFamily = FontFamily.Monospace,
                    fontWeight = FontWeight.Bold,
                    fontSize = 14.sp,
                    lineHeight = 20.sp,
                    modifier = Modifier.padding(12.dp),
                )
            }
            Spacer(Modifier.height(10.dp))
            X2fFactRow(label = "Staff handle", value = "mira_senior", valueColor = x2f.mod)
            X2fFactRow(label = "Key binding", value = "Hardware FIDO2 + Ed25519")
            X2fFactRow(label = "Imported at", value = "2026-12-03 15:48 UTC", mono = true)
        }

        X2fCard(borderColor = x2f.good.copy(alpha = 0.45f)) {
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Text(
                    text = "Quorum attestation",
                    color = x2f.ink,
                    fontWeight = FontWeight.Bold,
                    fontSize = 15.sp,
                )
                X2fBadgePill(text = "2 of 3 senior keys signed", accent = x2f.good)
            }
            Spacer(Modifier.height(10.dp))
            X2fFactRow(label = "alex_owner (Root)", value = "Signed · 15:50 UTC", valueColor = x2f.good)
            X2fFactRow(label = "devon_mod (Senior)", value = "Signed · 15:54 UTC", valueColor = x2f.good)
            X2fFactRow(label = "kai_mod (Standby)", value = "Optional · threshold met", valueColor = x2f.inkMuted)
        }

        if (activated) {
            X2fNoticeBanner(
                title = "Staff signing key activated",
                body = "Key ed25519:9F4A…C21E is now live for dispute rulings and signed activity_log entries.",
                accent = x2f.good,
            )
            X2fPrimaryButton(
                text = "Go to Staff Overview",
                onClick = { onNavigate(DemoRoute.STAFF_OVERVIEW) },
            )
        } else {
            X2fPrimaryButton(
                text = "Verify & activate key",
                onClick = { activated = true },
            )
        }

        Spacer(Modifier.height(12.dp))
    }
}

// ---------------------------------------------------------------------------
// 11. OwnerSetupScreen
// ---------------------------------------------------------------------------

@Composable
fun OwnerSetupScreen(
    onNavigate: (DemoRoute) -> Unit,
    onBack: () -> Unit,
) {
    val x2f = LocalX2fColors.current
    val verifiedSteps = remember { mutableStateListOf(true, true, true, false) }

    val steps = listOf(
        Triple("Root hardware key", "YubiKey 5C FIPS · ed25519:A71C…09FE bound offline", "Hardware"),
        Triple("Emergency recovery quorum", "3-of-5 Shamir shares distributed to cold trustees", "3-of-5"),
        Triple("Fee treasury subaddress", "84B2…9xQp pinned with view-only audit key", "Treasury"),
        Triple("Audit log genesis hash", "sha256:0000…f8a1 anchored at Monero block 3,281,400", "Genesis"),
    )

    val completedCount = verifiedSteps.count { it }

    Column(
        modifier = Modifier
            .fillMaxSize()
            .background(x2f.ground)
            .verticalScroll(rememberScrollState())
            .padding(horizontal = 16.dp, vertical = 14.dp),
        verticalArrangement = Arrangement.spacedBy(14.dp),
    ) {
        X2fScreenHeader(
            title = "Owner Genesis Setup",
            subtitle = "Zero-trust bootstrap checklist & root ceremony",
            onBack = onBack,
            badge = "$completedCount/4 verified",
            badgeColor = if (completedCount == 4) x2f.good else x2f.caution,
        )

        X2fNoticeBanner(
            title = "Genesis ceremony integrity",
            body = "Tap each step below to toggle hardware attestation verification before sealing the marketplace root state.",
            accent = x2f.mod,
        )

        steps.forEachIndexed { index, (title, detail, tag) ->
            val checked = verifiedSteps[index]
            X2fCard(
                borderColor = if (checked) x2f.good.copy(alpha = 0.45f) else x2f.line.copy(alpha = 0.3f),
                onClick = { verifiedSteps[index] = !checked },
            ) {
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.SpaceBetween,
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    Row(
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(10.dp),
                        modifier = Modifier.weight(1f),
                    ) {
                        Icon(
                            imageVector = if (checked) Icons.Filled.CheckCircle else Icons.Filled.Info,
                            contentDescription = null,
                            tint = if (checked) x2f.good else x2f.caution,
                            modifier = Modifier.size(22.dp),
                        )
                        Column {
                            Text(
                                text = title,
                                color = x2f.ink,
                                fontWeight = FontWeight.Bold,
                                fontSize = 14.sp,
                            )
                            Spacer(Modifier.height(2.dp))
                            Text(
                                text = detail,
                                color = x2f.inkMuted,
                                fontSize = 12.sp,
                                lineHeight = 17.sp,
                            )
                        }
                    }
                    Spacer(Modifier.width(8.dp))
                    X2fBadgePill(
                        text = if (checked) "Verified" else tag,
                        accent = if (checked) x2f.good else x2f.mod,
                    )
                }
            }
        }

        X2fPrimaryButton(
            text = "Manage Owner Signing Keys",
            onClick = { onNavigate(DemoRoute.OWNER_KEYS) },
        )

        Spacer(Modifier.height(12.dp))
    }
}

// ---------------------------------------------------------------------------
// 12. OwnerKeysScreen
// ---------------------------------------------------------------------------

@Composable
fun OwnerKeysScreen(
    onNavigate: (DemoRoute) -> Unit,
    onBack: () -> Unit,
) {
    val x2f = LocalX2fColors.current
    var rotationPreview by remember { mutableStateOf(false) }

    Column(
        modifier = Modifier
            .fillMaxSize()
            .background(x2f.ground)
            .verticalScroll(rememberScrollState())
            .padding(horizontal = 16.dp, vertical = 14.dp),
        verticalArrangement = Arrangement.spacedBy(14.dp),
    ) {
        X2fScreenHeader(
            title = "Owner Signing Keys",
            subtitle = "Root authority keys & scheduled rotation status",
            onBack = onBack,
            badge = "Root Key",
            badgeColor = x2f.moneroInk,
        )

        X2fCard(borderColor = x2f.good.copy(alpha = 0.45f)) {
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Text(
                    text = "Active Root Key",
                    color = x2f.ink,
                    fontWeight = FontWeight.Bold,
                    fontSize = 15.sp,
                )
                X2fBadgePill(text = "Active · Primary", accent = x2f.good)
            }
            Spacer(Modifier.height(8.dp))
            Text(
                text = "ed25519:A71C 440B 9E21 55D0 8F3A 12C9 09FE",
                color = x2f.ink,
                fontFamily = FontFamily.Monospace,
                fontSize = 12.sp,
                fontWeight = FontWeight.SemiBold,
            )
            Spacer(Modifier.height(8.dp))
            X2fFactRow(label = "Hardware token", value = "YubiKey 5C FIPS #01")
            X2fFactRow(label = "Rotation status", value = "Healthy · 142d until due", valueColor = x2f.good)
            X2fFactRow(label = "Signed staff certs", value = "4 active keys", mono = true)
        }

        X2fCard(borderColor = x2f.mod.copy(alpha = 0.4f)) {
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Text(
                    text = "Standby Cold Key",
                    color = x2f.ink,
                    fontWeight = FontWeight.Bold,
                    fontSize = 15.sp,
                )
                X2fBadgePill(text = "Cold Vault", accent = x2f.mod)
            }
            Spacer(Modifier.height(8.dp))
            Text(
                text = "ed25519:3D90 E114 77A2 C008 5B1F 92D4 6A11",
                color = x2f.inkMuted,
                fontFamily = FontFamily.Monospace,
                fontSize = 12.sp,
                fontWeight = FontWeight.SemiBold,
            )
            Spacer(Modifier.height(8.dp))
            X2fFactRow(label = "Storage", value = "Air-gapped HSM · Vault B")
            X2fFactRow(label = "Last drill test", value = "2026-11-15 · Passed", valueColor = x2f.good)
        }

        if (rotationPreview) {
            X2fNoticeBanner(
                title = "Key rotation preview staged",
                body = "Promoting Standby Cold Key ed25519:3D90…6A11 requires a 48h timelock announcement + 2-of-3 senior moderator co-signatures. No keys have been revoked yet.",
                accent = x2f.caution,
            )
        }

        X2fPrimaryButton(
            text = if (rotationPreview) "Cancel rotation preview" else "Initiate key rotation",
            onClick = { rotationPreview = !rotationPreview },
        )

        X2fSecondaryButton(
            text = "Back to Owner Genesis Setup",
            onClick = { onNavigate(DemoRoute.OWNER_SETUP) },
            accent = x2f.mod,
        )

        Spacer(Modifier.height(12.dp))
    }
}

// ---------------------------------------------------------------------------
// 13. TeamScreen
// ---------------------------------------------------------------------------

@Composable
fun TeamScreen(
    onNavigate: (DemoRoute) -> Unit,
    onBack: () -> Unit,
) {
    val x2f = LocalX2fColors.current

    val roster = listOf(
        Triple("mira_lead", "Team Lead · Co-signer", true),
        Triple("devon_desk", "Senior Trader · Offers", true),
        Triple("sasha_otc", "Operator · Payouts", false),
        Triple("ren_junior", "Junior · 24h hold", false),
    )

    Column(
        modifier = Modifier
            .fillMaxSize()
            .background(x2f.ground)
            .verticalScroll(rememberScrollState())
            .padding(horizontal = 16.dp, vertical = 14.dp),
        verticalArrangement = Arrangement.spacedBy(14.dp),
    ) {
        X2fScreenHeader(
            title = "Trading Team",
            subtitle = "Cascadia OTC Desk · 4 members",
            onBack = onBack,
            badge = "Team Desk",
            badgeColor = x2f.team,
        )

        X2fCard(borderColor = x2f.team.copy(alpha = 0.45f)) {
            Text(
                text = "SHARED 30-DAY OFFER VOLUME",
                color = x2f.inkMuted,
                fontSize = 11.sp,
                fontWeight = FontWeight.Bold,
                letterSpacing = 0.6.sp,
            )
            Spacer(Modifier.height(4.dp))
            Text(
                text = "184.60 XMR",
                color = x2f.team,
                fontSize = 30.sp,
                fontWeight = FontWeight.Bold,
                fontFamily = FontFamily.Monospace,
            )
            Spacer(Modifier.height(8.dp))
            X2fFactRow(label = "Active shared offers", value = "6 listings", mono = true)
            X2fFactRow(label = "Co-sign threshold", value = "> 5.00 XMR", mono = true, valueColor = x2f.caution)
            X2fFactRow(label = "Completion rate", value = "99.4% · 128 trades", valueColor = x2f.good)
        }

        X2fCard {
            Text(
                text = "Member roster",
                color = x2f.ink,
                fontWeight = FontWeight.Bold,
                fontSize = 15.sp,
            )
            Spacer(Modifier.height(10.dp))
            roster.forEachIndexed { idx, (handle, role, online) ->
                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(vertical = 7.dp),
                    horizontalArrangement = Arrangement.SpaceBetween,
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    Row(
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(10.dp),
                    ) {
                        X2fAvatar(
                            initials = handle.take(2).uppercase(),
                            accent = x2f.team,
                        )
                        Column {
                            Text(text = handle, color = x2f.ink, fontWeight = FontWeight.SemiBold, fontSize = 14.sp)
                            Text(text = role, color = x2f.inkMuted, fontSize = 12.sp)
                        }
                    }
                    X2fBadgePill(
                        text = if (online) "Online" else "Away",
                        accent = if (online) x2f.good else null,
                    )
                }
                if (idx < roster.lastIndex) {
                    HorizontalDivider(color = x2f.line.copy(alpha = 0.2f))
                }
            }
        }

        X2fCard {
            Text(
                text = "Team workspace",
                color = x2f.ink,
                fontWeight = FontWeight.Bold,
                fontSize = 15.sp,
            )
            Spacer(Modifier.height(8.dp))
            TeamQuickLinkRow(
                title = "Encrypted Team Chat",
                subtitle = "E2E desk channel with @mentions",
                badge = "3 unread",
                accent = x2f.team,
                onClick = { onNavigate(DemoRoute.TEAM_CHAT) },
            )
            HorizontalDivider(color = x2f.line.copy(alpha = 0.2f), modifier = Modifier.padding(vertical = 6.dp))
            TeamQuickLinkRow(
                title = "Member Approval Queue",
                subtitle = "Review pending join requests",
                badge = "2 pending",
                accent = x2f.caution,
                onClick = { onNavigate(DemoRoute.MEMBER_APPROVAL) },
            )
            HorizontalDivider(color = x2f.line.copy(alpha = 0.2f), modifier = Modifier.padding(vertical = 6.dp))
            TeamQuickLinkRow(
                title = "Member Permissions",
                subtitle = "Configure offer, escrow & invite scopes",
                badge = "RBAC",
                accent = x2f.mod,
                onClick = { onNavigate(DemoRoute.MEMBER_PERMISSIONS) },
            )
        }

        Spacer(Modifier.height(12.dp))
    }
}

@Composable
private fun TeamQuickLinkRow(
    title: String,
    subtitle: String,
    badge: String,
    accent: Color,
    onClick: () -> Unit,
) {
    val x2f = LocalX2fColors.current
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .clickable(onClick = onClick)
            .padding(vertical = 6.dp),
        horizontalArrangement = Arrangement.SpaceBetween,
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Column(modifier = Modifier.weight(1f)) {
            Text(text = title, color = x2f.ink, fontWeight = FontWeight.SemiBold, fontSize = 14.sp)
            Text(text = subtitle, color = x2f.inkMuted, fontSize = 12.sp)
        }
        Row(
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(6.dp),
        ) {
            X2fBadgePill(text = badge, accent = accent)
            Icon(
                imageVector = Icons.AutoMirrored.Filled.KeyboardArrowRight,
                contentDescription = null,
                tint = x2f.inkMuted,
                modifier = Modifier.size(18.dp),
            )
        }
    }
}

// ---------------------------------------------------------------------------
// 14. TeamChatScreen
// ---------------------------------------------------------------------------

@Composable
fun TeamChatScreen(
    onNavigate: (DemoRoute) -> Unit,
    onBack: () -> Unit,
) {
    val x2f = LocalX2fColors.current
    var draft by remember { mutableStateOf("") }
    val messages = remember {
        mutableStateListOf(
            TeamChatItem(
                sender = "mira_lead",
                roleTag = "Lead",
                body = "@all CAD Interac float topped up to $14,500 for evening desk hours.",
                time = "17:42",
                isMe = false,
            ),
            TeamChatItem(
                sender = "devon_desk",
                roleTag = "Trader",
                body = "@mira Trade X2F-7K9M-2Q is 6.2 XMR — will need Lead co-sign once buyer pays.",
                time = "17:46",
                isMe = false,
            ),
            TeamChatItem(
                sender = "you",
                roleTag = "Operator",
                body = "Ack! Watching Interac inbox now and keeping spread at +1.85%.",
                time = "17:49",
                isMe = true,
            ),
        )
    }

    Column(
        modifier = Modifier
            .fillMaxSize()
            .background(x2f.ground)
            .verticalScroll(rememberScrollState())
            .padding(horizontal = 16.dp, vertical = 14.dp),
        verticalArrangement = Arrangement.spacedBy(12.dp),
    ) {
        X2fScreenHeader(
            title = "Encrypted Team Chat",
            subtitle = "Cascadia OTC Desk · E2E group key",
            onBack = onBack,
            badge = "E2E",
            badgeColor = x2f.team,
        )

        Row(
            modifier = Modifier.horizontalScroll(rememberScrollState()),
            horizontalArrangement = Arrangement.spacedBy(8.dp),
        ) {
            listOf("@mira", "@devon", "@all").forEach { mention ->
                StaffFilterChip(
                    label = mention,
                    selected = draft.contains(mention),
                    accent = x2f.team,
                    onClick = {
                        draft = if (draft.isBlank()) "$mention " else "$draft $mention "
                    },
                )
            }
        }

        Column(verticalArrangement = Arrangement.spacedBy(10.dp)) {
            messages.forEach { msg ->
                val bubbleBg = if (msg.isMe) x2f.team.copy(alpha = 0.16f) else x2f.surface
                val bubbleBorder = if (msg.isMe) x2f.team.copy(alpha = 0.45f) else x2f.line.copy(alpha = 0.28f)
                Surface(
                    shape = RoundedCornerShape(14.dp),
                    color = bubbleBg,
                    border = BorderStroke(1.dp, bubbleBorder),
                    modifier = Modifier.fillMaxWidth(),
                ) {
                    Column(modifier = Modifier.padding(12.dp)) {
                        Row(
                            modifier = Modifier.fillMaxWidth(),
                            horizontalArrangement = Arrangement.SpaceBetween,
                            verticalAlignment = Alignment.CenterVertically,
                        ) {
                            Row(
                                verticalAlignment = Alignment.CenterVertically,
                                horizontalArrangement = Arrangement.spacedBy(6.dp),
                            ) {
                                Text(
                                    text = msg.sender,
                                    color = if (msg.isMe) x2f.team else x2f.ink,
                                    fontWeight = FontWeight.Bold,
                                    fontSize = 13.sp,
                                )
                                X2fBadgePill(text = msg.roleTag, accent = x2f.team)
                            }
                            Text(
                                text = msg.time,
                                color = x2f.inkMuted,
                                fontFamily = FontFamily.Monospace,
                                fontSize = 11.sp,
                            )
                        }
                        Spacer(Modifier.height(6.dp))
                        Text(
                            text = msg.body,
                            color = x2f.ink,
                            fontSize = 14.sp,
                            lineHeight = 20.sp,
                        )
                    }
                }
            }
        }

        X2fCard {
            OutlinedTextField(
                value = draft,
                onValueChange = { draft = it },
                minLines = 2,
                label = { Text("Message Cascadia OTC Desk") },
                placeholder = { Text("Type encrypted message or tap an @mention above…") },
                colors = staffTextFieldColors(x2f.team),
                modifier = Modifier.fillMaxWidth(),
            )
            Spacer(Modifier.height(10.dp))
            X2fPrimaryButton(
                text = "Send encrypted message",
                enabled = draft.trim().isNotEmpty(),
                onClick = {
                    val clean = draft.trim()
                    if (clean.isNotEmpty()) {
                        messages.add(
                            TeamChatItem(
                                sender = "you",
                                roleTag = "Operator",
                                body = clean,
                                time = "Now",
                                isMe = true,
                            )
                        )
                        draft = ""
                    }
                },
            )
        }

        X2fSecondaryButton(
            text = "Back to Trading Team",
            onClick = { onNavigate(DemoRoute.TEAM) },
            accent = x2f.team,
        )

        Spacer(Modifier.height(12.dp))
    }
}

// ---------------------------------------------------------------------------
// 15. TeamRefusalScreen
// ---------------------------------------------------------------------------

@Composable
fun TeamRefusalScreen(
    onNavigate: (DemoRoute) -> Unit,
    onBack: () -> Unit,
) {
    val x2f = LocalX2fColors.current
    var approvalRequested by remember { mutableStateOf(false) }

    Column(
        modifier = Modifier
            .fillMaxSize()
            .background(x2f.ground)
            .verticalScroll(rememberScrollState())
            .padding(horizontal = 16.dp, vertical = 14.dp),
        verticalArrangement = Arrangement.spacedBy(14.dp),
    ) {
        X2fScreenHeader(
            title = "Team Action Refused",
            subtitle = "Policy guard blocked single-key execution",
            onBack = onBack,
            badge = "Co-sign Required",
            badgeColor = x2f.danger,
        )

        X2fCard(borderColor = x2f.danger.copy(alpha = 0.5f)) {
            Row(
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(10.dp),
            ) {
                Icon(
                    imageVector = Icons.Filled.Warning,
                    contentDescription = null,
                    tint = x2f.danger,
                    modifier = Modifier.size(26.dp),
                )
                Column {
                    Text(
                        text = "Requires Team Lead co-sign for payouts > 5 XMR",
                        color = x2f.danger,
                        fontWeight = FontWeight.Bold,
                        fontSize = 15.sp,
                    )
                    Text(
                        text = "Cascadia OTC Desk · Rule #POL-04",
                        color = x2f.inkMuted,
                        fontSize = 12.sp,
                    )
                }
            }
            Spacer(Modifier.height(12.dp))
            X2fFactRow(label = "Attempted action", value = "Release escrow payout")
            X2fFactRow(label = "Trade code", value = "X2F-7K9M-2Q", mono = true)
            X2fFactRow(label = "Requested amount", value = "6.2000 XMR", mono = true, valueColor = x2f.danger)
            X2fFactRow(label = "Your single-key cap", value = "5.0000 XMR", mono = true)
        }

        if (approvalRequested) {
            X2fNoticeBanner(
                title = "Co-sign request sent to mira_lead",
                body = "Signed approval prompt delivered via Encrypted Team Chat and OMEMO Jabber. Release unlocks automatically once co-signed.",
                accent = x2f.good,
            )
            X2fSecondaryButton(
                text = "Open Encrypted Team Chat",
                onClick = { onNavigate(DemoRoute.TEAM_CHAT) },
                accent = x2f.team,
            )
        } else {
            X2fPrimaryButton(
                text = "Request Team Lead approval",
                onClick = { approvalRequested = true },
            )
            X2fSecondaryButton(
                text = "Review Member Permissions",
                onClick = { onNavigate(DemoRoute.MEMBER_PERMISSIONS) },
                accent = x2f.team,
            )
        }

        Spacer(Modifier.height(12.dp))
    }
}

// ---------------------------------------------------------------------------
// 16. MemberApprovalScreen
// ---------------------------------------------------------------------------

@Composable
fun MemberApprovalScreen(
    onNavigate: (DemoRoute) -> Unit,
    onBack: () -> Unit,
) {
    val x2f = LocalX2fColors.current
    val requests = remember {
        listOf(
            JoinRequestEntry(
                id = "req-1",
                handle = "tara_vancouver",
                initials = "TV",
                proposedRole = "Operator · Offers & Paid",
                tradesCount = 94,
                cleanRecord = "100% clean · 0 disputes",
                pgpFingerprint = "PGP: 4E1A…8C02",
                requestedAt = "18m ago",
            ),
            JoinRequestEntry(
                id = "req-2",
                handle = "nordic_desk_02",
                initials = "ND",
                proposedRole = "Junior Trader",
                tradesCount = 31,
                cleanRecord = "98.5% · 1 resolved",
                pgpFingerprint = "PGP: 91B0…3F77",
                requestedAt = "2h ago",
            ),
            JoinRequestEntry(
                id = "req-3",
                handle = "cedar_otc",
                initials = "CO",
                proposedRole = "Co-signer · Payouts",
                tradesCount = 210,
                cleanRecord = "100% clean · Veteran",
                pgpFingerprint = "PGP: 7C42…D19E",
                requestedAt = "5h ago",
            ),
        )
    }

    var statuses by remember {
        mutableStateOf(requests.associate { it.id to "Pending" })
    }
    val pendingCount = statuses.values.count { it == "Pending" }

    Column(
        modifier = Modifier
            .fillMaxSize()
            .background(x2f.ground)
            .verticalScroll(rememberScrollState())
            .padding(horizontal = 16.dp, vertical = 14.dp),
        verticalArrangement = Arrangement.spacedBy(14.dp),
    ) {
        X2fScreenHeader(
            title = "Member Approval",
            subtitle = "Pending join requests for Cascadia OTC Desk",
            onBack = onBack,
            badge = "$pendingCount pending",
            badgeColor = if (pendingCount > 0) x2f.caution else x2f.good,
        )

        requests.forEach { req ->
            val status = statuses[req.id] ?: "Pending"
            val statusAccent = when (status) {
                "Approved" -> x2f.good
                "Declined" -> x2f.danger
                else -> x2f.caution
            }

            X2fCard(borderColor = statusAccent.copy(alpha = 0.42f)) {
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.SpaceBetween,
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    Row(
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(10.dp),
                        modifier = Modifier.weight(1f),
                    ) {
                        X2fAvatar(initials = req.initials, accent = x2f.team)
                        Column {
                            Text(text = req.handle, color = x2f.ink, fontWeight = FontWeight.Bold, fontSize = 15.sp)
                            Text(text = "${req.proposedRole} · ${req.requestedAt}", color = x2f.inkMuted, fontSize = 12.sp)
                        }
                    }
                    X2fBadgePill(text = status, accent = statusAccent)
                }

                Spacer(Modifier.height(10.dp))
                X2fFactRow(label = "Trade history", value = "${req.tradesCount} trades · ${req.cleanRecord}")
                X2fFactRow(label = "Identity key", value = req.pgpFingerprint, mono = true)

                Spacer(Modifier.height(10.dp))
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.spacedBy(10.dp),
                ) {
                    X2fSecondaryButton(
                        text = "Decline",
                        onClick = { statuses = statuses + (req.id to "Declined") },
                        accent = x2f.danger,
                        modifier = Modifier.weight(1f),
                    )
                    X2fPrimaryButton(
                        text = if (status == "Approved") "Approved" else "Approve",
                        onClick = { statuses = statuses + (req.id to "Approved") },
                        modifier = Modifier.weight(1f),
                    )
                }
            }
        }

        X2fSecondaryButton(
            text = "Back to Trading Team",
            onClick = { onNavigate(DemoRoute.TEAM) },
            accent = x2f.team,
        )

        Spacer(Modifier.height(12.dp))
    }
}

// ---------------------------------------------------------------------------
// 17. MemberPermissionsScreen
// ---------------------------------------------------------------------------

@Composable
fun MemberPermissionsScreen(
    onNavigate: (DemoRoute) -> Unit,
    onBack: () -> Unit,
) {
    val x2f = LocalX2fColors.current
    var postOffers by remember { mutableStateOf(true) }
    var markPaid by remember { mutableStateOf(true) }
    var signReleases by remember { mutableStateOf(false) }
    var manageChat by remember { mutableStateOf(true) }
    var inviteMembers by remember { mutableStateOf(false) }
    var saved by remember { mutableStateOf(false) }

    val enabledCount = listOf(postOffers, markPaid, signReleases, manageChat, inviteMembers).count { it }
    val computedRole = when {
        inviteMembers && signReleases -> "Co-Lead (Elevated)"
        signReleases -> "Senior Operator (Escrow Signer)"
        postOffers && markPaid -> "Desk Operator"
        else -> "Observer / Limited"
    }

    Column(
        modifier = Modifier
            .fillMaxSize()
            .background(x2f.ground)
            .verticalScroll(rememberScrollState())
            .padding(horizontal = 16.dp, vertical = 14.dp),
        verticalArrangement = Arrangement.spacedBy(14.dp),
    ) {
        X2fScreenHeader(
            title = "Member Permissions",
            subtitle = "Granular RBAC scopes for devon_desk",
            onBack = onBack,
            badge = "$enabledCount/5 scopes",
            badgeColor = x2f.team,
        )

        X2fCard(borderColor = x2f.team.copy(alpha = 0.45f)) {
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Row(
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(10.dp),
                ) {
                    X2fAvatar(initials = "DD", accent = x2f.team)
                    Column {
                        Text(text = "devon_desk", color = x2f.ink, fontWeight = FontWeight.Bold, fontSize = 15.sp)
                        Text(text = "Live role: $computedRole", color = x2f.team, fontSize = 12.sp, fontWeight = FontWeight.SemiBold)
                    }
                }
                X2fBadgePill(
                    text = if (signReleases || inviteMembers) "24h hold on save" else "Instant",
                    accent = if (signReleases || inviteMembers) x2f.caution else x2f.good,
                )
            }
        }

        X2fCard {
            StaffSettingToggleRow(
                title = "Post & edit offers",
                subtitle = "Create, pause, and adjust pricing on shared desk listings",
                checked = postOffers,
                accent = x2f.team,
                onCheckedChange = { postOffers = it; saved = false },
            )
            HorizontalDivider(color = x2f.line.copy(alpha = 0.2f), modifier = Modifier.padding(vertical = 8.dp))
            StaffSettingToggleRow(
                title = "Mark trades paid",
                subtitle = "Confirm fiat receipt and advance trade stage",
                checked = markPaid,
                accent = x2f.team,
                onCheckedChange = { markPaid = it; saved = false },
            )
            HorizontalDivider(color = x2f.line.copy(alpha = 0.2f), modifier = Modifier.padding(vertical = 8.dp))
            StaffSettingToggleRow(
                title = "Sign escrow releases",
                subtitle = "Co-sign 2-of-3 Monero release transactions up to 5 XMR",
                checked = signReleases,
                accent = x2f.caution,
                onCheckedChange = { signReleases = it; saved = false },
            )
            HorizontalDivider(color = x2f.line.copy(alpha = 0.2f), modifier = Modifier.padding(vertical = 8.dp))
            StaffSettingToggleRow(
                title = "Manage team chat",
                subtitle = "Pin notices and moderate Cascadia OTC Desk threads",
                checked = manageChat,
                accent = x2f.team,
                onCheckedChange = { manageChat = it; saved = false },
            )
            HorizontalDivider(color = x2f.line.copy(alpha = 0.2f), modifier = Modifier.padding(vertical = 8.dp))
            StaffSettingToggleRow(
                title = "Invite members",
                subtitle = "Issue join tokens and review member approval queue",
                checked = inviteMembers,
                accent = x2f.caution,
                onCheckedChange = { inviteMembers = it; saved = false },
            )
        }

        if (saved) {
            X2fNoticeBanner(
                title = "Permissions updated ($computedRole)",
                body = if (signReleases || inviteMembers) {
                    "Elevated scopes granted to devon_desk. A 24-hour member security hold is now active before escrow signing unlocks."
                } else {
                    "Standard desk scopes saved and applied immediately for devon_desk."
                },
                accent = x2f.good,
            )
        }

        X2fPrimaryButton(
            text = "Save member permissions",
            onClick = { saved = true },
        )

        X2fSecondaryButton(
            text = "View Member Security Hold",
            onClick = { onNavigate(DemoRoute.HOLD_MEMBER) },
            accent = x2f.caution,
        )

        Spacer(Modifier.height(12.dp))
    }
}

// ---------------------------------------------------------------------------
// 18. HoldMemberScreen
// ---------------------------------------------------------------------------

@Composable
fun HoldMemberScreen(
    onNavigate: (DemoRoute) -> Unit,
    onBack: () -> Unit,
) {
    val x2f = LocalX2fColors.current
    var releasedEarly by remember { mutableStateOf(false) }

    Column(
        modifier = Modifier
            .fillMaxSize()
            .background(x2f.ground)
            .verticalScroll(rememberScrollState())
            .padding(horizontal = 16.dp, vertical = 14.dp),
        verticalArrangement = Arrangement.spacedBy(14.dp),
    ) {
        X2fScreenHeader(
            title = "Member Security Hold",
            subtitle = "24h cooldown after joining or permission elevation",
            onBack = onBack,
            badge = if (releasedEarly) "Cleared" else "18h 24m left",
            badgeColor = if (releasedEarly) x2f.good else x2f.caution,
        )

        X2fCard(
            borderColor = if (releasedEarly) x2f.good.copy(alpha = 0.5f) else x2f.caution.copy(alpha = 0.5f),
        ) {
            Row(
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(10.dp),
            ) {
                Icon(
                    imageVector = if (releasedEarly) Icons.Filled.CheckCircle else Icons.Filled.Lock,
                    contentDescription = null,
                    tint = if (releasedEarly) x2f.good else x2f.caution,
                    modifier = Modifier.size(24.dp),
                )
                Column {
                    Text(
                        text = if (releasedEarly) {
                            "Hold released early by Lead key"
                        } else {
                            "24-hour elevation cooldown active"
                        },
                        color = x2f.ink,
                        fontWeight = FontWeight.Bold,
                        fontSize = 15.sp,
                    )
                    Text(
                        text = "Member: ren_junior · Trigger: Role elevated to Operator",
                        color = x2f.inkMuted,
                        fontSize = 12.sp,
                    )
                }
            }
            Spacer(Modifier.height(10.dp))
            X2fFactRow(label = "Hold started", value = "2026-12-02 22:06 UTC", mono = true)
            X2fFactRow(
                label = "Auto-clears at",
                value = if (releasedEarly) "Cleared now" else "2026-12-03 22:06 UTC",
                mono = true,
                valueColor = if (releasedEarly) x2f.good else x2f.caution,
            )
        }

        X2fCard {
            Text(
                text = "Gated during hold",
                color = x2f.danger,
                fontWeight = FontWeight.Bold,
                fontSize = 14.sp,
            )
            Spacer(Modifier.height(6.dp))
            listOf(
                "Signing 2-of-3 Monero escrow releases",
                "Changing team payout subaddress",
                "Inviting or approving new team members",
            ).forEach { item ->
                Row(
                    modifier = Modifier.padding(vertical = 3.dp),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                ) {
                    Icon(
                        imageVector = Icons.Filled.Close,
                        contentDescription = null,
                        tint = x2f.danger,
                        modifier = Modifier.size(16.dp),
                    )
                    Text(text = item, color = x2f.ink, fontSize = 13.sp)
                }
            }

            Spacer(Modifier.height(12.dp))
            HorizontalDivider(color = x2f.line.copy(alpha = 0.2f))
            Spacer(Modifier.height(12.dp))

            Text(
                text = "Allowed right now",
                color = x2f.good,
                fontWeight = FontWeight.Bold,
                fontSize = 14.sp,
            )
            Spacer(Modifier.height(6.dp))
            listOf(
                "Reading Encrypted Team Chat & responding to @mentions",
                "Viewing open trades and preparing draft offer quotes",
                "Verifying buyer receipts in read-only mode",
            ).forEach { item ->
                Row(
                    modifier = Modifier.padding(vertical = 3.dp),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                ) {
                    Icon(
                        imageVector = Icons.Filled.Check,
                        contentDescription = null,
                        tint = x2f.good,
                        modifier = Modifier.size(16.dp),
                    )
                    Text(text = item, color = x2f.ink, fontSize = 13.sp)
                }
            }
        }

        if (releasedEarly) {
            X2fNoticeBanner(
                title = "Security hold lifted",
                body = "Lead hardware key ed25519:A71C…09FE signed an early-release attestation. ren_junior now has full Operator permissions.",
                accent = x2f.good,
            )
            X2fSecondaryButton(
                text = "Return to Trading Team",
                onClick = { onNavigate(DemoRoute.TEAM) },
                accent = x2f.team,
            )
        } else {
            X2fPrimaryButton(
                text = "Release hold early (Lead key)",
                onClick = { releasedEarly = true },
            )
            X2fSecondaryButton(
                text = "Back to Trading Team",
                onClick = { onNavigate(DemoRoute.TEAM) },
                accent = x2f.team,
            )
        }

        Spacer(Modifier.height(12.dp))
    }
}
