package com.x2f.demo.ui.screens

import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.gestures.detectTapGestures
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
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
import androidx.compose.material.icons.filled.Add
import androidx.compose.material.icons.filled.CheckCircle
import androidx.compose.material.icons.filled.Delete
import androidx.compose.material.icons.filled.Lock
import androidx.compose.material.icons.filled.Refresh
import androidx.compose.material.icons.filled.Warning
import androidx.compose.material3.Checkbox
import androidx.compose.material3.CheckboxDefaults
import androidx.compose.material3.Icon
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.OutlinedTextFieldDefaults
import androidx.compose.material3.Surface
import androidx.compose.material3.Switch
import androidx.compose.material3.SwitchDefaults
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.platform.LocalClipboardManager
import androidx.compose.ui.text.AnnotatedString
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.x2f.demo.core.media.ProofBlurEngine
import com.x2f.demo.core.media.RedactionBox
import com.x2f.demo.core.media.RedactionSpec
import com.x2f.demo.model.DemoTrade
import com.x2f.demo.ui.components.X2fAvatar
import com.x2f.demo.ui.components.X2fBadgePill
import com.x2f.demo.ui.components.X2fCard
import com.x2f.demo.ui.components.X2fFactRow
import com.x2f.demo.ui.components.X2fNoticeBanner
import com.x2f.demo.ui.components.X2fPrimaryButton
import com.x2f.demo.ui.components.X2fScreenHeader
import com.x2f.demo.ui.components.X2fSecondaryButton
import com.x2f.demo.ui.theme.LocalX2fColors
import kotlinx.coroutines.delay

// =============================================================================
// 1. TradeFundScreen — Seller 2-of-3 Escrow Funding View
// =============================================================================

@Composable
fun TradeFundScreen(
    trade: DemoTrade,
    onFunded: () -> Unit,
    onBack: () -> Unit,
) {
    val x2f = LocalX2fColors.current
    val clipboard = LocalClipboardManager.current

    var confirmations by remember(trade.code) { mutableIntStateOf(0) }
    var copied by remember { mutableStateOf(false) }

    LaunchedEffect(copied) {
        if (copied) {
            delay(2000L)
            copied = false
        }
    }

    val progress by animateFloatAsState(
        targetValue = (confirmations.coerceIn(0, 10)) / 10f,
        label = "escrowConfirmations",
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
            title = "Fund Escrow",
            subtitle = "Trade ${trade.code} · Seller deposit",
            onBack = onBack,
            badge = "2-of-3 Escrow",
            badgeColor = x2f.escrow,
        )

        // Hero XMR amount to send
        X2fCard(borderColor = x2f.monero.copy(alpha = 0.45f)) {
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Text(
                    text = "SEND EXACT AMOUNT",
                    color = x2f.inkMuted,
                    fontSize = 11.sp,
                    fontWeight = FontWeight.SemiBold,
                    letterSpacing = 0.8.sp,
                )
                X2fBadgePill(text = trade.paymentMethod, accent = x2f.escrow)
            }
            Spacer(Modifier.height(8.dp))
            Text(
                text = "${trade.xmrAmount} XMR",
                color = x2f.moneroInk,
                fontFamily = FontFamily.Monospace,
                fontSize = 32.sp,
                fontWeight = FontWeight.Bold,
            )
            Spacer(Modifier.height(4.dp))
            Text(
                text = "Locks ${trade.fiatAmount} with ${trade.counterparty} · ${trade.minutesLeft}m window",
                color = x2f.inkMuted,
                fontSize = 13.sp,
            )
        }

        // Stylized deterministic QR pattern + monospace escrow subaddress
        X2fCard {
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Text(
                    text = "Escrow subaddress",
                    color = x2f.ink,
                    fontSize = 15.sp,
                    fontWeight = FontWeight.SemiBold,
                )
                if (copied) {
                    X2fBadgePill(text = "Copied!", accent = x2f.good)
                } else {
                    X2fBadgePill(text = "Tap to copy", accent = x2f.escrow)
                }
            }

            Spacer(Modifier.height(14.dp))

            Box(
                modifier = Modifier.fillMaxWidth(),
                contentAlignment = Alignment.Center,
            ) {
                DeterministicQrPlaceholder(
                    seed = trade.escrowAddress,
                    modifier = Modifier.size(168.dp),
                )
            }

            Spacer(Modifier.height(14.dp))

            Surface(
                shape = RoundedCornerShape(10.dp),
                color = x2f.surfaceRaised,
                border = BorderStroke(
                    width = 1.dp,
                    color = if (copied) x2f.good.copy(alpha = 0.6f) else x2f.line.copy(alpha = 0.3f),
                ),
                modifier = Modifier
                    .fillMaxWidth()
                    .clickable {
                        clipboard.setText(AnnotatedString(trade.escrowAddress))
                        copied = true
                    },
            ) {
                Column(modifier = Modifier.padding(12.dp)) {
                    Text(
                        text = trade.escrowAddress,
                        color = x2f.ink,
                        fontFamily = FontFamily.Monospace,
                        fontSize = 12.sp,
                        lineHeight = 18.sp,
                    )
                    Spacer(Modifier.height(8.dp))
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.SpaceBetween,
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        Text(
                            text = "Single-use multisig deposit address",
                            color = x2f.inkMuted,
                            fontSize = 11.sp,
                        )
                        Text(
                            text = if (copied) "Copied to clipboard" else "Copy address",
                            color = if (copied) x2f.good else x2f.moneroInk,
                            fontSize = 12.sp,
                            fontWeight = FontWeight.SemiBold,
                        )
                    }
                }
            }
        }

        // Live confirmation progress bar (0/10 -> 10/10)
        X2fCard(
            borderColor = if (confirmations >= 10) x2f.good.copy(alpha = 0.55f) else x2f.escrow.copy(alpha = 0.4f),
        ) {
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Text(
                    text = "On-chain confirmations",
                    color = x2f.ink,
                    fontSize = 15.sp,
                    fontWeight = FontWeight.SemiBold,
                )
                X2fBadgePill(
                    text = "$confirmations/10",
                    accent = if (confirmations >= 10) x2f.good else x2f.escrow,
                )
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
                        .background(if (confirmations >= 10) x2f.good else x2f.escrow),
                )
            }

            Spacer(Modifier.height(8.dp))

            Text(
                text = when {
                    confirmations == 0 -> "Waiting for Monero mempool broadcast (~2 min per block)."
                    confirmations < 10 -> "Deposit detected · ${10 - confirmations} block(s) remaining before buyer is notified."
                    else -> "Escrow fully confirmed (10/10). Ready to proceed to Trade Room."
                },
                color = if (confirmations >= 10) x2f.good else x2f.inkMuted,
                fontSize = 13.sp,
                lineHeight = 19.sp,
            )

            Spacer(Modifier.height(14.dp))

            X2fSecondaryButton(
                text = if (confirmations < 10) "+ Simulate block confirmation" else "10/10 confirmations reached",
                accent = if (confirmations < 10) x2f.escrow else x2f.good,
                onClick = {
                    if (confirmations < 10) {
                        confirmations += 1
                    }
                },
            )

            Spacer(Modifier.height(10.dp))

            X2fPrimaryButton(
                text = if (confirmations >= 10) "Continue to Trade Room" else "Instant 10/10 Demo",
                onClick = {
                    confirmations = 10
                    onFunded()
                },
            )
        }

        Spacer(Modifier.height(16.dp))
    }
}

