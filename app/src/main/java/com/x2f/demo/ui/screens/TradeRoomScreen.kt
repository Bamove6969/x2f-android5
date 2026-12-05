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
import androidx.compose.material.icons.filled.Lock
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
import androidx.compose.runtime.key
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.activity.compose.BackHandler
import com.x2f.demo.core.state.DisputeOpenRules
import com.x2f.demo.core.state.DisputeRoomRules
import com.x2f.demo.core.state.verifiedFactsOf
import com.x2f.demo.core.state.TradeReviewFlow
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.tooling.preview.Preview
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.x2f.demo.core.network.LockedRateDto
import com.x2f.demo.core.network.TradeViewDto
import com.x2f.demo.core.network.TraderSummaryDto
import com.x2f.demo.core.network.X2fStreamState
import com.x2f.demo.core.security.detectSensitiveText
import com.x2f.demo.core.state.LiveChatMessage
import com.x2f.demo.core.state.LiveTradeUiState
import com.x2f.demo.core.state.LiveTradeViewModel
import com.x2f.demo.core.state.PaymentProofResult
import com.x2f.demo.core.state.PaymentProofRules
import com.x2f.demo.core.state.ReleaseGate
import com.x2f.demo.core.state.ReleaseWarnings
import com.x2f.demo.core.state.roomIntegrityFailed
import com.x2f.demo.core.state.selfDestructText
import com.x2f.demo.core.state.RulingCheck
import com.x2f.demo.core.state.RulingSummary
import com.x2f.demo.model.DemoChatMessage
import com.x2f.demo.model.DemoFixtures
import com.x2f.demo.model.DemoTrade
import com.x2f.demo.model.EscrowStage
import com.x2f.demo.ui.theme.LocalX2fColors
import com.x2f.demo.ui.theme.X2fTheme
import kotlinx.coroutines.delay

/**
 * Demo trade room driven by [DemoTrade] fixtures (the design walkthrough). The live room is the
 * [TradeRoomScreen] overload that takes a [LiveTradeViewModel].
 */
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
                                try {
                                    tryAwaitRelease()
                                } finally {
                                    // Also on cancellation (pointerInput restarted mid-hold).
                                    holding = false
                                }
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

// ---------------------------------------------------------------------------------------------
// Live trade room (core/state/LiveTradeViewModel.kt)
// ---------------------------------------------------------------------------------------------

/**
 * The live trade room: renders [LiveTradeViewModel.state] through [tradeRoomUiOf] and sends every
 * action to the ViewModel, which runs its own checks again before anything is posted or signed.
 *
 * Shown under [com.x2f.demo.model.DemoRoute.TRADE_ROOM], which is in SENSITIVE_ROUTES (FLAG_SECURE).
 *
 * The payout prompt's "Yes, it's my wallet" goes to [LiveTradeViewModel.onConfirmPayout], which pins
 * the prompted address on this device (PayoutPinStore, KeystoreVault).
 */
