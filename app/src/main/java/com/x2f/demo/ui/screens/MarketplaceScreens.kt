package com.x2f.demo.ui.screens

import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Check
import androidx.compose.material.icons.filled.Star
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
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.x2f.demo.model.DemoFixtures
import com.x2f.demo.model.DemoOffer
import com.x2f.demo.model.DemoTrade
import com.x2f.demo.model.EscrowStage
import com.x2f.demo.model.TradeSide
import com.x2f.demo.core.state.LIVE_TRADE_START_UNAVAILABLE_BODY
import com.x2f.demo.core.state.LIVE_TRADE_START_UNAVAILABLE_TITLE
import com.x2f.demo.ui.components.X2fAvatar
import com.x2f.demo.ui.components.X2fBadgePill
import com.x2f.demo.ui.components.X2fCard
import com.x2f.demo.ui.components.X2fFactRow
import com.x2f.demo.ui.components.X2fNoticeBanner
import com.x2f.demo.ui.components.X2fPrimaryButton
import com.x2f.demo.ui.components.X2fScreenHeader
import com.x2f.demo.ui.components.X2fSecondaryButton
import com.x2f.demo.ui.theme.LocalX2fColors
import java.util.Locale
import kotlin.math.roundToInt

// ---------------------------------------------------------------------------
// 1. OfferQuoteScreen
// ---------------------------------------------------------------------------