@Composable
private fun DeterministicQrPlaceholder(
    seed: String,
    modifier: Modifier = Modifier,
) {
    Surface(
        shape = RoundedCornerShape(14.dp),
        color = Color(0xFFFFFFFF),
        border = BorderStroke(1.dp, Color(0xFFD0D5DD)),
        modifier = modifier,
    ) {
        Canvas(
            modifier = Modifier
                .fillMaxSize()
                .padding(12.dp),
        ) {
            val grid = 21
            val cell = size.width / grid
            val dark = Color(0xFF12161C)
            val hash = seed.hashCode()

            fun isFinderArea(r: Int, c: Int): Boolean {
                val topLeft = r < 7 && c < 7
                val topRight = r < 7 && c >= grid - 7
                val bottomLeft = r >= grid - 7 && c < 7
                return topLeft || topRight || bottomLeft
            }

            fun drawFinder(startRow: Int, startCol: Int) {
                for (r in 0 until 7) {
                    for (c in 0 until 7) {
                        val isOuter = r == 0 || r == 6 || c == 0 || c == 6
                        val isCenter = r in 2..4 && c in 2..4
                        if (isOuter || isCenter) {
                            drawRect(
                                color = dark,
                                topLeft = Offset((startCol + c) * cell, (startRow + r) * cell),
                                size = Size(cell, cell),
                            )
                        }
                    }
                }
            }

            drawFinder(0, 0)
            drawFinder(0, grid - 7)
            drawFinder(grid - 7, 0)

            for (r in 0 until grid) {
                for (c in 0 until grid) {
                    if (isFinderArea(r, c)) continue
                    val mix = ((r * 31 + c * 17) xor hash) * 1103515245 + 12345
                    val filled = ((mix ushr 16) and 0x7FFF) % 100 < 48
                    if (filled) {
                        drawRect(
                            color = dark,
                            topLeft = Offset(c * cell, r * cell),
                            size = Size(cell, cell),
                        )
                    }
                }
            }
        }
    }
}

// =============================================================================
// 2. WarnPaidScreen — X2F Approved Warn-IvePaid Safety Gate
// =============================================================================

@Composable
fun WarnPaidScreen(
    trade: DemoTrade,
    onConfirmPaid: () -> Unit,
    onBack: () -> Unit,
) {
    val x2f = LocalX2fColors.current
    var sentFromBank by remember { mutableStateOf(false) }
    var matchedDetails by remember { mutableStateOf(false) }
    val allChecked = sentFromBank && matchedDetails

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
            subtitle = "Trade ${trade.code} · ${trade.fiatAmount}",
            onBack = onBack,
            badge = "Safety check",
            badgeColor = x2f.caution,
        )

        // Caution amber warning banner
        Surface(
            shape = RoundedCornerShape(14.dp),
            color = x2f.caution.copy(alpha = 0.14f),
            border = BorderStroke(1.dp, x2f.caution.copy(alpha = 0.5f)),
            modifier = Modifier.fillMaxWidth(),
        ) {
            Row(
                modifier = Modifier.padding(14.dp),
                verticalAlignment = Alignment.Top,
            ) {
                Icon(
                    imageVector = Icons.Default.Warning,
                    contentDescription = "Warning",
                    tint = x2f.caution,
                    modifier = Modifier.size(22.dp),
                )
                Spacer(Modifier.width(10.dp))
                Column {
                    Text(
                        text = "Only mark paid after your payment has actually left your bank",
                        color = x2f.caution,
                        fontWeight = FontWeight.Bold,
                        fontSize = 14.sp,
                        lineHeight = 20.sp,
                    )
                    Spacer(Modifier.height(4.dp))
                    Text(
                        text = "Prematurely marking a trade paid locks the seller's XMR and can result in a lost dispute or account restriction.",
                        color = x2f.ink,
                        fontSize = 13.sp,
                        lineHeight = 19.sp,
                    )
                }
            }
        }

        // Trade summary facts
        X2fCard {
            Text(
                text = "Payment summary",
                color = x2f.ink,
                fontSize = 15.sp,
                fontWeight = FontWeight.SemiBold,
            )
            Spacer(Modifier.height(8.dp))
            X2fFactRow("Fiat amount", trade.fiatAmount, mono = true, valueColor = x2f.moneroInk)
            X2fFactRow("Payment rail", trade.paymentMethod)
            X2fFactRow("Recipient", trade.counterparty)
            X2fFactRow("Reference code", trade.code, mono = true)
            X2fFactRow("Escrow locked", "${trade.xmrAmount} XMR", mono = true, valueColor = x2f.escrow)
        }

        // 2-item safety checklist
        X2fCard(borderColor = if (allChecked) x2f.good.copy(alpha = 0.5f) else x2f.line.copy(alpha = 0.35f)) {
            Text(
                text = "Required safety checklist",
                color = x2f.ink,
                fontSize = 15.sp,
                fontWeight = FontWeight.SemiBold,
            )
            Spacer(Modifier.height(4.dp))
            Text(
                text = "Confirm both items before notifying ${trade.counterparty}.",
                color = x2f.inkMuted,
                fontSize = 12.sp,
            )
            Spacer(Modifier.height(10.dp))

            SafetyCheckItem(
                checked = sentFromBank,
                onCheckedChange = { sentFromBank = it },
                title = "Payment has left my bank account",
                subtitle = "I completed the ${trade.paymentMethod} transfer for ${trade.fiatAmount} and did not just schedule or draft it.",
            )

            Box(
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(vertical = 8.dp)
                    .height(1.dp)
                    .background(x2f.line.copy(alpha = 0.22f)),
            )

            SafetyCheckItem(
                checked = matchedDetails,
                onCheckedChange = { matchedDetails = it },
                title = "Exact details & clean memo used",
                subtitle = "I used reference ${trade.code} with no Monero, XMR, or crypto keywords in the transfer note.",
            )
        }

        X2fPrimaryButton(
            text = "Confirm I've paid",
            onClick = onConfirmPaid,
            enabled = allChecked,
        )

        if (!allChecked) {
            Text(
                text = "Complete both checklist items above to enable confirmation.",
                color = x2f.inkMuted,
                fontSize = 12.sp,
                textAlign = TextAlign.Center,
                modifier = Modifier.fillMaxWidth(),
            )
        }

        X2fSecondaryButton(
            text = "Back to Trade Room",
            onClick = onBack,
        )

        Spacer(Modifier.height(16.dp))
    }
}

