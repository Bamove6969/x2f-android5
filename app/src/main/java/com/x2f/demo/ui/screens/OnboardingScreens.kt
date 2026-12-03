package com.x2f.demo.ui.screens

import androidx.compose.animation.AnimatedVisibility
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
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
import androidx.compose.material.icons.filled.Check
import androidx.compose.material.icons.filled.KeyboardArrowDown
import androidx.compose.material.icons.filled.KeyboardArrowUp
import androidx.compose.material.icons.filled.Lock
import androidx.compose.material3.Checkbox
import androidx.compose.material3.CheckboxDefaults
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.OutlinedTextFieldDefaults
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalClipboardManager
import androidx.compose.ui.text.AnnotatedString
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.x2f.demo.model.DemoFixtures
import com.x2f.demo.ui.components.X2fAvatar
import com.x2f.demo.ui.components.X2fBadgePill
import com.x2f.demo.ui.components.X2fCard
import com.x2f.demo.ui.components.X2fNoticeBanner
import com.x2f.demo.ui.components.X2fPrimaryButton
import com.x2f.demo.ui.components.X2fScreenHeader
import com.x2f.demo.ui.components.X2fSecondaryButton
import com.x2f.demo.ui.theme.LocalX2fColors
import java.util.Locale
import kotlinx.coroutines.delay

private val DEMO_RECOVERY_WORDS = listOf(
    "cedar",
    "harbor",
    "prism",
    "velvet",
    "granite",
    "ember",
    "compass",
    "lantern",
    "quartz",
    "willow",
    "beacon",
    "summit",
)

private enum class SignupSecurityMethod {
    PASSKEY,
    PGP,
}

@Composable
fun LandingScreen(
    onStartSignup: () -> Unit,
    onSignIn: () -> Unit,
    onBrowseOffers: () -> Unit,
) {
    val x2f = LocalX2fColors.current
    val spotText = String.format(Locale.US, "$%.2f CAD / XMR", DemoFixtures.SPOT_CAD)

    Column(
        modifier = Modifier
            .fillMaxSize()
            .verticalScroll(rememberScrollState())
            .padding(horizontal = 18.dp, vertical = 16.dp),
        verticalArrangement = Arrangement.spacedBy(16.dp),
    ) {
        // Hero logo badge + live CAD spot pill
        Row(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.SpaceBetween,
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Row(
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(10.dp),
            ) {
                Surface(
                    shape = RoundedCornerShape(12.dp),
                    color = x2f.monero,
                    modifier = Modifier.size(44.dp),
                ) {
                    Box(contentAlignment = Alignment.Center) {
                        Text(
                            text = "X2F",
                            color = x2f.onMonero,
                            fontWeight = FontWeight.ExtraBold,
                            fontSize = 15.sp,
                            letterSpacing = (-0.5).sp,
                        )
                    }
                }
                Column {
                    Text(
                        text = "X2F Exchange",
                        color = x2f.ink,
                        fontWeight = FontWeight.Bold,
                        fontSize = 16.sp,
                    )
                    Text(
                        text = "Non-custodial P2P",
                        color = x2f.inkMuted,
                        fontSize = 12.sp,
                    )
                }
            }

            Surface(
                shape = RoundedCornerShape(999.dp),
                color = x2f.surface,
                border = BorderStroke(1.dp, x2f.good.copy(alpha = 0.40f)),
            ) {
                Row(
                    modifier = Modifier.padding(horizontal = 10.dp, vertical = 6.dp),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(6.dp),
                ) {
                    Box(
                        modifier = Modifier
                            .size(7.dp)
                            .clip(CircleShape)
                            .background(x2f.good),
                    )
                    Text(
                        text = spotText,
                        color = x2f.ink,
                        fontFamily = FontFamily.Monospace,
                        fontWeight = FontWeight.SemiBold,
                        fontSize = 11.sp,
                        maxLines = 1,
                    )
                }
            }
        }

        // Bold display headline
        Column(verticalArrangement = Arrangement.spacedBy(10.dp)) {
            Text(
                text = "Peer-to-peer Monero. 2-of-3 multisig escrow.",
                style = MaterialTheme.typography.displaySmall,
                color = x2f.ink,
            )
            Text(
                text = "Trade XMR directly with verified peers using Interac e-Transfer, SEPA, or cash. Funds stay locked in cryptographic multisig until both sides agree.",
                style = MaterialTheme.typography.bodyLarge,
                color = x2f.inkMuted,
            )
        }

        // 3 trust pillars
        X2fCard(borderColor = x2f.escrow.copy(alpha = 0.35f)) {
            Text(
                text = "BUILT FOR SELF-CUSTODY",
                style = MaterialTheme.typography.labelMedium,
                color = x2f.escrow,
            )
            Spacer(Modifier.height(12.dp))
            TrustPillarRow(
                tag = "01",
                accent = x2f.moneroInk,
                title = "No custody",
                description = "Every trade locks XMR in a fresh 2-of-3 multisig wallet. X2F can never move funds alone.",
            )
            HorizontalDivider(
                modifier = Modifier.padding(vertical = 12.dp),
                color = x2f.line.copy(alpha = 0.22f),
            )
            TrustPillarRow(
                tag = "02",
                accent = x2f.good,
                title = "Hardware passkey auth",
                description = "Zero passwords and zero email tracking. Authenticate with a FIDO2 security key or passkey.",
            )
            HorizontalDivider(
                modifier = Modifier.padding(vertical = 12.dp),
                color = x2f.line.copy(alpha = 0.22f),
            )
            TrustPillarRow(
                tag = "03",
                accent = x2f.mod,
                title = "Moderator only in disputes",
                description = "Buyer and seller sign normal releases directly. A neutral moderator steps in only if a dispute is raised.",
            )
        }

        // CTAs
        Column(
            modifier = Modifier.fillMaxWidth(),
            verticalArrangement = Arrangement.spacedBy(10.dp),
            horizontalAlignment = Alignment.CenterHorizontally,
        ) {
            X2fPrimaryButton(
                text = "Create account",
                onClick = onStartSignup,
            )
            X2fSecondaryButton(
                text = "Sign in",
                onClick = onSignIn,
            )
            TextButton(onClick = onBrowseOffers) {
                Text(
                    text = "Browse offers first",
                    color = x2f.escrow,
                    fontWeight = FontWeight.SemiBold,
                    fontSize = 14.sp,
                )
            }
        }
    }
}

