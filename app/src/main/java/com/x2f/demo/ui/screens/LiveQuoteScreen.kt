package com.x2f.demo.ui.screens

import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Checkbox
import androidx.compose.material3.CheckboxDefaults
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.OutlinedTextFieldDefaults
import androidx.compose.material3.RadioButton
import androidx.compose.material3.RadioButtonDefaults
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.x2f.demo.core.state.ADDRESS_SWAPPED
import com.x2f.demo.core.state.GiftCardTerms
import com.x2f.demo.core.state.LiveQuoteViewModel
import com.x2f.demo.core.state.QuoteLoad
import com.x2f.demo.core.state.UNIT_FIAT
import com.x2f.demo.core.state.WALLET_RECORDS_RESET
import com.x2f.demo.core.state.WALLET_RECORDS_RESET_CONFIRM
import com.x2f.demo.core.state.WALLET_RECORDS_RESET_FAILED
import com.x2f.demo.core.state.WALLET_RECORDS_RESET_YES
import com.x2f.demo.core.state.WALLET_RECORDS_UNREADABLE
import com.x2f.demo.core.state.addressEnd
import com.x2f.demo.core.state.appLabel
import com.x2f.demo.core.state.currencySign
import com.x2f.demo.core.state.formatMinor
import com.x2f.demo.core.state.formatXmr
import com.x2f.demo.core.state.headlineAtomic
import com.x2f.demo.core.state.quoteHelp
import com.x2f.demo.core.state.rateOf
import com.x2f.demo.core.state.walletName
import com.x2f.demo.core.state.xmrText
import com.x2f.demo.ui.components.X2fCard
import com.x2f.demo.ui.components.X2fFactRow
import com.x2f.demo.ui.components.X2fNoticeBanner
import com.x2f.demo.ui.components.X2fPrimaryButton
import com.x2f.demo.ui.components.X2fScreenHeader
import java.math.BigInteger

/**
 * The live quote (apps/web/src/screens/quote/Quote.tsx with BuyQuote.tsx / SellQuote.tsx): the amount, the
 * wallet, what the taker gets and pays, the lien and owed-fee notes, the gift-card terms, the emergency stop,
 * and Trade. Trade hands [LiveQuoteViewModel]'s TakeQuote to [onTrade] (null: log in first, signed out).
 * Behind FLAG_SECURE (the picked wallet's ending, the amounts): DemoRoute.LIVE_QUOTE is in SENSITIVE_ROUTES.
 */
