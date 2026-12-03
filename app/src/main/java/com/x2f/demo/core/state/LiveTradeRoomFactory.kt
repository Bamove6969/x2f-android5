package com.x2f.demo.core.state

import androidx.lifecycle.ViewModel
import androidx.lifecycle.ViewModelProvider
import com.x2f.demo.BuildConfig
import com.x2f.demo.core.crypto.Ed25519RulingVerifier
import com.x2f.demo.core.crypto.JcaEd25519RulingVerifier
import com.x2f.demo.core.escrow.EscrowWalletEngine
import com.x2f.demo.core.escrow.LocalEscrowStore
import com.x2f.demo.core.escrow.WalletEngineMode
import com.x2f.demo.core.escrow.asLocalEscrowVault
import com.x2f.demo.core.escrow.selectEscrowWalletEngine
import com.x2f.demo.core.network.KtorSseConnector
import com.x2f.demo.core.network.TradeListItemDto
import com.x2f.demo.core.network.X2fApiEndpoints
import com.x2f.demo.core.network.X2fCookieJar
import com.x2f.demo.core.network.X2fEventStream
import com.x2f.demo.core.security.KeystoreVault
import com.x2f.demo.core.security.PayoutPinStore
import com.x2f.demo.core.security.asPayoutPinVault
import com.x2f.demo.core.security.normalizeTradeCode
import kotlinx.coroutines.CoroutineScope

/*
 * Wiring for the live trade room (LiveTradeViewModel): one graph per process, owned by X2fAppViewModel.
 *
 *  - api:            the app's one X2fApiEndpoints (same cookie jar and server URL as every request).
 *  - events:         one X2fEventStream (`GET /v1/events`) for the process, started by the first room.
 *  - wallet:         selectEscrowWalletEngine(NATIVE_MONERO_JNI). Never the staging engine: it is debug
 *                    only and signs nothing real; the native engine fails closed when libx2f_monero.so is
 *                    not packaged.
 *  - escrow:         DeviceLiveTradeEscrowSource over LocalEscrowStore (KeystoreVault).
 *  - chat:           UnavailableLiveChatCodec (see LiveChatCodecs.kt for why).
 *  - modSigningPublic and the fee/payroll wallets: build config only, never the API (web: VITE_MOD_SIGNING_PUBLIC,
 *                    VITE_FEE_WALLET, VITE_PAYROLL_WALLET in apps/web/src/escrow/worker.ts).
 *  - payoutPins:     ONE PayoutPinStore(keystoreVault.asPayoutPinVault()) shared by every room.
 */

/** The pinned moderation key and X2F's wallets (build config). */
data class LiveTradeConfig(val modSigningPublicHex: String, val feeWallets: FeeWallets) {
    /** All three are set, and the key is 64 lower-case hex. Otherwise rulings and payouts fail closed in the room. */
    val complete: Boolean
        get() = MOD_KEY.matches(modSigningPublicHex) && feeWallets.feeWallet.isNotBlank() && feeWallets.payrollWallet.isNotBlank()

    override fun toString(): String = "LiveTradeConfig(complete=$complete)"

    companion object {
        private val MOD_KEY = Regex("^[0-9a-f]{64}$")

        /** From `-Px2f.modSigningPublic`, `-Px2f.feeWallet`, `-Px2f.payrollWallet` (empty when not given). */
        fun fromBuildConfig(): LiveTradeConfig = LiveTradeConfig(
            modSigningPublicHex = BuildConfig.X2F_MOD_SIGNING_PUBLIC.trim(),
            feeWallets = FeeWallets(BuildConfig.X2F_FEE_WALLET.trim(), BuildConfig.X2F_PAYROLL_WALLET.trim()),
        )
    }
}

/** True for a real trade code (`XXXX-XXXX-XXXX-XXXX`, Crockford base32); demo codes like `X2F-1001-NW` are not. */
fun isLiveTradeCode(code: String): Boolean = normalizeTradeCode(code) != null

