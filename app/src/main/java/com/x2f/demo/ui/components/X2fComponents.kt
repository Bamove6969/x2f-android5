package com.x2f.demo.ui.components

import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.gestures.detectTapGestures
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ColumnScope
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.ArrowBack
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.x2f.demo.ui.theme.LocalX2fColors
import kotlinx.coroutines.delay

@Composable
fun X2fCard(
    modifier: Modifier = Modifier,
    borderColor: Color? = null,
    backgroundColor: Color? = null,
    onClick: (() -> Unit)? = null,
    content: @Composable ColumnScope.() -> Unit,
) {
    val x2f = LocalX2fColors.current
    Surface(
        shape = RoundedCornerShape(16.dp),
        color = backgroundColor ?: x2f.surface,
        border = BorderStroke(1.dp, borderColor ?: x2f.line.copy(alpha = 0.28f)),
        modifier = modifier
            .fillMaxWidth()
            .then(if (onClick != null) Modifier.clickable(onClick = onClick) else Modifier),
    ) {
        Column(modifier = Modifier.padding(16.dp), content = content)
    }
}

@Composable
fun X2fBadgePill(
    text: String,
    accent: Color? = null,
    modifier: Modifier = Modifier,
) {
    val x2f = LocalX2fColors.current
    val fg = accent ?: x2f.inkMuted
    val bg = if (accent != null) accent.copy(alpha = 0.15f) else x2f.surfaceRaised
    val border = if (accent != null) BorderStroke(1.dp, accent.copy(alpha = 0.42f)) else null
    Surface(
        shape = RoundedCornerShape(999.dp),
        color = bg,
        border = border,
        modifier = modifier,
    ) {
        Text(
            text = text,
            color = fg,
            fontSize = 11.sp,
            fontWeight = FontWeight.SemiBold,
            maxLines = 1,
            modifier = Modifier.padding(horizontal = 9.dp, vertical = 4.dp),
        )
    }
}

@Composable
fun X2fPrimaryButton(
    text: String,
    onClick: () -> Unit,
    modifier: Modifier = Modifier,
    enabled: Boolean = true,
) {
    val x2f = LocalX2fColors.current
    Button(
        onClick = onClick,
        enabled = enabled,
        shape = RoundedCornerShape(10.dp),
        colors = ButtonDefaults.buttonColors(
            containerColor = x2f.monero,
            contentColor = x2f.onMonero,
            disabledContainerColor = x2f.surfaceRaised,
            disabledContentColor = x2f.inkMuted,
        ),
        modifier = modifier
            .fillMaxWidth()
            .height(50.dp),
    ) {
        Text(text = text, fontWeight = FontWeight.Bold, fontSize = 15.sp)
    }
}

@Composable
fun X2fSecondaryButton(
    text: String,
    onClick: () -> Unit,
    modifier: Modifier = Modifier,
    accent: Color? = null,
    enabled: Boolean = true,
) {
    val x2f = LocalX2fColors.current
    val fg = accent ?: x2f.ink
    OutlinedButton(
        onClick = onClick,
        enabled = enabled,
        shape = RoundedCornerShape(10.dp),
        border = BorderStroke(1.dp, (accent ?: x2f.line).copy(alpha = 0.5f)),
        modifier = modifier
            .fillMaxWidth()
            .height(48.dp),
    ) {
        Text(text = text, color = fg, fontWeight = FontWeight.SemiBold, fontSize = 15.sp)
    }
}