@Composable
private fun TrustPillarRow(
    tag: String,
    accent: Color,
    title: String,
    description: String,
) {
    val x2f = LocalX2fColors.current
    Row(
        modifier = Modifier.fillMaxWidth(),
        horizontalArrangement = Arrangement.spacedBy(12.dp),
        verticalAlignment = Alignment.Top,
    ) {
        Box(
            modifier = Modifier
                .size(30.dp)
                .clip(RoundedCornerShape(8.dp))
                .background(accent.copy(alpha = 0.16f)),
            contentAlignment = Alignment.Center,
        ) {
            Text(
                text = tag,
                color = accent,
                fontFamily = FontFamily.Monospace,
                fontWeight = FontWeight.Bold,
                fontSize = 12.sp,
            )
        }
        Column(modifier = Modifier.weight(1f)) {
            Text(
                text = title,
                color = x2f.ink,
                fontWeight = FontWeight.Bold,
                fontSize = 15.sp,
            )
            Spacer(Modifier.height(2.dp))
            Text(
                text = description,
                color = x2f.inkMuted,
                fontSize = 13.sp,
                lineHeight = 19.sp,
            )
        }
    }
}

@Composable
fun SetupWelcomeScreen(
    onContinue: () -> Unit,
    onBack: () -> Unit,
) {
    val x2f = LocalX2fColors.current
    val steps = remember {
        listOf(
            Triple("1", "Display name", "Pick a public handle shown on offers and in trade rooms."),
            Triple("2", "Security key", "Pair a hardware passkey or PGP key — no password required."),
            Triple("3", "Recovery code", "Write down 12 offline words in case your device is lost."),
            Triple("4", "Payout wallet", "Add your Monero address so released escrow goes straight to you."),
        )
    }

    Column(
        modifier = Modifier
            .fillMaxSize()
            .verticalScroll(rememberScrollState())
            .padding(horizontal = 18.dp, vertical = 16.dp),
        verticalArrangement = Arrangement.spacedBy(16.dp),
    ) {
        X2fScreenHeader(
            title = "Set up your account",
            subtitle = "4 quick steps — takes about 2 minutes",
            onBack = onBack,
            badge = "No email",
            badgeColor = x2f.escrow,
        )

        X2fCard {
            Text(
                text = "ONBOARDING CHECKLIST",
                style = MaterialTheme.typography.labelMedium,
                color = x2f.inkMuted,
            )
            Spacer(Modifier.height(14.dp))
            steps.forEachIndexed { index, (number, title, description) ->
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.spacedBy(12.dp),
                    verticalAlignment = Alignment.Top,
                ) {
                    Box(
                        modifier = Modifier
                            .size(32.dp)
                            .clip(CircleShape)
                            .background(
                                if (index == 0) x2f.monero else x2f.surfaceRaised
                            )
                            .border(
                                width = 1.dp,
                                color = if (index == 0) x2f.monero else x2f.line.copy(alpha = 0.45f),
                                shape = CircleShape,
                            ),
                        contentAlignment = Alignment.Center,
                    ) {
                        Text(
                            text = number,
                            color = if (index == 0) x2f.onMonero else x2f.ink,
                            fontWeight = FontWeight.Bold,
                            fontSize = 14.sp,
                        )
                    }
                    Column(modifier = Modifier.weight(1f)) {
                        Text(
                            text = title,
                            color = x2f.ink,
                            fontWeight = FontWeight.Bold,
                            fontSize = 15.sp,
                        )
                        Spacer(Modifier.height(2.dp))
                        Text(
                            text = description,
                            color = x2f.inkMuted,
                            fontSize = 13.sp,
                            lineHeight = 19.sp,
                        )
                    }
                }
                if (index < steps.lastIndex) {
                    HorizontalDivider(
                        modifier = Modifier.padding(vertical = 12.dp),
                        color = x2f.line.copy(alpha = 0.22f),
                    )
                }
            }
        }

        X2fNoticeBanner(
            title = "Private by design",
            body = "X2F never asks for your phone number, email, or government ID. Your cryptographic keys are your identity.",
            accent = x2f.good,
        )

        X2fPrimaryButton(
            text = "Get started",
            onClick = onContinue,
        )
    }
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
fun SetupUsernameScreen(
    onNext: (String) -> Unit,
    onBack: () -> Unit,
) {
    val x2f = LocalX2fColors.current
    var username by remember { mutableStateOf("aurora_xmr") }

    val trimmed = username.trim()
    val validChars = remember(trimmed) { trimmed.matches(Regex("^[a-zA-Z0-9_]+$")) }
    val isTaken = trimmed.equals("northstar_xmr", ignoreCase = true) ||
        trimmed.equals("admin", ignoreCase = true)

    val (statusLabel, statusColor, isAvailable) = when {
        trimmed.length < 3 -> Triple("Too short", x2f.caution, false)
        !validChars -> Triple("Use letters, numbers, or _", x2f.danger, false)
        isTaken -> Triple("Already taken", x2f.danger, false)
        else -> Triple("Available", x2f.good, true)
    }

    val initials = remember(trimmed) {
        val parts = trimmed.split("_").filter { it.isNotEmpty() }
        when {
            parts.size >= 2 -> "${parts[0].first()}${parts[1].first()}".uppercase(Locale.US)
            trimmed.length >= 2 -> trimmed.take(2).uppercase(Locale.US)
            trimmed.length == 1 -> trimmed.uppercase(Locale.US)
            else -> "X2"
        }
    }

    val showcaseBadges = listOf(
        "Trusted" to x2f.good,
        "Security key verified" to x2f.escrow,
        "Veteran · 3 years" to x2f.moneroInk,
        "Fast" to x2f.caution,
        "Clean record" to x2f.good,
        "PGP verified" to x2f.mod,
    )

    Column(
        modifier = Modifier
            .fillMaxSize()
            .verticalScroll(rememberScrollState())
            .padding(horizontal = 18.dp, vertical = 16.dp),
        verticalArrangement = Arrangement.spacedBy(16.dp),
    ) {
        X2fScreenHeader(
            title = "Display name",
            subtitle = "How counterparties recognize you across X2F",
            onBack = onBack,
            badge = "Step 1 of 4",
            badgeColor = x2f.moneroInk,
        )

        X2fCard {
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Text(
                    text = "Public handle",
                    color = x2f.ink,
                    fontWeight = FontWeight.SemiBold,
                    fontSize = 14.sp,
                )
                X2fBadgePill(text = statusLabel, accent = statusColor)
            }
            Spacer(Modifier.height(10.dp))
            OutlinedTextField(
                value = username,
                onValueChange = { if (it.length <= 24) username = it },
                singleLine = true,
                label = { Text("Username") },
                prefix = {
                    Text(
                        text = "@",
                        color = x2f.inkMuted,
                        fontFamily = FontFamily.Monospace,
                    )
                },
                supportingText = {
                    Text(
                        text = "3–24 characters. Letters, numbers, and underscores.",
                        color = x2f.inkMuted,
                        fontSize = 12.sp,
                    )
                },
                textStyle = TextStyle(
                    fontFamily = FontFamily.Monospace,
                    fontWeight = FontWeight.SemiBold,
                    fontSize = 16.sp,
                    color = x2f.ink,
                ),
                colors = OutlinedTextFieldDefaults.colors(
                    focusedBorderColor = statusColor,
                    unfocusedBorderColor = x2f.line.copy(alpha = 0.5f),
                    focusedLabelColor = statusColor,
                    unfocusedLabelColor = x2f.inkMuted,
                    cursorColor = x2f.monero,
                    focusedContainerColor = x2f.surfaceRaised.copy(alpha = 0.45f),
                    unfocusedContainerColor = x2f.surfaceRaised.copy(alpha = 0.25f),
                ),
                shape = RoundedCornerShape(12.dp),
                modifier = Modifier.fillMaxWidth(),
            )
        }

        // DisplayName badge showcase
        X2fCard(borderColor = x2f.escrow.copy(alpha = 0.35f)) {
            Text(
                text = "DISPLAY NAME & BADGE SHOWCASE",
                style = MaterialTheme.typography.labelMedium,
                color = x2f.escrow,
            )
            Spacer(Modifier.height(12.dp))
            Row(
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(12.dp),
            ) {
                X2fAvatar(initials = initials, accent = x2f.moneroInk)
                Column {
                    Text(
                        text = if (trimmed.isNotEmpty()) "@$trimmed" else "@your_handle",
                        color = x2f.ink,
                        fontWeight = FontWeight.Bold,
                        fontSize = 16.sp,
                        fontFamily = FontFamily.Monospace,
                    )
                    Text(
                        text = "Badges you can earn as you trade & verify keys",
                        color = x2f.inkMuted,
                        fontSize = 12.sp,
                    )
                }
            }
            Spacer(Modifier.height(12.dp))
            FlowRow(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.spacedBy(8.dp),
                verticalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                showcaseBadges.forEach { (label, accent) ->
                    X2fBadgePill(text = label, accent = accent)
                }
            }
        }

        X2fPrimaryButton(
            text = "Continue",
            enabled = isAvailable,
            onClick = { onNext(trimmed) },
        )
    }
}

