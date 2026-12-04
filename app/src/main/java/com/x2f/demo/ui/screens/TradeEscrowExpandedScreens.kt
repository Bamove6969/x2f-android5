package com.x2f.demo.ui.screens

import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.Canvas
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
import androidx.compose.material.icons.filled.KeyboardArrowDown
import androidx.compose.material.icons.filled.KeyboardArrowUp
import androidx.compose.material.icons.filled.Lock
import androidx.compose.material.icons.filled.Refresh
import androidx.compose.material.icons.filled.Share
import androidx.compose.material.icons.filled.Star
import androidx.compose.material.icons.filled.Warning
import androidx.compose.material3.Checkbox
import androidx.compose.material3.CheckboxDefaults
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
import androidx.compose.runtime.LaunchedEffect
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
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.platform.LocalClipboardManager
import androidx.compose.ui.text.AnnotatedString
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.x2f.demo.model.DemoFixtures
import com.x2f.demo.model.DemoRoute
import com.x2f.demo.model.DemoTrade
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
import kotlinx.coroutines.delay
import java.util.Locale

// =============================================================================
// 1. BuyerPayScreen — Step-by-Step Fiat Payment Instructions
// =============================================================================

@Composable
fun BuyerPayScreen(
    trade: DemoTrade,
    onNavigate: (DemoRoute) -> Unit,
    onBack: () -> Unit,
) {
    val x2f = LocalX2fColors.current
    val clipboard = LocalClipboardManager.current

    var copiedField by remember { mutableStateOf<String?>(null) }
    var stepAmountCopied by remember { mutableStateOf(false) }
    var stepRecipientCopied by remember { mutableStateOf(false) }
    var stepMemoCopied by remember { mutableStateOf(false) }

    LaunchedEffect(copiedField) {
        if (copiedField != null) {
            delay(2000L)
            copiedField = null
        }
    }

    val recipientEmail = "payments@${trade.counterparty.substringBefore("_")}.example"
    val memoRef = trade.code.take(8)

    Column(
        modifier = Modifier
            .fillMaxSize()
            .background(x2f.ground)
            .verticalScroll(rememberScrollState())
            .padding(16.dp),
        verticalArrangement = Arrangement.spacedBy(14.dp),
    ) {
        X2fScreenHeader(
            title = "Send Payment",
            subtitle = "Trade ${trade.code} · ${trade.paymentMethod}",
            onBack = onBack,
            badge = "${trade.minutesLeft}m left",
            badgeColor = if (trade.minutesLeft <= 15) x2f.danger else x2f.caution,
        )

        // Hero summary card
        X2fCard(borderColor = x2f.escrow.copy(alpha = 0.45f)) {
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Text(
                    text = "SEND EXACT FIAT AMOUNT",
                    color = x2f.inkMuted,
                    fontSize = 11.sp,
                    fontWeight = FontWeight.SemiBold,
                    letterSpacing = 0.8.sp,
                )
                X2fBadgePill(text = "${trade.xmrAmount} XMR locked", accent = x2f.good)
            }
            Spacer(Modifier.height(8.dp))
            Text(
                text = trade.fiatAmount,
                color = x2f.moneroInk,
                fontFamily = FontFamily.Monospace,
                fontSize = 30.sp,
                fontWeight = FontWeight.Bold,
            )
            Spacer(Modifier.height(4.dp))
            Text(
                text = "Escrow is funded (${trade.confirmations}/10 confirmations). Complete transfer to ${trade.counterparty} before the timer expires.",
                color = x2f.inkMuted,
                fontSize = 13.sp,
                lineHeight = 18.sp,
            )
        }

        // Step-by-step instructions card
        X2fCard {
            Text(
                text = "Step-by-step instructions",
                color = x2f.ink,
                fontSize = 16.sp,
                fontWeight = FontWeight.Bold,
            )
            Spacer(Modifier.height(10.dp))

            ExpandedCopyableRow(
                stepNumber = "1",
                label = "Recipient email (${trade.paymentMethod})",
                value = recipientEmail,
                copied = copiedField == "email",
                completed = stepRecipientCopied,
                onCopy = {
                    clipboard.setText(AnnotatedString(recipientEmail))
                    copiedField = "email"
                    stepRecipientCopied = true
                },
            )
            Spacer(Modifier.height(10.dp))
            ExpandedCopyableRow(
                stepNumber = "2",
                label = "Exact amount",
                value = trade.fiatAmount,
                copied = copiedField == "amount",
                completed = stepAmountCopied,
                onCopy = {
                    clipboard.setText(AnnotatedString(trade.fiatAmount))
                    copiedField = "amount"
                    stepAmountCopied = true
                },
            )
            Spacer(Modifier.height(10.dp))
            ExpandedCopyableRow(
                stepNumber = "3",
                label = "Transfer memo / reference (do NOT mention crypto)",
                value = memoRef,
                copied = copiedField == "memo",
                completed = stepMemoCopied,
                onCopy = {
                    clipboard.setText(AnnotatedString(memoRef))
                    copiedField = "memo"
                    stepMemoCopied = true
                },
            )
        }

        // Receipt PII reminder
        X2fNoticeBanner(
            title = "ProofBlur privacy reminder",
            body = "If you share a bank receipt in the Trade Room, blur your account number, home address, and unrelated balances. X2F strips EXIF metadata automatically.",
            accent = x2f.privateInk,
        )

        X2fPrimaryButton(
            text = "I have sent ${trade.fiatAmount}",
            onClick = { onNavigate(DemoRoute.WARN_PAID) },
        )

        X2fSecondaryButton(
            text = "Open Trade Room",
            onClick = { onNavigate(DemoRoute.TRADE_ROOM) },
            accent = x2f.escrow,
        )
    }
}

// =============================================================================
// 2. BuyerPaidWaitingScreen — Marked Paid, Waiting for Seller Release
// =============================================================================

@Composable
fun BuyerPaidWaitingScreen(
    trade: DemoTrade,
    onNavigate: (DemoRoute) -> Unit,
    onBack: () -> Unit,
) {
    val x2f = LocalX2fColors.current
    var elapsedSeconds by remember(trade.code) { mutableIntStateOf(142) }
    var applyProofBlur by remember { mutableStateOf(true) }
    var receiptUploaded by remember { mutableStateOf(false) }

    LaunchedEffect(trade.code) {
        while (true) {
            delay(1000L)
            elapsedSeconds += 1
        }
    }

    val mins = elapsedSeconds / 60
    val secs = elapsedSeconds % 60
    val elapsedFormatted = String.format(Locale.US, "%02d:%02d", mins, secs)

    Column(
        modifier = Modifier
            .fillMaxSize()
            .background(x2f.ground)
            .verticalScroll(rememberScrollState())
            .padding(16.dp),
        verticalArrangement = Arrangement.spacedBy(14.dp),
    ) {
        X2fScreenHeader(
            title = "Waiting for Seller",
            subtitle = "Trade ${trade.code} · ${trade.counterparty}",
            onBack = onBack,
            badge = "Marked paid",
            badgeColor = x2f.escrow,
        )

        // Live status card
        X2fCard(borderColor = x2f.escrow.copy(alpha = 0.5f)) {
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically,
            ) {
                X2fBadgePill(
                    text = "Marked paid — waiting for seller",
                    accent = x2f.escrow,
                )
                Text(
                    text = elapsedFormatted,
                    color = x2f.moneroInk,
                    fontFamily = FontFamily.Monospace,
                    fontSize = 15.sp,
                    fontWeight = FontWeight.Bold,
                )
            }
            Spacer(Modifier.height(10.dp))
            Text(
                text = "${trade.counterparty} has been notified to check their ${trade.paymentMethod} account and co-sign the 2-of-3 release.",
                color = x2f.ink,
                fontSize = 14.sp,
                lineHeight = 20.sp,
            )
            Spacer(Modifier.height(12.dp))
            X2fFactRow(label = "Escrow locked", value = "${trade.xmrAmount} XMR", mono = true, valueColor = x2f.good)
            X2fFactRow(label = "Fiat sent", value = trade.fiatAmount, mono = true)
            X2fFactRow(label = "Confirmations", value = "${trade.confirmations}/10 blocks", mono = true)
            X2fFactRow(
                label = "Moderator standby",
                value = if (trade.modStandby) "3rd key armed" else "Standby",
                valueColor = x2f.mod,
            )
        }

        // Optional receipt upload & ProofBlur card
        X2fCard {
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Column(modifier = Modifier.weight(1f)) {
                    Text(
                        text = "Payment receipt (optional)",
                        color = x2f.ink,
                        fontSize = 15.sp,
                        fontWeight = FontWeight.SemiBold,
                    )
                    Text(
                        text = "Helps seller verify quickly and protects you in a dispute.",
                        color = x2f.inkMuted,
                        fontSize = 12.sp,
                    )
                }
                if (receiptUploaded) {
                    X2fBadgePill(text = "Attached", accent = x2f.good)
                }
            }
            Spacer(Modifier.height(12.dp))
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Column(modifier = Modifier.weight(1f)) {
                    Text(
                        text = "Auto-blur PII with ProofBlur",
                        color = x2f.ink,
                        fontSize = 14.sp,
                        fontWeight = FontWeight.Medium,
                    )
                    Text(
                        text = "Redacts bank account numbers & strips EXIF on device",
                        color = x2f.inkMuted,
                        fontSize = 12.sp,
                    )
                }
                Switch(
                    checked = applyProofBlur,
                    onCheckedChange = { applyProofBlur = it },
                    colors = SwitchDefaults.colors(
                        checkedThumbColor = x2f.onMonero,
                        checkedTrackColor = x2f.privateInk,
                        uncheckedThumbColor = x2f.inkMuted,
                        uncheckedTrackColor = x2f.surfaceRaised,
                    ),
                )
            }
            Spacer(Modifier.height(10.dp))
            if (receiptUploaded) {
                X2fNoticeBanner(
                    title = if (applyProofBlur) "Blurred receipt encrypted & attached" else "Receipt encrypted & attached",
                    body = "SHA-256 hash anchored to Trade ${trade.code}. Only ${trade.counterparty} and an assigned moderator can decrypt it.",
                    accent = x2f.good,
                )
            } else {
                X2fSecondaryButton(
                    text = if (applyProofBlur) "Upload & Blur Receipt" else "Upload Receipt",
                    onClick = { receiptUploaded = true },
                    accent = x2f.privateInk,
                )
            }
        }

        X2fPrimaryButton(
            text = "Open Trade Room",
            onClick = { onNavigate(DemoRoute.TRADE_ROOM) },
        )

        X2fSecondaryButton(
            text = "Seller unresponsive? Open Dispute",
            onClick = { onNavigate(DemoRoute.DISPUTE_OPEN) },
            accent = x2f.danger,
        )
    }
}

