package com.x2f.demo.ui.screens

import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Check
import androidx.compose.material.icons.filled.Close
import androidx.compose.material.icons.filled.Email
import androidx.compose.material.icons.filled.Lock
import androidx.compose.material.icons.filled.Refresh
import androidx.compose.material.icons.filled.Warning
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.produceState
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.platform.LocalUriHandler
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextDecoration
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.x2f.demo.core.state.AccountHoldsApi
import com.x2f.demo.core.state.BanCopy
import com.x2f.demo.core.state.BanView
import com.x2f.demo.core.state.FrozenCopy
import com.x2f.demo.core.state.FrozenState
import com.x2f.demo.core.state.banViewOf
import com.x2f.demo.core.state.formatDateTimeUtc
import com.x2f.demo.core.state.isLiveTradeCode
import com.x2f.demo.ui.components.X2fBadgePill
import com.x2f.demo.ui.components.X2fCard
import com.x2f.demo.ui.components.X2fPrimaryButton
import com.x2f.demo.ui.components.X2fSecondaryButton
import com.x2f.demo.ui.theme.LocalX2fColors
import kotlinx.coroutines.CancellationException

/** A notice route's read: still loading, the notice, or nothing to show (the route then goes home). */
private sealed interface HoldLoad<out T> {
    data object Loading : HoldLoad<Nothing>
    data class Show<T>(val value: T) : HoldLoad<T>
    data object None : HoldLoad<Nothing>
}

@Composable
private fun <T> rememberHold(key: Any?, read: suspend () -> T?): HoldLoad<T> {
    val load by produceState<HoldLoad<T>>(HoldLoad.Loading, key) {
        value = try {
            read()?.let { HoldLoad.Show(it) } ?: HoldLoad.None
        } catch (e: CancellationException) {
            throw e
        } catch (_: Exception) {
            HoldLoad.None
        }
    }
    return load
}

@Composable
private fun HoldLoading() {
    Box(Modifier.fillMaxSize().background(LocalX2fColors.current.ground), contentAlignment = Alignment.Center) {
        CircularProgressIndicator(color = LocalX2fColors.current.monero)
    }
}

/**
 * The live frozen-account notice (web AccountFrozenRoute): reads GET /v1/account/freeze; [onNone] (home) while the
 * account is not frozen or the read fails. FLAG_SECURE: ACCOUNT_FROZEN is in SENSITIVE_ROUTES (the disputed amount).
 */
@Composable
fun LiveAccountFrozenRoute(api: AccountHoldsApi, key: Any?, onNone: () -> Unit, onDispute: (String) -> Unit, onHome: () -> Unit) {
    when (val load = rememberHold(key) { api.freeze() }) {
        HoldLoad.Loading -> HoldLoading()
        HoldLoad.None -> LaunchedEffect(Unit) { onNone() }
        is HoldLoad.Show -> LiveAccountFrozenScreen(load.value, onDispute, onHome)
    }
}

@Composable
fun LiveAccountFrozenScreen(state: FrozenState, onDispute: (String) -> Unit, onHome: () -> Unit) {
    val x2f = LocalX2fColors.current
    val d = state.dispute
    Column(
        modifier = Modifier
            .fillMaxSize()
            .background(x2f.ground)
            .verticalScroll(rememberScrollState())
            .padding(horizontal = 16.dp, vertical = 14.dp),
        verticalArrangement = Arrangement.spacedBy(14.dp),
    ) {
        Row(verticalAlignment = Alignment.CenterVertically) {
            IconButton(onClick = onHome) { Icon(Icons.Filled.Close, contentDescription = FrozenCopy.CLOSE, tint = x2f.ink) }
            Text(FrozenCopy.PAGE, color = x2f.inkMuted, fontSize = 14.sp, fontWeight = FontWeight.SemiBold)
        }
        HoldHero(
            accent = x2f.caution,
            chip = FrozenCopy.CHIP,
            title = FrozenCopy.TITLE,
            lead = FrozenCopy.LEAD,
            facts = listOf(
                Triple(FrozenCopy.SINCE, formatDateTimeUtc(state.since), true),
                Triple(FrozenCopy.ENDS, FrozenCopy.ENDS_VALUE, false),
                Triple(FrozenCopy.DISPUTE, FrozenCopy.disputeLine(d), false),
            ),
        )
        X2fCard {
            SectionTitle(FrozenCopy.WORKS_TITLE)
            val icons = listOf(Icons.Filled.Check, Icons.Filled.Email, Icons.Filled.Refresh, Icons.Filled.Lock)
            FrozenCopy.WORKS.forEachIndexed { i, t -> ListLine(icons[i], x2f.escrow, t) }
        }
        X2fCard {
            SectionTitle(FrozenCopy.PAUSED_TITLE)
            FrozenCopy.PAUSED.forEach { ListLine(Icons.Filled.Warning, x2f.caution, it) }
        }
        // A code this app cannot open as a trade gets no button (the room refuses anything else).
        if (isLiveTradeCode(d.code)) X2fPrimaryButton(FrozenCopy.GO, onClick = { onDispute(d.code) })
        X2fSecondaryButton(FrozenCopy.NOT_NOW, onClick = onHome)
    }
}

