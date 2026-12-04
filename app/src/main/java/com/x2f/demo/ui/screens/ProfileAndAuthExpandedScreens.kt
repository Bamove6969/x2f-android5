@file:OptIn(ExperimentalLayoutApi::class)

package com.x2f.demo.ui.screens

import androidx.compose.animation.AnimatedVisibility
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxHeight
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
import androidx.compose.material.icons.filled.Delete
import androidx.compose.material.icons.filled.Info
import androidx.compose.material.icons.filled.KeyboardArrowDown
import androidx.compose.material.icons.filled.KeyboardArrowUp
import androidx.compose.material.icons.filled.Lock
import androidx.compose.material.icons.filled.Person
import androidx.compose.material.icons.filled.Search
import androidx.compose.material.icons.filled.Star
import androidx.compose.material3.Checkbox
import androidx.compose.material3.CheckboxDefaults
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.OutlinedTextFieldDefaults
import androidx.compose.material3.Surface
import androidx.compose.material3.Switch
import androidx.compose.material3.SwitchDefaults
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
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
import androidx.compose.ui.platform.LocalClipboardManager
import androidx.compose.ui.text.AnnotatedString
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.text.input.VisualTransformation
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.x2f.demo.core.crypto.computePayoutPinHash
import com.x2f.demo.core.crypto.MoneroAddressPrefixes
import com.x2f.demo.core.crypto.isValidMoneroAddress
import com.x2f.demo.core.escrow.EscrowDaemonConfig
import com.x2f.demo.core.escrow.MoneroNetwork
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
// Internal demo models & helpers
// ---------------------------------------------------------------------------

private data class EarnedBadgeItem(
    val id: String,
    val label: String,
    val description: String,
    val accentKey: String,
)

private enum class ReviewSentiment(val label: String) {
    ALL("All"),
    POSITIVE("Positive"),
    NEUTRAL("Neutral"),
    NEGATIVE("Negative"),
}

private data class TraderReviewItem(
    val id: String,
    val reviewer: String,
    val initials: String,
    val sentiment: ReviewSentiment,
    val tradeCode: String,
    val method: String,
    val date: String,
    val comment: String,
)

private data class AlertNotificationItem(
    val id: String,
    val title: String,
    val detail: String,
    val time: String,
    val category: String,
    val route: DemoRoute,
    val isUnread: Boolean,
)

private data class FaqTopic(
    val id: String,
    val question: String,
    val tag: String,
    val answer: String,
)

private data class TrustedDeviceItem(
    val id: String,
    val name: String,
    val subtitle: String,
    val lastActive: String,
    val isCurrent: Boolean,
    val isHardwareKey: Boolean,
)

private enum class LoginApprovalStatus {
    PENDING,
    APPROVED,
    DENIED,
}

@Composable
private fun x2fTextFieldColors() = run {
    val x2f = LocalX2fColors.current
    OutlinedTextFieldDefaults.colors(
        focusedBorderColor = x2f.monero,
        unfocusedBorderColor = x2f.line.copy(alpha = 0.45f),
        focusedTextColor = x2f.ink,
        unfocusedTextColor = x2f.ink,
        focusedLabelColor = x2f.monero,
        unfocusedLabelColor = x2f.inkMuted,
        cursorColor = x2f.monero,
        focusedContainerColor = x2f.surfaceRaised.copy(alpha = 0.45f),
        unfocusedContainerColor = x2f.surfaceRaised.copy(alpha = 0.25f),
    )
}

@Composable
private fun x2fSwitchColors() = run {
    val x2f = LocalX2fColors.current
    SwitchDefaults.colors(
        checkedThumbColor = x2f.onMonero,
        checkedTrackColor = x2f.monero,
        uncheckedThumbColor = x2f.inkMuted,
        uncheckedTrackColor = x2f.surfaceRaised,
        uncheckedBorderColor = x2f.line.copy(alpha = 0.45f),
    )
}

@Composable
private fun FilterChipPill(
    label: String,
    selected: Boolean,
    onClick: () -> Unit,
    accent: Color? = null,
) {
    val x2f = LocalX2fColors.current
    val activeColor = accent ?: x2f.monero
    Surface(
        shape = RoundedCornerShape(999.dp),
        color = if (selected) activeColor.copy(alpha = 0.18f) else x2f.surfaceRaised,
        border = BorderStroke(
            1.dp,
            if (selected) activeColor else x2f.line.copy(alpha = 0.35f),
        ),
        modifier = Modifier.clickable(onClick = onClick),
    ) {
        Text(
            text = label,
            color = if (selected) activeColor else x2f.inkMuted,
            fontSize = 12.sp,
            fontWeight = FontWeight.SemiBold,
            modifier = Modifier.padding(horizontal = 12.dp, vertical = 7.dp),
        )
    }
}

private const val DEMO_PGP_PUBLIC_KEY = """-----BEGIN PGP PUBLIC KEY BLOCK-----

mDMEZ8xQ1RYJKwYBBAHaRw8BAQdA6e9F4C2A187E05B31144C06E91A20DD83B
tBp5b3UgPHBncEB4MmYubG9jYWw+iJAEExYIADgWIQSfTCoYfgWzEUTAapGi
Ddg7BQJnzFDVAhsDBQsJCAcCBhUKCQgLAgQWAgMBAh4BAheAAAoJEKGiDdg7
=x2f9
-----END PGP PUBLIC KEY BLOCK-----"""

private const val DEMO_PGP_CHALLENGE_BLOCK = """-----BEGIN PGP MESSAGE-----

hF4D9F4C2A187E05SAQdAp8mK2qR7vL0xN5wZ3tY8cB1uH4jF6sW9eD0aQ2m
0rkB2X5vN8pL3mQ7cT1zR9wK4jH6fD0sA8eY2uB5iM3oP1qW7tX9vC4nL2kJ
=9f4c
-----END PGP MESSAGE-----"""

private const val DEMO_PGP_DECRYPTED_TOKEN = "X2F-PGP-VERIFY-9F4C-D83B"

private const val DEMO_MONERO_SUBADDRESS =
    "888tNkZrPN6JsEgekjMnABU4TBzc2Dt29EPAvkRxbANsAnjyPbb3iQ1YBRk1UXcdRsiKc9dhwMVgN5S9cQUiyoogDavup3H"

private const val DEMO_PAYOUT_PIN_TRADE_CODE = "X2F-ACCOUNT-PIN"

private const val DEMO_PAYOUT_PIN_ESCROW_ADDRESS =
    "44AFFq5kSiGBoZ4NMDwYtN18obc8AemS33DBLWs3H7otXft3XjrpDtQGv7SqSsaBYBb98uNbr2VBBEt7f2wfn3RVGQBEP3A"

private val MONERO_BASE58_ALPHABET: Set<Char> =
    "123456789ABCDEFGHJKLMNPQRSTUVWXYZabcdefghijkmnopqrstuvwxyz".toSet()

private const val DEMO_BACKUP_12_WORDS =
    "cedar harbor prism velvet granite ember compass lantern quartz willow beacon summit"

// ---------------------------------------------------------------------------
// 1. BadgeSettingsScreen
// ---------------------------------------------------------------------------

@Composable
fun BadgeSettingsScreen(
    onNavigate: (DemoRoute) -> Unit,
    onBack: () -> Unit,
) {
    val x2f = LocalX2fColors.current
    val badges = remember {
        listOf(
            EarnedBadgeItem("trusted", "Trusted", "40+ settled trades with >= 98% positive feedback", "good"),
            EarnedBadgeItem("sec_key", "Security key verified", "Hardware FIDO2 key attested on this account", "escrow"),
            EarnedBadgeItem("fast", "Fast", "Median escrow release under 5 minutes", "monero"),
            EarnedBadgeItem("veteran", "Veteran", "Active on X2F for over 2 years", "mod"),
            EarnedBadgeItem("pgp", "PGP verified", "Public key challenge signed and pinned", "team"),
            EarnedBadgeItem("clean", "Clean record", "Zero lost disputes or active recovery liens", "good"),
        )
    }

    var visibleIds by remember {
        mutableStateOf(setOf("trusted", "sec_key", "fast", "clean"))
    }
    var savedBanner by remember { mutableStateOf(false) }

    fun badgeColor(key: String): Color = when (key) {
        "good" -> x2f.good
        "escrow" -> x2f.escrow
        "monero" -> x2f.monero
        "mod" -> x2f.mod
        "team" -> x2f.team
        else -> x2f.inkMuted
    }

    Column(
        modifier = Modifier
            .fillMaxSize()
            .verticalScroll(rememberScrollState())
            .padding(horizontal = 18.dp, vertical = 16.dp),
        verticalArrangement = Arrangement.spacedBy(14.dp),
    ) {
        X2fScreenHeader(
            title = "Badge Visibility",
            subtitle = "Choose which earned badges appear on your offers",
            onBack = onBack,
            badge = "${visibleIds.size}/${badges.size} shown",
            badgeColor = x2f.escrow,
        )

        // Live counterparty preview
        X2fCard(borderColor = x2f.escrow.copy(alpha = 0.45f)) {
            Row(
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(10.dp),
            ) {
                X2fAvatar(initials = "YO", accent = x2f.moneroInk)
                Column(modifier = Modifier.weight(1f)) {
                    Text(
                        text = "you",
                        color = x2f.ink,
                        fontWeight = FontWeight.Bold,
                        fontSize = 15.sp,
                    )
                    Text(
                        text = "Live preview · How counterparties see your pill bar",
                        color = x2f.inkMuted,
                        fontSize = 12.sp,
                    )
                }
            }
            Spacer(Modifier.height(12.dp))
            if (visibleIds.isEmpty()) {
                Text(
                    text = "No badges displayed publicly. Your verification status still applies to escrow limits.",
                    color = x2f.inkMuted,
                    fontSize = 13.sp,
                )
            } else {
                FlowRow(
                    horizontalArrangement = Arrangement.spacedBy(6.dp),
                    verticalArrangement = Arrangement.spacedBy(6.dp),
                ) {
                    badges.filter { it.id in visibleIds }.forEach { item ->
                        X2fBadgePill(
                            text = item.label,
                            accent = badgeColor(item.accentKey),
                        )
                    }
                }
            }
        }

        // Toggle list
        X2fCard {
            Text(
                text = "Earned badges",
                color = x2f.ink,
                fontWeight = FontWeight.Bold,
                fontSize = 15.sp,
            )
            Spacer(Modifier.height(6.dp))
            badges.forEachIndexed { idx, item ->
                val checked = item.id in visibleIds
                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(vertical = 8.dp),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.SpaceBetween,
                ) {
                    Column(modifier = Modifier.weight(1f).padding(end = 12.dp)) {
                        Row(
                            verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.spacedBy(8.dp),
                        ) {
                            X2fBadgePill(
                                text = item.label,
                                accent = badgeColor(item.accentKey),
                            )
                        }
                        Spacer(Modifier.height(4.dp))
                        Text(
                            text = item.description,
                            color = x2f.inkMuted,
                            fontSize = 12.sp,
                            lineHeight = 17.sp,
                        )
                    }
                    Switch(
                        checked = checked,
                        onCheckedChange = { on ->
                            visibleIds = if (on) visibleIds + item.id else visibleIds - item.id
                            savedBanner = false
                        },
                        colors = x2fSwitchColors(),
                    )
                }
                if (idx < badges.lastIndex) {
                    HorizontalDivider(color = x2f.line.copy(alpha = 0.2f))
                }
            }
        }

        if (savedBanner) {
            X2fNoticeBanner(
                title = "Badge preferences updated",
                body = "${visibleIds.size} earned badge(s) are now displayed on your public profile and active offers.",
                accent = x2f.good,
            )
        }

        X2fPrimaryButton(
            text = "Save badge visibility",
            onClick = { savedBanner = true },
        )

        X2fSecondaryButton(
            text = "Show all earned badges",
            onClick = {
                visibleIds = badges.map { it.id }.toSet()
                savedBanner = false
            },
        )
    }
}