// =============================================================================
// 3. SellerConfirmScreen — Seller Verification Checklist Gating Release
// =============================================================================

@Composable
fun SellerConfirmScreen(
    trade: DemoTrade,
    onNavigate: (DemoRoute) -> Unit,
    onBack: () -> Unit,
) {
    val x2f = LocalX2fColors.current
    var exactAmountChecked by remember { mutableStateOf(false) }
    var senderNameChecked by remember { mutableStateOf(false) }
    var nonReversibleChecked by remember { mutableStateOf(false) }

    val allVerified = exactAmountChecked && senderNameChecked && nonReversibleChecked
    val completedCount = listOf(exactAmountChecked, senderNameChecked, nonReversibleChecked).count { it }

    Column(
        modifier = Modifier
            .fillMaxSize()
            .background(x2f.ground)
            .verticalScroll(rememberScrollState())
            .padding(16.dp),
        verticalArrangement = Arrangement.spacedBy(14.dp),
    ) {
        X2fScreenHeader(
            title = "Confirm Payment",
            subtitle = "Trade ${trade.code} · Seller verification",
            onBack = onBack,
            badge = "$completedCount/3 checked",
            badgeColor = if (allVerified) x2f.good else x2f.caution,
        )

        X2fCard {
            Text(
                text = "Expected deposit",
                color = x2f.inkMuted,
                fontSize = 12.sp,
                fontWeight = FontWeight.SemiBold,
            )
            Spacer(Modifier.height(4.dp))
            Text(
                text = trade.fiatAmount,
                color = x2f.ink,
                fontFamily = FontFamily.Monospace,
                fontSize = 26.sp,
                fontWeight = FontWeight.Bold,
            )
            Spacer(Modifier.height(8.dp))
            X2fFactRow(label = "Buyer", value = trade.counterparty)
            X2fFactRow(label = "Method", value = trade.paymentMethod)
            X2fFactRow(label = "XMR to release", value = "${trade.xmrAmount} XMR", mono = true, valueColor = x2f.moneroInk)
        }

        X2fNoticeBanner(
            title = "Verify inside your bank app directly",
            body = "Never rely on email notifications or chat screenshots alone. Log in to your bank directly before checking each item below.",
            accent = x2f.caution,
        )

        X2fCard {
            Text(
                text = "Seller verification checklist",
                color = x2f.ink,
                fontSize = 15.sp,
                fontWeight = FontWeight.Bold,
            )
            Spacer(Modifier.height(10.dp))

            ExpandedChecklistRow(
                label = "Exact amount arrived in my bank",
                detail = "Confirmed ${trade.fiatAmount} is settled in my available balance.",
                checked = exactAmountChecked,
                onToggle = { exactAmountChecked = !exactAmountChecked },
            )
            Spacer(Modifier.height(8.dp))
            ExpandedChecklistRow(
                label = "Sender name matches",
                detail = "Transfer originates from the buyer's own account, not a third party.",
                checked = senderNameChecked,
                onToggle = { senderNameChecked = !senderNameChecked },
            )
            Spacer(Modifier.height(8.dp))
            ExpandedChecklistRow(
                label = "Not a reversible hold",
                detail = "No pending clearance hold, e-cheque, or recallable credit.",
                checked = nonReversibleChecked,
                onToggle = { nonReversibleChecked = !nonReversibleChecked },
            )
        }

        X2fPrimaryButton(
            text = if (allVerified) "Continue to Release Warning" else "Check all 3 items to continue",
            onClick = { onNavigate(DemoRoute.WARN_RELEASE) },
            enabled = allVerified,
        )

        X2fSecondaryButton(
            text = "Payment missing or mismatched · Open Dispute",
            onClick = { onNavigate(DemoRoute.DISPUTE_OPEN) },
            accent = x2f.danger,
        )
    }
}

// =============================================================================
// 4. WarnReleaseScreen — Irreversible Release Warning + Hold-to-Sign
// =============================================================================

@Composable
fun WarnReleaseScreen(
    trade: DemoTrade,
    onNavigate: (DemoRoute) -> Unit,
    onBack: () -> Unit,
) {
    val x2f = LocalX2fColors.current
    var released by remember { mutableStateOf(false) }

    LaunchedEffect(released) {
        if (released) {
            delay(1400L)
            onNavigate(DemoRoute.REVIEW)
        }
    }

    Column(
        modifier = Modifier
            .fillMaxSize()
            .background(x2f.ground)
            .verticalScroll(rememberScrollState())
            .padding(16.dp),
        verticalArrangement = Arrangement.spacedBy(14.dp),
    ) {
        X2fScreenHeader(
            title = "Irreversible Release",
            subtitle = "Trade ${trade.code} · 2-of-3 co-sign",
            onBack = onBack,
            badge = "Final Step",
            badgeColor = x2f.danger,
        )

        // High-caution irreversible warning
        Surface(
            shape = RoundedCornerShape(14.dp),
            color = x2f.danger.copy(alpha = 0.14f),
            border = BorderStroke(1.5.dp, x2f.danger.copy(alpha = 0.55f)),
            modifier = Modifier.fillMaxWidth(),
        ) {
            Row(
                modifier = Modifier.padding(14.dp),
                verticalAlignment = Alignment.Top,
            ) {
                Icon(
                    imageVector = Icons.Filled.Warning,
                    contentDescription = "Warning",
                    tint = x2f.danger,
                    modifier = Modifier.size(24.dp),
                )
                Spacer(Modifier.width(10.dp))
                Column {
                    Text(
                        text = "Monero releases cannot be reversed",
                        color = x2f.danger,
                        fontWeight = FontWeight.Bold,
                        fontSize = 15.sp,
                    )
                    Spacer(Modifier.height(4.dp))
                    Text(
                        text = "Once you sign, the 2-of-3 multisig transaction broadcasts immediately to the Monero network. Neither X2F nor any moderator can claw back released XMR.",
                        color = x2f.ink,
                        fontSize = 13.sp,
                        lineHeight = 19.sp,
                    )
                }
            }
        }

        X2fNoticeBanner(
            title = "Double-check fiat settlement",
            body = "Confirm ${trade.fiatAmount} is fully settled in your bank with zero pending holds.",
            accent = x2f.caution,
        )

        // Summary facts
        X2fCard {
            Text(
                text = "Release summary",
                color = x2f.ink,
                fontSize = 15.sp,
                fontWeight = FontWeight.Bold,
            )
            Spacer(Modifier.height(8.dp))
            X2fFactRow(label = "Trade code", value = trade.code, mono = true)
            X2fFactRow(label = "Release amount", value = "${trade.xmrAmount} XMR", mono = true, valueColor = x2f.moneroInk)
            X2fFactRow(label = "Fiat settled", value = trade.fiatAmount, mono = true)
            X2fFactRow(label = "Recipient", value = trade.counterparty)
            X2fFactRow(
                label = "Payout address",
                value = "${trade.payoutAddress.take(10)}…${trade.payoutAddress.takeLast(8)}",
                mono = true,
            )
        }

        if (released) {
            X2fCard(
                borderColor = x2f.good.copy(alpha = 0.6f),
                backgroundColor = x2f.good.copy(alpha = 0.12f),
            ) {
                Row(verticalAlignment = Alignment.CenterVertically) {
                    Icon(
                        imageVector = Icons.Filled.CheckCircle,
                        contentDescription = "Broadcast",
                        tint = x2f.good,
                        modifier = Modifier.size(24.dp),
                    )
                    Spacer(Modifier.width(10.dp))
                    Column {
                        Text(
                            text = "2-of-3 Release Broadcast!",
                            color = x2f.good,
                            fontSize = 16.sp,
                            fontWeight = FontWeight.Bold,
                        )
                        Text(
                            text = "Tx 9a4f8c…e21b accepted by Monero mempool. Opening review…",
                            color = x2f.ink,
                            fontSize = 12.sp,
                            fontFamily = FontFamily.Monospace,
                        )
                    }
                }
                Spacer(Modifier.height(12.dp))
                X2fPrimaryButton(
                    text = "Continue to Review",
                    onClick = { onNavigate(DemoRoute.REVIEW) },
                )
            }
        } else {
            X2fHoldButton(
                idleLabel = "Hold to sign & release XMR",
                holdingLabel = "Signing 2-of-3 release…",
                onConfirmed = { released = true },
                accent = x2f.danger,
            )
            X2fSecondaryButton(
                text = "Go back and double-check",
                onClick = onBack,
            )
        }
    }
}

// =============================================================================
// 5. CancelRequestScreen — Mutual 2-of-3 Cancel Request Flow
// =============================================================================