@Composable
fun LiveQuoteScreen(
    vm: LiveQuoteViewModel,
    signedIn: Boolean,
    onTrade: (com.x2f.demo.core.state.TakeQuote?) -> Unit,
    /**
     * Add a new address (web NewAddressSheet.tsx, the account's own owner only: Quote.tsx `canAddAddress`);
     * null for a team member: the screen says where wallets are added.
     */
    onAddWallet: (() -> Unit)?,
    onBack: () -> Unit,
    modifier: Modifier = Modifier,
) {
    val x2f = LocalX2fColorsCurrent()
    val s by vm.state.collectAsState()
    val v = vm.view(s)
    val copy = v.copy
    val offer = v.offer

    Column(
        modifier = modifier.fillMaxSize().verticalScroll(rememberScrollState()).padding(16.dp),
        verticalArrangement = Arrangement.spacedBy(12.dp),
    ) {
        val rate = v.quote?.let(::rateOf)
        X2fScreenHeader(
            title = offer?.let { copy.title(it.posterTag) } ?: "Quote",
            subtitle = buildString {
                append("${v.methodName} · ${vm.currency}")
                if (rate != null) append(" · ${formatMinor(rate, vm.currency, v.exponent)} / XMR")
            },
            onBack = onBack,
        )
        when (val o = s.offer) {
            QuoteLoad.Loading -> {
                Text("Loading the offer…", color = x2f.inkMuted)
                return@Column
            }
            QuoteLoad.Failed -> {
                Text("The offer could not be loaded right now. Try again in a moment.", color = x2f.inkMuted)
                TextButton(onClick = onBack) { Text("Back to the offers", color = x2f.moneroInk) }
                return@Column
            }
            is QuoteLoad.Ready -> if (o.value == null) {
                Text("This offer is no longer listed.", color = x2f.inkMuted)
                TextButton(onClick = onBack) { Text("Back to the offers", color = x2f.moneroInk) }
                return@Column
            }
        }
        offer ?: return@Column

        // Amount
        Row(verticalAlignment = Alignment.CenterVertically, modifier = Modifier.fillMaxWidth()) {
            Text(copy.amountLabel, color = x2f.ink, fontWeight = FontWeight.SemiBold, modifier = Modifier.weight(1f))
            TextButton(onClick = { vm.switchUnit() }) {
                Text(if (s.unit == UNIT_FIAT) "Enter XMR" else "Enter ${offer.currency}", color = x2f.moneroInk)
            }
        }
        val (help, helpBad) = quoteHelp(copy, offer, v.quote, s.text, v.exponent)
        val sign = currencySign(offer.currency)
        val prefix: (@Composable () -> Unit)? = if (s.unit == UNIT_FIAT) {
            { Text(sign, color = x2f.inkMuted) }
        } else {
            null
        }
        Row(verticalAlignment = Alignment.CenterVertically) {
            OutlinedTextField(
                value = s.text,
                onValueChange = { vm.setText(it) },
                prefix = prefix,
                suffix = { Text(if (s.unit == UNIT_FIAT) offer.currency else "XMR", color = x2f.inkMuted) },
                singleLine = true,
                isError = helpBad && v.quote !is com.x2f.demo.core.state.Quote.OpensAt,
                keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Decimal),
                colors = OutlinedTextFieldDefaults.colors(
                    focusedTextColor = x2f.ink,
                    unfocusedTextColor = x2f.ink,
                    focusedBorderColor = x2f.monero,
                    unfocusedBorderColor = x2f.line,
                    errorBorderColor = x2f.danger,
                    cursorColor = x2f.monero,
                ),
                modifier = Modifier.weight(1f),
            )
            if (rate != null) TextButton(onClick = { vm.max() }) { Text("Max", color = x2f.moneroInk) }
        }
        Text(help, color = if (helpBad) x2f.danger else x2f.inkMuted, fontSize = 13.sp)

        // Wallets
        if (signedIn) {
            when (val w = s.wallets) {
                QuoteLoad.Loading -> Unit
                QuoteLoad.Failed -> if (s.walletRecordsUnreadable) X2fCard {
                    // The records can never be read again: Trade stays off until the person resets them, knowingly.
                    var confirming by rememberSaveable { mutableStateOf(false) }
                    Text(WALLET_RECORDS_UNREADABLE, color = x2f.danger, fontSize = 13.sp)
                    if (!confirming) {
                        TextButton(onClick = { confirming = true }) { Text(WALLET_RECORDS_RESET, color = x2f.moneroInk) }
                    } else {
                        Text(WALLET_RECORDS_RESET_CONFIRM, color = x2f.ink, fontSize = 13.sp)
                        Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                            TextButton(onClick = { confirming = false; vm.resetWalletRecords() }) { Text(WALLET_RECORDS_RESET_YES, color = x2f.danger) }
                            TextButton(onClick = { confirming = false }) { Text("Cancel", color = x2f.inkMuted) }
                        }
                    }
                    if (s.walletRecordsResetFailed) Text(WALLET_RECORDS_RESET_FAILED, color = x2f.inkMuted, fontSize = 13.sp)
                } else {
                    Text("Your wallets could not be loaded right now. Try again in a moment.", color = x2f.inkMuted)
                }
                is QuoteLoad.Ready -> if (w.value.isNotEmpty()) X2fCard {
                    Text(copy.walletLegend, color = x2f.ink, fontWeight = FontWeight.SemiBold)
                    Text(copy.walletQuestion, color = x2f.inkMuted, fontSize = 13.sp)
                    // WalletPicker.tsx: the rule for adding an address, under the question.
                    Text(com.x2f.demo.core.state.addressRuleText(canAddHere = onAddWallet != null), color = x2f.inkMuted, fontSize = 12.sp)
                    v.usable.forEach { wallet ->
                        Row(
                            verticalAlignment = Alignment.CenterVertically,
                            modifier = Modifier.fillMaxWidth().clickable { vm.pickWallet(wallet.id) },
                        ) {
                            RadioButton(
                                selected = v.pickedWallet?.id == wallet.id,
                                onClick = { vm.pickWallet(wallet.id) },
                                colors = RadioButtonDefaults.colors(selectedColor = x2f.monero, unselectedColor = x2f.inkMuted),
                            )
                            Column {
                                Text(walletName(wallet), color = x2f.ink)
                                val app = appLabel(wallet.app)?.takeIf { it != walletName(wallet) }
                                Text(
                                    buildString {
                                        append("…${addressEnd(wallet.address)}")
                                        if (app != null) append(" · $app")
                                        if (wallet.oneTime) append(" · One trade only")
                                        if (wallet.isDefault) append(" · Default")
                                    },
                                    color = x2f.inkMuted,
                                    fontSize = 12.sp,
                                    fontFamily = FontFamily.Monospace,
                                )
                            }
                        }
                    }
                    if (v.waiting > 0) {
                        Text(
                            if (v.waiting == 1) "1 more wallet is still waiting and cannot be picked yet."
                            else "${v.waiting} more wallets are still waiting and cannot be picked yet.",
                            color = x2f.inkMuted,
                            fontSize = 12.sp,
                        )
                    }
                    if (onAddWallet != null) TextButton(onClick = onAddWallet) { Text(com.x2f.demo.core.state.NewAddressCopy.OPEN, color = x2f.moneroInk) }
                }
            }
            // A listed wallet that is a swap of an address typed on this device was dropped (Quote.tsx).
            if (v.addressSwapped) Text(ADDRESS_SWAPPED, color = x2f.danger, fontSize = 13.sp)
        } else {
            X2fCard {
                Text(copy.walletLegend, color = x2f.ink, fontWeight = FontWeight.SemiBold)
                Text(
                    if (copy.adSide == "sell") "You add your wallet when you set up your account, then pick it here."
                    else "You add your wallet when you set up your account, then pick it here. Refunds go back to it.",
                    color = x2f.inkMuted,
                    fontSize = 13.sp,
                )
            }
        }

        // What you get
        val ok = v.ok
        val preview = v.preview
        X2fCard {
            Text(copy.headline, color = x2f.inkMuted, fontSize = 12.sp)
            val headline = if (ok == null) BigInteger.ZERO else headlineAtomic(copy, ok, preview)
            Text(
                "${if (copy.headlineExact) xmrText(headline) else formatXmr(headline)} XMR",
                color = x2f.ink,
                fontSize = 24.sp,
                fontWeight = FontWeight.Bold,
                fontFamily = FontFamily.Monospace,
            )
            val picked = v.pickedWallet
            if (signedIn) {
                Text(
                    if (picked != null) copy.walletLine(walletName(picked), "…${addressEnd(picked.address)}") else copy.noWalletLine,
                    color = x2f.inkMuted,
                    fontSize = 12.sp,
                )
            }
            X2fFactRow("Rate", if (rate != null) "${formatMinor(rate, offer.currency, v.exponent)} / XMR" else "Price unavailable right now", mono = true)
            ok?.usdPerXmrCents?.let { X2fFactRow("In US dollars", "${formatMinor(it, "USD", 2)} / XMR", mono = true) }
            X2fFactRow("Network fee", copy.networkFee)
            if (preview != null && preview.lien.signum() > 0) {
                X2fFactRow(if (copy.adSide == "sell") "Paid to the person you owe" else "Extra for what you owe", "${xmrText(preview.lien)} XMR", mono = true)
            }
            if (preview != null && preview.feeOwed.signum() > 0) X2fFactRow("Owed from an earlier trade", "${xmrText(preview.feeOwed)} XMR", mono = true)
            X2fFactRow(copy.total(v.methodName), "${formatMinor(ok?.fiatCents ?: BigInteger.ZERO, offer.currency, v.exponent)} ${offer.currency}", mono = true)
            ok?.usdCents?.let { X2fFactRow("In US dollars", "About ${formatMinor(it, "USD", 2)} USD", mono = true) }
        }
        LiveQuoteNotes(v, copy.adSide)
        X2fNoticeBanner("Before you trade", copy.footnote(offer.posterTag), x2f.escrow)

        if (v.giftCard) {
            X2fCard {
                Text("Gift card terms", color = x2f.ink, fontWeight = FontWeight.SemiBold)
                GiftCardTerms.TERMS.getValue(v.giftRole).forEach { (key, sentence) ->
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        Checkbox(
                            checked = key in s.giftTicked,
                            onCheckedChange = { vm.setGiftTicked(key, it) },
                            colors = CheckboxDefaults.colors(checkedColor = x2f.monero, uncheckedColor = x2f.inkMuted),
                        )
                        Text(sentence, color = x2f.ink, fontSize = 13.sp)
                    }
                }
            }
        }

        if (s.site.tradingPaused) {
            X2fNoticeBanner(
                "Trading is stopped",
                "Unscheduled but necessary maintenance. We'll be back as soon as possible. Check the News section for updates.",
                x2f.caution,
            )
        }
        s.refusal?.let { Text(it, color = x2f.danger, fontSize = 13.sp) }
        if (v.noWallet && onAddWallet != null) {
            X2fPrimaryButton("Add a wallet", onClick = onAddWallet, modifier = Modifier.fillMaxWidth())
        } else if (v.noWallet) {
            X2fNoticeBanner("Add a wallet", "You have no wallet that can be picked yet. Add one in Your wallets on the X2F website, then come back.", x2f.caution)
        } else {
            X2fPrimaryButton("Trade", onClick = { onTrade(v.takeQuote) }, enabled = v.canTrade, modifier = Modifier.fillMaxWidth())
        }
        Text("Taking an offer is free. No X2F fee is added.", color = x2f.inkMuted, fontSize = 12.sp)
    }
}