@OptIn(ExperimentalLayoutApi::class)
@Composable
fun OfferQuoteScreen(
    offer: DemoOffer,
    /** Null: trade start is unavailable (live API mode); a notice replaces the button. */
    onStartTrade: ((fiatCad: Double, xmr: Double) -> Unit)?,
    onOpenProfile: () -> Unit,
    onBack: () -> Unit,
) {
    val x2f = LocalX2fColors.current
    var cadInput by remember(offer.id) { mutableStateOf("350") }
    val fiatCad = cadInput.toDoubleOrNull() ?: 0.0
    val xmrAmount = if (offer.priceCad > 0.0) fiatCad / offer.priceCad else 0.0
    val feeEachXmr = xmrAmount * 0.005
    val isInRange = fiatCad >= offer.minCad && fiatCad <= offer.maxCad
    val quickAmounts = listOf(100, 250, 500, 1000)

    Column(
        modifier = Modifier
            .fillMaxSize()
            .background(x2f.ground)
            .verticalScroll(rememberScrollState())
            .padding(16.dp),
        verticalArrangement = Arrangement.spacedBy(12.dp),
    ) {
        X2fScreenHeader(
            title = if (offer.side == TradeSide.BUY) "Buy XMR" else "Sell XMR",
            subtitle = "${offer.method} · $${formatCad(offer.priceCad)} CAD/XMR",
            onBack = onBack,
            badge = "2-of-3 Escrow",
            badgeColor = x2f.escrow,
        )

        // Hero quote calculator card
        X2fCard(borderColor = x2f.monero.copy(alpha = 0.45f)) {
            Text(
                text = if (offer.side == TradeSide.BUY) "YOU RECEIVE" else "YOU SEND",
                color = x2f.inkMuted,
                fontSize = 11.sp,
                fontWeight = FontWeight.SemiBold,
                letterSpacing = 0.8.sp,
            )
            Spacer(Modifier.height(4.dp))
            Row(
                verticalAlignment = Alignment.Bottom,
                horizontalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                Text(
                    text = formatXmr(xmrAmount),
                    color = x2f.moneroInk,
                    fontFamily = FontFamily.Monospace,
                    fontWeight = FontWeight.Bold,
                    fontSize = 34.sp,
                    lineHeight = 38.sp,
                )
                Text(
                    text = "XMR",
                    color = x2f.inkMuted,
                    fontFamily = FontFamily.Monospace,
                    fontWeight = FontWeight.SemiBold,
                    fontSize = 16.sp,
                    modifier = Modifier.padding(bottom = 5.dp),
                )
            }

            Spacer(Modifier.height(14.dp))

            OutlinedTextField(
                value = cadInput,
                onValueChange = { raw ->
                    val cleaned = raw.filter { it.isDigit() || it == '.' }
                    if (cleaned.count { it == '.' } <= 1) {
                        cadInput = cleaned
                    }
                },
                label = { Text("Amount in CAD") },
                prefix = {
                    Text(
                        text = "$",
                        color = x2f.inkMuted,
                        fontFamily = FontFamily.Monospace,
                        fontWeight = FontWeight.SemiBold,
                    )
                },
                suffix = {
                    Text(
                        text = "CAD",
                        color = x2f.inkMuted,
                        fontFamily = FontFamily.Monospace,
                        fontSize = 13.sp,
                    )
                },
                singleLine = true,
                keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Decimal),
                colors = x2fTextFieldColors(),
                shape = RoundedCornerShape(12.dp),
                modifier = Modifier.fillMaxWidth(),
            )

            Spacer(Modifier.height(10.dp))

            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                quickAmounts.forEach { preset ->
                    val selected = cadInput == preset.toString()
                    Surface(
                        shape = RoundedCornerShape(999.dp),
                        color = if (selected) x2f.monero.copy(alpha = 0.18f) else x2f.surfaceRaised,
                        border = BorderStroke(
                            1.dp,
                            if (selected) x2f.monero else x2f.line.copy(alpha = 0.3f),
                        ),
                        modifier = Modifier
                            .weight(1f)
                            .clickable { cadInput = preset.toString() },
                    ) {
                        Box(
                            modifier = Modifier.padding(vertical = 8.dp),
                            contentAlignment = Alignment.Center,
                        ) {
                            Text(
                                text = "$$preset",
                                color = if (selected) x2f.moneroInk else x2f.ink,
                                fontFamily = FontFamily.Monospace,
                                fontSize = 13.sp,
                                fontWeight = FontWeight.SemiBold,
                            )
                        }
                    }
                }
            }

            Spacer(Modifier.height(8.dp))

            val limitColor = if (cadInput.isNotEmpty() && !isInRange) x2f.danger else x2f.inkMuted
            Text(
                text = if (cadInput.isNotEmpty() && !isInRange) {
                    "Enter an amount between $${offer.minCad} and $${offer.maxCad} CAD"
                } else {
                    "Offer limits: $${offer.minCad} – $${offer.maxCad} CAD"
                },
                color = limitColor,
                fontSize = 12.sp,
            )
        }

        // Fee & escrow transparency card
        X2fCard {
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Text(
                    text = "Fee & escrow transparency",
                    color = x2f.ink,
                    fontWeight = FontWeight.SemiBold,
                    fontSize = 15.sp,
                )
                X2fBadgePill(text = "No custody", accent = x2f.escrow)
            }
            Spacer(Modifier.height(10.dp))
            X2fFactRow(
                label = "Quoted rate",
                value = "$${formatCad(offer.priceCad)} CAD/XMR",
                mono = true,
            )
            X2fFactRow(
                label = "1% escrow fee split",
                value = "0.5% / 0.5% (${formatXmr(feeEachXmr)} XMR ea)",
                mono = true,
            )
            X2fFactRow(
                label = "Escrow mechanism",
                value = "2-of-3 Monero multisig",
                valueColor = x2f.escrow,
            )
            X2fFactRow(
                label = "Payment window",
                value = "90 min after escrow lock",
                mono = true,
            )
            X2fFactRow(
                label = "Method",
                value = offer.method,
            )
        }

        // Clickable trader card -> TraderProfileScreen
        X2fCard(onClick = onOpenProfile) {
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Row(
                    verticalAlignment = Alignment.CenterVertically,
                    modifier = Modifier.weight(1f),
                ) {
                    X2fAvatar(initials = offer.initials)
                    Spacer(Modifier.width(12.dp))
                    Column {
                        Text(
                            text = offer.traderName,
                            color = x2f.ink,
                            fontWeight = FontWeight.SemiBold,
                            fontSize = 16.sp,
                        )
                        Text(
                            text = "${offer.tradesCount} trades · ~${offer.avgReleaseMin}m release",
                            color = x2f.inkMuted,
                            fontSize = 12.sp,
                        )
                    }
                }
                Text(
                    text = "Profile ›",
                    color = x2f.escrow,
                    fontWeight = FontWeight.SemiBold,
                    fontSize = 13.sp,
                )
            }
            if (offer.badges.isNotEmpty()) {
                Spacer(Modifier.height(10.dp))
                FlowRow(
                    horizontalArrangement = Arrangement.spacedBy(6.dp),
                    verticalArrangement = Arrangement.spacedBy(6.dp),
                ) {
                    offer.badges.forEach { badge ->
                        X2fBadgePill(
                            text = badge,
                            accent = badgeAccentFor(badge),
                        )
                    }
                }
            }
        }

        if (onStartTrade != null) {
            X2fPrimaryButton(
                text = "Start 2-of-3 Escrow Trade",
                enabled = isInRange && xmrAmount > 0.0,
                onClick = { onStartTrade(fiatCad, xmrAmount) },
            )
        } else {
            X2fNoticeBanner(
                title = LIVE_TRADE_START_UNAVAILABLE_TITLE,
                body = LIVE_TRADE_START_UNAVAILABLE_BODY,
                accent = x2f.caution,
            )
        }

        Spacer(Modifier.height(8.dp))
    }
}

// ---------------------------------------------------------------------------
// 2. MyOffersScreen
// ---------------------------------------------------------------------------

@Composable
fun MyOffersScreen(
    offers: List<DemoOffer>,
    onTogglePause: (String) -> Unit,
    onPostNew: () -> Unit,
) {
    val x2f = LocalX2fColors.current
    val activeCount = offers.count { !it.paused }
    val pausedCount = offers.count { it.paused }

    LazyColumn(
        modifier = Modifier
            .fillMaxSize()
            .background(x2f.ground),
        contentPadding = PaddingValues(16.dp),
        verticalArrangement = Arrangement.spacedBy(12.dp),
    ) {
        item {
            X2fScreenHeader(
                title = "My offers",
                subtitle = "$activeCount active · $pausedCount paused",
                badge = "${offers.size} total",
                badgeColor = x2f.monero,
            )
        }

        item {
            X2fPrimaryButton(
                text = "+ Post new offer",
                onClick = onPostNew,
            )
        }

        if (offers.isEmpty()) {
            item {
                X2fCard {
                    Text(
                        text = "No offers posted yet",
                        color = x2f.ink,
                        fontWeight = FontWeight.SemiBold,
                        fontSize = 16.sp,
                    )
                    Spacer(Modifier.height(4.dp))
                    Text(
                        text = "Create a Buy or Sell offer to set your own margin, payment method, and CAD limits.",
                        color = x2f.inkMuted,
                        fontSize = 13.sp,
                    )
                }
            }
        } else {
            items(offers, key = { it.id }) { offer ->
                MyOfferCard(
                    offer = offer,
                    onTogglePause = { onTogglePause(offer.id) },
                )
            }
        }
    }
}