@OptIn(ExperimentalLayoutApi::class)
@Composable
fun CancelRequestScreen(
    trade: DemoTrade,
    onNavigate: (DemoRoute) -> Unit,
    onBack: () -> Unit,
) {
    val x2f = LocalX2fColors.current
    val reasons = listOf("Bank limit hit", "Wrong payment method", "Changed mind")
    var selectedReason by remember { mutableStateOf(reasons.first()) }
    var note by remember { mutableStateOf("") }
    var requestSent by remember { mutableStateOf(false) }

    Column(
        modifier = Modifier
            .fillMaxSize()
            .background(x2f.ground)
            .verticalScroll(rememberScrollState())
            .padding(16.dp),
        verticalArrangement = Arrangement.spacedBy(14.dp),
    ) {
        X2fScreenHeader(
            title = "Mutual Cancel",
            subtitle = "Trade ${trade.code} · 2-of-3 co-sign refund",
            onBack = onBack,
            badge = if (requestSent) "Awaiting co-sign" else "Draft",
            badgeColor = if (requestSent) x2f.caution else x2f.escrow,
        )

        X2fCard {
            Text(
                text = "Why are you cancelling?",
                color = x2f.ink,
                fontSize = 15.sp,
                fontWeight = FontWeight.Bold,
            )
            Spacer(Modifier.height(10.dp))
            FlowRow(
                horizontalArrangement = Arrangement.spacedBy(8.dp),
                verticalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                reasons.forEach { reason ->
                    ExpandedSelectableChip(
                        label = reason,
                        selected = selectedReason == reason,
                        onClick = { if (!requestSent) selectedReason = reason },
                    )
                }
            }
            Spacer(Modifier.height(12.dp))
            OutlinedTextField(
                value = note,
                onValueChange = { if (!requestSent) note = it },
                label = { Text("Optional note to ${trade.counterparty}") },
                placeholder = { Text("e.g. Daily Interac limit reached, sorry!") },
                modifier = Modifier.fillMaxWidth(),
                minLines = 2,
                colors = expandedTextFieldColors(),
            )
        }

        // 2-of-3 mutual-sign explanation
        X2fNoticeBanner(
            title = "How 2-of-3 mutual cancel works",
            body = "Neither party can unilaterally cancel a funded escrow. When you send a cancel request, your key signs a refund transaction back to the seller. Once ${trade.counterparty} co-signs, ${trade.xmrAmount} XMR returns immediately with zero moderator delay.",
            accent = x2f.escrow,
        )

        if (requestSent) {
            X2fCard(
                borderColor = x2f.caution.copy(alpha = 0.55f),
                backgroundColor = x2f.caution.copy(alpha = 0.10f),
            ) {
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.SpaceBetween,
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    Text(
                        text = "Waiting for counterparty co-sign",
                        color = x2f.caution,
                        fontSize = 15.sp,
                        fontWeight = FontWeight.Bold,
                    )
                    X2fBadgePill(text = "1 / 2 signed", accent = x2f.caution)
                }
                Spacer(Modifier.height(6.dp))
                Text(
                    text = "Reason: $selectedReason. ${trade.counterparty} has been pinged to co-sign the refund back to escrow origin.",
                    color = x2f.ink,
                    fontSize = 13.sp,
                    lineHeight = 19.sp,
                )
                Spacer(Modifier.height(12.dp))
                X2fPrimaryButton(
                    text = "Proceed to Seller Refund",
                    onClick = { onNavigate(DemoRoute.SELLER_REFUND) },
                )
                Spacer(Modifier.height(8.dp))
                X2fSecondaryButton(
                    text = "Withdraw cancel request",
                    onClick = { requestSent = false },
                )
            }
        } else {
            X2fPrimaryButton(
                text = "Send cancel request",
                onClick = { requestSent = true },
            )
            X2fSecondaryButton(
                text = "Back to Trade Room",
                onClick = { onNavigate(DemoRoute.TRADE_ROOM) },
            )
        }
    }
}

// =============================================================================
// 6. SellerRefundScreen — Seller Refund After Cancel / Timeout
// =============================================================================

@Composable
fun SellerRefundScreen(
    trade: DemoTrade,
    onNavigate: (DemoRoute) -> Unit,
    onBack: () -> Unit,
) {
    val x2f = LocalX2fColors.current
    val clipboard = LocalClipboardManager.current
    var copied by remember { mutableStateOf(false) }

    LaunchedEffect(copied) {
        if (copied) {
            delay(2000L)
            copied = false
        }
    }

    val rawAmount = trade.xmrAmount.toDoubleOrNull() ?: 1.4500
    val networkFee = 0.0001
    val netRefund = (rawAmount - networkFee).coerceAtLeast(0.0)

    Column(
        modifier = Modifier
            .fillMaxSize()
            .background(x2f.ground)
            .verticalScroll(rememberScrollState())
            .padding(16.dp),
        verticalArrangement = Arrangement.spacedBy(14.dp),
    ) {
        X2fScreenHeader(
            title = "Seller Refund",
            subtitle = "Trade ${trade.code} · Cancel / timeout return",
            onBack = onBack,
            badge = "Co-sign ready",
            badgeColor = x2f.escrow,
        )

        // Destination refund address preview
        X2fCard {
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Text(
                    text = "Pinned refund address",
                    color = x2f.ink,
                    fontSize = 15.sp,
                    fontWeight = FontWeight.Bold,
                )
                X2fBadgePill(
                    text = if (copied) "Copied!" else "Tap to copy",
                    accent = if (copied) x2f.good else x2f.escrow,
                )
            }
            Spacer(Modifier.height(10.dp))
            Surface(
                shape = RoundedCornerShape(10.dp),
                color = x2f.surfaceRaised,
                border = BorderStroke(
                    1.dp,
                    if (copied) x2f.good.copy(alpha = 0.6f) else x2f.line.copy(alpha = 0.3f),
                ),
                modifier = Modifier
                    .fillMaxWidth()
                    .clickable {
                        clipboard.setText(AnnotatedString(trade.payoutAddress))
                        copied = true
                    },
            ) {
                Text(
                    text = trade.payoutAddress,
                    color = x2f.ink,
                    fontFamily = FontFamily.Monospace,
                    fontSize = 12.sp,
                    lineHeight = 18.sp,
                    modifier = Modifier.padding(12.dp),
                )
            }
        }

        // Network fee breakdown
        X2fCard {
            Text(
                text = "Refund breakdown",
                color = x2f.ink,
                fontSize = 15.sp,
                fontWeight = FontWeight.Bold,
            )
            Spacer(Modifier.height(8.dp))
            X2fFactRow(label = "Escrow principal", value = "${trade.xmrAmount} XMR", mono = true)
            X2fFactRow(label = "X2F platform fee", value = "0.0000 XMR (waived)", mono = true, valueColor = x2f.good)
            X2fFactRow(
                label = "Monero network fee",
                value = String.format(Locale.US, "-%.4f XMR", networkFee),
                mono = true,
                valueColor = x2f.inkMuted,
            )
            Spacer(Modifier.height(6.dp))
            Box(
                modifier = Modifier
                    .fillMaxWidth()
                    .height(1.dp)
                    .background(x2f.line.copy(alpha = 0.25f)),
            )
            Spacer(Modifier.height(6.dp))
            X2fFactRow(
                label = "Net refund to wallet",
                value = String.format(Locale.US, "%.4f XMR", netRefund),
                mono = true,
                valueColor = x2f.moneroInk,
            )
        }

        X2fHoldButton(
            idleLabel = "Hold to sign refund tx",
            holdingLabel = "Broadcasting refund tx…",
            onConfirmed = { onNavigate(DemoRoute.REFUNDED) },
            accent = x2f.monero,
        )

        X2fSecondaryButton(
            text = "Back to Trade Room",
            onClick = { onNavigate(DemoRoute.TRADE_ROOM) },
        )
    }
}

// =============================================================================
// 7. DisputeOpenScreen — Open a Dispute Form
// =============================================================================

@Composable
fun DisputeOpenScreen(
    trade: DemoTrade,
    onNavigate: (DemoRoute) -> Unit,
    onBack: () -> Unit,
) {
    val x2f = LocalX2fColors.current
    val reasonOptions = listOf(
        "Payment not received" to "Buyer marked paid, but funds never arrived in my bank.",
        "Wrong amount" to "Received amount does not match ${trade.fiatAmount}.",
        "Suspected chargeback" to "Third-party sender name or reversible transfer detected.",
        "Unresponsive" to "Counterparty stopped responding after payment window.",
    )
    var selectedReason by remember { mutableStateOf<String?>(reasonOptions.first().first) }
    var explanation by remember { mutableStateOf("") }

    Column(
        modifier = Modifier
            .fillMaxSize()
            .background(x2f.ground)
            .verticalScroll(rememberScrollState())
            .padding(16.dp),
        verticalArrangement = Arrangement.spacedBy(14.dp),
    ) {
        X2fScreenHeader(
            title = "Open a Dispute",
            subtitle = "Trade ${trade.code} · Freeze 2-of-3 escrow",
            onBack = onBack,
            badge = "Mod Standby",
            badgeColor = x2f.mod,
        )

        X2fCard {
            Text(
                text = "Select dispute reason",
                color = x2f.ink,
                fontSize = 15.sp,
                fontWeight = FontWeight.Bold,
            )
            Spacer(Modifier.height(10.dp))
            Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                reasonOptions.forEach { (title, subtitle) ->
                    val isSelected = selectedReason == title
                    Surface(
                        shape = RoundedCornerShape(12.dp),
                        color = if (isSelected) x2f.danger.copy(alpha = 0.12f) else x2f.surfaceRaised,
                        border = BorderStroke(
                            width = if (isSelected) 1.5.dp else 1.dp,
                            color = if (isSelected) x2f.danger.copy(alpha = 0.6f) else x2f.line.copy(alpha = 0.25f),
                        ),
                        modifier = Modifier
                            .fillMaxWidth()
                            .clickable { selectedReason = title },
                    ) {
                        Row(
                            modifier = Modifier.padding(12.dp),
                            verticalAlignment = Alignment.CenterVertically,
                        ) {
                            Column(modifier = Modifier.weight(1f)) {
                                Text(
                                    text = title,
                                    color = if (isSelected) x2f.danger else x2f.ink,
                                    fontWeight = FontWeight.SemiBold,
                                    fontSize = 14.sp,
                                )
                                Spacer(Modifier.height(2.dp))
                                Text(
                                    text = subtitle,
                                    color = x2f.inkMuted,
                                    fontSize = 12.sp,
                                    lineHeight = 16.sp,
                                )
                            }
                            Spacer(Modifier.width(8.dp))
                            if (isSelected) {
                                Icon(
                                    imageVector = Icons.Filled.CheckCircle,
                                    contentDescription = "Selected",
                                    tint = x2f.danger,
                                    modifier = Modifier.size(20.dp),
                                )
                            }
                        }
                    }
                }
            }
        }

        X2fCard {
            Text(
                text = "Explain what happened",
                color = x2f.ink,
                fontSize = 15.sp,
                fontWeight = FontWeight.Bold,
            )
            Spacer(Modifier.height(8.dp))
            OutlinedTextField(
                value = explanation,
                onValueChange = { explanation = it },
                label = { Text("Timeline & reference numbers") },
                placeholder = { Text("Include timestamps, bank reference IDs, or chat context…") },
                modifier = Modifier.fillMaxWidth(),
                minLines = 3,
                colors = expandedTextFieldColors(),
            )
        }

        X2fNoticeBanner(
            title = "Use ProofBlur before uploading evidence",
            body = "Redact personal account numbers and legal addresses on screenshots. Moderators only need sender name, exact amount, timestamp, and reference memo.",
            accent = x2f.privateInk,
        )

        X2fPrimaryButton(
            text = "Open Dispute & Enter Room",
            onClick = { onNavigate(DemoRoute.DISPUTE_ROOM) },
            enabled = selectedReason != null,
        )

        X2fSecondaryButton(
            text = "Cancel & return to Trade Room",
            onClick = { onNavigate(DemoRoute.TRADE_ROOM) },
        )
    }
}