// ---------------------------------------------------------------------------
// 2. ProfileVisibilityScreen
// ---------------------------------------------------------------------------

@Composable
fun ProfileVisibilityScreen(
    onNavigate: (DemoRoute) -> Unit,
    onBack: () -> Unit,
) {
    val x2f = LocalX2fColors.current
    var showTradeCount by remember { mutableStateOf(true) }
    var showAvgRelease by remember { mutableStateOf(true) }
    var showOnlineStatus by remember { mutableStateOf(false) }
    var hideFromDirectory by remember { mutableStateOf(false) }
    var saved by remember { mutableStateOf(false) }

    val privacyScore = listOf(!showTradeCount, !showAvgRelease, !showOnlineStatus, hideFromDirectory)
        .count { it }
    val postureLabel = when {
        hideFromDirectory -> "Stealth"
        privacyScore >= 2 -> "High privacy"
        else -> "Balanced"
    }
    val postureColor = when {
        hideFromDirectory -> x2f.mod
        privacyScore >= 2 -> x2f.escrow
        else -> x2f.good
    }

    Column(
        modifier = Modifier
            .fillMaxSize()
            .verticalScroll(rememberScrollState())
            .padding(horizontal = 18.dp, vertical = 16.dp),
        verticalArrangement = Arrangement.spacedBy(14.dp),
    ) {
        X2fScreenHeader(
            title = "Profile Visibility",
            subtitle = "Control what other traders see before opening escrow",
            onBack = onBack,
            badge = postureLabel,
            badgeColor = postureColor,
        )

        // Live privacy summary card
        X2fCard(borderColor = postureColor.copy(alpha = 0.45f)) {
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Text(
                    text = "Live privacy summary",
                    color = x2f.ink,
                    fontWeight = FontWeight.Bold,
                    fontSize = 15.sp,
                )
                X2fBadgePill(text = postureLabel, accent = postureColor)
            }
            Spacer(Modifier.height(10.dp))
            X2fFactRow(
                label = "Trade count",
                value = if (showTradeCount) "47 trades (public)" else "Hidden",
                valueColor = if (showTradeCount) x2f.ink else x2f.escrow,
            )
            X2fFactRow(
                label = "Avg release time",
                value = if (showAvgRelease) "~5 min (public)" else "Hidden",
                valueColor = if (showAvgRelease) x2f.ink else x2f.escrow,
            )
            X2fFactRow(
                label = "Online indicator",
                value = if (showOnlineStatus) "Last seen visible" else "Always offline",
                valueColor = if (showOnlineStatus) x2f.caution else x2f.good,
            )
            X2fFactRow(
                label = "Public directory",
                value = if (hideFromDirectory) "Unlisted (direct link only)" else "Searchable",
                valueColor = if (hideFromDirectory) x2f.mod else x2f.ink,
            )
        }

        // Privacy switches
        X2fCard {
            PrivacySwitchRow(
                title = "Show trade count",
                subtitle = "Display your total settled trade volume on offers and profile.",
                checked = showTradeCount,
                onCheckedChange = {
                    showTradeCount = it
                    saved = false
                },
            )
            HorizontalDivider(color = x2f.line.copy(alpha = 0.2f))
            PrivacySwitchRow(
                title = "Show avg release time",
                subtitle = "Helps buyers gauge responsiveness during Interac & SEPA trades.",
                checked = showAvgRelease,
                onCheckedChange = {
                    showAvgRelease = it
                    saved = false
                },
            )
            HorizontalDivider(color = x2f.line.copy(alpha = 0.2f))
            PrivacySwitchRow(
                title = "Show online status",
                subtitle = "Broadcast active presence dot while the app is open.",
                checked = showOnlineStatus,
                onCheckedChange = {
                    showOnlineStatus = it
                    saved = false
                },
            )
            HorizontalDivider(color = x2f.line.copy(alpha = 0.2f))
            PrivacySwitchRow(
                title = "Hide from public directory",
                subtitle = "Only counterparties with your direct offer link can view your profile.",
                checked = hideFromDirectory,
                onCheckedChange = {
                    hideFromDirectory = it
                    saved = false
                },
            )
        }

        if (saved) {
            X2fNoticeBanner(
                title = "Visibility settings saved",
                body = "Your profile posture is set to $postureLabel. Active escrow trades remain unaffected.",
                accent = x2f.good,
            )
        }

        X2fPrimaryButton(
            text = "Save visibility settings",
            onClick = { saved = true },
        )

        X2fSecondaryButton(
            text = "Configure earned badges",
            onClick = { onNavigate(DemoRoute.BADGE_SETTINGS) },
        )
    }
}

@Composable
private fun PrivacySwitchRow(
    title: String,
    subtitle: String,
    checked: Boolean,
    onCheckedChange: (Boolean) -> Unit,
) {
    val x2f = LocalX2fColors.current
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .padding(vertical = 8.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.SpaceBetween,
    ) {
        Column(modifier = Modifier.weight(1f).padding(end = 12.dp)) {
            Text(
                text = title,
                color = x2f.ink,
                fontWeight = FontWeight.SemiBold,
                fontSize = 14.sp,
            )
            Spacer(Modifier.height(2.dp))
            Text(
                text = subtitle,
                color = x2f.inkMuted,
                fontSize = 12.sp,
                lineHeight = 17.sp,
            )
        }
        Switch(
            checked = checked,
            onCheckedChange = onCheckedChange,
            colors = x2fSwitchColors(),
        )
    }
}

// ---------------------------------------------------------------------------
// 3. ReviewsScreen
// ---------------------------------------------------------------------------

@Composable
fun ReviewsScreen(
    onNavigate: (DemoRoute) -> Unit,
    onBack: () -> Unit,
) {
    val x2f = LocalX2fColors.current
    val reviews = remember {
        listOf(
            TraderReviewItem(
                id = "rev-1",
                reviewer = "northstar_xmr",
                initials = "NS",
                sentiment = ReviewSentiment.POSITIVE,
                tradeCode = "X2F-7K9M-2Q",
                method = "Interac e-Transfer",
                date = "Dec 01, 2026",
                comment = "Instant Interac transfer with exact reference memo. Clean communication and zero friction.",
            ),
            TraderReviewItem(
                id = "rev-2",
                reviewer = "cascadia_desk",
                initials = "CD",
                sentiment = ReviewSentiment.POSITIVE,
                tradeCode = "X2F-4P2R-9X",
                method = "Interac e-Transfer",
                date = "Nov 26, 2026",
                comment = "Released 0.8000 XMR in under 3 minutes after bank confirmation. Reliable counterparty.",
            ),
            TraderReviewItem(
                id = "rev-3",
                reviewer = "sepa_bridge",
                initials = "SB",
                sentiment = ReviewSentiment.POSITIVE,
                tradeCode = "X2F-9V3A-6L",
                method = "SEPA Instant",
                date = "Nov 19, 2026",
                comment = "PGP-signed receipt matched cleanly. Would gladly trade larger clips again.",
            ),
            TraderReviewItem(
                id = "rev-4",
                reviewer = "maple_cash",
                initials = "MC",
                sentiment = ReviewSentiment.NEUTRAL,
                tradeCode = "X2F-1M8C-5T",
                method = "Cash by mail",
                date = "Nov 11, 2026",
                comment = "Trade completed without issues, though tracking photo took an extra afternoon to upload.",
            ),
            TraderReviewItem(
                id = "rev-5",
                reviewer = "pacific_otc",
                initials = "PO",
                sentiment = ReviewSentiment.NEGATIVE,
                tradeCode = "X2F-2C6H-8N",
                method = "Interac e-Transfer",
                date = "Oct 29, 2026",
                comment = "Cancelled after 35 minutes due to bank daily limit. No funds lost, escrow refunded smoothly.",
            ),
        )
    }

    var selectedFilter by remember { mutableStateOf(ReviewSentiment.ALL) }
    val filtered = remember(selectedFilter) {
        if (selectedFilter == ReviewSentiment.ALL) reviews
        else reviews.filter { it.sentiment == selectedFilter }
    }

    val posCount = reviews.count { it.sentiment == ReviewSentiment.POSITIVE }
    val neuCount = reviews.count { it.sentiment == ReviewSentiment.NEUTRAL }
    val negCount = reviews.count { it.sentiment == ReviewSentiment.NEGATIVE }

    Column(
        modifier = Modifier
            .fillMaxSize()
            .verticalScroll(rememberScrollState())
            .padding(horizontal = 18.dp, vertical = 16.dp),
        verticalArrangement = Arrangement.spacedBy(14.dp),
    ) {
        X2fScreenHeader(
            title = "Trader Reviews",
            subtitle = "Signed post-trade feedback linked to settled escrows",
            onBack = onBack,
            badge = "96% positive",
            badgeColor = x2f.good,
        )

        // Score summary bar
        X2fCard {
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Row(
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                ) {
                    Icon(
                        imageVector = Icons.Filled.Star,
                        contentDescription = null,
                        tint = x2f.caution,
                        modifier = Modifier.size(24.dp),
                    )
                    Column {
                        Text(
                            text = "4.8 / 5.0",
                            color = x2f.ink,
                            fontWeight = FontWeight.Bold,
                            fontSize = 20.sp,
                        )
                        Text(
                            text = "47 verified trades · ${reviews.size} recent shown",
                            color = x2f.inkMuted,
                            fontSize = 12.sp,
                        )
                    }
                }
                X2fBadgePill(text = "Verified only", accent = x2f.escrow)
            }

            Spacer(Modifier.height(12.dp))

            // Segmented sentiment bar
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .height(8.dp)
                    .clip(RoundedCornerShape(999.dp)),
                horizontalArrangement = Arrangement.spacedBy(2.dp),
            ) {
                Box(
                    modifier = Modifier
                        .weight(posCount.toFloat())
                        .fillMaxHeight()
                        .background(x2f.good),
                )
                Box(
                    modifier = Modifier
                        .weight(neuCount.toFloat())
                        .fillMaxHeight()
                        .background(x2f.caution),
                )
                Box(
                    modifier = Modifier
                        .weight(negCount.toFloat())
                        .fillMaxHeight()
                        .background(x2f.danger),
                )
            }

            Spacer(Modifier.height(10.dp))

            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.SpaceBetween,
            ) {
                Text("Positive: $posCount", color = x2f.good, fontSize = 12.sp, fontWeight = FontWeight.SemiBold)
                Text("Neutral: $neuCount", color = x2f.caution, fontSize = 12.sp, fontWeight = FontWeight.SemiBold)
                Text("Negative: $negCount", color = x2f.danger, fontSize = 12.sp, fontWeight = FontWeight.SemiBold)
            }
        }

        // Filter chips
        FlowRow(
            horizontalArrangement = Arrangement.spacedBy(8.dp),
            verticalArrangement = Arrangement.spacedBy(8.dp),
        ) {
            ReviewSentiment.entries.forEach { sentiment ->
                val count = if (sentiment == ReviewSentiment.ALL) reviews.size
                else reviews.count { it.sentiment == sentiment }
                val chipAccent = when (sentiment) {
                    ReviewSentiment.ALL -> x2f.monero
                    ReviewSentiment.POSITIVE -> x2f.good
                    ReviewSentiment.NEUTRAL -> x2f.caution
                    ReviewSentiment.NEGATIVE -> x2f.danger
                }
                FilterChipPill(
                    label = "${sentiment.label} ($count)",
                    selected = selectedFilter == sentiment,
                    onClick = { selectedFilter = sentiment },
                    accent = chipAccent,
                )
            }
        }

        // Review cards
        filtered.forEach { review ->
            val sentimentColor = when (review.sentiment) {
                ReviewSentiment.POSITIVE -> x2f.good
                ReviewSentiment.NEUTRAL -> x2f.caution
                ReviewSentiment.NEGATIVE -> x2f.danger
                ReviewSentiment.ALL -> x2f.inkMuted
            }
            X2fCard {
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.SpaceBetween,
                ) {
                    Row(
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(10.dp),
                    ) {
                        X2fAvatar(initials = review.initials, accent = sentimentColor)
                        Column {
                            Text(
                                text = review.reviewer,
                                color = x2f.ink,
                                fontWeight = FontWeight.Bold,
                                fontSize = 14.sp,
                            )
                            Text(
                                text = "${review.method} · ${review.date}",
                                color = x2f.inkMuted,
                                fontSize = 12.sp,
                            )
                        }
                    }
                    X2fBadgePill(text = review.sentiment.label, accent = sentimentColor)
                }

                Spacer(Modifier.height(10.dp))

                Text(
                    text = review.comment,
                    color = x2f.ink,
                    fontSize = 14.sp,
                    lineHeight = 20.sp,
                )

                Spacer(Modifier.height(10.dp))

                Surface(
                    shape = RoundedCornerShape(6.dp),
                    color = x2f.surfaceRaised,
                ) {
                    Text(
                        text = "Trade ${review.tradeCode}",
                        color = x2f.inkMuted,
                        fontFamily = FontFamily.Monospace,
                        fontSize = 11.sp,
                        fontWeight = FontWeight.SemiBold,
                        modifier = Modifier.padding(horizontal = 8.dp, vertical = 4.dp),
                    )
                }
            }
        }
    }
}