@Composable
private fun MyOfferCard(
    offer: DemoOffer,
    onTogglePause: () -> Unit,
) {
    val x2f = LocalX2fColors.current
    val isLive = !offer.paused
    val sideLabel = if (offer.side == TradeSide.BUY) "BUY XMR" else "SELL XMR"
    val sideColor = if (offer.side == TradeSide.BUY) x2f.good else x2f.moneroInk
    val sign = if (offer.spreadPct >= 0.0) "+" else ""

    X2fCard(
        borderColor = if (offer.paused) x2f.caution.copy(alpha = 0.45f) else null,
    ) {
        Row(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.SpaceBetween,
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Row(
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                X2fBadgePill(text = sideLabel, accent = sideColor)
                X2fBadgePill(
                    text = if (isLive) "Live" else "Paused",
                    accent = if (isLive) x2f.good else x2f.caution,
                )
            }
            Row(verticalAlignment = Alignment.CenterVertically) {
                Text(
                    text = if (isLive) "Active" else "Paused",
                    color = if (isLive) x2f.good else x2f.inkMuted,
                    fontSize = 12.sp,
                    fontWeight = FontWeight.SemiBold,
                )
                Spacer(Modifier.width(8.dp))
                Switch(
                    checked = isLive,
                    onCheckedChange = { onTogglePause() },
                    colors = SwitchDefaults.colors(
                        checkedThumbColor = x2f.onMonero,
                        checkedTrackColor = x2f.good,
                        uncheckedThumbColor = x2f.inkMuted,
                        uncheckedTrackColor = x2f.surfaceRaised,
                        uncheckedBorderColor = x2f.line.copy(alpha = 0.45f),
                    ),
                )
            }
        }

        Spacer(Modifier.height(10.dp))

        Row(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.SpaceBetween,
            verticalAlignment = Alignment.Bottom,
        ) {
            Column {
                Text(
                    text = offer.method,
                    color = x2f.ink,
                    fontWeight = FontWeight.SemiBold,
                    fontSize = 16.sp,
                )
                Spacer(Modifier.height(2.dp))
                Text(
                    text = "Limits: $${offer.minCad} – $${offer.maxCad} CAD",
                    color = x2f.inkMuted,
                    fontFamily = FontFamily.Monospace,
                    fontSize = 12.sp,
                )
            }
            Column(horizontalAlignment = Alignment.End) {
                Text(
                    text = "$${formatCad(offer.priceCad)}",
                    color = x2f.ink,
                    fontFamily = FontFamily.Monospace,
                    fontWeight = FontWeight.Bold,
                    fontSize = 20.sp,
                )
                Text(
                    text = "$sign${formatCad(offer.spreadPct)}% vs spot",
                    color = if (offer.spreadPct >= 0.0) x2f.moneroInk else x2f.good,
                    fontFamily = FontFamily.Monospace,
                    fontSize = 12.sp,
                )
            }
        }

        val reason = offer.hiddenReason ?: if (offer.paused) {
            "Paused by you — resume to list in Browse"
        } else {
            null
        }
        if (reason != null) {
            Spacer(Modifier.height(12.dp))
            X2fNoticeBanner(
                title = "Hidden from Browse",
                body = reason,
                accent = x2f.caution,
            )
        }
    }
}

// ---------------------------------------------------------------------------
// 3. PostOfferScreen
// ---------------------------------------------------------------------------