@Composable
fun SignupSecurityScreen(
    onNext: () -> Unit,
    onBack: () -> Unit,
) {
    val x2f = LocalX2fColors.current
    var selected by remember { mutableStateOf(SignupSecurityMethod.PASSKEY) }

    Column(
        modifier = Modifier
            .fillMaxSize()
            .verticalScroll(rememberScrollState())
            .padding(horizontal = 18.dp, vertical = 16.dp),
        verticalArrangement = Arrangement.spacedBy(16.dp),
    ) {
        X2fScreenHeader(
            title = "Security method",
            subtitle = "Choose how you will prove ownership of your account",
            onBack = onBack,
            badge = "Step 2 of 4",
            badgeColor = x2f.moneroInk,
        )

        SecurityChoiceCard(
            title = "Hardware Security Key / Passkey",
            badgeText = "Recommended",
            badgeAccent = x2f.good,
            description = "Use a YubiKey, Titan key, or your phone's built-in passkey. Phishing-resistant FIDO2 authentication with one tap.",
            highlights = listOf(
                "Bound to X2F's origin — immune to fake login sites",
                "Instant biometric or hardware tap confirmation",
            ),
            selected = selected == SignupSecurityMethod.PASSKEY,
            onClick = { selected = SignupSecurityMethod.PASSKEY },
        )

        SecurityChoiceCard(
            title = "PGP Key",
            badgeText = "Advanced",
            badgeAccent = x2f.mod,
            description = "Authenticate by signing login challenges with your own OpenPGP keypair. Ideal for air-gapped or desktop workflows.",
            highlights = listOf(
                "Verifies your PGP fingerprint on your trader profile",
                "Works offline with GnuPG or hardware OpenPGP cards",
            ),
            selected = selected == SignupSecurityMethod.PGP,
            onClick = { selected = SignupSecurityMethod.PGP },
        )

        X2fNoticeBanner(
            title = "Why X2F never uses passwords",
            body = "Passwords get phished, reused, and leaked in credential dumps. Cryptographic keys keep account access and escrow approvals strictly on hardware you control.",
            accent = x2f.escrow,
        )

        X2fPrimaryButton(
            text = "Continue",
            onClick = onNext,
        )
    }
}