// =============================================================================
// 8. AppealNoticeScreen — Round-2 Appeal Notice
// =============================================================================

@Composable
fun AppealNoticeScreen(
    trade: DemoTrade,
    onNavigate: (DemoRoute) -> Unit,
    onBack: () -> Unit,
) {
    val x2f = LocalX2fColors.current
    var acknowledged by remember { mutableStateOf(false) }
    var submitted by remember { mutableStateOf(false) }

    Column(
        modifier = Modifier
            .fillMaxSize()
            .background(x2f.ground)
            .verticalScroll(rememberScrollState())
            .padding(16.dp),
        verticalArrangement = Arrangement.spacedBy(14.dp),
    ) {
        X2fScreenHeader(
            title = "Round 2 Appeal",
            subtitle = "Trade ${trade.code} · Senior review",
            onBack = onBack,
            badge = "72h window",
            badgeColor = x2f.mod,
        )

        X2fCard(borderColor = x2f.mod.copy(alpha = 0.45f)) {
            Text(
                text = "How Round-2 appeals work",
                color = x2f.ink,
                fontSize = 16.sp,
                fontWeight = FontWeight.Bold,
            )
            Spacer(Modifier.height(10.dp))
            X2fFactRow(label = "Reviewer", value = "Senior mod (reassigned)", valueColor = x2f.mod)
            X2fFactRow(label = "Dispute window", value = "72h after trade closes", mono = true)
            X2fFactRow(label = "Appeal window", value = "72h after dispute closes (cutoff)", mono = true)
            X2fFactRow(label = "Retention", value = "Deleted 90d after close (or +90d after lien clears); training removable anytime")
            X2fFactRow(label = "Escrow status", value = "Frozen until ruling", valueColor = x2f.caution)
            X2fFactRow(label = "Finality", value = "Round 2 ruling is binding")
        }

        X2fNoticeBanner(
            title = "New evidence required",
            body = "Round-2 appeals are assigned to a different senior moderator who reviews the full encrypted chat and new proof (such as a bank video walkthrough or signed PDF statement). Appeals without new evidence are dismissed.",
            accent = x2f.mod,
        )

        X2fCard {
            ExpandedChecklistRow(
                label = "I have new evidence and understand Round 2 is final",
                detail = "A senior reviewer will re-evaluate Trade ${trade.code} within the 72-hour appeal window and co-sign the binding 2-of-3 settlement.",
                checked = acknowledged,
                onToggle = { if (!submitted) acknowledged = !acknowledged },
            )
        }

        if (submitted) {
            X2fNoticeBanner(
                title = "Round 2 Appeal Submitted",
                body = "Case escalated to Senior Mod queue. Escrow remains locked for ${trade.xmrAmount} XMR until the binding ruling is signed.",
                accent = x2f.good,
            )
            X2fPrimaryButton(
                text = "View Dispute Ruling",
                onClick = { onNavigate(DemoRoute.DISPUTE_RULING) },
            )
        } else {
            X2fPrimaryButton(
                text = "Submit Round 2 Appeal",
                onClick = { submitted = true },
                enabled = acknowledged,
            )
            X2fSecondaryButton(
                text = "Return to Dispute Ruling",
                onClick = { onNavigate(DemoRoute.DISPUTE_RULING) },
            )
        }
    }
}

// =============================================================================
// 9. LienNoticeScreen — Recovery Lien Notice
// =============================================================================

@Composable
fun LienNoticeScreen(
    trade: DemoTrade,
    onNavigate: (DemoRoute) -> Unit,
    onBack: () -> Unit,
) {
    val x2f = LocalX2fColors.current
    var showSimulation by remember { mutableStateOf(false) }

    Column(
        modifier = Modifier
            .fillMaxSize()
            .background(x2f.ground)
            .verticalScroll(rememberScrollState())
            .padding(16.dp),
        verticalArrangement = Arrangement.spacedBy(14.dp),
    ) {
        X2fScreenHeader(
            title = "Recovery Lien",
            subtitle = "Trade ${trade.code} · Post-dispute recovery",
            onBack = onBack,
            badge = "7d grace",
            badgeColor = x2f.caution,
        )

        X2fNoticeBanner(
            title = "20% automatic recovery on future trades",
            body = "A recovery lien has been recorded following a post-release chargeback ruling. After the 7-day grace window, 20% of each future released trade automatically routes to ${trade.counterparty} until the balance reaches 0.0000 XMR.",
            accent = x2f.caution,
        )

        X2fCard {
            Text(
                text = "Lien balance facts",
                color = x2f.ink,
                fontSize = 15.sp,
                fontWeight = FontWeight.Bold,
            )
            Spacer(Modifier.height(8.dp))
            X2fFactRow(label = "Origin trade", value = trade.code, mono = true)
            X2fFactRow(label = "Owed to", value = trade.counterparty)
            X2fFactRow(label = "Principal owed", value = "0.6000 XMR", mono = true, valueColor = x2f.danger)
            X2fFactRow(label = "Recovered so far", value = "0.0000 XMR", mono = true)
            X2fFactRow(label = "Auto-recovery rate", value = "20% per trade", mono = true, valueColor = x2f.caution)
            X2fFactRow(label = "Direct payoff grace", value = "7 days remaining", valueColor = x2f.good)
        }

        // Interactive simulation card
        X2fCard(
            onClick = { showSimulation = !showSimulation },
        ) {
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Text(
                    text = "Preview 20% recovery on a 1.0000 XMR trade",
                    color = x2f.ink,
                    fontSize = 14.sp,
                    fontWeight = FontWeight.SemiBold,
                    modifier = Modifier.weight(1f),
                )
                Icon(
                    imageVector = if (showSimulation) Icons.Filled.KeyboardArrowUp else Icons.Filled.KeyboardArrowDown,
                    contentDescription = "Toggle preview",
                    tint = x2f.inkMuted,
                )
            }
            if (showSimulation) {
                Spacer(Modifier.height(10.dp))
                X2fFactRow(label = "Trade release", value = "1.0000 XMR", mono = true)
                X2fFactRow(label = "Routed to lien (20%)", value = "-0.2000 XMR", mono = true, valueColor = x2f.caution)
                X2fFactRow(label = "Net to your wallet", value = "0.8000 XMR", mono = true, valueColor = x2f.good)
                X2fFactRow(label = "Remaining lien balance", value = "0.4000 XMR", mono = true)
            }
        }

        X2fPrimaryButton(
            text = "Manage Liens & Pay Off Directly",
            onClick = { onNavigate(DemoRoute.LIENS) },
        )

        X2fSecondaryButton(
            text = "Back to Trade Room",
            onClick = { onNavigate(DemoRoute.TRADE_ROOM) },
        )
    }
}

// =============================================================================
// 10. TradeTechIssueScreen — Multisig & Monero Daemon Diagnostics
// =============================================================================

@Composable
fun TradeTechIssueScreen(
    trade: DemoTrade,
    onNavigate: (DemoRoute) -> Unit,
    onBack: () -> Unit,
) {
    val x2f = LocalX2fColors.current
    val clipboard = LocalClipboardManager.current

    var syncState by remember { mutableStateOf("stale") } // "stale", "checking", "ok"
    var bundleCopied by remember { mutableStateOf(false) }

    LaunchedEffect(syncState) {
        if (syncState == "checking") {
            delay(900L)
            syncState = "ok"
        }
    }

    LaunchedEffect(bundleCopied) {
        if (bundleCopied) {
            delay(2000L)
            bundleCopied = false
        }
    }

    val debugBundle = """{"trade":"${trade.code}","multisig":"2of3_r3_ok","daemonHeight":3284912,"sync":"$syncState","piiRedacted":true}"""

    Column(
        modifier = Modifier
            .fillMaxSize()
            .background(x2f.ground)
            .verticalScroll(rememberScrollState())
            .padding(16.dp),
        verticalArrangement = Arrangement.spacedBy(14.dp),
    ) {
        X2fScreenHeader(
            title = "Technical Diagnostics",
            subtitle = "Trade ${trade.code} · Multisig & node health",
            onBack = onBack,
            badge = if (syncState == "ok") "All OK" else "Sync lag",
            badgeColor = if (syncState == "ok") x2f.good else x2f.caution,
        )

        // Multisig key-exchange status
        X2fCard {
            Text(
                text = "2-of-3 Multisig key exchange",
                color = x2f.ink,
                fontSize = 15.sp,
                fontWeight = FontWeight.Bold,
            )
            Spacer(Modifier.height(8.dp))
            X2fFactRow(label = "Round 1 (prepare)", value = "Verified · 3/3", valueColor = x2f.good)
            X2fFactRow(label = "Round 2 (make)", value = "Verified · 3/3", valueColor = x2f.good)
            X2fFactRow(label = "Round 3 (finalize)", value = "Address pinned", valueColor = x2f.good)
            X2fFactRow(
                label = "Key image sync",
                value = when (syncState) {
                    "ok" -> "Synced · 0 delta"
                    "checking" -> "Rescanning…"
                    else -> "2 blocks behind"
                },
                valueColor = when (syncState) {
                    "ok" -> x2f.good
                    "checking" -> x2f.escrow
                    else -> x2f.caution
                },
            )
        }

        // Monero daemon sync check
        X2fCard {
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Text(
                    text = "Monero daemon sync",
                    color = x2f.ink,
                    fontSize = 15.sp,
                    fontWeight = FontWeight.Bold,
                )
                Icon(
                    imageVector = Icons.Filled.Refresh,
                    contentDescription = "Refresh sync",
                    tint = x2f.escrow,
                    modifier = Modifier
                        .size(20.dp)
                        .clickable { syncState = "checking" },
                )
            }
            Spacer(Modifier.height(8.dp))
            X2fFactRow(label = "Node endpoint", value = "xmr-tor-02.x2f.onion", mono = true)
            X2fFactRow(
                label = "Block height",
                value = if (syncState == "ok") "3,284,912 / 3,284,912" else "3,284,910 / 3,284,912",
                mono = true,
            )
            X2fFactRow(
                label = "RPC latency",
                value = if (syncState == "ok") "142 ms" else "Timeout (retry)",
                mono = true,
                valueColor = if (syncState == "ok") x2f.good else x2f.caution,
            )
        }

        if (syncState == "ok") {
            X2fNoticeBanner(
                title = "Daemon & multisig sync healthy",
                body = "All 3 key images match block 3,284,912. You can safely continue signing in the Trade Room.",
                accent = x2f.good,
            )
        }

        X2fPrimaryButton(
            text = when (syncState) {
                "checking" -> "Retrying sync…"
                "ok" -> "Sync OK — Re-check Daemon"
                else -> "Retry sync"
            },
            onClick = { syncState = "checking" },
            enabled = syncState != "checking",
        )

        X2fSecondaryButton(
            text = if (bundleCopied) "Debug bundle copied!" else "Export debug bundle (redacted)",
            onClick = {
                clipboard.setText(AnnotatedString(debugBundle))
                bundleCopied = true
            },
            accent = if (bundleCopied) x2f.good else x2f.escrow,
        )

        X2fSecondaryButton(
            text = "Contact Support",
            onClick = { onNavigate(DemoRoute.SUPPORT) },
        )
    }
}

