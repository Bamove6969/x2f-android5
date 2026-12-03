package com.x2f.demo.ui.screens

import androidx.compose.animation.AnimatedVisibility
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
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
import androidx.compose.material.icons.filled.CheckCircle
import androidx.compose.material.icons.filled.Close
import androidx.compose.material.icons.filled.Delete
import androidx.compose.material.icons.filled.Info
import androidx.compose.material.icons.filled.KeyboardArrowDown
import androidx.compose.material.icons.filled.KeyboardArrowUp
import androidx.compose.material.icons.filled.Lock
import androidx.compose.material.icons.filled.Refresh
import androidx.compose.material.icons.filled.Warning
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.Checkbox
import androidx.compose.material3.CheckboxDefaults
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.OutlinedTextFieldDefaults
import androidx.compose.material3.RadioButton
import androidx.compose.material3.RadioButtonDefaults
import androidx.compose.material3.Surface
import androidx.compose.material3.Switch
import androidx.compose.material3.SwitchDefaults
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateMapOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.x2f.demo.model.DemoRoute
import com.x2f.demo.ui.components.X2fBadgePill
import com.x2f.demo.ui.components.X2fCard
import com.x2f.demo.ui.components.X2fFactRow
import com.x2f.demo.ui.components.X2fHoldButton
import com.x2f.demo.ui.components.X2fNoticeBanner
import com.x2f.demo.ui.components.X2fPrimaryButton
import com.x2f.demo.ui.components.X2fScreenHeader
import com.x2f.demo.ui.components.X2fSecondaryButton
import com.x2f.demo.ui.theme.LocalX2fColors

// ---------------------------------------------------------------------------
// Shared private helpers for Security & Account-State screens
// ---------------------------------------------------------------------------

@Composable
private fun SecuritySectionLabel(text: String) {
    val x2f = LocalX2fColors.current
    Text(
        text = text.uppercase(),
        color = x2f.inkMuted,
        fontSize = 11.sp,
        fontWeight = FontWeight.Bold,
        letterSpacing = 0.8.sp,
    )
}

@Composable
private fun securitySwitchColors() = SwitchDefaults.colors(
    checkedThumbColor = LocalX2fColors.current.onMonero,
    checkedTrackColor = LocalX2fColors.current.monero,
    uncheckedThumbColor = LocalX2fColors.current.inkMuted,
    uncheckedTrackColor = LocalX2fColors.current.surfaceRaised,
    uncheckedBorderColor = LocalX2fColors.current.line.copy(alpha = 0.5f),
)

@Composable
private fun securityTextFieldColors() = OutlinedTextFieldDefaults.colors(
    focusedTextColor = LocalX2fColors.current.ink,
    unfocusedTextColor = LocalX2fColors.current.ink,
    focusedBorderColor = LocalX2fColors.current.monero,
    unfocusedBorderColor = LocalX2fColors.current.line.copy(alpha = 0.5f),
    focusedLabelColor = LocalX2fColors.current.moneroInk,
    unfocusedLabelColor = LocalX2fColors.current.inkMuted,
    cursorColor = LocalX2fColors.current.monero,
    focusedContainerColor = LocalX2fColors.current.surfaceRaised.copy(alpha = 0.45f),
    unfocusedContainerColor = LocalX2fColors.current.surfaceRaised.copy(alpha = 0.25f),
)

@Composable
private fun SecurityStatusRow(
    icon: ImageVector,
    iconTint: Color,
    title: String,
    subtitle: String,
    trailing: @Composable (() -> Unit)? = null,
) {
    val x2f = LocalX2fColors.current
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .padding(vertical = 6.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Box(
            modifier = Modifier
                .size(34.dp)
                .clip(CircleShape)
                .background(iconTint.copy(alpha = 0.14f)),
            contentAlignment = Alignment.Center,
        ) {
            Icon(
                imageVector = icon,
                contentDescription = null,
                tint = iconTint,
                modifier = Modifier.size(18.dp),
            )
        }
        Spacer(Modifier.width(12.dp))
        Column(modifier = Modifier.weight(1f)) {
            Text(
                text = title,
                color = x2f.ink,
                fontSize = 14.sp,
                fontWeight = FontWeight.SemiBold,
            )
            Text(
                text = subtitle,
                color = x2f.inkMuted,
                fontSize = 12.sp,
                lineHeight = 17.sp,
            )
        }
        if (trailing != null) {
            Spacer(Modifier.width(8.dp))
            trailing()
        }
    }
}

private data class SessionTimeoutOption(
    val label: String,
    val detail: String,
    val badge: String? = null,
)

private data class JabberEventOption(
    val key: String,
    val title: String,
    val subtitle: String,
    val defaultEnabled: Boolean,
)

// ---------------------------------------------------------------------------
// 1. SessionLengthScreen
// ---------------------------------------------------------------------------

@Composable
fun SessionLengthScreen(
    onNavigate: (DemoRoute) -> Unit,
    onBack: () -> Unit,
) {
    val x2f = LocalX2fColors.current
    val options = remember {
        listOf(
            SessionTimeoutOption("15 minutes", "High-security shared or travel device", "Strict"),
            SessionTimeoutOption("1 hour", "Short active trading window"),
            SessionTimeoutOption("8 hours", "Balanced full trading shift", "Recommended"),
            SessionTimeoutOption("24 hours", "Daily re-authentication on trusted device"),
            SessionTimeoutOption("7 days", "Extended trusted desktop session"),
        )
    }

    var selectedOption by remember { mutableStateOf("8 hours") }
    var lockOnBackground by remember { mutableStateOf(true) }
    var savedBanner by remember { mutableStateOf<String?>(null) }

    Column(
        modifier = Modifier
            .fillMaxSize()
            .background(x2f.ground)
            .verticalScroll(rememberScrollState())
            .padding(horizontal = 16.dp, vertical = 14.dp),
        verticalArrangement = Arrangement.spacedBy(14.dp),
    ) {
        X2fScreenHeader(
            title = "Session length",
            subtitle = "Choose how long this device stays signed in before requiring re-auth",
            onBack = onBack,
            badge = selectedOption,
            badgeColor = x2f.escrow,
        )

        SecuritySectionLabel("Idle timeout")

        Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
            options.forEach { option ->
                val isSelected = selectedOption == option.label
                X2fCard(
                    borderColor = if (isSelected) x2f.monero else x2f.line.copy(alpha = 0.28f),
                    backgroundColor = if (isSelected) x2f.monero.copy(alpha = 0.08f) else x2f.surface,
                    onClick = {
                        selectedOption = option.label
                        savedBanner = null
                    },
                ) {
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        RadioButton(
                            selected = isSelected,
                            onClick = {
                                selectedOption = option.label
                                savedBanner = null
                            },
                            colors = RadioButtonDefaults.colors(
                                selectedColor = x2f.monero,
                                unselectedColor = x2f.inkMuted,
                            ),
                        )
                        Spacer(Modifier.width(8.dp))
                        Column(modifier = Modifier.weight(1f)) {
                            Row(
                                verticalAlignment = Alignment.CenterVertically,
                                horizontalArrangement = Arrangement.spacedBy(8.dp),
                            ) {
                                Text(
                                    text = option.label,
                                    color = x2f.ink,
                                    fontSize = 15.sp,
                                    fontWeight = FontWeight.SemiBold,
                                )
                                if (option.badge != null) {
                                    X2fBadgePill(
                                        text = option.badge,
                                        accent = if (option.badge == "Recommended") x2f.good else x2f.caution,
                                    )
                                }
                            }
                            Text(
                                text = option.detail,
                                color = x2f.inkMuted,
                                fontSize = 12.sp,
                            )
                        }
                    }
                }
            }
        }

        SecuritySectionLabel("App lock")

        X2fCard {
            Row(
                modifier = Modifier.fillMaxWidth(),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.SpaceBetween,
            ) {
                Column(modifier = Modifier.weight(1f)) {
                    Text(
                        text = "Lock on background",
                        color = x2f.ink,
                        fontSize = 15.sp,
                        fontWeight = FontWeight.SemiBold,
                    )
                    Spacer(Modifier.height(2.dp))
                    Text(
                        text = "Require passkey or PIN whenever X2F leaves the foreground.",
                        color = x2f.inkMuted,
                        fontSize = 12.sp,
                        lineHeight = 17.sp,
                    )
                }
                Spacer(Modifier.width(12.dp))
                Switch(
                    checked = lockOnBackground,
                    onCheckedChange = {
                        lockOnBackground = it
                        savedBanner = null
                    },
                    colors = securitySwitchColors(),
                )
            }
        }

        AnimatedVisibility(visible = savedBanner != null) {
            X2fNoticeBanner(
                title = "Session policy saved",
                body = savedBanner.orEmpty(),
                accent = x2f.good,
            )
        }

        X2fPrimaryButton(
            text = "Save session length",
            onClick = {
                val bgText = if (lockOnBackground) "Lock on background enabled." else "Lock on background off."
                savedBanner = "Active timeout set to $selectedOption. $bgText"
            },
        )

        X2fSecondaryButton(
            text = "Preview expiring session prompt",
            onClick = { onNavigate(DemoRoute.SESSION_EXTEND) },
        )

        Spacer(Modifier.height(12.dp))
    }
}

