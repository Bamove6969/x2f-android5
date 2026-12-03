package com.x2f.demo.ui.screens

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
import androidx.compose.material.icons.filled.Check
import androidx.compose.material.icons.filled.KeyboardArrowDown
import androidx.compose.material.icons.filled.KeyboardArrowUp
import androidx.compose.material.icons.filled.Lock
import androidx.compose.material.icons.filled.Warning
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.OutlinedTextFieldDefaults
import androidx.compose.material3.Surface
import androidx.compose.material3.Switch
import androidx.compose.material3.SwitchDefaults
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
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
import com.x2f.demo.model.DemoLien
import com.x2f.demo.model.DemoModCase
import com.x2f.demo.model.DemoRoute
import com.x2f.demo.ui.components.X2fAvatar
import com.x2f.demo.ui.components.X2fBadgePill
import com.x2f.demo.ui.components.X2fCard
import com.x2f.demo.ui.components.X2fFactRow
import com.x2f.demo.ui.components.X2fNoticeBanner
import com.x2f.demo.ui.components.X2fPrimaryButton
import com.x2f.demo.ui.components.X2fScreenHeader
import com.x2f.demo.ui.components.X2fSecondaryButton
import com.x2f.demo.ui.theme.LocalX2fColors

// ---------------------------------------------------------------------------
// 1. LiensScreen
// ---------------------------------------------------------------------------

@Composable
fun LiensScreen(
    liens: List<DemoLien>,
    onBack: () -> Unit,
) {
    val x2f = LocalX2fColors.current
    val activeCount = liens.count { !it.status.equals("Written off", ignoreCase = true) }
    var expandedLienId by remember { mutableStateOf<String?>(null) }

    Column(
        modifier = Modifier
            .fillMaxSize()
            .background(x2f.ground)
            .verticalScroll(rememberScrollState())
            .padding(horizontal = 16.dp, vertical = 14.dp),
        verticalArrangement = Arrangement.spacedBy(14.dp),
    ) {
        X2fScreenHeader(
            title = "Liens & Recovery",
            subtitle = "Automatic recovery from dispute rulings",
            onBack = onBack,
            badge = "$activeCount active",
            badgeColor = if (activeCount > 0) x2f.caution else x2f.good,
        )

        X2fNoticeBanner(
            title = "How recovery liens work",
            body = "Active liens automatically withhold a fixed share from the liable trader's future releases until settled. Uncollectible liens marked Written off are permanently closed with 0.0000 XMR remaining.",
            accent = x2f.escrow,
        )

        liens.forEach { lien ->
            val isWrittenOff = lien.status.equals("Written off", ignoreCase = true)
            val progress = (lien.ratePct.coerceIn(0, 100)) / 100f
            val isExpanded = expandedLienId == lien.id

            X2fCard(
                borderColor = if (isWrittenOff) {
                    x2f.line.copy(alpha = 0.22f)
                } else {
                    x2f.caution.copy(alpha = 0.45f)
                },
            ) {
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.SpaceBetween,
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    Column(modifier = Modifier.weight(1f)) {
                        Text(
                            text = "${lien.id} · ${lien.tradeCode}",
                            color = x2f.ink,
                            fontFamily = FontFamily.Monospace,
                            fontWeight = FontWeight.Bold,
                            fontSize = 14.sp,
                        )
                        Spacer(Modifier.height(2.dp))
                        Text(
                            text = "${lien.role} · ${lien.counterparty}",
                            color = x2f.inkMuted,
                            fontSize = 13.sp,
                        )
                    }
                    Spacer(Modifier.width(8.dp))
                    X2fBadgePill(
                        text = lien.status,
                        accent = if (isWrittenOff) null else x2f.caution,
                    )
                }

                Spacer(Modifier.height(12.dp))

                if (!isWrittenOff) {
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.SpaceBetween,
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        Text(
                            text = "${lien.recoveredXmr} / ${lien.totalXmr}",
                            color = x2f.ink,
                            fontFamily = FontFamily.Monospace,
                            fontWeight = FontWeight.SemiBold,
                            fontSize = 12.sp,
                        )
                        Text(
                            text = "${lien.ratePct}% recovered",
                            color = x2f.good,
                            fontWeight = FontWeight.SemiBold,
                            fontSize = 12.sp,
                        )
                    }
                    Spacer(Modifier.height(6.dp))
                    Box(
                        modifier = Modifier
                            .fillMaxWidth()
                            .height(8.dp)
                            .clip(RoundedCornerShape(999.dp))
                            .background(x2f.surfaceRaised),
                    ) {
                        Box(
                            modifier = Modifier
                                .fillMaxWidth(progress.coerceAtLeast(0.03f))
                                .height(8.dp)
                                .clip(RoundedCornerShape(999.dp))
                                .background(x2f.monero),
                        )
                    }
                    Spacer(Modifier.height(10.dp))
                }

                X2fFactRow(label = "Total", value = lien.totalXmr, mono = true)
                X2fFactRow(
                    label = "Recovered",
                    value = lien.recoveredXmr,
                    mono = true,
                    valueColor = if (isWrittenOff) x2f.inkMuted else x2f.good,
                )
                X2fFactRow(
                    label = "Remaining",
                    value = if (isWrittenOff) "0.0000 XMR" else lien.remainingXmr,
                    mono = true,
                    valueColor = if (isWrittenOff) x2f.inkMuted else x2f.ink,
                )

                if (isWrittenOff) {
                    Spacer(Modifier.height(8.dp))
                    Surface(
                        shape = RoundedCornerShape(10.dp),
                        color = x2f.surfaceRaised,
                        modifier = Modifier.fillMaxWidth(),
                    ) {
                        Text(
                            text = "Written off as uncollectible. Remaining balance is 0.0000 XMR with no active payment actions.",
                            color = x2f.inkMuted,
                            fontSize = 12.sp,
                            lineHeight = 17.sp,
                            modifier = Modifier.padding(10.dp),
                        )
                    }
                } else {
                    Spacer(Modifier.height(10.dp))
                    X2fSecondaryButton(
                        text = if (isExpanded) "Hide recovery schedule" else "View recovery schedule",
                        onClick = {
                            expandedLienId = if (isExpanded) null else lien.id
                        },
                        accent = x2f.escrow,
                    )
                    if (isExpanded) {
                        Spacer(Modifier.height(10.dp))
                        Surface(
                            shape = RoundedCornerShape(10.dp),
                            color = x2f.surfaceRaised,
                            modifier = Modifier.fillMaxWidth(),
                        ) {
                            Column(
                                modifier = Modifier.padding(12.dp),
                                verticalArrangement = Arrangement.spacedBy(4.dp),
                            ) {
                                Text(
                                    text = "Automatic withholding active",
                                    color = x2f.ink,
                                    fontWeight = FontWeight.SemiBold,
                                    fontSize = 13.sp,
                                )
                                Text(
                                    text = "20% of each settled release by ${lien.counterparty} routes directly to your payout address until ${lien.remainingXmr} is cleared.",
                                    color = x2f.inkMuted,
                                    fontSize = 12.sp,
                                    lineHeight = 17.sp,
                                )
                            }
                        }
                    }
                }
            }
        }

        Spacer(Modifier.height(12.dp))
    }
}

