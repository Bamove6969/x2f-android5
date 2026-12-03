package com.x2f.demo.core.repo

import com.x2f.demo.core.security.CosignDecision
import com.x2f.demo.core.security.EscrowOutcome
import com.x2f.demo.core.security.PayoutOutput
import com.x2f.demo.core.security.evaluateCosign
import com.x2f.demo.model.DemoChatMessage
import com.x2f.demo.model.DemoFixtures
import com.x2f.demo.model.DemoOffer
import com.x2f.demo.model.DemoTrade
import com.x2f.demo.model.EscrowStage
import com.x2f.demo.model.TradeSide
import java.util.Locale
import java.util.concurrent.atomic.AtomicInteger
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update

/**
 * StateFlow-backed repository managing marketplace browse offers and the user's own offers.
 */
class OffersRepository(
    initialOffers: List<DemoOffer> = DemoFixtures.offers,
    initialMyOffers: List<DemoOffer> = DemoFixtures.myOffers,
) {
    private val _browseOffers = MutableStateFlow(initialOffers)
    val browseOffers: StateFlow<List<DemoOffer>> = _browseOffers.asStateFlow()

    private val _myOffers = MutableStateFlow(initialMyOffers)
    val myOffers: StateFlow<List<DemoOffer>> = _myOffers.asStateFlow()

    /**
     * Filters active (non-paused) browse offers by trade side, optional payment method,
     * and free-text query matching trader name, payment method, or badges.
     */
    fun filterOffers(
        side: TradeSide,
        method: String?,
        query: String,
    ): List<DemoOffer> {
        val normalizedMethod = method?.trim()?.takeIf {
            it.isNotEmpty() && !it.equals("All", ignoreCase = true)
        }
        val normalizedQuery = query.trim()

        return _browseOffers.value.filter { offer ->
            if (offer.paused || offer.side != side) {
                return@filter false
            }
            if (normalizedMethod != null && !offer.method.equals(normalizedMethod, ignoreCase = true)) {
                return@filter false
            }
            if (normalizedQuery.isEmpty()) {
                return@filter true
            }
            offer.traderName.contains(normalizedQuery, ignoreCase = true) ||
                offer.method.contains(normalizedQuery, ignoreCase = true) ||
                offer.badges.any { it.contains(normalizedQuery, ignoreCase = true) }
        }
    }

    /**
     * Toggles the paused state of an offer in [myOffers], setting [DemoOffer.hiddenReason]
     * when paused and clearing it when resumed.
     */
    fun togglePauseOffer(offerId: String) {
        _myOffers.update { offers ->
            offers.map { offer ->
                if (offer.id == offerId) {
                    val nowPaused = !offer.paused
                    offer.copy(
                        paused = nowPaused,
                        hiddenReason = if (nowPaused) PAUSED_HIDDEN_REASON else null,
                    )
                } else {
                    offer
                }
            }
        }
    }

    /**
     * Publishes a new offer (or updates an existing one with the same ID) at the top of [myOffers].
     */
    fun publishOffer(offer: DemoOffer) {
        _myOffers.update { current ->
            listOf(offer) + current.filterNot { it.id == offer.id }
        }
    }

    /**
     * Replaces the current [browseOffers] feed with offers fetched from the live API.
     */
    fun replaceBrowseOffersFromApi(liveOffers: List<DemoOffer>) {
        _browseOffers.value = liveOffers
    }

    companion object {
        const val PAUSED_HIDDEN_REASON = "Paused by you — resume to list in Browse"
    }
}

/**
 * StateFlow-backed repository managing active/historical escrow trades and trade-room chat messages.
 */
