package com.x2f.demo.ui.screens

import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.selection.selectable
import androidx.compose.foundation.selection.selectableGroup
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.CheckCircle
import androidx.compose.material.icons.filled.Warning
import androidx.compose.material3.Icon
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.ui.window.Dialog
import androidx.compose.ui.window.DialogProperties
import androidx.compose.ui.window.SecureFlagPolicy
import com.x2f.demo.core.state.ApproveStage
import com.x2f.demo.core.state.CantDoSheet
import com.x2f.demo.core.state.LoginApproval
import com.x2f.demo.core.state.LoginApproveApi
import com.x2f.demo.core.state.LoginApproveCopy
import com.x2f.demo.core.state.LoginApproveModel
import com.x2f.demo.core.state.formatDateTimeUtc
import com.x2f.demo.core.state.lastActive
import com.x2f.demo.core.state.remainingClock
import com.x2f.demo.ui.components.CantDoThat
import com.x2f.demo.ui.components.X2fPrimaryButton
import com.x2f.demo.ui.components.X2fSecondaryButton
import com.x2f.demo.ui.theme.LocalX2fColors
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.delay

/** cantDoCodes.ts `TOO_MANY_APPROVALS_CODE` (the feedback line's `from`). */
private const val TOO_MANY_APPROVALS_CODE = "too-many-approvals"

/**
 * The logged-in device's approval sheet (web LoginApprove.tsx) over whatever screen is open. Its own window is
 * FLAG_SECURE ([secure]: the app's FLAG_SECURE switch), since it shows the numbers to match and the new device.
 *
 * [onDone] closes it (answered or not: an unanswered request is left to expire). [onSelfOut] runs after OK when the
 * approval logged this device out (One device at a time, or it chose itself): the caller forgets the session and
 * goes to Log in. [onDevices] and [onChangeMethod] are the Devices link and "Change login method".
 */
