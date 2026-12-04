package com.x2f.demo.core.state

import androidx.lifecycle.ViewModel
import androidx.lifecycle.ViewModelProvider
import com.x2f.demo.BuildConfig
import com.x2f.demo.core.crypto.ChatSodium
import com.x2f.demo.core.crypto.Ed25519RulingVerifier
import com.x2f.demo.core.crypto.JcaEd25519RulingVerifier
import com.x2f.demo.core.escrow.EscrowWalletEngine
import com.x2f.demo.core.escrow.LocalEscrowStore
import com.x2f.demo.core.escrow.LocalEscrowVault
import com.x2f.demo.core.escrow.SignalsVault
import com.x2f.demo.core.escrow.asSignalsVault
import com.x2f.demo.core.escrow.NativeWalletPasswords
import com.x2f.demo.core.escrow.WalletEngineMode
import com.x2f.demo.core.escrow.asLocalEscrowVault
import com.x2f.demo.core.escrow.asNativeWalletPasswordVault
import com.x2f.demo.core.escrow.selectEscrowWalletEngine
import com.x2f.demo.core.network.KtorSseConnector
import com.x2f.demo.core.network.SseConnector
import com.x2f.demo.core.network.TradeListItemDto
import com.x2f.demo.core.network.X2fApiEndpoints
import com.x2f.demo.core.network.X2fCookieJar
import com.x2f.demo.core.network.X2fEventStream
import com.x2f.demo.core.security.KeystoreVault
import com.x2f.demo.core.security.PayoutPinStore
import com.x2f.demo.core.security.PayoutPinVault
import com.x2f.demo.core.security.asPayoutPinVault
import com.x2f.demo.core.security.normalizeTradeCode
import com.x2f.demo.model.DemoRoute
import io.ktor.http.Url
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel

/*
 * Wiring for the live trade room (LiveTradeViewModel): one graph per process, owned by X2fAppViewModel.
 *
 *  - api:            the app's one X2fApiEndpoints (same cookie jar and server URL as every request).
 *  - events:         one X2fEventStream (`GET /v1/events`) for the process, started by the first room.
 *  - wallet:         selectEscrowWalletEngine(NATIVE_MONERO_JNI). Never the staging engine: it is debug
 *                    only and signs nothing real; the native engine fails closed when libx2f_monero.so is
 *                    not packaged.
 *  - escrow:         DeviceLiveTradeEscrowSource over LocalEscrowStore (KeystoreVault).
 *  - chat:           ONE LiveTradeChatCodec over the vault for every room (one lock, one set of sessions):
 *                    ProtocolLiveChatCodec (envelope v2, byte-for-byte the web's) over ApiLiveChatSessionSource,
 *                    which registers the chat identity (seed in the vault), verifies the moderation
 *                    attestation against the build's modSigningPublic and gets or makes the signed key record
 *                    (LiveChatSessions.kt). A build without that key, or a graph without a chat vault, gets
 *                    UnavailableLiveChatCodec: chat stays off, never plaintext or demo lines.
 *  - modSigningPublic and the fee/payroll wallets: build config only, never the API (web: VITE_MOD_SIGNING_PUBLIC,
 *                    VITE_FEE_WALLET, VITE_PAYROLL_WALLET in apps/web/src/escrow/worker.ts).
 *  - payoutPins:     ONE PayoutPinStore(keystoreVault.asPayoutPinVault()) shared by every room.
 *  - rooms:          at most one live room runs at a time ([roomFor]): opening another trade cancels the
 *                    previous room's scope, so it stops collecting the stream and loading.
 */

/** The pinned moderation key and X2F's wallets (build config). */
data class LiveTradeConfig(val modSigningPublicHex: String, val feeWallets: FeeWallets, val relayUrl: String = "") {
    /** All three are set, and the key is 64 lower-case hex. Otherwise rulings and payouts fail closed in the room. */
    val complete: Boolean
        get() = MOD_KEY.matches(modSigningPublicHex) && feeWallets.feeWallet.isNotBlank() && feeWallets.payrollWallet.isNotBlank()

    /** [complete] and a relay URL is set: the device can run the escrow party (web VITE_RELAY_URL). */
    val escrowRunnable: Boolean
        get() = complete && relayUrl.startsWith("wss://")

    override fun toString(): String = "LiveTradeConfig(complete=$complete, escrowRunnable=$escrowRunnable)"