// ---------------------------------------------------------------------------
// 2. SessionExtendScreen
// ---------------------------------------------------------------------------

@Composable
fun SessionExtendScreen(
    onNavigate: (DemoRoute) -> Unit,
    onBack: () -> Unit,
) {
    val x2f = LocalX2fColors.current
    var extended by remember { mutableStateOf(false) }
    var extensionCount by remember { mutableIntStateOf(0) }

    val timerText = if (extended) "08:00:00" else "04:12 remaining"
    val statusAccent = if (extended) x2f.good else x2f.caution

    Column(
        modifier = Modifier
            .fillMaxSize()
            .background(x2f.ground)
            .verticalScroll(rememberScrollState())
            .padding(horizontal = 16.dp, vertical = 14.dp),
        verticalArrangement = Arrangement.spacedBy(14.dp),
    ) {
        X2fScreenHeader(
            title = "Active session",
            subtitle = "Session renewal & local token status",
            onBack = onBack,
            badge = timerText,
            badgeColor = statusAccent,
        )

        X2fCard(
            borderColor = statusAccent.copy(alpha = 0.55f),
            backgroundColor = statusAccent.copy(alpha = 0.08f),
        ) {
            Row(
                modifier = Modifier.fillMaxWidth(),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.SpaceBetween,
            ) {
                Row(verticalAlignment = Alignment.CenterVertically) {
                    Icon(
                        imageVector = if (extended) Icons.Filled.CheckCircle else Icons.Filled.Warning,
                        contentDescription = null,
                        tint = statusAccent,
                        modifier = Modifier.size(22.dp),
                    )
                    Spacer(Modifier.width(10.dp))
                    Text(
                        text = if (extended) "Session extended" else "Session expiring soon",
                        color = statusAccent,
                        fontSize = 16.sp,
                        fontWeight = FontWeight.Bold,
                    )
                }
                X2fBadgePill(text = timerText, accent = statusAccent)
            }
            Spacer(Modifier.height(10.dp))
            Text(
                text = if (extended) {
                    "Your session token has been refreshed for 8 hours. Active escrow signing keys remain unlocked on this device."
                } else {
                    "Your current trading session will expire in 4 minutes 12 seconds. Extend now to keep your trade room and multisig signer connected."
                },
                color = x2f.ink,
                fontSize = 13.sp,
                lineHeight = 19.sp,
            )
        }

        X2fCard {
            SecuritySectionLabel("Session facts")
            Spacer(Modifier.height(8.dp))
            X2fFactRow("Device", "Pixel 9 · Android 15")
            X2fFactRow("Auth factor", "Passkey (YubiKey 5C NFC)")
            X2fFactRow("Remaining", timerText, mono = true, valueColor = statusAccent)
            X2fFactRow("Extensions today", "$extensionCount / 3", mono = true)
            X2fFactRow("Active escrows", "1 funded · 10/10 confs", valueColor = x2f.escrow)
        }

        X2fPrimaryButton(
            text = if (extended) "Extend another 8 hours" else "Extend for 8 hours",
            onClick = {
                extended = true
                extensionCount += 1
            },
        )

        X2fSecondaryButton(
            text = "Sign out now",
            onClick = { onNavigate(DemoRoute.LOGIN) },
            accent = x2f.danger,
        )

        X2fSecondaryButton(
            text = "Change default session length",
            onClick = { onNavigate(DemoRoute.SESSION_LENGTH) },
        )

        Spacer(Modifier.height(12.dp))
    }
}

// ---------------------------------------------------------------------------
// 3. JabberSetupScreen
// ---------------------------------------------------------------------------