@Composable
private fun SafetyCheckItem(
    checked: Boolean,
    onCheckedChange: (Boolean) -> Unit,
    title: String,
    subtitle: String,
) {
    val x2f = LocalX2fColors.current
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .clip(RoundedCornerShape(10.dp))
            .clickable { onCheckedChange(!checked) }
            .padding(vertical = 4.dp),
        verticalAlignment = Alignment.Top,
    ) {
        Checkbox(
            checked = checked,
            onCheckedChange = onCheckedChange,
            colors = CheckboxDefaults.colors(
                checkedColor = x2f.monero,
                checkmarkColor = x2f.onMonero,
                uncheckedColor = x2f.line,
            ),
        )
        Spacer(Modifier.width(6.dp))
        Column(modifier = Modifier.padding(top = 6.dp)) {
            Text(
                text = title,
                color = x2f.ink,
                fontSize = 14.sp,
                fontWeight = FontWeight.SemiBold,
            )
            Spacer(Modifier.height(2.dp))
            Text(
                text = subtitle,
                color = x2f.inkMuted,
                fontSize = 12.sp,
                lineHeight = 18.sp,
            )
        }
    }
}

// =============================================================================
// 3. DisputeRoomScreen — Mod Purple Header + ProofBlur Interactive Card
// =============================================================================

