package com.x2f.demo.ui.screens

import com.x2f.demo.core.state.EscrowRunPhase
import com.x2f.demo.core.state.LiveTradeUiState
import com.x2f.demo.core.state.amountToSend
import com.x2f.demo.core.state.apiSaysFunded
import com.x2f.demo.core.state.exactXmr
import com.x2f.demo.core.state.formatXmrExact
import com.x2f.demo.core.state.fundedForGood
import com.x2f.demo.core.state.fundingIntegrityFailed
import com.x2f.demo.core.state.moneroUriOrNull
import com.x2f.demo.core.state.sellerMayWalkAway
import com.x2f.demo.core.state.verifiedFunding
import com.x2f.demo.core.state.walletName
import java.math.BigInteger

/*
 * The seller's funding card (web apps/web/src/screens/trade/TradeFund.tsx `TradeFund` and `SellerFundLapsed`,
 * FundFallback.tsx, SetupStatus.tsx `CancelTrade` / `IntegrityFailed`) as plain data, so it is unit tested without
 * Compose. The address, the `monero:` link, the QR code and every amount they or "Copy amount" carry come ONLY from
 * [verifiedFunding] (the run's own committed address and its funding from the verified attested terms); the API's
 * `funding` is only compared. Two texts use the API's received figure, as on the web: the "Received X of Y" notice and,
 * in address-only mode, "Send the rest: …" (display only, never in a link or the clipboard).
 *
 * Android is always the web's phone layout (`isPhoneDevice`): the "Open in <wallet>" hold is the main action and
 * the QR code and address are the fallback, shown at once when there is no link (address only), after the hold, or
 * when the seller asks for it.
 */

/** FundFallback `SendNow`: what the QR code, the wallet link and "Copy amount" carry. [toString] shows no link. */
data class SellerFundSend(
    /** The `monero:` link built on this device from the verified address and [atomic]. */
    val uri: String,
    val atomic: BigInteger,
    /** [atomic] as the link and "Copy amount" carry it (fund.ts `exactXmr`). */
    val copyText: String,
    /** [atomic] as shown (formatXmrExact). */
    val shownXmr: String,
    /** A remainder after a short payment this device saw, not the whole funding. */
    val rest: Boolean,
) {
    override fun toString(): String = "SellerFundSend(atomic=$atomic, rest=$rest)"
}

enum class SellerFundMode { SETTING_UP, FUNDING, FUNDED, INTEGRITY_FAILED, LAPSED }

data class SellerFundUi(
    val mode: SellerFundMode,
    /** The chip: "Escrow funded", "Time to fund", "Waiting for you to fund", "Security check failed", "Cancelled"; null: none. */
    val chip: String?,
    /** The fund-by deadline (ISO) the countdown runs to, or null. */
    val fundBy: String?,
    val title: String?,
    val lead: String?,
    /** "Received X of Y XMR, send the rest", or null. */
    val shortNotice: String?,
    /** The quote: "You send to escrow" exactly, from this device's funding; null before it has one. */
    val fundsXmr: String?,
    val feeLine: String?,
    val lienLine: String?,
    val owedLine: String?,
    /** The verified escrow address, ONLY while there is something to fund; null otherwise (never after funding). */
    val address: String?,
    val send: SellerFundSend?,
    /**
     * With [send] null and an [address] (address only): "Send the rest: …" as text, worked out from the API's received
     * figure as on the web (FundFallback `restAtomic`). Display only: no link, QR code or "Copy amount" ever carries it.
     */
    val restXmr: String?,
    val walletName: String,
    val opened: Boolean,
    /** "Keep this page open until the escrow is ready." */
    val keepOpen: Boolean,
    /** Web CancelTrade: "Cancel" (walk-away) or "Propose cancel", or null when no cancel is offered here. */
    val cancelLabel: String?,
    val cancelEnabled: Boolean,
    val cancelProposed: Boolean,
    val edgeTip: Boolean,
) {
    /** TradeFund `canFund`: there is a verified address to fund. */
    val canFund: Boolean get() = address != null

    /** No `monero:` link this device can stand behind: the address is shown alone, as the main content. */
    val addressOnly: Boolean get() = address != null && send == null

    override fun toString(): String = "SellerFundUi(mode=$mode, canFund=$canFund, send=$send)"
}

