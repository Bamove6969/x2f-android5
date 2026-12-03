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
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.BasicTextField
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Check
import androidx.compose.material.icons.filled.Close
import androidx.compose.material.icons.filled.KeyboardArrowDown
import androidx.compose.material.icons.filled.Search
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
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
import androidx.compose.ui.graphics.SolidColor
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.x2f.demo.core.catalog.FiatCurrency
import com.x2f.demo.core.catalog.PaymentCatalog
import com.x2f.demo.model.DemoFixtures
import com.x2f.demo.model.DemoOffer
import com.x2f.demo.model.TradeSide
import com.x2f.demo.ui.theme.LocalX2fColors

private const val ALL_METHODS = "All methods"

@Composable
fun BrowseScreen(
    onSelectOffer: (DemoOffer) -> Unit,
    modifier: Modifier = Modifier,
    offers: List<DemoOffer> = DemoFixtures.offers,
) {
    val x2f = LocalX2fColors.current
    var side by remember { mutableStateOf(TradeSide.BUY) }
    var selectedCurrency by remember { mutableStateOf("CAD") }
    var methodFilter by remember { mutableStateOf(ALL_METHODS) }
    var currencyExpanded by remember { mutableStateOf(false) }
    var methodExpanded by remember { mutableStateOf(false) }
    var currencyQuery by remember { mutableStateOf("") }
    var methodQuery by remember { mutableStateOf("") }

    val activeCurrency = remember(selectedCurrency) {
        PaymentCatalog.currencyByCode(selectedCurrency)
    }
    val availableMethods = remember(selectedCurrency) {
        PaymentCatalog.availableFor(selectedCurrency)
    }
    val unavailableMethods = remember(selectedCurrency) {
        PaymentCatalog.unavailableFor(selectedCurrency)
    }
    val filteredTopCurrencies = remember(currencyQuery) {
        val q = currencyQuery.trim()
        PaymentCatalog.currencies.filter { currency ->
            currency.isTop && (
                q.isEmpty() ||
                    currency.code.contains(q, ignoreCase = true) ||
                    currency.name.contains(q, ignoreCase = true)
                )
        }
    }
    val filteredGlobalCurrencies = remember(currencyQuery) {
        val q = currencyQuery.trim()
        PaymentCatalog.currencies.filter { currency ->
            !currency.isTop && (
                q.isEmpty() ||
                    currency.code.contains(q, ignoreCase = true) ||
                    currency.name.contains(q, ignoreCase = true)
                )
        }
    }
    val filteredAvailableMethods = remember(availableMethods, methodQuery) {
        val q = methodQuery.trim()
        if (q.isEmpty()) {
            availableMethods
        } else {
            availableMethods.filter { method ->
                method.label.contains(q, ignoreCase = true) ||
                    method.code.contains(q, ignoreCase = true) ||
                    method.category.label.contains(q, ignoreCase = true)
            }
        }
    }
    val filteredUnavailableMethods = remember(unavailableMethods, methodQuery) {
        val q = methodQuery.trim()
        if (q.isEmpty()) {
            unavailableMethods
        } else {
            unavailableMethods.filter { method ->
                method.label.contains(q, ignoreCase = true) ||
                    method.code.contains(q, ignoreCase = true) ||
                    method.category.label.contains(q, ignoreCase = true)
            }
        }
    }
    val filtered = remember(offers, side, methodFilter) {
        offers.filter { offer ->
            offer.side == side && (methodFilter == ALL_METHODS || offer.method == methodFilter)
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
                        text = "1 XMR = ${activeCurrency.symbol}${"%.2f".format(activeCurrency.demoSpotXmr)} ${activeCurrency.code} spot",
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
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                // Dropdown 1 — Currency
                Box(modifier = Modifier.weight(0.36f)) {
                    Surface(
                        shape = RoundedCornerShape(12.dp),
                        color = x2f.surface,
                        border = BorderStroke(
                            1.dp,
                            if (currencyExpanded) x2f.monero else x2f.line.copy(alpha = 0.35f),
                        ),
                        modifier = Modifier
                            .fillMaxWidth()
                            .clip(RoundedCornerShape(12.dp))
                            .clickable { currencyExpanded = true },
                    ) {
                        Row(
                            modifier = Modifier
                                .fillMaxWidth()
                                .padding(horizontal = 12.dp, vertical = 10.dp),
                            horizontalArrangement = Arrangement.SpaceBetween,
                            verticalAlignment = Alignment.CenterVertically,
                        ) {
                            Column(modifier = Modifier.weight(1f)) {
                                Text(
                                    text = "CURRENCY",
                                    color = x2f.inkMuted,
                                    fontSize = 10.sp,
                                    fontWeight = FontWeight.SemiBold,
                                    letterSpacing = 0.5.sp,
                                )
                                Text(
                                    text = selectedCurrency,
                                    color = x2f.ink,
                                    fontSize = 14.sp,
                                    fontWeight = FontWeight.SemiBold,
                                    maxLines = 1,
                                    overflow = TextOverflow.Ellipsis,
                                )
                            }
                            Icon(
                                imageVector = Icons.Filled.KeyboardArrowDown,
                                contentDescription = "Select currency",
                                tint = if (currencyExpanded) x2f.monero else x2f.inkMuted,
                                modifier = Modifier.size(18.dp),
                            )
                        }
                    }

                    DropdownMenu(
                        expanded = currencyExpanded,
                        onDismissRequest = {
                            currencyExpanded = false
                            currencyQuery = ""
                        },
                        containerColor = x2f.surfaceRaised,
                        shape = RoundedCornerShape(12.dp),
                        border = BorderStroke(1.dp, x2f.line.copy(alpha = 0.35f)),
                        modifier = Modifier
                            .widthIn(min = 240.dp)
                            .heightIn(max = 420.dp),
                    ) {
                        DropdownSearchField(
                            query = currencyQuery,
                            onQueryChange = { currencyQuery = it },
                            placeholder = "Search currency…",
                        )

                        if (filteredTopCurrencies.isNotEmpty()) {
                            Text(
                                text = "TOP CURRENCIES",
                                color = x2f.inkMuted,
                                fontSize = 11.sp,
                                fontWeight = FontWeight.SemiBold,
                                letterSpacing = 0.6.sp,
                                modifier = Modifier.padding(horizontal = 16.dp, vertical = 6.dp),
                            )
                            filteredTopCurrencies.forEach { option ->
                                CurrencyDropdownItem(
                                    option = option,
                                    isSelected = option.code == selectedCurrency,
                                    onClick = {
                                        selectedCurrency = option.code
                                        if (methodFilter != ALL_METHODS) {
                                            val stillAvailable = PaymentCatalog
                                                .availableFor(option.code)
                                                .any { it.label == methodFilter }
                                            if (!stillAvailable) {
                                                methodFilter = ALL_METHODS
                                            }
                                        }
                                        currencyExpanded = false
                                        currencyQuery = ""
                                    },
                                )
                            }
                        }

                        if (filteredTopCurrencies.isNotEmpty() && filteredGlobalCurrencies.isNotEmpty()) {
                            HorizontalDivider(
                                color = x2f.line.copy(alpha = 0.25f),
                                modifier = Modifier.padding(vertical = 4.dp),
                            )
                        }

                        if (filteredGlobalCurrencies.isNotEmpty()) {
                            Text(
                                text = "ALL CURRENCIES (A–Z)",
                                color = x2f.inkMuted,
                                fontSize = 11.sp,
                                fontWeight = FontWeight.SemiBold,
                                letterSpacing = 0.6.sp,
                                modifier = Modifier.padding(horizontal = 16.dp, vertical = 6.dp),
                            )
                            filteredGlobalCurrencies.forEach { option ->
                                CurrencyDropdownItem(
                                    option = option,
                                    isSelected = option.code == selectedCurrency,
                                    onClick = {
                                        selectedCurrency = option.code
                                        if (methodFilter != ALL_METHODS) {
                                            val stillAvailable = PaymentCatalog
                                                .availableFor(option.code)
                                                .any { it.label == methodFilter }
                                            if (!stillAvailable) {
                                                methodFilter = ALL_METHODS
                                            }
                                        }
                                        currencyExpanded = false
                                        currencyQuery = ""
                                    },
                                )
                            }
                        }

                        if (filteredTopCurrencies.isEmpty() && filteredGlobalCurrencies.isEmpty()) {
                            Text(
                                text = "No matching currencies",
                                color = x2f.inkMuted,
                                fontSize = 13.sp,
                                modifier = Modifier.padding(horizontal = 16.dp, vertical = 12.dp),
                            )
                        }
                    }
                }

                // Dropdown 2 — Payment Method
                Box(modifier = Modifier.weight(0.64f)) {
                    val hasSpecificMethod = methodFilter != ALL_METHODS
                    Surface(
                        shape = RoundedCornerShape(12.dp),
                        color = if (hasSpecificMethod) x2f.monero.copy(alpha = 0.10f) else x2f.surface,
                        border = BorderStroke(
                            1.dp,
                            if (methodExpanded || hasSpecificMethod) x2f.monero else x2f.line.copy(alpha = 0.35f),
                        ),
                        modifier = Modifier
                            .fillMaxWidth()
                            .clip(RoundedCornerShape(12.dp))
                            .clickable { methodExpanded = true },
                    ) {
                        Row(
                            modifier = Modifier
                                .fillMaxWidth()
                                .padding(horizontal = 12.dp, vertical = 10.dp),
                            horizontalArrangement = Arrangement.SpaceBetween,
                            verticalAlignment = Alignment.CenterVertically,
                        ) {
                            Column(modifier = Modifier.weight(1f)) {
                                Text(
                                    text = "PAYMENT METHOD",
                                    color = x2f.inkMuted,
                                    fontSize = 10.sp,
                                    fontWeight = FontWeight.SemiBold,
                                    letterSpacing = 0.5.sp,
                                )
                                Text(
                                    text = methodFilter,
                                    color = if (hasSpecificMethod) x2f.moneroInk else x2f.ink,
                                    fontSize = 14.sp,
                                    fontWeight = FontWeight.SemiBold,
                                    maxLines = 1,
                                    overflow = TextOverflow.Ellipsis,
                                )
                            }
                            Icon(
                                imageVector = Icons.Filled.KeyboardArrowDown,
                                contentDescription = "Select payment method",
                                tint = if (methodExpanded || hasSpecificMethod) x2f.monero else x2f.inkMuted,
                                modifier = Modifier.size(18.dp),
                            )
                        }
                    }

                    DropdownMenu(
                        expanded = methodExpanded,
                        onDismissRequest = {
                            methodExpanded = false
                            methodQuery = ""
                        },
                        containerColor = x2f.surfaceRaised,
                        shape = RoundedCornerShape(12.dp),
                        border = BorderStroke(1.dp, x2f.line.copy(alpha = 0.35f)),
                        modifier = Modifier
                            .widthIn(min = 280.dp)
                            .heightIn(max = 420.dp),
                    ) {
                        DropdownSearchField(
                            query = methodQuery,
                            onQueryChange = { methodQuery = it },
                            placeholder = "Search 124 methods…",
                        )

                        // 1. All methods (always selectable when query matches or is empty)
                        val trimmedQuery = methodQuery.trim()
                        if (trimmedQuery.isEmpty() || ALL_METHODS.contains(trimmedQuery, ignoreCase = true)) {
                            val allSelected = methodFilter == ALL_METHODS
                            DropdownMenuItem(
                                text = {
                                    Text(
                                        text = ALL_METHODS,
                                        color = if (allSelected) x2f.moneroInk else x2f.ink,
                                        fontSize = 14.sp,
                                        fontWeight = if (allSelected) FontWeight.Bold else FontWeight.Medium,
                                    )
                                },
                                trailingIcon = if (allSelected) {
                                    {
                                        Icon(
                                            imageVector = Icons.Filled.Check,
                                            contentDescription = null,
                                            tint = x2f.monero,
                                            modifier = Modifier.size(16.dp),
                                        )
                                    }
                                } else {
                                    null
                                },
                                onClick = {
                                    methodFilter = ALL_METHODS
                                    methodExpanded = false
                                    methodQuery = ""
                                },
                                modifier = if (allSelected) {
                                    Modifier.background(x2f.monero.copy(alpha = 0.12f))
                                } else {
                                    Modifier
                                },
                            )
                        }

                        // 2. Section header: AVAILABLE FOR $selectedCurrency (N)
                        Text(
                            text = "AVAILABLE FOR $selectedCurrency (${filteredAvailableMethods.size})",
                            color = x2f.escrow,
                            fontSize = 11.sp,
                            fontWeight = FontWeight.SemiBold,
                            letterSpacing = 0.6.sp,
                            modifier = Modifier.padding(horizontal = 16.dp, vertical = 6.dp),
                        )

                        // 3. Available payment methods
                        filteredAvailableMethods.forEach { method ->
                            val isSelected = methodFilter == method.label
                            DropdownMenuItem(
                                text = {
                                    Text(
                                        text = method.label,
                                        color = if (isSelected) x2f.moneroInk else x2f.ink,
                                        fontSize = 14.sp,
                                        fontWeight = if (isSelected) FontWeight.Bold else FontWeight.Normal,
                                        maxLines = 1,
                                        overflow = TextOverflow.Ellipsis,
                                    )
                                },
                                trailingIcon = if (isSelected) {
                                    {
                                        Icon(
                                            imageVector = Icons.Filled.Check,
                                            contentDescription = null,
                                            tint = x2f.monero,
                                            modifier = Modifier.size(16.dp),
                                        )
                                    }
                                } else {
                                    null
                                },
                                onClick = {
                                    methodFilter = method.label
                                    methodExpanded = false
                                    methodQuery = ""
                                },
                                modifier = if (isSelected) {
                                    Modifier.background(x2f.monero.copy(alpha = 0.12f))
                                } else {
                                    Modifier
                                },
                            )
                        }

                        // 4. Divider + 5. Section header + 6. Unavailable payment methods
                        if (filteredUnavailableMethods.isNotEmpty()) {
                            HorizontalDivider(
                                color = x2f.line.copy(alpha = 0.25f),
                                modifier = Modifier.padding(vertical = 4.dp),
                            )
                            Text(
                                text = "UNAVAILABLE FOR $selectedCurrency (${filteredUnavailableMethods.size})",
                                color = x2f.inkMuted.copy(alpha = 0.50f),
                                fontSize = 11.sp,
                                fontWeight = FontWeight.SemiBold,
                                letterSpacing = 0.6.sp,
                                modifier = Modifier.padding(horizontal = 16.dp, vertical = 6.dp),
                            )
                            filteredUnavailableMethods.forEach { method ->
                                DropdownMenuItem(
                                    text = {
                                        Text(
                                            text = method.label,
                                            color = x2f.inkMuted.copy(alpha = 0.42f),
                                            fontSize = 14.sp,
                                            maxLines = 1,
                                            overflow = TextOverflow.Ellipsis,
                                        )
                                    },
                                    trailingIcon = {
                                        Text(
                                            text = method.currencies?.sorted()?.joinToString(", ").orEmpty(),
                                            fontFamily = FontFamily.Monospace,
                                            color = x2f.inkMuted.copy(alpha = 0.42f),
                                            fontSize = 11.sp,
                                        )
                                    },
                                    enabled = false,
                                    onClick = {},
                                )
                            }
                        }

                        if (filteredAvailableMethods.isEmpty() && filteredUnavailableMethods.isEmpty()) {
                            Text(
                                text = "No matching payment methods",
                                color = x2f.inkMuted,
                                fontSize = 13.sp,
                                modifier = Modifier.padding(horizontal = 16.dp, vertical = 12.dp),
                            )
                        }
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
private fun DropdownSearchField(
    query: String,
    onQueryChange: (String) -> Unit,
    placeholder: String,
) {
    val x2f = LocalX2fColors.current
    Surface(
        shape = RoundedCornerShape(8.dp),
        color = x2f.surface,
        border = BorderStroke(1.dp, x2f.line.copy(alpha = 0.35f)),
        modifier = Modifier
            .fillMaxWidth()
            .padding(horizontal = 10.dp, vertical = 6.dp),
    ) {
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .padding(horizontal = 10.dp, vertical = 8.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(8.dp),
        ) {
            Icon(
                imageVector = Icons.Filled.Search,
                contentDescription = null,
                tint = x2f.inkMuted,
                modifier = Modifier.size(16.dp),
            )
            Box(modifier = Modifier.weight(1f)) {
                if (query.isEmpty()) {
                    Text(
                        text = placeholder,
                        color = x2f.inkMuted.copy(alpha = 0.70f),
                        fontSize = 13.sp,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                    )
                }
                BasicTextField(
                    value = query,
                    onValueChange = onQueryChange,
                    singleLine = true,
                    textStyle = TextStyle(
                        color = x2f.ink,
                        fontSize = 13.sp,
                    ),
                    cursorBrush = SolidColor(x2f.monero),
                    modifier = Modifier.fillMaxWidth(),
                )
            }
            if (query.isNotEmpty()) {
                Icon(
                    imageVector = Icons.Filled.Close,
                    contentDescription = "Clear search",
                    tint = x2f.inkMuted,
                    modifier = Modifier
                        .size(16.dp)
                        .clip(CircleShape)
                        .clickable { onQueryChange("") },
                )
            }
        }
    }
}

@Composable
private fun CurrencyDropdownItem(
    option: FiatCurrency,
    isSelected: Boolean,
    onClick: () -> Unit,
) {
    val x2f = LocalX2fColors.current
    DropdownMenuItem(
        text = {
            Row(
                horizontalArrangement = Arrangement.spacedBy(8.dp),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Text(
                    text = option.code,
                    color = if (isSelected) x2f.moneroInk else x2f.ink,
                    fontSize = 14.sp,
                    fontWeight = if (isSelected) FontWeight.Bold else FontWeight.SemiBold,
                )
                Text(
                    text = option.name,
                    color = x2f.inkMuted,
                    fontSize = 12.sp,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                    modifier = Modifier.weight(1f, fill = false),
                )
            }
        },
        trailingIcon = if (isSelected) {
            {
                Icon(
                    imageVector = Icons.Filled.Check,
                    contentDescription = null,
                    tint = x2f.monero,
                    modifier = Modifier.size(16.dp),
                )
            }
        } else {
            {
                Text(
                    text = option.symbol.trim(),
                    fontFamily = FontFamily.Monospace,
                    color = x2f.inkMuted,
                    fontSize = 12.sp,
                )
            }
        },
        onClick = onClick,
        modifier = if (isSelected) {
            Modifier.background(x2f.monero.copy(alpha = 0.12f))
        } else {
            Modifier
        },
    )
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
