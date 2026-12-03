package com.x2f.demo.ui.screens

import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Switch
import androidx.compose.material3.SwitchDefaults
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.x2f.demo.model.DemoFixtures
import com.x2f.demo.ui.theme.LocalX2fColors

@Composable
fun WalletsScreen(
    nightTheme: Boolean,
    onToggleTheme: (Boolean) -> Unit,
    modifier: Modifier = Modifier,
) {
    val x2f = LocalX2fColors.current
    val payout = DemoFixtures.initialTrade.payoutAddress

    Column(
        modifier = modifier
            .fillMaxSize()
            .background(x2f.ground)
            .verticalScroll(rememberScrollState())
            .padding(16.dp),
        verticalArrangement = Arrangement.spacedBy(14.dp),
    ) {
        Text(
            text = "Wallets & security",
            style = MaterialTheme.typography.displaySmall,
            color = x2f.ink,
        )

        // Night / Day live theme switch
        Surface(
            shape = RoundedCornerShape(14.dp),
            color = x2f.surface,
            border = BorderStroke(1.dp, x2f.line.copy(alpha = 0.25f)),
            modifier = Modifier.fillMaxWidth(),
        ) {
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(16.dp),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Column {
                    Text(
                        text = if (nightTheme) "Night theme" else "Day theme",
                        color = x2f.ink,
                        fontWeight = FontWeight.SemiBold,
                        fontSize = 16.sp,
                    )
                    Text(
                        text = "Live X2F design tokens",
                        color = x2f.inkMuted,
                        fontSize = 13.sp,
                    )
                }
                Switch(
                    checked = nightTheme,
                    onCheckedChange = onToggleTheme,
                    colors = SwitchDefaults.colors(
                        checkedThumbColor = x2f.onMonero,
                        checkedTrackColor = x2f.monero,
                    ),
                )
            }
        }

        // Saved Monero Payout Wallet
        Surface(
            shape = RoundedCornerShape(16.dp),
            color = x2f.surface,
            border = BorderStroke(1.dp, x2f.line.copy(alpha = 0.28f)),
            modifier = Modifier.fillMaxWidth(),
        ) {
            Column(modifier = Modifier.padding(16.dp)) {
                Text(
                    text = "PINNED PAYOUT WALLET",
                    fontSize = 11.sp,
                    fontWeight = FontWeight.SemiBold,
                    letterSpacing = 0.8.sp,
                    color = x2f.moneroInk,
                )
                Spacer(Modifier.height(6.dp))
                Text(
                    text = "Cake Wallet (Primary)",
                    color = x2f.ink,
                    fontWeight = FontWeight.SemiBold,
                    fontSize = 17.sp,
                )
                Spacer(Modifier.height(4.dp))
                Text(
                    text = "${payout.take(18)}…${payout.takeLast(14)}",
                    fontFamily = FontFamily.Monospace,
                    fontSize = 14.sp,
                    color = x2f.inkMuted,
                )
                Spacer(Modifier.height(10.dp))
                Text(
                    text = "Verified by device key · Never trusted from server alone",
                    color = x2f.good,
                    fontSize = 12.sp,
                    fontWeight = FontWeight.Medium,
                )
            }
        }

        // Passkey / Hardware Security Key status
        Surface(
            shape = RoundedCornerShape(16.dp),
            color = x2f.surface,
            border = BorderStroke(1.dp, x2f.line.copy(alpha = 0.28f)),
            modifier = Modifier.fillMaxWidth(),
        ) {
            Column(modifier = Modifier.padding(16.dp)) {
                Text(
                    text = "PASSKEY & SIGNING",
                    fontSize = 11.sp,
                    fontWeight = FontWeight.SemiBold,
                    letterSpacing = 0.8.sp,
                    color = x2f.escrow,
                )
                Spacer(Modifier.height(6.dp))
                Text(
                    text = "Security key verified",
                    color = x2f.ink,
                    fontWeight = FontWeight.SemiBold,
                    fontSize = 17.sp,
                )
                Text(
                    text = "Android Credential Manager + hardware-backed keystore ready for native WebAuthn.",
                    color = x2f.inkMuted,
                    fontSize = 13.sp,
                )
            }
        }
    }
}
