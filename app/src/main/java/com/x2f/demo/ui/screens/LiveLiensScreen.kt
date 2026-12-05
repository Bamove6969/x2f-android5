package com.x2f.demo.ui.screens

import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.selection.selectable
import androidx.compose.foundation.selection.selectableGroup
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.remember
import androidx.compose.ui.Modifier
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.x2f.demo.core.state.GraceConfirmModel
import com.x2f.demo.core.state.LiensCopy
import com.x2f.demo.core.state.LiensModel
import com.x2f.demo.core.state.LiensScreenApi
import com.x2f.demo.core.state.OwedLien
import com.x2f.demo.core.state.OwedToMe
import com.x2f.demo.core.state.OwedToPart
import com.x2f.demo.core.state.RecoveryAddressModel
import com.x2f.demo.core.state.RecoveryAddressSigner
import com.x2f.demo.core.state.addressEnd
import com.x2f.demo.core.state.lienXmr
import com.x2f.demo.core.state.owedToPart
import com.x2f.demo.core.state.owesLead
import com.x2f.demo.core.state.pctOf
import com.x2f.demo.core.state.showOwedToIntro
import com.x2f.demo.ui.components.X2fCard
import com.x2f.demo.ui.components.X2fPrimaryButton
import com.x2f.demo.ui.components.X2fScreenHeader
import com.x2f.demo.ui.components.X2fSecondaryButton
import com.x2f.demo.ui.theme.LocalX2fColors
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob

private fun uiScope() = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)

/**
 * Settings → What you owe, live (web Liens.tsx). Figures come from the API only (refused whole when they do not add
 * up); behind FLAG_SECURE (DemoRoute.LIENS is in SENSITIVE_ROUTES).
 */
@Composable
fun LiveLiensScreen(model: LiensModel, api: LiensScreenApi, signer: RecoveryAddressSigner, onBack: () -> Unit) {
    val x2f = LocalX2fColors.current
    val st by model.state.collectAsState()
    LaunchedEffect(model) { model.load() }
    Column(
        modifier = Modifier
            .fillMaxSize()
            .background(x2f.ground)
            .verticalScroll(rememberScrollState())
            .padding(horizontal = 16.dp, vertical = 14.dp),
        verticalArrangement = Arrangement.spacedBy(14.dp),
    ) {
        X2fScreenHeader(title = LiensCopy.TITLE, onBack = onBack)
        if (st.failed) {
            Row {
                Text(LiensCopy.LOAD_FAILED, color = x2f.danger, fontSize = 14.sp, modifier = Modifier.weight(1f))
                TextButton(onClick = model::load) { Text(LiensCopy.TRY_AGAIN, color = x2f.monero, fontWeight = FontWeight.Bold) }
            }
        }
        val data = st.data ?: return@Column
        if (data.owes.isEmpty() && data.owedTo.isEmpty()) Text(LiensCopy.NONE, color = x2f.ink, fontSize = 15.sp)
        data.owes.forEach { l -> key(l.id) { OwesCard(l) } }
        if (data.owedTo.isNotEmpty()) {
            Text(LiensCopy.OWED_TO_TITLE, color = x2f.ink, fontSize = 18.sp, fontWeight = FontWeight.Bold)
            if (showOwedToIntro(data.owedTo)) Text(LiensCopy.OWED_TO_INTRO, color = x2f.ink, fontSize = 14.sp)
            data.owedTo.forEach { l -> key(l.id, l.recoveryAddressSet, l.status) { OwedToCard(l, api, signer, onChanged = model::load) } }
        }
    }
}

@Composable
private fun Figures(rows: List<Pair<String, String>>) {
    val x2f = LocalX2fColors.current
    rows.forEach { (k, v) ->
        Row(Modifier.fillMaxWidth().padding(vertical = 3.dp), horizontalArrangement = Arrangement.SpaceBetween) {
            Text(k, color = x2f.inkMuted, fontSize = 13.sp)
            Text(v, color = x2f.ink, fontSize = 13.sp, fontFamily = FontFamily.Monospace, fontWeight = FontWeight.SemiBold)
        }
    }
}

@Composable
private fun Line(text: String, muted: Boolean = false) {
    val x2f = LocalX2fColors.current
    Text(text, color = if (muted) x2f.inkMuted else x2f.ink, fontSize = 14.sp, modifier = Modifier.padding(vertical = 4.dp))
}