private val FUND_STATES = setOf("setup", "funding", "securing")

/** Web wallets-model.ts `EDGE_TIP`. */
internal const val EDGE_TIP =
    "For best privacy, open your Monero wallet's menu in Edge, choose Wallet Settings and pick Full Node. With LWS, Edge's servers can see payments coming in."

internal const val SELLER_LIEN_FUND_ROW = "Includes extra for what you owe"
internal const val FEE_OWED_FUND_ROW = "Includes fee owed from an earlier trade"
internal const val CANCEL_TOO_LATE_TEXT = "This trade can't be cancelled from here any more."

/**
 * The seller's funding card for [s], or null when none shows (not the seller, or a state the web's TradeFund and
 * SellerFundLapsed do not draw).
 */
fun sellerFundUiOf(s: LiveTradeUiState): SellerFundUi? {
    val trade = s.trade ?: return null
    if (trade.role != "seller") return null
    if (trade.state == "lapsed") return lapsedUi(trade.receivedAtomic != "0")
    if (trade.state !in FUND_STATES) return null
    val run = s.escrowRun
    val wallet = trade.funding?.walletApp
    val sessionOk = s.sessionProblem == null
    val cancel = cancelOf(s)

    // IntegrityFailed: replaces everything, so no address, QR code or wallet link can show.
    if (fundingIntegrityFailed(run, trade)) {
        return SellerFundUi(
            mode = SellerFundMode.INTEGRITY_FAILED, chip = "Security check failed", fundBy = null,
            title = "Security check failed. Don't fund this trade.",
            lead = "The escrow details on this device don't match the ones X2F signed, so this trade stops here.",
            shortNotice = null, fundsXmr = null, feeLine = null, lienLine = null, owedLine = null,
            address = null, send = null, restXmr = null, walletName = walletName(wallet), opened = s.fundOpened, keepOpen = false,
            cancelLabel = cancel.first, cancelEnabled = cancel.first != null && s.busy == null && sessionOk, cancelProposed = cancel.second,
            edgeTip = false,
        )
    }

    val facts = run?.sellerFunding
    val deviceFunds = facts?.fundsAtomic
    val markNow = fundedForGood(trade, run?.confirmedAtomic, deviceFunds)
    val deviceSeesAll = run?.receivedAtomic != null && deviceFunds != null && deviceFunds.signum() > 0 && run.receivedAtomic >= deviceFunds
    val funded = markNow || deviceSeesAll || apiSaysFunded(trade) || s.fundFundedMark
    val verified = verifiedFunding(run, trade)
    val settingUp = trade.state == "setup" || verified == null
    // A plain amount here: anything else is an integrity failure above (no send, no address).
    val apiReceived = BigInteger(trade.receivedAtomic)
    val apiFunds = trade.funding?.sellerFundsAtomic?.toBigIntegerOrNull()
    // What is shown as the total: the device's funding; before it has one, the API's, for display only (SellerQuote).
    val funds = verified?.fundsAtomic ?: deviceFunds ?: apiFunds
    val canFund = !funded && !settingUp && verified != null
    val toSend = if (canFund) amountToSend(verified!!.fundsAtomic, verified.receivedAtomic, apiReceived) else null
    val uri = if (canFund && toSend != null) moneroUriOrNull(verified!!.address, toSend) else null
    val send = if (uri != null && toSend != null) {
        SellerFundSend(uri, toSend, exactXmr(toSend), formatXmrExact(toSend), rest = toSend != verified!!.fundsAtomic)
    } else {
        null
    }

    val mode = when {
        funded -> SellerFundMode.FUNDED
        settingUp -> SellerFundMode.SETTING_UP
        else -> SellerFundMode.FUNDING
    }
    val chip = when (mode) {
        SellerFundMode.FUNDED -> "Escrow funded"
        SellerFundMode.SETTING_UP -> if (trade.state == "funding" && trade.fundBy != null) "Time to fund" else null
        else -> "Waiting for you to fund"
    }
    val fundBy = when (mode) {
        SellerFundMode.FUNDED -> null
        SellerFundMode.SETTING_UP -> trade.fundBy?.takeIf { trade.state == "funding" }
        else -> trade.fundBy
    }
    val name = trade.counterparty.let { it.tradeTag.ifEmpty { it.displayName } }
    val (title, lead) = when (mode) {
        SellerFundMode.FUNDED -> "Escrow funded" to (
            (if (trade.state in FUND_STATES) "Securing escrow · confirmations ${minOf(trade.confirmations, 10)} of 10." else "The escrow holds the XMR.") +
                " Neither of you can take it alone now."
            )
        SellerFundMode.SETTING_UP -> null to null
        else -> "$name is in. Fund the escrow to lock the trade." to
            "Once funded, neither of you can take the XMR alone. It's released when you both agree, or by a moderator if there's a dispute."
    }
    val shortNotice = if (!funded && funds != null && apiReceived.signum() > 0 && apiReceived < funds) {
        "Received ${formatXmrExact(apiReceived)} of ${formatXmrExact(funds)} XMR, send the rest"
    } else {
        null
    }
    val stopped = run?.phase == EscrowRunPhase.ERROR || run?.error != null
    // SetupStatus: a stopped escrow that cannot be retried offers the cancel; the room's party card says why.
    val offerCancel = mode == SellerFundMode.SETTING_UP && stopped && run?.retryable != true
    return SellerFundUi(
        mode = mode,
        chip = chip,
        fundBy = fundBy,
        title = title,
        lead = lead,
        shortNotice = shortNotice,
        fundsXmr = funds?.let(::formatXmrExact),
        feeLine = facts?.takeIf { it.poster == "seller" }?.let { "Includes X2F fee (1%, your ad) · ${com.x2f.demo.core.state.formatXmr(it.feeAtomic)} XMR" },
        lienLine = facts?.sellerLienRecoveryAtomic?.takeIf { it.signum() > 0 }?.let { "$SELLER_LIEN_FUND_ROW · ${formatXmrExact(it)} XMR" },
        owedLine = facts?.sellerFeeOwedAtomic?.takeIf { it.signum() > 0 }?.let { "$FEE_OWED_FUND_ROW · ${formatXmrExact(it)} XMR" },
        address = if (canFund) verified!!.address else null,
        send = send,
        restXmr = if (canFund && send == null && funds != null) formatXmrExact(if (funds > apiReceived) funds - apiReceived else BigInteger.ZERO) else null,
        walletName = walletName(wallet),
        opened = s.fundOpened,
        keepOpen = mode == SellerFundMode.SETTING_UP && !stopped,
        cancelLabel = if (offerCancel) cancel.first else null,
        cancelEnabled = offerCancel && cancel.first != null && s.busy == null && sessionOk,
        cancelProposed = cancel.second,
        edgeTip = !funded && wallet == "edge",
    )
}