@Composable
fun TradeRoomScreen(
    viewModel: LiveTradeViewModel,
    modifier: Modifier = Modifier,
    /** The signed-in account's public name (web confirmSkip.ts `setConfirmUser`), or null while unknown. */
    confirmUser: String? = null,
) {
    val state by viewModel.state.collectAsStateWithLifecycle()
    val ui = remember(state) { tradeRoomUiOf(state) }
    LaunchedEffect(confirmUser) { viewModel.setConfirmUser(confirmUser) }
    // Gap 10 (web TradeRoom `useSelfDestruct`): once this device's copies are gone, the room shows only that.
    val noSelfDestruct = remember { kotlinx.coroutines.flow.MutableStateFlow(false) }
    val gone by (viewModel.selfDestruct?.gone ?: noSelfDestruct).collectAsStateWithLifecycle()
    val broken = roomIntegrityFailed(state)
    if (gone && !broken) {
        SelfDestructedRoom(modifier)
        return
    }
    val warnings = viewModel.releaseWarnings
    // Recomposes when the warning's marks load or change (they are read off the main thread).
    val noWarnings = remember { kotlinx.coroutines.flow.MutableStateFlow(false) }
    val warningsPassed by (warnings?.passed ?: noWarnings).collectAsStateWithLifecycle()
    val context = androidx.compose.ui.platform.LocalContext.current
    val trade = state.trade
    // The server's clock, read again every TICK_MS (web DisputeScreen / DisputeLocked) and on each new view.
    var serverNow by remember { mutableStateOf(viewModel.serverNow()) }
    LaunchedEffect(trade) {
        while (true) {
            serverNow = viewModel.serverNow()
            delay(DisputeOpenRules.TICK_MS)
        }
    }
    // The open form (web /trade/:code/dispute) is shown in the room's place, under the room's FLAG_SECURE route.
    var disputing by rememberSaveable(state.tradeCode) { mutableStateOf(false) }
    val now = serverNow
    if (disputing && trade != null && now != null) {
        BackHandler { disputing = false }
        LiveDisputeOpenForm(
            trade = trade,
            nowMs = now,
            escrowRun = state.escrowRun,
            busy = state.busy != null,
            onOpen = viewModel::onOpenDispute,
            onBack = { disputing = false },
            modifier = modifier,
        )
        return
    }
    val entry = if (trade != null && now != null) DisputeOpenRules.entry(trade, now) else DisputeOpenRules.Entry.None
    val disputeRoom by viewModel.disputeRoom.state.collectAsStateWithLifecycle()
    // web DisputeSlot / FileAppeal: the dispute, its ruling (verified outcomes only) and the appeal, above the chat.
    val disputeSection: (@Composable () -> Unit)? = trade?.takeIf { DisputeRoomRules.hasDispute(it) || it.appealUntil != null }?.let { t ->
        {
            LiveDisputeSection(
                trade = t,
                room = disputeRoom,
                trust = { d -> DisputeRoomRules.rulingTrust(d, t.role, verifiedFactsOf(state, disputeRoom.ownAddressEnd)) },
                serverNow = viewModel::serverNow,
                onAppeal = viewModel.disputeRoom::appeal,
                onPoll = viewModel::pollDisputeWhileShown,
                onRetry = viewModel::refresh,
            )
        }
    }
    // The cancel's server clock (web serverClock), ticking as BuyerWaitFund's useTick(5_000).
    var nowMs by remember { mutableStateOf(System.currentTimeMillis()) }
    LaunchedEffect(Unit) {
        while (true) {
            delay(5_000)
            nowMs = System.currentTimeMillis()
        }
    }
    val cancelUi = remember(state, nowMs) { cancelUiOf(state, nowMs + state.cancel.serverOffsetMs) }
    TradeRoomLiveContent(
        selfDestructNotice = if (broken) null else trade?.let(::selfDestructText),
        // Keyed on [warningsPassed]: a new hook (and a recomposition) whenever the loaded marks change.
        releaseWarning = remember(warnings, trade, ui.xmrAmount, ui.fiatAmount, warningsPassed) {
            if (warnings != null && trade != null) {
                ReleaseWarningHook(
                    due = { outcome, needsConfirmation -> warnings.due(viewModel.state.value.trade, outcome, needsConfirmation) },
                    copy = ReleaseWarnings.copyOf(trade, ui.xmrAmount, ui.fiatAmount),
                    ack = warnings::ack,
                )
            } else {
                null
            }
        },
        ui = ui,
        onMarkPaid = viewModel::onMarkPaid,
        onRelease = { confirmFinish -> viewModel.onRelease(confirmFinish) },
        onSendChat = { text, expectPrivate -> viewModel.onSendChat(text, expectPrivate) },
        onRefresh = viewModel::refresh,
        onConfirmPayout = viewModel::onConfirmPayout,
        // Without the server's time nothing time-bound is offered (web useServerClock): no button at all.
        onOpenDispute = if (trade != null && now != null) ({ disputing = true }) else null,
        modifier = modifier,
        dispute = if (trade != null && now != null) LiveDisputeSlot(trade, entry, now) else null,
        disputeSection = disputeSection,
        onDraftReturned = viewModel::onReturnedDraftTaken,
        onSendPaymentProof = viewModel::onSendPaymentProof,
        refundSlot = { SellerRefundSlotContent(state, viewModel.sellerRefund) },
        onOpenWallet = { uri ->
            // Once per trade on this device (fund.ts mark `opened`); the link is the one the card built from the
            // verified address and amount. No wallet app: the QR code and address show (the mark is set).
            if (viewModel.claimWalletOpen()) {
                runCatching {
                    context.startActivity(
                        android.content.Intent(android.content.Intent.ACTION_VIEW, android.net.Uri.parse(uri))
                            .addFlags(android.content.Intent.FLAG_ACTIVITY_NEW_TASK),
                    )
                }
            }
        },
        onFundStarted = viewModel::onFundStarted,
        onCancelTrade = viewModel::onCancelTrade,
        review = if (broken) null else viewModel.tradeReview,
        cancel = cancelUi,
        cancelActions = TradeRoomCancelActions(
            onBuyerCancel = viewModel::onBuyerCancel,
            onAccept = viewModel::onAcceptCancel,
            onDecline = viewModel::onDeclineCancel,
            onRetry = viewModel::onRetryCancel,
            onWithdraw = viewModel::onWithdrawCancel,
            onConfirm = viewModel::onConfirmCancel,
        ),
    )
}