// ---------------------------------------------------------------------------
// 2. SettingsScreen
// ---------------------------------------------------------------------------

@Composable
fun SettingsScreen(
    nightTheme: Boolean,
    onToggleTheme: (Boolean) -> Unit,
    onNavigate: (DemoRoute) -> Unit,
) {
    val x2f = LocalX2fColors.current
    val sessionOptions = listOf("1h", "8h", "24h", "7d")
    var selectedSession by remember { mutableStateOf("8h") }
    var xmppAlerts by remember { mutableStateOf(true) }
    var showDeletePreview by remember { mutableStateOf(false) }

    Column(
        modifier = Modifier
            .fillMaxSize()
            .background(x2f.ground)
            .verticalScroll(rememberScrollState())
            .padding(horizontal = 16.dp, vertical = 14.dp),
        verticalArrangement = Arrangement.spacedBy(14.dp),
    ) {
        X2fScreenHeader(
            title = "Settings",
            subtitle = "Theme, session controls & account tools",
            badge = if (nightTheme) "Night" else "Day",
            badgeColor = x2f.moneroInk,
        )

        // Theme & Notifications
        X2fCard {
            Text(
                text = "Appearance & Alerts",
                color = x2f.ink,
                fontWeight = FontWeight.Bold,
                fontSize = 15.sp,
            )
            Spacer(Modifier.height(12.dp))

            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Column(modifier = Modifier.weight(1f)) {
                    Text(
                        text = "Night theme",
                        color = x2f.ink,
                        fontWeight = FontWeight.SemiBold,
                        fontSize = 14.sp,
                    )
                    Text(
                        text = if (nightTheme) "X2F Night tokens active" else "X2F Day tokens active",
                        color = x2f.inkMuted,
                        fontSize = 12.sp,
                    )
                }
                Switch(
                    checked = nightTheme,
                    onCheckedChange = onToggleTheme,
                    colors = SwitchDefaults.colors(
                        checkedThumbColor = x2f.onMonero,
                        checkedTrackColor = x2f.monero,
                        uncheckedThumbColor = x2f.inkMuted,
                        uncheckedTrackColor = x2f.surfaceRaised,
                        uncheckedBorderColor = x2f.line.copy(alpha = 0.5f),
                    ),
                )
            }

            HorizontalDivider(
                modifier = Modifier.padding(vertical = 12.dp),
                color = x2f.line.copy(alpha = 0.22f),
            )

            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Column(modifier = Modifier.weight(1f)) {
                    Text(
                        text = "Jabber / XMPP alerts",
                        color = x2f.ink,
                        fontWeight = FontWeight.SemiBold,
                        fontSize = 14.sp,
                    )
                    Text(
                        text = "Encrypted trade & dispute notifications",
                        color = x2f.inkMuted,
                        fontSize = 12.sp,
                    )
                }
                Switch(
                    checked = xmppAlerts,
                    onCheckedChange = { xmppAlerts = it },
                    colors = SwitchDefaults.colors(
                        checkedThumbColor = x2f.onMonero,
                        checkedTrackColor = x2f.escrow,
                        uncheckedThumbColor = x2f.inkMuted,
                        uncheckedTrackColor = x2f.surfaceRaised,
                        uncheckedBorderColor = x2f.line.copy(alpha = 0.5f),
                    ),
                )
            }
        }

        // Session length choice chips
        X2fCard {
            Text(
                text = "Session length",
                color = x2f.ink,
                fontWeight = FontWeight.Bold,
                fontSize = 15.sp,
            )
            Spacer(Modifier.height(4.dp))
            Text(
                text = "Automatically sign out after inactivity",
                color = x2f.inkMuted,
                fontSize = 12.sp,
            )
            Spacer(Modifier.height(12.dp))
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                sessionOptions.forEach { option ->
                    val selected = selectedSession == option
                    Surface(
                        shape = RoundedCornerShape(10.dp),
                        color = if (selected) x2f.monero.copy(alpha = 0.18f) else x2f.surfaceRaised,
                        border = BorderStroke(
                            1.dp,
                            if (selected) x2f.monero else x2f.line.copy(alpha = 0.3f),
                        ),
                        modifier = Modifier
                            .weight(1f)
                            .clickable { selectedSession = option },
                    ) {
                        Box(
                            modifier = Modifier.padding(vertical = 10.dp),
                            contentAlignment = Alignment.Center,
                        ) {
                            Text(
                                text = option,
                                color = if (selected) x2f.moneroInk else x2f.ink,
                                fontWeight = FontWeight.Bold,
                                fontSize = 13.sp,
                            )
                        }
                    }
                }
            }
        }

        // Navigation rows
        X2fCard {
            Text(
                text = "Account & Resources",
                color = x2f.ink,
                fontWeight = FontWeight.Bold,
                fontSize = 15.sp,
            )
            Spacer(Modifier.height(8.dp))

            SettingsNavRow(
                title = "Wallets",
                subtitle = "Payout addresses & subaddress verification",
                onClick = { onNavigate(DemoRoute.WALLETS) },
            )
            HorizontalDivider(color = x2f.line.copy(alpha = 0.2f))
            SettingsNavRow(
                title = "Liens & Recovery",
                subtitle = "Active withholding & written-off balances",
                onClick = { onNavigate(DemoRoute.LIENS) },
            )
            HorizontalDivider(color = x2f.line.copy(alpha = 0.2f))
            SettingsNavRow(
                title = "Blocked Users",
                subtitle = "Manage hidden counterparties",
                onClick = { onNavigate(DemoRoute.BLOCKED_USERS) },
            )
            HorizontalDivider(color = x2f.line.copy(alpha = 0.2f))
            SettingsNavRow(
                title = "News & Releases",
                subtitle = "PGP-signed platform announcements",
                onClick = { onNavigate(DemoRoute.NEWS) },
            )
            HorizontalDivider(color = x2f.line.copy(alpha = 0.2f))
            SettingsNavRow(
                title = "Support & Help",
                subtitle = "FAQ & encrypted ticket composer",
                onClick = { onNavigate(DemoRoute.SUPPORT) },
            )
        }

        // Staff / Moderator Demo entry
        X2fCard(
            borderColor = x2f.mod.copy(alpha = 0.5f),
            onClick = { onNavigate(DemoRoute.STAFF_OVERVIEW) },
        ) {
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Column(modifier = Modifier.weight(1f)) {
                    Row(
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(8.dp),
                    ) {
                        Text(
                            text = "Staff / Moderator Demo",
                            color = x2f.ink,
                            fontWeight = FontWeight.Bold,
                            fontSize = 15.sp,
                        )
                        X2fBadgePill(text = "MOD", accent = x2f.mod)
                    }
                    Spacer(Modifier.height(3.dp))
                    Text(
                        text = "Inspect shift clock-in, dispute queue & ruling tools",
                        color = x2f.inkMuted,
                        fontSize = 12.sp,
                    )
                }
                Icon(
                    imageVector = Icons.AutoMirrored.Filled.KeyboardArrowRight,
                    contentDescription = "Open staff demo",
                    tint = x2f.mod,
                )
            }
        }

        // Red Self-destruct / Delete account preview notice
        X2fCard(
            borderColor = x2f.danger.copy(alpha = 0.55f),
            backgroundColor = x2f.danger.copy(alpha = 0.08f),
        ) {
            Row(
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                Icon(
                    imageVector = Icons.Filled.Warning,
                    contentDescription = "Danger zone",
                    tint = x2f.danger,
                    modifier = Modifier.size(18.dp),
                )
                Text(
                    text = "Self-destruct / Delete account",
                    color = x2f.danger,
                    fontWeight = FontWeight.Bold,
                    fontSize = 15.sp,
                )
            }
            Spacer(Modifier.height(6.dp))
            Text(
                text = "Permanently wipes your profile, PGP keys, and session tokens once all 2-of-3 escrows are settled and no active liens remain.",
                color = x2f.ink,
                fontSize = 13.sp,
                lineHeight = 19.sp,
            )
            Spacer(Modifier.height(10.dp))
            X2fSecondaryButton(
                text = if (showDeletePreview) "Hide deletion checklist" else "Preview deletion requirements",
                onClick = { showDeletePreview = !showDeletePreview },
                accent = x2f.danger,
            )
            if (showDeletePreview) {
                Spacer(Modifier.height(8.dp))
                Text(
                    text = "Demo mode: account self-destruct is disabled in preview builds. In production, confirmation requires your 2FA security key or recovery code.",
                    color = x2f.danger,
                    fontSize = 12.sp,
                    lineHeight = 17.sp,
                )
            }
        }

        Spacer(Modifier.height(12.dp))
    }
}