@Composable
fun LiveLoginApproveSheet(
    approval: LoginApproval,
    api: LoginApproveApi,
    secure: Boolean,
    onDone: () -> Unit,
    onSelfOut: () -> Unit,
    onDevices: () -> Unit,
    onChangeMethod: () -> Unit,
) {
    val model = remember(approval.id) {
        LoginApproveModel(approval, api, CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate))
    }
    DisposableEffect(model) { onDispose { model.close() } }
    val st by model.state.collectAsState()
    val open = st.stage == ApproveStage.Ask || st.stage is ApproveStage.Choose
    LaunchedEffect(model, open) {
        while (open) {
            delay(1_000)
            model.tick()
        }
    }

    val cantDo = st.cantDo
    if (cantDo != null) {
        CantDoThat(
            sheet = CantDoSheet(title = LoginApproveCopy.CANT_DO_TITLE, body = cantDo, from = TOO_MANY_APPROVALS_CODE),
            onClose = model::closeCantDo,
        )
        return
    }

    val x2f = LocalX2fColors.current
    val label = approval.deviceLabel
    Dialog(
        onDismissRequest = onDone,
        properties = DialogProperties(
            securePolicy = if (secure) SecureFlagPolicy.SecureOn else SecureFlagPolicy.Inherit,
            usePlatformDefaultWidth = false,
        ),
    ) {
        Surface(
            color = x2f.surface,
            shape = RoundedCornerShape(16.dp),
            modifier = Modifier
                .padding(16.dp)
                .widthIn(max = 480.dp)
                .fillMaxWidth(),
        ) {
            Column(
                modifier = Modifier
                    .verticalScroll(rememberScrollState())
                    .padding(20.dp),
                verticalArrangement = Arrangement.spacedBy(12.dp),
            ) {
                when (val stage = st.stage) {
                    ApproveStage.Ask -> {
                        Kicker(LoginApproveCopy.KICKER)
                        Title(LoginApproveCopy.askTitle(label))
                        Fact(LoginApproveCopy.FACT_DEVICE, label, strong = true)
                        Fact(LoginApproveCopy.FACT_TIME, formatDateTimeUtc(approval.createdAt), mono = true)
                        Fact(LoginApproveCopy.FACT_WHERE, LoginApproveCopy.WHERE)
                        Text(LoginApproveCopy.NUMBERS, color = x2f.ink, fontWeight = FontWeight.SemiBold, fontSize = 16.sp)
                        Row(
                            modifier = Modifier.fillMaxWidth().selectableGroup().semantics { contentDescription = LoginApproveCopy.NUMBERS },
                            horizontalArrangement = Arrangement.spacedBy(10.dp),
                        ) {
                            approval.choices.forEach { n ->
                                val on = st.pick == n
                                Box(
                                    modifier = Modifier
                                        .weight(1f)
                                        .height(56.dp)
                                        .background(if (on) x2f.surfaceRaised else x2f.surface, RoundedCornerShape(10.dp))
                                        .border(BorderStroke(if (on) 2.dp else 1.dp, if (on) x2f.ink else x2f.line), RoundedCornerShape(10.dp))
                                        .selectable(selected = on, enabled = !st.busy, role = Role.RadioButton, onClick = { model.pick(n) }),
                                    contentAlignment = Alignment.Center,
                                ) {
                                    Text(n.toString(), color = x2f.ink, fontSize = 22.sp, fontWeight = FontWeight.Bold, fontFamily = FontFamily.Monospace)
                                }
                            }
                        }
                        if (approval.oneDevice) {
                            Notice(LoginApproveCopy.ONE_DEVICE)
                        } else if (approval.atLimit) {
                            Notice(LoginApproveCopy.AT_LIMIT)
                        }
                        ErrorLine(st.error)
                        X2fPrimaryButton(LoginApproveCopy.YES, onClick = model::approve, enabled = !st.busy && st.pick != null)
                        X2fSecondaryButton(LoginApproveCopy.BLOCK, onClick = model::block, accent = x2f.danger, enabled = !st.busy)
                        Text(LoginApproveCopy.countdown(remainingClock(st.leftMs)), color = x2f.inkMuted, fontSize = 13.sp)
                    }
                    is ApproveStage.Choose -> {
                        Kicker(LoginApproveCopy.chooseKicker(label))
                        Title(LoginApproveCopy.CHOOSE_TITLE)
                        Text(LoginApproveCopy.chooseBody(stage.max, label), color = x2f.ink, fontSize = 15.sp)
                        Column(
                            modifier = Modifier.fillMaxWidth().selectableGroup().semantics { contentDescription = LoginApproveCopy.CHOOSE_LABEL },
                            verticalArrangement = Arrangement.spacedBy(8.dp),
                        ) {
                            stage.sessions.forEach { s ->
                                val on = st.out == s.id
                                Column(
                                    modifier = Modifier
                                        .fillMaxWidth()
                                        .heightIn(min = 56.dp)
                                        .background(if (on) x2f.surfaceRaised else x2f.surface, RoundedCornerShape(10.dp))
                                        .border(BorderStroke(if (on) 2.dp else 1.dp, if (on) x2f.ink else x2f.line), RoundedCornerShape(10.dp))
                                        .selectable(selected = on, enabled = !st.busy, role = Role.RadioButton, onClick = { model.chooseOut(s.id) })
                                        .padding(12.dp),
                                ) {
                                    Text(s.deviceLabel, color = x2f.ink, fontWeight = FontWeight.SemiBold, fontSize = 15.sp)
                                    Text(if (s.current) LoginApproveCopy.THIS_DEVICE else lastActive(s.lastSeenAt), color = x2f.inkMuted, fontSize = 13.sp)
                                }
                            }
                        }
                        ErrorLine(st.error)
                        X2fPrimaryButton(
                            LoginApproveCopy.LOG_OUT_YES,
                            onClick = model::confirmLogOut,
                            enabled = !st.busy && st.out != null && st.pick != null,
                        )
                        X2fSecondaryButton(LoginApproveCopy.BLOCK, onClick = model::block, accent = x2f.danger, enabled = !st.busy)
                    }
                    is ApproveStage.Approved -> {
                        Icon(Icons.Filled.CheckCircle, contentDescription = null, tint = x2f.escrow, modifier = Modifier.size(32.dp))
                        Title(LoginApproveCopy.approvedTitle(label))
                        val out = stage.out
                        when {
                            approval.oneDevice -> Body(LoginApproveCopy.SELF_OUT_ONE_DEVICE)
                            out?.current == true -> Body(LoginApproveCopy.SELF_OUT_CHOSEN)
                            out != null -> Body(LoginApproveCopy.otherOut(out.deviceLabel))
                        }
                        if (model.loggedThisDeviceOut) {
                            X2fPrimaryButton(LoginApproveCopy.OK, onClick = {
                                onDone()
                                onSelfOut()
                            })
                        } else {
                            Text(
                                LoginApproveCopy.DEVICES_LINE,
                                color = x2f.monero,
                                fontSize = 13.sp,
                                modifier = Modifier.clickable(role = Role.Button) {
                                    onDone()
                                    onDevices()
                                },
                            )
                            X2fPrimaryButton(LoginApproveCopy.DONE, onClick = onDone)
                        }
                    }
                    is ApproveStage.Blocked -> {
                        Icon(Icons.Filled.Warning, contentDescription = null, tint = x2f.danger, modifier = Modifier.size(32.dp))
                        Title(if (stage.wrong) LoginApproveCopy.WRONG_TITLE else LoginApproveCopy.BLOCKED_TITLE)
                        Body(if (stage.wrong) LoginApproveCopy.WRONG_BODY else LoginApproveCopy.blockedBody(label))
                        Column(
                            modifier = Modifier
                                .fillMaxWidth()
                                .background(x2f.caution.copy(alpha = 0.13f), RoundedCornerShape(10.dp))
                                .padding(12.dp),
                            verticalArrangement = Arrangement.spacedBy(4.dp),
                        ) {
                            Text(LoginApproveCopy.CHANGE_TITLE, color = x2f.ink, fontWeight = FontWeight.Bold, fontSize = 15.sp)
                            Text(LoginApproveCopy.CHANGE_BODY, color = x2f.ink, fontSize = 13.sp)
                        }
                        X2fPrimaryButton(LoginApproveCopy.CHANGE, onClick = {
                            onDone()
                            onChangeMethod()
                        })
                        X2fSecondaryButton(LoginApproveCopy.NOT_NOW, onClick = onDone)
                    }
                    ApproveStage.Ended -> {
                        Title(LoginApproveCopy.ENDED_TITLE)
                        Body(LoginApproveCopy.ENDED_BODY)
                        X2fPrimaryButton(LoginApproveCopy.OK, onClick = onDone)
                    }
                }
            }
        }
    }
}

