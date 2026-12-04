package com.x2f.demo.core.state

import com.x2f.demo.core.crypto.ChatRole
import com.x2f.demo.core.escrow.SignalType
import com.x2f.demo.core.network.TradeViewDto

/*
 * The escrow run's side of the seller's refund (web escrow/runtime.ts act `build-refund` and `signal`):
 * [TradeEscrowRun] calls these from its act; they decide, the run applies.
 */
object SellerRefundRuntime {
    /** The user signals the `signal` action takes (web `Exclude<UserSignal, 'trade.paid'>`). */
    private val USER_SIGNALS = setOf(SignalType.CANCEL, SignalType.EXTEND, SignalType.REFUND_REQUEST)

    /**
     * Web act `build-refund`: the kind is `lapse-refund` on a lapsed trade, else `auto-refund`, and the view must
     * support it now (web `fresh(kind)`: `auto-refund` only while settling as `auto-refund`, the seller's cancel).
     * Null: the trade does not allow a refund now (nothing is recorded).
     */
    fun buildRefundKind(v: TradeViewDto): String? {
        val kind = if (v.state == "lapsed") "lapse-refund" else "auto-refund"
        return kind.takeIf { TradeEscrowRun.viewSupports(it, v) }
    }

    /** Web act `signal`: null when [type] may be sent by [role] now; else the refusal code. `trade.paid` has its own action. */
    fun signalRefusal(type: SignalType, role: ChatRole): String? = when {
        type == SignalType.PAID -> "use-paid-action"
        type !in USER_SIGNALS -> "not-a-user-signal"
        role !in type.senders -> "wrong-party"
        else -> null
    }
}