/**
 * The live ban notice (web AccountBannedRoute): reads GET /v1/account/ban; [onNone] (home) when no ban is in force
 * or the read fails. [onOpenTrade] opens an unfinished trade (its dispute is inside the live room).
 */
@Composable
fun LiveBanNoticeRoute(api: AccountHoldsApi, key: Any?, onNone: () -> Unit, onOpenTrade: (String) -> Unit) {
    when (val load = rememberHold(key) { banViewOf(api.ban()) }) {
        HoldLoad.Loading -> HoldLoading()
        HoldLoad.None -> LaunchedEffect(Unit) { onNone() }
        is HoldLoad.Show -> LiveBanNoticeScreen(load.value, onOpenTrade)
    }
}

@Composable
fun LiveBanNoticeScreen(view: BanView, onOpenTrade: (String) -> Unit) {
    val x2f = LocalX2fColors.current
    val copy = BanCopy.tier(view.tier)
    val uri = LocalUriHandler.current
    Column(
        modifier = Modifier
            .fillMaxSize()
            .background(x2f.ground)
            .verticalScroll(rememberScrollState())
            .padding(horizontal = 16.dp, vertical = 14.dp),
        verticalArrangement = Arrangement.spacedBy(14.dp),
    ) {
        Text(copy.page, color = x2f.inkMuted, fontSize = 14.sp, fontWeight = FontWeight.SemiBold)
        HoldHero(
            accent = x2f.danger,
            chip = copy.chip,
            title = copy.title,
            lead = copy.lead,
            facts = buildList {
                add(Triple(BanCopy.REASON_LABEL, BanCopy.reasonText(view.ban.reasonCode), false))
                view.ban.implementedAt?.let { add(Triple(BanCopy.IMPLEMENTED, formatDateTimeUtc(it), false)) }
                add(Triple(BanCopy.endLabel(view.tier), BanCopy.endText(view.ban), false))
            },
        )
        X2fCard {
            Text(copy.means, color = x2f.ink, fontSize = 14.sp)
            view.tradeAfter?.let {
                Spacer(Modifier.height(8.dp))
                Text(BanCopy.tradeBanAfter(it.until), color = x2f.ink, fontSize = 14.sp)
            }
        }
        if (view.unfinished.isNotEmpty()) {
            X2fCard {
                Text(BanCopy.UNFINISHED_LEAD, color = x2f.ink, fontSize = 14.sp)
                view.unfinished.forEach { u ->
                    val open = isLiveTradeCode(u.code)
                    Text(
                        BanCopy.unfinishedLabel(u),
                        color = if (open) x2f.monero else x2f.ink,
                        fontSize = 14.sp,
                        textDecoration = if (open) TextDecoration.Underline else null,
                        modifier = Modifier
                            .padding(top = 8.dp)
                            .then(if (open) Modifier.clickable(role = Role.Button) { onOpenTrade(u.code) } else Modifier),
                    )
                }
            }
        }
        if (view.links.isNotEmpty()) {
            X2fCard {
                view.links.forEach { (label, href) ->
                    Text(
                        label,
                        color = x2f.monero,
                        fontSize = 15.sp,
                        textDecoration = TextDecoration.Underline,
                        modifier = Modifier
                            .padding(vertical = 6.dp)
                            .clickable(role = Role.Button) { runCatching { uri.openUri(href) } },
                    )
                }
            }
        }
    }
}

/** The notices' hero: a tone, its chip, the headline, the lead and the facts (label, value, monospace). */
@Composable
private fun HoldHero(accent: Color, chip: String, title: String, lead: String, facts: List<Triple<String, String, Boolean>>) {
    val x2f = LocalX2fColors.current
    X2fCard(borderColor = accent.copy(alpha = 0.55f), backgroundColor = accent.copy(alpha = 0.08f)) {
        X2fBadgePill(text = chip, accent = accent)
        Spacer(Modifier.height(10.dp))
        Text(title, color = x2f.ink, fontSize = 22.sp, fontWeight = FontWeight.Bold, lineHeight = 28.sp)
        Spacer(Modifier.height(6.dp))
        Text(lead, color = x2f.ink, fontSize = 14.sp, lineHeight = 20.sp)
        facts.forEach { (k, v, mono) ->
            Spacer(Modifier.height(10.dp))
            Text(k, color = x2f.inkMuted, fontSize = 12.sp)
            Text(v, color = x2f.ink, fontSize = 14.sp, fontWeight = FontWeight.SemiBold, fontFamily = if (mono) FontFamily.Monospace else FontFamily.SansSerif)
        }
    }
}

@Composable
private fun SectionTitle(text: String) {
    Text(text, color = LocalX2fColors.current.ink, fontSize = 16.sp, fontWeight = FontWeight.Bold)
}

@Composable
private fun ListLine(icon: ImageVector, tint: Color, text: String) {
    Row(modifier = Modifier.fillMaxWidth().padding(top = 10.dp), horizontalArrangement = Arrangement.spacedBy(10.dp)) {
        Icon(icon, contentDescription = null, tint = tint, modifier = Modifier.size(20.dp))
        Text(text, color = LocalX2fColors.current.ink, fontSize = 14.sp)
    }
}