@Composable
fun JabberSetupScreen(
    onNavigate: (DemoRoute) -> Unit,
    onBack: () -> Unit,
) {
    val x2f = LocalX2fColors.current
    var jid by remember { mutableStateOf("you@jabber.example") }
    var encryptWithPgp by remember { mutableStateOf(true) }
    var pingCount by remember { mutableIntStateOf(0) }
    var pingError by remember { mutableStateOf<String?>(null) }

    Column(
        modifier = Modifier
            .fillMaxSize()
            .background(x2f.ground)
            .verticalScroll(rememberScrollState())
            .padding(horizontal = 16.dp, vertical = 14.dp),
        verticalArrangement = Arrangement.spacedBy(14.dp),
    ) {
        X2fScreenHeader(
            title = "Jabber / XMPP alerts",
            subtitle = "Receive real-time trade & escrow alerts without email or SMS",
            onBack = onBack,
            badge = if (pingCount > 0) "Verified" else "Not tested",
            badgeColor = if (pingCount > 0) x2f.good else x2f.caution,
        )

        X2fNoticeBanner(
            title = "OMEMO & PGP transport privacy",
            body = "X2F sends alert payloads encrypted via OMEMO or your pinned PGP key. No fiat bank details or counterparty real names are ever included in Jabber pings.",
            accent = x2f.privateInk,
        )

        X2fCard {
            SecuritySectionLabel("Your XMPP address (JID)")
            Spacer(Modifier.height(10.dp))
            OutlinedTextField(
                value = jid,
                onValueChange = {
                    jid = it
                    pingError = null
                },
                label = { Text("Jabber ID (JID)") },
                singleLine = true,
                colors = securityTextFieldColors(),
                modifier = Modifier.fillMaxWidth(),
            )
            Spacer(Modifier.height(12.dp))
            Row(
                modifier = Modifier.fillMaxWidth(),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.SpaceBetween,
            ) {
                Column(modifier = Modifier.weight(1f)) {
                    Text(
                        text = "PGP-encrypt alert body",
                        color = x2f.ink,
                        fontSize = 14.sp,
                        fontWeight = FontWeight.SemiBold,
                    )
                    Text(
                        text = "Fallback to PGP armor if OMEMO bundle is offline",
                        color = x2f.inkMuted,
                        fontSize = 12.sp,
                    )
                }
                Spacer(Modifier.width(10.dp))
                Switch(
                    checked = encryptWithPgp,
                    onCheckedChange = { encryptWithPgp = it },
                    colors = securitySwitchColors(),
                )
            }
        }

        X2fSecondaryButton(
            text = if (pingCount == 0) "Send test ping" else "Send another test ping",
            onClick = {
                val trimmed = jid.trim()
                if (!trimmed.contains("@") || trimmed.startsWith("@") || trimmed.endsWith("@")) {
                    pingError = "Enter a valid Jabber JID such as you@jabber.example."
                } else {
                    pingError = null
                    pingCount += 1
                }
            },
            accent = x2f.escrow,
        )

        AnimatedVisibility(visible = pingError != null) {
            X2fNoticeBanner(
                title = "Invalid Jabber JID",
                body = pingError.orEmpty(),
                accent = x2f.danger,
            )
        }

        AnimatedVisibility(visible = pingCount > 0 && pingError == null) {
            X2fCard(borderColor = x2f.good.copy(alpha = 0.5f)) {
                Row(
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                ) {
                    Icon(
                        imageVector = Icons.Filled.CheckCircle,
                        contentDescription = null,
                        tint = x2f.good,
                        modifier = Modifier.size(18.dp),
                    )
                    Text(
                        text = "Test ping #$pingCount delivered",
                        color = x2f.good,
                        fontSize = 14.sp,
                        fontWeight = FontWeight.Bold,
                    )
                }
                Spacer(Modifier.height(8.dp))
                X2fFactRow("Recipient", jid.trim(), mono = true)
                X2fFactRow("Encryption", if (encryptWithPgp) "OMEMO + PGP fallback" else "OMEMO only")
                X2fFactRow("Delivery latency", "310 ms", mono = true, valueColor = x2f.good)
                X2fFactRow("Server bot", "alerts@x2f.onion", mono = true)
            }
        }

        X2fPrimaryButton(
            text = "Choose Jabber alert events",
            onClick = { onNavigate(DemoRoute.JABBER_EVENTS) },
        )

        Spacer(Modifier.height(12.dp))
    }
}

// ---------------------------------------------------------------------------
// 4. JabberEventsScreen
// ---------------------------------------------------------------------------

@Composable
fun JabberEventsScreen(
    onNavigate: (DemoRoute) -> Unit,
    onBack: () -> Unit,
) {
    val x2f = LocalX2fColors.current
    val eventDefs = remember {
        listOf(
            JabberEventOption("new_trade", "New trade opened", "Instant ping when a buyer or seller opens an offer", true),
            JabberEventOption("escrow_funded", "Escrow 10/10 funded", "Monero multisig funding reached 10 confirmations", true),
            JabberEventOption("buyer_paid", "Buyer marked paid", "Counterparty marked fiat transfer as sent", true),
            JabberEventOption("dispute_opened", "Dispute opened", "High-priority alert when a moderator is summoned", true),
            JabberEventOption("trade_chat", "New trade chat message", "Encrypted message preview ping (no plaintext body)", false),
            JabberEventOption("lien_payment", "Lien recovery payment", "Automatic deduction credited toward an open lien", true),
        )
    }

    val enabledMap = remember {
        mutableStateMapOf<String, Boolean>().apply {
            eventDefs.forEach { put(it.key, it.defaultEnabled) }
        }
    }
    var savedCount by remember { mutableStateOf<Int?>(null) }

    val activeCount = enabledMap.values.count { it }

    Column(
        modifier = Modifier
            .fillMaxSize()
            .background(x2f.ground)
            .verticalScroll(rememberScrollState())
            .padding(horizontal = 16.dp, vertical = 14.dp),
        verticalArrangement = Arrangement.spacedBy(14.dp),
    ) {
        X2fScreenHeader(
            title = "Jabber events",
            subtitle = "Select which trade lifecycle events send an XMPP ping",
            onBack = onBack,
            badge = "$activeCount / ${eventDefs.size} active",
            badgeColor = x2f.escrow,
        )

        X2fCard {
            eventDefs.forEachIndexed { idx, item ->
                val checked = enabledMap[item.key] == true
                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .clickable {
                            enabledMap[item.key] = !checked
                            savedCount = null
                        }
                        .padding(vertical = 8.dp),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.SpaceBetween,
                ) {
                    Column(modifier = Modifier.weight(1f)) {
                        Text(
                            text = item.title,
                            color = x2f.ink,
                            fontSize = 14.sp,
                            fontWeight = FontWeight.SemiBold,
                        )
                        Text(
                            text = item.subtitle,
                            color = x2f.inkMuted,
                            fontSize = 12.sp,
                            lineHeight = 17.sp,
                        )
                    }
                    Spacer(Modifier.width(12.dp))
                    Switch(
                        checked = checked,
                        onCheckedChange = {
                            enabledMap[item.key] = it
                            savedCount = null
                        },
                        colors = securitySwitchColors(),
                    )
                }
                if (idx < eventDefs.lastIndex) {
                    HorizontalDivider(color = x2f.line.copy(alpha = 0.22f))
                }
            }
        }

        AnimatedVisibility(visible = savedCount != null) {
            X2fNoticeBanner(
                title = "Preferences saved",
                body = "Delivering ${savedCount ?: 0} of ${eventDefs.size} alert categories to you@jabber.example.",
                accent = x2f.good,
            )
        }

        X2fPrimaryButton(
            text = "Save preferences",
            onClick = { savedCount = activeCount },
        )

        X2fSecondaryButton(
            text = "Back to Jabber JID setup",
            onClick = { onNavigate(DemoRoute.JABBER_SETUP) },
        )

        Spacer(Modifier.height(12.dp))
    }
}

// ---------------------------------------------------------------------------
// 5. RecoveryHoldScreen
// ---------------------------------------------------------------------------

