package com.x2f.demo.ui.screens

import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.aspectRatio
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableLongStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.platform.LocalClipboardManager
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.AnnotatedString
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.google.zxing.qrcode.decoder.ErrorCorrectionLevel
import com.google.zxing.qrcode.encoder.Encoder
import com.x2f.demo.ui.theme.LocalX2fColors
import kotlinx.coroutines.delay

/*
 * The seller's funding card (web TradeFund.tsx, FundFallback.tsx). Shown only inside the live trade room
 * (DemoRoute.TRADE_ROOM, in SENSITIVE_ROUTES: FLAG_SECURE). Every figure and the address come from [SellerFundUi],
 * which takes them from the escrow run's verified funding alone.
 */

/** A QR code's modules with the standard 4-module quiet zone (FundFallback `qrPath`). [dark] is row-major. */
class QrMatrix(val size: Int, private val dark: BooleanArray) {
    fun isDark(x: Int, y: Int): Boolean = dark[y * size + x]
}

/** The quiet zone FundFallback draws around the code. */
const val QR_QUIET_ZONE = 4

/**
 * FundFallback `qrPath`: error-correction level M, the smallest version that fits, plain byte mode with NO ECI segment
 * (ZXing core's encoder with no character-set hint; the web's qrcode-generator writes the same). A `monero:` link is
 * ASCII, so byte mode carries it as is; an ECI header would only make strict wallet scanners misread it. Null when the
 * text does not fit a QR code (nothing is drawn: fail closed).
 */
fun qrMatrixOf(text: String): QrMatrix? {
    val code = try {
        Encoder.encode(text, ErrorCorrectionLevel.M)
    } catch (_: Exception) {
        return null
    }
    val m = code.matrix ?: return null
    val n = m.width
    val size = n + QR_QUIET_ZONE * 2
    val dark = BooleanArray(size * size)
    for (y in 0 until n) for (x in 0 until n) {
        if (m.get(x, y).toInt() == 1) dark[(y + QR_QUIET_ZONE) * size + x + QR_QUIET_ZONE] = true
    }
    return QrMatrix(size, dark)
}

@Composable
internal fun SellerFundCard(
    fund: SellerFundUi,
    /** The hold completed with this `monero:` link: the room opens the wallet once per trade. */
    onOpenWallet: (uri: String) -> Unit,
    /** Copying the address or amount counts as tapping "Fund escrow" (`fund-started`). */
    onFundStarted: () -> Unit,
    onCancel: () -> Unit,
) {
    val x2f = LocalX2fColors.current
    var fallbackShown by rememberSaveable(fund.address) { mutableStateOf(false) }
    val tint = when (fund.mode) {
        SellerFundMode.FUNDED -> x2f.escrow
        SellerFundMode.INTEGRITY_FAILED -> x2f.danger
        SellerFundMode.LAPSED -> x2f.inkMuted
        else -> x2f.caution
    }
    Surface(
        shape = RoundedCornerShape(16.dp),
        color = x2f.surface,
        border = BorderStroke(1.dp, tint.copy(alpha = 0.45f)),
        modifier = Modifier.fillMaxWidth(),
    ) {
        Column(modifier = Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(10.dp)) {
            Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                fund.chip?.let { chip ->
                    Surface(shape = RoundedCornerShape(999.dp), color = tint.copy(alpha = 0.16f)) {
                        Text(
                            text = chip,
                            color = tint,
                            fontSize = 12.sp,
                            fontWeight = FontWeight.Bold,
                            modifier = Modifier.padding(horizontal = 10.dp, vertical = 4.dp),
                        )
                    }
                }
                fund.fundBy?.let { FundCountdown(it) }
            }
            fund.title?.let { Text(text = it, color = x2f.ink, fontSize = 18.sp, fontWeight = FontWeight.Bold) }
            fund.lead?.let { Text(text = it, color = x2f.inkMuted, fontSize = 14.sp) }
            if (fund.keepOpen) Text(text = "Keep this page open until the escrow is ready.", color = x2f.inkMuted, fontSize = 13.sp)
            fund.shortNotice?.let { LiveNotice(text = it, tint = x2f.caution) }

            val showFallback = fund.canFund && (fund.addressOnly || fund.opened || fallbackShown)
            if (showFallback) FundFallback(fund, onFundStarted)

            fund.fundsXmr?.let { xmr ->
                Column(verticalArrangement = Arrangement.spacedBy(2.dp)) {
                    Text(text = "YOU SEND TO ESCROW", fontSize = 11.sp, fontWeight = FontWeight.SemiBold, letterSpacing = 0.8.sp, color = x2f.escrow)
                    Text(text = "$xmr XMR", fontFamily = FontFamily.Monospace, fontSize = 22.sp, color = x2f.ink)
                    listOfNotNull(fund.feeLine, fund.lienLine, fund.owedLine, "Network fee · set in your wallet").forEach {
                        Text(text = it, fontSize = 12.sp, color = x2f.inkMuted)
                    }
                }
            }
            if (fund.edgeTip) Text(text = EDGE_TIP, color = x2f.inkMuted, fontSize = 12.sp)

            // The phone footer: the hold that opens the wallet once per trade, then "Waiting for your payment…".
            fund.send?.let { send ->
                HoldToSignButton(
                    label = if (fund.opened) "Waiting for your payment…" else "Open in ${fund.walletName}",
                    enabled = !fund.opened,
                    onConfirmed = { onOpenWallet(send.uri) },
                    stepMs = 50L, // 1.5 s, as the web's HoldButton
                )
                if (!fund.opened) {
                    Text(
                        text = "Opens ${fund.walletName} with the escrow address and ${send.copyText} XMR filled in. You confirm there.",
                        color = x2f.inkMuted,
                        fontSize = 12.sp,
                    )
                }
                if (!fund.opened && !fallbackShown) {
                    TextButton(onClick = { fallbackShown = true }) {
                        Text("Use another wallet (QR code or address)", color = x2f.escrow, fontSize = 13.sp)
                    }
                }
            }

            fund.cancelLabel?.let { label ->
                OutlinedButton(
                    onClick = onCancel,
                    enabled = fund.cancelEnabled,
                    modifier = Modifier.fillMaxWidth(),
                    shape = RoundedCornerShape(10.dp),
                    border = BorderStroke(1.dp, x2f.danger.copy(alpha = 0.6f)),
                ) {
                    Text(label, color = if (fund.cancelEnabled) x2f.danger else x2f.inkMuted, fontWeight = FontWeight.SemiBold)
                }
            }
            if (fund.cancelProposed) Text(text = "Cancel proposed, waiting for the buyer", color = x2f.inkMuted, fontSize = 13.sp)
        }
    }
}