class TradesRepository(
    initialTrades: List<DemoTrade> = DemoFixtures.tradeHistory,
    initialMessages: List<DemoChatMessage> = DemoFixtures.chatMessages,
) {
    private val tradeCounter = AtomicInteger(1000)

    private val _trades = MutableStateFlow(initialTrades)
    val trades: StateFlow<List<DemoTrade>> = _trades.asStateFlow()

    private val _messages = MutableStateFlow(initialMessages)
    val messages: StateFlow<List<DemoChatMessage>> = _messages.asStateFlow()

    /**
     * Creates a new escrow trade from [offer] and prepends it to [trades].
     */
    fun createTradeFromOffer(
        offer: DemoOffer,
        fiatCad: Double,
        xmrAmount: Double,
    ): DemoTrade {
        val seq = tradeCounter.incrementAndGet()
        val trade = DemoTrade(
            code = "X2F-$seq-NW",
            counterparty = offer.traderName,
            xmrAmount = String.format(Locale.US, "%.4f", xmrAmount),
            fiatAmount = String.format(Locale.US, "$%.2f CAD", fiatCad),
            paymentMethod = offer.method,
            stage = EscrowStage.SECURED,
            escrowAddress = DemoFixtures.initialTrade.escrowAddress,
            payoutAddress = DemoFixtures.initialTrade.payoutAddress,
            minutesLeft = 90,
            sellerSigned = false,
            buyerSigned = false,
            confirmations = 0,
            modStandby = true,
        )
        _trades.update { current -> listOf(trade) + current }
        return trade
    }

    /**
     * Updates the on-chain confirmation count for the trade matching [tradeCode].
     */
    fun advanceConfirmations(tradeCode: String, newConfirmations: Int) {
        val clamped = newConfirmations.coerceAtLeast(0)
        _trades.update { current ->
            current.map { trade ->
                if (trade.code == tradeCode) {
                    trade.copy(confirmations = clamped)
                } else {
                    trade
                }
            }
        }
    }

    /**
     * Transitions the trade matching [tradeCode] to [EscrowStage.PAID] unless already released.
     */
    fun markPaid(tradeCode: String) {
        _trades.update { current ->
            current.map { trade ->
                if (trade.code == tradeCode && trade.stage != EscrowStage.RELEASED) {
                    trade.copy(stage = EscrowStage.PAID)
                } else {
                    trade
                }
            }
        }
    }

    /**
     * Evaluates the on-device co-signing policy via [evaluateCosign] before transitioning
     * the trade to [EscrowStage.RELEASED]. Never transitions if the policy rejects.
     */
    fun attemptRelease(
        tradeCode: String,
        ownPayoutAddress: String,
        payoutPinned: Boolean,
    ): CosignDecision {
        val trade = _trades.value.firstOrNull { it.code == tradeCode }
            ?: return CosignDecision.Reject("trade-not-found")

        val xmr = trade.xmrAmount.toDoubleOrNull() ?: 0.0
        val atomicAmount = (xmr * PICONERO_PER_XMR).toLong()
        val outputs = listOf(
            PayoutOutput(
                address = trade.payoutAddress,
                atomicAmount = atomicAmount,
            ),
        )

        val decision = evaluateCosign(
            outcome = EscrowOutcome.RELEASE,
            ownRole = ROLE_BUYER,
            ownPayoutAddress = ownPayoutAddress,
            payoutPinned = payoutPinned,
            outputs = outputs,
            ruling = null,
            expectedTradeCode = trade.code,
            expectedEscrowAddress = trade.escrowAddress,
            firstRecordedWinner = null,
        )

        if (decision is CosignDecision.Allow) {
            _trades.update { current ->
                current.map { item ->
                    if (item.code == tradeCode) {
                        item.copy(
                            stage = EscrowStage.RELEASED,
                            sellerSigned = true,
                            buyerSigned = true,
                            minutesLeft = 0,
                        )
                    } else {
                        item
                    }
                }
            }
        }

        return decision
    }

    /**
     * Appends a non-blank chat message to [messages].
     */
    fun appendChatMessage(sender: String, body: String, isMe: Boolean) {
        val trimmed = body.trim()
        if (trimmed.isEmpty()) return
        val msg = DemoChatMessage(
            sender = sender,
            body = trimmed,
            time = "Now",
            isMe = isMe,
        )
        _messages.update { current -> current + msg }
    }

    companion object {
        private const val ROLE_BUYER = "buyer"
        private const val PICONERO_PER_XMR = 1_000_000_000_000.0
    }
}