@OptIn(ExperimentalLayoutApi::class)
@Composable
fun PostOfferScreen(
    onCreated: (DemoOffer) -> Unit,
    onBack: () -> Unit,
) {
    val x2f = LocalX2fColors.current
    var side by remember { mutableStateOf(TradeSide.SELL) }
    val paymentMethods = listOf("Interac e-Transfer", "Cash by mail", "SEPA Instant", "Zelle")
    var selectedMethod by remember { mutableStateOf(paymentMethods.first()) }
    var marginPct by remember { mutableFloatStateOf(1.5f) }
    var minCadText by remember { mutableStateOf("100") }
    var maxCadText by remember { mutableStateOf("2500") }
    var termsNote by remember {
        mutableStateOf("Fast release once payment clears. Account name must match verified sender.")
    }

    val roundedMargin = (marginPct * 100f).roundToInt() / 100.0
    val computedPrice = DemoFixtures.SPOT_CAD * (1.0 + roundedMargin / 100.0)
    val parsedMin = minCadText.toIntOrNull() ?: 0
    val parsedMax = maxCadText.toIntOrNull() ?: 0
    val limitsValid = parsedMin >= 20 && parsedMax > parsedMin
    val sign = if (roundedMargin >= 0.0) "+" else ""

    Column(
        modifier = Modifier
            .fillMaxSize()
            .background(x2f.ground)
            .verticalScroll(rememberScrollState())
            .padding(16.dp),
        verticalArrangement = Arrangement.spacedBy(14.dp),
    ) {
        X2fScreenHeader(
            title = "Post new offer",
            subtitle = "Spot: $${formatCad(DemoFixtures.SPOT_CAD)} CAD/XMR",
            onBack = onBack,
            badge = "2-of-3 Escrow",
            badgeColor = x2f.escrow,
        )

        // Buy / Sell toggle
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .clip(RoundedCornerShape(12.dp))
                .background(x2f.surface)
                .padding(4.dp),
            horizontalArrangement = Arrangement.spacedBy(4.dp),
        ) {
            MarketplaceSegment(
                label = "Buy XMR",
                selected = side == TradeSide.BUY,
                onClick = { side = TradeSide.BUY },
                modifier = Modifier.weight(1f),
            )
            MarketplaceSegment(
                label = "Sell XMR",
                selected = side == TradeSide.SELL,
                onClick = { side = TradeSide.SELL },
                modifier = Modifier.weight(1f),
            )
        }

        // Payment method picker
        X2fCard {
            Text(
                text = "Payment method",
                color = x2f.ink,
                fontWeight = FontWeight.SemiBold,
                fontSize = 15.sp,
            )
            Spacer(Modifier.height(10.dp))
            FlowRow(
                horizontalArrangement = Arrangement.spacedBy(8.dp),
                verticalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                paymentMethods.forEach { method ->
                    val selected = method == selectedMethod
                    Surface(
                        shape = RoundedCornerShape(999.dp),
                        color = if (selected) x2f.monero.copy(alpha = 0.18f) else x2f.surfaceRaised,
                        border = BorderStroke(
                            1.dp,
                            if (selected) x2f.monero else x2f.line.copy(alpha = 0.35f),
                        ),
                        modifier = Modifier.clickable { selectedMethod = method },
                    ) {
                        Text(
                            text = method,
                            color = if (selected) x2f.moneroInk else x2f.inkMuted,
                            fontSize = 13.sp,
                            fontWeight = FontWeight.SemiBold,
                            modifier = Modifier.padding(horizontal = 12.dp, vertical = 7.dp),
                        )
                    }
                }
            }
        }

        // Margin slider & live price preview
        X2fCard(borderColor = x2f.monero.copy(alpha = 0.4f)) {
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Text(
                    text = "Margin vs spot",
                    color = x2f.ink,
                    fontWeight = FontWeight.SemiBold,
                    fontSize = 15.sp,
                )
                X2fBadgePill(
                    text = "$sign${formatCad(roundedMargin)}%",
                    accent = if (roundedMargin >= 0.0) x2f.moneroInk else x2f.good,
                )
            }

            Spacer(Modifier.height(8.dp))

            Row(
                verticalAlignment = Alignment.Bottom,
                horizontalArrangement = Arrangement.spacedBy(6.dp),
            ) {
                Text(
                    text = "$${formatCad(computedPrice)}",
                    color = x2f.ink,
                    fontFamily = FontFamily.Monospace,
                    fontWeight = FontWeight.Bold,
                    fontSize = 28.sp,
                )
                Text(
                    text = "CAD / XMR",
                    color = x2f.inkMuted,
                    fontFamily = FontFamily.Monospace,
                    fontSize = 13.sp,
                    modifier = Modifier.padding(bottom = 4.dp),
                )
            }

            Spacer(Modifier.height(6.dp))

            Slider(
                value = marginPct,
                onValueChange = { marginPct = it },
                valueRange = -2f..6f,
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
                Text("-2.0%", color = x2f.inkMuted, fontFamily = FontFamily.Monospace, fontSize = 11.sp)
                Text("Spot", color = x2f.inkMuted, fontFamily = FontFamily.Monospace, fontSize = 11.sp)
                Text("+6.0%", color = x2f.inkMuted, fontFamily = FontFamily.Monospace, fontSize = 11.sp)
            }
        }

        // Trade limits
        X2fCard {
            Text(
                text = "Trade limits (CAD)",
                color = x2f.ink,
                fontWeight = FontWeight.SemiBold,
                fontSize = 15.sp,
            )
            Spacer(Modifier.height(10.dp))
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.spacedBy(10.dp),
            ) {
                OutlinedTextField(
                    value = minCadText,
                    onValueChange = { minCadText = it.filter(Char::isDigit) },
                    label = { Text("Min CAD") },
                    prefix = { Text("$", color = x2f.inkMuted, fontFamily = FontFamily.Monospace) },
                    singleLine = true,
                    keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Number),
                    colors = x2fTextFieldColors(),
                    shape = RoundedCornerShape(10.dp),
                    modifier = Modifier.weight(1f),
                )
                OutlinedTextField(
                    value = maxCadText,
                    onValueChange = { maxCadText = it.filter(Char::isDigit) },
                    label = { Text("Max CAD") },
                    prefix = { Text("$", color = x2f.inkMuted, fontFamily = FontFamily.Monospace) },
                    singleLine = true,
                    keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Number),
                    colors = x2fTextFieldColors(),
                    shape = RoundedCornerShape(10.dp),
                    modifier = Modifier.weight(1f),
                )
            }
            if (!limitsValid) {
                Spacer(Modifier.height(6.dp))
                Text(
                    text = "Min must be at least $20 CAD and less than Max.",
                    color = x2f.danger,
                    fontSize = 12.sp,
                )
            }
        }

        // Terms note
        X2fCard {
            Text(
                text = "Offer terms",
                color = x2f.ink,
                fontWeight = FontWeight.SemiBold,
                fontSize = 15.sp,
            )
            Spacer(Modifier.height(8.dp))
            OutlinedTextField(
                value = termsNote,
                onValueChange = { termsNote = it },
                placeholder = { Text("Payment instructions, hours, verification notes...") },
                minLines = 3,
                colors = x2fTextFieldColors(),
                shape = RoundedCornerShape(10.dp),
                modifier = Modifier.fillMaxWidth(),
            )
        }

        X2fPrimaryButton(
            text = "Publish offer",
            enabled = limitsValid,
            onClick = {
                val created = DemoOffer(
                    id = "my-${System.currentTimeMillis() % 100000}",
                    traderName = "you",
                    initials = "YO",
                    side = side,
                    method = selectedMethod,
                    priceCad = (computedPrice * 100.0).roundToInt() / 100.0,
                    spreadPct = roundedMargin,
                    minCad = parsedMin,
                    maxCad = parsedMax,
                    tradesCount = 47,
                    avgReleaseMin = 5,
                    badges = listOf("Security key verified", "Clean record"),
                    paused = false,
                    hiddenReason = null,
                )
                onCreated(created)
            },
        )

        Spacer(Modifier.height(8.dp))
    }
}

