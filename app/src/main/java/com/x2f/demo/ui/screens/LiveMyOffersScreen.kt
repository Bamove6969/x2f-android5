package com.x2f.demo.ui.screens

import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Checkbox
import androidx.compose.material3.CheckboxDefaults
import androidx.compose.material3.Switch
import androidx.compose.material3.SwitchDefaults
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.TriStateCheckbox
import androidx.compose.runtime.Composable
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.state.ToggleableState
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.lifecycle.compose.LifecycleResumeEffect
import com.x2f.demo.core.state.CantDoSheet
import com.x2f.demo.core.state.LiveMyOffersFlow
import com.x2f.demo.core.state.MY_OFFERS_FOOTNOTE
import com.x2f.demo.core.state.MyOffer
import com.x2f.demo.core.state.MyOffersHold
import com.x2f.demo.core.state.MyOffersLoad
import com.x2f.demo.core.state.OFFER_LIVE
import com.x2f.demo.core.state.StatusTone
import com.x2f.demo.core.state.SummaryTone
import com.x2f.demo.core.state.allHint
import com.x2f.demo.core.state.countLine
import com.x2f.demo.core.state.offerLimitsRange
import com.x2f.demo.core.state.offerMethods
import com.x2f.demo.core.state.offerPriceParts
import com.x2f.demo.core.state.offerTitle
import com.x2f.demo.core.state.statusLine
import com.x2f.demo.ui.components.CantDoThat
import com.x2f.demo.ui.components.X2fCard
import com.x2f.demo.ui.components.X2fPrimaryButton
import com.x2f.demo.ui.components.X2fScreenHeader
import com.x2f.demo.ui.components.X2fSecondaryButton
import com.x2f.demo.ui.theme.LocalX2fColors

/** MyOffers.tsx's words for the vendor switch (settings/accountTypeCopy.ts `switchButton`). */
const val SWITCH_TO_VENDOR = "Switch to a vendor account"

/**
 * My offers (web MyOffers.tsx, the phone layout): count line and stat tiles, the hold notice, the summary, each
 * offer with a tick box and a switch, Select all, the footnote, and a bar that is Post an offer (or, for a trader
 * account, Switch to a vendor account) until offers are ticked, then Clear / Turn on / Turn off.
 */