@Composable
private fun SecurityChoiceCard(
    title: String,
    badgeText: String,
    badgeAccent: Color,
    description: String,
    highlights: List<String>,
    selected: Boolean,
    onClick: () -> Unit,
) {
    val x2f = LocalX2fColors.current
    X2fCard(
        borderColor = if (selected) x2f.monero else x2f.line.copy(alpha = 0.28f),
        backgroundColor = if (selected) x2f.surfaceRaised.copy(alpha = 0.7f) else x2f.surface,
        onClick = onClick,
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
                Box(
                    modifier = Modifier
                        .size(22.dp)
                        .clip(CircleShape)
                        .background(if (selected) x2f.monero else Color.Transparent)
                        .border(
                            width = 2.dp,
                            color = if (selected) x2f.monero else x2f.line,
                            shape = CircleShape,
                        ),
                    contentAlignment = Alignment.Center,
                ) {
                    if (selected) {
                        Icon(
                            imageVector = Icons.Filled.Check,
                            contentDescription = "Selected",
                            tint = x2f.onMonero,
                            modifier = Modifier.size(14.dp),
                        )
                    }
                }
                Text(
                    text = title,
                    color = x2f.ink,
                    fontWeight = FontWeight.Bold,
                    fontSize = 15.sp,
                )
            }
            Spacer(Modifier.width(8.dp))
            X2fBadgePill(text = badgeText, accent = badgeAccent)
        }

        Spacer(Modifier.height(10.dp))
        Text(
            text = description,
            color = x2f.inkMuted,
            fontSize = 13.sp,
            lineHeight = 19.sp,
        )

        Spacer(Modifier.height(10.dp))
        highlights.forEach { bullet ->
            Row(
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(8.dp),
                modifier = Modifier.padding(vertical = 2.dp),
            ) {
                Box(
                    modifier = Modifier
                        .size(5.dp)
                        .clip(CircleShape)
                        .background(if (selected) x2f.monero else x2f.inkMuted),
                )
                Text(
                    text = bullet,
                    color = x2f.ink,
                    fontSize = 12.sp,
                )
            }
        }
    }
}