// ---------------------------------------------------------------------------
// 4. FeedbackScreen
// ---------------------------------------------------------------------------

@Composable
fun FeedbackScreen(
    onNavigate: (DemoRoute) -> Unit,
    onBack: () -> Unit,
) {
    val x2f = LocalX2fColors.current
    val categories = remember { listOf("Bug report", "UX polish", "Feature idea", "Security") }
    var selectedCategory by remember { mutableStateOf("UX polish") }
    var feedbackText by remember { mutableStateOf("") }
    var attachVersion by remember { mutableStateOf(true) }
    var submittedRef by remember { mutableStateOf<String?>(null) }

    Column(
        modifier = Modifier
            .fillMaxSize()
            .verticalScroll(rememberScrollState())
            .padding(horizontal = 18.dp, vertical = 16.dp),
        verticalArrangement = Arrangement.spacedBy(14.dp),
    ) {
        X2fScreenHeader(
            title = "Send Feedback",
            subtitle = "Help improve X2F — no personal telemetry attached",
            onBack = onBack,
            badge = selectedCategory,
            badgeColor = if (selectedCategory == "Security") x2f.caution else x2f.escrow,
        )

        X2fCard {
            Text(
                text = "Category",
                color = x2f.ink,
                fontWeight = FontWeight.Bold,
                fontSize = 14.sp,
            )
            Spacer(Modifier.height(10.dp))
            FlowRow(
                horizontalArrangement = Arrangement.spacedBy(8.dp),
                verticalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                categories.forEach { cat ->
                    FilterChipPill(
                        label = cat,
                        selected = selectedCategory == cat,
                        onClick = {
                            selectedCategory = cat
                            submittedRef = null
                        },
                        accent = if (cat == "Security") x2f.caution else x2f.monero,
                    )
                }
            }

            Spacer(Modifier.height(14.dp))

            OutlinedTextField(
                value = feedbackText,
                onValueChange = {
                    feedbackText = it
                    submittedRef = null
                },
                label = { Text("Describe your feedback") },
                placeholder = { Text("What worked well, or what should we fix?") },
                minLines = 4,
                maxLines = 8,
                colors = x2fTextFieldColors(),
                modifier = Modifier.fillMaxWidth(),
            )

            Spacer(Modifier.height(6.dp))
            Text(
                text = "${feedbackText.trim().length} characters · Avoid pasting private keys or bank numbers",
                color = x2f.inkMuted,
                fontSize = 11.sp,
            )
        }

        X2fCard {
            Row(
                modifier = Modifier.fillMaxWidth(),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.SpaceBetween,
            ) {
                Column(modifier = Modifier.weight(1f).padding(end = 12.dp)) {
                    Text(
                        text = "Attach anonymized app version",
                        color = x2f.ink,
                        fontWeight = FontWeight.SemiBold,
                        fontSize = 14.sp,
                    )
                    Text(
                        text = "Includes only \"X2F Android 0.9.4-demo\" — zero device IDs or IP logs.",
                        color = x2f.inkMuted,
                        fontSize = 12.sp,
                        lineHeight = 17.sp,
                    )
                }
                Switch(
                    checked = attachVersion,
                    onCheckedChange = { attachVersion = it },
                    colors = x2fSwitchColors(),
                )
            }
        }

        if (submittedRef != null) {
            X2fNoticeBanner(
                title = "Feedback received · $submittedRef",
                body = "Category: $selectedCategory. ${if (attachVersion) "Anonymized app version included." else "Sent without version metadata."} Thank you for helping harden X2F.",
                accent = x2f.good,
            )
        }

        X2fPrimaryButton(
            text = "Submit feedback",
            enabled = feedbackText.trim().length >= 5,
            onClick = {
                submittedRef = "FB-${(4100 + feedbackText.length * 7) % 9999}"
            },
        )

        if (selectedCategory == "Security") {
            X2fSecondaryButton(
                text = "Open Support & PGP Security Contact",
                onClick = { onNavigate(DemoRoute.SUPPORT) },
                accent = x2f.caution,
            )
        }
    }
}

// ---------------------------------------------------------------------------
// 5. AlertsScreen
// ---------------------------------------------------------------------------

@Composable
fun AlertsScreen(
    onNavigate: (DemoRoute) -> Unit,
    onBack: () -> Unit,
) {
    val x2f = LocalX2fColors.current
    val alerts = remember {
        mutableStateListOf(
            AlertNotificationItem(
                id = "al-1",
                title = "Trade paid · X2F-7K9M-2Q",
                detail = "northstar_xmr marked $366.56 CAD Interac e-Transfer as sent. Verify your bank app before signing release.",
                time = "2m ago",
                category = "Trade",
                route = DemoRoute.TRADE_ROOM,
                isUnread = true,
            ),
            AlertNotificationItem(
                id = "al-2",
                title = "Escrow 10/10 confirmed · X2F-1M8C-5T",
                detail = "2.1000 XMR locked in 2-of-3 multisig escrow. Payment window is now open.",
                time = "18m ago",
                category = "Escrow",
                route = DemoRoute.TRADE_ROOM,
                isUnread = true,
            ),
            AlertNotificationItem(
                id = "al-3",
                title = "Lien recovery credited · LN-104",
                detail = "+0.0480 XMR automatically swept from harbor_lin's completed trade toward your recovery balance.",
                time = "1h ago",
                category = "Lien",
                route = DemoRoute.LIENS,
                isUnread = true,
            ),
            AlertNotificationItem(
                id = "al-4",
                title = "Security key sign-in verified",
                detail = "YubiKey 5C NFC authenticated a new session on Pixel 9 Pro · Vancouver, CA.",
                time = "3h ago",
                category = "Security",
                route = DemoRoute.DEVICES,
                isUnread = false,
            ),
        )
    }

    val unreadCount = alerts.count { it.isUnread }
    var markedAllBanner by remember { mutableStateOf(false) }

    Column(
        modifier = Modifier
            .fillMaxSize()
            .verticalScroll(rememberScrollState())
            .padding(horizontal = 18.dp, vertical = 16.dp),
        verticalArrangement = Arrangement.spacedBy(12.dp),
    ) {
        X2fScreenHeader(
            title = "Alerts",
            subtitle = "Real-time escrow, lien, and security notifications",
            onBack = onBack,
            badge = if (unreadCount > 0) "$unreadCount unread" else "All caught up",
            badgeColor = if (unreadCount > 0) x2f.monero else x2f.good,
        )

        Row(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.SpaceBetween,
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Text(
                text = "Tap any trade alert to open the Trade Room",
                color = x2f.inkMuted,
                fontSize = 12.sp,
            )
            TextButton(
                enabled = unreadCount > 0,
                onClick = {
                    for (i in alerts.indices) {
                        alerts[i] = alerts[i].copy(isUnread = false)
                    }
                    markedAllBanner = true
                },
            ) {
                Text(
                    text = "Mark all read",
                    color = if (unreadCount > 0) x2f.monero else x2f.inkMuted,
                    fontWeight = FontWeight.SemiBold,
                    fontSize = 13.sp,
                )
            }
        }

        if (markedAllBanner && unreadCount == 0) {
            X2fNoticeBanner(
                title = "All notifications marked read",
                body = "You're up to date across active trades, escrow confirmations, and security events.",
                accent = x2f.good,
            )
        }

        alerts.forEachIndexed { index, item ->
            val catColor = when (item.category) {
                "Trade" -> x2f.monero
                "Escrow" -> x2f.escrow
                "Lien" -> x2f.good
                "Security" -> x2f.mod
                else -> x2f.inkMuted
            }
            X2fCard(
                borderColor = if (item.isUnread) catColor.copy(alpha = 0.55f) else null,
                onClick = {
                    if (item.isUnread) {
                        alerts[index] = item.copy(isUnread = false)
                    }
                    onNavigate(item.route)
                },
            ) {
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.SpaceBetween,
                ) {
                    Row(
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(8.dp),
                    ) {
                        if (item.isUnread) {
                            Box(
                                modifier = Modifier
                                    .size(9.dp)
                                    .clip(CircleShape)
                                    .background(catColor),
                            )
                        }
                        X2fBadgePill(text = item.category, accent = catColor)
                    }
                    Row(
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(4.dp),
                    ) {
                        Text(
                            text = item.time,
                            color = x2f.inkMuted,
                            fontSize = 11.sp,
                        )
                        Icon(
                            imageVector = Icons.AutoMirrored.Filled.KeyboardArrowRight,
                            contentDescription = "Open",
                            tint = x2f.inkMuted,
                            modifier = Modifier.size(18.dp),
                        )
                    }
                }
                Spacer(Modifier.height(8.dp))
                Text(
                    text = item.title,
                    color = x2f.ink,
                    fontWeight = FontWeight.Bold,
                    fontSize = 15.sp,
                )
                Spacer(Modifier.height(4.dp))
                Text(
                    text = item.detail,
                    color = x2f.inkMuted,
                    fontSize = 13.sp,
                    lineHeight = 19.sp,
                )
            }
        }
    }
}