@Composable
fun DisputeRoomScreen(
    trade: DemoTrade,
    onOpenRuling: () -> Unit,
    onBack: () -> Unit,
) {
    val x2f = LocalX2fColors.current
    var blurPii by remember { mutableStateOf(true) }
    var redactionBoxes by remember { mutableStateOf(DefaultPiiRedactionBoxes) }
    val redactionSpec = remember(redactionBoxes) { RedactionSpec(boxes = redactionBoxes) }
    val redactionCount = redactionSpec.boxes.size

    fun updateBlurPii(enabled: Boolean) {
        blurPii = enabled
        redactionBoxes = togglePiiPresetBoxes(redactionBoxes, enablePii = enabled)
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
            title = "Dispute Room",
            subtitle = "Trade ${trade.code} · ${trade.xmrAmount} XMR",
            onBack = onBack,
            badge = "Dispute",
            badgeColor = x2f.mod,
        )

        // Mod purple dispute header card
        X2fCard(
            borderColor = x2f.mod.copy(alpha = 0.55f),
            backgroundColor = x2f.mod.copy(alpha = 0.12f),
        ) {
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically,
            ) {
                X2fBadgePill(text = "Moderator assigned · Round 1", accent = x2f.mod)
                Text(
                    text = "2-of-3 frozen",
                    color = x2f.mod,
                    fontFamily = FontFamily.Monospace,
                    fontSize = 11.sp,
                    fontWeight = FontWeight.SemiBold,
                )
            }
            Spacer(Modifier.height(12.dp))
            Row(verticalAlignment = Alignment.CenterVertically) {
                X2fAvatar(initials = "MK", accent = x2f.mod)
                Spacer(Modifier.width(10.dp))
                Column {
                    Text(
                        text = "mod_kestrel",
                        color = x2f.ink,
                        fontSize = 15.sp,
                        fontWeight = FontWeight.Bold,
                    )
                    Text(
                        text = "Assigned arbitrator · Key #04 on standby",
                        color = x2f.inkMuted,
                        fontSize = 12.sp,
                    )
                }
            }
            Spacer(Modifier.height(10.dp))
            Text(
                text = "Funds stay locked in the 2-of-3 Monero escrow until both traders settle or the moderator signs a verifiable ruling.",
                color = x2f.ink,
                fontSize = 13.sp,
                lineHeight = 19.sp,
            )
        }

        // ProofBlur interactive receipt card
        X2fCard(borderColor = x2f.privateInk.copy(alpha = 0.45f)) {
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Text(
                    text = "ProofBlur · Payment Receipt",
                    color = x2f.ink,
                    fontSize = 15.sp,
                    fontWeight = FontWeight.SemiBold,
                )
                X2fBadgePill(
                    text = if (redactionCount > 0) "PII Redacted" else "PII Exposed",
                    accent = if (redactionCount > 0) x2f.good else x2f.caution,
                )
            }

            Spacer(Modifier.height(10.dp))

            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .clip(RoundedCornerShape(10.dp))
                    .background(x2f.surfaceRaised)
                    .clickable { updateBlurPii(!blurPii) }
                    .padding(horizontal = 12.dp, vertical = 8.dp),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Text(
                    text = "Blur bank account & name (PII)",
                    color = x2f.ink,
                    fontSize = 13.sp,
                    fontWeight = FontWeight.Medium,
                    modifier = Modifier.weight(1f),
                )
                Spacer(Modifier.width(8.dp))
                Switch(
                    checked = blurPii,
                    onCheckedChange = { updateBlurPii(it) },
                    colors = SwitchDefaults.colors(
                        checkedThumbColor = x2f.onMonero,
                        checkedTrackColor = x2f.good,
                        uncheckedThumbColor = x2f.ink,
                        uncheckedTrackColor = x2f.line.copy(alpha = 0.4f),
                    ),
                )
            }

            Spacer(Modifier.height(12.dp))

            // Interactive receipt preview container with ProofBlur redaction box overlay
            Surface(
                shape = RoundedCornerShape(12.dp),
                color = x2f.surfaceRaised,
                border = BorderStroke(1.dp, x2f.line.copy(alpha = 0.35f)),
                modifier = Modifier.fillMaxWidth(),
            ) {
                Box(modifier = Modifier.fillMaxWidth()) {
                    Column(
                        modifier = Modifier
                            .fillMaxWidth()
                            .padding(14.dp),
                        verticalArrangement = Arrangement.spacedBy(8.dp),
                    ) {
                        Row(
                            modifier = Modifier.fillMaxWidth(),
                            horizontalArrangement = Arrangement.SpaceBetween,
                            verticalAlignment = Alignment.CenterVertically,
                        ) {
                            Text(
                                text = "INTERAC e-TRANSFER RECEIPT",
                                color = x2f.inkMuted,
                                fontFamily = FontFamily.Monospace,
                                fontSize = 11.sp,
                                fontWeight = FontWeight.Bold,
                            )
                            X2fBadgePill(text = "SETTLED", accent = x2f.good)
                        }

                        Box(
                            modifier = Modifier
                                .fillMaxWidth()
                                .height(1.dp)
                                .background(x2f.line.copy(alpha = 0.2f)),
                        )

                        X2fFactRow("Sender name", "Alex Mercer", mono = true, valueColor = x2f.caution)
                        X2fFactRow("Bank account", "TD Canada · ****4821", mono = true, valueColor = x2f.caution)
                        X2fFactRow("Sender email", "a.mercer@example.ca", mono = true, valueColor = x2f.caution)
                        X2fFactRow("Amount", trade.fiatAmount, mono = true, valueColor = x2f.good)
                        X2fFactRow("Reference", trade.code, mono = true)
                        X2fFactRow("Timestamp", "Today · 18:15 UTC", mono = true)
                    }

                    val boxFillColor = if (x2f.isNight) x2f.ground else x2f.ink
                    val boxStrokeColor = x2f.privateInk.copy(alpha = 0.85f)

                    Canvas(
                        modifier = Modifier
                            .matchParentSize()
                            .pointerInput(Unit) {
                                detectTapGestures { tapOffset ->
                                    val newBox = redactionBoxFromTap(
                                        tapX = tapOffset.x,
                                        tapY = tapOffset.y,
                                        canvasWidth = size.width.toFloat(),
                                        canvasHeight = size.height.toFloat(),
                                    )
                                    redactionBoxes = redactionBoxes + newBox
                                }
                            },
                    ) {
                        val canvasWidth = size.width.toInt()
                        val canvasHeight = size.height.toInt()
                        val strokeWidthPx = 1.5.dp.toPx()
                        for (box in redactionSpec.boxes) {
                            val rect = ProofBlurEngine.toPixelRect(box, canvasWidth, canvasHeight)
                            val w = (rect[2] - rect[0]).toFloat()
                            val h = (rect[3] - rect[1]).toFloat()
                            if (w > 0f && h > 0f) {
                                val topLeft = Offset(rect[0].toFloat(), rect[1].toFloat())
                                val rectSize = Size(w, h)
                                drawRect(
                                    color = boxFillColor,
                                    topLeft = topLeft,
                                    size = rectSize,
                                )
                                drawRect(
                                    color = boxStrokeColor,
                                    topLeft = topLeft,
                                    size = rectSize,
                                    style = Stroke(width = strokeWidthPx),
                                )
                            }
                        }
                    }
                }
            }

            Spacer(Modifier.height(10.dp))

            // Interactive redaction control bar
            Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                Surface(
                    shape = RoundedCornerShape(10.dp),
                    color = x2f.privateBg,
                    border = BorderStroke(1.dp, x2f.privateInk.copy(alpha = 0.55f)),
                    modifier = Modifier
                        .fillMaxWidth()
                        .clip(RoundedCornerShape(10.dp))
                        .clickable {
                            redactionBoxes = redactionBoxes + nextQuickRedactionBox(redactionBoxes)
                        },
                ) {
                    Row(
                        modifier = Modifier
                            .fillMaxWidth()
                            .padding(horizontal = 12.dp, vertical = 10.dp),
                        horizontalArrangement = Arrangement.Center,
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        Icon(
                            imageVector = Icons.Default.Add,
                            contentDescription = "Add redaction box",
                            tint = x2f.privateInk,
                            modifier = Modifier.size(16.dp),
                        )
                        Spacer(Modifier.width(6.dp))
                        Text(
                            text = "Tap to add redaction box",
                            color = x2f.privateInk,
                            fontSize = 13.sp,
                            fontWeight = FontWeight.SemiBold,
                        )
                    }
                }

                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                ) {
                    val hasBoxes = redactionCount > 0
                    Surface(
                        shape = RoundedCornerShape(10.dp),
                        color = x2f.surfaceRaised,
                        border = BorderStroke(
                            width = 1.dp,
                            color = if (hasBoxes) x2f.line.copy(alpha = 0.45f) else x2f.line.copy(alpha = 0.18f),
                        ),
                        modifier = Modifier
                            .weight(1f)
                            .clip(RoundedCornerShape(10.dp))
                            .clickable(enabled = hasBoxes) {
                                val updated = redactionBoxes.dropLast(1)
                                redactionBoxes = updated
                                blurPii = DefaultPiiRedactionBoxes.all { it in updated }
                            },
                    ) {
                        Row(
                            modifier = Modifier
                                .fillMaxWidth()
                                .padding(horizontal = 10.dp, vertical = 9.dp),
                            horizontalArrangement = Arrangement.Center,
                            verticalAlignment = Alignment.CenterVertically,
                        ) {
                            Icon(
                                imageVector = Icons.Default.Refresh,
                                contentDescription = "Undo last redaction",
                                tint = if (hasBoxes) x2f.ink else x2f.inkMuted.copy(alpha = 0.5f),
                                modifier = Modifier.size(15.dp),
                            )
                            Spacer(Modifier.width(6.dp))
                            Text(
                                text = "Undo last",
                                color = if (hasBoxes) x2f.ink else x2f.inkMuted.copy(alpha = 0.5f),
                                fontSize = 12.sp,
                                fontWeight = FontWeight.SemiBold,
                            )
                        }
                    }

                    Surface(
                        shape = RoundedCornerShape(10.dp),
                        color = x2f.surfaceRaised,
                        border = BorderStroke(
                            width = 1.dp,
                            color = if (hasBoxes) x2f.danger.copy(alpha = 0.45f) else x2f.line.copy(alpha = 0.18f),
                        ),
                        modifier = Modifier
                            .weight(1f)
                            .clip(RoundedCornerShape(10.dp))
                            .clickable(enabled = hasBoxes) {
                                redactionBoxes = emptyList()
                                blurPii = false
                            },
                    ) {
                        Row(
                            modifier = Modifier
                                .fillMaxWidth()
                                .padding(horizontal = 10.dp, vertical = 9.dp),
                            horizontalArrangement = Arrangement.Center,
                            verticalAlignment = Alignment.CenterVertically,
                        ) {
                            Icon(
                                imageVector = Icons.Default.Delete,
                                contentDescription = "Clear all redactions",
                                tint = if (hasBoxes) x2f.danger else x2f.inkMuted.copy(alpha = 0.5f),
                                modifier = Modifier.size(15.dp),
                            )
                            Spacer(Modifier.width(6.dp))
                            Text(
                                text = "Clear all",
                                color = if (hasBoxes) x2f.danger else x2f.inkMuted.copy(alpha = 0.5f),
                                fontSize = 12.sp,
                                fontWeight = FontWeight.SemiBold,
                            )
                        }
                    }
                }
            }

            Spacer(Modifier.height(10.dp))

            // Live ProofBlur status pill backed by RedactionSpec
            val pillAccent = if (redactionCount > 0) x2f.good else x2f.caution
            val redactionWord = if (redactionCount == 1) "redaction" else "redactions"
            Surface(
                shape = RoundedCornerShape(999.dp),
                color = pillAccent.copy(alpha = 0.14f),
                border = BorderStroke(1.dp, pillAccent.copy(alpha = 0.45f)),
                modifier = Modifier.fillMaxWidth(),
            ) {
                Row(
                    modifier = Modifier.padding(horizontal = 12.dp, vertical = 8.dp),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.Center,
                ) {
                    Icon(
                        imageVector = Icons.Default.Lock,
                        contentDescription = "ProofBlur status",
                        tint = pillAccent,
                        modifier = Modifier.size(14.dp),
                    )
                    Spacer(Modifier.width(6.dp))
                    Text(
                        text = "EXIF & GPS stripped · $redactionCount $redactionWord baked into pixels",
                        color = pillAccent,
                        fontFamily = FontFamily.Monospace,
                        fontSize = 11.sp,
                        fontWeight = FontWeight.SemiBold,
                        textAlign = TextAlign.Center,
                    )
                }
            }

            Spacer(Modifier.height(8.dp))
            Text(
                text = "Tap anywhere on the receipt or use the controls above. Client-side ProofBlur bakes solid redactions locally before export.",
                color = x2f.inkMuted,
                fontSize = 12.sp,
                lineHeight = 17.sp,
            )
        }

        // Evidence timeline
        X2fCard {
            Text(
                text = "Evidence timeline",
                color = x2f.ink,
                fontSize = 15.sp,
                fontWeight = FontWeight.SemiBold,
            )
            Spacer(Modifier.height(10.dp))
            TimelineRow(
                time = "18:12 UTC",
                title = "Escrow funded (10/10 confirmations)",
                detail = "${trade.xmrAmount} XMR locked in 2-of-3 subaddress",
                dotColor = x2f.escrow,
                showConnector = true,
            )
            TimelineRow(
                time = "18:16 UTC",
                title = "Buyer marked paid & attached ProofBlur receipt",
                detail = "${trade.fiatAmount} via ${trade.paymentMethod}",
                dotColor = x2f.good,
                showConnector = true,
            )
            TimelineRow(
                time = "18:34 UTC",
                title = "Dispute opened · Round 1 active",
                detail = "mod_kestrel joined with read-only evidence access",
                dotColor = x2f.mod,
                showConnector = false,
            )
        }

        // Moderator chat message bubble
        Surface(
            shape = RoundedCornerShape(16.dp),
            color = x2f.mod.copy(alpha = 0.14f),
            border = BorderStroke(1.dp, x2f.mod.copy(alpha = 0.45f)),
            modifier = Modifier.fillMaxWidth(),
        ) {
            Column(modifier = Modifier.padding(14.dp)) {
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.SpaceBetween,
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        X2fBadgePill(text = "MOD · mod_kestrel", accent = x2f.mod)
                    }
                    Text(
                        text = "18:39 UTC",
                        color = x2f.inkMuted,
                        fontFamily = FontFamily.Monospace,
                        fontSize = 11.sp,
                    )
                }
                Spacer(Modifier.height(8.dp))
                Text(
                    text = "I have verified the ProofBlur transfer receipt and reference ${trade.code}. Both parties have 15 minutes to submit any final bank confirmation before I sign the Round 1 ruling.",
                    color = x2f.ink,
                    fontSize = 13.sp,
                    lineHeight = 20.sp,
                )
            }
        }

        X2fPrimaryButton(
            text = "View Moderator Ruling",
            onClick = onOpenRuling,
        )

        Spacer(Modifier.height(16.dp))
    }
}