@Composable
private fun SettingsNavRow(
    title: String,
    subtitle: String,
    onClick: () -> Unit,
) {
    val x2f = LocalX2fColors.current
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .clickable(onClick = onClick)
            .padding(vertical = 12.dp),
        horizontalArrangement = Arrangement.SpaceBetween,
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Column(modifier = Modifier.weight(1f)) {
            Text(
                text = title,
                color = x2f.ink,
                fontWeight = FontWeight.SemiBold,
                fontSize = 14.sp,
            )
            Text(
                text = subtitle,
                color = x2f.inkMuted,
                fontSize = 12.sp,
            )
        }
        Icon(
            imageVector = Icons.AutoMirrored.Filled.KeyboardArrowRight,
            contentDescription = title,
            tint = x2f.inkMuted,
        )
    }
}

// ---------------------------------------------------------------------------
// 3. BlockedUsersScreen
// ---------------------------------------------------------------------------

private data class BlockedUserItem(
    val username: String,
    val initials: String,
    val reason: String,
    val blockedOn: String,
)

@Composable
fun BlockedUsersScreen(
    onBack: () -> Unit,
) {
    val x2f = LocalX2fColors.current
    val initialBlocked = remember {
        listOf(
            BlockedUserItem(
                username = "spam_bot_99",
                initials = "SB",
                reason = "Off-platform Telegram links in trade chat",
                blockedOn = "Blocked Nov 18",
            ),
            BlockedUserItem(
                username = "late_payer_42",
                initials = "LP",
                reason = "Repeated Interac payment timeouts",
                blockedOn = "Blocked Nov 04",
            ),
        )
    }
    val blockedUsers = remember {
        mutableStateListOf<BlockedUserItem>().apply { addAll(initialBlocked) }
    }
    var lastUnblocked by remember { mutableStateOf<String?>(null) }

    Column(
        modifier = Modifier
            .fillMaxSize()
            .background(x2f.ground)
            .verticalScroll(rememberScrollState())
            .padding(horizontal = 16.dp, vertical = 14.dp),
        verticalArrangement = Arrangement.spacedBy(14.dp),
    ) {
        X2fScreenHeader(
            title = "Blocked users",
            subtitle = "Blocked traders cannot open trades with you",
            onBack = onBack,
            badge = "${blockedUsers.size}",
            badgeColor = if (blockedUsers.isEmpty()) x2f.good else x2f.danger,
        )

        if (lastUnblocked != null) {
            X2fNoticeBanner(
                title = "User unblocked",
                body = "$lastUnblocked has been removed from your blocked users list.",
                accent = x2f.good,
            )
        }

        if (blockedUsers.isEmpty()) {
            X2fCard {
                Column(
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(vertical = 18.dp),
                    horizontalAlignment = Alignment.CenterHorizontally,
                    verticalArrangement = Arrangement.spacedBy(8.dp),
                ) {
                    Box(
                        modifier = Modifier
                            .size(44.dp)
                            .clip(CircleShape)
                            .background(x2f.good.copy(alpha = 0.16f)),
                        contentAlignment = Alignment.Center,
                    ) {
                        Icon(
                            imageVector = Icons.Filled.Check,
                            contentDescription = "Clear",
                            tint = x2f.good,
                        )
                    }
                    Text(
                        text = "No blocked users",
                        color = x2f.ink,
                        fontWeight = FontWeight.Bold,
                        fontSize = 16.sp,
                    )
                    Text(
                        text = "You have not blocked any traders. You can block a counterparty from any offer or trade room.",
                        color = x2f.inkMuted,
                        fontSize = 13.sp,
                        lineHeight = 19.sp,
                    )
                    Spacer(Modifier.height(6.dp))
                    X2fSecondaryButton(
                        text = "Restore demo blocked list",
                        onClick = {
                            blockedUsers.clear()
                            blockedUsers.addAll(initialBlocked)
                            lastUnblocked = null
                        },
                        accent = x2f.escrow,
                    )
                }
            }
        } else {
            blockedUsers.forEach { user ->
                X2fCard {
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.SpaceBetween,
                    ) {
                        Row(
                            verticalAlignment = Alignment.CenterVertically,
                            modifier = Modifier.weight(1f),
                        ) {
                            X2fAvatar(initials = user.initials, accent = x2f.danger)
                            Spacer(Modifier.width(12.dp))
                            Column(modifier = Modifier.weight(1f)) {
                                Text(
                                    text = user.username,
                                    color = x2f.ink,
                                    fontFamily = FontFamily.Monospace,
                                    fontWeight = FontWeight.Bold,
                                    fontSize = 14.sp,
                                    maxLines = 1,
                                    overflow = TextOverflow.Ellipsis,
                                )
                                Text(
                                    text = user.blockedOn,
                                    color = x2f.inkMuted,
                                    fontSize = 12.sp,
                                )
                            }
                        }
                        Spacer(Modifier.width(8.dp))
                        Surface(
                            shape = RoundedCornerShape(8.dp),
                            color = x2f.surfaceRaised,
                            border = BorderStroke(1.dp, x2f.line.copy(alpha = 0.45f)),
                            modifier = Modifier.clickable {
                                blockedUsers.remove(user)
                                lastUnblocked = user.username
                            },
                        ) {
                            Text(
                                text = "Unblock",
                                color = x2f.ink,
                                fontWeight = FontWeight.SemiBold,
                                fontSize = 12.sp,
                                modifier = Modifier.padding(horizontal = 12.dp, vertical = 7.dp),
                            )
                        }
                    }
                    Spacer(Modifier.height(10.dp))
                    Text(
                        text = user.reason,
                        color = x2f.inkMuted,
                        fontSize = 13.sp,
                        lineHeight = 18.sp,
                    )
                }
            }
        }

        Spacer(Modifier.height(12.dp))
    }
}