    companion object {
        private val MOD_KEY = Regex("^[0-9a-f]{64}$")

        /** From `-Px2f.modSigningPublic`, `-Px2f.feeWallet`, `-Px2f.payrollWallet` (empty when not given). */
        fun fromBuildConfig(): LiveTradeConfig = LiveTradeConfig(
            modSigningPublicHex = BuildConfig.X2F_MOD_SIGNING_PUBLIC.trim(),
            feeWallets = FeeWallets(BuildConfig.X2F_FEE_WALLET.trim(), BuildConfig.X2F_PAYROLL_WALLET.trim()),
            relayUrl = BuildConfig.X2F_RELAY_URL.trim(),
        )
    }
}

/** True for a real trade code (`XXXX-XXXX-XXXX-XXXX`, Crockford base32); demo codes like `X2F-1001-NW` are not. */
fun isLiveTradeCode(code: String): Boolean = normalizeTradeCode(code) != null

/** What the trade-room pane shows. */
sealed interface TradeRoomPane {
    /** Demo mode: the fixture room. */
    data object Demo : TradeRoomPane

    /** Live mode, no real trade picked yet (or a code that is not one): nothing, never the fixture room. */
    data object PickATrade : TradeRoomPane

    /** Live mode, but this build has no pinned moderation key or X2F wallets: no live room is opened. */
    data object UnconfiguredBuild : TradeRoomPane

    data class Live(val tradeCode: String) : TradeRoomPane
}

/** The trade-room pane for [liveMode], the picked live [liveCode] and this build's [config]. */
fun tradeRoomPaneOf(liveMode: Boolean, liveCode: String?, config: LiveTradeConfig): TradeRoomPane = when {
    !liveMode -> TradeRoomPane.Demo
    liveCode == null || !isLiveTradeCode(liveCode) -> TradeRoomPane.PickATrade
    !config.complete -> TradeRoomPane.UnconfiguredBuild
    else -> TradeRoomPane.Live(liveCode)
}

/** Live API rows the list may show: real trade codes only, each code once (first row wins). */
fun liveTradeRows(rows: List<TradeListItemDto>): List<TradeListItemDto> =
    rows.filter { isLiveTradeCode(it.code) }.distinctBy { normalizeTradeCode(it.code) }

/**
 * The route whose FLAG_SECURE rule applies: in live mode the trades list (real codes, counterparties and
 * amounts) and the quotes, fixed and flexible (where the live trade start runs: the picked wallet, the new
 * trade's code and deal, LiveTradeStartScreen), are as sensitive as the room; otherwise [route] as given.
 */
fun liveSecureRoute(route: DemoRoute, liveMode: Boolean): DemoRoute =
    if (liveMode && route in LIVE_SECURE_ROUTES) DemoRoute.TRADE_ROOM else route

private val LIVE_SECURE_ROUTES = setOf(DemoRoute.MY_TRADES, DemoRoute.OFFER_QUOTE, DemoRoute.FLEX_OFFER_QUOTE)

/** Whether [cookies] holds a trader session for [serverUrl] (the cookie's name only; never its value). */
fun hasTraderSession(cookies: X2fCookieJar, serverUrl: String): Boolean {
    val url = runCatching { Url(serverUrl.trim().trimEnd('/') + "/v1/trades") }.getOrNull() ?: return false
    return TRADER_SESSION_COOKIE in cookies.cookieNames(url)
}

private const val TRADER_SESSION_COOKIE = "__Host-x2f_session"