/** FundFallback: "Send exactly this amount", the QR code, the address and the copy buttons. */
@Composable
private fun FundFallback(fund: SellerFundUi, onFundStarted: () -> Unit) {
    val x2f = LocalX2fColors.current
    val clipboard = LocalClipboardManager.current
    val address = fund.address ?: return
    val send = fund.send
    var copied by remember(address) { mutableStateOf<String?>(null) }
    val rest = send == null || send.rest
    Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
        Text(
            text = "${if (rest) "Send the rest:" else "Send exactly this amount:"} ${send?.shownXmr ?: fund.restXmr ?: "0.000000"} XMR",
            color = x2f.ink,
            fontSize = 14.sp,
            fontWeight = FontWeight.SemiBold,
        )
        val qr = remember(send?.uri) { send?.uri?.let(::qrMatrixOf) }
        qr?.let { QrCode(it) }
        Text(text = address, fontFamily = FontFamily.Monospace, fontSize = 13.sp, color = x2f.ink)
        Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            val primary = fund.addressOnly
            val copyAddress = {
                onFundStarted()
                clipboard.setText(AnnotatedString(address))
                copied = "Address copied."
            }
            if (primary) {
                Button(
                    onClick = copyAddress,
                    shape = RoundedCornerShape(10.dp),
                    colors = ButtonDefaults.buttonColors(containerColor = x2f.monero, contentColor = x2f.onMonero),
                ) { Text("Copy address", fontWeight = FontWeight.SemiBold) }
            } else {
                OutlinedButton(onClick = copyAddress, shape = RoundedCornerShape(10.dp)) { Text("Copy address", color = x2f.ink) }
            }
            if (send != null) {
                OutlinedButton(
                    onClick = {
                        onFundStarted()
                        clipboard.setText(AnnotatedString(send.copyText))
                        copied = "Amount copied."
                    },
                    shape = RoundedCornerShape(10.dp),
                ) { Text("Copy amount", color = x2f.ink) }
            }
        }
        copied?.let { Text(text = it, color = x2f.good, fontSize = 12.sp) }
    }
}

@Composable
private fun QrCode(qr: QrMatrix) {
    val x2f = LocalX2fColors.current
    Canvas(
        modifier = Modifier
            .widthIn(max = 240.dp)
            .fillMaxWidth()
            .aspectRatio(1f)
            .background(x2f.qrLight, RoundedCornerShape(6.dp))
            .semantics { contentDescription = "QR code with the escrow address and amount" },
    ) {
        val cell = size.width / qr.size
        for (y in 0 until qr.size) for (x in 0 until qr.size) {
            if (qr.isDark(x, y)) drawRect(x2f.qrDark, topLeft = Offset(x * cell, y * cell), size = Size(cell + 0.5f, cell + 0.5f))
        }
    }
}

/** Web Countdown to [deadline] (ISO), on this device's clock: "mm:ss left", or "Time's up". */
@Composable
private fun FundCountdown(deadline: String) {
    val x2f = LocalX2fColors.current
    val at = remember(deadline) { runCatching { java.time.Instant.parse(deadline).toEpochMilli() }.getOrNull() } ?: return
    var now by remember { mutableLongStateOf(System.currentTimeMillis()) }
    LaunchedEffect(at) {
        while (true) {
            now = System.currentTimeMillis()
            delay(1_000L)
        }
    }
    val left = ((at - now) / 1000).coerceAtLeast(0)
    Text(
        text = if (left == 0L) "Time's up" else "%d:%02d left".format(left / 60, left % 60),
        fontFamily = FontFamily.Monospace,
        fontSize = 13.sp,
        color = x2f.caution,
    )
}