// ---------------------------------------------------------------------------
// 6. FaqScreen
// ---------------------------------------------------------------------------

@Composable
fun FaqScreen(
    onNavigate: (DemoRoute) -> Unit,
    onBack: () -> Unit,
) {
    val x2f = LocalX2fColors.current
    val topics = remember {
        listOf(
            FaqTopic(
                id = "multisig",
                question = "How does 2-of-3 multisig escrow work?",
                tag = "2-of-3 multisig",
                answer = "Every trade creates a fresh Monero 2-of-3 multisig address controlled by Buyer, Seller, and an X2F Moderator key. In normal trades, Buyer and Seller co-sign to release funds without X2F ever touching the transaction.",
            ),
            FaqTopic(
                id = "noncustodial",
                question = "Are my keys really non-custodial?",
                tag = "Non-custodial keys",
                answer = "Yes. Your signing key share is generated and stored locally on your device, gated by your passkey or hardware security key. X2F only holds 1 of 3 keys and cannot move funds unilaterally.",
            ),
            FaqTopic(
                id = "fee",
                question = "How is the 1% split fee calculated?",
                tag = "1% split fee",
                answer = "X2F charges a flat 1.0% protocol fee on settled escrow volume, split 0.5% to the maker and 0.5% to the taker (or as configured in the offer quote). Cancelled or refunded trades pay zero platform fee.",
            ),
            FaqTopic(
                id = "confirmations",
                question = "Why are 10 confirmations required?",
                tag = "10 confirmations",
                answer = "Monero enforces a 10-block (~20 minute) spend lock on newly received outputs. Waiting for 10 confirmations guarantees the funded escrow output is spendable and immune to shallow chain reorganizations.",
            ),
            FaqTopic(
                id = "disputes",
                question = "How do Disputes & Round-2 appeals work?",
                tag = "Disputes & Round-2 appeals",
                answer = "If a trade stalls, either party can open a dispute. A Round-1 moderator reviews in-app chat and bank receipts. If either party contests the ruling, a separate senior moderator conducts an independent Round-2 appeal.",
            ),
            FaqTopic(
                id = "liens",
                question = "What are Recovery liens?",
                tag = "Recovery liens",
                answer = "When a counterparty defaults or causes a verified post-release loss, a recovery lien attaches to their account. A percentage of their future settled trades is automatically routed to repay the owed trader until settled.",
            ),
        )
    }

    var query by remember { mutableStateOf("") }
    var expandedId by remember { mutableStateOf<String?>("multisig") }

    val matching = remember(query) {
        val q = query.trim().lowercase()
        if (q.isEmpty()) topics
        else topics.filter {
            it.question.lowercase().contains(q) ||
                it.tag.lowercase().contains(q) ||
                it.answer.lowercase().contains(q)
        }
    }

    Column(
        modifier = Modifier
            .fillMaxSize()
            .verticalScroll(rememberScrollState())
            .padding(horizontal = 18.dp, vertical = 16.dp),
        verticalArrangement = Arrangement.spacedBy(12.dp),
    ) {
        X2fScreenHeader(
            title = "FAQ",
            subtitle = "Core escrow, key custody, fee, and dispute answers",
            onBack = onBack,
            badge = "${matching.size} topics",
            badgeColor = x2f.escrow,
        )

        OutlinedTextField(
            value = query,
            onValueChange = { query = it },
            singleLine = true,
            label = { Text("Search FAQ topics") },
            placeholder = { Text("Try \"multisig\", \"1%\", \"10\", or \"liens\"") },
            leadingIcon = {
                Icon(
                    imageVector = Icons.Filled.Search,
                    contentDescription = "Search",
                    tint = x2f.inkMuted,
                )
            },
            trailingIcon = {
                if (query.isNotEmpty()) {
                    IconButton(onClick = { query = "" }) {
                        Icon(
                            imageVector = Icons.Filled.Close,
                            contentDescription = "Clear search",
                            tint = x2f.inkMuted,
                        )
                    }
                }
            },
            colors = x2fTextFieldColors(),
            modifier = Modifier.fillMaxWidth(),
        )

        if (matching.isEmpty()) {
            X2fCard {
                Text(
                    text = "No matching topics for \"$query\"",
                    color = x2f.ink,
                    fontWeight = FontWeight.Bold,
                    fontSize = 15.sp,
                )
                Spacer(Modifier.height(6.dp))
                Text(
                    text = "Try a shorter keyword or reach out directly to X2F Support.",
                    color = x2f.inkMuted,
                    fontSize = 13.sp,
                )
                Spacer(Modifier.height(10.dp))
                X2fSecondaryButton(
                    text = "Clear search",
                    onClick = { query = "" },
                )
            }
        } else {
            matching.forEach { topic ->
                val isExpanded = expandedId == topic.id
                X2fCard(
                    borderColor = if (isExpanded) x2f.monero.copy(alpha = 0.5f) else null,
                    onClick = { expandedId = if (isExpanded) null else topic.id },
                ) {
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.SpaceBetween,
                    ) {
                        Column(modifier = Modifier.weight(1f).padding(end = 8.dp)) {
                            X2fBadgePill(text = topic.tag, accent = x2f.escrow)
                            Spacer(Modifier.height(6.dp))
                            Text(
                                text = topic.question,
                                color = x2f.ink,
                                fontWeight = FontWeight.Bold,
                                fontSize = 15.sp,
                            )
                        }
                        Icon(
                            imageVector = if (isExpanded) Icons.Filled.KeyboardArrowUp else Icons.Filled.KeyboardArrowDown,
                            contentDescription = if (isExpanded) "Collapse" else "Expand",
                            tint = x2f.inkMuted,
                        )
                    }
                    AnimatedVisibility(visible = isExpanded) {
                        Column {
                            Spacer(Modifier.height(10.dp))
                            HorizontalDivider(color = x2f.line.copy(alpha = 0.2f))
                            Spacer(Modifier.height(10.dp))
                            Text(
                                text = topic.answer,
                                color = x2f.ink,
                                fontSize = 14.sp,
                                lineHeight = 20.sp,
                            )
                        }
                    }
                }
            }
        }

        X2fCard(borderColor = x2f.escrow.copy(alpha = 0.4f)) {
            Row(
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(10.dp),
            ) {
                Icon(
                    imageVector = Icons.Filled.Info,
                    contentDescription = null,
                    tint = x2f.escrow,
                )
                Column(modifier = Modifier.weight(1f)) {
                    Text(
                        text = "Still have a question?",
                        color = x2f.ink,
                        fontWeight = FontWeight.Bold,
                        fontSize = 14.sp,
                    )
                    Text(
                        text = "Open a signed support ticket or check live system status.",
                        color = x2f.inkMuted,
                        fontSize = 12.sp,
                    )
                }
            }
            Spacer(Modifier.height(12.dp))
            X2fPrimaryButton(
                text = "Go to Support & Help",
                onClick = { onNavigate(DemoRoute.SUPPORT) },
            )
        }
    }
}

// ---------------------------------------------------------------------------
// 7. SetupPasswordScreen
// ---------------------------------------------------------------------------