@Composable
fun LiveMyOffersScreen(
    flow: LiveMyOffersFlow,
    trader: Boolean,
    onPost: () -> Unit,
    onBecomeVendor: () -> Unit,
    onLogIn: () -> Unit,
    onBack: () -> Unit,
    modifier: Modifier = Modifier,
) {
    val x2f = LocalX2fColors.current
    val s by flow.state.collectAsState()
    LifecycleResumeEffect(flow) {
        flow.resume()
        onPauseOrDispose { }
    }
    val offers = s.offers
    val ready = s.load is MyOffersLoad.Ready
    val listed = ready && offers.isNotEmpty()
    val held = s.held
    Column(modifier = modifier.fillMaxSize()) {
        Column(
            modifier = Modifier.weight(1f).verticalScroll(rememberScrollState()).padding(16.dp),
            verticalArrangement = Arrangement.spacedBy(12.dp),
        ) {
            X2fScreenHeader(title = "My offers", subtitle = if (listed) countLine(offers, held) else null, onBack = onBack)
            if (listed) {
                // The boards' stat tiles (craft pass, 7 Nov): on, selling, buying.
                Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    listOf(
                        offers.count { it.status == OFFER_LIVE } to "on",
                        offers.count { it.side == "sell" } to "selling",
                        offers.count { it.side == "buy" } to "buying",
                    ).forEach { (n, label) ->
                        Column(
                            modifier = Modifier.weight(1f).border(1.dp, x2f.line, RoundedCornerShape(10.dp)).padding(10.dp),
                        ) {
                            Text("$n", color = x2f.ink, fontFamily = FontFamily.Monospace, fontWeight = FontWeight.SemiBold, fontSize = 18.sp)
                            Text(label, color = x2f.inkMuted, fontSize = 12.sp)
                        }
                    }
                }
            }
            when (s.load) {
                MyOffersLoad.Loading -> Text("Loading…", color = x2f.inkMuted)
                MyOffersLoad.Failed -> {
                    Text("Could not load your offers.", color = x2f.danger)
                    X2fPrimaryButton("Retry", onClick = { flow.reload() }, modifier = Modifier.fillMaxWidth())
                }
                MyOffersLoad.SignedOut -> Row(verticalAlignment = Alignment.CenterVertically) {
                    TextButton(onClick = onLogIn) { Text("Log in", color = x2f.monero) }
                    Text("to see your offers.", color = x2f.inkMuted)
                }
                is MyOffersLoad.Ready -> if (offers.isEmpty()) {
                    X2fCard {
                        Text("No offers yet", color = x2f.ink, fontWeight = FontWeight.SemiBold, fontSize = 16.sp)
                        Text("Post an offer to buy or sell XMR.", color = x2f.inkMuted, fontSize = 14.sp)
                    }
                }
            }
            if (listed && held) {
                X2fCard(borderColor = x2f.caution) {
                    Text(MyOffersHold.TITLE, color = x2f.caution, fontWeight = FontWeight.SemiBold, fontSize = 15.sp)
                    Text(MyOffersHold.BODY, color = x2f.ink, fontSize = 14.sp)
                }
            }
            s.shownSummary?.let { sm ->
                val c = when (sm.tone) {
                    SummaryTone.PLAIN -> x2f.ink
                    SummaryTone.CAUTION -> x2f.caution
                    SummaryTone.DANGER -> x2f.danger
                }
                X2fCard(borderColor = if (sm.tone == SummaryTone.PLAIN) null else c) {
                    Text(sm.text, color = c, fontSize = 14.sp, modifier = Modifier.semantics { liveRegion = LiveRegionMode.Polite })
                }
            }
            if (listed) {
                // "Select all" only ticks every offer (or clears the ticks); it never turns anything on or off.
                Row(
                    verticalAlignment = Alignment.CenterVertically,
                    modifier = Modifier.fillMaxWidth().clickable(enabled = !s.busy, role = Role.Checkbox) { flow.selectAll() },
                ) {
                    TriStateCheckbox(
                        state = when {
                            s.allSelected -> ToggleableState.On
                            s.nSelected > 0 -> ToggleableState.Indeterminate
                            else -> ToggleableState.Off
                        },
                        onClick = { flow.selectAll() },
                        enabled = !s.busy,
                        colors = CheckboxDefaults.colors(checkedColor = x2f.monero, checkmarkColor = x2f.onMonero, uncheckedColor = x2f.line),
                    )
                    Column {
                        Text("Select all", color = x2f.ink, fontSize = 14.sp)
                        Text(allHint(s.nSelected, offers.size), color = x2f.inkMuted, fontSize = 12.sp)
                    }
                }
                offers.forEach { o -> OfferRow(o, s.selected.contains(o.id), held, s.busy, s.canSwitch, s.whyFor(o.id), flow) }
                Text(MY_OFFERS_FOOTNOTE, color = x2f.inkMuted, fontSize = 12.sp)
            }
        }
        // The footer bar: the selection's actions while offers are ticked, else the screen's primary action.
        if (listed && s.nSelected > 0) {
            Column(modifier = Modifier.fillMaxWidth().padding(horizontal = 16.dp, vertical = 8.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
                Text("${s.nSelected} selected", color = x2f.ink, fontSize = 13.sp, modifier = Modifier.semantics { liveRegion = LiveRegionMode.Polite })
                Row(horizontalArrangement = Arrangement.spacedBy(8.dp), verticalAlignment = Alignment.CenterVertically) {
                    TextButton(onClick = { flow.clear() }, enabled = !s.busy) { Text("Clear", color = x2f.inkMuted) }
                    X2fSecondaryButton("Turn on", onClick = { flow.turnOn() }, enabled = s.canSwitch, modifier = Modifier.weight(1f))
                    X2fSecondaryButton("Turn off", onClick = { flow.turnOff() }, enabled = s.canSwitch, modifier = Modifier.weight(1f))
                }
            }
        } else if (ready) {
            Column(modifier = Modifier.fillMaxWidth().padding(horizontal = 16.dp, vertical = 8.dp)) {
                if (trader) {
                    // Owner 2 Nov 2026: only vendors post; a trader's way is Settings > Account type.
                    X2fPrimaryButton(SWITCH_TO_VENDOR, onClick = onBecomeVendor, modifier = Modifier.fillMaxWidth())
                } else {
                    X2fPrimaryButton("Post an offer", onClick = { if (flow.postPressed()) onPost() }, modifier = Modifier.fillMaxWidth())
                }
            }
        }
    }
    s.cantDo?.let { c ->
        CantDoThat(CantDoSheet(c.title, c.body, c.from), onClose = { flow.cantDoClosed() }, items = c.items)
    }
}