@Composable
fun RecoveryHoldScreen(
    onNavigate: (DemoRoute) -> Unit,
    onBack: () -> Unit,
) {
    val x2f = LocalX2fColors.current
    var showDetails by remember { mutableStateOf(false) }

    Column(
        modifier = Modifier
            .fillMaxSize()
            .background(x2f.ground)
            .verticalScroll(rememberScrollState())
            .padding(horizontal = 16.dp, vertical = 14.dp),
        verticalArrangement = Arrangement.spacedBy(14.dp),
    ) {
        X2fScreenHeader(
            title = "Recovery hold",
            subtitle = "24-hour protective cooldown after backup recovery login",
            onBack = onBack,
            badge = "23h 41m remaining",
            badgeColor = x2f.caution,
        )

        X2fNoticeBanner(
            title = "24-hour security hold active",
            body = "You signed in with a recovery code. High-risk account changes are paused for 24 hours so you can lock the account if this login was not you.",
            accent = x2f.caution,
        )

        X2fCard {
            SecuritySectionLabel("Countdown & audit")
            Spacer(Modifier.height(8.dp))
            X2fFactRow("Time remaining", "23h 41m remaining", mono = true, valueColor = x2f.caution)
            X2fFactRow("Trigger", "12-word recovery login")
            X2fFactRow("Hold lifts at", "Tomorrow · 04:11 UTC", mono = true)
            X2fFactRow("Alert dispatched", "Jabber + signed audit log", valueColor = x2f.good)
        }

        X2fCard {
            SecuritySectionLabel("Paused during hold")
            Spacer(Modifier.height(6.dp))
            SecurityStatusRow(
                icon = Icons.Filled.Lock,
                iconTint = x2f.caution,
                title = "Posting or resuming offers",
                subtitle = "New marketplace listings cannot be opened until the hold clears.",
            )
            HorizontalDivider(color = x2f.line.copy(alpha = 0.2f))
            SecurityStatusRow(
                icon = Icons.Filled.Lock,
                iconTint = x2f.caution,
                title = "Payout wallet changes",
                subtitle = "Pinned Monero subaddress is frozen to prevent redirection.",
            )
        }

        X2fCard(borderColor = x2f.good.copy(alpha = 0.4f)) {
            SecuritySectionLabel("Still open")
            Spacer(Modifier.height(6.dp))
            SecurityStatusRow(
                icon = Icons.Filled.CheckCircle,
                iconTint = x2f.good,
                title = "Finishing active trades",
                subtitle = "Open 2-of-3 escrows can still be signed, released, or disputed normally.",
            )
            HorizontalDivider(color = x2f.line.copy(alpha = 0.2f))
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .clickable { showDetails = !showDetails }
                    .padding(top = 8.dp),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.SpaceBetween,
            ) {
                Text(
                    text = "Why can't support bypass this hold?",
                    color = x2f.escrow,
                    fontSize = 13.sp,
                    fontWeight = FontWeight.SemiBold,
                )
                Icon(
                    imageVector = if (showDetails) Icons.Filled.KeyboardArrowUp else Icons.Filled.KeyboardArrowDown,
                    contentDescription = null,
                    tint = x2f.escrow,
                    modifier = Modifier.size(18.dp),
                )
            }
            AnimatedVisibility(visible = showDetails) {
                Text(
                    text = "Even X2F staff cannot shorten a recovery hold. The cooldown is enforced cryptographically by the account policy timer to defeat social-engineering takeovers.",
                    color = x2f.inkMuted,
                    fontSize = 12.sp,
                    lineHeight = 18.sp,
                    modifier = Modifier.padding(top = 6.dp),
                )
            }
        }

        X2fPrimaryButton(
            text = "View active trades",
            onClick = { onNavigate(DemoRoute.MY_TRADES) },
        )

        X2fSecondaryButton(
            text = "Cancel recovery & lock account",
            onClick = { onNavigate(DemoRoute.COMPROMISED) },
            accent = x2f.danger,
        )

        Spacer(Modifier.height(12.dp))
    }
}

// ---------------------------------------------------------------------------
// 6. HoldChangeScreen
// ---------------------------------------------------------------------------

private enum class ChangeHoldState { PENDING, APPROVED, CANCELLED }

@Composable
fun HoldChangeScreen(
    onNavigate: (DemoRoute) -> Unit,
    onBack: () -> Unit,
) {
    val x2f = LocalX2fColors.current
    var state by remember { mutableStateOf(ChangeHoldState.PENDING) }

    val badgeLabel = when (state) {
        ChangeHoldState.PENDING -> "23h 54m hold"
        ChangeHoldState.APPROVED -> "Approved"
        ChangeHoldState.CANCELLED -> "Cancelled"
    }
    val badgeAccent = when (state) {
        ChangeHoldState.PENDING -> x2f.caution
        ChangeHoldState.APPROVED -> x2f.good
        ChangeHoldState.CANCELLED -> x2f.danger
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
            title = "Sensitive change hold",
            subtitle = "Payout wallet update queued behind 24-hour safety delay",
            onBack = onBack,
            badge = badgeLabel,
            badgeColor = badgeAccent,
        )

        when (state) {
            ChangeHoldState.PENDING -> X2fNoticeBanner(
                title = "Payout wallet change queued (24h)",
                body = "New escrows will keep using your current pinned subaddress until the hold expires or you approve immediately with your hardware security key.",
                accent = x2f.caution,
            )
            ChangeHoldState.APPROVED -> X2fNoticeBanner(
                title = "Approved with hardware key",
                body = "FIDO2 assertion verified. Your new Monero payout subaddress is active immediately for upcoming trades.",
                accent = x2f.good,
            )
            ChangeHoldState.CANCELLED -> X2fNoticeBanner(
                title = "Queued change cancelled",
                body = "The pending wallet update was discarded. Your original pinned subaddress remains unchanged.",
                accent = x2f.danger,
            )
        }

        X2fCard {
            SecuritySectionLabel("Subaddress diff")
            Spacer(Modifier.height(10.dp))

            Text(text = "CURRENT PINNED SUBADDRESS", color = x2f.inkMuted, fontSize = 11.sp, fontWeight = FontWeight.Bold)
            Spacer(Modifier.height(4.dp))
            Surface(
                shape = RoundedCornerShape(10.dp),
                color = x2f.surfaceRaised,
                border = BorderStroke(1.dp, x2f.line.copy(alpha = 0.35f)),
                modifier = Modifier.fillMaxWidth(),
            ) {
                Text(
                    text = "84AFFq5kSiGBoZ4NMDwYtN18obc8AemS33DBLWs3H7otXft3XjrpDtQGv7SqSsaBYBb98uNbr2VBBEt7f2wfn3RVGQBEP3A",
                    color = x2f.inkMuted,
                    fontSize = 12.sp,
                    fontFamily = FontFamily.Monospace,
                    lineHeight = 17.sp,
                    modifier = Modifier.padding(10.dp),
                )
            }

            Spacer(Modifier.height(12.dp))

            Text(
                text = "QUEUED NEW SUBADDRESS",
                color = if (state == ChangeHoldState.CANCELLED) x2f.inkMuted else x2f.escrow,
                fontSize = 11.sp,
                fontWeight = FontWeight.Bold,
            )
            Spacer(Modifier.height(4.dp))
            Surface(
                shape = RoundedCornerShape(10.dp),
                color = x2f.escrow.copy(alpha = 0.10f),
                border = BorderStroke(1.dp, x2f.escrow.copy(alpha = 0.45f)),
                modifier = Modifier.fillMaxWidth(),
            ) {
                Text(
                    text = "88K9mP2xTrQ4vW7nYzB6cD1eF3gH5jK8mN2pQ4rS6tU9vW1xY3zA5bC7dE9fG2hJ4kM6nP8qR1sT3uV5wX7yZ9aB2cD4eF",
                    color = x2f.ink,
                    fontSize = 12.sp,
                    fontFamily = FontFamily.Monospace,
                    lineHeight = 17.sp,
                    modifier = Modifier.padding(10.dp),
                )
            }

            Spacer(Modifier.height(10.dp))
            X2fFactRow("Requested", "6 minutes ago")
            X2fFactRow("Requested from", "Linux Desktop · Tor Browser")
            X2fFactRow("Status", badgeLabel, valueColor = badgeAccent)
        }

        if (state == ChangeHoldState.PENDING) {
            X2fPrimaryButton(
                text = "Approve immediately with hardware key",
                onClick = { state = ChangeHoldState.APPROVED },
            )
            X2fSecondaryButton(
                text = "Cancel change",
                onClick = { state = ChangeHoldState.CANCELLED },
                accent = x2f.danger,
            )
        } else {
            X2fPrimaryButton(
                text = "Return to Wallets",
                onClick = { onNavigate(DemoRoute.WALLETS) },
            )
            X2fSecondaryButton(
                text = "Reset demo hold state",
                onClick = { state = ChangeHoldState.PENDING },
            )
        }

        Spacer(Modifier.height(12.dp))
    }
}

