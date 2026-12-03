package com.x2f.demo.ui.screens

import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.background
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
import androidx.compose.material.icons.filled.Warning
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.Icon
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.OutlinedTextFieldDefaults
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.mutableStateListOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.x2f.demo.core.security.detectSensitiveText
import com.x2f.demo.model.DemoChatMessage
import com.x2f.demo.model.DemoFixtures
import com.x2f.demo.model.DemoTrade
import com.x2f.demo.model.EscrowStage
import com.x2f.demo.ui.theme.LocalX2fColors
import kotlinx.coroutines.delay

@Composable
fun TradeRoomScreen(
    trade: DemoTrade,
    onReleaseConfirmed: () -> Unit,
    onResetDemo: () -> Unit,
    onMarkPaid: () -> Unit = {},
    onOpenDispute: () -> Unit = {},
    onOpenRefund: () -> Unit = {},
    onLeaveReview: () -> Unit = {},
    modifier: Modifier = Modifier,
) {
    val x2f = LocalX2fColors.current
    var holding by remember { mutableStateOf(false) }
    var holdProgress by remember { mutableFloatStateOf(0f) }
    val messages = remember { mutableStateListOf(*DemoFixtures.chatMessages.toTypedArray()) }
    var draftMessage by remember { mutableStateOf("") }
    val sensitiveFindings = remember(draftMessage) { detectSensitiveText(draftMessage) }

    LaunchedEffect(holding, trade.stage) {
        if (holding && trade.stage != EscrowStage.RELEASED) {
            val steps = 30
            for (i in 1..steps) {
                delay(35L)
                holdProgress = i / steps.toFloat()
            }
            holding = false
            holdProgress = 0f
            onReleaseConfirmed()
        } else {
            holdProgress = 0f
        }
    }

    val animatedProgress by animateFloatAsState(targetValue = holdProgress, label = "holdProgress")

    Column(
        modifier = modifier
            .fillMaxSize()
            .background(x2f.ground)
            .verticalScroll(rememberScrollState())
            .padding(16.dp),
        verticalArrangement = Arrangement.spacedBy(14.dp),
    ) {
        Row(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.SpaceBetween,
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Column {
                Text(
                    text = "Trade ${trade.code}",
                    fontFamily = FontFamily.Monospace,
                    fontSize = 13.sp,
                    color = x2f.inkMuted,
                )
                Text(
                    text = "with ${trade.counterparty}",
                    fontSize = 24.sp,
                    fontWeight = FontWeight.Bold,
                    color = x2f.ink,
                )
            }
            Surface(
                shape = RoundedCornerShape(999.dp),
                color = if (trade.stage == EscrowStage.RELEASED) {
                    x2f.good.copy(alpha = 0.16f)
                } else {
                    x2f.escrow.copy(alpha = 0.16f)
                },
            ) {
                Text(
                    text = if (trade.stage == EscrowStage.RELEASED) "RELEASED" else "${trade.minutesLeft}m left",
                    fontFamily = FontFamily.Monospace,
                    fontSize = 12.sp,
                    fontWeight = FontWeight.Bold,
                    color = if (trade.stage == EscrowStage.RELEASED) x2f.good else x2f.escrow,
                    modifier = Modifier.padding(horizontal = 10.dp, vertical = 5.dp),
                )
            }
        }

        // 4-step EscrowDots stepper
        Surface(
            shape = RoundedCornerShape(14.dp),
            color = x2f.surface,
            border = BorderStroke(1.dp, x2f.line.copy(alpha = 0.25f)),
            modifier = Modifier.fillMaxWidth(),
        ) {
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(horizontal = 14.dp, vertical = 14.dp),
                horizontalArrangement = Arrangement.SpaceBetween,
            ) {
                EscrowStage.entries.forEach { step ->
                    val done = step.ordinal <= trade.stage.ordinal
                    val active = step == trade.stage
                    Column(horizontalAlignment = Alignment.CenterHorizontally) {
                        Box(
                            modifier = Modifier
                                .size(if (active) 14.dp else 10.dp)
                                .clip(CircleShape)
                                .background(
                                    when {
                                        step == EscrowStage.RELEASED && done -> x2f.good
                                        done -> x2f.escrow
                                        else -> x2f.surfaceRaised
                                    }
                                ),
                        )
                        Spacer(Modifier.height(6.dp))
                        Text(
                            text = step.label,
                            fontSize = 12.sp,
                            fontWeight = if (active) FontWeight.Bold else FontWeight.Normal,
                            color = if (done) x2f.ink else x2f.inkMuted,
                        )
                    }
                }
            }
        }

        // Hero amount card
        Surface(
            shape = RoundedCornerShape(16.dp),
            color = x2f.surface,
            border = BorderStroke(1.dp, x2f.line.copy(alpha = 0.28f)),
            modifier = Modifier.fillMaxWidth(),
        ) {
            Column(modifier = Modifier.padding(18.dp)) {
                Text(
                    text = "IN 2-OF-3 MULTISIG ESCROW",
                    fontSize = 11.sp,
                    fontWeight = FontWeight.SemiBold,
                    letterSpacing = 0.8.sp,
                    color = x2f.escrow,
                )
                Spacer(Modifier.height(6.dp))
                Text(
                    text = "${trade.xmrAmount} XMR",
                    fontFamily = FontFamily.Monospace,
                    fontSize = 36.sp,
                    fontWeight = FontWeight.Medium,
                    color = x2f.ink,
                )
                Text(
                    text = "${trade.fiatAmount} · ${trade.paymentMethod}",
                    fontSize = 15.sp,
                    color = x2f.inkMuted,
                )
                Spacer(Modifier.height(14.dp))
                KeyRow("Your device key", if (trade.sellerSigned) "Signed" else "Ready", trade.sellerSigned)
                Spacer(Modifier.height(6.dp))
                KeyRow("Counterparty key", if (trade.buyerSigned) "Co-signed" else "Waiting", trade.buyerSigned)
                Spacer(Modifier.height(6.dp))
                KeyRow("Moderator key", "Standby (disputes only)", false, isMod = true)
            }
        }

        // Escrow address card
        Surface(
            shape = RoundedCornerShape(12.dp),
            color = x2f.surfaceRaised,
            modifier = Modifier.fillMaxWidth(),
        ) {
            Column(modifier = Modifier.padding(14.dp)) {
                Text(
                    text = "ESCROW SUBADDRESS",
                    fontSize = 11.sp,
                    fontWeight = FontWeight.SemiBold,
                    color = x2f.inkMuted,
                )
                Spacer(Modifier.height(4.dp))
                Text(
                    text = "${trade.escrowAddress.take(16)}…${trade.escrowAddress.takeLast(14)}",
                    fontFamily = FontFamily.Monospace,
                    fontSize = 14.sp,
                    color = x2f.ink,
                )
            }
        }

        // Native Compose press-and-hold release button
        if (trade.stage != EscrowStage.RELEASED) {
            Box(
                modifier = Modifier
                    .fillMaxWidth()
                    .height(58.dp)
                    .clip(RoundedCornerShape(12.dp))
                    .background(x2f.monero.copy(alpha = 0.22f))
                    .pointerInput(trade.stage) {
                        detectTapGestures(
                            onPress = {
                                holding = true
                                tryAwaitRelease()
                                holding = false
                            }
                        )
                    },
                contentAlignment = Alignment.Center,
            ) {
                Box(
                    modifier = Modifier
                        .fillMaxWidth(animatedProgress)
                        .fillMaxHeight()
                        .align(Alignment.CenterStart)
                        .background(x2f.monero),
                )
                Text(
                    text = if (holding) "Keep holding to sign & release…" else "Hold to release ${trade.xmrAmount} XMR",
                    color = if (animatedProgress > 0.5f) x2f.onMonero else x2f.moneroInk,
                    fontWeight = FontWeight.Bold,
                    fontSize = 16.sp,
                )
            }

            // Secondary trade flow actions
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                OutlinedButton(
                    onClick = onMarkPaid,
                    modifier = Modifier.weight(1f),
                    shape = RoundedCornerShape(10.dp),
                    border = BorderStroke(1.dp, x2f.escrow.copy(alpha = 0.6f)),
                ) {
                    Text("I've paid", color = x2f.escrow, fontSize = 13.sp, fontWeight = FontWeight.SemiBold)
                }
                OutlinedButton(
                    onClick = onOpenDispute,
                    modifier = Modifier.weight(1f),
                    shape = RoundedCornerShape(10.dp),
                    border = BorderStroke(1.dp, x2f.danger.copy(alpha = 0.6f)),
                ) {
                    Text("Open dispute", color = x2f.danger, fontSize = 13.sp, fontWeight = FontWeight.SemiBold)
                }
            }
        } else {
            Surface(
                shape = RoundedCornerShape(12.dp),
                color = x2f.good.copy(alpha = 0.16f),
                border = BorderStroke(1.dp, x2f.good),
                modifier = Modifier.fillMaxWidth(),
            ) {
                Column(
                    modifier = Modifier.padding(16.dp),
                    horizontalAlignment = Alignment.CenterHorizontally,
                ) {
                    Text(
                        text = "2-of-3 Release Broadcast",
                        color = x2f.good,
                        fontWeight = FontWeight.Bold,
                        fontSize = 16.sp,
                    )
                    Text(
                        text = "Signed on-device. Funds sent to buyer's pinned payout wallet.",
                        color = x2f.inkMuted,
                        fontSize = 13.sp,
                    )
                }
            }
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                Button(
                    onClick = onLeaveReview,
                    modifier = Modifier.weight(1f),
                    shape = RoundedCornerShape(10.dp),
                    colors = ButtonDefaults.buttonColors(containerColor = x2f.monero, contentColor = x2f.onMonero),
                ) {
                    Text("Leave review", fontWeight = FontWeight.SemiBold)
                }
                OutlinedButton(
                    onClick = onResetDemo,
                    modifier = Modifier.weight(1f),
                    shape = RoundedCornerShape(10.dp),
                ) {
                    Text("Reset demo", color = x2f.ink)
                }
            }
        }

        // Encrypted Trade Chat panel
        Surface(
            shape = RoundedCornerShape(16.dp),
            color = x2f.surface,
            border = BorderStroke(1.dp, x2f.line.copy(alpha = 0.25f)),
            modifier = Modifier.fillMaxWidth(),
        ) {
            Column(
                modifier = Modifier.padding(14.dp),
                verticalArrangement = Arrangement.spacedBy(10.dp),
            ) {
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.SpaceBetween,
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    Text(
                        text = "ENCRYPTED TRADE CHAT",
                        fontSize = 11.sp,
                        fontWeight = FontWeight.SemiBold,
                        letterSpacing = 0.8.sp,
                        color = x2f.inkMuted,
                    )
                    Text(
                        text = "E2E · Receipts auto-blurred",
                        fontSize = 11.sp,
                        color = x2f.good,
                    )
                }

                messages.forEach { msg ->
                    Column(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalAlignment = if (msg.isMe) Alignment.End else Alignment.Start,
                    ) {
                        Surface(
                            shape = RoundedCornerShape(12.dp),
                            color = if (msg.isMe) x2f.monero.copy(alpha = 0.16f) else x2f.surfaceRaised,
                            border = BorderStroke(
                                1.dp,
                                if (msg.isMe) x2f.monero.copy(alpha = 0.35f) else x2f.line.copy(alpha = 0.2f),
                            ),
                        ) {
                            Column(modifier = Modifier.padding(horizontal = 12.dp, vertical = 8.dp)) {
                                Text(
                                    text = "${msg.sender} · ${msg.time}",
                                    fontSize = 11.sp,
                                    color = x2f.inkMuted,
                                )
                                Spacer(Modifier.height(2.dp))
                                Text(
                                    text = msg.body,
                                    fontSize = 13.sp,
                                    color = x2f.ink,
                                )
                            }
                        }
                    }
                }

                if (sensitiveFindings.isNotEmpty()) {
                    val kindList = sensitiveFindings.joinToString(", ") { it.displayLabel() }
                    Surface(
                        shape = RoundedCornerShape(10.dp),
                        color = x2f.caution.copy(alpha = 0.13f),
                        border = BorderStroke(1.dp, x2f.caution.copy(alpha = 0.45f)),
                        modifier = Modifier.fillMaxWidth(),
                    ) {
                        Row(
                            modifier = Modifier.padding(horizontal = 10.dp, vertical = 8.dp),
                            verticalAlignment = Alignment.Top,
                        ) {
                            Icon(
                                imageVector = Icons.Default.Warning,
                                contentDescription = "Sensitive text warning",
                                tint = x2f.caution,
                                modifier = Modifier.size(16.dp),
                            )
                            Spacer(Modifier.width(8.dp))
                            Text(
                                text = "Heads up: looks like you typed a $kindList — keep personal banking/contact details out of chat when possible.",
                                color = x2f.caution,
                                fontSize = 12.sp,
                                lineHeight = 16.sp,
                            )
                        }
                    }
                }

                Row(
                    modifier = Modifier.fillMaxWidth(),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    OutlinedTextField(
                        value = draftMessage,
                        onValueChange = { draftMessage = it },
                        placeholder = { Text("Message ${trade.counterparty}…", fontSize = 13.sp, color = x2f.inkMuted) },
                        singleLine = true,
                        modifier = Modifier.weight(1f),
                        shape = RoundedCornerShape(10.dp),
                        colors = OutlinedTextFieldDefaults.colors(
                            focusedBorderColor = if (sensitiveFindings.isNotEmpty()) x2f.caution else x2f.monero,
                            unfocusedBorderColor = if (sensitiveFindings.isNotEmpty()) x2f.caution.copy(alpha = 0.7f) else x2f.line.copy(alpha = 0.3f),
                            focusedTextColor = x2f.ink,
                            unfocusedTextColor = x2f.ink,
                        ),
                    )
                    Spacer(Modifier.width(8.dp))
                    Button(
                        onClick = {
                            val trimmed = draftMessage.trim()
                            if (trimmed.isNotEmpty()) {
                                messages.add(DemoChatMessage("you", trimmed, "now", isMe = true))
                                draftMessage = ""
                            }
                        },
                        shape = RoundedCornerShape(10.dp),
                        colors = ButtonDefaults.buttonColors(containerColor = x2f.monero, contentColor = x2f.onMonero),
                    ) {
                        Text("Send", fontWeight = FontWeight.SemiBold)
                    }
                }

                OutlinedButton(
                    onClick = onOpenRefund,
                    modifier = Modifier.fillMaxWidth(),
                    shape = RoundedCornerShape(10.dp),
                    border = BorderStroke(1.dp, x2f.line.copy(alpha = 0.3f)),
                ) {
                    Text("Preview refund & tx key screen", color = x2f.inkMuted, fontSize = 12.sp)
                }
            }
        }
    }
}

@Composable
private fun KeyRow(
    label: String,
    status: String,
    signed: Boolean,
    isMod: Boolean = false,
) {
    val x2f = LocalX2fColors.current
    Row(
        modifier = Modifier.fillMaxWidth(),
        horizontalArrangement = Arrangement.SpaceBetween,
    ) {
        Text(text = label, color = x2f.inkMuted, fontSize = 13.sp)
        Text(
            text = status,
            fontFamily = FontFamily.Monospace,
            fontSize = 13.sp,
            fontWeight = FontWeight.SemiBold,
            color = when {
                signed -> x2f.good
                isMod -> x2f.mod
                else -> x2f.caution
            },
        )
    }
}