// ---------------------------------------------------------------------------
// 4. MyTradesScreen
// ---------------------------------------------------------------------------

@Composable
fun MyTradesScreen(
    trades: List<DemoTrade>,
    onOpenTrade: (DemoTrade) -> Unit,
    onOpenFund: () -> Unit,
    onOpenDispute: () -> Unit,
) {
    val x2f = LocalX2fColors.current
    val filters = listOf("All", "Active", "Completed")
    var selectedFilter by remember { mutableStateOf("All") }

    val filtered = remember(trades, selectedFilter) {
        when (selectedFilter) {
            "Active" -> trades.filter { it.stage != EscrowStage.RELEASED }
            "Completed" -> trades.filter { it.stage == EscrowStage.RELEASED }
            else -> trades
        }
    }
    val activeCount = trades.count { it.stage != EscrowStage.RELEASED }
    val completedCount = trades.count { it.stage == EscrowStage.RELEASED }

    LazyColumn(
        modifier = Modifier
            .fillMaxSize()
            .background(x2f.ground),
        contentPadding = PaddingValues(16.dp),
        verticalArrangement = Arrangement.spacedBy(12.dp),
    ) {
        item {
            X2fScreenHeader(
                title = "My trades",
                subtitle = "$activeCount active · $completedCount completed",
                badge = "2-of-3 Escrow",
                badgeColor = x2f.escrow,
            )
        }

        // Filter chips
        item {
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                filters.forEach { label ->
                    val selected = label == selectedFilter
                    Surface(
                        shape = RoundedCornerShape(999.dp),
                        color = if (selected) x2f.monero.copy(alpha = 0.18f) else x2f.surface,
                        border = BorderStroke(
                            1.dp,
                            if (selected) x2f.monero else x2f.line.copy(alpha = 0.35f),
                        ),
                        modifier = Modifier.clickable { selectedFilter = label },
                    ) {
                        Text(
                            text = label,
                            color = if (selected) x2f.moneroInk else x2f.inkMuted,
                            fontSize = 13.sp,
                            fontWeight = FontWeight.SemiBold,
                            modifier = Modifier.padding(horizontal = 14.dp, vertical = 7.dp),
                        )
                    }
                }
            }
        }

        // Quick demo jump buttons
        item {
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.spacedBy(10.dp),
            ) {
                X2fSecondaryButton(
                    text = "Fund Escrow",
                    onClick = onOpenFund,
                    accent = x2f.escrow,
                    modifier = Modifier.weight(1f),
                )
                X2fSecondaryButton(
                    text = "Dispute Room",
                    onClick = onOpenDispute,
                    accent = x2f.mod,
                    modifier = Modifier.weight(1f),
                )
            }
        }

        if (filtered.isEmpty()) {
            item {
                X2fCard {
                    Text(
                        text = "No $selectedFilter trades",
                        color = x2f.ink,
                        fontWeight = FontWeight.SemiBold,
                        fontSize = 16.sp,
                    )
                    Spacer(Modifier.height(4.dp))
                    Text(
                        text = "Browse offers to start a new 2-of-3 multisig trade.",
                        color = x2f.inkMuted,
                        fontSize = 13.sp,
                    )
                }
            }
        } else {
            items(filtered, key = { it.code }) { trade ->
                TradeSummaryCard(
                    trade = trade,
                    onClick = { onOpenTrade(trade) },
                )
            }
        }
    }
}