internal val DefaultPiiRedactionBoxes: List<RedactionBox> = listOf(
    // Sender name value region
    RedactionBox(left = 0.42f, top = 0.21f, right = 0.97f, bottom = 0.34f).normalized(),
    // Bank account value region
    RedactionBox(left = 0.42f, top = 0.36f, right = 0.97f, bottom = 0.49f).normalized(),
)

private val QuickAddRedactionPresets: List<RedactionBox> = listOf(
    // Sender email value region
    RedactionBox(left = 0.42f, top = 0.51f, right = 0.97f, bottom = 0.64f).normalized(),
    // Reference value region
    RedactionBox(left = 0.50f, top = 0.76f, right = 0.97f, bottom = 0.88f).normalized(),
    // Timestamp value region
    RedactionBox(left = 0.46f, top = 0.88f, right = 0.97f, bottom = 0.98f).normalized(),
)

internal fun redactionBoxFromTap(
    tapX: Float,
    tapY: Float,
    canvasWidth: Float,
    canvasHeight: Float,
    halfWidth: Float = 0.22f,
    halfHeight: Float = 0.065f,
): RedactionBox {
    if (canvasWidth <= 0f || canvasHeight <= 0f) {
        return RedactionBox(0.28f, 0.44f, 0.72f, 0.56f).normalized()
    }
    val nx = (tapX / canvasWidth).coerceIn(0f, 1f)
    val ny = (tapY / canvasHeight).coerceIn(0f, 1f)
    return RedactionBox(
        left = nx - halfWidth,
        top = ny - halfHeight,
        right = nx + halfWidth,
        bottom = ny + halfHeight,
    ).normalized()
}

internal fun nextQuickRedactionBox(existing: List<RedactionBox>): RedactionBox {
    val unusedPreset = QuickAddRedactionPresets.firstOrNull { it !in existing }
    if (unusedPreset != null) return unusedPreset
    val step = existing.size % 5
    val top = (0.18f + step * 0.14f).coerceAtMost(0.84f)
    return RedactionBox(
        left = 0.10f + (step % 2) * 0.18f,
        top = top,
        right = 0.62f + (step % 2) * 0.18f,
        bottom = (top + 0.12f).coerceAtMost(0.98f),
    ).normalized()
}

internal fun togglePiiPresetBoxes(
    current: List<RedactionBox>,
    enablePii: Boolean,
): List<RedactionBox> {
    return if (enablePii) {
        val missing = DefaultPiiRedactionBoxes.filterNot { it in current }
        missing + current
    } else {
        current.filterNot { it in DefaultPiiRedactionBoxes }
    }
}