// ---------------------------------------------------------------------------
// 4. NewsScreen
// ---------------------------------------------------------------------------

private data class NewsAnnouncement(
    val id: String,
    val title: String,
    val date: String,
    val summary: String,
    val pgpFingerprint: String,
)

@Composable
fun NewsScreen(
    onBack: () -> Unit,
) {
    val x2f = LocalX2fColors.current
    val announcements = remember {
        listOf(
            NewsAnnouncement(
                id = "rel-01122",
                title = "Monero 0.11.22 multisig upgrade",
                date = "Dec 01, 2026",
                summary = "All 2-of-3 escrow coordinators now run Monero 0.11.22 with faster partial-signature handshakes, stricter fee bounds, and zero downtime during key exchange.",
                pgpFingerprint = "9F4C 82A1 77D0 3E1B 54AA  1109 C82E 6B40 F203 E31D",
            ),
            NewsAnnouncement(
                id = "rel-stmt",
                title = "2-of-3 settled statement verification",
                date = "Nov 24, 2026",
                summary = "Every completed or refunded escrow now bundles a signed settlement statement with verifiable tx-key proof so either party can independently audit payout delivery.",
                pgpFingerprint = "9F4C 82A1 77D0 3E1B 54AA  1109 C82E 6B40 F203 E31D",
            ),
            NewsAnnouncement(
                id = "rel-android",
                title = "Android Compose preview",
                date = "Nov 15, 2026",
                summary = "Native Jetpack Compose preview ships with 1:1 Night/Day design tokens, hold-to-release escrow controls, and mobile moderator dispute tooling.",
                pgpFingerprint = "9F4C 82A1 77D0 3E1B 54AA  1109 C82E 6B40 F203 E31D",
            ),
        )
    }
    var inspectedId by remember { mutableStateOf<String?>(null) }

    Column(
        modifier = Modifier
            .fillMaxSize()
            .background(x2f.ground)
            .verticalScroll(rememberScrollState())
            .padding(horizontal = 16.dp, vertical = 14.dp),
        verticalArrangement = Arrangement.spacedBy(14.dp),
    ) {
        X2fScreenHeader(
            title = "News & Releases",
            subtitle = "Signed platform announcements",
            onBack = onBack,
            badge = "PGP Verified",
            badgeColor = x2f.good,
        )

        announcements.forEach { item ->
            val inspected = inspectedId == item.id
            X2fCard {
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.SpaceBetween,
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    X2fBadgePill(text = item.date, accent = x2f.escrow)
                    X2fBadgePill(text = "Verified sig", accent = x2f.good)
                }

                Spacer(Modifier.height(10.dp))

                Text(
                    text = item.title,
                    color = x2f.ink,
                    fontWeight = FontWeight.Bold,
                    fontSize = 16.sp,
                    lineHeight = 22.sp,
                )
                Spacer(Modifier.height(6.dp))
                Text(
                    text = item.summary,
                    color = x2f.inkMuted,
                    fontSize = 13.sp,
                    lineHeight = 19.sp,
                )

                Spacer(Modifier.height(10.dp))
                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .clip(RoundedCornerShape(8.dp))
                        .clickable {
                            inspectedId = if (inspected) null else item.id
                        }
                        .padding(vertical = 4.dp),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.SpaceBetween,
                ) {
                    Row(
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(6.dp),
                    ) {
                        Icon(
                            imageVector = Icons.Filled.Lock,
                            contentDescription = "PGP signature",
                            tint = x2f.good,
                            modifier = Modifier.size(15.dp),
                        )
                        Text(
                            text = if (inspected) "Hide PGP fingerprint" else "Inspect PGP signature",
                            color = x2f.good,
                            fontWeight = FontWeight.SemiBold,
                            fontSize = 12.sp,
                        )
                    }
                    Icon(
                        imageVector = if (inspected) Icons.Filled.KeyboardArrowUp else Icons.Filled.KeyboardArrowDown,
                        contentDescription = null,
                        tint = x2f.inkMuted,
                        modifier = Modifier.size(18.dp),
                    )
                }

                if (inspected) {
                    Spacer(Modifier.height(6.dp))
                    Surface(
                        shape = RoundedCornerShape(8.dp),
                        color = x2f.surfaceRaised,
                        modifier = Modifier.fillMaxWidth(),
                    ) {
                        Text(
                            text = "PGP FPR: ${item.pgpFingerprint}",
                            color = x2f.ink,
                            fontFamily = FontFamily.Monospace,
                            fontSize = 11.sp,
                            lineHeight = 16.sp,
                            modifier = Modifier.padding(10.dp),
                        )
                    }
                }
            }
        }

        Spacer(Modifier.height(12.dp))
    }
}