/** Stateless body of the live room (previews pass a fake [TradeRoomUi]). */
@Composable
fun TradeRoomLiveContent(
    ui: TradeRoomUi,
    onMarkPaid: () -> Unit,
    onRelease: (confirmFinish: Boolean) -> Unit,
    onSendChat: (String, Boolean?) -> Unit,
    onRefresh: () -> Unit,
    /** Gets the [TradeRoomUi.payoutPromptToken] of the prompt the user tapped. */
    onConfirmPayout: (promptToken: String) -> Unit,
    /** Null: no "Open dispute" button. */
    onOpenDispute: (() -> Unit)?,
    modifier: Modifier = Modifier,
    /** The composer took back the [TradeRoomUi.returnedDraft] with this token. */
    onDraftReturned: (token: Long) -> Unit = {},
    /** The payment-proof form's "Send proof" (tx ID, tx key, then the outcome). */
    onSendPaymentProof: (txHash: String, txKey: String, done: (PaymentProofResult) -> Unit) -> Unit = { _, _, _ -> },
    /** The seller's refund screens (SellerRefundSection.kt), shown under the amount. */
    refundSlot: @Composable () -> Unit = {},
    /** Web SelfDestructNotice: "This trade self-destructs on …", or null. */
    selfDestructNotice: String? = null,
    /** Web ReleaseWarning (once per trade); null: no warning. */
    releaseWarning: ReleaseWarningHook? = null,
    /** The live room's dispute entry (web DisputeEntry): when set, it alone decides what the dispute button shows. */
    dispute: LiveDisputeSlot? = null,
    /** The seller's hold completed with this `monero:` link. */
    onOpenWallet: (uri: String) -> Unit = {},
    /** The seller copied the escrow address or amount (`fund-started`). */
    onFundStarted: () -> Unit = {},
    /** The seller's cancel on the funding card (walk-away or propose-cancel). */
    onCancelTrade: () -> Unit = {},
    /** The live room's dispute, ruling and appeal (web DisputeSlot), shown under the connection notice. */
    disputeSection: (@Composable () -> Unit)? = null,
    /** Gap 12 (web TradeReview.tsx): the finished trade's rating; null: none. */
    review: TradeReviewFlow? = null,
    /** The buyer's cancel and the mutual cancel (TradeRoomCancel.kt); null shows none. */
    cancel: TradeRoomCancelUi? = null,
    cancelActions: TradeRoomCancelActions = TradeRoomCancelActions(),
) {
    val x2f = LocalX2fColors.current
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
            Column(modifier = Modifier.weight(1f)) {
                Text(text = "Trade ${ui.code}", fontFamily = FontFamily.Monospace, fontSize = 13.sp, color = x2f.inkMuted)
                Text(
                    text = ui.counterparty?.let { "with $it" } ?: if (ui.loading) "Loading…" else "Trade unavailable",
                    fontSize = 24.sp,
                    fontWeight = FontWeight.Bold,
                    color = x2f.ink,
                )
            }
            val pillColor = when {
                ui.state == "disputed" -> x2f.danger
                ui.state == "released" -> x2f.good
                ui.closed -> x2f.inkMuted
                else -> x2f.escrow
            }
            Surface(shape = RoundedCornerShape(999.dp), color = pillColor.copy(alpha = 0.16f)) {
                Text(
                    text = ui.stateLabel.uppercase(),
                    fontFamily = FontFamily.Monospace,
                    fontSize = 12.sp,
                    fontWeight = FontWeight.Bold,
                    color = pillColor,
                    modifier = Modifier.padding(horizontal = 10.dp, vertical = 5.dp),
                )
            }
        }

        ui.connectionNotice?.let { notice ->
            LiveNotice(text = notice, tint = if (ui.sessionBlocked) x2f.danger else x2f.caution)
        }

        disputeSection?.invoke()

        ui.step?.let { current ->
            Surface(
                shape = RoundedCornerShape(14.dp),
                color = x2f.surface,
                border = BorderStroke(1.dp, x2f.line.copy(alpha = 0.25f)),
                modifier = Modifier.fillMaxWidth(),
            ) {
                Row(
                    modifier = Modifier.fillMaxWidth().padding(14.dp),
                    horizontalArrangement = Arrangement.SpaceBetween,
                ) {
                    TradeRoomStep.entries.forEach { step ->
                        val done = step.ordinal <= current.ordinal
                        val active = step == current
                        Column(horizontalAlignment = Alignment.CenterHorizontally) {
                            Box(
                                modifier = Modifier
                                    .size(if (active) 14.dp else 10.dp)
                                    .clip(CircleShape)
                                    .background(if (done) x2f.escrow else x2f.surfaceRaised),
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
        }

        if (ui.xmrAmount != null) {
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
                        text = "${ui.xmrAmount} XMR",
                        fontFamily = FontFamily.Monospace,
                        fontSize = 32.sp,
                        fontWeight = FontWeight.Medium,
                        color = x2f.ink,
                    )
                    ui.fiatAmount?.let { Text(text = it, fontSize = 15.sp, color = x2f.inkMuted) }
                    ui.role?.let { Text(text = "You are the $it", fontSize = 13.sp, color = x2f.inkMuted) }
                }
            }
        }

        refundSlot()

        ui.escrowParty?.let { e ->
            LiveStatusCard(
                title = "ESCROW",
                headline = e.headline,
                detail = listOfNotNull(e.received, e.detail).joinToString("\n"),
                tint = if (e.failed) x2f.danger else x2f.escrow,
            )
            e.address?.let { address ->
                // The only deposit address this app shows: derived by this device's own party and committed.
                Surface(
                    shape = RoundedCornerShape(12.dp),
                    color = x2f.surface,
                    border = BorderStroke(1.dp, x2f.line.copy(alpha = 0.28f)),
                    modifier = Modifier.fillMaxWidth(),
                ) {
                    Column(modifier = Modifier.padding(14.dp)) {
                        Text(text = "ESCROW ADDRESS", fontSize = 11.sp, fontWeight = FontWeight.SemiBold, letterSpacing = 0.8.sp, color = x2f.escrow)
                        Spacer(Modifier.height(6.dp))
                        Text(text = address, fontFamily = FontFamily.Monospace, fontSize = 13.sp, color = x2f.ink)
                    }
                }
            }
        }

        // Web TradeFund: the seller's funding, from this device's verified escrow address and funding only.
        ui.sellerFund?.let { fund -> key(ui.code) { SellerFundCard(fund, onOpenWallet, onFundStarted, onCancelTrade) } }

        // Payment details only from this device's own check against the attestation, never from the trade view.
        ui.instructionsWarning?.let { LiveNotice(text = it, tint = x2f.danger) }
        if (ui.instructionsWarning == null) {
            ui.paymentInstructions?.takeIf { it.isNotEmpty() }?.let { text ->
                Surface(
                    shape = RoundedCornerShape(12.dp),
                    color = x2f.surface,
                    border = BorderStroke(1.dp, x2f.line.copy(alpha = 0.28f)),
                    modifier = Modifier.fillMaxWidth(),
                ) {
                    Column(modifier = Modifier.padding(14.dp)) {
                        Text(
                            text = PAYMENT_INSTRUCTIONS_LABEL.uppercase(),
                            fontSize = 11.sp,
                            fontWeight = FontWeight.SemiBold,
                            letterSpacing = 0.8.sp,
                            color = x2f.escrow,
                        )
                        Spacer(Modifier.height(6.dp))
                        Text(text = text, fontSize = 14.sp, color = x2f.ink)
                    }
                }
            }
        }

        when (val r = ui.ruling) {
            TradeRoomRulingUi.Hidden -> Unit
            TradeRoomRulingUi.Unverifiable -> LiveNotice(
                text = "A ruling was published, but this device holds no escrow to verify it against. It is not acted on.",
                tint = x2f.caution,
            )
            is TradeRoomRulingUi.Verified -> LiveStatusCard(title = "RULING · VERIFIED", headline = r.headline, detail = r.detail, tint = x2f.good)
            is TradeRoomRulingUi.Unverified -> LiveStatusCard(title = "RULING · NOT VERIFIED", headline = "Ruling refused on this device", detail = r.detail, tint = x2f.danger)
        }

        // Web DisputeRuling: the ruling orders the seller to send the XMR back; keyed by the trade so a new trade never
        // inherits a typed key.
        ui.paymentProof?.let { payTo -> key(ui.code) { PaymentProofForm(payTo, onSendPaymentProof) } }

        // Never a confirm card without the address it asks about.
        val payoutGlance = ui.payoutGlance
        val payoutToken = ui.payoutPromptToken
        if (ui.payoutPrompt && payoutGlance != null && payoutToken != null) {
            Surface(
                shape = RoundedCornerShape(12.dp),
                color = x2f.caution.copy(alpha = 0.13f),
                border = BorderStroke(1.dp, x2f.caution.copy(alpha = 0.45f)),
                modifier = Modifier.fillMaxWidth(),
            ) {
                Column(modifier = Modifier.padding(14.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    // Copy from web PayoutConfirm.tsx (COPY-UNSIGNED there too).
                    Text(
                        text = "Is this your wallet $payoutGlance?",
                        color = x2f.caution,
                        fontWeight = FontWeight.Bold,
                        fontSize = 14.sp,
                        fontFamily = FontFamily.Monospace,
                    )
                    Text(
                        text = "Check the start and the end in your own wallet app. This device pays this trade only to a wallet you confirm here.",
                        color = x2f.ink,
                        fontSize = 13.sp,
                    )
                    Text(
                        text = "Not yours? Don't send any money. Cancel the trade, or open a dispute if you already paid.",
                        color = x2f.inkMuted,
                        fontSize = 13.sp,
                    )
                    OutlinedButton(
                        onClick = { onConfirmPayout(payoutToken) },
                        enabled = ui.confirmPayoutEnabled,
                        shape = RoundedCornerShape(10.dp),
                        border = BorderStroke(1.dp, x2f.caution.copy(alpha = 0.6f)),
                    ) {
                        Text("Yes, it's my wallet", color = x2f.caution, fontWeight = FontWeight.SemiBold)
                    }
                }
            }
        }

        when (val rel = ui.release) {
            TradeRoomReleaseUi.Hidden -> Unit
            is TradeRoomReleaseUi.Blocked -> LiveStatusCard(
                title = "PAYOUT SET · NOT SIGNABLE",
                headline = "Nothing will be signed",
                detail = rel.detail,
                tint = x2f.caution,
            )
            is TradeRoomReleaseUi.Ready -> key(rel.outcome, rel.needsConfirmation) {
                LiveStatusCard(
                    title = "PAYOUT SET · CHECKED ON THIS DEVICE",
                    headline = "The offered settlement matches the payout set this device computed.",
                    detail = if (rel.needsConfirmation) {
                        "This release was not started on this device. Holding the button confirms you want to finish it."
                    } else {
                        "Signing re-runs every check on this device first."
                    },
                    tint = x2f.good,
                )
                // Web SellerConfirm `onHold`: the completed hold opens the release warning until it was gone past once.
                // Web `open={warnOpen && warnDue}`: the card shows, and its OK releases, only while the warning is still due
                // and the release still enabled (review N3).
                var warnOpen by remember { mutableStateOf(false) }
                val releaseEnabled by rememberUpdatedState(ui.releaseEnabled)
                val showWarning = warnOpen && releaseWarning != null && ui.releaseEnabled &&
                    releaseWarning.due(rel.outcome, rel.needsConfirmation)
                if (warnOpen && !showWarning) LaunchedEffect(Unit) { warnOpen = false }
                if (showWarning && releaseWarning != null) {
                    ReleaseWarningCard(
                        copy = releaseWarning.copy,
                        onOk = { dontShow ->
                            warnOpen = false
                            if (releaseWarning.confirm(dontShow, releaseEnabled, rel.outcome, rel.needsConfirmation)) onRelease(rel.needsConfirmation)
                        },
                        onBack = { warnOpen = false },
                    )
                } else {
                    HoldToSignButton(
                        label = rel.actionLabel,
                        enabled = ui.releaseEnabled,
                        onConfirmed = {
                            if (releaseWarning?.due?.invoke(rel.outcome, rel.needsConfirmation) == true) warnOpen = true else onRelease(rel.needsConfirmation)
                        },
                    )
                }
            }
        }

        // Web Released `reviewSlot` / DisputeRuling: the rating once the API says this side may rate.
        review?.let { TradeReviewSection(it) }
        cancel?.takeIf { it.visible }?.let { TradeRoomCancelSection(it, cancelActions) }

        if (ui.showMarkPaid) {
            OutlinedButton(
                onClick = onMarkPaid,
                enabled = ui.markPaidEnabled,
                modifier = Modifier.fillMaxWidth(),
                shape = RoundedCornerShape(10.dp),
                border = BorderStroke(1.dp, x2f.escrow.copy(alpha = 0.6f)),
            ) {
                Text("I've paid", color = if (ui.markPaidEnabled) x2f.escrow else x2f.inkMuted, fontSize = 13.sp, fontWeight = FontWeight.SemiBold)
            }
            ui.markPaidBlockedText?.let { Text(text = it, color = x2f.inkMuted, fontSize = 12.sp) }
        }

        ui.busyLabel?.let { Text(text = it, color = x2f.escrow, fontSize = 13.sp) }
        ui.errorText?.let { LiveNotice(text = it, tint = x2f.danger) }
        ui.lastTxHash?.let {
            Text(text = "Signed · tx ${it.take(10)}…${it.takeLast(8)}", fontFamily = FontFamily.Monospace, fontSize = 12.sp, color = x2f.good)
        }

        Row(modifier = Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            OutlinedButton(onClick = onRefresh, modifier = Modifier.weight(1f), shape = RoundedCornerShape(10.dp)) {
                Text("Refresh", color = x2f.ink, fontSize = 13.sp)
            }
            if (dispute != null) {
                if (onOpenDispute != null) LiveDisputeEntry(dispute.trade, dispute.entry, dispute.nowMs, onOpenDispute, Modifier.weight(1f))
            } else if (onOpenDispute != null && !ui.closed && ui.state != null && ui.state != "disputed") {
                OutlinedButton(
                    onClick = onOpenDispute,
                    modifier = Modifier.weight(1f),
                    shape = RoundedCornerShape(10.dp),
                    border = BorderStroke(1.dp, x2f.danger.copy(alpha = 0.6f)),
                ) {
                    Text("Open dispute", color = x2f.danger, fontSize = 13.sp, fontWeight = FontWeight.SemiBold)
                }
            }
        }

        // Web TradeRoom: the self-destruct line under the trade (hidden in a room whose integrity check failed).
        selfDestructNotice?.let { SelfDestructNotice(it) }

        LiveChatPanel(ui = ui, onSendChat = onSendChat, onDraftReturned = onDraftReturned)
    }
}

/** What the live room's dispute entry reads: the trade, its [DisputeOpenRules.Entry] and the server's time it was read at. */
data class LiveDisputeSlot(val trade: TradeViewDto, val entry: DisputeOpenRules.Entry, val nowMs: Long)

@Composable
private fun LiveChatPanel(ui: TradeRoomUi, onSendChat: (String, Boolean?) -> Unit, onDraftReturned: (Long) -> Unit) {
    val x2f = LocalX2fColors.current
    var draft by remember { mutableStateOf("") }
    // The lane this draft was started in (web ChatPanel `draftLane`, A1): a mode change while typing never
    // moves the draft to the other lane; Send passes this, and the ViewModel refuses it if the mode changed.
    var draftLane by remember { mutableStateOf<Boolean?>(null) }
    val findings = remember(draft) { detectSensitiveText(draft) }
    val returned = ui.returnedDraft
    LaunchedEffect(returned?.token) {
        // `mode-changed`: nothing was sent and the draft comes back (web ChatPanel keeps it in the box), with
        // anything typed since after it, never dropped; the next Send is a fresh choice in the lane shown now.
        if (returned != null) {
            draft = restoredDraft(returned.text, draft)
            draftLane = null
            onDraftReturned(returned.token)
        }
    }
    Surface(
        shape = RoundedCornerShape(16.dp),
        color = x2f.surface,
        border = BorderStroke(1.dp, x2f.line.copy(alpha = 0.25f)),
        modifier = Modifier.fillMaxWidth(),
    ) {
        Column(modifier = Modifier.padding(14.dp), verticalArrangement = Arrangement.spacedBy(10.dp)) {
            Text(
                text = "ENCRYPTED TRADE CHAT",
                fontSize = 11.sp,
                fontWeight = FontWeight.SemiBold,
                letterSpacing = 0.8.sp,
                color = x2f.inkMuted,
            )
            ui.chatNotice?.let { notice ->
                if (notice.status) {
                    // Web ChatPanel's status line (a state to wait out), not an alert.
                    Text(
                        text = notice.text,
                        fontSize = 12.sp,
                        color = x2f.inkMuted,
                        modifier = Modifier.semantics { liveRegion = LiveRegionMode.Polite },
                    )
                } else {
                    LiveNotice(text = notice.text, tint = if (notice.danger) x2f.danger else x2f.caution)
                }
            }
            ui.chatSystemLine?.let { line ->
                // Design build task 7 (T2): this device granted the chat key to the moderator on the system's dispute.
                Text(text = line, fontSize = 12.sp, color = x2f.inkMuted)
            }
            if (ui.messages.isEmpty() && ui.chatNotice == null) {
                Text(text = "No messages yet.", fontSize = 13.sp, color = x2f.inkMuted)
            }
            ui.messages.forEach { msg ->
                if (msg.system) {
                    // The moderator's signed private mode switch: a system line in the private colour, not a bubble.
                    Row(
                        modifier = Modifier
                            .fillMaxWidth()
                            .clip(RoundedCornerShape(10.dp))
                            .background(x2f.privateBg)
                            .padding(horizontal = 10.dp, vertical = 8.dp),
                        verticalAlignment = Alignment.Top,
                    ) {
                        Icon(imageVector = Icons.Filled.Lock, contentDescription = null, tint = x2f.privateInk, modifier = Modifier.size(14.dp))
                        Spacer(Modifier.width(8.dp))
                        Text(text = msg.body, fontSize = 12.sp, lineHeight = 16.sp, color = x2f.privateInk)
                    }
                    return@forEach
                }
                Column(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalAlignment = if (msg.mine) Alignment.End else Alignment.Start,
                ) {
                    Surface(
                        shape = RoundedCornerShape(12.dp),
                        color = when {
                            msg.privateLane -> x2f.privateBg
                            msg.mine -> x2f.monero.copy(alpha = 0.16f)
                            else -> x2f.surfaceRaised
                        },
                        border = if (msg.privateLane) BorderStroke(1.dp, x2f.privateInk.copy(alpha = 0.45f)) else null,
                    ) {
                        Column(modifier = Modifier.padding(horizontal = 12.dp, vertical = 8.dp)) {
                            if (msg.privateLane) PrivateMarker()
                            Text(text = msg.header, fontSize = 11.sp, color = x2f.inkMuted)
                            Spacer(Modifier.height(2.dp))
                            Text(text = msg.body, fontSize = 13.sp, color = if (msg.unreadable) x2f.caution else x2f.ink)
                        }
                    }
                }
            }
            if (findings.isNotEmpty()) {
                LiveNotice(
                    text = "Heads up: looks like you typed a ${findings.joinToString(", ") { it.displayLabel() }} — keep personal banking/contact details out of chat when possible.",
                    tint = x2f.caution,
                )
            }
            if (ui.chatPrivateMode) PrivateMarker()
            Row(modifier = Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
                OutlinedTextField(
                    value = draft,
                    onValueChange = {
                        draft = it
                        if (it.isBlank()) draftLane = null else if (draftLane == null) draftLane = ui.chatPrivateMode
                    },
                    placeholder = { Text(if (ui.chatPrivateMode) PRIVATE_PLACEHOLDER else "Message…", fontSize = 13.sp, color = x2f.inkMuted) },
                    singleLine = true,
                    modifier = Modifier.weight(1f),
                    shape = RoundedCornerShape(10.dp),
                    colors = OutlinedTextFieldDefaults.colors(
                        focusedBorderColor = if (findings.isNotEmpty()) x2f.caution else if (ui.chatPrivateMode) x2f.privateInk else x2f.monero,
                        unfocusedBorderColor = if (ui.chatPrivateMode) x2f.privateInk.copy(alpha = 0.6f) else x2f.line.copy(alpha = 0.3f),
                        focusedContainerColor = if (ui.chatPrivateMode) x2f.privateBg else x2f.surface,
                        unfocusedContainerColor = if (ui.chatPrivateMode) x2f.privateBg else x2f.surface,
                        focusedTextColor = x2f.ink,
                        unfocusedTextColor = x2f.ink,
                    ),
                )
                Spacer(Modifier.width(8.dp))
                Button(
                    onClick = {
                        val text = draft.trim()
                        if (text.isNotEmpty()) {
                            onSendChat(text, draftLane ?: ui.chatPrivateMode)
                            draft = ""
                            draftLane = null
                        }
                    },
                    enabled = ui.canSendChat,
                    shape = RoundedCornerShape(10.dp),
                    colors = ButtonDefaults.buttonColors(containerColor = x2f.monero, contentColor = x2f.onMonero),
                ) {
                    Text("Send", fontWeight = FontWeight.SemiBold)
                }
            }
        }
    }
}

/**
 * Web TxProofForm: after sending the XMR the seller types the transaction ID and key its wallet shows, and X2F checks
 * the payment on its node. The fields live in [remember] only, never rememberSaveable: the tx key is a secret and must
 * never reach a Bundle; the key field uses a password keyboard so the IME neither suggests nor learns it.
 */
@Composable
internal fun PaymentProofForm(
    payTo: TradeRoomPaymentProofUi,
    onSend: (txHash: String, txKey: String, done: (PaymentProofResult) -> Unit) -> Unit,
) {
    val x2f = LocalX2fColors.current
    var hash by remember { mutableStateOf("") }
    var txKey by remember { mutableStateOf("") }
    var busy by remember { mutableStateOf(false) }
    var sent by remember { mutableStateOf<PaymentProofResult.Sent?>(null) }
    var error by remember { mutableStateOf<String?>(null) }
    val done = sent
    if (done != null) {
        LiveNotice(text = done.text, tint = x2f.good)
        return
    }
    val ready = PaymentProofRules.ready(hash, txKey)
    val fieldColors = OutlinedTextFieldDefaults.colors(
        focusedBorderColor = x2f.monero,
        unfocusedBorderColor = x2f.line.copy(alpha = 0.3f),
        focusedContainerColor = x2f.surface,
        unfocusedContainerColor = x2f.surface,
        focusedTextColor = x2f.ink,
        unfocusedTextColor = x2f.ink,
    )
    Surface(
        shape = RoundedCornerShape(12.dp),
        color = x2f.surface,
        border = BorderStroke(1.dp, x2f.line.copy(alpha = 0.28f)),
        modifier = Modifier.fillMaxWidth(),
    ) {
        Column(modifier = Modifier.padding(14.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
            Text(text = "Send the XMR, then prove it", fontSize = 15.sp, fontWeight = FontWeight.SemiBold, color = x2f.ink)
            Text(text = "Send exactly ${payTo.amountXmr} XMR to the buyer's address for this trade:", fontSize = 13.sp, color = x2f.inkMuted)
            Text(text = payTo.address, fontFamily = FontFamily.Monospace, fontSize = 13.sp, color = x2f.ink)
            Text(text = "Your wallet shows the transaction ID and the transaction key once the XMR is sent.", fontSize = 13.sp, color = x2f.inkMuted)
            OutlinedTextField(
                value = hash,
                onValueChange = { hash = it },
                label = { Text("Transaction ID", fontSize = 12.sp) },
                singleLine = true,
                textStyle = androidx.compose.ui.text.TextStyle(fontFamily = FontFamily.Monospace, fontSize = 13.sp),
                keyboardOptions = androidx.compose.foundation.text.KeyboardOptions(keyboardType = androidx.compose.ui.text.input.KeyboardType.Ascii),
                modifier = Modifier.fillMaxWidth(),
                shape = RoundedCornerShape(10.dp),
                colors = fieldColors,
            )
            OutlinedTextField(
                value = txKey,
                onValueChange = { txKey = it },
                label = { Text("Transaction key", fontSize = 12.sp) },
                singleLine = true,
                textStyle = androidx.compose.ui.text.TextStyle(fontFamily = FontFamily.Monospace, fontSize = 13.sp),
                keyboardOptions = androidx.compose.foundation.text.KeyboardOptions(keyboardType = androidx.compose.ui.text.input.KeyboardType.Password),
                modifier = Modifier.fillMaxWidth(),
                shape = RoundedCornerShape(10.dp),
                colors = fieldColors,
            )
            Button(
                onClick = {
                    if (ready && !busy && !payTo.sending) {
                        busy = true
                        error = null
                        onSend(hash, txKey) { r ->
                            busy = false
                            when (r) {
                                is PaymentProofResult.Sent -> {
                                    sent = r
                                    hash = ""
                                    txKey = ""
                                }
                                is PaymentProofResult.Refused -> error = r.text
                            }
                        }
                    }
                },
                enabled = ready && !busy && !payTo.sending,
                shape = RoundedCornerShape(10.dp),
                colors = ButtonDefaults.buttonColors(containerColor = x2f.monero, contentColor = x2f.onMonero),
            ) {
                Text("Send proof", fontWeight = FontWeight.SemiBold)
            }
            error?.let { Text(text = it, fontSize = 13.sp, color = x2f.danger, modifier = Modifier.semantics { liveRegion = LiveRegionMode.Assertive }) }
        }
    }
}

/**
 * The composer's text once a refused draft comes back. On the web the draft never leaves the box, and
 * typing goes on after it. So the returned text comes first and anything typed since follows,
 * with a space between when neither side has one.
 */
internal fun restoredDraft(returned: String, typed: String): String = when {
    typed.isEmpty() -> returned
    returned.isEmpty() || returned.last().isWhitespace() || typed.first().isWhitespace() -> returned + typed
    else -> "$returned $typed"
}

/** web ChatPanel `PrivateMarker`: a lock and "Private · only you and the moderator see this", in the private colour. */
@Composable
private fun PrivateMarker() {
    val x2f = LocalX2fColors.current
    Row(verticalAlignment = Alignment.CenterVertically) {
        Icon(imageVector = Icons.Filled.Lock, contentDescription = null, tint = x2f.privateInk, modifier = Modifier.size(12.dp))
        Spacer(Modifier.width(4.dp))
        Text(text = PRIVATE_MARKER, fontSize = 11.sp, fontWeight = FontWeight.SemiBold, color = x2f.privateInk)
    }
}

/** Press-and-hold signing: [onConfirmed] fires once a full hold completes while [enabled]. */
@Composable
internal fun HoldToSignButton(label: String, enabled: Boolean, onConfirmed: () -> Unit, stepMs: Long = 35L) {
    val x2f = LocalX2fColors.current
    // HoldToSignState (TradeRoomLiveModel.kt): only an unbroken hold that stayed enabled confirms.
    var hold by remember { mutableStateOf(HoldToSignState()) }
    var progress by remember { mutableFloatStateOf(0f) }
    val currentEnabled by rememberUpdatedState(enabled)
    val currentOnConfirmed by rememberUpdatedState(onConfirmed)
    LaunchedEffect(enabled) {
        hold = hold.enabledChanged(enabled)
    }
    LaunchedEffect(hold.holding, enabled) {
        if (hold.holding && enabled) {
            val steps = 30
            for (i in 1..steps) {
                delay(stepMs)
                progress = i / steps.toFloat()
            }
            val (next, confirm) = hold.countdownFinished(currentEnabled)
            hold = next
            progress = 0f
            if (confirm) currentOnConfirmed()
        } else {
            progress = 0f
        }
    }
    val holding = hold.holding
    val animated by animateFloatAsState(targetValue = progress, label = "holdToSign")
    Box(
        modifier = Modifier
            .fillMaxWidth()
            .height(58.dp)
            .clip(RoundedCornerShape(12.dp))
            .background(if (enabled) x2f.monero.copy(alpha = 0.22f) else x2f.surfaceRaised)
            .pointerInput(enabled) {
                if (enabled) {
                    detectTapGestures(
                        onPress = {
                            hold = hold.press(enabled)
                            try {
                                tryAwaitRelease()
                            } finally {
                                // Also when the gesture is cancelled (pointerInput restarted mid-hold).
                                hold = hold.lift()
                            }
                        },
                    )
                }
            },
        contentAlignment = Alignment.Center,
    ) {
        Box(
            modifier = Modifier
                .fillMaxWidth(animated)
                .fillMaxHeight()
                .align(Alignment.CenterStart)
                .background(x2f.monero),
        )
        Text(
            text = if (holding) "Keep holding…" else label,
            color = when {
                !enabled -> x2f.inkMuted
                animated > 0.5f -> x2f.onMonero
                else -> x2f.moneroInk
            },
            fontWeight = FontWeight.Bold,
            fontSize = 16.sp,
        )
    }
}

@Composable
internal fun LiveStatusCard(title: String, headline: String, detail: String, tint: Color) {
    val x2f = LocalX2fColors.current
    Surface(
        shape = RoundedCornerShape(12.dp),
        color = tint.copy(alpha = 0.10f),
        border = BorderStroke(1.dp, tint.copy(alpha = 0.45f)),
        modifier = Modifier.fillMaxWidth(),
    ) {
        Column(modifier = Modifier.padding(14.dp), verticalArrangement = Arrangement.spacedBy(4.dp)) {
            Text(text = title, fontSize = 11.sp, fontWeight = FontWeight.SemiBold, letterSpacing = 0.8.sp, color = tint)
            Text(text = headline, fontSize = 14.sp, fontWeight = FontWeight.SemiBold, color = x2f.ink)
            Text(text = detail, fontSize = 13.sp, color = x2f.inkMuted)
        }
    }
}

@Composable
internal fun LiveNotice(text: String, tint: Color) {
    Surface(
        shape = RoundedCornerShape(10.dp),
        color = tint.copy(alpha = 0.13f),
        border = BorderStroke(1.dp, tint.copy(alpha = 0.45f)),
        modifier = Modifier.fillMaxWidth(),
    ) {
        Row(modifier = Modifier.padding(horizontal = 10.dp, vertical = 8.dp), verticalAlignment = Alignment.Top) {
            Icon(imageVector = Icons.Default.Warning, contentDescription = null, tint = tint, modifier = Modifier.size(16.dp))
            Spacer(Modifier.width(8.dp))
            Text(text = text, color = tint, fontSize = 12.sp, lineHeight = 16.sp)
        }
    }
}

/** A fake live state for previews only: no network, no escrow, no real addresses. */
internal fun previewLiveTradeState(): LiveTradeUiState = LiveTradeUiState(
    tradeCode = "X2F-PREVIEW",
    loading = false,
    trade = TradeViewDto(
        code = "X2F-PREVIEW",
        role = "buyer",
        poster = "seller",
        state = "disputed",
        counterparty = TraderSummaryDto(displayName = "preview_seller"),
        methodId = "sepa",
        amountAtomic = "250000000000",
        fiatCents = "4200",
        lockedRate = LockedRateDto(currency = "EUR", centsPerXmr = "16800"),
        maxFiatCents = "4200",
        receivedAtomic = "250000000000",
        takenAt = "2026-01-01T00:00:00Z",
        serverNow = "2026-01-01T00:10:00Z",
    ),
    messages = listOf(
        LiveChatMessage("1", "seller", mine = false, at = "12:01", text = "Escrow funded.", privateLane = false),
        LiveChatMessage("2", "buyer", mine = true, at = "12:03", text = null, privateLane = false),
        LiveChatMessage("3", "mod", mine = false, at = "12:05", text = "", privateLane = true, mode = true),
        LiveChatMessage("4", "mod", mine = false, at = "12:06", text = "Please send the bank statement here.", privateLane = true),
    ),
    chatPrivateMode = true,
    stream = X2fStreamState.Connected,
    ruling = RulingCheck.Verified(RulingSummary(winner = "seller", round = 1, paysThisDevice = false)),
    releaseGate = ReleaseGate.Blocked("no-settlement"),
    promptPayoutConfirmation = false,
    markPaidBlock = "not-secured",
)

@Preview(name = "Live trade room", widthDp = 412, heightDp = 1200)
@Composable
private fun TradeRoomLivePreview() {
    X2fTheme {
        TradeRoomLiveContent(
            ui = tradeRoomUiOf(previewLiveTradeState()),
            onMarkPaid = {},
            onRelease = {},
            onSendChat = { _, _ -> },
            onRefresh = {},
            onConfirmPayout = { _ -> },
            onOpenDispute = {},
        )
    }
}