@Composable
private fun OfferRow(o: MyOffer, ticked: Boolean, held: Boolean, busy: Boolean, canSwitch: Boolean, why: String?, flow: LiveMyOffersFlow) {
    val x2f = LocalX2fColors.current
    val status = statusLine(o, held)
    val (price, priceSub) = offerPriceParts(o)
    val on = o.status == OFFER_LIVE
    // Each offer's name carries its method, price and limits (review M2).
    val name = "${offerTitle(o)}, ${offerMethods(o)}, $price, ${offerLimitsRange(o)} per trade"
    X2fCard(borderColor = if (ticked) x2f.monero else null) {
        Row(verticalAlignment = Alignment.Top, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            Checkbox(
                checked = ticked,
                onCheckedChange = { flow.toggle(o.id) },
                enabled = !busy,
                colors = CheckboxDefaults.colors(checkedColor = x2f.monero, checkmarkColor = x2f.onMonero, uncheckedColor = x2f.line),
                modifier = Modifier.semantics { contentDescription = "Select $name" },
            )
            Column(modifier = Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(2.dp)) {
                Text(offerTitle(o), color = x2f.inkMuted, fontSize = 12.sp)
                Text(offerMethods(o), color = x2f.ink, fontWeight = FontWeight.SemiBold, fontSize = 15.sp)
                Row {
                    Text(price, color = x2f.ink, fontFamily = FontFamily.Monospace, fontSize = 13.sp)
                    Text(" · $priceSub", color = x2f.inkMuted, fontSize = 13.sp)
                }
                Row {
                    Text(offerLimitsRange(o), color = x2f.ink, fontFamily = FontFamily.Monospace, fontSize = 13.sp)
                    Text(" per trade", color = x2f.inkMuted, fontSize = 13.sp)
                }
                Text(
                    status.text,
                    color = when (status.tone) {
                        StatusTone.ON -> x2f.ink
                        StatusTone.OFF -> x2f.inkMuted
                        StatusTone.CAUTION -> x2f.caution
                    },
                    fontSize = 13.sp,
                )
                why?.let { Text(it, color = x2f.caution, fontSize = 13.sp) }
            }
            Switch(
                checked = on,
                // Paused during a trading hold (design session 2 Nov 2026).
                enabled = canSwitch,
                onCheckedChange = { flow.switchOne(o.id) },
                colors = SwitchDefaults.colors(
                    checkedThumbColor = x2f.onMonero,
                    checkedTrackColor = x2f.monero,
                    uncheckedThumbColor = x2f.inkMuted,
                    uncheckedTrackColor = x2f.surfaceRaised,
                    uncheckedBorderColor = x2f.line,
                ),
                modifier = Modifier.semantics { contentDescription = name },
            )
        }
    }
}