// =============================================================================
// 11. FlexOfferPostScreen — Multi-Method Flexible Offer Composer
// =============================================================================

@OptIn(ExperimentalLayoutApi::class)
@Composable
fun FlexOfferPostScreen(
    onNavigate: (DemoRoute) -> Unit,
    onBack: () -> Unit,
) {
    val x2f = LocalX2fColors.current
    val allMethods = listOf(
        "Interac e-Transfer",
        "SEPA Instant",
        "Cash by mail",
        "Gift Card",
        "Wire Transfer",
    )
    val selectedMethods = remember {
        mutableStateListOf("Interac e-Transfer", "SEPA Instant")
    }
    var marginPct by remember { mutableFloatStateOf(1.8f) }
    var volatilityGuard by remember { mutableStateOf(true) }
    var published by remember { mutableStateOf(false) }

    val computedPrice = DemoFixtures.SPOT_CAD * (1.0 + marginPct / 100.0)
    val marginSign = if (marginPct >= 0f) "+" else ""

    Column(
        modifier = Modifier
            .fillMaxSize()
            .background(x2f.ground)
            .verticalScroll(rememberScrollState())
            .padding(16.dp),
        verticalArrangement = Arrangement.spacedBy(14.dp),
    ) {
        X2fScreenHeader(
            title = "Post Flexible Offer",
            subtitle = "Accept multiple rails in one listing",
            onBack = onBack,
            badge = "${selectedMethods.size} rails",
            badgeColor = x2f.escrow,
        )

        // Multi-select payment methods
        X2fCard {
            Text(
                text = "Accepted payment methods",
                color = x2f.ink,
                fontSize = 15.sp,
                fontWeight = FontWeight.Bold,
            )
            Spacer(Modifier.height(4.dp))
            Text(
                text = "Buyers can pick any enabled rail at quote time.",
                color = x2f.inkMuted,
                fontSize = 12.sp,
            )
            Spacer(Modifier.height(10.dp))
            FlowRow(
                horizontalArrangement = Arrangement.spacedBy(8.dp),
                verticalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                allMethods.forEach { method ->
                    val isSelected = selectedMethods.contains(method)
                    ExpandedSelectableChip(
                        label = method,
                        selected = isSelected,
                        onClick = {
                            if (isSelected && selectedMethods.size > 1) {
                                selectedMethods.remove(method)
                            } else if (!isSelected) {
                                selectedMethods.add(method)
                            }
                            published = false
                        },
                    )
                }
            }
        }

        // Dynamic margin slider (-1%..+5%)
        X2fCard {
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Text(
                    text = "Dynamic margin",
                    color = x2f.ink,
                    fontSize = 15.sp,
                    fontWeight = FontWeight.Bold,
                )
                X2fBadgePill(
                    text = String.format(Locale.US, "%s%.1f%%", marginSign, marginPct),
                    accent = x2f.moneroInk,
                )
            }
            Spacer(Modifier.height(6.dp))
            Text(
                text = String.format(Locale.US, "$%.2f CAD / XMR", computedPrice),
                color = x2f.moneroInk,
                fontFamily = FontFamily.Monospace,
                fontSize = 24.sp,
                fontWeight = FontWeight.Bold,
            )
            Spacer(Modifier.height(4.dp))
            Slider(
                value = marginPct,
                onValueChange = {
                    marginPct = it
                    published = false
                },
                valueRange = -1f..5f,
                colors = SliderDefaults.colors(
                    thumbColor = x2f.monero,
                    activeTrackColor = x2f.monero,
                    inactiveTrackColor = x2f.surfaceRaised,
                ),
            )
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.SpaceBetween,
            ) {
                Text("-1.0%", color = x2f.inkMuted, fontSize = 11.sp, fontFamily = FontFamily.Monospace)
                Text(
                    String.format(Locale.US, "Spot $%.2f", DemoFixtures.SPOT_CAD),
                    color = x2f.inkMuted,
                    fontSize = 11.sp,
                    fontFamily = FontFamily.Monospace,
                )
                Text("+5.0%", color = x2f.inkMuted, fontSize = 11.sp, fontFamily = FontFamily.Monospace)
            }
        }

        // Auto-pause volatility guard toggle
        X2fCard {
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Column(modifier = Modifier.weight(1f)) {
                    Text(
                        text = "Auto-pause volatility guard",
                        color = x2f.ink,
                        fontSize = 15.sp,
                        fontWeight = FontWeight.SemiBold,
                    )
                    Text(
                        text = "Automatically pause offer if XMR spot moves >3% in 15 minutes.",
                        color = x2f.inkMuted,
                        fontSize = 12.sp,
                        lineHeight = 17.sp,
                    )
                }
                Spacer(Modifier.width(8.dp))
                Switch(
                    checked = volatilityGuard,
                    onCheckedChange = { volatilityGuard = it },
                    colors = SwitchDefaults.colors(
                        checkedThumbColor = x2f.onMonero,
                        checkedTrackColor = x2f.good,
                        uncheckedThumbColor = x2f.inkMuted,
                        uncheckedTrackColor = x2f.surfaceRaised,
                    ),
                )
            }
        }

        if (published) {
            X2fNoticeBanner(
                title = "Flexible offer published!",
                body = "Live across ${selectedMethods.joinToString(", ")} at ${String.format(Locale.US, "%s%.1f%%", marginSign, marginPct)} (${if (volatilityGuard) "volatility guard ON" else "guard OFF"}).",
                accent = x2f.good,
            )
            X2fPrimaryButton(
                text = "Preview Shareable Offer Ad",
                onClick = { onNavigate(DemoRoute.OFFER_AD) },
            )
            X2fSecondaryButton(
                text = "View My Offers",
                onClick = { onNavigate(DemoRoute.MY_OFFERS) },
            )
        } else {
            X2fPrimaryButton(
                text = "Publish Flexible Offer",
                onClick = { published = true },
            )
        }
    }
}

// =============================================================================
// 12. FlexOfferQuoteScreen — Buyer Rail Picker & Live Spread Quote
// =============================================================================

@OptIn(ExperimentalLayoutApi::class)
@Composable
fun FlexOfferQuoteScreen(
    onNavigate: (DemoRoute) -> Unit,
    onBack: () -> Unit,
) {
    val x2f = LocalX2fColors.current
    val methodSpreads = listOf(
        "Interac e-Transfer" to 1.75,
        "SEPA Instant" to 1.10,
        "Cash by mail" to 0.65,
        "Apple Gift Card" to 4.50,
    )
    val amountPresets = listOf(100, 250, 500, 1000)

    var selectedMethodIndex by remember { mutableIntStateOf(0) }
    var selectedCad by remember { mutableIntStateOf(500) }

    val (methodName, spreadPct) = methodSpreads[selectedMethodIndex]
    val rateCad = DemoFixtures.SPOT_CAD * (1.0 + spreadPct / 100.0)
    val xmrEstimate = selectedCad / rateCad

    Column(
        modifier = Modifier
            .fillMaxSize()
            .background(x2f.ground)
            .verticalScroll(rememberScrollState())
            .padding(16.dp),
        verticalArrangement = Arrangement.spacedBy(14.dp),
    ) {
        X2fScreenHeader(
            title = "Flexible Quote",
            subtitle = "northstar_xmr · Multi-rail offer",
            onBack = onBack,
            badge = String.format(Locale.US, "+%.2f%%", spreadPct),
            badgeColor = x2f.moneroInk,
        )

        // Payment rail selector
        X2fCard {
            Text(
                text = "Choose payment method",
                color = x2f.ink,
                fontSize = 15.sp,
                fontWeight = FontWeight.Bold,
            )
            Spacer(Modifier.height(10.dp))
            FlowRow(
                horizontalArrangement = Arrangement.spacedBy(8.dp),
                verticalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                methodSpreads.forEachIndexed { idx, (label, spread) ->
                    ExpandedSelectableChip(
                        label = "$label (+${String.format(Locale.US, "%.2f", spread)}%)",
                        selected = selectedMethodIndex == idx,
                        onClick = { selectedMethodIndex = idx },
                    )
                }
            }
        }

        // Trade amount selector
        X2fCard {
            Text(
                text = "Trade size (CAD)",
                color = x2f.ink,
                fontSize = 15.sp,
                fontWeight = FontWeight.Bold,
            )
            Spacer(Modifier.height(10.dp))
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                amountPresets.forEach { preset ->
                    val active = selectedCad == preset
                    Surface(
                        shape = RoundedCornerShape(10.dp),
                        color = if (active) x2f.monero.copy(alpha = 0.18f) else x2f.surfaceRaised,
                        border = BorderStroke(
                            1.dp,
                            if (active) x2f.monero else x2f.line.copy(alpha = 0.25f),
                        ),
                        modifier = Modifier
                            .weight(1f)
                            .clickable { selectedCad = preset },
                    ) {
                        Box(
                            modifier = Modifier.padding(vertical = 10.dp),
                            contentAlignment = Alignment.Center,
                        ) {
                            Text(
                                text = "$$preset",
                                color = if (active) x2f.moneroInk else x2f.ink,
                                fontWeight = FontWeight.Bold,
                                fontFamily = FontFamily.Monospace,
                                fontSize = 13.sp,
                            )
                        }
                    }
                }
            }
        }

        // Live computed quote card
        X2fCard(borderColor = x2f.escrow.copy(alpha = 0.5f)) {
            Text(
                text = "LIVE QUOTE",
                color = x2f.inkMuted,
                fontSize = 11.sp,
                fontWeight = FontWeight.SemiBold,
                letterSpacing = 0.8.sp,
            )
            Spacer(Modifier.height(6.dp))
            Text(
                text = String.format(Locale.US, "%.4f XMR", xmrEstimate),
                color = x2f.moneroInk,
                fontFamily = FontFamily.Monospace,
                fontSize = 30.sp,
                fontWeight = FontWeight.Bold,
            )
            Spacer(Modifier.height(8.dp))
            X2fFactRow(label = "Selected rail", value = methodName)
            X2fFactRow(
                label = "Quoted rate",
                value = String.format(Locale.US, "$%.2f CAD/XMR", rateCad),
                mono = true,
            )
            X2fFactRow(
                label = "Spread vs spot",
                value = String.format(Locale.US, "+%.2f%%", spreadPct),
                mono = true,
                valueColor = x2f.caution,
            )
            X2fFactRow(label = "Escrow type", value = "2-of-3 Multisig", valueColor = x2f.escrow)
        }

        X2fPrimaryButton(
            text = "Lock Quote & Fund Escrow",
            onClick = { onNavigate(DemoRoute.TRADE_FUND) },
        )
    }
}

