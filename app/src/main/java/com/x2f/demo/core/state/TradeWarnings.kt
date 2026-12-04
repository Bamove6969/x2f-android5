package com.x2f.demo.core.state

import com.x2f.demo.core.catalog.PaymentCatalog
import com.x2f.demo.core.network.TradeViewDto
import com.x2f.demo.core.security.EscrowOutcome

/*
 * The seller's warning before a release, "once per trade" (web apps/web/src/screens/trade/ReleaseWarning.tsx,
 * SellerConfirm.tsx `warnDue` / `onHold` / `ackWarning`, warned.ts, confirmSkip.ts). The completed hold opens it
 * until the seller goes past it once for that trade on this device ([TradeLocalMarks.warned]); "Do not show me this
 * warning again" skips it for the signed-in account on this device ([TradeLocalMarks.confirmSkipped]). It never shows
 * over a release this device already started (API settling a release this device asked for). Copy: the web's, COPY-UNSIGNED.
 */

/** The sheet's words (web ReleaseWarning props); [fiat] and [amount] are null while this device has none. */
data class ReleaseWarningCopy(val fiat: String?, val amount: String?, val buyer: String, val methodName: String) {
    val eyebrow: String get() = "Before you release"
    val title: String get() = if (fiat != null) "Is the $fiat really in your account?" else "Is the payment really in your account?"
    val strong: String get() = "Only release once the money is really in your account."
    val check: String get() = "Check your own bank or $methodName app, not a screenshot. Screenshots can be faked."
    val finality: String get() = "Once released, ${if (amount != null && fiat != null) "the $amount (about $fiat)" else "the XMR"} goes to $buyer and can't be taken back."

    companion object {
        const val DONT_SHOW = "Do not show me this warning again"
        const val OK = "It's in my account"
        const val BACK = "I'll check again"
    }
}

/** One room's release warning: whether a completed hold must open it, and the seller's answer. */
class ReleaseWarnings(private val marks: TradeLocalMarks, private val code: String) {
    /**
     * Web SellerConfirm `warnDue && !confirmSkipped('release')` at the hold: the seller's own release (not a ruling
     * payout, not the buyer), not yet gone past for this trade, not turned off for this account, and not a release
     * this device itself already started ([needsConfirmation] false while the API settles a release).
     */
    fun due(trade: TradeViewDto?, outcome: EscrowOutcome, needsConfirmation: Boolean): Boolean {
        if (trade == null || trade.role != "seller" || outcome != EscrowOutcome.RELEASE) return false
        val apiReleasing = trade.state == "settling" && trade.settling == "release"
        if (apiReleasing && !needsConfirmation) return false
        return !marks.warned(WarnKind.RELEASE, code) && !marks.confirmSkipped(ConfirmKind.RELEASE)
    }

    /** Web `ackWarning`: "It's in my account" (with the tick when [dontShow]); the release then goes on. */
    fun ack(dontShow: Boolean) {
        marks.setWarned(WarnKind.RELEASE, code)
        if (dontShow) marks.skipConfirm(ConfirmKind.RELEASE)
    }

    override fun toString(): String = "ReleaseWarnings"

    companion object {
        /** The sheet's copy for [trade]: this device's amounts ([xmr] "1.2500", [fiat] "412.50 USD") or null. */
        fun copyOf(trade: TradeViewDto, xmr: String?, fiat: String?): ReleaseWarningCopy = ReleaseWarningCopy(
            fiat = fiat,
            amount = xmr?.let { "$it XMR" },
            buyer = trade.counterparty.tradeTag.ifEmpty { trade.counterparty.displayName },
            methodName = PaymentCatalog.methods.firstOrNull { it.code.equals(trade.methodId, ignoreCase = true) }?.label ?: trade.methodId,
        )
    }
}