// ---------------------------------------------------------------------------
// 7. AccountFrozenScreen
// ---------------------------------------------------------------------------

@Composable
fun AccountFrozenScreen(
    onNavigate: (DemoRoute) -> Unit,
    onBack: () -> Unit,
) {
    val x2f = LocalX2fColors.current
    var keyVerified by remember { mutableStateOf(false) }

    Column(
        modifier = Modifier
            .fillMaxSize()
            .background(x2f.ground)
            .verticalScroll(rememberScrollState())
            .padding(horizontal = 16.dp, vertical = 14.dp),
        verticalArrangement = Arrangement.spacedBy(14.dp),
    ) {
        X2fScreenHeader(
            title = "Account frozen",
            subtitle = "Temporary protective freeze on new trades and offers",
            onBack = onBack,
            badge = if (keyVerified) "Key verified" else "Frozen",
            badgeColor = if (keyVerified) x2f.good else x2f.caution,
        )

        X2fNoticeBanner(
            title = "Protective freeze active",
            body = "Automated security checks detected three failed recovery attempts from an unrecognized Tor circuit. New offers and trade openings are paused until you verify your hardware security key.",
            accent = x2f.caution,
        )

        X2fCard {
            SecuritySectionLabel("Freeze summary")
            Spacer(Modifier.height(8.dp))
            X2fFactRow("Case reference", "FRZ-2026-418", mono = true)
            X2fFactRow("Trigger", "Repeated failed recovery attempts")
            X2fFactRow("Frozen since", "Today · 03:48 UTC", mono = true)
            X2fFactRow("Active trades", "1 open · still completable", valueColor = x2f.good)
        }

        X2fNoticeBanner(
            title = "Active trades remain completable",
            body = "Your funded 2-of-3 multisig escrow (X2F-7K9M-2Q) is unaffected. You can still message your counterparty, confirm payment, or release funds.",
            accent = x2f.escrow,
        )

        X2fCard(borderColor = if (keyVerified) x2f.good.copy(alpha = 0.55f) else x2f.line.copy(alpha = 0.28f)) {
            SecurityStatusRow(
                icon = if (keyVerified) Icons.Filled.CheckCircle else Icons.Filled.Lock,
                iconTint = if (keyVerified) x2f.good else x2f.caution,
                title = if (keyVerified) "Security key verified" else "Hardware security key check",
                subtitle = if (keyVerified) {
                    "Signed challenge accepted. Unfreeze review has been prioritized."
                } else {
                    "Tap below to sign a FIDO2 challenge with your registered security key."
                },
            )
            Spacer(Modifier.height(10.dp))
            X2fPrimaryButton(
                text = if (keyVerified) "Security key verified" else "Verify identity with security key",
                onClick = { keyVerified = true },
                enabled = !keyVerified,
            )
        }

        X2fSecondaryButton(
            text = "Contact support & submit review",
            onClick = { onNavigate(DemoRoute.SUPPORT) },
        )

        X2fSecondaryButton(
            text = "Open active trades",
            onClick = { onNavigate(DemoRoute.MY_TRADES) },
            accent = x2f.escrow,
        )

        Spacer(Modifier.height(12.dp))
    }
}

// ---------------------------------------------------------------------------
// 8. BanNoticeScreen
// ---------------------------------------------------------------------------

private enum class DemoBanCategory(val label: String) {
    UNRESOLVED_LIEN("Trading suspended · Unresolved lien"),
    PERMANENT("Permanent ban"),
}

@Composable
fun BanNoticeScreen(
    onNavigate: (DemoRoute) -> Unit,
    onBack: () -> Unit,
) {
    val x2f = LocalX2fColors.current
    var category by remember { mutableStateOf(DemoBanCategory.UNRESOLVED_LIEN) }

    Column(
        modifier = Modifier
            .fillMaxSize()
            .background(x2f.ground)
            .verticalScroll(rememberScrollState())
            .padding(horizontal = 16.dp, vertical = 14.dp),
        verticalArrangement = Arrangement.spacedBy(14.dp),
    ) {
        X2fScreenHeader(
            title = "Account notice",
            subtitle = "Account standing & escrow settlement guarantee",
            onBack = onBack,
            badge = if (category == DemoBanCategory.PERMANENT) "Permanent" else "Suspended",
            badgeColor = x2f.danger,
        )

        // Demo toggle for ban category
        X2fCard {
            SecuritySectionLabel("Demo ban category")
            Spacer(Modifier.height(8.dp))
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                DemoBanCategory.entries.forEach { option ->
                    val selected = category == option
                    Surface(
                        shape = RoundedCornerShape(10.dp),
                        color = if (selected) x2f.danger.copy(alpha = 0.16f) else x2f.surfaceRaised,
                        border = BorderStroke(
                            1.dp,
                            if (selected) x2f.danger else x2f.line.copy(alpha = 0.3f),
                        ),
                        modifier = Modifier
                            .weight(1f)
                            .clickable { category = option },
                    ) {
                        Text(
                            text = if (option == DemoBanCategory.UNRESOLVED_LIEN) "Unresolved lien" else "Permanent ban",
                            color = if (selected) x2f.danger else x2f.inkMuted,
                            fontSize = 12.sp,
                            fontWeight = FontWeight.SemiBold,
                            modifier = Modifier.padding(horizontal = 10.dp, vertical = 10.dp),
                        )
                    }
                }
            }
        }

        X2fNoticeBanner(
            title = category.label,
            body = if (category == DemoBanCategory.UNRESOLVED_LIEN) {
                "New offers and trades are disabled until recovery lien LN-104 (0.3600 XMR remaining) is settled or an appeal ruling overturns the dispute."
            } else {
                "This account has been permanently banned for repeated forged payment receipts across multiple disputes. Marketplace access is revoked."
            },
            accent = x2f.danger,
        )

        X2fCard {
            SecuritySectionLabel("Enforcement record")
            Spacer(Modifier.height(8.dp))
            X2fFactRow("Category", category.label, valueColor = x2f.danger)
            X2fFactRow(
                "Reference",
                if (category == DemoBanCategory.UNRESOLVED_LIEN) "LN-104 · X2F-8Q1L-4Z" else "MOD-9914 · Final",
                mono = true,
            )
            X2fFactRow(
                "Appeal window",
                if (category == DemoBanCategory.UNRESOLVED_LIEN) "Open · Round 2 eligible" else "Closed · Support review only",
            )
        }

        X2fNoticeBanner(
            title = "Active escrow settlement guarantee",
            body = "X2F cannot seize funds in 2-of-3 multisig. Any already-funded escrow you participate in will still settle strictly to buyer or seller according to multisig signatures.",
            accent = x2f.escrow,
        )

        X2fPrimaryButton(
            text = "Submit appeal via Support",
            onClick = { onNavigate(DemoRoute.SUPPORT) },
        )

        if (category == DemoBanCategory.UNRESOLVED_LIEN) {
            X2fSecondaryButton(
                text = "View open lien balance",
                onClick = { onNavigate(DemoRoute.LIENS) },
            )
        }

        Spacer(Modifier.height(12.dp))
    }
}