/** The lien, seller-lien and owed-fee notes (Quote.tsx, liensCopy.ts LIEN_QUOTE_COPY / SELLER_LIEN_COPY / FEE_OWED_COPY). */
@Composable
private fun LiveQuoteNotes(v: com.x2f.demo.core.state.LiveQuoteView, adSide: String) {
    val x2f = LocalX2fColorsCurrent()
    val ok = v.ok
    val p = v.preview
    if (v.previewFailed) {
        Text(
            if (adSide == "sell") "We could not check what this purchase pays to the person you owe. Try again in a moment."
            else "We could not check the extra you send for what you owe. Try again in a moment.",
            color = x2f.inkMuted,
            fontSize = 13.sp,
        )
    }
    if (ok == null || p == null) return
    val fee = p.feeOwed.takeIf { it.signum() > 0 }
    if (p.lien.signum() > 0) {
        val body = if (adSide == "sell") {
            "You owe another trader after a dispute. This purchase pays ${xmrText(p.lien)} XMR of it, from the XMR you buy. " +
                "You receive ${xmrText(ok.amountAtomic - p.lien - (fee ?: BigInteger.ZERO))} XMR. Tapping Trade agrees to this."
        } else {
            "Extra for what you owe: ${xmrText(p.lien)} XMR. It goes to the person you owe when the trade completes; " +
                "you get it back if the trade is refunded. Tapping Trade agrees to this."
        }
        X2fNoticeBanner("What you owe", body, x2f.escrow)
    }
    if (fee != null) {
        val body = if (adSide == "sell") {
            "Includes ${xmrText(fee)} XMR owed from an earlier trade (the 1% fee). It comes out of the XMR you buy, so you receive " +
                "${xmrText(ok.amountAtomic - p.lien - fee)} XMR. Until it is paid, part of each of your trades goes to it. Tapping Trade agrees to this."
        } else {
            "Includes ${xmrText(fee)} XMR owed from an earlier trade (the 1% fee). You send it on top of the sale; you get it back if the " +
                "trade is refunded. Until it is paid, part of each of your trades goes to it. Tapping Trade agrees to this."
        }
        X2fNoticeBanner("Owed from an earlier trade", body, x2f.escrow)
    }
}

@Composable
private fun LocalX2fColorsCurrent() = com.x2f.demo.ui.theme.LocalX2fColors.current