@Composable
fun RecoveryCodeScreen(
    onDone: () -> Unit,
    onBack: () -> Unit,
) {
    val x2f = LocalX2fColors.current
    val clipboard = LocalClipboardManager.current
    var copied by remember { mutableStateOf(false) }
    var confirmedOffline by remember { mutableStateOf(false) }

    LaunchedEffect(copied) {
        if (copied) {
            delay(2400L)
            copied = false
        }
    }

    Column(
        modifier = Modifier
            .fillMaxSize()
            .verticalScroll(rememberScrollState())
            .padding(horizontal = 18.dp, vertical = 16.dp),
        verticalArrangement = Arrangement.spacedBy(16.dp),
    ) {
        X2fScreenHeader(
            title = "Recovery code",
            subtitle = "Write these 12 words down offline to restore access if your key is lost",
            onBack = onBack,
            badge = "Step 3 of 4",
            badgeColor = x2f.caution,
        )

        X2fCard(borderColor = x2f.caution.copy(alpha = 0.40f)) {
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Text(
                    text = "12-WORD RECOVERY PHRASE",
                    style = MaterialTheme.typography.labelMedium,
                    color = x2f.caution,
                )
                X2fBadgePill(
                    text = if (copied) "Copied to clipboard" else "Copy code",
                    accent = if (copied) x2f.good else x2f.escrow,
                    modifier = Modifier.clickable {
                        clipboard.setText(AnnotatedString(DEMO_RECOVERY_WORDS.joinToString(" ")))
                        copied = true
                    },
                )
            }

            Spacer(Modifier.height(14.dp))

            // 2 columns x 6 rows monospace numbered pills
            Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                for (rowIdx in 0 until 6) {
                    val leftIdx = rowIdx
                    val rightIdx = rowIdx + 6
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.spacedBy(8.dp),
                    ) {
                        RecoveryWordPill(
                            index = leftIdx + 1,
                            word = DEMO_RECOVERY_WORDS[leftIdx],
                            modifier = Modifier.weight(1f),
                        )
                        RecoveryWordPill(
                            index = rightIdx + 1,
                            word = DEMO_RECOVERY_WORDS[rightIdx],
                            modifier = Modifier.weight(1f),
                        )
                    }
                }
            }
        }

        X2fNoticeBanner(
            title = "Never share or screenshot",
            body = "X2F staff will never ask for your recovery code. Anyone with these 12 words can re-enroll a new security key on your account.",
            accent = x2f.caution,
        )

        Surface(
            shape = RoundedCornerShape(12.dp),
            color = x2f.surface,
            border = BorderStroke(
                width = 1.dp,
                color = if (confirmedOffline) x2f.good.copy(alpha = 0.55f) else x2f.line.copy(alpha = 0.30f),
            ),
            modifier = Modifier
                .fillMaxWidth()
                .clickable { confirmedOffline = !confirmedOffline },
        ) {
            Row(
                modifier = Modifier.padding(horizontal = 10.dp, vertical = 10.dp),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Checkbox(
                    checked = confirmedOffline,
                    onCheckedChange = { confirmedOffline = it },
                    colors = CheckboxDefaults.colors(
                        checkedColor = x2f.monero,
                        checkmarkColor = x2f.onMonero,
                        uncheckedColor = x2f.line,
                    ),
                )
                Spacer(Modifier.width(6.dp))
                Text(
                    text = "I wrote down my recovery code offline",
                    color = x2f.ink,
                    fontWeight = FontWeight.SemiBold,
                    fontSize = 14.sp,
                )
            }
        }

        X2fPrimaryButton(
            text = "Continue to marketplace",
            enabled = confirmedOffline,
            onClick = onDone,
        )
    }
}