// ---------------------------------------------------------------------------
// 5. SupportScreen
// ---------------------------------------------------------------------------

private data class FaqItem(
    val id: String,
    val question: String,
    val answer: String,
)

@Composable
fun SupportScreen(
    onBack: () -> Unit,
) {
    val x2f = LocalX2fColors.current
    val faqs = remember {
        listOf(
            FaqItem(
                id = "fees",
                question = "Escrow fees",
                answer = "X2F charges a flat 0.5% escrow fee paid by the offer maker when a trade settles. Takers pay zero platform fee, and standard Monero network fees are previewed before signing.",
            ),
            FaqItem(
                id = "confs",
                question = "10 confirmations",
                answer = "Monero outputs require 10 network confirmations (~20 minutes) before they unlock on-chain. Escrow release or refund transactions can be signed as soon as the 10th block confirms.",
            ),
            FaqItem(
                id = "disputes",
                question = "Disputes & appeals",
                answer = "Either party can open a dispute once escrow is funded. An arbitrator joins the 2-of-3 room to inspect receipts and co-sign the payout. Round-2 appeals are assigned to a different senior moderator.",
            ),
        )
    }
    var expandedFaqId by remember { mutableStateOf<String?>("fees") }
    var ticketSubject by remember { mutableStateOf("") }
    var ticketBody by remember { mutableStateOf("") }
    var submittedTicketId by remember { mutableStateOf<String?>(null) }

    Column(
        modifier = Modifier
            .fillMaxSize()
            .background(x2f.ground)
            .verticalScroll(rememberScrollState())
            .padding(horizontal = 16.dp, vertical = 14.dp),
        verticalArrangement = Arrangement.spacedBy(14.dp),
    ) {
        X2fScreenHeader(
            title = "Support & Help",
            subtitle = "FAQ disclosures & support tickets",
            onBack = onBack,
        )

        // Expandable FAQ cards
        Text(
            text = "Frequently Asked Questions",
            color = x2f.inkMuted,
            fontWeight = FontWeight.SemiBold,
            fontSize = 12.sp,
        )

        faqs.forEach { faq ->
            val expanded = expandedFaqId == faq.id
            X2fCard(
                onClick = {
                    expandedFaqId = if (expanded) null else faq.id
                },
            ) {
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.SpaceBetween,
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    Text(
                        text = faq.question,
                        color = x2f.ink,
                        fontWeight = FontWeight.Bold,
                        fontSize = 15.sp,
                        modifier = Modifier.weight(1f),
                    )
                    Icon(
                        imageVector = if (expanded) Icons.Filled.KeyboardArrowUp else Icons.Filled.KeyboardArrowDown,
                        contentDescription = if (expanded) "Collapse" else "Expand",
                        tint = x2f.inkMuted,
                    )
                }
                if (expanded) {
                    Spacer(Modifier.height(8.dp))
                    Text(
                        text = faq.answer,
                        color = x2f.inkMuted,
                        fontSize = 13.sp,
                        lineHeight = 19.sp,
                    )
                }
            }
        }

        // Support Ticket Composer
        X2fCard {
            Text(
                text = "Open a Support Ticket",
                color = x2f.ink,
                fontWeight = FontWeight.Bold,
                fontSize = 16.sp,
            )
            Spacer(Modifier.height(4.dp))
            Text(
                text = "Include a trade code (e.g. X2F-7K9M-2Q) for faster triage.",
                color = x2f.inkMuted,
                fontSize = 12.sp,
            )

            Spacer(Modifier.height(12.dp))

            if (submittedTicketId != null) {
                X2fNoticeBanner(
                    title = "Ticket $submittedTicketId sent",
                    body = "Support staff have received your message. Typical first response is under 45 minutes.",
                    accent = x2f.good,
                )
                Spacer(Modifier.height(12.dp))
                X2fSecondaryButton(
                    text = "Send another ticket",
                    onClick = {
                        submittedTicketId = null
                        ticketSubject = ""
                        ticketBody = ""
                    },
                    accent = x2f.escrow,
                )
            } else {
                val fieldColors = OutlinedTextFieldDefaults.colors(
                    focusedBorderColor = x2f.monero,
                    unfocusedBorderColor = x2f.line.copy(alpha = 0.45f),
                    focusedTextColor = x2f.ink,
                    unfocusedTextColor = x2f.ink,
                    focusedLabelColor = x2f.moneroInk,
                    unfocusedLabelColor = x2f.inkMuted,
                    cursorColor = x2f.monero,
                    focusedContainerColor = x2f.surfaceRaised,
                    unfocusedContainerColor = x2f.surfaceRaised,
                )

                OutlinedTextField(
                    value = ticketSubject,
                    onValueChange = { ticketSubject = it },
                    label = { Text("Subject") },
                    placeholder = { Text("e.g. Question about confirmation delay", color = x2f.inkMuted) },
                    singleLine = true,
                    colors = fieldColors,
                    shape = RoundedCornerShape(10.dp),
                    modifier = Modifier.fillMaxWidth(),
                )

                Spacer(Modifier.height(10.dp))

                OutlinedTextField(
                    value = ticketBody,
                    onValueChange = { ticketBody = it },
                    label = { Text("Message") },
                    placeholder = { Text("Describe the issue clearly...", color = x2f.inkMuted) },
                    minLines = 3,
                    maxLines = 5,
                    colors = fieldColors,
                    shape = RoundedCornerShape(10.dp),
                    modifier = Modifier.fillMaxWidth(),
                )

                Spacer(Modifier.height(14.dp))

                X2fPrimaryButton(
                    text = "Send ticket",
                    enabled = ticketSubject.isNotBlank() && ticketBody.isNotBlank(),
                    onClick = {
                        submittedTicketId = "#SUP-4821"
                    },
                )
            }
        }

        Spacer(Modifier.height(12.dp))
    }
}