// ---------------------------------------------------------------------------
// 9. CompromisedScreen
// ---------------------------------------------------------------------------

@Composable
fun CompromisedScreen(
    onNavigate: (DemoRoute) -> Unit,
    onBack: () -> Unit,
) {
    val x2f = LocalX2fColors.current
    var revokeSessions by remember { mutableStateOf(true) }
    var pauseOffers by remember { mutableStateOf(true) }
    var freezePayouts by remember { mutableStateOf(true) }
    var lockedDown by remember { mutableStateOf(false) }

    Column(
        modifier = Modifier
            .fillMaxSize()
            .background(x2f.ground)
            .verticalScroll(rememberScrollState())
            .padding(horizontal = 16.dp, vertical = 14.dp),
        verticalArrangement = Arrangement.spacedBy(14.dp),
    ) {
        X2fScreenHeader(
            title = "Compromised key",
            subtitle = "Emergency account lockdown & key revocation",
            onBack = onBack,
            badge = if (lockedDown) "LOCKED" else "EMERGENCY",
            badgeColor = x2f.danger,
        )

        X2fNoticeBanner(
            title = if (lockedDown) "Account locked down" else "Suspect key or device compromise?",
            body = if (lockedDown) {
                "All active sessions have been revoked, marketplace offers paused, and payout wallet changes frozen. Active escrows remain protected by 2-of-3 multisig."
            } else {
                "Use emergency lockdown immediately if a device, passkey, or PGP key was stolen. This halts all new activity while preserving on-chain escrow safety."
            },
            accent = x2f.danger,
        )

        X2fCard(borderColor = x2f.danger.copy(alpha = 0.45f)) {
            SecuritySectionLabel("Immediate lockdown actions")
            Spacer(Modifier.height(8.dp))

            val items = listOf(
                Triple("Revoke all sessions", "Sign out every browser, mobile app, and API token", revokeSessions),
                Triple("Pause all offers", "Hide every active buy/sell offer from Browse immediately", pauseOffers),
                Triple("Freeze payout changes", "Block wallet edits and recovery key rotations", freezePayouts),
            )

            items.forEachIndexed { index, (title, subtitle, checked) ->
                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .clickable(enabled = !lockedDown) {
                            when (index) {
                                0 -> revokeSessions = !revokeSessions
                                1 -> pauseOffers = !pauseOffers
                                2 -> freezePayouts = !freezePayouts
                            }
                        }
                        .padding(vertical = 6.dp),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    if (lockedDown) {
                        Icon(
                            imageVector = Icons.Filled.CheckCircle,
                            contentDescription = null,
                            tint = x2f.danger,
                            modifier = Modifier.size(22.dp),
                        )
                        Spacer(Modifier.width(10.dp))
                    } else {
                        Checkbox(
                            checked = checked,
                            onCheckedChange = {
                                when (index) {
                                    0 -> revokeSessions = it
                                    1 -> pauseOffers = it
                                    2 -> freezePayouts = it
                                }
                            },
                            colors = CheckboxDefaults.colors(
                                checkedColor = x2f.danger,
                                uncheckedColor = x2f.inkMuted,
                                checkmarkColor = x2f.onMonero,
                            ),
                        )
                    }
                    Column(modifier = Modifier.weight(1f)) {
                        Text(
                            text = title,
                            color = x2f.ink,
                            fontSize = 14.sp,
                            fontWeight = FontWeight.SemiBold,
                        )
                        Text(
                            text = subtitle,
                            color = x2f.inkMuted,
                            fontSize = 12.sp,
                        )
                    }
                }
                if (index < items.lastIndex) {
                    HorizontalDivider(color = x2f.line.copy(alpha = 0.2f))
                }
            }
        }

        if (!lockedDown) {
            X2fHoldButton(
                idleLabel = "Hold to lock account now",
                holdingLabel = "Locking account…",
                onConfirmed = { lockedDown = true },
                accent = x2f.danger,
            )
        } else {
            X2fPrimaryButton(
                text = "Return to Sign In",
                onClick = { onNavigate(DemoRoute.LOGIN) },
            )
            X2fSecondaryButton(
                text = "Reset demo lockdown state",
                onClick = { lockedDown = false },
            )
        }

        Spacer(Modifier.height(12.dp))
    }
}

// ---------------------------------------------------------------------------
// 10. DeleteAccountScreen
// ---------------------------------------------------------------------------