@Composable
private fun TradeSummaryCard(
    trade: DemoTrade,
    onClick: () -> Unit,
) {
    val x2f = LocalX2fColors.current
    val isReleased = trade.stage == EscrowStage.RELEASED

    X2fCard(onClick = onClick) {
        Row(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.SpaceBetween,
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Text(
                text = trade.code,
                color = x2f.inkMuted,
                fontFamily = FontFamily.Monospace,
                fontWeight = FontWeight.SemiBold,
                fontSize = 12.sp,
            )
            MiniEscrowProgressPill(stage = trade.stage)
        }

        Spacer(Modifier.height(10.dp))

        Row(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.SpaceBetween,
            verticalAlignment = Alignment.Bottom,
        ) {
            Column {
                Text(
                    text = trade.counterparty,
                    color = x2f.ink,
                    fontWeight = FontWeight.SemiBold,
                    fontSize = 16.sp,
                )
                Spacer(Modifier.height(2.dp))
                Text(
                    text = trade.paymentMethod,
                    color = x2f.inkMuted,
                    fontSize = 13.sp,
                )
            }
            Column(horizontalAlignment = Alignment.End) {
                Text(
                    text = "${trade.xmrAmount} XMR",
                    color = x2f.moneroInk,
                    fontFamily = FontFamily.Monospace,
                    fontWeight = FontWeight.Bold,
                    fontSize = 18.sp,
                )
                Text(
                    text = trade.fiatAmount,
                    color = x2f.inkMuted,
                    fontFamily = FontFamily.Monospace,
                    fontSize = 12.sp,
                )
            }
        }

        Spacer(Modifier.height(10.dp))
        X2fHairlineDivider()
        Spacer(Modifier.height(8.dp))

        Row(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.SpaceBetween,
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Text(
                text = if (isReleased) {
                    "Completed · 2/2 signatures"
                } else {
                    "${trade.minutesLeft}m left · ${trade.confirmations}/10 confs"
                },
                color = if (isReleased) x2f.good else x2f.inkMuted,
                fontSize = 12.sp,
                fontWeight = FontWeight.Medium,
            )
            Text(
                text = "Open trade ›",
                color = x2f.escrow,
                fontSize = 12.sp,
                fontWeight = FontWeight.SemiBold,
            )
        }
    }
}

