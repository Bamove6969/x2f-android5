package com.x2f.demo.ui.screens

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp
import com.x2f.demo.core.state.LiveTradeStartState
import com.x2f.demo.core.state.LiveTradeStartViewModel
import com.x2f.demo.core.state.TradeStartSummary
import com.x2f.demo.ui.components.X2fCard
import com.x2f.demo.ui.components.X2fFactRow
import com.x2f.demo.ui.components.X2fNoticeBanner
import com.x2f.demo.ui.components.X2fPrimaryButton
import com.x2f.demo.ui.components.X2fScreenHeader
import com.x2f.demo.ui.components.X2fSecondaryButton
import com.x2f.demo.ui.theme.LocalX2fColors
import java.math.BigDecimal

/**
 * The live trade start's progress ([LiveTradeStartViewModel]). It shows only what this device confirmed
 * (the deal at the rate that locked, the last 6 characters of the picked wallet) and the step it is on.
 * It never shows a deposit address: none exists on this device until its own party derived one.
 * Behind FLAG_SECURE: [com.x2f.demo.model.DemoRoute.LIVE_TRADE_START] is in SENSITIVE_ROUTES.
 */
@Composable
fun LiveTradeStartScreen(
    state: LiveTradeStartState,
    onRetry: () -> Unit,
    onRequote: () -> Unit,
    onLogIn: () -> Unit,
    onOpenRoom: (String) -> Unit,
    onBack: () -> Unit,
    modifier: Modifier = Modifier,
) {
    val x2f = LocalX2fColors.current
    Column(
        modifier = modifier.fillMaxSize().verticalScroll(rememberScrollState()).padding(16.dp),
        verticalArrangement = Arrangement.spacedBy(12.dp),
    ) {
        X2fScreenHeader(title = "Start trade", subtitle = "Live API", onBack = onBack)
        when (state) {
            LiveTradeStartState.Ready -> Text("Check the total, then tap Trade on the quote.", color = x2f.inkMuted)
            is LiveTradeStartState.Unavailable -> X2fNoticeBanner(
                title = "Trading is not available on this device yet",
                body = if (state.reason == LiveTradeStartViewModel.BUILD_UNCONFIGURED) {
                    "This build has no pinned moderation key or X2F wallets, so it cannot check a trade."
                } else {
                    "This device cannot yet run the escrow (trade identity, attestation check, signed terms, " +
                        "multisig). No trade is started from it, so no counterparty is left waiting. Use the web app."
                },
                accent = x2f.caution,
            )
            is LiveTradeStartState.Invalid -> X2fNoticeBanner("Check the quote", "This quote cannot be taken (${state.reason}).", x2f.caution)
            LiveTradeStartState.Taking -> Text("Starting the trade…", color = x2f.inkMuted)
            LiveTradeStartState.SignedOut -> {
                X2fNoticeBanner("Log in again", "Your session ended. Log in, then tap Trade again at the price now.", x2f.caution)
                X2fPrimaryButton("Log in", onClick = onLogIn)
            }
            is LiveTradeStartState.QuoteMoved -> {
                X2fNoticeBanner("The quote changed", "Check the new total and tap Trade again (${state.errorCode}).", x2f.caution)
                X2fPrimaryButton("See the new quote", onClick = onRequote)
            }
            is LiveTradeStartState.Refused -> X2fNoticeBanner("The trade could not start", state.errorCode, x2f.danger)
            is LiveTradeStartState.NotRecorded -> X2fNoticeBanner(
                "The trade could not start",
                "The answer did not match what you confirmed (${state.reason}). Nothing was recorded on this device.",
                x2f.danger,
            )
            is LiveTradeStartState.Recording -> Progress(state.summary, "Saving what you confirmed…")
            is LiveTradeStartState.StoreFailed -> Failed(state.summary, "Could not save the trade on this device (${state.errorCode}).", onRetry)
            is LiveTradeStartState.CheckingTrade -> Progress(state.summary, "Checking the trade…")
            is LiveTradeStartState.TradeUnreadable -> Failed(state.summary, "Could not read the trade (${state.errorCode}).", onRetry)
            is LiveTradeStartState.DealMismatch -> Failed(
                state.summary,
                "The trade the server shows is not the one you confirmed. Nothing is signed.",
                onRetry,
            )
            is LiveTradeStartState.HandingOff -> Progress(state.summary, "Starting the escrow…")
            is LiveTradeStartState.EscrowFailed -> Failed(state.summary, "The escrow could not start (${state.errorCode}).", onRetry)
            is LiveTradeStartState.Started -> {
                Facts(state.summary)
                X2fPrimaryButton("Open the trade", onClick = { onOpenRoom(state.summary.code) })
            }
        }
    }
}

@Composable
private fun Progress(summary: TradeStartSummary, line: String) {
    val x2f = LocalX2fColors.current
    Facts(summary)
    Text(line, color = x2f.inkMuted)
}

@Composable
private fun Failed(summary: TradeStartSummary, line: String, onRetry: () -> Unit) {
    val x2f = LocalX2fColors.current
    Facts(summary)
    X2fNoticeBanner("Stopped", line, x2f.danger)
    X2fSecondaryButton("Retry", onClick = onRetry)
}

@Composable
private fun Facts(s: TradeStartSummary) {
    X2fCard {
        X2fFactRow("Trade", s.code, mono = true)
        X2fFactRow("You", s.role)
        X2fFactRow("Amount", "${xmrText(s.amountAtomic)} XMR", mono = true)
        X2fFactRow("Rate", "${minorText(s.centsPerXmr)} ${s.currency} / XMR", mono = true)
        X2fFactRow(if (s.role == "buyer") "Your payout wallet" else "Your refund wallet", "…${s.ownAddressEnd}", mono = true)
    }
}

/** Atomic units as XMR, exact (trailing zeros trimmed, at least 6 places). */
internal fun xmrText(atomic: String): String {
    val v = atomic.toBigIntegerOrNull() ?: return atomic
    val s = BigDecimal(v, 12).stripTrailingZeros()
    return if (s.scale() < 6) s.setScale(6).toPlainString() else s.toPlainString()
}

/** Minor units with two decimals (as the web's formatFiat). */
internal fun minorText(minor: String): String {
    val v = minor.toBigIntegerOrNull() ?: return minor
    return BigDecimal(v, 2).toPlainString()
}

/**
 * [com.x2f.demo.model.DemoRoute.LIVE_TRADE_START] with no live start open (demo mode, the screen
 * directory, a stale back stack, or a build with no escrow store): nothing is taken from here.
 */
@Composable
fun LiveTradeStartPlaceholder(onBack: () -> Unit, modifier: Modifier = Modifier) {
    val x2f = LocalX2fColors.current
    Column(
        modifier = modifier.fillMaxSize().padding(16.dp),
        verticalArrangement = Arrangement.spacedBy(12.dp),
    ) {
        X2fScreenHeader(title = "Start trade", subtitle = "Live API", onBack = onBack)
        X2fNoticeBanner(
            title = "No trade is being started",
            body = "A live trade starts from Trade on a live quote, while connected to a live server and signed in.",
            accent = x2f.caution,
        )
    }
}