@Composable
fun SetupPasswordScreen(
    onNavigate: (DemoRoute) -> Unit,
    onBack: () -> Unit,
) {
    val x2f = LocalX2fColors.current
    var enableLocalUnlock by remember { mutableStateOf(true) }
    var passphrase by remember { mutableStateOf("") }
    var showPassphrase by remember { mutableStateOf(false) }

    val hasLength = passphrase.length >= 10
    val hasMixed = passphrase.any { it.isUpperCase() } && passphrase.any { it.isLowerCase() }
    val hasDigitOrSymbol = passphrase.any { it.isDigit() || !it.isLetterOrDigit() }

    val strengthSteps = when {
        passphrase.isEmpty() -> 0
        passphrase.length < 6 -> 1
        !hasLength -> 2
        hasLength && (hasMixed || hasDigitOrSymbol) -> if (hasMixed && hasDigitOrSymbol && passphrase.length >= 12) 4 else 3
        else -> 2
    }

    val (strengthLabel, strengthColor) = when (strengthSteps) {
        0 -> "Enter passphrase" to x2f.inkMuted
        1 -> "Weak" to x2f.danger
        2 -> "Fair" to x2f.caution
        3 -> "Strong" to x2f.escrow
        else -> "Very strong" to x2f.good
    }

    Column(
        modifier = Modifier
            .fillMaxSize()
            .verticalScroll(rememberScrollState())
            .padding(horizontal = 18.dp, vertical = 16.dp),
        verticalArrangement = Arrangement.spacedBy(14.dp),
    ) {
        X2fScreenHeader(
            title = "Passkey & Local Unlock",
            subtitle = "Step 3 of 6 · Protect local signing keys on this device",
            onBack = onBack,
            badge = "Passkey Ready",
            badgeColor = x2f.good,
        )

        X2fCard(borderColor = x2f.good.copy(alpha = 0.45f)) {
            Row(
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(10.dp),
            ) {
                Icon(
                    imageVector = Icons.Filled.CheckCircle,
                    contentDescription = null,
                    tint = x2f.good,
                    modifier = Modifier.size(22.dp),
                )
                Column(modifier = Modifier.weight(1f)) {
                    Text(
                        text = "Hardware Passkey Bound",
                        color = x2f.ink,
                        fontWeight = FontWeight.Bold,
                        fontSize = 15.sp,
                    )
                    Text(
                        text = "Pixel 9 Pro biometric passkey is registered for passwordless sign-in.",
                        color = x2f.inkMuted,
                        fontSize = 12.sp,
                    )
                }
            }
        }

        X2fCard {
            Row(
                modifier = Modifier.fillMaxWidth(),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.SpaceBetween,
            ) {
                Column(modifier = Modifier.weight(1f).padding(end = 12.dp)) {
                    Text(
                        text = "Optional local unlock PIN / passphrase",
                        color = x2f.ink,
                        fontWeight = FontWeight.Bold,
                        fontSize = 14.sp,
                    )
                    Text(
                        text = "Adds a local encryption layer before signing 2-of-3 escrow releases.",
                        color = x2f.inkMuted,
                        fontSize = 12.sp,
                    )
                }
                Switch(
                    checked = enableLocalUnlock,
                    onCheckedChange = { enableLocalUnlock = it },
                    colors = x2fSwitchColors(),
                )
            }

            AnimatedVisibility(visible = enableLocalUnlock) {
                Column(verticalArrangement = Arrangement.spacedBy(10.dp)) {
                    Spacer(Modifier.height(6.dp))
                    OutlinedTextField(
                        value = passphrase,
                        onValueChange = { passphrase = it },
                        singleLine = true,
                        label = { Text("Device unlock passphrase") },
                        placeholder = { Text("e.g. Cedar-Harbor-92!") },
                        visualTransformation = if (showPassphrase) VisualTransformation.None else PasswordVisualTransformation(),
                        leadingIcon = {
                            Icon(
                                imageVector = Icons.Filled.Lock,
                                contentDescription = null,
                                tint = x2f.inkMuted,
                            )
                        },
                        trailingIcon = {
                            TextButton(onClick = { showPassphrase = !showPassphrase }) {
                                Text(
                                    text = if (showPassphrase) "Hide" else "Show",
                                    color = x2f.monero,
                                    fontSize = 12.sp,
                                    fontWeight = FontWeight.SemiBold,
                                )
                            }
                        },
                        colors = x2fTextFieldColors(),
                        modifier = Modifier.fillMaxWidth(),
                    )

                    // Live strength meter bar
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.SpaceBetween,
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        Text(
                            text = "Passphrase strength",
                            color = x2f.inkMuted,
                            fontSize = 12.sp,
                        )
                        Text(
                            text = strengthLabel,
                            color = strengthColor,
                            fontWeight = FontWeight.Bold,
                            fontSize = 12.sp,
                        )
                    }
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.spacedBy(6.dp),
                    ) {
                        for (segment in 1..4) {
                            Box(
                                modifier = Modifier
                                    .weight(1f)
                                    .height(6.dp)
                                    .clip(RoundedCornerShape(999.dp))
                                    .background(
                                        if (segment <= strengthSteps) strengthColor
                                        else x2f.surfaceRaised,
                                    ),
                            )
                        }
                    }

                    ChecklistHintRow(label = "At least 10 characters", met = hasLength)
                    ChecklistHintRow(label = "Uppercase & lowercase letters", met = hasMixed)
                    ChecklistHintRow(label = "Includes a number or symbol", met = hasDigitOrSymbol)
                }
            }
        }

        X2fPrimaryButton(
            text = "Continue to Payout Wallet",
            enabled = !enableLocalUnlock || strengthSteps >= 2,
            onClick = { onNavigate(DemoRoute.SETUP_WALLET) },
        )

        if (enableLocalUnlock) {
            X2fSecondaryButton(
                text = "Skip local passphrase (Passkey only)",
                onClick = { onNavigate(DemoRoute.SETUP_WALLET) },
            )
        }
    }
}

@Composable
private fun ChecklistHintRow(label: String, met: Boolean) {
    val x2f = LocalX2fColors.current
    Row(
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(8.dp),
    ) {
        Icon(
            imageVector = Icons.Filled.Check,
            contentDescription = null,
            tint = if (met) x2f.good else x2f.inkMuted.copy(alpha = 0.45f),
            modifier = Modifier.size(16.dp),
        )
        Text(
            text = label,
            color = if (met) x2f.ink else x2f.inkMuted,
            fontSize = 12.sp,
        )
    }
}

// ---------------------------------------------------------------------------
// 8. SetupPgpKeyScreen
// ---------------------------------------------------------------------------

@Composable
fun SetupPgpKeyScreen(
    onNavigate: (DemoRoute) -> Unit,
    onBack: () -> Unit,
) {
    val x2f = LocalX2fColors.current
    var pgpInput by remember { mutableStateOf("") }

    val hasValidBlock = pgpInput.contains("BEGIN PGP PUBLIC KEY BLOCK") &&
        pgpInput.contains("END PGP PUBLIC KEY BLOCK")

    Column(
        modifier = Modifier
            .fillMaxSize()
            .verticalScroll(rememberScrollState())
            .padding(horizontal = 18.dp, vertical = 16.dp),
        verticalArrangement = Arrangement.spacedBy(14.dp),
    ) {
        X2fScreenHeader(
            title = "Add PGP Public Key",
            subtitle = "Optional cryptographic identity for PGP-verified badge & sign-in",
            onBack = onBack,
            badge = if (hasValidBlock) "Key parsed" else "ASCII-armored",
            badgeColor = if (hasValidBlock) x2f.good else x2f.escrow,
        )

        X2fCard {
            Text(
                text = "Paste ASCII-armored public key",
                color = x2f.ink,
                fontWeight = FontWeight.Bold,
                fontSize = 14.sp,
            )
            Spacer(Modifier.height(8.dp))
            OutlinedTextField(
                value = pgpInput,
                onValueChange = { pgpInput = it },
                minLines = 6,
                maxLines = 9,
                textStyle = TextStyle(
                    fontFamily = FontFamily.Monospace,
                    fontSize = 12.sp,
                ),
                placeholder = {
                    Text(
                        text = "-----BEGIN PGP PUBLIC KEY BLOCK-----\n...",
                        fontFamily = FontFamily.Monospace,
                        fontSize = 12.sp,
                    )
                },
                colors = x2fTextFieldColors(),
                modifier = Modifier.fillMaxWidth(),
            )
            Spacer(Modifier.height(10.dp))
            X2fSecondaryButton(
                text = "Load demo PGP key",
                onClick = { pgpInput = DEMO_PGP_PUBLIC_KEY },
                accent = x2f.escrow,
            )
        }

        // Live parsed fingerprint preview
        X2fCard(
            borderColor = if (hasValidBlock) x2f.good.copy(alpha = 0.5f) else null,
        ) {
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Text(
                    text = "Parsed fingerprint preview",
                    color = x2f.ink,
                    fontWeight = FontWeight.Bold,
                    fontSize = 14.sp,
                )
                X2fBadgePill(
                    text = if (hasValidBlock) "Valid Ed25519" else "Waiting for key",
                    accent = if (hasValidBlock) x2f.good else x2f.inkMuted,
                )
            }
            Spacer(Modifier.height(10.dp))
            if (hasValidBlock) {
                Surface(
                    shape = RoundedCornerShape(8.dp),
                    color = x2f.surfaceRaised,
                    modifier = Modifier.fillMaxWidth(),
                ) {
                    Text(
                        text = "9F4C 2A18 7E05 B311 44C0 6E91 A20D D83B",
                        color = x2f.good,
                        fontFamily = FontFamily.Monospace,
                        fontWeight = FontWeight.Bold,
                        fontSize = 13.sp,
                        modifier = Modifier.padding(12.dp),
                    )
                }
                Spacer(Modifier.height(8.dp))
                X2fFactRow(label = "Short fingerprint", value = "9F4C 2A18 ... D83B", mono = true)
                X2fFactRow(label = "User ID", value = "you <pgp@x2f.local>", mono = true)
                X2fFactRow(label = "Key type", value = "Ed25519 / Cv25519")
            } else {
                Text(
                    text = "Paste your public key block above (or tap \"Load demo PGP key\") to inspect the parsed fingerprint before completing the decryption challenge.",
                    color = x2f.inkMuted,
                    fontSize = 13.sp,
                    lineHeight = 19.sp,
                )
            }
        }

        X2fPrimaryButton(
            text = "Continue to PGP Challenge",
            enabled = hasValidBlock,
            onClick = { onNavigate(DemoRoute.SETUP_PGP_CHALLENGE) },
        )
    }
}

// ---------------------------------------------------------------------------
// 9. SetupPgpChallengeScreen
// ---------------------------------------------------------------------------

@Composable
fun SetupPgpChallengeScreen(
    onNavigate: (DemoRoute) -> Unit,
    onBack: () -> Unit,
) {
    val x2f = LocalX2fColors.current
    val clipboard = LocalClipboardManager.current
    var copied by remember { mutableStateOf(false) }
    var decryptedToken by remember { mutableStateOf("") }
    var verified by remember { mutableStateOf(false) }
    var errorMsg by remember { mutableStateOf<String?>(null) }

    Column(
        modifier = Modifier
            .fillMaxSize()
            .verticalScroll(rememberScrollState())
            .padding(horizontal = 18.dp, vertical = 16.dp),
        verticalArrangement = Arrangement.spacedBy(14.dp),
    ) {
        X2fScreenHeader(
            title = "Verify PGP Challenge",
            subtitle = "Decrypt the one-time token with your private key",
            onBack = onBack,
            badge = if (verified) "Verified" else "9F4C ... D83B",
            badgeColor = if (verified) x2f.good else x2f.escrow,
        )

        // Encrypted challenge block
        X2fCard {
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Text(
                    text = "Encrypted PGP challenge",
                    color = x2f.ink,
                    fontWeight = FontWeight.Bold,
                    fontSize = 14.sp,
                )
                TextButton(
                    onClick = {
                        clipboard.setText(AnnotatedString(DEMO_PGP_CHALLENGE_BLOCK))
                        copied = true
                    },
                ) {
                    Text(
                        text = if (copied) "Copied ✓" else "Copy challenge",
                        color = if (copied) x2f.good else x2f.monero,
                        fontWeight = FontWeight.SemiBold,
                        fontSize = 12.sp,
                    )
                }
            }
            Spacer(Modifier.height(6.dp))
            Surface(
                shape = RoundedCornerShape(8.dp),
                color = x2f.surfaceRaised,
                modifier = Modifier.fillMaxWidth(),
            ) {
                Text(
                    text = DEMO_PGP_CHALLENGE_BLOCK,
                    color = x2f.ink,
                    fontFamily = FontFamily.Monospace,
                    fontSize = 11.sp,
                    lineHeight = 16.sp,
                    modifier = Modifier.padding(12.dp),
                )
            }
        }

        // Decrypted token input + verify button
        X2fCard(borderColor = if (verified) x2f.good.copy(alpha = 0.55f) else null) {
            Text(
                text = "Decrypted verification token",
                color = x2f.ink,
                fontWeight = FontWeight.Bold,
                fontSize = 14.sp,
            )
            Spacer(Modifier.height(8.dp))
            OutlinedTextField(
                value = decryptedToken,
                onValueChange = {
                    decryptedToken = it
                    verified = false
                    errorMsg = null
                },
                singleLine = true,
                textStyle = TextStyle(fontFamily = FontFamily.Monospace, fontSize = 13.sp),
                placeholder = { Text("X2F-PGP-VERIFY-...", fontFamily = FontFamily.Monospace) },
                colors = x2fTextFieldColors(),
                modifier = Modifier.fillMaxWidth(),
            )
            Spacer(Modifier.height(10.dp))
            X2fSecondaryButton(
                text = "Auto-fill demo signature",
                onClick = {
                    decryptedToken = DEMO_PGP_DECRYPTED_TOKEN
                    errorMsg = null
                },
                accent = x2f.escrow,
            )

            Spacer(Modifier.height(10.dp))

            // Verify PGP Key button turning green on success
            Surface(
                shape = RoundedCornerShape(10.dp),
                color = if (verified) x2f.good else x2f.monero,
                modifier = Modifier
                    .fillMaxWidth()
                    .height(48.dp)
                    .clickable(enabled = decryptedToken.isNotBlank()) {
                        if (decryptedToken.trim() == DEMO_PGP_DECRYPTED_TOKEN) {
                            verified = true
                            errorMsg = null
                        } else {
                            verified = false
                            errorMsg = "Token does not match challenge. Use \"Auto-fill demo signature\" to test."
                        }
                    },
            ) {
                Row(
                    modifier = Modifier.fillMaxSize(),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.Center,
                ) {
                    if (verified) {
                        Icon(
                            imageVector = Icons.Filled.CheckCircle,
                            contentDescription = null,
                            tint = x2f.onMonero,
                            modifier = Modifier.size(18.dp),
                        )
                        Spacer(Modifier.width(8.dp))
                    }
                    Text(
                        text = if (verified) "PGP Key Verified" else "Verify PGP Key",
                        color = x2f.onMonero,
                        fontWeight = FontWeight.Bold,
                        fontSize = 15.sp,
                    )
                }
            }
        }

        if (errorMsg != null) {
            X2fNoticeBanner(
                title = "Verification failed",
                body = errorMsg!!,
                accent = x2f.danger,
            )
        }

        if (verified) {
            X2fNoticeBanner(
                title = "PGP key pinned to your account",
                body = "Fingerprint 9F4C 2A18 ... D83B is now active. The \"PGP verified\" badge is unlocked.",
                accent = x2f.good,
            )
        }

        X2fPrimaryButton(
            text = "Continue to Payout Wallet",
            enabled = verified,
            onClick = { onNavigate(DemoRoute.SETUP_WALLET) },
        )
    }
}