@Composable
private fun MiniEscrowProgressPill(stage: EscrowStage) {
    val x2f = LocalX2fColors.current
    val stages = EscrowStage.entries
    val currentIndex = stages.indexOf(stage)
    val accent = when (stage) {
        EscrowStage.SECURED -> x2f.escrow
        EscrowStage.PAID -> x2f.caution
        EscrowStage.SIGNING -> x2f.monero
        EscrowStage.RELEASED -> x2f.good
    }

    Surface(
        shape = RoundedCornerShape(999.dp),
        color = accent.copy(alpha = 0.14f),
        border = BorderStroke(1.dp, accent.copy(alpha = 0.42f)),
    ) {
        Row(
            modifier = Modifier.padding(horizontal = 9.dp, vertical = 4.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(5.dp),
        ) {
            stages.forEachIndexed { idx, _ ->
                Box(
                    modifier = Modifier
                        .size(6.dp)
                        .clip(CircleShape)
                        .background(
                            if (idx <= currentIndex) accent else x2f.line.copy(alpha = 0.35f),
                        ),
                )
            }
            Spacer(Modifier.width(2.dp))
            Text(
                text = stage.label,
                color = accent,
                fontSize = 11.sp,
                fontWeight = FontWeight.SemiBold,
            )
        }
    }
}

// ---------------------------------------------------------------------------
// 5. TraderProfileScreen
// ---------------------------------------------------------------------------

private data class VerifiedBadgeSpec(
    val title: String,
    val meaning: String,
    val matchPrefix: String,
)

private data class SampleTraderReview(
    val reviewer: String,
    val age: String,
    val summary: String,
    val body: String,
)

@Composable
fun TraderProfileScreen(
    offer: DemoOffer,
    onStartTrade: () -> Unit,
    onBlockTrader: () -> Unit,
    onBack: () -> Unit,
) {
    val x2f = LocalX2fColors.current

    val allSixBadges = remember {
        listOf(
            VerifiedBadgeSpec(
                title = "Trusted",
                meaning = "100+ completed trades with at least 98% positive feedback.",
                matchPrefix = "Trusted",
            ),
            VerifiedBadgeSpec(
                title = "Security key verified",
                meaning = "Hardware FIDO2 / WebAuthn key bound to this trading account.",
                matchPrefix = "Security key",
            ),
            VerifiedBadgeSpec(
                title = "Fast",
                meaning = "Median escrow release time under 10 minutes across recent trades.",
                matchPrefix = "Fast",
            ),
            VerifiedBadgeSpec(
                title = "Veteran",
                meaning = "2+ years of continuous, verified trading history on X2F.",
                matchPrefix = "Veteran",
            ),
            VerifiedBadgeSpec(
                title = "PGP verified",
                meaning = "Cryptographically signed PGP public key anchored to profile.",
                matchPrefix = "PGP",
            ),
            VerifiedBadgeSpec(
                title = "Clean record",
                meaning = "Zero lost disputes, chargebacks, or unresolved liens on file.",
                matchPrefix = "Clean",
            ),
        )
    }

    val sampleReviews = remember(offer.method) {
        listOf(
            SampleTraderReview(
                reviewer = "maple_buyer",
                age = "2 days ago",
                summary = "1.20 XMR · ${offer.method}",
                body = "Instant release right after transfer settled. Clear terms and smooth chat.",
            ),
            SampleTraderReview(
                reviewer = "cedar_node",
                age = "1 week ago",
                summary = "0.65 XMR · ${offer.method}",
                body = "Zero friction 2-of-3 multisig trade. Released in under 5 minutes.",
            ),
            SampleTraderReview(
                reviewer = "aurora_xmr",
                age = "2 weeks ago",
                summary = "2.40 XMR · ${offer.method}",
                body = "Responsive desk, accurate quote, and clean escrow handoff. Would trade again.",
            ),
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
            title = "Trader profile",
            onBack = onBack,
            badge = "Verified",
            badgeColor = x2f.good,
        )

        // Large avatar + stats card
        X2fCard {
            Row(
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(14.dp),
            ) {
                Surface(
                    shape = CircleShape,
                    color = x2f.monero.copy(alpha = 0.16f),
                    border = BorderStroke(1.5.dp, x2f.monero.copy(alpha = 0.65f)),
                    modifier = Modifier.size(68.dp),
                ) {
                    Box(contentAlignment = Alignment.Center) {
                        Text(
                            text = offer.initials,
                            color = x2f.moneroInk,
                            fontWeight = FontWeight.Bold,
                            fontSize = 24.sp,
                        )
                    }
                }
                Column(modifier = Modifier.weight(1f)) {
                    Text(
                        text = offer.traderName,
                        color = x2f.ink,
                        fontWeight = FontWeight.Bold,
                        fontSize = 22.sp,
                    )
                    Spacer(Modifier.height(2.dp))
                    Text(
                        text = "Active trader · ${offer.method}",
                        color = x2f.inkMuted,
                        fontSize = 13.sp,
                    )
                    Spacer(Modifier.height(6.dp))
                    X2fBadgePill(text = "2-of-3 Multisig Ready", accent = x2f.escrow)
                }
            }

            Spacer(Modifier.height(16.dp))

            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                ProfileStatTile(
                    value = "${offer.tradesCount}",
                    label = "Trades",
                    modifier = Modifier.weight(1f),
                )
                ProfileStatTile(
                    value = "~${offer.avgReleaseMin}m",
                    label = "Avg release",
                    modifier = Modifier.weight(1f),
                )
                ProfileStatTile(
                    value = "99.7%",
                    label = "Completion",
                    valueColor = x2f.good,
                    modifier = Modifier.weight(1f),
                )
            }
        }

        // All 6 Verified Badges with meanings
        X2fCard {
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Text(
                    text = "Verified badges",
                    color = x2f.ink,
                    fontWeight = FontWeight.SemiBold,
                    fontSize = 16.sp,
                )
                Text(
                    text = "All 6 badges",
                    color = x2f.inkMuted,
                    fontSize = 12.sp,
                )
            }
            Spacer(Modifier.height(12.dp))

            allSixBadges.forEachIndexed { index, spec ->
                val earned = offer.badges.any {
                    it.startsWith(spec.matchPrefix, ignoreCase = true)
                }
                val accent = badgeAccentFor(spec.title)
                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(vertical = 7.dp),
                    verticalAlignment = Alignment.Top,
                    horizontalArrangement = Arrangement.spacedBy(10.dp),
                ) {
                    Box(
                        modifier = Modifier
                            .padding(top = 2.dp)
                            .size(22.dp)
                            .clip(CircleShape)
                            .background(
                                if (earned) accent.copy(alpha = 0.2f) else x2f.surfaceRaised,
                            ),
                        contentAlignment = Alignment.Center,
                    ) {
                        if (earned) {
                            Icon(
                                imageVector = Icons.Default.Check,
                                contentDescription = "Earned",
                                tint = accent,
                                modifier = Modifier.size(14.dp),
                            )
                        } else {
                            Box(
                                modifier = Modifier
                                    .size(6.dp)
                                    .clip(CircleShape)
                                    .background(x2f.line.copy(alpha = 0.5f)),
                            )
                        }
                    }
                    Column(modifier = Modifier.weight(1f)) {
                        Row(
                            verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.spacedBy(8.dp),
                        ) {
                            X2fBadgePill(
                                text = spec.title,
                                accent = if (earned) accent else null,
                            )
                            if (earned) {
                                Text(
                                    text = "Verified",
                                    color = accent,
                                    fontSize = 11.sp,
                                    fontWeight = FontWeight.SemiBold,
                                )
                            }
                        }
                        Spacer(Modifier.height(4.dp))
                        Text(
                            text = spec.meaning,
                            color = x2f.inkMuted,
                            fontSize = 12.sp,
                            lineHeight = 17.sp,
                        )
                    }
                }
                if (index < allSixBadges.lastIndex) {
                    X2fHairlineDivider()
                }
            }
        }

        // Recent reviews (3 positive/clean sample reviews)
        X2fCard {
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Text(
                    text = "Recent reviews",
                    color = x2f.ink,
                    fontWeight = FontWeight.SemiBold,
                    fontSize = 16.sp,
                )
                X2fBadgePill(text = "100% Positive", accent = x2f.good)
            }
            Spacer(Modifier.height(10.dp))

            sampleReviews.forEachIndexed { idx, review ->
                Column(modifier = Modifier.padding(vertical = 8.dp)) {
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
                                imageVector = Icons.Default.Star,
                                contentDescription = "Positive review",
                                tint = x2f.good,
                                modifier = Modifier.size(15.dp),
                            )
                            Text(
                                text = review.reviewer,
                                color = x2f.ink,
                                fontWeight = FontWeight.SemiBold,
                                fontSize = 14.sp,
                            )
                        }
                        Text(
                            text = review.age,
                            color = x2f.inkMuted,
                            fontSize = 12.sp,
                        )
                    }
                    Spacer(Modifier.height(3.dp))
                    Text(
                        text = review.summary,
                        color = x2f.escrow,
                        fontFamily = FontFamily.Monospace,
                        fontSize = 11.sp,
                    )
                    Spacer(Modifier.height(4.dp))
                    Text(
                        text = review.body,
                        color = x2f.ink,
                        fontSize = 13.sp,
                        lineHeight = 19.sp,
                    )
                }
                if (idx < sampleReviews.lastIndex) {
                    X2fHairlineDivider()
                }
            }
        }

        X2fPrimaryButton(
            text = "Trade with ${offer.traderName}",
            onClick = onStartTrade,
        )

        X2fSecondaryButton(
            text = "Block user",
            onClick = onBlockTrader,
            accent = x2f.danger,
        )

        Spacer(Modifier.height(8.dp))
    }
}

