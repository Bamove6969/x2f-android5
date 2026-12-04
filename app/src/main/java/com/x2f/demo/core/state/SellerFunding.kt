package com.x2f.demo.core.state

import com.x2f.demo.core.escrow.SignalsVault
import com.x2f.demo.core.network.TradeViewDto
import com.x2f.demo.core.security.normalizeTradeCode
import java.math.BigInteger

/*
 * The seller's escrow funding, the pure part (web apps/web/src/screens/trade/TradeFund.tsx, fund.ts, seams.ts
 * `verifiedFunding` / `amountToSend` / `integrityFailed`, packages/trade moneroUri.ts, SetupStatus.tsx
 * `sellerMayWalkAway`).
 *
 * The amount to fund is ONLY the escrow run's [SellerFundingFacts]: escrowPlan over the attested deal this device
 * verified (which equals the deal it confirmed at take) plus its attested lien recovery and owed fee. The API's
 * `funding.sellerFundsAtomic` and `funding.escrowAddress` are only compared with the device's; a difference is an
 * integrity failure and nothing to fund is shown. The API's `funding.uri` is never used: the `monero:` link and QR
 * code are built here from the device's own address and amount.
 */

private val ATOMIC = BigInteger("1000000000000")
private val PLAIN_ATOMIC = Regex("^[0-9]{1,30}$")
private val BASE58 = Regex("^[1-9A-HJ-NP-Za-km-z]+$")

/** fund.ts `exactXmr`: atomic units as decimal XMR, trailing zeros trimmed (what the link and "Copy amount" carry). */
fun exactXmr(atomic: BigInteger): String {
    require(atomic.signum() >= 0) { "amount must not be negative" }
    val whole = atomic / ATOMIC
    val frac = (atomic % ATOMIC).toString().padStart(12, '0').trimEnd('0')
    return if (frac.isEmpty()) whole.toString() else "$whole.$frac"
}

/**
 * moneroUri.ts `moneroUri` as TradeFund's `safeUri`: null (nothing to fund with) for an address with any character outside
 * the base58 alphabet (it could smuggle URI parameters) or an amount that is not positive. This checks characters only,
 * not the address. The address passed here is only ever the run's committed one: derived by this device's own wallet
 * (make_multisig), confirmed by both peers, and checked by EscrowAddressCheck (standard address of the build's network,
 * its length, prefix and base58 characters, and not one of the payout addresses) before the run reports it. Neither
 * place verifies the base58 checksum.
 */
fun moneroUriOrNull(address: String, amountAtomic: BigInteger): String? {
    if (!BASE58.matches(address) || amountAtomic.signum() <= 0) return null
    return "monero:$address?tx_amount=${exactXmr(amountAtomic)}"
}

/** seams.ts `VerifiedFunding`: the device's address and amount to fund, and what the device itself has seen arrive. */
data class VerifiedFunding(val address: String, val fundsAtomic: BigInteger, val receivedAtomic: BigInteger?) {
    override fun toString(): String = "VerifiedFunding(fundsAtomic=$fundsAtomic)"
}

/**
 * seams.ts `integrityFailed`: the trade must not be funded from this device. The run's own integrity codes; an API
 * escrow address other than the one this device derived; an API received or funding amount that is not a plain amount
 * (parseTradeView refuses both on the web); and,
 * once the run knows its funding, an API poster or amount other than the device's. A seller run that has its address
 * but no funding (a plan this device refuses) fails too.
 */
fun fundingIntegrityFailed(run: EscrowRunView?, trade: TradeViewDto): Boolean {
    // The web's parseTradeView refuses a view whose `receivedAtomic` is not a plain amount (no screen, nothing to
    // fund); here it is an integrity failure, so no address, link or QR code can show for it.
    if (!PLAIN_ATOMIC.matches(trade.receivedAtomic)) return true
    run ?: return false
    if (run.error == "participants-mismatch" || run.error == "deal-mismatch") return true
    val theirs = trade.funding?.escrowAddress
    if (theirs != null && run.escrowAddress != null && theirs != run.escrowAddress) return true
    val f = trade.funding ?: return false
    if (!PLAIN_ATOMIC.matches(f.sellerFundsAtomic)) return true
    val mine = run.sellerFunding
    if (mine == null) return run.escrowAddress != null && trade.role == "seller"
    return trade.poster != mine.poster || BigInteger(f.sellerFundsAtomic) != mine.fundsAtomic
}

/**
 * seams.ts `verifiedFunding`: the funding this device verified and may show, or null. Only once the run is ready with
 * its own committed address and its own funding, with no error, and only when the API's address and amount are
 * exactly the device's. The address and amount returned are the device's.
 */
fun verifiedFunding(run: EscrowRunView?, trade: TradeViewDto): VerifiedFunding? {
    run ?: return null
    if (run.phase != EscrowRunPhase.READY || run.error != null) return null
    val address = run.escrowAddress ?: return null
    val mine = run.sellerFunding ?: return null
    if (trade.funding == null || fundingIntegrityFailed(run, trade)) return null
    if (mine.fundsAtomic.signum() <= 0) return null
    return VerifiedFunding(address, mine.fundsAtomic, run.receivedAtomic)
}