// ---------------------------------------------------------------------------
// 10. SetupWalletScreen
// ---------------------------------------------------------------------------

@Composable
fun SetupWalletScreen(
    onNavigate: (DemoRoute) -> Unit,
    onBack: () -> Unit,
    /** The build's Monero network (`-Px2f.moneroNetwork`); mainnet when the build names none. */
    network: MoneroNetwork = EscrowDaemonConfig.buildNetwork(),
) {
    val x2f = LocalX2fColors.current
    var address by remember { mutableStateOf("") }
    val trimmed = address.trim()

    val isValid = isValidMoneroAddress(trimmed, network)
    val prefixes = MoneroAddressPrefixes.of(network)
    val std = prefixes.standard
    val sub = prefixes.subaddress
    val netName = network.name.lowercase(java.util.Locale.ROOT)
    val invalidBase58Chars = remember(trimmed) {
        trimmed.filter { it !in MONERO_BASE58_ALPHABET }.toSet()
    }
    val hasInvalidBase58 = invalidBase58Chars.isNotEmpty()

    val payoutPinFingerprint = remember(trimmed, isValid) {
        if (isValid) {
            computePayoutPinHash(
                tradeCode = DEMO_PAYOUT_PIN_TRADE_CODE,
                escrowAddress = DEMO_PAYOUT_PIN_ESCROW_ADDRESS,
                payoutAddress = trimmed,
            )
        } else {
            null
        }
    }

    val validationText = when {
        trimmed.isEmpty() -> "Starts with $std (primary/integrated) or $sub (subaddress), 95 or 106 Base58 chars"
        hasInvalidBase58 -> {
            val badSample = invalidBase58Chars.take(4).joinToString(", ") { ch ->
                if (ch.isWhitespace()) "space" else "'$ch'"
            }
            "Invalid Monero Base58 char(s): $badSample (0, O, I, l and symbols disallowed)"
        }
        !isValid && trimmed.firstOrNull() != std && trimmed.firstOrNull() != sub ->
            "Monero $netName addresses must start with $std or $sub"
        !isValid && trimmed.length == 106 && trimmed.firstOrNull() != prefixes.integrated ->
            "106-character integrated addresses must start with ${prefixes.integrated}"
        !isValid ->
            "Length is ${trimmed.length} (expected 95 standard/subaddress or 106 integrated)"
        trimmed.length == 106 ->
            "Valid Monero integrated address (${prefixes.integrated}...) · Base58 verified"
        trimmed.first() == sub ->
            "Valid Monero subaddress ($sub...) · Base58 verified"
        else ->
            "Valid Monero primary address ($std...) · Base58 verified"
    }

    val validationTint = when {
        isValid -> x2f.good
        trimmed.isEmpty() -> x2f.inkMuted
        hasInvalidBase58 -> x2f.danger
        else -> x2f.caution
    }

    Column(
        modifier = Modifier
            .fillMaxSize()
            .verticalScroll(rememberScrollState())
            .padding(horizontal = 18.dp, vertical = 16.dp),
        verticalArrangement = Arrangement.spacedBy(14.dp),
    ) {
        X2fScreenHeader(
            title = "Pin Payout Wallet",
            subtitle = "Step 4 of 6 · Set your personal Monero payout subaddress",
            onBack = onBack,
            badge = if (isValid) "Valid XMR" else "Required",
            badgeColor = if (isValid) x2f.good else x2f.caution,
        )

        X2fCard(
            borderColor = when {
                isValid -> x2f.good.copy(alpha = 0.55f)
                hasInvalidBase58 -> x2f.danger.copy(alpha = 0.55f)
                else -> null
            },
        ) {
            Text(
                text = "Monero payout subaddress",
                color = x2f.ink,
                fontWeight = FontWeight.Bold,
                fontSize = 14.sp,
            )
            Spacer(Modifier.height(8.dp))
            OutlinedTextField(
                value = address,
                onValueChange = { address = it },
                minLines = 3,
                maxLines = 4,
                textStyle = TextStyle(fontFamily = FontFamily.Monospace, fontSize = 12.sp),
                placeholder = { Text("$sub... or $std... (95 or 106-char Base58 Monero $netName address)", fontFamily = FontFamily.Monospace, fontSize = 12.sp) },
                colors = x2fTextFieldColors(),
                modifier = Modifier.fillMaxWidth(),
            )
            Spacer(Modifier.height(8.dp))
            Row(
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(6.dp),
            ) {
                Icon(
                    imageVector = when {
                        isValid -> Icons.Filled.CheckCircle
                        hasInvalidBase58 -> Icons.Filled.Close
                        else -> Icons.Filled.Info
                    },
                    contentDescription = null,
                    tint = validationTint,
                    modifier = Modifier.size(16.dp),
                )
                Text(
                    text = validationText,
                    color = validationTint,
                    fontSize = 12.sp,
                    fontWeight = if (isValid || hasInvalidBase58) FontWeight.SemiBold else FontWeight.Normal,
                )
            }
            Spacer(Modifier.height(10.dp))
            X2fSecondaryButton(
                text = "Paste demo subaddress",
                onClick = { address = DEMO_MONERO_SUBADDRESS },
                accent = x2f.escrow,
            )
        }

        if (payoutPinFingerprint != null) {
            X2fCard(borderColor = x2f.good.copy(alpha = 0.55f)) {
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.SpaceBetween,
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    Row(
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(6.dp),
                    ) {
                        Icon(
                            imageVector = Icons.Filled.Lock,
                            contentDescription = null,
                            tint = x2f.good,
                            modifier = Modifier.size(16.dp),
                        )
                        Text(
                            text = "On-device payout-pin fingerprint",
                            color = x2f.ink,
                            fontWeight = FontWeight.Bold,
                            fontSize = 14.sp,
                        )
                    }
                    X2fBadgePill(text = "SHA-256", accent = x2f.good)
                }
                Spacer(Modifier.height(8.dp))
                Surface(
                    shape = RoundedCornerShape(8.dp),
                    color = x2f.surfaceRaised,
                    border = BorderStroke(1.dp, x2f.good.copy(alpha = 0.30f)),
                    modifier = Modifier.fillMaxWidth(),
                ) {
                    Text(
                        text = "sha256:$payoutPinFingerprint",
                        color = x2f.ink,
                        fontFamily = FontFamily.Monospace,
                        fontSize = 11.sp,
                        lineHeight = 16.sp,
                        modifier = Modifier.padding(10.dp),
                    )
                }
                Spacer(Modifier.height(8.dp))
                X2fFactRow(label = "Domain", value = "x2f:payout-pin:v1", mono = true)
                X2fFactRow(label = "Pin context", value = DEMO_PAYOUT_PIN_TRADE_CODE, mono = true)
            }
        }

        X2fNoticeBanner(
            title = "Why your payout address is cryptographically pinned on-device",
            body = "When 2-of-3 escrow releases, your device verifies the Monero output pays this exact pinned address before co-signing. Even a compromised server cannot silently swap your payout destination, and changing it later triggers a mandatory security hold.",
            accent = x2f.escrow,
        )

        X2fPrimaryButton(
            text = "Pin payout address & continue",
            enabled = isValid,
            onClick = { onNavigate(DemoRoute.SETUP_BACKUP) },
        )
    }
}

// ---------------------------------------------------------------------------
// 11. SetupBackupScreen
// ---------------------------------------------------------------------------