// ---------------------------------------------------------------------------
// Shared private helpers
// ---------------------------------------------------------------------------

@Composable
private fun MarketplaceSegment(
    label: String,
    selected: Boolean,
    onClick: () -> Unit,
    modifier: Modifier = Modifier,
) {
    val x2f = LocalX2fColors.current
    Box(
        modifier = modifier
            .clip(RoundedCornerShape(10.dp))
            .background(if (selected) x2f.monero else x2f.surface)
            .clickable(onClick = onClick)
            .padding(vertical = 10.dp),
        contentAlignment = Alignment.Center,
    ) {
        Text(
            text = label,
            color = if (selected) x2f.onMonero else x2f.inkMuted,
            fontWeight = FontWeight.Bold,
            fontSize = 15.sp,
        )
    }
}

@Composable
private fun ProfileStatTile(
    value: String,
    label: String,
    modifier: Modifier = Modifier,
    valueColor: Color? = null,
) {
    val x2f = LocalX2fColors.current
    Surface(
        shape = RoundedCornerShape(12.dp),
        color = x2f.surfaceRaised,
        modifier = modifier,
    ) {
        Column(
            modifier = Modifier.padding(vertical = 12.dp, horizontal = 8.dp),
            horizontalAlignment = Alignment.CenterHorizontally,
        ) {
            Text(
                text = value,
                color = valueColor ?: x2f.ink,
                fontFamily = FontFamily.Monospace,
                fontWeight = FontWeight.Bold,
                fontSize = 18.sp,
            )
            Spacer(Modifier.height(2.dp))
            Text(
                text = label,
                color = x2f.inkMuted,
                fontSize = 12.sp,
            )
        }
    }
}

@Composable
private fun X2fHairlineDivider() {
    val x2f = LocalX2fColors.current
    Box(
        modifier = Modifier
            .fillMaxWidth()
            .height(1.dp)
            .background(x2f.line.copy(alpha = 0.2f)),
    )
}

@Composable
private fun x2fTextFieldColors() = OutlinedTextFieldDefaults.colors(
    focusedTextColor = LocalX2fColors.current.ink,
    unfocusedTextColor = LocalX2fColors.current.ink,
    focusedContainerColor = LocalX2fColors.current.surfaceRaised,
    unfocusedContainerColor = LocalX2fColors.current.surfaceRaised,
    focusedBorderColor = LocalX2fColors.current.monero,
    unfocusedBorderColor = LocalX2fColors.current.line.copy(alpha = 0.4f),
    focusedLabelColor = LocalX2fColors.current.moneroInk,
    unfocusedLabelColor = LocalX2fColors.current.inkMuted,
    cursorColor = LocalX2fColors.current.monero,
)

@Composable
private fun badgeAccentFor(badge: String): Color {
    val x2f = LocalX2fColors.current
    return when {
        badge.startsWith("Trusted", ignoreCase = true) -> x2f.good
        badge.startsWith("Security key", ignoreCase = true) -> x2f.escrow
        badge.startsWith("Fast", ignoreCase = true) -> x2f.moneroInk
        badge.startsWith("Veteran", ignoreCase = true) -> x2f.team
        badge.startsWith("PGP", ignoreCase = true) -> x2f.mod
        badge.startsWith("Clean", ignoreCase = true) -> x2f.good
        else -> x2f.inkMuted
    }
}

private fun formatCad(amount: Double): String = String.format(Locale.US, "%.2f", amount)

private fun formatXmr(amount: Double): String = String.format(Locale.US, "%.4f", amount)