@Composable
private fun TimelineRow(
    time: String,
    title: String,
    detail: String,
    dotColor: Color,
    showConnector: Boolean,
) {
    val x2f = LocalX2fColors.current
    Row(
        modifier = Modifier.fillMaxWidth(),
        verticalAlignment = Alignment.Top,
    ) {
        Column(
            horizontalAlignment = Alignment.CenterHorizontally,
            modifier = Modifier.width(18.dp),
        ) {
            Spacer(Modifier.height(4.dp))
            Box(
                modifier = Modifier
                    .size(10.dp)
                    .clip(CircleShape)
                    .background(dotColor),
            )
            if (showConnector) {
                Box(
                    modifier = Modifier
                        .width(2.dp)
                        .height(34.dp)
                        .background(x2f.line.copy(alpha = 0.3f)),
                )
            }
        }
        Spacer(Modifier.width(10.dp))
        Column(modifier = Modifier.padding(bottom = if (showConnector) 10.dp else 0.dp)) {
            Text(
                text = time,
                color = x2f.inkMuted,
                fontFamily = FontFamily.Monospace,
                fontSize = 11.sp,
            )
            Text(
                text = title,
                color = x2f.ink,
                fontSize = 13.sp,
                fontWeight = FontWeight.SemiBold,
            )
            Text(
                text = detail,
                color = x2f.inkMuted,
                fontSize = 12.sp,
            )
        }
    }
}

// =============================================================================
// 4. DisputeRulingScreen — Signed Ruling Card + Round 1/2 Toggle + Ed25519 Pill
// =============================================================================

@Composable
fun DisputeRulingScreen(
    trade: DemoTrade,
    onAppeal: () -> Unit,
    onOpenRefunded: () -> Unit,
    onBack: () -> Unit,
) {
    val x2f = LocalX2fColors.current
    var round by remember { mutableIntStateOf(1) }

    Column(
        modifier = Modifier
            .fillMaxSize()
            .background(x2f.ground)
            .verticalScroll(rememberScrollState())
            .padding(16.dp),
        verticalArrangement = Arrangement.spacedBy(14.dp),
    ) {
        X2fScreenHeader(
            title = "Dispute Ruling",
            subtitle = "Trade ${trade.code}",
            onBack = onBack,
            badge = if (round == 1) "Round 1" else "Round 2 · Final",
            badgeColor = x2f.mod,
        )

        // Interactive Round 1 / Round 2 preview toggle
        Surface(
            shape = RoundedCornerShape(12.dp),
            color = x2f.surfaceRaised,
            border = BorderStroke(1.dp, x2f.line.copy(alpha = 0.25f)),
            modifier = Modifier.fillMaxWidth(),
        ) {
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(4.dp),
                horizontalArrangement = Arrangement.spacedBy(6.dp),
            ) {
                RoundTogglePill(
                    label = "Round 1 · Initial",
                    selected = round == 1,
                    accent = x2f.mod,
                    onClick = { round = 1 },
                    modifier = Modifier.weight(1f),
                )
                RoundTogglePill(
                    label = "Round 2 · Final",
                    selected = round == 2,
                    accent = x2f.mod,
                    onClick = { round = 2 },
                    modifier = Modifier.weight(1f),
                )
            }
        }

        // Signed ruling card
        X2fCard(borderColor = x2f.mod.copy(alpha = 0.55f)) {
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically,
            ) {
                X2fBadgePill(
                    text = if (round == 1) "Round 1 Ruling" else "Round 2 · Final Ruling",
                    accent = x2f.mod,
                )
                X2fBadgePill(
                    text = if (round == 1) "Winner: Buyer" else "Winner: Seller (Refund)",
                    accent = x2f.good,
                )
            }

            Spacer(Modifier.height(12.dp))

            Text(
                text = if (round == 1) {
                    "Release ${trade.xmrAmount} XMR to Buyer"
                } else {
                    "Refund ${trade.xmrAmount} XMR to Seller"
                },
                color = x2f.ink,
                fontSize = 20.sp,
                fontWeight = FontWeight.Bold,
            )

            Spacer(Modifier.height(6.dp))

            Text(
                text = if (round == 1) {
                    "Arbitrator mod_kestrel verified the settled ProofBlur transfer receipt matching reference ${trade.code}."
                } else {
                    "Appeal arbitrator mod_solstice reviewed the bank recall confirmation and overturned Round 1. Escrow refunded on-chain."
                },
                color = x2f.inkMuted,
                fontSize = 13.sp,
                lineHeight = 19.sp,
            )

            Spacer(Modifier.height(12.dp))

            Box(
                modifier = Modifier
                    .fillMaxWidth()
                    .height(1.dp)
                    .background(x2f.line.copy(alpha = 0.22f)),
            )

            Spacer(Modifier.height(10.dp))

            Text(
                text = "EXACT PAYOUT BREAKDOWN",
                color = x2f.inkMuted,
                fontSize = 11.sp,
                fontWeight = FontWeight.SemiBold,
                letterSpacing = 0.7.sp,
            )
            Spacer(Modifier.height(6.dp))

            X2fFactRow("Escrow total", "${trade.xmrAmount} XMR", mono = true)
            X2fFactRow(
                label = "Buyer payout",
                value = if (round == 1) "${trade.xmrAmount} XMR" else "0.0000 XMR",
                mono = true,
                valueColor = if (round == 1) x2f.good else x2f.inkMuted,
            )
            X2fFactRow(
                label = "Seller refund",
                value = if (round == 2) "${trade.xmrAmount} XMR" else "0.0000 XMR",
                mono = true,
                valueColor = if (round == 2) x2f.good else x2f.inkMuted,
            )
            X2fFactRow("Monero miner fee", "0.0001 XMR", mono = true)
            X2fFactRow("Arbitration fee", "0.0000 XMR (waived)", mono = true)

            Spacer(Modifier.height(14.dp))

            // Green device-verified Ed25519 signature pill
            Surface(
                shape = RoundedCornerShape(12.dp),
                color = x2f.good.copy(alpha = 0.14f),
                border = BorderStroke(1.dp, x2f.good.copy(alpha = 0.5f)),
                modifier = Modifier.fillMaxWidth(),
            ) {
                Row(
                    modifier = Modifier.padding(12.dp),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    Icon(
                        imageVector = Icons.Default.CheckCircle,
                        contentDescription = "Verified signature",
                        tint = x2f.good,
                        modifier = Modifier.size(22.dp),
                    )
                    Spacer(Modifier.width(10.dp))
                    Column {
                        Text(
                            text = "Device-verified Ed25519 signature",
                            color = x2f.good,
                            fontSize = 13.sp,
                            fontWeight = FontWeight.Bold,
                        )
                        Text(
                            text = "Never trusted from API alone · sig ${if (round == 1) "8f3a…c91e" else "4c7d…a20b"}",
                            color = x2f.ink,
                            fontFamily = FontFamily.Monospace,
                            fontSize = 11.sp,
                        )
                    }
                }
            }
        }

        // Conditional Appeal button (shown on Round 1, hidden on final Round 2)
        if (round == 1) {
            X2fNoticeBanner(
                title = "24-hour appeal window open",
                body = "Disagree with Round 1? Escalate once to an independent senior moderator for a final Round 2 review.",
                accent = x2f.caution,
            )
            X2fSecondaryButton(
                text = "Appeal to Round 2",
                accent = x2f.mod,
                onClick = onAppeal,
            )
        } else {
            X2fNoticeBanner(
                title = "Round 2 ruling is final",
                body = "No further appeals are available. The signed 2-of-3 settlement transaction has been broadcast to Monero.",
                accent = x2f.escrow,
            )
        }

        X2fPrimaryButton(
            text = "View Refund / Tx Key",
            onClick = onOpenRefunded,
        )

        Spacer(Modifier.height(16.dp))
    }
}