@Composable
private fun OwesCard(l: OwedLien) {
    X2fCard {
        Line(owesLead(l))
        if (l.status == "suspended") Line(LiensCopy.SUSPENDED)
        Figures(
            buildList {
                add(LiensCopy.OWED to lienXmr(l.amountAtomic))
                add(LiensCopy.RECOVERED to lienXmr(l.recoveredAtomic))
                add(LiensCopy.REMAINING to lienXmr(l.remainingAtomic))
                if (l.status != "uncollectible") add(LiensCopy.RATE to pctOf(l.rateBps))
            },
        )
        if (l.status != "uncollectible") Line(LiensCopy.sellNote(pctOf(l.rateBps)))
        Line(LiensCopy.fromTrade(l.fromCode), muted = true)
    }
}

@Composable
private fun OwedToCard(l: OwedToMe, api: LiensScreenApi, signer: RecoveryAddressSigner, onChanged: () -> Unit) {
    X2fCard {
        Figures(
            listOf(
                LiensCopy.OWED to lienXmr(l.amountAtomic),
                LiensCopy.RECEIVED to lienXmr(l.recoveredAtomic),
                LiensCopy.REMAINING to lienXmr(l.remainingAtomic),
            ),
        )
        when (val part = owedToPart(l)) {
            OwedToPart.WrittenOff -> Line(LiensCopy.WRITTEN_OFF)
            OwedToPart.PaidOffPlatform -> Line(LiensCopy.GRACE_PAID)
            OwedToPart.Repaid -> Line(LiensCopy.REPAID)
            OwedToPart.Grace -> GraceOwedTo(l, api, onChanged)
            is OwedToPart.Recovery -> {
                if (part.collecting) Line(LiensCopy.GRACE_COLLECTING)
                RecoveryAddress(l, api, signer, onChanged)
            }
        }
    }
}

@Composable
private fun GraceOwedTo(l: OwedToMe, api: LiensScreenApi, onPaid: () -> Unit) {
    val x2f = LocalX2fColors.current
    val m = remember(l.id) { GraceConfirmModel(l, api, uiScope(), onPaid) }
    DisposableEffect(m) { onDispose { m.close() } }
    val s by m.state.collectAsState()
    Line(m.text)
    if (s.asking) {
        Line(LiensCopy.GRACE_CONFIRM_CHECK)
        X2fPrimaryButton(LiensCopy.GRACE_CONFIRM_YES, onClick = m::yes, enabled = !s.busy)
        Spacer(Modifier.height(8.dp))
        X2fSecondaryButton(LiensCopy.GRACE_CONFIRM_NO, onClick = m::notYet, enabled = !s.busy)
    } else {
        X2fSecondaryButton(LiensCopy.GRACE_CONFIRM, onClick = m::ask)
    }
    if (s.failed) Text(LiensCopy.ADDRESS_FAILED, color = x2f.danger, fontSize = 13.sp)
}

@Composable
private fun RecoveryAddress(l: OwedToMe, api: LiensScreenApi, signer: RecoveryAddressSigner, onSet: () -> Unit) {
    val x2f = LocalX2fColors.current
    val m = remember(l.id) { RecoveryAddressModel(l, api, signer, uiScope(), onSet) }
    DisposableEffect(m) { onDispose { m.close() } }
    val s by m.state.collectAsState()
    if (!s.open) {
        Row {
            Text(LiensCopy.ADDRESS_SET, color = x2f.ink, fontSize = 14.sp, modifier = Modifier.weight(1f).padding(top = 12.dp))
            TextButton(onClick = m::change) { Text(LiensCopy.ADDRESS_CHANGE, color = x2f.monero) }
        }
        return
    }
    Line(LiensCopy.ADDRESS_NEEDED)
    s.wallets?.let { wallets ->
        Text(LiensCopy.ADDRESS_PICK, color = x2f.inkMuted, fontSize = 12.sp)
        Column(Modifier.selectableGroup(), verticalArrangement = Arrangement.spacedBy(6.dp)) {
            wallets.forEach { w ->
                val on = s.picked == w.id
                // The ending is cut from the address this device signs, never the API's addressEnd.
                Text(
                    "${w.label} …${addressEnd(w.address.trim())}",
                    color = x2f.ink,
                    fontSize = 14.sp,
                    modifier = Modifier
                        .fillMaxWidth()
                        .background(if (on) x2f.surfaceRaised else x2f.surface, RoundedCornerShape(10.dp))
                        .border(if (on) 2.dp else 1.dp, if (on) x2f.ink else x2f.line, RoundedCornerShape(10.dp))
                        .selectable(selected = on, role = Role.RadioButton, onClick = { m.pick(w.id) })
                        .padding(12.dp),
                )
            }
        }
    }
    s.note?.let { Text(it, color = x2f.danger, fontSize = 13.sp) }
    Spacer(Modifier.height(8.dp))
    X2fPrimaryButton(LiensCopy.ADDRESS_USE, onClick = m::use, enabled = s.picked != null && !s.busy)
}