// =============================================================================
// 13. GiftCardBrandScreen — Searchable Gift Card Brand Picker
// =============================================================================

@Composable
fun GiftCardBrandScreen(
    onNavigate: (DemoRoute) -> Unit,
    onBack: () -> Unit,
) {
    val x2f = LocalX2fColors.current
    val brands = listOf(
        Triple("Amazon.ca", "-6.5% spread", "Physical or e-code · Cash receipt preferred"),
        Triple("Apple", "-8.0% spread", "App Store & iTunes · 16-char code"),
        Triple("Steam", "-11.0% spread", "CAD wallet code · Instant redemption"),
        Triple("Uber", "-7.5% spread", "Rides & Uber Eats · Digital voucher"),
        Triple("Airbnb", "-5.5% spread", "Canadian travel balance · PIN verified"),
        Triple("Starbucks", "-9.0% spread", "Card number + 8-digit PIN"),
        Triple("Best Buy", "-6.0% spread", "Canada retail & online · Receipt required"),
        Triple("Visa Prepaid", "-4.5% spread", "Non-reloadable · Package photo required"),
    )

    var query by remember { mutableStateOf("") }
    var selectedBrand by remember { mutableStateOf<String?>(null) }

    val filtered = brands.filter { (name, _, desc) ->
        query.isBlank() ||
            name.contains(query, ignoreCase = true) ||
            desc.contains(query, ignoreCase = true)
    }

    Column(
        modifier = Modifier
            .fillMaxSize()
            .background(x2f.ground)
            .verticalScroll(rememberScrollState())
            .padding(16.dp),
        verticalArrangement = Arrangement.spacedBy(14.dp),
    ) {
        X2fScreenHeader(
            title = "Gift Card Brands",
            subtitle = "Select a brand to view typical XMR spread",
            onBack = onBack,
            badge = "${filtered.size} brands",
            badgeColor = x2f.escrow,
        )

        OutlinedTextField(
            value = query,
            onValueChange = { query = it },
            label = { Text("Search brands") },
            placeholder = { Text("Amazon.ca, Apple, Steam…") },
            singleLine = true,
            trailingIcon = {
                if (query.isNotEmpty()) {
                    Icon(
                        imageVector = Icons.Filled.Close,
                        contentDescription = "Clear search",
                        tint = x2f.inkMuted,
                        modifier = Modifier.clickable { query = "" },
                    )
                }
            },
            modifier = Modifier.fillMaxWidth(),
            colors = expandedTextFieldColors(),
        )

        Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
            filtered.forEach { (name, spread, desc) ->
                val isSelected = selectedBrand == name
                X2fCard(
                    borderColor = if (isSelected) x2f.monero else null,
                    backgroundColor = if (isSelected) x2f.monero.copy(alpha = 0.08f) else null,
                    onClick = { selectedBrand = name },
                ) {
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.SpaceBetween,
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        Column(modifier = Modifier.weight(1f)) {
                            Row(verticalAlignment = Alignment.CenterVertically) {
                                Text(
                                    text = name,
                                    color = x2f.ink,
                                    fontSize = 15.sp,
                                    fontWeight = FontWeight.Bold,
                                )
                                if (isSelected) {
                                    Spacer(Modifier.width(6.dp))
                                    Icon(
                                        imageVector = Icons.Filled.CheckCircle,
                                        contentDescription = "Selected",
                                        tint = x2f.good,
                                        modifier = Modifier.size(16.dp),
                                    )
                                }
                            }
                            Spacer(Modifier.height(2.dp))
                            Text(
                                text = desc,
                                color = x2f.inkMuted,
                                fontSize = 12.sp,
                            )
                        }
                        Spacer(Modifier.width(8.dp))
                        X2fBadgePill(text = spread, accent = x2f.moneroInk)
                    }
                }
            }
        }

        if (selectedBrand != null) {
            X2fNoticeBanner(
                title = "$selectedBrand selected",
                body = "Escrow protects both sides during gift card verification. Never scratch or reveal the code until the seller's 2-of-3 deposit has 10 confirmations.",
                accent = x2f.good,
            )
            X2fPrimaryButton(
                text = "Continue with $selectedBrand",
                onClick = { onNavigate(DemoRoute.FLEX_OFFER_QUOTE) },
            )
        }
    }
}

// =============================================================================
// 14. OfferAdScreen — Shareable Offer Ad Preview + QR & Copy Snippets
// =============================================================================

@Composable
fun OfferAdScreen(
    onNavigate: (DemoRoute) -> Unit,
    onBack: () -> Unit,
) {
    val x2f = LocalX2fColors.current
    val clipboard = LocalClipboardManager.current

    val shortCode = "x2f.to/o/northstar"
    val fullUrl = "https://$shortCode"
    val liveRate = "$252.80 CAD/XMR · +1.77%"
    val markdownSnippet = "[Buy XMR with Interac e-Transfer · $liveRate]($fullUrl) — 2-of-3 Escrow on X2F"

    var copiedKind by remember { mutableStateOf<String?>(null) }

    LaunchedEffect(copiedKind) {
        if (copiedKind != null) {
            delay(2000L)
            copiedKind = null
        }
    }

    Column(
        modifier = Modifier
            .fillMaxSize()
            .background(x2f.ground)
            .verticalScroll(rememberScrollState())
            .padding(16.dp),
        verticalArrangement = Arrangement.spacedBy(14.dp),
    ) {
        X2fScreenHeader(
            title = "Shareable Offer Ad",
            subtitle = "Embed on forums, Matrix, or PGP-signed posts",
            onBack = onBack,
            badge = "Live rate",
            badgeColor = x2f.good,
        )

        // Shareable preview card
        X2fCard(borderColor = x2f.monero.copy(alpha = 0.5f)) {
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Row(verticalAlignment = Alignment.CenterVertically) {
                    X2fAvatar(initials = "NS", accent = x2f.moneroInk)
                    Spacer(Modifier.width(10.dp))
                    Column {
                        Text(
                            text = "northstar_xmr",
                            color = x2f.ink,
                            fontWeight = FontWeight.Bold,
                            fontSize = 15.sp,
                        )
                        Text(
                            text = "342 trades · 4m avg release",
                            color = x2f.inkMuted,
                            fontSize = 12.sp,
                        )
                    }
                }
                X2fBadgePill(text = liveRate, accent = x2f.good)
            }

            Spacer(Modifier.height(16.dp))

            Box(
                modifier = Modifier.fillMaxWidth(),
                contentAlignment = Alignment.Center,
            ) {
                ExpandedOfferQrCanvas(
                    seed = shortCode,
                    modifier = Modifier.size(168.dp),
                )
            }

            Spacer(Modifier.height(14.dp))

            Surface(
                shape = RoundedCornerShape(10.dp),
                color = x2f.surfaceRaised,
                modifier = Modifier.fillMaxWidth(),
            ) {
                Row(
                    modifier = Modifier.padding(horizontal = 12.dp, vertical = 10.dp),
                    horizontalArrangement = Arrangement.SpaceBetween,
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    Text(
                        text = shortCode,
                        color = x2f.moneroInk,
                        fontFamily = FontFamily.Monospace,
                        fontWeight = FontWeight.Bold,
                        fontSize = 14.sp,
                    )
                    Icon(
                        imageVector = Icons.Filled.Share,
                        contentDescription = "Share link",
                        tint = x2f.escrow,
                        modifier = Modifier.size(18.dp),
                    )
                }
            }
        }

        // Markdown preview
        X2fCard {
            Text(
                text = "Markdown snippet",
                color = x2f.ink,
                fontSize = 14.sp,
                fontWeight = FontWeight.Bold,
            )
            Spacer(Modifier.height(8.dp))
            Surface(
                shape = RoundedCornerShape(10.dp),
                color = x2f.surfaceRaised,
                modifier = Modifier.fillMaxWidth(),
            ) {
                Text(
                    text = markdownSnippet,
                    color = x2f.ink,
                    fontFamily = FontFamily.Monospace,
                    fontSize = 12.sp,
                    lineHeight = 18.sp,
                    modifier = Modifier.padding(12.dp),
                )
            }
        }

        X2fPrimaryButton(
            text = if (copiedKind == "link") "Share link copied!" else "Copy share link",
            onClick = {
                clipboard.setText(AnnotatedString(fullUrl))
                copiedKind = "link"
            },
        )

        X2fSecondaryButton(
            text = if (copiedKind == "md") "Markdown snippet copied!" else "Copy markdown snippet",
            onClick = {
                clipboard.setText(AnnotatedString(markdownSnippet))
                copiedKind = "md"
            },
            accent = if (copiedKind == "md") x2f.good else x2f.escrow,
        )

        X2fSecondaryButton(
            text = "Back to My Offers",
            onClick = { onNavigate(DemoRoute.MY_OFFERS) },
        )
    }
}