@Composable
fun DeleteAccountScreen(
    onNavigate: (DemoRoute) -> Unit,
    onBack: () -> Unit,
) {
    val x2f = LocalX2fColors.current
    var confirmInput by remember { mutableStateOf("") }
    var deletionConfirmed by remember { mutableStateOf(false) }

    val canDelete = confirmInput.trim() == "DELETE"

    Column(
        modifier = Modifier
            .fillMaxSize()
            .background(x2f.ground)
            .verticalScroll(rememberScrollState())
            .padding(horizontal = 16.dp, vertical = 14.dp),
        verticalArrangement = Arrangement.spacedBy(14.dp),
    ) {
        X2fScreenHeader(
            title = "Delete account",
            subtitle = "Permanently close your X2F trader profile and scrub keys",
            onBack = onBack,
            badge = if (deletionConfirmed) "Scheduled" else "Ready",
            badgeColor = if (deletionConfirmed) x2f.danger else x2f.good,
        )

        X2fCard(borderColor = x2f.good.copy(alpha = 0.4f)) {
            SecuritySectionLabel("Pre-deletion checks")
            Spacer(Modifier.height(6.dp))
            SecurityStatusRow(
                icon = Icons.Filled.CheckCircle,
                iconTint = x2f.good,
                title = "0 active trades",
                subtitle = "No open 2-of-3 multisig escrows awaiting release.",
                trailing = { X2fBadgePill("Pass", accent = x2f.good) },
            )
            HorizontalDivider(color = x2f.line.copy(alpha = 0.2f))
            SecurityStatusRow(
                icon = Icons.Filled.CheckCircle,
                iconTint = x2f.good,
                title = "0 open disputes",
                subtitle = "No moderator cases or Round 2 appeals in progress.",
                trailing = { X2fBadgePill("Pass", accent = x2f.good) },
            )
            HorizontalDivider(color = x2f.line.copy(alpha = 0.2f))
            SecurityStatusRow(
                icon = Icons.Filled.CheckCircle,
                iconTint = x2f.good,
                title = "0 unpaid liens",
                subtitle = "Account ledger is settled with zero recovery debt.",
                trailing = { X2fBadgePill("Pass", accent = x2f.good) },
            )
        }

        X2fCard {
            SecuritySectionLabel("Type to confirm")
            Spacer(Modifier.height(8.dp))
            Text(
                text = "Type DELETE below to confirm permanent account closure. Your username cannot be reused and local trade history will be purged.",
                color = x2f.inkMuted,
                fontSize = 13.sp,
                lineHeight = 19.sp,
            )
            Spacer(Modifier.height(10.dp))
            OutlinedTextField(
                value = confirmInput,
                onValueChange = {
                    confirmInput = it
                    deletionConfirmed = false
                },
                label = { Text("Type DELETE to confirm") },
                singleLine = true,
                colors = securityTextFieldColors(),
                modifier = Modifier.fillMaxWidth(),
            )
            Spacer(Modifier.height(12.dp))
            Button(
                onClick = { deletionConfirmed = true },
                enabled = canDelete && !deletionConfirmed,
                shape = RoundedCornerShape(10.dp),
                colors = ButtonDefaults.buttonColors(
                    containerColor = x2f.danger,
                    contentColor = x2f.onMonero,
                    disabledContainerColor = x2f.surfaceRaised,
                    disabledContentColor = x2f.inkMuted,
                ),
                modifier = Modifier
                    .fillMaxWidth()
                    .height(50.dp),
            ) {
                Icon(
                    imageVector = Icons.Filled.Delete,
                    contentDescription = null,
                    modifier = Modifier.size(18.dp),
                )
                Spacer(Modifier.width(8.dp))
                Text(
                    text = "Permanently delete account",
                    fontWeight = FontWeight.Bold,
                    fontSize = 15.sp,
                )
            }
        }

        AnimatedVisibility(visible = deletionConfirmed) {
            X2fNoticeBanner(
                title = "Account deletion confirmed",
                body = "Your X2F profile, PGP bindings, and Jabber hooks have been queued for immediate scrub. You will be signed out shortly.",
                accent = x2f.danger,
            )
        }

        if (deletionConfirmed) {
            X2fSecondaryButton(
                text = "Return to Landing",
                onClick = { onNavigate(DemoRoute.LANDING) },
            )
        }

        Spacer(Modifier.height(12.dp))
    }
}

// ---------------------------------------------------------------------------
// 11. SelfDestructScreen
// ---------------------------------------------------------------------------

@Composable
fun SelfDestructScreen(
    onNavigate: (DemoRoute) -> Unit,
    onBack: () -> Unit,
) {
    val x2f = LocalX2fColors.current
    var wiped by remember { mutableStateOf(false) }

    Column(
        modifier = Modifier
            .fillMaxSize()
            .background(x2f.ground)
            .verticalScroll(rememberScrollState())
            .padding(horizontal = 16.dp, vertical = 14.dp),
        verticalArrangement = Arrangement.spacedBy(14.dp),
    ) {
        X2fScreenHeader(
            title = "Self-destruct wipe",
            subtitle = "Zeroize local multisig shares, chat cache, and session tokens",
            onBack = onBack,
            badge = if (wiped) "WIPED" else "LOCAL ONLY",
            badgeColor = if (wiped) x2f.danger else x2f.caution,
        )

        if (!wiped) {
            X2fNoticeBanner(
                title = "Immediate local device purge",
                body = "This erases all cryptographic material stored on this phone without waiting for server confirmation. Make sure your 12-word recovery backup is safe before wiping.",
                accent = x2f.danger,
            )

            X2fCard {
                SecuritySectionLabel("What will be wiped from this device")
                Spacer(Modifier.height(6.dp))
                SecurityStatusRow(
                    icon = Icons.Filled.Delete,
                    iconTint = x2f.danger,
                    title = "Local multisig key shares",
                    subtitle = "2-of-3 Monero signing key material stored in Android Keystore.",
                )
                HorizontalDivider(color = x2f.line.copy(alpha = 0.2f))
                SecurityStatusRow(
                    icon = Icons.Filled.Delete,
                    iconTint = x2f.danger,
                    title = "Encrypted trade chat cache",
                    subtitle = "Offline message history, receipts, and payment detail drafts.",
                )
                HorizontalDivider(color = x2f.line.copy(alpha = 0.2f))
                SecurityStatusRow(
                    icon = Icons.Filled.Delete,
                    iconTint = x2f.danger,
                    title = "Session tokens & preferences",
                    subtitle = "Active bearer tokens, Tor circuit state, and Jabber bindings.",
                )
            }

            X2fHoldButton(
                idleLabel = "Hold to wipe device keys",
                holdingLabel = "Wiping local keys…",
                onConfirmed = { wiped = true },
                accent = x2f.danger,
            )
        } else {
            X2fNoticeBanner(
                title = "Device keys wiped",
                body = "Local multisig shares, encrypted chat cache, and session tokens have been zeroized from this device. On-chain escrows remain recoverable via your backup seed.",
                accent = x2f.danger,
            )

            X2fCard(borderColor = x2f.danger.copy(alpha = 0.45f)) {
                SecuritySectionLabel("Wipe report")
                Spacer(Modifier.height(8.dp))
                X2fFactRow("Multisig key shares", "Zeroized", valueColor = x2f.danger)
                X2fFactRow("Trade chat cache", "0 bytes remaining", mono = true)
                X2fFactRow("Session tokens", "Cleared", valueColor = x2f.danger)
                X2fFactRow("Server account", "Intact (recover with seed)")
            }

            X2fPrimaryButton(
                text = "Restore demo state",
                onClick = { wiped = false },
            )

            X2fSecondaryButton(
                text = "Go to Sign In",
                onClick = { onNavigate(DemoRoute.LOGIN) },
            )
        }

        Spacer(Modifier.height(12.dp))
    }
}

// ---------------------------------------------------------------------------
// 12. MaintenanceScreen
// ---------------------------------------------------------------------------