/**
 * seams.ts `amountToSend`: what the link, QR code and "Copy amount" carry now. The whole funding while nothing has
 * arrived; the remainder once THIS device has seen part of it; null (address only) while the API reports a payment
 * this device has not seen, or once the device's reading covers the funding. The API's figure never sets the amount.
 */
fun amountToSend(fundsAtomic: BigInteger, deviceReceivedAtomic: BigInteger?, apiReceivedAtomic: BigInteger): BigInteger? {
    val mine = deviceReceivedAtomic
    if (mine != null && apiReceivedAtomic > mine) return null
    if (mine != null && mine.signum() > 0) return if (mine < fundsAtomic) fundsAtomic - mine else null
    if (apiReceivedAtomic.signum() > 0 && apiReceivedAtomic < fundsAtomic) return null
    return fundsAtomic
}

private fun atomicOf(s: String?): BigInteger? = s?.takeIf { PLAIN_ATOMIC.matches(it) }?.let(::BigInteger)

/** fund.ts `isFunded`: the API says the full amount is seen (any confirmations), or the trade is past funding. */
fun apiSaysFunded(trade: TradeViewDto): Boolean {
    if (trade.state != "setup" && trade.state != "funding") return true
    val target = atomicOf(trade.funding?.sellerFundsAtomic) ?: return false
    val received = atomicOf(trade.receivedAtomic) ?: return false
    return received >= target
}

/**
 * fund.ts `fundedForGood`: whether the `funded` mark may be set for good, only from CONFIRMED coins (this device's
 * confirmed balance covering its funding, the API with >= 1 confirmation, or a state past funding).
 */
fun fundedForGood(trade: TradeViewDto, deviceConfirmedAtomic: BigInteger?, deviceFundsAtomic: BigInteger?): Boolean {
    if (deviceConfirmedAtomic != null && deviceFundsAtomic != null && deviceFundsAtomic.signum() > 0 && deviceConfirmedAtomic >= deviceFundsAtomic) return true
    if (!apiSaysFunded(trade)) return false
    return trade.confirmations >= 1 || (trade.state != "setup" && trade.state != "funding")
}

/**
 * SetupStatus.tsx `sellerMayWalkAway` (machine.ts `walk-away`): in `setup`, or in `funding` before "Fund escrow" was
 * recorded and before any coins were seen. After that the seller can only propose a cancel.
 */
fun sellerMayWalkAway(trade: TradeViewDto): Boolean {
    if (trade.state == "setup") return true
    return trade.state == "funding" && trade.fundStartedAt == null && trade.receivedAtomic == "0" && trade.fundingSeenAt == null
}

/** fund.ts `WALLET_NAMES` (apps/api wallets WALLET_APPS as the boards name them). */
private val WALLET_NAMES = mapOf(
    "cake" to "Cake Wallet",
    "edge" to "Edge",
    "feather" to "Feather",
    "monerujo" to "Monerujo",
    "stack" to "Stack Wallet",
    "monero-gui-cli" to "Monero GUI",
    "ledger-trezor" to "your hardware wallet",
)

/** fund.ts `walletName`: "Cake Wallet", or "your wallet" for Other or an unknown app. */
fun walletName(app: String?): String = app?.let { WALLET_NAMES[it] } ?: "your wallet"

// ---------------------------------------------------------------------------------------------
// The funding guard's memory (fund.ts FundMark)
// ---------------------------------------------------------------------------------------------

/** fund.ts `FundMark`: the hold opened the wallet (once per trade); the funding was confirmed (address never again). */
enum class FundMark(val key: String) { OPENED("opened"), FUNDED("funded") }

/**
 * fund.ts `hasFundMark` / `setFundMark`: kept per trade code. Marks set in this process are always remembered in
 * memory; [vault] (KeystoreVault through [SignalsVault]) keeps them across restarts. A vault that throws falls back to
 * memory, as the web's localStorage does.
 */
class FundMarkStore(private val vault: SignalsVault? = null) {
    private val memory = java.util.concurrent.ConcurrentHashMap<String, Boolean>()

    private fun key(code: String, mark: FundMark): String? = normalizeTradeCode(code)?.let { "$KEY_PREFIX${mark.key}.$it" }

    fun has(code: String, mark: FundMark): Boolean {
        val k = key(code, mark) ?: return false
        if (memory[k] == true) return true
        return try {
            vault?.read(k) == "1"
        } catch (_: Exception) {
            false
        }
    }

    fun set(code: String, mark: FundMark) {
        val k = key(code, mark) ?: return
        memory[k] = true
        try {
            vault?.write(k, "1")
        } catch (_: Exception) {
            // Memory above still guards this process.
        }
    }

    override fun toString(): String = "FundMarkStore"

    companion object {
        const val KEY_PREFIX = "x2f.fund."
    }
}
