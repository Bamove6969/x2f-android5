package com.x2f.demo.core.state

import com.x2f.demo.core.network.PaymentProofRequest
import com.x2f.demo.core.network.X2fApiEndpoints
import com.x2f.demo.core.network.X2fApiException
import kotlinx.coroutines.CancellationException
import java.math.BigInteger

/*
 * The seller's proof of a `seller-sends-xmr` payment (an after-refund ruling: the escrow is already refunded, the
 * seller sends the trade's XMR back to the buyer by hand, then proves it): a port of Bamove6969/X2F
 * apps/web/src/screens/dispute/DisputeRuling.tsx `TxProofForm` and its rules (`isTxHex`, `isTxKeyHex` in rules.ts,
 * `sendPaymentProof` and `proofRefusalText` in api.ts, `sameAmount` and `proofDue` in DisputeRuling.tsx).
 *
 * The tx key is a secret of the seller's payment: it lives only in the form's memory (never rememberSaveable, so
 * never in a Bundle), goes only into the request body, and no type here prints it.
 */
object PaymentProofRules {
    private val TX_HEX = Regex("^[0-9a-f]{64}$")
    private val TX_KEY_HEX = Regex("^(?:[0-9a-f]{64}){1,17}$")
    private val DIGITS = Regex("^[0-9]+$")

    /** rules.ts isTxHex: a transaction ID, 64 lower-case hex. */
    fun isTxHex(s: String): Boolean = TX_HEX.matches(s)

    /** rules.ts isTxKeyHex: the main key, then one more per output for a subaddress payment (1 to 17 chunks of 64 hex). */
    fun isTxKeyHex(s: String): Boolean = TX_KEY_HEX.matches(s)

    /** TxProofForm: what is typed is trimmed and lower-cased before it is checked or sent. */
    fun normalize(s: String): String = s.trim().lowercase()

    /** TxProofForm `ready`: both fields hold what a wallet gives. */
    fun ready(hash: String, key: String): Boolean = isTxHex(normalize(hash)) && isTxKeyHex(normalize(key))

    /** DisputeRuling.tsx sameAmount: the attested amount equals the view's (digits only). */
    fun sameAmount(attested: BigInteger, viewAtomic: String): Boolean = DIGITS.matches(viewAtomic) && BigInteger(viewAtomic) == attested

    /**
     * DisputeRuling.tsx proofDue: the ruling orders the seller to send the XMR, this device is the seller, and the pay
     * target ([payTo]: the escrow run's restitution, from the attested terms and a statement verified here) exists and
     * its amount equals the amount the server checks a proof against ([viewAmountAtomic]). Otherwise no form: never one
     * that sends the seller to an address the API chose, nor one the server would refuse.
     */
    fun proofDue(outcome: String?, role: String?, payTo: Restitution?, viewAmountAtomic: String?): Boolean =
        outcome == "seller-sends-xmr" && role == "seller" && payTo != null && viewAmountAtomic != null && sameAmount(payTo.amountAtomic, viewAmountAtomic)

    /** TxProofForm: the line once the API took the proof. */
    fun sentText(status: String): String =
        if (status == "accepted") "Payment proven. Thank you." else "Proof sent. It counts once the payment has 10 confirmations; X2F checks it again by itself."

    /** api.ts proofRefusalText: the line for a refused proof (API codes); others as refusalText. */
    fun proofRefusalText(code: String?): String = when (code) {
        "proof-invalid" -> "That transaction ID and key do not show this amount paid to this address. Check both and send them again."
        "proof-replayed" -> "That transaction was used before, or was sent before this dispute opened. Send the proof of the payment you made for this ruling."
        "proof-pending" -> "Your earlier proof is still waiting for its confirmations."
        "too-late" -> "The time to send the proof has passed. A senior moderator now reviews the case."
        "node-unavailable" -> "The payment could not be checked right now. Try again in a moment."
        "proof-in-flight" -> "Your proof is still being sent."
        else -> refusalText(code)
    }

    /** api.ts refusalText. */
    fun refusalText(code: String?): String = when (code) {
        "too-early" -> "It's too early to open a dispute on this trade."
        "too-late" -> "The time for this has passed."
        "dispute-exists" -> "A dispute is already open on this trade."
        "wrong-state", "wrong-party" -> "This trade can't take that right now."
        else -> "Something went wrong. Try again in a moment."
    }
}

/** What sending a proof came to. [Sent.status]: `accepted` | `pending-confirmations`. */
sealed interface PaymentProofResult {
    data class Sent(val status: String) : PaymentProofResult {
        val text: String get() = PaymentProofRules.sentText(status)
    }

    /** Nothing was sent (the fields are not a tx ID and key), or the API refused it: [text] says why. */
    data class Refused(val code: String?, val text: String) : PaymentProofResult
}

/** The one call that sends a proof (`POST /v1/trades/:code/payment-proof`). */
fun interface PaymentProofSender {
    /** Returns the API's status; throws on a refusal. */
    suspend fun send(code: String, txHash: String, txKey: String): String
}

fun X2fApiEndpoints.asPaymentProofSender(): PaymentProofSender = PaymentProofSender { code, txHash, txKey ->
    trades.paymentProof(code, PaymentProofRequest(txHash, txKey)).status
}

object PaymentProofs {
    /**
     * api.ts sendPaymentProof with the form's checks: the fields are normalised and must be a tx ID and a tx key, or
     * nothing is sent; an answer other than `accepted` / `pending-confirmations` is a refusal (web ShapeError). Never
     * throws but for cancellation; a refusal's text is [PaymentProofRules.proofRefusalText].
     */
    suspend fun send(sender: PaymentProofSender, code: String, hash: String, key: String): PaymentProofResult {
        val h = PaymentProofRules.normalize(hash)
        val k = PaymentProofRules.normalize(key)
        if (!PaymentProofRules.isTxHex(h) || !PaymentProofRules.isTxKeyHex(k)) return PaymentProofResult.Refused("not-ready", PaymentProofRules.proofRefusalText(null))
        return try {
            val status = sender.send(code, h, k)
            if (status == "accepted" || status == "pending-confirmations") PaymentProofResult.Sent(status)
            else PaymentProofResult.Refused("bad-answer", PaymentProofRules.proofRefusalText(null))
        } catch (e: CancellationException) {
            throw e
        } catch (e: X2fApiException) {
            PaymentProofResult.Refused(e.error.code, PaymentProofRules.proofRefusalText(e.error.code))
        } catch (_: Exception) {
            PaymentProofResult.Refused(null, PaymentProofRules.proofRefusalText(null))
        }
    }
}