@Composable
private fun RoundTogglePill(
    label: String,
    selected: Boolean,
    accent: Color,
    onClick: () -> Unit,
    modifier: Modifier = Modifier,
) {
    val x2f = LocalX2fColors.current
    Surface(
        shape = RoundedCornerShape(9.dp),
        color = if (selected) accent.copy(alpha = 0.22f) else Color.Transparent,
        border = if (selected) BorderStroke(1.dp, accent.copy(alpha = 0.55f)) else null,
        modifier = modifier.clickable(onClick = onClick),
    ) {
        Text(
            text = label,
            color = if (selected) accent else x2f.inkMuted,
            fontSize = 13.sp,
            fontWeight = if (selected) FontWeight.Bold else FontWeight.Medium,
            textAlign = TextAlign.Center,
            modifier = Modifier
                .fillMaxWidth()
                .padding(vertical = 9.dp),
        )
    }
}

// =============================================================================
// 5. RefundedScreen — Refund Complete Green Hero + Monero Tx Hash & Tx Key
// =============================================================================

@Composable
fun RefundedScreen(
    trade: DemoTrade,
    onDone: () -> Unit,
) {
    val x2f = LocalX2fColors.current
    var verified by remember(trade.code) { mutableStateOf(false) }

    val txHash = "e7b49c12a80f3d6e91c4b2785f0a6d3e8c1b4a9f2d7e0c5a3b8f1d4e6a9c2b71"
    val txKey = "4a9f2c71e80b3d5f1c6a9e2b4d8f0c3a7e1b5d9f2a4c8e0b3d6f1a5c9e2b4d08"

    Column(
        modifier = Modifier
            .fillMaxSize()
            .background(x2f.ground)
            .verticalScroll(rememberScrollState())
            .padding(16.dp),
        verticalArrangement = Arrangement.spacedBy(14.dp),
    ) {
        X2fScreenHeader(
            title = "Refund Complete",
            subtitle = "Trade ${trade.code}",
            badge = "On-chain",
            badgeColor = x2f.good,
        )

        // Green hero card
        X2fCard(
            borderColor = x2f.good.copy(alpha = 0.55f),
            backgroundColor = x2f.good.copy(alpha = 0.12f),
        ) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                Icon(
                    imageVector = Icons.Default.CheckCircle,
                    contentDescription = "Refund complete",
                    tint = x2f.good,
                    modifier = Modifier.size(28.dp),
                )
                Spacer(Modifier.width(10.dp))
                Column {
                    Text(
                        text = "Escrow refunded to your wallet",
                        color = x2f.good,
                        fontSize = 15.sp,
                        fontWeight = FontWeight.Bold,
                    )
                    Text(
                        text = "Confirmed on Monero · Block #3,318,492",
                        color = x2f.inkMuted,
                        fontSize = 12.sp,
                    )
                }
            }

            Spacer(Modifier.height(14.dp))

            Text(
                text = "${trade.xmrAmount} XMR",
                color = x2f.good,
                fontFamily = FontFamily.Monospace,
                fontSize = 32.sp,
                fontWeight = FontWeight.Bold,
            )

            Spacer(Modifier.height(10.dp))

            X2fFactRow("Counterparty", trade.counterparty)
            X2fFactRow(
                label = "Payout address",
                value = "${trade.payoutAddress.take(12)}…${trade.payoutAddress.takeLast(8)}",
                mono = true,
            )
            X2fFactRow("Confirmations", "10 / 10", mono = true, valueColor = x2f.good)
        }

        // Monero Transaction Hash & Tx Key monospace card
        X2fCard {
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Row(verticalAlignment = Alignment.CenterVertically) {
                    Icon(
                        imageVector = Icons.Default.Lock,
                        contentDescription = "Tx Key",
                        tint = x2f.escrow,
                        modifier = Modifier.size(18.dp),
                    )
                    Spacer(Modifier.width(6.dp))
                    Text(
                        text = "Monero Tx Hash & Tx Key",
                        color = x2f.ink,
                        fontSize = 15.sp,
                        fontWeight = FontWeight.SemiBold,
                    )
                }
                if (verified) {
                    X2fBadgePill(text = "Verified", accent = x2f.good)
                }
            }

            Spacer(Modifier.height(12.dp))

            Text(
                text = "TRANSACTION HASH",
                color = x2f.inkMuted,
                fontSize = 11.sp,
                fontWeight = FontWeight.SemiBold,
                letterSpacing = 0.7.sp,
            )
            Spacer(Modifier.height(4.dp))
            Surface(
                shape = RoundedCornerShape(10.dp),
                color = x2f.surfaceRaised,
                modifier = Modifier.fillMaxWidth(),
            ) {
                Text(
                    text = txHash,
                    color = x2f.ink,
                    fontFamily = FontFamily.Monospace,
                    fontSize = 12.sp,
                    lineHeight = 18.sp,
                    modifier = Modifier.padding(10.dp),
                )
            }

            Spacer(Modifier.height(12.dp))

            Text(
                text = "PRIVATE TX KEY (PROVES PAYOUT)",
                color = x2f.inkMuted,
                fontSize = 11.sp,
                fontWeight = FontWeight.SemiBold,
                letterSpacing = 0.7.sp,
            )
            Spacer(Modifier.height(4.dp))
            Surface(
                shape = RoundedCornerShape(10.dp),
                color = x2f.surfaceRaised,
                modifier = Modifier.fillMaxWidth(),
            ) {
                Text(
                    text = txKey,
                    color = x2f.escrow,
                    fontFamily = FontFamily.Monospace,
                    fontSize = 12.sp,
                    lineHeight = 18.sp,
                    modifier = Modifier.padding(10.dp),
                )
            }

            Spacer(Modifier.height(14.dp))

            X2fSecondaryButton(
                text = if (verified) "On-chain proof verified" else "Verify on-chain proof",
                accent = if (verified) x2f.good else x2f.escrow,
                onClick = { verified = true },
            )

            if (verified) {
                Spacer(Modifier.height(12.dp))
                X2fNoticeBanner(
                    title = "Output matched · ${trade.xmrAmount} XMR",
                    body = "Tx Key decrypts output #0 directly to your payout address. Cryptographically verified against local view key.",
                    accent = x2f.good,
                )
            }
        }

        X2fPrimaryButton(
            text = "Back to My Trades",
            onClick = onDone,
        )

        Spacer(Modifier.height(16.dp))
    }
}

