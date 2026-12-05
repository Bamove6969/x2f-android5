package com.x2f.demo.ui.screens

import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.produceState
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.x2f.demo.core.network.MethodListsDto
import com.x2f.demo.core.network.OfferCardDto
import com.x2f.demo.core.state.LiveOffersQuery
import com.x2f.demo.core.state.offerPosterLine
import com.x2f.demo.ui.components.X2fBadgePill
import com.x2f.demo.ui.components.X2fCard
import com.x2f.demo.ui.components.X2fScreenHeader
import com.x2f.demo.ui.theme.LocalX2fColors
import kotlinx.coroutines.CancellationException

/** One read for the live offers list. */
private sealed interface LiveRead<out T> {
    data object Loading : LiveRead<Nothing>
    data class Ready<T>(val value: T) : LiveRead<T>
    data object Failed : LiveRead<Nothing>
}

private suspend fun <T> liveRead(block: suspend () -> T): LiveRead<T> = try {
    LiveRead.Ready(block())
} catch (e: CancellationException) {
    throw e
} catch (_: Exception) {
    LiveRead.Failed
}

/**
 * The live offers for one side, currency and method (web MethodList.tsx → OffersRoute.tsx, reduced to what
 * opening a live quote needs): Buy or Sell XMR, the currency, the methods `GET /v1/methods` lists live, and
 * that method's offers (`GET /v1/offers?side&method&currency&sort=best`). A tap opens the live quote.
 */
@Composable
fun LiveOffersScreen(
    query: LiveOffersQuery,
    onQuery: (LiveOffersQuery) -> Unit,
    loadMethods: suspend (adSide: String, currency: String) -> MethodListsDto,
    loadOffers: suspend (LiveOffersQuery) -> List<OfferCardDto>,
    onOpenOffer: (LiveOffersQuery, String) -> Unit,
    modifier: Modifier = Modifier,
    /** The poster's name opens their profile (web OfferCard: the name links to /u/:name); null: plain text. */
    onOpenProfile: ((String) -> Unit)? = null,
    /** The device clock for "Seen N min ago". */
    nowMs: () -> Long = System::currentTimeMillis,
) {
    val x2f = LocalX2fColors.current
    val methods by produceState<LiveRead<MethodListsDto>>(LiveRead.Loading, query.adSide, query.currency) {
        value = LiveRead.Loading
        value = liveRead { loadMethods(query.adSide, query.currency) }
    }
    val offers by produceState<LiveRead<List<OfferCardDto>>>(LiveRead.Loading, query) {
        value = LiveRead.Loading
        if (query.methodId == null) return@produceState
        value = liveRead { loadOffers(query) }
    }
    Column(
        modifier = modifier.fillMaxSize().verticalScroll(rememberScrollState()).padding(16.dp),
        verticalArrangement = Arrangement.spacedBy(12.dp),
    ) {
        X2fScreenHeader(title = if (query.adSide == "sell") "Buy XMR" else "Sell XMR", subtitle = "Live API · ${query.currency}")
        Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            Pill("Buy XMR", query.adSide == "sell") { onQuery(query.copy(adSide = "sell", methodId = null)) }
            Pill("Sell XMR", query.adSide == "buy") { onQuery(query.copy(adSide = "buy", methodId = null)) }
        }
        Row(Modifier.horizontalScroll(rememberScrollState()), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            LIVE_CURRENCIES.forEach { c -> Pill(c, query.currency == c) { onQuery(query.copy(currency = c, methodId = null)) } }
        }
        when (val m = methods) {
            LiveRead.Loading -> Text("Loading payment methods…", color = x2f.inkMuted)
            LiveRead.Failed -> Text("The payment methods could not be loaded right now. Try again in a moment.", color = x2f.inkMuted)
            is LiveRead.Ready -> {
                if (m.value.live.isEmpty()) Text("No offers in ${query.currency} right now.", color = x2f.inkMuted)
                Row(Modifier.horizontalScroll(rememberScrollState()), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    m.value.live.forEach { row -> Pill(row.name, query.methodId == row.id) { onQuery(query.copy(methodId = row.id)) } }
                }
            }
        }
        if (query.methodId != null) {
            when (val o = offers) {
                LiveRead.Loading -> Text("Loading offers…", color = x2f.inkMuted)
                LiveRead.Failed -> Text("The offers could not be loaded right now. Try again in a moment.", color = x2f.inkMuted)
                is LiveRead.Ready -> {
                    if (o.value.isEmpty()) Text("No offers for this method right now.", color = x2f.inkMuted)
                    o.value.forEach { card ->
                        X2fCard(onClick = { onOpenOffer(query, card.id) }) {
                            val name = card.poster.tradeTag.ifEmpty { card.poster.displayName }
                            if (onOpenProfile != null && card.poster.tradeTag.isNotEmpty()) {
                                TextButton(onClick = { onOpenProfile(card.poster.tradeTag) }, contentPadding = PaddingValues(0.dp)) {
                                    Text(name, color = x2f.ink, fontWeight = FontWeight.SemiBold)
                                }
                            } else {
                                Text(name, color = x2f.ink, fontWeight = FontWeight.SemiBold)
                            }
                            // OfferCard.tsx posterLine: "Online · 212 trades · 99% positive" (no % until a rated review).
                            Text(offerPosterLine(card.poster, nowMs()), color = x2f.inkMuted, fontSize = 12.sp)
                            Text(
                                card.poster.stage + if (card.opensAt != null) " · opens at ${card.opensAt}" else "",
                                color = x2f.inkMuted,
                                fontSize = 12.sp,
                            )
                        }
                    }
                }
            }
        }
    }
}

@Composable
private fun Pill(label: String, selected: Boolean, onClick: () -> Unit) {
    val x2f = LocalX2fColors.current
    TextButton(onClick = onClick) {
        X2fBadgePill(text = label, accent = if (selected) x2f.monero else null)
    }
}

/** The Main board's currencies (web browse/api.ts CURRENCIES). */
val LIVE_CURRENCIES = listOf("USD", "EUR", "GBP", "CAD", "BRL", "INR")