// ---------------------------------------------------------------------------
// 6. StaffOverviewScreen
// ---------------------------------------------------------------------------

@Composable
fun StaffOverviewScreen(
    onOpenQueue: () -> Unit,
    onSwitchToTrader: () -> Unit,
) {
    val x2f = LocalX2fColors.current
    var clockedIn by remember { mutableStateOf(true) }

    Column(
        modifier = Modifier
            .fillMaxSize()
            .background(x2f.ground)
            .verticalScroll(rememberScrollState())
            .padding(horizontal = 16.dp, vertical = 14.dp),
        verticalArrangement = Arrangement.spacedBy(14.dp),
    ) {
        X2fScreenHeader(
            title = "Staff Overview",
            subtitle = "Moderation desk & shift status",
            badge = if (clockedIn) "shift.clocked-in" else "shift.off-duty",
            badgeColor = if (clockedIn) x2f.good else x2f.inkMuted,
        )

        // Shift Clock-In card
        X2fCard(
            borderColor = if (clockedIn) x2f.good.copy(alpha = 0.45f) else x2f.line.copy(alpha = 0.3f),
        ) {
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Column(modifier = Modifier.weight(1f)) {
                    Row(
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(8.dp),
                    ) {
                        Text(
                            text = "Shift Clock-In",
                            color = x2f.ink,
                            fontWeight = FontWeight.Bold,
                            fontSize = 15.sp,
                        )
                        X2fBadgePill(
                            text = if (clockedIn) "shift.clocked-in" else "shift.off-duty",
                            accent = if (clockedIn) x2f.good else null,
                        )
                    }
                    Spacer(Modifier.height(4.dp))
                    Text(
                        text = if (clockedIn) {
                            "Receiving dispute assignments · 2-of-3 signing key ready"
                        } else {
                            "Paused — new disputes will route to active moderators"
                        },
                        color = x2f.inkMuted,
                        fontSize = 12.sp,
                        lineHeight = 17.sp,
                    )
                }
                Spacer(Modifier.width(8.dp))
                Switch(
                    checked = clockedIn,
                    onCheckedChange = { clockedIn = it },
                    colors = SwitchDefaults.colors(
                        checkedThumbColor = x2f.onMonero,
                        checkedTrackColor = x2f.good,
                        uncheckedThumbColor = x2f.inkMuted,
                        uncheckedTrackColor = x2f.surfaceRaised,
                        uncheckedBorderColor = x2f.line.copy(alpha = 0.5f),
                    ),
                )
            }
        }

        // 4 Metric Tiles (2 x 2)
        Row(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.spacedBy(12.dp),
        ) {
            StaffMetricTile(
                label = "Open disputes",
                value = "3",
                detail = "1 High · 1 Appeal",
                accent = x2f.caution,
                modifier = Modifier.weight(1f),
            )
            StaffMetricTile(
                label = "Avg resolution",
                value = "38m",
                detail = "Target < 60m",
                accent = x2f.escrow,
                modifier = Modifier.weight(1f),
            )
        }

        Row(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.spacedBy(12.dp),
        ) {
            StaffMetricTile(
                label = "Price feed health",
                value = "OK",
                detail = "3/3 sources fresh",
                accent = x2f.good,
                modifier = Modifier.weight(1f),
            )
            StaffMetricTile(
                label = "Active liens",
                value = "12",
                detail = "2.8400 XMR open",
                accent = x2f.mod,
                modifier = Modifier.weight(1f),
            )
        }

        X2fPrimaryButton(
            text = "Open Mod Queue",
            onClick = onOpenQueue,
        )

        X2fSecondaryButton(
            text = "Return to Trader Mode",
            onClick = onSwitchToTrader,
            accent = x2f.inkMuted,
        )

        Spacer(Modifier.height(12.dp))
    }
}