// =============================================================================
// 6. ReviewScreen — Rating Cards + Live Sensitive-Text Detector
// =============================================================================

@Composable
fun ReviewScreen(
    counterparty: String,
    onSubmitted: () -> Unit,
    onBack: () -> Unit,
) {
    val x2f = LocalX2fColors.current
    var selectedRating by remember { mutableStateOf("up") }
    var note by remember { mutableStateOf("") }

    val sensitiveFindings = remember(note) { detectSensitiveText(note) }

    Column(
        modifier = Modifier
            .fillMaxSize()
            .background(x2f.ground)
            .verticalScroll(rememberScrollState())
            .padding(16.dp),
        verticalArrangement = Arrangement.spacedBy(14.dp),
    ) {
        X2fScreenHeader(
            title = "Leave Review",
            subtitle = "Counterparty: $counterparty",
            onBack = onBack,
            badge = "Public",
            badgeColor = x2f.moneroInk,
        )

        // Thumbs-up / Neutral / Thumbs-down choice cards
        X2fCard {
            Text(
                text = "How was your trade with $counterparty?",
                color = x2f.ink,
                fontSize = 15.sp,
                fontWeight = FontWeight.SemiBold,
            )
            Spacer(Modifier.height(12.dp))

            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.spacedBy(10.dp),
            ) {
                RatingChoiceCard(
                    symbol = "👍",
                    label = "Thumbs up",
                    selected = selectedRating == "up",
                    accent = x2f.good,
                    onClick = { selectedRating = "up" },
                    modifier = Modifier.weight(1f),
                )
                RatingChoiceCard(
                    symbol = "—",
                    label = "Neutral",
                    selected = selectedRating == "neutral",
                    accent = x2f.caution,
                    onClick = { selectedRating = "neutral" },
                    modifier = Modifier.weight(1f),
                )
                RatingChoiceCard(
                    symbol = "👎",
                    label = "Thumbs down",
                    selected = selectedRating == "down",
                    accent = x2f.danger,
                    onClick = { selectedRating = "down" },
                    modifier = Modifier.weight(1f),
                )
            }
        }

        // Review note with live sensitive-text detector
        X2fCard {
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Text(
                    text = "Public review note",
                    color = x2f.ink,
                    fontSize = 15.sp,
                    fontWeight = FontWeight.SemiBold,
                )
                X2fBadgePill(
                    text = if (sensitiveFindings.isEmpty()) "Privacy guard OK" else "PII warning",
                    accent = if (sensitiveFindings.isEmpty()) x2f.good else x2f.caution,
                )
            }

            Spacer(Modifier.height(6.dp))
            Text(
                text = "Optional — visible on $counterparty's profile. Never share emails, phone numbers, or IBANs.",
                color = x2f.inkMuted,
                fontSize = 12.sp,
                lineHeight = 18.sp,
            )

            Spacer(Modifier.height(10.dp))

            OutlinedTextField(
                value = note,
                onValueChange = { note = it },
                placeholder = {
                    Text(
                        text = "e.g. Fast release, clear instructions (try typing an email, phone, or IBAN)",
                        color = x2f.inkMuted,
                        fontSize = 13.sp,
                    )
                },
                minLines = 3,
                maxLines = 5,
                shape = RoundedCornerShape(12.dp),
                colors = OutlinedTextFieldDefaults.colors(
                    focusedBorderColor = if (sensitiveFindings.isNotEmpty()) x2f.caution else x2f.monero,
                    unfocusedBorderColor = if (sensitiveFindings.isNotEmpty()) x2f.caution.copy(alpha = 0.7f) else x2f.line.copy(alpha = 0.45f),
                    focusedTextColor = x2f.ink,
                    unfocusedTextColor = x2f.ink,
                    cursorColor = x2f.monero,
                    focusedContainerColor = x2f.surfaceRaised,
                    unfocusedContainerColor = x2f.surfaceRaised,
                ),
                modifier = Modifier.fillMaxWidth(),
            )

            if (sensitiveFindings.isNotEmpty()) {
                Spacer(Modifier.height(12.dp))
                X2fNoticeBanner(
                    title = "Sensitive text detected: ${sensitiveFindings.joinToString(", ")}",
                    body = "Public reviews are permanent. Remove personal contact or banking details before submitting to protect both traders' privacy.",
                    accent = x2f.caution,
                )
            }
        }

        X2fPrimaryButton(
            text = "Submit review",
            onClick = onSubmitted,
        )

        Spacer(Modifier.height(16.dp))
    }
}

@Composable
private fun RatingChoiceCard(
    symbol: String,
    label: String,
    selected: Boolean,
    accent: Color,
    onClick: () -> Unit,
    modifier: Modifier = Modifier,
) {
    val x2f = LocalX2fColors.current
    Surface(
        shape = RoundedCornerShape(12.dp),
        color = if (selected) accent.copy(alpha = 0.16f) else x2f.surfaceRaised,
        border = BorderStroke(
            width = if (selected) 1.5.dp else 1.dp,
            color = if (selected) accent else x2f.line.copy(alpha = 0.3f),
        ),
        modifier = modifier.clickable(onClick = onClick),
    ) {
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .padding(vertical = 14.dp, horizontal = 6.dp),
            horizontalAlignment = Alignment.CenterHorizontally,
        ) {
            Text(
                text = symbol,
                fontSize = 22.sp,
                color = if (selected) accent else x2f.ink,
                fontWeight = FontWeight.Bold,
            )
            Spacer(Modifier.height(6.dp))
            Text(
                text = label,
                color = if (selected) accent else x2f.inkMuted,
                fontSize = 12.sp,
                fontWeight = if (selected) FontWeight.Bold else FontWeight.Medium,
                textAlign = TextAlign.Center,
            )
        }
    }
}

private val EMAIL_REGEX = Regex("""[A-Za-z0-9._%+-]+@[A-Za-z0-9.-]+\.[A-Za-z]{2,}""")
private val IBAN_REGEX = Regex("""\b[A-Z]{2}\d{2}[A-Z0-9]{11,30}\b""", RegexOption.IGNORE_CASE)
private val PHONE_REGEX = Regex("""(?:\+?\d{1,3}[\s.-]?)?(?:\(\d{2,4}\)|\d{2,4})[\s.-]?\d{3,4}[\s.-]?\d{3,4}""")

private fun detectSensitiveText(input: String): List<String> {
    if (input.isBlank()) return emptyList()
    val hits = mutableListOf<String>()
    if (EMAIL_REGEX.containsMatchIn(input)) hits += "email address"
    if (IBAN_REGEX.containsMatchIn(input)) hits += "IBAN"
    if (PHONE_REGEX.containsMatchIn(input)) hits += "phone number"
    return hits
}