// =============================================================================
// 15. PaymentDetailsScreen — Saved Payment Details Templates
// =============================================================================

@Composable
fun PaymentDetailsScreen(
    onNavigate: (DemoRoute) -> Unit,
    onBack: () -> Unit,
) {
    val x2f = LocalX2fColors.current
    var autoRedact by remember { mutableStateOf(true) }
    var showAddForm by remember { mutableStateOf(false) }
    var newMethod by remember { mutableStateOf("") }
    var newDetails by remember { mutableStateOf("") }

    val templates = remember {
        mutableStateListOf(
            Triple("Interac e-Transfer", "payments@northstar.example · Auto-deposit ON", "p•••••••@n••••••••.example · Auto-deposit ON"),
            Triple("SEPA Instant", "DE89 3704 0044 0532 0130 00 · Northstar Desk", "DE89 •••• •••• •••• 0130 00 · N•••••••"),
            Triple("Cash by mail", "PO Box 412, Station A, Vancouver BC V6C 2N2", "PO Box •••, Station A, Vancouver BC ••• •••"),
        )
    }

    Column(
        modifier = Modifier
            .fillMaxSize()
            .background(x2f.ground)
            .verticalScroll(rememberScrollState())
            .padding(16.dp),
        verticalArrangement = Arrangement.spacedBy(14.dp),
    ) {
        X2fScreenHeader(
            title = "Payment Details",
            subtitle = "Encrypted reusable templates for your offers",
            onBack = onBack,
            badge = "${templates.size} saved",
            badgeColor = x2f.privateInk,
        )

        // Privacy note
        X2fNoticeBanner(
            title = "Never stored in plaintext on X2F servers",
            body = "Templates are encrypted client-side before sync and revealed only inside an active funded Trade Room.",
            accent = x2f.privateInk,
        )

        // Auto-redact toggle
        X2fCard {
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Column(modifier = Modifier.weight(1f)) {
                    Text(
                        text = "Auto-redact in previews",
                        color = x2f.ink,
                        fontSize = 15.sp,
                        fontWeight = FontWeight.SemiBold,
                    )
                    Text(
                        text = "Mask IBANs, emails, and PO boxes until you tap to reveal.",
                        color = x2f.inkMuted,
                        fontSize = 12.sp,
                    )
                }
                Switch(
                    checked = autoRedact,
                    onCheckedChange = { autoRedact = it },
                    colors = SwitchDefaults.colors(
                        checkedThumbColor = x2f.onMonero,
                        checkedTrackColor = x2f.privateInk,
                        uncheckedThumbColor = x2f.inkMuted,
                        uncheckedTrackColor = x2f.surfaceRaised,
                    ),
                )
            }
        }

        // Saved templates list
        Column(verticalArrangement = Arrangement.spacedBy(10.dp)) {
            templates.forEach { (method, plain, redacted) ->
                X2fCard {
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.SpaceBetween,
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        Text(
                            text = method,
                            color = x2f.ink,
                            fontSize = 15.sp,
                            fontWeight = FontWeight.Bold,
                        )
                        Row(verticalAlignment = Alignment.CenterVertically) {
                            Icon(
                                imageVector = Icons.Filled.Lock,
                                contentDescription = "Encrypted",
                                tint = x2f.privateInk,
                                modifier = Modifier.size(14.dp),
                            )
                            Spacer(Modifier.width(4.dp))
                            Text(
                                text = "PGP sealed",
                                color = x2f.privateInk,
                                fontSize = 11.sp,
                                fontWeight = FontWeight.SemiBold,
                            )
                        }
                    }
                    Spacer(Modifier.height(6.dp))
                    Text(
                        text = if (autoRedact) redacted else plain,
                        color = x2f.inkMuted,
                        fontFamily = FontFamily.Monospace,
                        fontSize = 12.sp,
                        lineHeight = 18.sp,
                    )
                }
            }
        }

        // Add new template form
        if (showAddForm) {
            X2fCard(borderColor = x2f.escrow.copy(alpha = 0.5f)) {
                Text(
                    text = "New payment template",
                    color = x2f.ink,
                    fontSize = 15.sp,
                    fontWeight = FontWeight.Bold,
                )
                Spacer(Modifier.height(10.dp))
                OutlinedTextField(
                    value = newMethod,
                    onValueChange = { newMethod = it },
                    label = { Text("Method name") },
                    placeholder = { Text("e.g. Faster Payments (UK)") },
                    singleLine = true,
                    modifier = Modifier.fillMaxWidth(),
                    colors = expandedTextFieldColors(),
                )
                Spacer(Modifier.height(8.dp))
                OutlinedTextField(
                    value = newDetails,
                    onValueChange = { newDetails = it },
                    label = { Text("Account / instructions") },
                    placeholder = { Text("Sort code, account #, memo rules…") },
                    minLines = 2,
                    modifier = Modifier.fillMaxWidth(),
                    colors = expandedTextFieldColors(),
                )
                Spacer(Modifier.height(12.dp))
                X2fPrimaryButton(
                    text = "Encrypt & Save Template",
                    onClick = {
                        val trimmedMethod = newMethod.trim()
                        val trimmedDetails = newDetails.trim()
                        if (trimmedMethod.isNotEmpty() && trimmedDetails.isNotEmpty()) {
                            val masked = "${trimmedDetails.take(4)}••••••••${trimmedDetails.takeLast(3)}"
                            templates.add(Triple(trimmedMethod, trimmedDetails, masked))
                            newMethod = ""
                            newDetails = ""
                            showAddForm = false
                        }
                    },
                    enabled = newMethod.isNotBlank() && newDetails.isNotBlank(),
                )
                Spacer(Modifier.height(8.dp))
                X2fSecondaryButton(
                    text = "Cancel",
                    onClick = { showAddForm = false },
                )
            }
        } else {
            X2fSecondaryButton(
                text = "+ Add new payment template",
                onClick = { showAddForm = true },
                accent = x2f.escrow,
            )
        }

        X2fPrimaryButton(
            text = "Use in Post Offer",
            onClick = { onNavigate(DemoRoute.POST_OFFER) },
        )
    }
}

// =============================================================================
// 16. BecomeVendorScreen — Vendor Readiness Checklist & Toggle
// =============================================================================

@Composable
fun BecomeVendorScreen(
    onNavigate: (DemoRoute) -> Unit,
    onBack: () -> Unit,
) {
    val x2f = LocalX2fColors.current

    var securityKeyVerified by remember { mutableStateOf(true) }
    var payoutWalletPinned by remember { mutableStateOf(true) }
    var cleanTradesMet by remember { mutableStateOf(true) }
    var zeroActiveLiens by remember { mutableStateOf(true) }
    var vendorModeEnabled by remember { mutableStateOf(false) }

    val checks = listOf(securityKeyVerified, payoutWalletPinned, cleanTradesMet, zeroActiveLiens)
    val completedCount = checks.count { it }
    val allReady = completedCount == 4
    val progress by animateFloatAsState(
        targetValue = completedCount / 4f,
        label = "vendorReadiness",
    )

    Column(
        modifier = Modifier
            .fillMaxSize()
            .background(x2f.ground)
            .verticalScroll(rememberScrollState())
            .padding(16.dp),
        verticalArrangement = Arrangement.spacedBy(14.dp),
    ) {
        X2fScreenHeader(
            title = "Become a Vendor",
            subtitle = "Publish public offers & manage trade limits",
            onBack = onBack,
            badge = "$completedCount / 4 ready",
            badgeColor = if (allReady) x2f.good else x2f.caution,
        )

        // Progress card
        X2fCard(borderColor = if (allReady) x2f.good.copy(alpha = 0.5f) else x2f.escrow.copy(alpha = 0.4f)) {
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Text(
                    text = "Vendor readiness",
                    color = x2f.ink,
                    fontSize = 15.sp,
                    fontWeight = FontWeight.Bold,
                )
                Row(verticalAlignment = Alignment.CenterVertically) {
                    Icon(
                        imageVector = Icons.Filled.Star,
                        contentDescription = null,
                        tint = if (allReady) x2f.good else x2f.caution,
                        modifier = Modifier.size(16.dp),
                    )
                    Spacer(Modifier.width(4.dp))
                    Text(
                        text = "${(progress * 100).toInt()}%",
                        color = if (allReady) x2f.good else x2f.caution,
                        fontFamily = FontFamily.Monospace,
                        fontWeight = FontWeight.Bold,
                        fontSize = 14.sp,
                    )
                }
            }
            Spacer(Modifier.height(10.dp))
            Box(
                modifier = Modifier
                    .fillMaxWidth()
                    .height(10.dp)
                    .clip(RoundedCornerShape(999.dp))
                    .background(x2f.surfaceRaised),
            ) {
                Box(
                    modifier = Modifier
                        .fillMaxWidth(progress)
                        .fillMaxHeight()
                        .clip(RoundedCornerShape(999.dp))
                        .background(if (allReady) x2f.good else x2f.monero),
                )
            }
        }

        // Readiness checklist
        X2fCard {
            Text(
                text = "Requirements checklist",
                color = x2f.ink,
                fontSize = 15.sp,
                fontWeight = FontWeight.Bold,
            )
            Spacer(Modifier.height(10.dp))

            ExpandedChecklistRow(
                label = "Security key verified",
                detail = "Hardware FIDO2 passkey or PGP signing key enrolled.",
                checked = securityKeyVerified,
                onToggle = {
                    securityKeyVerified = !securityKeyVerified
                    if (!securityKeyVerified) vendorModeEnabled = false
                },
            )
            Spacer(Modifier.height(8.dp))
            ExpandedChecklistRow(
                label = "Payout wallet pinned",
                detail = "Monero subaddress verified with 24h change lock.",
                checked = payoutWalletPinned,
                onToggle = {
                    payoutWalletPinned = !payoutWalletPinned
                    if (!payoutWalletPinned) vendorModeEnabled = false
                },
            )
            Spacer(Modifier.height(8.dp))
            ExpandedChecklistRow(
                label = "5+ clean trades",
                detail = "47 completed trades · 100% release rate.",
                checked = cleanTradesMet,
                onToggle = {
                    cleanTradesMet = !cleanTradesMet
                    if (!cleanTradesMet) vendorModeEnabled = false
                },
            )
            Spacer(Modifier.height(8.dp))
            ExpandedChecklistRow(
                label = "Zero active liens",
                detail = "No unpaid dispute recovery liens on your account.",
                checked = zeroActiveLiens,
                onToggle = {
                    zeroActiveLiens = !zeroActiveLiens
                    if (!zeroActiveLiens) vendorModeEnabled = false
                },
            )
        }

        // Enable Vendor Mode toggle
        X2fCard(
            borderColor = if (vendorModeEnabled) x2f.good.copy(alpha = 0.55f) else null,
        ) {
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Column(modifier = Modifier.weight(1f)) {
                    Text(
                        text = "Enable Vendor Mode",
                        color = x2f.ink,
                        fontSize = 15.sp,
                        fontWeight = FontWeight.Bold,
                    )
                    Text(
                        text = if (allReady) {
                            "Unlock public offer listings, flexible rails, and offer ads."
                        } else {
                            "Complete all 4 checklist items to enable Vendor Mode."
                        },
                        color = x2f.inkMuted,
                        fontSize = 12.sp,
                    )
                }
                Spacer(Modifier.width(8.dp))
                Switch(
                    checked = vendorModeEnabled,
                    onCheckedChange = { if (allReady) vendorModeEnabled = it },
                    enabled = allReady,
                    colors = SwitchDefaults.colors(
                        checkedThumbColor = x2f.onMonero,
                        checkedTrackColor = x2f.good,
                        uncheckedThumbColor = x2f.inkMuted,
                        uncheckedTrackColor = x2f.surfaceRaised,
                    ),
                )
            }
        }

        if (vendorModeEnabled) {
            X2fNoticeBanner(
                title = "Vendor Mode active",
                body = "Your account can now publish standard and flexible offers to Browse.",
                accent = x2f.good,
            )
        }

        X2fPrimaryButton(
            text = "Post Your First Offer",
            onClick = { onNavigate(DemoRoute.POST_OFFER) },
            enabled = vendorModeEnabled || allReady,
        )

        X2fSecondaryButton(
            text = "Manage Payment Templates",
            onClick = { onNavigate(DemoRoute.PAYMENT_DETAILS) },
            accent = x2f.escrow,
        )
    }
}