@Composable
fun X2fHoldButton(
    idleLabel: String,
    holdingLabel: String,
    onConfirmed: () -> Unit,
    modifier: Modifier = Modifier,
    accent: Color? = null,
) {
    val x2f = LocalX2fColors.current
    val fill = accent ?: x2f.monero
    var holding by remember { mutableStateOf(false) }
    var progress by remember { mutableFloatStateOf(0f) }

    LaunchedEffect(holding) {
        if (holding) {
            val steps = 28
            for (i in 1..steps) {
                delay(32L)
                progress = i / steps.toFloat()
            }
            holding = false
            progress = 0f
            onConfirmed()
        } else {
            progress = 0f
        }
    }

    val anim by animateFloatAsState(targetValue = progress, label = "holdFill")

    Box(
        modifier = modifier
            .fillMaxWidth()
            .height(56.dp)
            .clip(RoundedCornerShape(12.dp))
            .background(fill.copy(alpha = 0.20f))
            .pointerInput(Unit) {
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
                .fillMaxWidth(anim)
                .fillMaxHeight()
                .align(Alignment.CenterStart)
                .background(fill),
        )
        Text(
            text = if (holding) holdingLabel else idleLabel,
            color = if (anim > 0.5f) x2f.onMonero else fill,
            fontWeight = FontWeight.Bold,
            fontSize = 15.sp,
        )
    }
}

@Composable
fun X2fScreenHeader(
    title: String,
    subtitle: String? = null,
    onBack: (() -> Unit)? = null,
    badge: String? = null,
    badgeColor: Color? = null,
) {
    val x2f = LocalX2fColors.current
    Row(
        modifier = Modifier.fillMaxWidth(),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.SpaceBetween,
    ) {
        Row(
            verticalAlignment = Alignment.CenterVertically,
            modifier = Modifier.weight(1f),
        ) {
            if (onBack != null) {
                IconButton(onClick = onBack, modifier = Modifier.size(36.dp)) {
                    Icon(
                        imageVector = Icons.AutoMirrored.Filled.ArrowBack,
                        contentDescription = "Back",
                        tint = x2f.ink,
                    )
                }
                Spacer(Modifier.width(6.dp))
            }
            Column {
                Text(
                    text = title,
                    color = x2f.ink,
                    fontSize = 26.sp,
                    fontWeight = FontWeight.Bold,
                    lineHeight = 32.sp,
                )
                if (subtitle != null) {
                    Text(
                        text = subtitle,
                        color = x2f.inkMuted,
                        fontSize = 13.sp,
                    )
                }
            }
        }
        if (badge != null) {
            Spacer(Modifier.width(8.dp))
            X2fBadgePill(text = badge, accent = badgeColor ?: x2f.escrow)
        }
    }
}

@Composable
fun X2fFactRow(
    label: String,
    value: String,
    mono: Boolean = false,
    valueColor: Color? = null,
) {
    val x2f = LocalX2fColors.current
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .padding(vertical = 4.dp),
        horizontalArrangement = Arrangement.SpaceBetween,
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Text(text = label, color = x2f.inkMuted, fontSize = 13.sp)
        Text(
            text = value,
            color = valueColor ?: x2f.ink,
            fontSize = 13.sp,
            fontFamily = if (mono) FontFamily.Monospace else FontFamily.SansSerif,
            fontWeight = FontWeight.SemiBold,
        )
    }
}

@Composable
fun X2fAvatar(
    initials: String,
    modifier: Modifier = Modifier,
    accent: Color? = null,
) {
    val x2f = LocalX2fColors.current
    Box(
        modifier = modifier
            .size(38.dp)
            .clip(CircleShape)
            .background(x2f.surfaceRaised),
        contentAlignment = Alignment.Center,
    ) {
        Text(
            text = initials,
            color = accent ?: x2f.moneroInk,
            fontWeight = FontWeight.Bold,
            fontSize = 13.sp,
        )
    }
}

@Composable
fun X2fNoticeBanner(
    title: String,
    body: String,
    accent: Color,
    modifier: Modifier = Modifier,
) {
    val x2f = LocalX2fColors.current
    Surface(
        shape = RoundedCornerShape(12.dp),
        color = accent.copy(alpha = 0.13f),
        border = BorderStroke(1.dp, accent.copy(alpha = 0.45f)),
        modifier = modifier.fillMaxWidth(),
    ) {
        Column(modifier = Modifier.padding(14.dp)) {
            Text(
                text = title,
                color = accent,
                fontWeight = FontWeight.Bold,
                fontSize = 14.sp,
            )
            Spacer(Modifier.height(3.dp))
            Text(
                text = body,
                color = x2f.ink,
                fontSize = 13.sp,
                lineHeight = 19.sp,
            )
        }
    }
}