@Composable
fun SetupBackupScreen(
    onNavigate: (DemoRoute) -> Unit,
    onBack: () -> Unit,
) {
    val x2f = LocalX2fColors.current
    val clipboard = LocalClipboardManager.current
    var backupPassphrase by remember { mutableStateOf("") }
    var showPass by remember { mutableStateOf(false) }
    var generatedChecksum by remember { mutableStateOf<String?>(null) }
    var checksumCopied by remember { mutableStateOf(false) }

    Column(
        modifier = Modifier
            .fillMaxSize()
            .verticalScroll(rememberScrollState())
            .padding(horizontal = 18.dp, vertical = 16.dp),
        verticalArrangement = Arrangement.spacedBy(14.dp),
    ) {
        X2fScreenHeader(
            title = "Encrypted Backup Kit",
            subtitle = "Step 5 of 6 · Export your device key share & trade digest",
            onBack = onBack,
            badge = if (generatedChecksum != null) "Kit Ready" else "AES-256-GCM",
            badgeColor = if (generatedChecksum != null) x2f.good else x2f.escrow,
        )

        X2fCard {
            Text(
                text = "What's inside your backup kit",
                color = x2f.ink,
                fontWeight = FontWeight.Bold,
                fontSize = 14.sp,
            )
            Spacer(Modifier.height(8.dp))
            X2fFactRow(label = "Device key share", value = "Encrypted Ed25519 + XMR share")
            X2fFactRow(label = "Trade history digest", value = "Signed receipt merkle root")
            X2fFactRow(label = "Payout pin proof", value = "888t...up3H attestation", mono = true)
            X2fFactRow(label = "Cipher", value = "Argon2id + AES-256-GCM", mono = true)
        }

        X2fCard {
            Text(
                text = "Backup encryption passphrase",
                color = x2f.ink,
                fontWeight = FontWeight.Bold,
                fontSize = 14.sp,
            )
            Spacer(Modifier.height(8.dp))
            OutlinedTextField(
                value = backupPassphrase,
                onValueChange = {
                    backupPassphrase = it
                    generatedChecksum = null
                    checksumCopied = false
                },
                singleLine = true,
                label = { Text("Passphrase (min 8 chars)") },
                visualTransformation = if (showPass) VisualTransformation.None else PasswordVisualTransformation(),
                leadingIcon = {
                    Icon(
                        imageVector = Icons.Filled.Lock,
                        contentDescription = null,
                        tint = x2f.inkMuted,
                    )
                },
                trailingIcon = {
                    TextButton(onClick = { showPass = !showPass }) {
                        Text(
                            text = if (showPass) "Hide" else "Show",
                            color = x2f.monero,
                            fontSize = 12.sp,
                            fontWeight = FontWeight.SemiBold,
                        )
                    }
                },
                colors = x2fTextFieldColors(),
                modifier = Modifier.fillMaxWidth(),
            )
            Spacer(Modifier.height(12.dp))
            X2fSecondaryButton(
                text = if (generatedChecksum != null) "Regenerate encrypted backup" else "Generate encrypted backup",
                onClick = {
                    if (backupPassphrase.length >= 8) {
                        val hashTail = (backupPassphrase.hashCode().toUInt()).toString(16).padStart(8, '0')
                        generatedChecksum = "7b4e 91c0 3a8f 55d2 $hashTail"
                        checksumCopied = false
                    }
                },
                accent = if (backupPassphrase.length >= 8) x2f.monero else x2f.inkMuted,
            )
        }

        if (generatedChecksum != null) {
            X2fCard(borderColor = x2f.good.copy(alpha = 0.55f)) {
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.SpaceBetween,
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    Row(
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(6.dp),
                    ) {
                        Icon(
                            imageVector = Icons.Filled.CheckCircle,
                            contentDescription = null,
                            tint = x2f.good,
                            modifier = Modifier.size(18.dp),
                        )
                        Text(
                            text = "x2f-backup-2026.enc (4.2 KB)",
                            color = x2f.good,
                            fontWeight = FontWeight.Bold,
                            fontSize = 14.sp,
                        )
                    }
                    TextButton(
                        onClick = {
                            clipboard.setText(AnnotatedString("sha256:$generatedChecksum"))
                            checksumCopied = true
                        },
                    ) {
                        Text(
                            text = if (checksumCopied) "Copied ✓" else "Copy SHA-256",
                            color = x2f.escrow,
                            fontSize = 12.sp,
                            fontWeight = FontWeight.SemiBold,
                        )
                    }
                }
                Spacer(Modifier.height(8.dp))
                Surface(
                    shape = RoundedCornerShape(8.dp),
                    color = x2f.surfaceRaised,
                    modifier = Modifier.fillMaxWidth(),
                ) {
                    Text(
                        text = "SHA-256: $generatedChecksum",
                        color = x2f.ink,
                        fontFamily = FontFamily.Monospace,
                        fontSize = 12.sp,
                        modifier = Modifier.padding(10.dp),
                    )
                }
            }
        }

        X2fPrimaryButton(
            text = "Continue to Trade Rules",
            enabled = generatedChecksum != null,
            onClick = { onNavigate(DemoRoute.SETUP_TERMS) },
        )
    }
}

// ---------------------------------------------------------------------------
// 12. SetupTermsScreen
// ---------------------------------------------------------------------------

@Composable
fun SetupTermsScreen(
    onNavigate: (DemoRoute) -> Unit,
    onBack: () -> Unit,
) {
    val x2f = LocalX2fColors.current
    var checkNoChargebacks by remember { mutableStateOf(false) }
    var checkInAppChat by remember { mutableStateOf(false) }
    var checkNonCustodial by remember { mutableStateOf(false) }
    val allAccepted = checkNoChargebacks && checkInAppChat && checkNonCustodial

    Column(
        modifier = Modifier
            .fillMaxSize()
            .verticalScroll(rememberScrollState())
            .padding(horizontal = 18.dp, vertical = 16.dp),
        verticalArrangement = Arrangement.spacedBy(14.dp),
    ) {
        X2fScreenHeader(
            title = "X2F Trading Rules",
            subtitle = "Step 6 of 6 · Plain-language rules that keep trades safe",
            onBack = onBack,
            badge = if (allAccepted) "Ready" else "3 checks",
            badgeColor = if (allAccepted) x2f.good else x2f.monero,
        )

        X2fCard {
            RuleSummaryRow(
                title = "No chargebacks",
                body = "Fiat payments must be final. Reversing a transfer after XMR release results in an immediate ban and recovery lien.",
            )
            HorizontalDivider(color = x2f.line.copy(alpha = 0.2f), modifier = Modifier.padding(vertical = 8.dp))
            RuleSummaryRow(
                title = "No third-party payments",
                body = "Only send or accept fiat from bank accounts registered in the counterparty's own name.",
            )
            HorizontalDivider(color = x2f.line.copy(alpha = 0.2f), modifier = Modifier.padding(vertical = 8.dp))
            RuleSummaryRow(
                title = "Keep chat inside X2F",
                body = "Moderators can only adjudicate disputes using messages and receipts uploaded inside the X2F Trade Room.",
            )
            HorizontalDivider(color = x2f.line.copy(alpha = 0.2f), modifier = Modifier.padding(vertical = 8.dp))
            RuleSummaryRow(
                title = "Non-custodial 2-of-3 escrow",
                body = "X2F never holds unilateral custody. Funds move only with 2-of-3 signatures after 10 Monero confirmations.",
            )
            HorizontalDivider(color = x2f.line.copy(alpha = 0.2f), modifier = Modifier.padding(vertical = 8.dp))
            RuleSummaryRow(
                title = "Dispute & appeal records",
                body = "Closed disputes and appeals may be sanitized with our internal privacy tool to remove private and confidential information and may then be used for moderator training. A case can be taken out of training at any time. Dispute and appeal records are permanently deleted 90 days after the last dispute on the trade closes, including any appeal. If a ruling left one trader owing XMR back to the other, they are kept until that debt is repaid, voided or written off, and then for 90 days more.",
            )
        }

        X2fCard(borderColor = if (allAccepted) x2f.good.copy(alpha = 0.5f) else null) {
            TermsCheckboxRow(
                checked = checkNoChargebacks,
                onCheckedChange = { checkNoChargebacks = it },
                text = "I will never initiate chargebacks or send third-party payments.",
            )
            TermsCheckboxRow(
                checked = checkInAppChat,
                onCheckedChange = { checkInAppChat = it },
                text = "I will keep trade communication and payment proofs inside X2F.",
            )
            TermsCheckboxRow(
                checked = checkNonCustodial,
                onCheckedChange = { checkNonCustodial = it },
                text = "I understand escrow is non-custodial 2-of-3 multisig and I am responsible for my backup.",
            )
        }

        X2fPrimaryButton(
            text = "I agree — finish setup",
            enabled = allAccepted,
            onClick = { onNavigate(DemoRoute.BROWSE) },
        )
    }
}

@Composable
private fun RuleSummaryRow(title: String, body: String) {
    val x2f = LocalX2fColors.current
    Column {
        Text(
            text = title,
            color = x2f.ink,
            fontWeight = FontWeight.Bold,
            fontSize = 14.sp,
        )
        Spacer(Modifier.height(2.dp))
        Text(
            text = body,
            color = x2f.inkMuted,
            fontSize = 13.sp,
            lineHeight = 19.sp,
        )
    }
}

@Composable
private fun TermsCheckboxRow(
    checked: Boolean,
    onCheckedChange: (Boolean) -> Unit,
    text: String,
) {
    val x2f = LocalX2fColors.current
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .clickable { onCheckedChange(!checked) }
            .padding(vertical = 4.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Checkbox(
            checked = checked,
            onCheckedChange = onCheckedChange,
            colors = CheckboxDefaults.colors(
                checkedColor = x2f.monero,
                uncheckedColor = x2f.line,
                checkmarkColor = x2f.onMonero,
            ),
        )
        Spacer(Modifier.width(6.dp))
        Text(
            text = text,
            color = x2f.ink,
            fontSize = 13.sp,
            lineHeight = 18.sp,
        )
    }
}

// ---------------------------------------------------------------------------
// 13. LoginApproveScreen
// ---------------------------------------------------------------------------