// =============================================================================
// Private Shared Helpers (scoped to this file)
// =============================================================================

@Composable
private fun ExpandedSelectableChip(
    label: String,
    selected: Boolean,
    onClick: () -> Unit,
) {
    val x2f = LocalX2fColors.current
    Surface(
        shape = RoundedCornerShape(999.dp),
        color = if (selected) x2f.monero.copy(alpha = 0.18f) else x2f.surfaceRaised,
        border = BorderStroke(
            width = 1.dp,
            color = if (selected) x2f.monero else x2f.line.copy(alpha = 0.3f),
        ),
        modifier = Modifier.clickable(onClick = onClick),
    ) {
        Row(
            modifier = Modifier.padding(horizontal = 12.dp, vertical = 7.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            if (selected) {
                Icon(
                    imageVector = Icons.Filled.Check,
                    contentDescription = null,
                    tint = x2f.moneroInk,
                    modifier = Modifier.size(14.dp),
                )
                Spacer(Modifier.width(5.dp))
            }
            Text(
                text = label,
                color = if (selected) x2f.moneroInk else x2f.ink,
                fontSize = 12.sp,
                fontWeight = if (selected) FontWeight.Bold else FontWeight.Medium,
            )
        }
    }
}

@Composable
private fun ExpandedCopyableRow(
    stepNumber: String,
    label: String,
    value: String,
    copied: Boolean,
    completed: Boolean,
    onCopy: () -> Unit,
) {
    val x2f = LocalX2fColors.current
    Surface(
        shape = RoundedCornerShape(10.dp),
        color = x2f.surfaceRaised,
        border = BorderStroke(
            width = 1.dp,
            color = when {
                copied -> x2f.good.copy(alpha = 0.7f)
                completed -> x2f.escrow.copy(alpha = 0.45f)
                else -> x2f.line.copy(alpha = 0.25f)
            },
        ),
        modifier = Modifier
            .fillMaxWidth()
            .clickable(onClick = onCopy),
    ) {
        Row(
            modifier = Modifier.padding(12.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Box(
                modifier = Modifier
                    .size(26.dp)
                    .clip(CircleShape)
                    .background(if (completed) x2f.good.copy(alpha = 0.2f) else x2f.surface),
                contentAlignment = Alignment.Center,
            ) {
                if (completed) {
                    Icon(
                        imageVector = Icons.Filled.Check,
                        contentDescription = null,
                        tint = x2f.good,
                        modifier = Modifier.size(14.dp),
                    )
                } else {
                    Text(
                        text = stepNumber,
                        color = x2f.inkMuted,
                        fontSize = 12.sp,
                        fontWeight = FontWeight.Bold,
                    )
                }
            }
            Spacer(Modifier.width(10.dp))
            Column(modifier = Modifier.weight(1f)) {
                Text(
                    text = label,
                    color = x2f.inkMuted,
                    fontSize = 11.sp,
                )
                Spacer(Modifier.height(2.dp))
                Text(
                    text = value,
                    color = x2f.ink,
                    fontFamily = FontFamily.Monospace,
                    fontSize = 13.sp,
                    fontWeight = FontWeight.SemiBold,
                )
            }
            Spacer(Modifier.width(8.dp))
            X2fBadgePill(
                text = if (copied) "Copied!" else "Copy",
                accent = if (copied) x2f.good else x2f.moneroInk,
            )
        }
    }
}

@Composable
private fun ExpandedChecklistRow(
    label: String,
    detail: String,
    checked: Boolean,
    onToggle: () -> Unit,
) {
    val x2f = LocalX2fColors.current
    Surface(
        shape = RoundedCornerShape(10.dp),
        color = if (checked) x2f.good.copy(alpha = 0.09f) else x2f.surfaceRaised,
        border = BorderStroke(
            width = 1.dp,
            color = if (checked) x2f.good.copy(alpha = 0.45f) else x2f.line.copy(alpha = 0.25f),
        ),
        modifier = Modifier
            .fillMaxWidth()
            .clickable(onClick = onToggle),
    ) {
        Row(
            modifier = Modifier.padding(horizontal = 10.dp, vertical = 10.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Checkbox(
                checked = checked,
                onCheckedChange = { onToggle() },
                colors = CheckboxDefaults.colors(
                    checkedColor = x2f.good,
                    uncheckedColor = x2f.line,
                    checkmarkColor = x2f.onMonero,
                ),
            )
            Spacer(Modifier.width(6.dp))
            Column(modifier = Modifier.weight(1f)) {
                Text(
                    text = label,
                    color = x2f.ink,
                    fontSize = 14.sp,
                    fontWeight = FontWeight.SemiBold,
                )
                Text(
                    text = detail,
                    color = x2f.inkMuted,
                    fontSize = 12.sp,
                    lineHeight = 17.sp,
                )
            }
            Icon(
                imageVector = Icons.AutoMirrored.Filled.KeyboardArrowRight,
                contentDescription = null,
                tint = x2f.inkMuted.copy(alpha = 0.45f),
                modifier = Modifier.size(16.dp),
            )
        }
    }
}

@Composable
private fun ExpandedOfferQrCanvas(
    seed: String,
    modifier: Modifier = Modifier,
) {
    val x2f = LocalX2fColors.current
    val fg = x2f.ink
    val bg = x2f.surfaceRaised
    val accent = x2f.monero

    Surface(
        shape = RoundedCornerShape(14.dp),
        color = bg,
        border = BorderStroke(1.dp, x2f.line.copy(alpha = 0.35f)),
        modifier = modifier,
    ) {
        Canvas(
            modifier = Modifier
                .fillMaxSize()
                .padding(14.dp),
        ) {
            val grid = 15
            val cell = size.width / grid
            val hash = seed.hashCode()

            fun drawFinder(col: Int, row: Int) {
                for (r in 0..4) {
                    for (c in 0..4) {
                        val border = r == 0 || r == 4 || c == 0 || c == 4
                        val center = r == 2 && c == 2
                        if (border || center) {
                            drawRect(
                                color = if (center) accent else fg,
                                topLeft = Offset((col + c) * cell, (row + r) * cell),
                                size = Size(cell * 0.92f, cell * 0.92f),
                            )
                        }
                    }
                }
            }

            drawFinder(0, 0)
            drawFinder(grid - 5, 0)
            drawFinder(0, grid - 5)

            for (row in 0 until grid) {
                for (col in 0 until grid) {
                    val inTopLeft = row < 6 && col < 6
                    val inTopRight = row < 6 && col >= grid - 6
                    val inBottomLeft = row >= grid - 6 && col < 6
                    if (inTopLeft || inTopRight || inBottomLeft) continue

                    val bit = ((row * 31 + col * 17 + hash) ushr ((row + col) % 7)) and 1
                    if (bit == 1) {
                        drawRect(
                            color = fg,
                            topLeft = Offset(col * cell, row * cell),
                            size = Size(cell * 0.88f, cell * 0.88f),
                        )
                    }
                }
            }
        }
    }
}

@Composable
private fun expandedTextFieldColors() = OutlinedTextFieldDefaults.colors(
    focusedTextColor = LocalX2fColors.current.ink,
    unfocusedTextColor = LocalX2fColors.current.ink,
    focusedBorderColor = LocalX2fColors.current.monero,
    unfocusedBorderColor = LocalX2fColors.current.line.copy(alpha = 0.45f),
    focusedLabelColor = LocalX2fColors.current.moneroInk,
    unfocusedLabelColor = LocalX2fColors.current.inkMuted,
    cursorColor = LocalX2fColors.current.monero,
)