@Composable
private fun StaffMetricTile(
    label: String,
    value: String,
    detail: String,
    accent: Color,
    modifier: Modifier = Modifier,
) {
    val x2f = LocalX2fColors.current
    X2fCard(
        modifier = modifier,
        borderColor = accent.copy(alpha = 0.35f),
    ) {
        Text(
            text = label,
            color = x2f.inkMuted,
            fontSize = 12.sp,
            fontWeight = FontWeight.SemiBold,
        )
        Spacer(Modifier.height(6.dp))
        Text(
            text = value,
            color = accent,
            fontFamily = FontFamily.Monospace,
            fontWeight = FontWeight.Bold,
            fontSize = 24.sp,
        )
        Spacer(Modifier.height(4.dp))
        Text(
            text = detail,
            color = x2f.inkMuted,
            fontSize = 11.sp,
            maxLines = 1,
            overflow = TextOverflow.Ellipsis,
        )
    }
}

// ---------------------------------------------------------------------------
// 7. ModQueueScreen
// ---------------------------------------------------------------------------

@Composable
fun ModQueueScreen(
    cases: List<DemoModCase>,
    onOpenCase: (DemoModCase) -> Unit,
    onBack: () -> Unit,
) {
    val x2f = LocalX2fColors.current
    val filters = listOf("All", "High", "Appeal")
    var selectedFilter by remember { mutableStateOf("All") }

    val filtered = remember(cases, selectedFilter) {
        when (selectedFilter) {
            "High" -> cases.filter { it.priority.equals("High", ignoreCase = true) }
            "Appeal" -> cases.filter { it.priority.equals("Appeal", ignoreCase = true) || it.round > 1 }
            else -> cases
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
            title = "Mod Queue",
            subtitle = "Disputed 2-of-3 escrows awaiting ruling",
            onBack = onBack,
            badge = "${filtered.size} cases",
            badgeColor = x2f.mod,
        )

        // Filter chips
        Row(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.spacedBy(8.dp),
        ) {
            filters.forEach { filter ->
                val selected = selectedFilter == filter
                Surface(
                    shape = RoundedCornerShape(999.dp),
                    color = if (selected) x2f.mod.copy(alpha = 0.2f) else x2f.surface,
                    border = BorderStroke(
                        1.dp,
                        if (selected) x2f.mod else x2f.line.copy(alpha = 0.35f),
                    ),
                    modifier = Modifier.clickable { selectedFilter = filter },
                ) {
                    Text(
                        text = filter,
                        color = if (selected) x2f.mod else x2f.inkMuted,
                        fontWeight = FontWeight.SemiBold,
                        fontSize = 13.sp,
                        modifier = Modifier.padding(horizontal = 14.dp, vertical = 7.dp),
                    )
                }
            }
        }

        if (filtered.isEmpty()) {
            X2fCard {
                Text(
                    text = "No cases match \"$selectedFilter\".",
                    color = x2f.inkMuted,
                    fontSize = 14.sp,
                )
            }
        } else {
            filtered.forEach { item ->
                val priorityAccent = when {
                    item.priority.equals("High", ignoreCase = true) -> x2f.danger
                    item.priority.equals("Appeal", ignoreCase = true) -> x2f.mod
                    else -> x2f.escrow
                }

                X2fCard(
                    borderColor = priorityAccent.copy(alpha = 0.4f),
                    onClick = { onOpenCase(item) },
                ) {
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.SpaceBetween,
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        Text(
                            text = item.code,
                            color = x2f.ink,
                            fontFamily = FontFamily.Monospace,
                            fontWeight = FontWeight.Bold,
                            fontSize = 15.sp,
                        )
                        Row(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                            X2fBadgePill(text = item.priority, accent = priorityAccent)
                            X2fBadgePill(text = "Round ${item.round}", accent = x2f.mod)
                        }
                    }

                    Spacer(Modifier.height(8.dp))

                    Text(
                        text = "${item.buyer}  vs  ${item.seller}",
                        color = x2f.ink,
                        fontWeight = FontWeight.SemiBold,
                        fontSize = 13.sp,
                        lineHeight = 18.sp,
                    )

                    Spacer(Modifier.height(6.dp))

                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.SpaceBetween,
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        Text(
                            text = item.amountXmr,
                            color = x2f.moneroInk,
                            fontFamily = FontFamily.Monospace,
                            fontWeight = FontWeight.Bold,
                            fontSize = 14.sp,
                        )
                        Text(
                            text = "Open ${item.age}",
                            color = x2f.inkMuted,
                            fontSize = 12.sp,
                        )
                    }

                    Spacer(Modifier.height(6.dp))

                    Text(
                        text = item.reason,
                        color = x2f.inkMuted,
                        fontSize = 13.sp,
                        lineHeight = 18.sp,
                    )
                }
            }
        }

        Spacer(Modifier.height(12.dp))
    }
}

// ---------------------------------------------------------------------------
// 8. ModCaseScreen
// ---------------------------------------------------------------------------

private data class LimitChoice(
    val id: String,
    val title: String,
    val description: String,
)

