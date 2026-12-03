package com.x2f.demo.ui.screens

import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.horizontalScroll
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
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.x2f.demo.model.DemoFixtures
import com.x2f.demo.model.DemoOffer
import com.x2f.demo.model.TradeSide
import com.x2f.demo.ui.theme.LocalX2fColors

@Composable
fun BrowseScreen(
    onSelectOffer: (DemoOffer) -> Unit,
    modifier: Modifier = Modifier,
) {
    val x2f = LocalX2fColors.current
    var side by remember { mutableStateOf(TradeSide.BUY) }
    var methodFilter by remember { mutableStateOf("All methods") }

    val methods = listOf("All methods", "Interac e-Transfer", "Cash by mail", "SEPA Instant")
    val filtered = remember(side, methodFilter) {
        DemoFixtures.offers.filter { offer ->
            offer.side == side && (methodFilter == "All methods" || offer.method == methodFilter)
        }
    }

    LazyColumn(
        modifier = modifier
            .fillMaxSize()
            .background(x2f.ground),
        contentPadding = PaddingValues(16.dp),
        verticalArrangement = Arrangement.spacedBy(12.dp),
    ) {
        item {
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Column {
                    Text(
                        text = "Browse offers",
                        style = MaterialTheme.typography.displaySmall,
                        color = x2f.ink,
                    )
                    Text(
                        text = "1 XMR = $${"%.2f".format(DemoFixtures.SPOT_CAD)} CAD spot",
                        fontFamily = FontFamily.Monospace,
                        fontSize = 13.sp,
                        color = x2f.inkMuted,
                    )
                }
                Surface(
                    shape = RoundedCornerShape(999.dp),
                    color = x2f.escrow.copy(alpha = 0.14f),
                    border = BorderStroke(1.dp, x2f.escrow.copy(alpha = 0.45f)),
                ) {
                    Text(
                        text = "2-of-3 Escrow",
                        color = x2f.escrow,
                        fontSize = 12.sp,
                        fontWeight = FontWeight.SemiBold,
                        modifier = Modifier.padding(horizontal = 10.dp, vertical = 5.dp),
                    )
                }
            }
        }

        item {
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .clip(RoundedCornerShape(12.dp))
                    .background(x2f.surface)
                    .padding(4.dp),
                horizontalArrangement = Arrangement.spacedBy(4.dp),
            ) {
                SideSegment(
                    label = "Buy XMR",
                    selected = side == TradeSide.BUY,
                    onClick = { side = TradeSide.BUY },
                    modifier = Modifier.weight(1f),
                )
                SideSegment(
                    label = "Sell XMR",
                    selected = side == TradeSide.SELL,
                    onClick = { side = TradeSide.SELL },
                    modifier = Modifier.weight(1f),
                )
            }
        }

        item {
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .horizontalScroll(rememberScrollState()),
                horizontalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                methods.forEach { method ->
                    val selected = method == methodFilter
                    Surface(
                        shape = RoundedCornerShape(999.dp),
                        color = if (selected) x2f.monero.copy(alpha = 0.18f) else x2f.surface,
                        border = BorderStroke(
                            1.dp,
                            if (selected) x2f.monero else x2f.line.copy(alpha = 0.35f),
                        ),
                        modifier = Modifier.clickable { methodFilter = method },
                    ) {
                        Text(
                            text = method,
                            color = if (selected) x2f.moneroInk else x2f.inkMuted,
                            fontSize = 13.sp,
                            fontWeight = FontWeight.Medium,
                            modifier = Modifier.padding(horizontal = 12.dp, vertical = 7.dp),
                        )
                    }
                }
            }
        }

        items(filtered, key = { it.id }) { offer ->
            OfferCard(offer = offer, onSelect = { onSelectOffer(offer) })
        }
    }
}

@Composable
private fun SideSegment(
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

@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun OfferCard(
    offer: DemoOffer,
    onSelect: () -> Unit,
) {
    val x2f = LocalX2fColors.current
    Surface(
        shape = RoundedCornerShape(16.dp),
        color = x2f.surface,
        border = BorderStroke(1.dp, x2f.line.copy(alpha = 0.28f)),
        modifier = Modifier.fillMaxWidth(),
    ) {
        Column(modifier = Modifier.padding(16.dp)) {
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Row(verticalAlignment = Alignment.CenterVertically) {
                    Box(
                        modifier = Modifier
                            .size(36.dp)
                            .clip(CircleShape)
                            .background(x2f.surfaceRaised),
                        contentAlignment = Alignment.Center,
                    ) {
                        Text(
                            text = offer.initials,
                            color = x2f.moneroInk,
                            fontWeight = FontWeight.Bold,
                            fontSize = 13.sp,
                        )
                    }
                    Spacer(Modifier.width(10.dp))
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
                Column(horizontalAlignment = Alignment.End) {
                    Text(
                        text = "$${"%.2f".format(offer.priceCad)}",
                        fontFamily = FontFamily.Monospace,
                        fontWeight = FontWeight.SemiBold,
                        fontSize = 20.sp,
                        color = x2f.ink,
                    )
                    val sign = if (offer.spreadPct >= 0) "+" else ""
                    Text(
                        text = "${sign}${"%.2f".format(offer.spreadPct)}% vs spot",
                        fontFamily = FontFamily.Monospace,
                        fontSize = 11.sp,
                        color = if (offer.spreadPct <= 1.8) x2f.good else x2f.caution,
                    )
                }
            }

            Spacer(Modifier.height(10.dp))

            FlowRow(
                horizontalArrangement = Arrangement.spacedBy(6.dp),
                verticalArrangement = Arrangement.spacedBy(6.dp),
            ) {
                offer.badges.forEach { badge ->
                    Surface(
                        shape = RoundedCornerShape(999.dp),
                        color = x2f.surfaceRaised,
                    ) {
                        Text(
                            text = badge,
                            color = x2f.inkMuted,
                            fontSize = 11.sp,
                            fontWeight = FontWeight.Medium,
                            modifier = Modifier.padding(horizontal = 8.dp, vertical = 4.dp),
                        )
                    }
                }
            }

            Spacer(Modifier.height(12.dp))

            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Column {
                    Text(
                        text = offer.method,
                        color = x2f.ink,
                        fontSize = 14.sp,
                        fontWeight = FontWeight.Medium,
                    )
                    Text(
                        text = "$${offer.minCad} – $${offer.maxCad} CAD",
                        fontFamily = FontFamily.Monospace,
                        color = x2f.inkMuted,
                        fontSize = 12.sp,
                    )
                }
                Button(
                    onClick = onSelect,
                    shape = RoundedCornerShape(10.dp),
                    colors = ButtonDefaults.buttonColors(
                        containerColor = x2f.monero,
                        contentColor = x2f.onMonero,
                    ),
                ) {
                    Text(
                        text = if (offer.side == TradeSide.BUY) "Buy" else "Sell",
                        fontWeight = FontWeight.Bold,
                    )
                }
            }
        }
    }
}