/**
 * @param startStream starts the process's stream (idempotent); called whenever a room is made.
 * @param newRoomScope a fresh scope for one room; null uses each ViewModel's own viewModelScope ([factory] only).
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
    private val newRoomScope: (() -> CoroutineScope)? = null,
    private val onClose: () -> Unit = {},
    /** The process's escrow runs (null: this build or graph runs no escrow party; rooms then show none). */
    val escrowRuns: LiveEscrowRuntime? = null,
    /** The one LocalEscrowStore the room and the runtime share; the trade start records into it (null: no start). */
    private val confirmedStore: LocalEscrowStore? = null,
    /** The trade start's escrow hand-off (default: [escrowRuns]' starter; tests pass their own). */
    private val starterOf: (LiveEscrowRuntime?) -> TradeEscrowStarter? = { it?.starter() },
) {
    /** The live trade start's hand-off to the escrow runtime, or null when no party can run here. */
    val tradeStarter: TradeEscrowStarter? get() = starterOf(escrowRuns)

    private class Start(val vm: LiveTradeStartViewModel, val scope: CoroutineScope?)

    private var currentStart: Start? = null

    /** The open live trade start, if any (it survives recomposition and rotation, as the graph does). */
    @get:Synchronized
    val tradeStart: LiveTradeStartViewModel? get() = currentStart?.vm

    /**
     * The live trade start for a Trade tap: a new flow (one take per flow), replacing a resting one; null when
     * this graph has no escrow store to record into. Its escrow hand-off is [tradeStarter] (null: the flow
     * stays Unavailable). While the open flow [LiveTradeStartViewModel.mustKeep] (a take in flight, a record
     * not stored yet) it is returned as it is, never replaced: its take() then refuses, so a second Trade
     * (after leaving through the bottom bar, the logo or the directory) sends no second take
     * (web quoteKept.ts / useTake `busy`).
     */
    @Synchronized
    fun openTradeStart(): LiveTradeStartViewModel? {
        check(!closed) { "closed" }
        val store = confirmedStore ?: return null
        currentStart?.let { if (it.vm.mustKeep) return it.vm }
        releaseTradeStart()
        val scope = newRoomScope?.invoke()
        val vm = LiveTradeStartViewModel(api.asTradeStartApi(), store, tradeStarter, config.complete, scope)
        currentStart = Start(vm, scope)
        return vm
    }

    /**
     * Ends the open trade start (handed to the room, back to the quote, or the session changed): it is no
     * longer [tradeStart] at once. A resting flow's scope is cancelled now; a busy one finishes the step it
     * already sent (a locked take's record is stored) and its scope is cancelled after
     * ([LiveTradeStartViewModel.release]), so no take or putConfirmed is ever cut off partway.
     */
    @Synchronized
    fun releaseTradeStart() {
        val start = currentStart ?: return
        currentStart = null
        start.vm.release { start.scope?.cancel() }
    }

    private var session: String? = null

    /**
     * The live session the open room and trade start belong to ([key]: mode, server, session, account).
     * When it changes, both are released and true is returned (the caller drops its trade code). The graph
     * outlives the Activity, so a recreation (uiMode, locale, font scale) binds the same key and keeps them.
     */
    @Synchronized
    fun bindSession(key: String): Boolean {
        val previous = session
        session = key
        if (previous == null || previous == key) return false
        releaseRoom()
        releaseTradeStart()
        return true
    }

    /** One wallet engine for the process (native calls are serialised on one lane anyway). */
    val wallet: EscrowWalletEngine by lazy(walletFactory)

    private class Room(val code: String, val vm: LiveTradeViewModel, val scope: CoroutineScope?)

    private var current: Room? = null
    private var closed = false

    /**
     * The one running room, for [tradeCode]: the same instance while the code stays the same (it survives
     * recomposition and rotation, as the graph lives in the app ViewModel); a new one for another code,
     * after cancelling the previous room's scope.
     */
    @Synchronized
    fun roomFor(tradeCode: String): LiveTradeViewModel {
        check(!closed) { "closed" }
        val code = normalizeTradeCode(tradeCode) ?: throw IllegalArgumentException("not a trade code")
        current?.let { if (it.code == code) return it.vm }
        releaseRoom()
        val scope = newRoomScope?.invoke()
        return newRoom(code, scope).also { current = Room(code, it, scope) }
    }

    /** Stops the running room, if any (leaving live mode, or before another one starts). */
    @Synchronized
    fun releaseRoom() {
        current?.vm?.closeEscrow() // the room's escrow party stops (channel.stop()) with the room
        current?.scope?.cancel()
        current = null
    }

    /** A [ViewModelProvider.Factory] for a room of [tradeCode] on its own viewModelScope. */
    fun factory(tradeCode: String): ViewModelProvider.Factory = object : ViewModelProvider.Factory {
        override fun <T : ViewModel> create(modelClass: Class<T>): T {
            require(modelClass.isAssignableFrom(LiveTradeViewModel::class.java)) { "unknown ViewModel ${modelClass.name}" }
            @Suppress("UNCHECKED_CAST")
            return newRoom(tradeCode, null) as T
        }
    }

    private fun newRoom(tradeCode: String, scope: CoroutineScope?): LiveTradeViewModel {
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
            scope = scope,
            escrowRuns = escrowRuns,
        )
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

    /** Stops the running room and the stream; the graph makes no room afterwards. */
    @Synchronized
    fun close() {
        if (closed) return
        closed = true
        releaseRoom()
        releaseTradeStart()
        escrowRuns?.shutdown() // every run halts (party stopped, wallet closed); none starts for this graph again
        onClose()
    }

    override fun toString(): String = "LiveTradeGraph($config)"

    companion object {
        /** Production wiring on the app's [vault]: one PayoutPinStore and one escrow store over it. */
        fun create(
            vault: KeystoreVault,
            api: X2fApiEndpoints,
            cookies: X2fCookieJar,
            baseUrlProvider: () -> String,
            scope: CoroutineScope,
            config: LiveTradeConfig = LiveTradeConfig.fromBuildConfig(),
        ): LiveTradeGraph = create(
            vault.asPayoutPinVault(),
            vault.asLocalEscrowVault(),
            api,
            cookies,
            baseUrlProvider,
            scope,
            config,
            walletFactory = {
                selectEscrowWalletEngine(
                    WalletEngineMode.NATIVE_MONERO_JNI,
                    nativeWalletPasswords = NativeWalletPasswords(vault.asNativeWalletPasswordVault()),
                )
            },
            chatVault = vault.asLiveChatVault(),
            partyVault = vault.asSignalsVault(),
        )

        /**
         * Wiring on the given vaults. The stream runs in [scope] (the app ViewModel's) and shares the server
         * URL ([baseUrlProvider]) and cookie jar; each room runs in a child of [scope]. [connector] replaces
         * the stream's Ktor connector (tests); when null, its HTTP client is made here and closed by [close].
         * [chatVault] holds the chat identities, records and states (null: chat stays off); [chatClock]
         * and [chatSeed] are this device's clock and a new identity seed (tests pin them).
         */
        fun create(
            pinVault: PayoutPinVault,
            escrowVault: LocalEscrowVault,
            api: X2fApiEndpoints,
            cookies: X2fCookieJar,
            baseUrlProvider: () -> String,
            scope: CoroutineScope,
            config: LiveTradeConfig,
            connector: SseConnector? = null,
            walletFactory: () -> EscrowWalletEngine = { selectEscrowWalletEngine(WalletEngineMode.NATIVE_MONERO_JNI) },
            chatVault: LiveChatVault? = null,
            chatClock: () -> Long = System::currentTimeMillis,
            chatSeed: () -> ByteArray = { ChatSodium.randomBytes(32) },
            partyVault: SignalsVault? = null,
            transports: EscrowTransportFactory? = null,
        ): LiveTradeGraph {
            val wallet = lazy(walletFactory)
            val localStore = LocalEscrowStore(escrowVault) // one store (one lock) for the room and the runtime
            val pins = PayoutPinStore(pinVault)
            // The escrow party runs only with a complete build config, a relay and a durable vault (fail closed).
            val runtime = if (partyVault != null && config.complete && (transports != null || config.escrowRunnable)) {
                LiveEscrowRuntime(
                    EscrowRuntimeDeps(
                        api = api.asEscrowRuntimeApi(),
                        vault = partyVault,
                        localStore = localStore,
                        pins = pins,
                        engine = { wallet.value },
                        transports = transports ?: EscrowTransportFactory.relay(config.relayUrl),
                        modSigningPublicHex = config.modSigningPublicHex,
                        feeWallets = config.feeWallets,
                    ),
                    scope,
                )
            } else {
                null
            }
            val streamClient = if (connector == null) X2fEventStream.createHttpClient() else null
            val stream = X2fEventStream(connector ?: KtorSseConnector(streamClient!!, baseUrlProvider, cookies::cookieHeaderFor))
            return LiveTradeGraph(
                api = api,
                events = stream.asLiveTradeEventSource(),
                escrow = DeviceLiveTradeEscrowSource(localStore),
                chatCodec = LiveTradeChatCodec.over(api.chat, chatVault, config.modSigningPublicHex, chatClock, chatSeed),
                config = config,
                payoutPins = pins,
                walletFactory = { wallet.value },
                startStream = { stream.start(scope) },
                newRoomScope = { CoroutineScope(scope.coroutineContext + SupervisorJob(scope.coroutineContext[Job])) },
                escrowRuns = runtime,
                confirmedStore = localStore,
                onClose = {
                    stream.stop()
                    streamClient?.close()
                },
            )
        }
    }
}