/** CancelTrade for the seller: the button's label (null: none) and whether a proposed cancel waits for the buyer. */
private fun cancelOf(s: LiveTradeUiState): Pair<String?, Boolean> {
    val trade = s.trade ?: return null to false
    val proposed = trade.cancelProposedBy == "seller" && (trade.state == "setup" || trade.state == "funding")
    val label = when {
        sellerMayWalkAway(trade) -> "Cancel"
        trade.state == "funding" && trade.cancelProposedBy == null -> "Propose cancel"
        else -> null
    }
    return label to proposed
}

private fun lapsedUi(coins: Boolean) = SellerFundUi(
    mode = SellerFundMode.LAPSED, chip = "Cancelled", fundBy = null,
    title = "The time to fund ran out",
    lead = "You didn't fund the escrow in time, so X2F cancelled this trade." + if (coins) {
        " The XMR you already sent goes back to your refund address. Keep this page open until it's sent. Don't send any more XMR to this trade."
    } else {
        " Nothing was funded, so nothing needs to go back. Don't send any XMR to this trade."
    },
    shortNotice = null, fundsXmr = null, feeLine = null, lienLine = null, owedLine = null,
    address = null, send = null, restXmr = null, walletName = walletName(null), opened = false, keepOpen = false,
    cancelLabel = null, cancelEnabled = false, cancelProposed = false, edgeTip = false,
)