@Composable
private fun RecoveryWordPill(
    index: Int,
    word: String,
    modifier: Modifier = Modifier,
) {
    val x2f = LocalX2fColors.current
    Surface(
        shape = RoundedCornerShape(10.dp),
        color = x2f.surfaceRaised,
        border = BorderStroke(1.dp, x2f.line.copy(alpha = 0.25f)),
        modifier = modifier,
    ) {
        Row(
            modifier = Modifier.padding(horizontal = 10.dp, vertical = 9.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(8.dp),
        ) {
            Text(
                text = String.format(Locale.US, "%02d", index),
                color = x2f.inkMuted,
                fontFamily = FontFamily.Monospace,
                fontWeight = FontWeight.SemiBold,
                fontSize = 12.sp,
            )
            Text(
                text = word,
                color = x2f.ink,
                fontFamily = FontFamily.Monospace,
                fontWeight = FontWeight.Bold,
                fontSize = 13.sp,
                maxLines = 1,
            )
        }
    }
}

@Composable
fun LoginScreen(
    onSignedIn: () -> Unit,
    onBack: () -> Unit,
) {
    val x2f = LocalX2fColors.current
    var showRecovery by remember { mutableStateOf(false) }
    var recoveryInput by remember { mutableStateOf("") }

    val enteredWords = remember(recoveryInput) {
        recoveryInput.trim().split(Regex("\\s+")).filter { it.isNotEmpty() }
    }

    Column(
        modifier = Modifier
            .fillMaxSize()
            .verticalScroll(rememberScrollState())
            .padding(horizontal = 18.dp, vertical = 16.dp),
        verticalArrangement = Arrangement.spacedBy(16.dp),
    ) {
        X2fScreenHeader(
            title = "Sign in",
            subtitle = "Passwordless hardware authentication",
            onBack = onBack,
            badge = "FIDO2",
            badgeColor = x2f.escrow,
        )

        X2fCard(borderColor = x2f.monero.copy(alpha = 0.40f)) {
            Row(
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(12.dp),
            ) {
                Box(
                    modifier = Modifier
                        .size(44.dp)
                        .clip(CircleShape)
                        .background(x2f.monero.copy(alpha = 0.16f)),
                    contentAlignment = Alignment.Center,
                ) {
                    Icon(
                        imageVector = Icons.Filled.Lock,
                        contentDescription = "Passkey sign in",
                        tint = x2f.moneroInk,
                        modifier = Modifier.size(22.dp),
                    )
                }
                Column(modifier = Modifier.weight(1f)) {
                    Text(
                        text = "Sign in with Passkey",
                        color = x2f.ink,
                        fontWeight = FontWeight.Bold,
                        fontSize = 16.sp,
                    )
                    Text(
                        text = "Tap your hardware key or verify with device biometrics.",
                        color = x2f.inkMuted,
                        fontSize = 13.sp,
                        lineHeight = 18.sp,
                    )
                }
            }
            Spacer(Modifier.height(16.dp))
            X2fPrimaryButton(
                text = "Continue with Passkey",
                onClick = onSignedIn,
            )
        }

        // Expandable "Use recovery code instead" input section
        X2fCard {
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .clickable { showRecovery = !showRecovery },
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Column(modifier = Modifier.weight(1f)) {
                    Text(
                        text = "Use recovery code instead",
                        color = x2f.ink,
                        fontWeight = FontWeight.SemiBold,
                        fontSize = 15.sp,
                    )
                    Text(
                        text = "Lost your security key? Restore with your 12 offline words.",
                        color = x2f.inkMuted,
                        fontSize = 12.sp,
                    )
                }
                Icon(
                    imageVector = if (showRecovery) {
                        Icons.Filled.KeyboardArrowUp
                    } else {
                        Icons.Filled.KeyboardArrowDown
                    },
                    contentDescription = if (showRecovery) "Collapse" else "Expand",
                    tint = x2f.inkMuted,
                )
            }

            AnimatedVisibility(visible = showRecovery) {
                Column(
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(top = 14.dp),
                    verticalArrangement = Arrangement.spacedBy(12.dp),
                ) {
                    HorizontalDivider(color = x2f.line.copy(alpha = 0.22f))

                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.SpaceBetween,
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        Text(
                            text = "${enteredWords.size} / 12 words",
                            color = if (enteredWords.size == 12) x2f.good else x2f.inkMuted,
                            fontFamily = FontFamily.Monospace,
                            fontSize = 12.sp,
                            fontWeight = FontWeight.SemiBold,
                        )
                        X2fBadgePill(
                            text = "Fill demo code",
                            accent = x2f.escrow,
                            modifier = Modifier.clickable {
                                recoveryInput = DEMO_RECOVERY_WORDS.joinToString(" ")
                            },
                        )
                    }

                    OutlinedTextField(
                        value = recoveryInput,
                        onValueChange = { recoveryInput = it },
                        minLines = 3,
                        maxLines = 4,
                        label = { Text("12-word recovery code") },
                        placeholder = {
                            Text(
                                text = "cedar harbor prism velvet ...",
                                fontFamily = FontFamily.Monospace,
                                color = x2f.inkMuted,
                            )
                        },
                        textStyle = TextStyle(
                            fontFamily = FontFamily.Monospace,
                            fontSize = 14.sp,
                            color = x2f.ink,
                        ),
                        colors = OutlinedTextFieldDefaults.colors(
                            focusedBorderColor = x2f.escrow,
                            unfocusedBorderColor = x2f.line.copy(alpha = 0.5f),
                            focusedLabelColor = x2f.escrow,
                            unfocusedLabelColor = x2f.inkMuted,
                            cursorColor = x2f.monero,
                            focusedContainerColor = x2f.surfaceRaised.copy(alpha = 0.45f),
                            unfocusedContainerColor = x2f.surfaceRaised.copy(alpha = 0.25f),
                        ),
                        shape = RoundedCornerShape(12.dp),
                        modifier = Modifier.fillMaxWidth(),
                    )

                    X2fSecondaryButton(
                        text = "Sign in with recovery code",
                        accent = if (enteredWords.size == 12) x2f.good else x2f.inkMuted,
                        onClick = {
                            if (enteredWords.size == 12) {
                                onSignedIn()
                            }
                        },
                    )
                }
            }
        }
    }
}