@Composable
fun MaintenanceScreen(
    onNavigate: (DemoRoute) -> Unit,
    onBack: () -> Unit,
) {
    val x2f = LocalX2fColors.current
    var checkCount by remember { mutableIntStateOf(0) }
    var lastUpdate by remember { mutableStateOf("2m ago") }
    var windowRemaining by remember { mutableStateOf("15 min") }

    Column(
        modifier = Modifier
            .fillMaxSize()
            .background(x2f.ground)
            .verticalScroll(rememberScrollState())
            .padding(horizontal = 16.dp, vertical = 14.dp),
        verticalArrangement = Arrangement.spacedBy(14.dp),
    ) {
        X2fScreenHeader(
            title = "Maintenance",
            subtitle = "Scheduled Monero daemon & coordinator upgrade",
            onBack = onBack,
            badge = "In progress",
            badgeColor = x2f.caution,
        )

        X2fNoticeBanner(
            title = "Scheduled maintenance in progress",
            body = "X2F is upgrading the Monero node cluster and escrow coordinator. New offer posts and trade openings are briefly paused while databases sync.",
            accent = x2f.caution,
        )

        X2fCard {
            SecuritySectionLabel("Status facts")
            Spacer(Modifier.height(8.dp))
            X2fFactRow("Escrow funds", "Escrow funds safe on-chain", valueColor = x2f.good)
            X2fFactRow("Estimated window", windowRemaining, mono = true)
            X2fFactRow("Last update", lastUpdate, mono = true, valueColor = x2f.escrow)
            X2fFactRow("Status checks", if (checkCount == 0) "Initial load" else "$checkCount refreshed")
        }

        AnimatedVisibility(visible = checkCount > 0) {
            X2fNoticeBanner(
                title = "Status refreshed (#$checkCount)",
                body = "Monero node height synced (100%). Coordinator health checks are wrapping up — estimated $windowRemaining remaining.",
                accent = x2f.escrow,
            )
        }

        Button(
            onClick = {
                checkCount += 1
                lastUpdate = "Just now"
                windowRemaining = if (checkCount >= 2) "< 5 min" else "10 min"
            },
            shape = RoundedCornerShape(10.dp),
            colors = ButtonDefaults.buttonColors(
                containerColor = x2f.monero,
                contentColor = x2f.onMonero,
            ),
            modifier = Modifier
                .fillMaxWidth()
                .height(50.dp),
        ) {
            Icon(
                imageVector = Icons.Filled.Refresh,
                contentDescription = null,
                modifier = Modifier.size(18.dp),
            )
            Spacer(Modifier.width(8.dp))
            Text(text = "Check status", fontWeight = FontWeight.Bold, fontSize = 15.sp)
        }

        X2fSecondaryButton(
            text = "Read News & Releases",
            onClick = { onNavigate(DemoRoute.NEWS) },
        )

        Spacer(Modifier.height(12.dp))
    }
}

// ---------------------------------------------------------------------------
// 13. CantDoThatScreen
// ---------------------------------------------------------------------------

private data class GuardScenario(
    val chipLabel: String,
    val headline: String,
    val reason: String,
    val ruleCode: String,
    val blockingItem: String,
)

@Composable
fun CantDoThatScreen(
    onNavigate: (DemoRoute) -> Unit,
    onBack: () -> Unit,
) {
    val x2f = LocalX2fColors.current
    val scenarios = remember {
        listOf(
            GuardScenario(
                chipLabel = "Active escrow",
                headline = "Cannot change payout wallet while an active escrow is open",
                reason = "Trade X2F-7K9M-2Q has 1.4500 XMR locked in 2-of-3 multisig pointing to your current payout subaddress. Complete or cancel the trade before changing wallets.",
                ruleCode = "GUARD_ACTIVE_ESCROW",
                blockingItem = "X2F-7K9M-2Q · 1.4500 XMR",
            ),
            GuardScenario(
                chipLabel = "Recovery hold",
                headline = "Cannot post a new offer during a 24-hour recovery hold",
                reason = "Your account recently signed in via recovery code. Marketplace offer creation unlocks automatically once the 24-hour hold completes.",
                ruleCode = "GUARD_RECOVERY_HOLD",
                blockingItem = "23h 41m remaining",
            ),
        )
    }
    var selectedIdx by remember { mutableIntStateOf(0) }
    val active = scenarios[selectedIdx]

    Column(
        modifier = Modifier
            .fillMaxSize()
            .background(x2f.ground)
            .verticalScroll(rememberScrollState())
            .padding(horizontal = 16.dp, vertical = 14.dp),
        verticalArrangement = Arrangement.spacedBy(14.dp),
    ) {
        X2fScreenHeader(
            title = "Action restricted",
            subtitle = "Safety guard prevented an unsafe state change",
            onBack = onBack,
            badge = "Blocked",
            badgeColor = x2f.caution,
        )

        Row(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.spacedBy(8.dp),
        ) {
            scenarios.forEachIndexed { idx, scenario ->
                val selected = idx == selectedIdx
                Surface(
                    shape = RoundedCornerShape(999.dp),
                    color = if (selected) x2f.monero.copy(alpha = 0.16f) else x2f.surface,
                    border = BorderStroke(
                        1.dp,
                        if (selected) x2f.monero else x2f.line.copy(alpha = 0.35f),
                    ),
                    modifier = Modifier.clickable { selectedIdx = idx },
                ) {
                    Text(
                        text = scenario.chipLabel,
                        color = if (selected) x2f.moneroInk else x2f.inkMuted,
                        fontSize = 12.sp,
                        fontWeight = FontWeight.SemiBold,
                        modifier = Modifier.padding(horizontal = 12.dp, vertical = 6.dp),
                    )
                }
            }
        }

        X2fCard(borderColor = x2f.caution.copy(alpha = 0.55f)) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                Box(
                    modifier = Modifier
                        .size(40.dp)
                        .clip(CircleShape)
                        .background(x2f.caution.copy(alpha = 0.16f)),
                    contentAlignment = Alignment.Center,
                ) {
                    Icon(
                        imageVector = Icons.Filled.Close,
                        contentDescription = null,
                        tint = x2f.caution,
                        modifier = Modifier.size(22.dp),
                    )
                }
                Spacer(Modifier.width(12.dp))
                Text(
                    text = active.headline,
                    color = x2f.ink,
                    fontSize = 16.sp,
                    fontWeight = FontWeight.Bold,
                    lineHeight = 22.sp,
                )
            }
            Spacer(Modifier.height(12.dp))
            Text(
                text = active.reason,
                color = x2f.inkMuted,
                fontSize = 13.sp,
                lineHeight = 19.sp,
            )
            Spacer(Modifier.height(12.dp))
            HorizontalDivider(color = x2f.line.copy(alpha = 0.25f))
            Spacer(Modifier.height(8.dp))
            X2fFactRow("Guard rule", active.ruleCode, mono = true, valueColor = x2f.caution)
            X2fFactRow("Blocking item", active.blockingItem, mono = true)
        }

        X2fNoticeBanner(
            title = "What you can do next",
            body = "Finish or mutually cancel your active trade in My Trades, or continue browsing offers while you wait.",
            accent = x2f.escrow,
        )

        X2fPrimaryButton(
            text = "Go to My Trades",
            onClick = { onNavigate(DemoRoute.MY_TRADES) },
        )

        X2fSecondaryButton(
            text = "Browse Offers",
            onClick = { onNavigate(DemoRoute.BROWSE) },
        )

        X2fCard(onClick = { onNavigate(DemoRoute.FAQ) }) {
            Row(
                modifier = Modifier.fillMaxWidth(),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.SpaceBetween,
            ) {
                Row(verticalAlignment = Alignment.CenterVertically) {
                    Icon(
                        imageVector = Icons.Filled.Info,
                        contentDescription = null,
                        tint = x2f.escrow,
                        modifier = Modifier.size(18.dp),
                    )
                    Spacer(Modifier.width(10.dp))
                    Text(
                        text = "Learn about X2F safety guards",
                        color = x2f.ink,
                        fontSize = 14.sp,
                        fontWeight = FontWeight.SemiBold,
                    )
                }
                Icon(
                    imageVector = Icons.AutoMirrored.Filled.KeyboardArrowRight,
                    contentDescription = null,
                    tint = x2f.inkMuted,
                    modifier = Modifier.size(18.dp),
                )
            }
        }

        Spacer(Modifier.height(12.dp))
    }
}