@Composable
fun LoginApproveScreen(
    onNavigate: (DemoRoute) -> Unit,
    onBack: () -> Unit,
) {
    val x2f = LocalX2fColors.current
    var status by remember { mutableStateOf(LoginApprovalStatus.PENDING) }

    val (badgeText, badgeColor) = when (status) {
        LoginApprovalStatus.PENDING -> "Awaiting approval" to x2f.caution
        LoginApprovalStatus.APPROVED -> "Approved" to x2f.good
        LoginApprovalStatus.DENIED -> "Denied" to x2f.danger
    }

    Column(
        modifier = Modifier
            .fillMaxSize()
            .verticalScroll(rememberScrollState())
            .padding(horizontal = 18.dp, vertical = 16.dp),
        verticalArrangement = Arrangement.spacedBy(14.dp),
    ) {
        X2fScreenHeader(
            title = "Approve Device Sign-In",
            subtitle = "Confirm this sign-in request from another device",
            onBack = onBack,
            badge = badgeText,
            badgeColor = badgeColor,
        )

        X2fCard(borderColor = badgeColor.copy(alpha = 0.55f)) {
            Row(
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(10.dp),
            ) {
                Surface(
                    shape = CircleShape,
                    color = x2f.surfaceRaised,
                    modifier = Modifier.size(42.dp),
                ) {
                    Box(contentAlignment = Alignment.Center) {
                        Icon(
                            imageVector = Icons.Filled.Person,
                            contentDescription = null,
                            tint = x2f.escrow,
                        )
                    }
                }
                Column {
                    Text(
                        text = "Pixel 9 Pro · Vancouver, CA",
                        color = x2f.ink,
                        fontWeight = FontWeight.Bold,
                        fontSize = 16.sp,
                    )
                    Text(
                        text = "Cross-device passkey handoff request",
                        color = x2f.inkMuted,
                        fontSize = 12.sp,
                    )
                }
            }

            Spacer(Modifier.height(14.dp))

            // Verification code display
            Surface(
                shape = RoundedCornerShape(12.dp),
                color = x2f.surfaceRaised,
                border = BorderStroke(1.dp, x2f.line.copy(alpha = 0.35f)),
                modifier = Modifier.fillMaxWidth(),
            ) {
                Column(
                    modifier = Modifier.padding(vertical = 16.dp, horizontal = 14.dp),
                    horizontalAlignment = Alignment.CenterHorizontally,
                ) {
                    Text(
                        text = "SHORT VERIFICATION CODE",
                        color = x2f.inkMuted,
                        fontSize = 11.sp,
                        fontWeight = FontWeight.SemiBold,
                        letterSpacing = 0.8.sp,
                    )
                    Spacer(Modifier.height(6.dp))
                    Text(
                        text = "749-281",
                        color = x2f.moneroInk,
                        fontFamily = FontFamily.Monospace,
                        fontWeight = FontWeight.Bold,
                        fontSize = 32.sp,
                        letterSpacing = 3.sp,
                    )
                    Spacer(Modifier.height(4.dp))
                    Text(
                        text = "Make sure this exact code appears on Pixel 9 Pro before approving.",
                        color = x2f.inkMuted,
                        fontSize = 12.sp,
                    )
                }
            }

            Spacer(Modifier.height(12.dp))
            X2fFactRow(label = "Client", value = "X2F Android · v0.9.4")
            X2fFactRow(label = "Network", value = "198.51.100.42", mono = true)
            X2fFactRow(label = "Expires in", value = "02:48", mono = true, valueColor = x2f.caution)
        }

        when (status) {
            LoginApprovalStatus.PENDING -> {
                X2fPrimaryButton(
                    text = "Approve sign-in (749-281)",
                    onClick = { status = LoginApprovalStatus.APPROVED },
                )
                X2fSecondaryButton(
                    text = "Deny & block request",
                    onClick = { status = LoginApprovalStatus.DENIED },
                    accent = x2f.danger,
                )
            }
            LoginApprovalStatus.APPROVED -> {
                X2fNoticeBanner(
                    title = "Sign-in approved",
                    body = "Pixel 9 Pro · Vancouver, CA now has an active session signed by your primary device.",
                    accent = x2f.good,
                )
                X2fPrimaryButton(
                    text = "View Trusted Devices",
                    onClick = { onNavigate(DemoRoute.DEVICES) },
                )
                X2fSecondaryButton(
                    text = "Reset demo request",
                    onClick = { status = LoginApprovalStatus.PENDING },
                )
            }
            LoginApprovalStatus.DENIED -> {
                X2fNoticeBanner(
                    title = "Sign-in denied",
                    body = "Request 749-281 was rejected and logged. If you did not initiate this request, review your trusted devices immediately.",
                    accent = x2f.danger,
                )
                X2fPrimaryButton(
                    text = "Review Trusted Devices",
                    onClick = { onNavigate(DemoRoute.DEVICES) },
                )
                X2fSecondaryButton(
                    text = "Reset demo request",
                    onClick = { status = LoginApprovalStatus.PENDING },
                )
            }
        }
    }
}

// ---------------------------------------------------------------------------
// 14. LoginBackupScreen
// ---------------------------------------------------------------------------

@Composable
fun LoginBackupScreen(
    onNavigate: (DemoRoute) -> Unit,
    onBack: () -> Unit,
) {
    val x2f = LocalX2fColors.current
    var wordsInput by remember { mutableStateOf("") }
    val wordCount = wordsInput.trim().split(Regex("\\s+")).filter { it.isNotEmpty() }.size
    val isComplete = wordCount == 12

    Column(
        modifier = Modifier
            .fillMaxSize()
            .verticalScroll(rememberScrollState())
            .padding(horizontal = 18.dp, vertical = 16.dp),
        verticalArrangement = Arrangement.spacedBy(14.dp),
    ) {
        X2fScreenHeader(
            title = "Backup Code Sign-In",
            subtitle = "Emergency 12-word recovery when your passkey or security key is lost",
            onBack = onBack,
            badge = "24h Hold",
            badgeColor = x2f.caution,
        )

        X2fNoticeBanner(
            title = "Hardware key recovery triggers a 24-hour security hold",
            body = "To protect your account against stolen paper backups, signing in with your 12-word emergency code places a 24h hold on payout address changes, new high-value offers, and device revocations.",
            accent = x2f.caution,
        )

        X2fCard(borderColor = if (isComplete) x2f.good.copy(alpha = 0.5f) else null) {
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Text(
                    text = "Enter your 12-word backup code",
                    color = x2f.ink,
                    fontWeight = FontWeight.Bold,
                    fontSize = 14.sp,
                )
                X2fBadgePill(
                    text = "$wordCount / 12 words",
                    accent = if (isComplete) x2f.good else x2f.inkMuted,
                )
            }
            Spacer(Modifier.height(8.dp))
            OutlinedTextField(
                value = wordsInput,
                onValueChange = { wordsInput = it },
                minLines = 3,
                maxLines = 5,
                textStyle = TextStyle(fontFamily = FontFamily.Monospace, fontSize = 13.sp),
                placeholder = {
                    Text(
                        text = "word1 word2 word3 ... word12",
                        fontFamily = FontFamily.Monospace,
                        fontSize = 13.sp,
                    )
                },
                colors = x2fTextFieldColors(),
                modifier = Modifier.fillMaxWidth(),
            )
            Spacer(Modifier.height(10.dp))
            X2fSecondaryButton(
                text = "Fill demo words",
                onClick = { wordsInput = DEMO_BACKUP_12_WORDS },
                accent = x2f.escrow,
            )
        }

        X2fPrimaryButton(
            text = "Verify backup & enter recovery hold",
            enabled = isComplete,
            onClick = { onNavigate(DemoRoute.RECOVERY_HOLD) },
        )
    }
}

// ---------------------------------------------------------------------------
// 15. DevicesScreen
// ---------------------------------------------------------------------------

@Composable
fun DevicesScreen(
    onNavigate: (DemoRoute) -> Unit,
    onBack: () -> Unit,
) {
    val x2f = LocalX2fColors.current
    val devices = remember {
        mutableStateListOf(
            TrustedDeviceItem(
                id = "dev-yubikey",
                name = "YubiKey 5C NFC · Primary",
                subtitle = "FIDO2 hardware security key · Attested",
                lastActive = "Verified 4m ago",
                isCurrent = false,
                isHardwareKey = true,
            ),
            TrustedDeviceItem(
                id = "dev-pixel",
                name = "Pixel 9 Pro · This device",
                subtitle = "Android Passkey · Vancouver, CA",
                lastActive = "Active now",
                isCurrent = true,
                isHardwareKey = false,
            ),
            TrustedDeviceItem(
                id = "dev-thinkpad",
                name = "ThinkPad Linux · Browser",
                subtitle = "WebAuthn · Firefox 132 · Vancouver, CA",
                lastActive = "Last seen 2h ago",
                isCurrent = false,
                isHardwareKey = false,
            ),
        )
    }

    var bannerTitle by remember { mutableStateOf<String?>(null) }
    var bannerBody by remember { mutableStateOf<String?>(null) }
    var bannerAccent by remember { mutableStateOf(x2f.good) }
    var addedBackupKey by remember { mutableStateOf(false) }

    Column(
        modifier = Modifier
            .fillMaxSize()
            .verticalScroll(rememberScrollState())
            .padding(horizontal = 18.dp, vertical = 16.dp),
        verticalArrangement = Arrangement.spacedBy(14.dp),
    ) {
        X2fScreenHeader(
            title = "Trusted Devices & Keys",
            subtitle = "Manage passkeys, browsers, and hardware security keys",
            onBack = onBack,
            badge = "${devices.size} active",
            badgeColor = x2f.escrow,
        )

        if (bannerTitle != null && bannerBody != null) {
            X2fNoticeBanner(
                title = bannerTitle!!,
                body = bannerBody!!,
                accent = bannerAccent,
            )
        }

        devices.forEach { device ->
            X2fCard(
                borderColor = if (device.isCurrent) x2f.escrow.copy(alpha = 0.45f) else null,
            ) {
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.SpaceBetween,
                ) {
                    Row(
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(10.dp),
                        modifier = Modifier.weight(1f),
                    ) {
                        Surface(
                            shape = CircleShape,
                            color = x2f.surfaceRaised,
                            modifier = Modifier.size(38.dp),
                        ) {
                            Box(contentAlignment = Alignment.Center) {
                                Icon(
                                    imageVector = if (device.isHardwareKey) Icons.Filled.Lock else Icons.Filled.Person,
                                    contentDescription = null,
                                    tint = if (device.isHardwareKey) x2f.monero else x2f.escrow,
                                    modifier = Modifier.size(18.dp),
                                )
                            }
                        }
                        Column {
                            Text(
                                text = device.name,
                                color = x2f.ink,
                                fontWeight = FontWeight.Bold,
                                fontSize = 14.sp,
                            )
                            Text(
                                text = device.subtitle,
                                color = x2f.inkMuted,
                                fontSize = 12.sp,
                            )
                            Text(
                                text = device.lastActive,
                                color = if (device.isCurrent) x2f.good else x2f.inkMuted,
                                fontSize = 11.sp,
                                fontWeight = FontWeight.SemiBold,
                            )
                        }
                    }

                    if (device.isCurrent) {
                        X2fBadgePill(text = "Current", accent = x2f.good)
                    } else {
                        TextButton(
                            onClick = {
                                devices.remove(device)
                                bannerTitle = "Device revoked"
                                bannerBody = "${device.name} has been removed and its active session tokens invalidated."
                                bannerAccent = x2f.danger
                            },
                        ) {
                            Icon(
                                imageVector = Icons.Filled.Delete,
                                contentDescription = "Revoke",
                                tint = x2f.danger,
                                modifier = Modifier.size(16.dp),
                            )
                            Spacer(Modifier.width(4.dp))
                            Text(
                                text = "Revoke",
                                color = x2f.danger,
                                fontWeight = FontWeight.SemiBold,
                                fontSize = 12.sp,
                            )
                        }
                    }
                }
            }
        }

        X2fPrimaryButton(
            text = if (addedBackupKey) "Add another security key" else "Add security key",
            onClick = {
                if (!addedBackupKey) {
                    addedBackupKey = true
                    devices.add(
                        TrustedDeviceItem(
                            id = "dev-backup-key",
                            name = "YubiKey 5 Nano · Backup",
                            subtitle = "FIDO2 hardware security key · Just attested",
                            lastActive = "Added just now",
                            isCurrent = false,
                            isHardwareKey = true,
                        ),
                    )
                }
                bannerTitle = "Security key added"
                bannerBody = "FIDO2 attestation verified. Having a backup hardware key prevents 24h recovery holds if your primary key is misplaced."
                bannerAccent = x2f.good
            },
        )

        X2fSecondaryButton(
            text = "View pending cross-device sign-in",
            onClick = { onNavigate(DemoRoute.LOGIN_APPROVE) },
            accent = x2f.escrow,
        )
    }
}