@Composable
private fun Kicker(text: String) {
    Text(text, color = LocalX2fColors.current.inkMuted, fontSize = 12.sp, fontWeight = FontWeight.SemiBold)
}

@Composable
private fun Title(text: String) {
    Text(text, color = LocalX2fColors.current.ink, fontSize = 18.sp, fontWeight = FontWeight.Bold)
}

@Composable
private fun Body(text: String) {
    Text(text, color = LocalX2fColors.current.ink, fontSize = 15.sp)
}

@Composable
private fun Fact(key: String, value: String, strong: Boolean = false, mono: Boolean = false) {
    val x2f = LocalX2fColors.current
    Column(modifier = Modifier.fillMaxWidth()) {
        Text(key, color = x2f.inkMuted, fontSize = 12.sp)
        Text(
            value,
            color = x2f.ink,
            fontSize = 14.sp,
            fontWeight = if (strong) FontWeight.Bold else FontWeight.Normal,
            fontFamily = if (mono) FontFamily.Monospace else FontFamily.SansSerif,
        )
    }
}

@Composable
private fun Notice(text: String) {
    val x2f = LocalX2fColors.current
    Text(
        text,
        color = x2f.ink,
        fontSize = 13.sp,
        modifier = Modifier
            .fillMaxWidth()
            .background(x2f.surfaceRaised, RoundedCornerShape(10.dp))
            .padding(12.dp),
    )
}

@Composable
private fun ErrorLine(error: String?) {
    if (error != null) Text(error, color = LocalX2fColors.current.danger, fontSize = 13.sp)
}