/**
 * @param startStream starts the process's stream (idempotent); called whenever a room is made.
 * @param roomScope the rooms' scope; null uses each ViewModel's own viewModelScope (tests pass one).
 */
class LiveTradeGraph(
    val api: X2fApiEndpoints,
    val events: LiveTradeEventSource,
    val escrow: LiveTradeEscrowSource,
    val chatCodec: LiveChatCodec,
    val config: LiveTradeConfig,
    val payoutPins: PayoutPinStore,
    private val walletFactory: () -> EscrowWalletEngine = { selectEscrowWalletEngine(WalletEngineMode.NATIVE_MONERO_JNI) },
    private val rulingVerifier: Ed25519RulingVerifier = JcaEd25519RulingVerifier(),
    private val startStream: () -> Unit = {},
    private val roomScope: CoroutineScope? = null,
    private val onClose: () -> Unit = {},
) {
    /** One wallet engine for the process (native calls are serialised on one lane anyway). */
    val wallet: EscrowWalletEngine by lazy(walletFactory)

    /** A new room for [tradeCode]. Prefer [factory] from Compose so the room survives recomposition. */
    fun newRoom(tradeCode: String): LiveTradeViewModel {
        require(isLiveTradeCode(tradeCode)) { "not a trade code" }
        startStream()
        return LiveTradeViewModel(
            tradeCode = tradeCode,
            api = api,
            events = events,
            wallet = wallet,
            escrow = escrow,
            chatCodec = chatCodec,
            modSigningPublicHex = config.modSigningPublicHex,
            feeWallets = config.feeWallets,
            rulingVerifier = rulingVerifier,
            payoutPins = payoutPins,
            scope = roomScope,
        )
    }

    /** A [ViewModelProvider.Factory] for the room of [tradeCode]. */
    fun factory(tradeCode: String): ViewModelProvider.Factory = object : ViewModelProvider.Factory {
        override fun <T : ViewModel> create(modelClass: Class<T>): T {
            require(modelClass.isAssignableFrom(LiveTradeViewModel::class.java)) { "unknown ViewModel ${modelClass.name}" }
            @Suppress("UNCHECKED_CAST")
            return newRoom(tradeCode) as T
        }
    }

    /** The caller's trades (`GET /v1/trades`), up to [maxPages] pages. Throws X2fApiException. */
    suspend fun listTrades(maxPages: Int = 5): List<TradeListItemDto> {
        val out = mutableListOf<TradeListItemDto>()
        var cursor: String? = null
        var pages = 0
        do {
            val page = api.trades.list(cursor = cursor)
            out += page.trades
            cursor = page.next
        } while (cursor != null && ++pages < maxPages)
        return out
    }

    fun close() = onClose()

    override fun toString(): String = "LiveTradeGraph($config)"

    companion object {
        /**
         * Production wiring on the app's [vault], [api] and [cookies]. The stream runs in [streamScope]
         * (the app ViewModel's scope) and shares the server URL ([baseUrlProvider]) and cookie jar.
         */
        fun create(
            vault: KeystoreVault,
            api: X2fApiEndpoints,
            cookies: X2fCookieJar,
            baseUrlProvider: () -> String,
            streamScope: CoroutineScope,
            config: LiveTradeConfig = LiveTradeConfig.fromBuildConfig(),
        ): LiveTradeGraph {
            val streamClient = X2fEventStream.createHttpClient()
            val stream = X2fEventStream(KtorSseConnector(streamClient, baseUrlProvider, cookies::cookieHeaderFor))
            return LiveTradeGraph(
                api = api,
                events = stream.asLiveTradeEventSource(),
                escrow = DeviceLiveTradeEscrowSource(LocalEscrowStore(vault.asLocalEscrowVault())),
                chatCodec = UnavailableLiveChatCodec,
                config = config,
                payoutPins = PayoutPinStore(vault.asPayoutPinVault()),
                startStream = { stream.start(streamScope) },
                onClose = {
                    stream.stop()
                    streamClient.close()
                },
            )
        }
    }
}