@Composable
fun ModCaseScreen(
    caseItem: DemoModCase,
    onBack: () -> Unit,
) {
    val x2f = LocalX2fColors.current
    val limitChoices = remember(caseItem.buyer, caseItem.seller) {
        listOf(
            LimitChoice(
                id = "none",
                title = "No limit recommended",
                description = "Close dispute without restricting either account.",
            ),
            LimitChoice(
                id = "buyer",
                title = "Limit ${caseItem.buyer}",
                description = "Cap daily trade volume and flag next 3 escrows for review.",
            ),
            LimitChoice(
                id = "seller",
                title = "Limit ${caseItem.seller}",
                description = "Pause public offers until payment details are re-verified.",
            ),
            LimitChoice(
                id = "both",
                title = "Escalate both accounts",
                description = "Hold limits pending senior admin review for collusion.",
            ),
        )
    }

    var selectedLimitId by remember(caseItem.code) { mutableStateOf("none") }
    var submittedRuling by remember(caseItem.code) { mutableStateOf<String?>(null) }

    val selectedLimitLabel = limitChoices.firstOrNull { it.id == selectedLimitId }?.title
        ?: "No limit recommended"

    Column(
        modifier = Modifier
            .fillMaxSize()
            .background(x2f.ground)
            .verticalScroll(rememberScrollState())
            .padding(horizontal = 16.dp, vertical = 14.dp),
        verticalArrangement = Arrangement.spacedBy(14.dp),
    ) {
        X2fScreenHeader(
            title = caseItem.code,
            subtitle = "Round ${caseItem.round} · ${caseItem.priority} priority",
            onBack = onBack,
            badge = caseItem.age,
            badgeColor = x2f.mod,
        )

        if (submittedRuling != null) {
            X2fNoticeBanner(
                title = "Ruling recorded: $submittedRuling",
                body = "2-of-3 partial signature staged for ${caseItem.amountXmr}. Limit note: $selectedLimitLabel.",
                accent = x2f.good,
            )
        }

        // Evidence summary card
        X2fCard {
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Text(
                    text = "Evidence Summary",
                    color = x2f.ink,
                    fontWeight = FontWeight.Bold,
                    fontSize = 15.sp,
                )
                X2fBadgePill(text = "2-of-3 Funded", accent = x2f.escrow)
            }

            Spacer(Modifier.height(10.dp))

            X2fFactRow(label = "Escrow amount", value = caseItem.amountXmr, mono = true, valueColor = x2f.moneroInk)
            X2fFactRow(label = "Buyer", value = caseItem.buyer, mono = true)
            X2fFactRow(label = "Seller", value = caseItem.seller, mono = true)
            X2fFactRow(label = "Reason", value = caseItem.reason)
            X2fFactRow(label = "Confirmations", value = "10 / 10 unlocked", valueColor = x2f.good)

            Spacer(Modifier.height(10.dp))
            Surface(
                shape = RoundedCornerShape(10.dp),
                color = x2f.surfaceRaised,
                modifier = Modifier.fillMaxWidth(),
            ) {
                Column(
                    modifier = Modifier.padding(12.dp),
                    verticalArrangement = Arrangement.spacedBy(4.dp),
                ) {
                    Text(
                        text = "Submitted proofs",
                        color = x2f.ink,
                        fontWeight = FontWeight.SemiBold,
                        fontSize = 12.sp,
                    )
                    Text(
                        text = "• Buyer uploaded Interac receipt PDF (timestamp 18:15 UTC)\n• Seller provided bank statement screenshot showing reference mismatch\n• Chat transcript hash verified by coordinator",
                        color = x2f.inkMuted,
                        fontSize = 12.sp,
                        lineHeight = 18.sp,
                    )
                }
            }
        }

        // Recommend Limits card — card-style choice tiles with clean wrapping at 390px
        X2fCard {
            Text(
                text = "Recommend Limits",
                color = x2f.ink,
                fontWeight = FontWeight.Bold,
                fontSize = 15.sp,
            )
            Spacer(Modifier.height(4.dp))
            Text(
                text = "Attach an optional post-ruling restriction recommendation for admin review.",
                color = x2f.inkMuted,
                fontSize = 12.sp,
                lineHeight = 17.sp,
            )
            Spacer(Modifier.height(12.dp))

            Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                limitChoices.forEach { choice ->
                    val selected = selectedLimitId == choice.id
                    Surface(
                        shape = RoundedCornerShape(12.dp),
                        color = if (selected) x2f.mod.copy(alpha = 0.14f) else x2f.surfaceRaised,
                        border = BorderStroke(
                            1.dp,
                            if (selected) x2f.mod else x2f.line.copy(alpha = 0.3f),
                        ),
                        modifier = Modifier
                            .fillMaxWidth()
                            .clickable { selectedLimitId = choice.id },
                    ) {
                        Row(
                            modifier = Modifier
                                .fillMaxWidth()
                                .padding(12.dp),
                            verticalAlignment = Alignment.Top,
                            horizontalArrangement = Arrangement.spacedBy(10.dp),
                        ) {
                            Surface(
                                shape = CircleShape,
                                color = if (selected) x2f.mod else Color.Transparent,
                                border = BorderStroke(
                                    1.5.dp,
                                    if (selected) x2f.mod else x2f.line,
                                ),
                                modifier = Modifier
                                    .padding(top = 2.dp)
                                    .size(18.dp),
                            ) {
                                if (selected) {
                                    Box(contentAlignment = Alignment.Center) {
                                        Box(
                                            modifier = Modifier
                                                .size(7.dp)
                                                .clip(CircleShape)
                                                .background(x2f.surface),
                                        )
                                    }
                                }
                            }
                            Column(modifier = Modifier.weight(1f)) {
                                Text(
                                    text = choice.title,
                                    color = x2f.ink,
                                    fontWeight = FontWeight.SemiBold,
                                    fontSize = 14.sp,
                                    lineHeight = 19.sp,
                                )
                                Spacer(Modifier.height(2.dp))
                                Text(
                                    text = choice.description,
                                    color = x2f.inkMuted,
                                    fontSize = 12.sp,
                                    lineHeight = 17.sp,
                                )
                            }
                        }
                    }
                }
            }
        }

        // Ruling decision buttons
        X2fCard {
            Text(
                text = "Ruling Decision",
                color = x2f.ink,
                fontWeight = FontWeight.Bold,
                fontSize = 15.sp,
            )
            Spacer(Modifier.height(4.dp))
            Text(
                text = "Co-sign the 2-of-3 settlement transaction as arbitrator.",
                color = x2f.inkMuted,
                fontSize = 12.sp,
            )
            Spacer(Modifier.height(12.dp))

            Column(verticalArrangement = Arrangement.spacedBy(10.dp)) {
                X2fPrimaryButton(
                    text = "Rule for Buyer",
                    onClick = { submittedRuling = "Rule for Buyer (${caseItem.buyer})" },
                )
                X2fSecondaryButton(
                    text = "Rule for Seller",
                    onClick = { submittedRuling = "Rule for Seller (${caseItem.seller})" },
                    accent = x2f.escrow,
                )
                X2fSecondaryButton(
                    text = "Split",
                    onClick = { submittedRuling = "Split 50/50" },
                    accent = x2f.caution,
                )
            }
        }

        Spacer(Modifier.height(12.dp))
    }
}
