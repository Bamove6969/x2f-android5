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
import com.x2f.demo.core.escrow.BackingUpVault
import com.x2f.demo.core.escrow.EscrowBackupUploader
import com.x2f.demo.core.escrow.NativeWalletPasswords
import com.x2f.demo.core.escrow.WalletEngineMode
import com.x2f.demo.core.escrow.asLocalEscrowVault
import com.x2f.demo.core.escrow.asNativeWalletPasswordVault
import com.x2f.demo.core.escrow.selectEscrowWalletEngine
import com.x2f.demo.core.escrow.selectLiveEscrowWalletEngine
import com.x2f.demo.core.escrow.EscrowDaemonConfig
import com.x2f.demo.core.escrow.SystemCaBundle
import com.x2f.demo.core.escrow.MoneroNetwork
import java.io.File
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
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeoutOrNull
import com.x2f.demo.core.escrow.ConfirmedTradeRecord
import com.x2f.demo.core.escrow.LocalEscrowException

/*
 * Wiring for the live trade room (LiveTradeViewModel): one graph per process, owned by X2fAppViewModel.
 *
 *  - api:            the app's one X2fApiEndpoints (same cookie jar and server URL as every request).
 *  - events:         one X2fEventStream (`GET /v1/events`) for the process, started by the first room.
 *  - wallet:         selectLiveEscrowWalletEngine: native wallet2 on the build's node proxy and network
 *                    (EscrowDaemonConfig, web VITE_NODE_PROXY_URL / VITE_MONERO_NETWORK). Never the staging engine: it is debug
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
data class LiveTradeConfig(
    val modSigningPublicHex: String,
    val feeWallets: FeeWallets,
    val relayUrl: String = "",
    /** X2F's node proxy and the Monero network (web VITE_NODE_PROXY_URL, VITE_MONERO_NETWORK); null: not configured. */
    val daemon: EscrowDaemonConfig? = null,
) {
    /** All three are set, and the key is 64 lower-case hex. Otherwise rulings and payouts fail closed in the room. */
    val complete: Boolean
        get() = MOD_KEY.matches(modSigningPublicHex) && feeWallets.feeWallet.isNotBlank() && feeWallets.payrollWallet.isNotBlank()

    /**
     * [complete], a relay URL and a daemon are set: the device can run the escrow party (web workerConfig: the
     * runtime never starts without VITE_RELAY_URL, VITE_NODE_PROXY_URL and VITE_MONERO_NETWORK).
     */
    val escrowRunnable: Boolean
        get() = complete && relayUrl.startsWith("wss://") && daemon != null

    override fun toString(): String = "LiveTradeConfig(complete=$complete, escrowRunnable=$escrowRunnable)"

    companion object {
        private val MOD_KEY = Regex("^[0-9a-f]{64}$")

        /**
         * From `-Px2f.modSigningPublic`, `-Px2f.feeWallet`, `-Px2f.payrollWallet`, `-Px2f.relayUrl`,
         * `-Px2f.nodeProxyUrl` and `-Px2f.moneroNetwork` (empty when not given). The parameters default to those
         * BuildConfig fields; tests pass their own values to check the plumbing.
         */
        fun fromBuildConfig(
            modSigningPublic: String = BuildConfig.X2F_MOD_SIGNING_PUBLIC,
            feeWallet: String = BuildConfig.X2F_FEE_WALLET,
            payrollWallet: String = BuildConfig.X2F_PAYROLL_WALLET,
            relayUrl: String = BuildConfig.X2F_RELAY_URL,
            nodeProxyUrl: String = BuildConfig.X2F_NODE_PROXY_URL,
            moneroNetwork: String = BuildConfig.X2F_MONERO_NETWORK,
        ): LiveTradeConfig = LiveTradeConfig(
            modSigningPublicHex = modSigningPublic.trim(),
            feeWallets = FeeWallets(feeWallet.trim(), payrollWallet.trim()),
            relayUrl = relayUrl.trim(),
            daemon = EscrowDaemonConfig.parse(nodeProxyUrl.trim(), moneroNetwork.trim()),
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

/** Who is signed in here, as far as this process knows (from the live auth phase: [liveAccountOf]). */
sealed interface LiveAccount {
    /** Nothing asked of the server yet (LiveAuthPhase.Unknown): may still resolve to any account. */
    data object Unresolved : LiveAccount

    /** No full session: logged out, or partway through a login or sign-up (every other phase). */
    data object NotSignedIn : LiveAccount

    /** A full session for the account with [tradeTag] (LiveAuthPhase.SignedIn). */
    data class Known(val tradeTag: String) : LiveAccount
}

/** The account of [phase]: only Unknown is unresolved, only SignedIn is an account, the rest are not signed in. */
fun liveAccountOf(phase: LiveAuthPhase): LiveAccount = when (phase) {
    LiveAuthPhase.Unknown -> LiveAccount.Unresolved
    is LiveAuthPhase.SignedIn -> LiveAccount.Known(phase.me.tradeTag)
    else -> LiveAccount.NotSignedIn
}

/**
 * The live session a room and a trade start belong to: [liveMode], [serverUrl], whether a trader
 * session cookie is held ([signedIn]), the account signed in here ([account]), and how many sign-in or
 * sign-up actions had begun ([signInAttempts], LiveAuthUiState.signInAttempts).
 */
data class LiveSessionKey(
    val liveMode: Boolean,
    val serverUrl: String,
    val signedIn: Boolean,
    val account: LiveAccount,
    val signInAttempts: Int = 0,
)

/**
 * The same session: mode, server and cookie unchanged, and the accounts compatible. Unresolved
 * matches Unresolved or a known account (a signed-in person who opens Sign in and is refreshed into
 * the same account goes Unknown → SignedIn(alice): no change). NotSignedIn matches only NotSignedIn:
 * reaching it (a 401 on the refresh, a logout, a login or onboarding stage) is a change, and so is
 * leaving it for an account, so account B never inherits account A's room or trade start. Two known
 * accounts match only when they are the same. An unresolved account matches only within the same sign-in
 * attempt count: a sign-in or sign-up begun since (Unknown → sign in → SignedIn(bob)) is a change even
 * when the LoggedOut it passes through was never seen here.
 */
fun sameLiveSession(a: LiveSessionKey, b: LiveSessionKey): Boolean =
    a.liveMode == b.liveMode && a.serverUrl == b.serverUrl && a.signedIn == b.signedIn && sameAccount(a, b)

private fun sameAccount(a: LiveSessionKey, b: LiveSessionKey): Boolean = when {
    a.account == LiveAccount.NotSignedIn || b.account == LiveAccount.NotSignedIn -> a.account == b.account
    a.account == LiveAccount.Unresolved || b.account == LiveAccount.Unresolved -> a.signInAttempts == b.signInAttempts
    else -> a.account == b.account
}

/** What a session bind means for the screen: drop the picked trade code, and the trade start to show. */
data class LiveSessionBinding(val dropTradeCode: Boolean, val tradeStart: LiveTradeStartViewModel?)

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
    /** The process's escrow runs (null: this build or graph runs no escrow party). */
    val escrowRuns: LiveEscrowRuntime? = null,
    /**
     * What the rooms open runs from: [escrowRuns], or (web RUNTIME_FAILED) a source whose every run is stopped
     * because the runtime cannot be made here; null: rooms show no run (a graph without a durable vault).
     */
    val runSource: EscrowRunSource? = escrowRuns,
    /** The one LocalEscrowStore the room and the runtime share; the trade start records into it (null: no start). */
    private val confirmedStore: LocalEscrowStore? = null,
    /** The trade start's escrow hand-off (default: [escrowRuns]' starter; tests pass their own). */
    private val starterOf: (LiveEscrowRuntime?) -> TradeEscrowStarter? = { it?.starter() },
    /** The first wait before storing a kept confirmed record again; it doubles up to [STORE_RETRY_MAX_MS]. */
    private val storeRetryMs: Long = STORE_RETRY_FIRST_MS,
    /** Runs in the store loop after it decided to end (tests hold it open there). */
    private val onStoreLoopExit: suspend () -> Unit = {},
    /** The seller's funding marks, one store for every room (KeystoreVault through the party vault in production). */
    private val fundMarks: FundMarkStore = FundMarkStore(),
    /** The trade marks and their local purge (TradeLocalMarks.kt); null: none (no self-destruct purge, no warnings kept). */
    val localMarks: TradeLocalMarks? = null,
) {
    private enum class StoreOutcome { Stored, Again, Refused }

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
        start.vm.release {
            start.scope?.cancel()
            // A take that locked but whose record could not be stored: the graph keeps the only copy.
            start.vm.unstoredRecord?.let(::keepUnstored)
        }
    }

    /*
     * Confirmed records a released flow could not store (StoreFailed). The web never loses this record:
     * storeConfirmed is best effort and the record also travels in memory with the navigation to the
     * room (confirmed.ts, useTake.tsx). Here the graph keeps it in memory for the process and stores it
     * again, with backoff, until the store takes it (whoever is signed in: it is keyed by its trade code
     * and the trade exists on the server). Opening a room stores it again at once ([retryUnstored]).
     */
    private val unstored = LinkedHashMap<String, ConfirmedTradeRecord>()

    /** Kept records the store refuses for good (CONFIRMED_DIFFERS, BAD_RECORD): held, never retried. */
    private val dead = LinkedHashMap<String, ConfirmedTradeRecord>()
    private val storeWake = Channel<Unit>(Channel.CONFLATED)

    /** The running store loop, or null. Set and cleared only under this graph's lock, so a record kept while the loop exits starts a new one. */
    private var storeRetry: Job? = null
    private var storeRetryScope: CoroutineScope? = null

    /** The trade codes whose confirmed record is kept in memory, not stored yet. */
    @get:Synchronized
    val unstoredCodes: Set<String> get() = unstored.keys.toSet()

    /** The trade codes whose kept record the store refused for good (held in memory, not retried). */
    @get:Synchronized
    val deadCodes: Set<String> get() = dead.keys.toSet()

    @Synchronized
    private fun keepUnstored(r: ConfirmedTradeRecord) {
        unstored[r.code] = r
        retryUnstored()
    }

    /** Stores the kept confirmed records again now (and keeps retrying with backoff until each is stored). */
    @Synchronized
    fun retryUnstored() {
        if (closed || unstored.isEmpty()) return
        val store = confirmedStore ?: return
        if (storeRetry != null) {
            storeWake.trySend(Unit)
            return
        }
        val scope = storeRetryScope ?: newRoomScope?.invoke()?.also { storeRetryScope = it } ?: return
        val graph = this
        storeRetry = scope.launch {
            var wait = storeRetryMs
            while (true) {
                val pending = synchronized(graph) { unstored.values.toList() }
                for (r in pending) {
                    val outcome = try {
                        store.putConfirmed(r)
                        StoreOutcome.Stored
                    } catch (e: CancellationException) {
                        throw e
                    } catch (e: LocalEscrowException) {
                        if (e.code in PERMANENT_STORE_ERRORS) StoreOutcome.Refused else StoreOutcome.Again
                    } catch (_: Exception) {
                        StoreOutcome.Again
                    }
                    if (outcome == StoreOutcome.Again) continue
                    synchronized(graph) {
                        if (unstored[r.code] === r) {
                            unstored.remove(r.code)
                            if (outcome == StoreOutcome.Refused) dead[r.code] = r
                        }
                    }
                }
                // The exit is decided and storeRetry cleared under the lock: a record kept after this
                // starts a new loop instead of waking this one as it ends.
                val done = synchronized(graph) { unstored.isEmpty().also { if (it) storeRetry = null } }
                if (done) {
                    onStoreLoopExit()
                    return@launch
                }
                withTimeoutOrNull(wait) { storeWake.receive() }
                wait = minOf(wait * 2, STORE_RETRY_MAX_MS)
            }
        }
    }

    private var session: LiveSessionKey? = null

    /**
     * The live session the open room and trade start belong to. When it changes ([sameLiveSession] false),
     * both are released and true is returned (the caller drops its trade code). The graph outlives the
     * Activity, so a recreation (uiMode, locale, font scale) binds the same key and keeps them.
     */
    @Synchronized
    fun bindSession(key: LiveSessionKey): Boolean {
        val previous = session
        // After process death the graph is new (previous == null) and holds no room or flow; the saved
        // trade code is kept, and its room reopens from the stored record.
        if (previous == null || sameLiveSession(previous, key)) {
            // An unresolved account keeps the one known before (alice → Unknown → bob is a change).
            session = if (key.account == LiveAccount.Unresolved && previous != null) key.copy(account = previous.account) else key
            return false
        }
        session = key
        memberSeen = false
        releaseRoom()
        releaseTradeStart()
        return true
    }

    /** This live session was seen as a team member's ([roomKind]); cleared when the session changes ([bindSession]). */
    private var memberSeen = false

    /**
     * Which room a live trade opens for [phase] ([liveRoomKindOf]), remembering a member's session until the session
     * changes, so a phase passed through on the way out (or a re-read's Unknown) never builds the owner's room.
     */
    @Synchronized
    fun roomKind(phase: LiveAuthPhase): LiveRoomKind {
        if (phase is LiveAuthPhase.SignedIn && memberOf(phase.me) != null) memberSeen = true
        return liveRoomKindOf(phase, memberSeen)
    }

    /** [bindSession], then the flow the screen shows now ([LiveSessionBinding]); what MainActivity applies. */
    fun rebind(key: LiveSessionKey): LiveSessionBinding {
        val changed = bindSession(key)
        return LiveSessionBinding(dropTradeCode = changed, tradeStart = tradeStart)
    }

    /** One wallet engine for the process (native calls are serialised on one lane anyway). */
    val wallet: EscrowWalletEngine by lazy(walletFactory)

    private class Room(val code: String, val vm: LiveTradeViewModel, val scope: CoroutineScope?)

    private var current: Room? = null
    private var closed = false

    /**
     * The room for [tradeCode] under [phase] ([roomKind], so a member's session stays one): the owner's room ([roomFor]) only for a
     * full session that is not a member's, the member's ([memberRoomFor]) for a member's, and nothing at
     * all otherwise: no stored record retried, no escrow run, no stream.
     */
    @Synchronized // the kind and the room in one step: a member seen in between never reaches [roomFor]'s refusal
    fun openRoom(tradeCode: String, phase: LiveAuthPhase): LiveRoomOpen = when (roomKind(phase)) {
        LiveRoomKind.WAIT -> LiveRoomOpen.Wait
        LiveRoomKind.NONE -> LiveRoomOpen.None
        LiveRoomKind.MEMBER -> LiveRoomOpen.Member(memberRoomFor(tradeCode))
        LiveRoomKind.OWNER -> LiveRoomOpen.Owner(roomFor(tradeCode))
    }

    /**
     * The one running room, for [tradeCode]: the same instance while the code stays the same (it survives
     * recomposition and rotation, as the graph lives in the app ViewModel); a new one for another code,
     * after cancelling the previous room's scope. Refused ([OwnerRoomRefused]) on a member's session ([roomKind] saw
     * one, or [memberRoomFor] opened), whoever asks: the owner's escrow never opens there, even past [openRoom].
     */
    @Synchronized
    fun roomFor(tradeCode: String): LiveTradeViewModel {
        check(!closed) { "closed" }
        if (memberSeen) throw OwnerRoomRefused()
        val code = normalizeTradeCode(tradeCode) ?: throw IllegalArgumentException("not a trade code")
        retryUnstored() // a kept record is stored again before the room's escrow looks for it
        current?.let { if (it.code == code) return it.vm }
        releaseRoom()
        val scope = newRoomScope?.invoke()
        return newRoom(code, scope).also { current = Room(code, it, scope) }
    }

    /** Stops the running room, if any (leaving live mode, or before another one starts), the member's room too. */
    @Synchronized
    fun releaseRoom() {
        current?.vm?.closeEscrow() // the room's escrow party stops (channel.stop()) with the room
        current?.scope?.cancel()
        current = null
        currentMember?.scope?.cancel()
        currentMember = null
    }

    private class MemberRoom(val code: String, val vm: MemberTradeRoomModel, val scope: CoroutineScope?)

    private var currentMember: MemberRoom? = null

    /**
     * The one running room of a team member's session, for [tradeCode] (web TradeRoom `MemberRoom`): the same
     * instance while the code stays the same, a new one for another code. Opening it stops the owner's room, if
     * any, and it never touches the escrow: no run is opened, no record stored, no wallet made.
     */
    @Synchronized
    fun memberRoomFor(tradeCode: String): MemberTradeRoomModel {
        check(!closed) { "closed" }
        val code = normalizeTradeCode(tradeCode) ?: throw IllegalArgumentException("not a trade code")
        memberSeen = true
        currentMember?.let { if (it.code == code) return it.vm }
        releaseRoom()
        startStream()
        val scope = newRoomScope?.invoke()
        // web memberKey.ts deviceHolds: a read of this device's escrow store (no escrow runs in the member room).
        val store = confirmedStore
        val vm = MemberTradeRoomModel(code, api.asMemberTradeRoomApi(), events, scope, holds = { c -> store?.read(c) != null })
        currentMember = MemberRoom(code, vm, scope)
        return vm
    }

    /** A [ViewModelProvider.Factory] for a room of [tradeCode] on its own viewModelScope. */
    fun factory(tradeCode: String): ViewModelProvider.Factory = object : ViewModelProvider.Factory {
        override fun <T : ViewModel> create(modelClass: Class<T>): T {
            require(modelClass.isAssignableFrom(LiveTradeViewModel::class.java)) { "unknown ViewModel ${modelClass.name}" }
            if (synchronized(this@LiveTradeGraph) { memberSeen }) throw OwnerRoomRefused()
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
            escrowRuns = runSource,
            fundMarks = fundMarks,
            localMarks = localMarks,
            reviewApi = api.asTradeReviewApi(),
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
        releaseRoom()
        releaseTradeStart()
        closed = true
        storeRetryScope?.cancel()
        escrowRuns?.shutdown() // every run halts (party stopped, wallet closed); none starts for this graph again
        onClose()
    }

    override fun toString(): String = "LiveTradeGraph($config)"

    companion object {
        const val STORE_RETRY_FIRST_MS = 2_000L
        const val STORE_RETRY_MAX_MS = 60_000L

        /** Store refusals no retry can change: another record is stored for the code, or this one is malformed. */
        private val PERMANENT_STORE_ERRORS = setOf(LocalEscrowException.CONFIRMED_DIFFERS, LocalEscrowException.BAD_RECORD)

        /** Production wiring on the app's [vault]: one PayoutPinStore and one escrow store over it. */
        fun create(
            vault: KeystoreVault,
            api: X2fApiEndpoints,
            cookies: X2fCookieJar,
            baseUrlProvider: () -> String,
            scope: CoroutineScope,
            /** Where the platform CA bundle for an https node proxy is written ([SystemCaBundle]). */
            caDir: File,
            config: LiveTradeConfig = LiveTradeConfig.fromBuildConfig(),
            /**
             * The escrow-key backup's uploader (EscrowBackupService): every write to a trade's escrow entries schedules
             * its backup (web withBackup). Null: no backups.
             */
            backupUploader: (() -> EscrowBackupUploader?)? = null,
            /** More stores' deleters for the trade's local purge, by name ([TradeLocalMarks.registerLocalPurge]). */
            localPurges: Map<String, suspend (String) -> Unit> = emptyMap(),
        ): LiveTradeGraph {
            // One vault for the escrow store and the runtime's stores, backing a trade up after each saved entry.
            val escrowEntries = backupUploader?.let { BackingUpVault(vault.asSignalsVault(), it) }
            return create(
            vault.asPayoutPinVault(),
            escrowEntries ?: vault.asLocalEscrowVault(),
            api,
            cookies,
            baseUrlProvider,
            scope,
            config,
            walletFactory = {
                selectLiveEscrowWalletEngine(
                    daemon = config.daemon,
                    passwords = NativeWalletPasswords(vault.asNativeWalletPasswordVault()),
                    caFile = { SystemCaBundle.write(caDir) },
                )
            },
            chatVault = vault.asLiveChatVault(),
            partyVault = escrowEntries ?: vault.asSignalsVault(),
            marksVault = vault.asLocalMarksVault(),
            localPurges = localPurges,
        )
        }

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
            /** The trade marks' vault (null: no marks, no local purge). */
            marksVault: LocalMarksVault? = null,
            /** More stores' deleters for the trade's local purge, by name (needs [marksVault]). */
            localPurges: Map<String, suspend (String) -> Unit> = emptyMap(),
        ): LiveTradeGraph {
            val chatCodec = LiveTradeChatCodec.over(api.chat, chatVault, config.modSigningPublicHex, chatClock, chatSeed)
            val wallet = lazy(walletFactory)
            val localStore = LocalEscrowStore(escrowVault) // one store (one lock) for the room and the runtime
            val pins = PayoutPinStore(pinVault)
            // The escrow party runs only with a complete build config, a relay, a node proxy and network, and a durable
            // vault (fail closed).
            val runnable = config.complete && (transports != null || config.escrowRunnable)
            val runtime = if (partyVault != null && runnable) {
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
                        // escrowRunnable has a daemon; only an injected transport (tests) can run without one.
                        network = config.daemon?.network ?: MoneroNetwork.MAINNET,
                        // Gap 9: the run registers the trade chat's identity through the graph's one chat codec.
                        prepareChat = (chatCodec as? LiveTradeChatCodec)?.let { api.tradeChatPreparer(it) },
                    ),
                    scope,
                )
            } else {
                null
            }
            // Web RUNTIME_FAILED: a durable vault but no runtime (no relay, node proxy or network, or no pinned key or
            // X2F wallets in this build): every confirmed trade shows a stopped escrow, never no escrow at all.
            val failed = if (runtime == null && partyVault != null) FailedEscrowRuns(localStore) else null
            // Web main.tsx `runConfirmedLocalPurge`: the trades whose self-destruct date passed while the app was closed.
            val marks = marksVault?.let(::TradeLocalMarks)?.also { m ->
                // The web's purge drops the funding marks (`x2f.fund.*`) with its other per-trade keys.
                partyVault?.let { v -> m.registerLocalPurge("fund", fundMarksDeleter(v)) }
                localPurges.forEach { (name, del) -> m.registerLocalPurge(name, del) }
                scope.launch(kotlinx.coroutines.Dispatchers.IO) {
                    try {
                        m.runConfirmedLocalPurge(api.asLocalPurgeConfirm())
                    } catch (e: kotlinx.coroutines.CancellationException) {
                        throw e
                    } catch (_: Exception) {
                        // Kept: the next start or the trade room tries again.
                    }
                }
            }
            val streamClient = if (connector == null) X2fEventStream.createHttpClient() else null
            val stream = X2fEventStream(connector ?: KtorSseConnector(streamClient!!, baseUrlProvider, cookies::cookieHeaderFor))
            return LiveTradeGraph(
                api = api,
                events = stream.asLiveTradeEventSource(),
                escrow = DeviceLiveTradeEscrowSource(localStore),
                chatCodec = chatCodec,
                config = config,
                payoutPins = pins,
                walletFactory = { wallet.value },
                startStream = { stream.start(scope) },
                newRoomScope = { CoroutineScope(scope.coroutineContext + SupervisorJob(scope.coroutineContext[Job])) },
                escrowRuns = runtime,
                runSource = runtime ?: failed,
                confirmedStore = localStore,
                fundMarks = FundMarkStore(partyVault),
                onClose = {
                    stream.stop()
                    streamClient?.close()
                },
                localMarks = marks,
            )
        }
    }
}

/**
 * Web RUNTIME_FAILED (apps/web/src/escrow/failed.ts): the runs of a process whose escrow runtime could not be made (a
 * build without its config). Each trade this device confirmed gets a stopped escrow, `escrow-failed`, not retryable
 * (the same build would fail the same way), and every action is refused. A trade it did not confirm gets none.
 */
class FailedEscrowRuns(private val localStore: LocalEscrowStore) : EscrowRunSource {
    /**
     * Null only when this device confirmed no such trade (the room's "no run here", which lets the purge go on): a
     * vault that cannot be read right now (`unavailable`) is thrown, and the room asks again (PR #67 review B1).
     */
    override suspend fun open(code: String): EscrowRunHandle? {
        val c = normalizeTradeCode(code) ?: return null
        val rec = localStore.readConfirmed(c) ?: return null
        return Failed(rec.role)
    }

    override fun close(code: String) = Unit

    private class Failed(role: String) : EscrowRunHandle {
        override val status: kotlinx.coroutines.flow.StateFlow<EscrowRunStatus> =
            kotlinx.coroutines.flow.MutableStateFlow(runtimeFailed(role))

        override suspend fun act(action: EscrowRunAction) = throw EscrowRunRefused("escrow-failed")
    }

    override fun toString(): String = "FailedEscrowRuns"

    companion object {
        /** The stopped status of a trade whose escrow cannot run in this build. */
        fun runtimeFailed(role: String?): EscrowRunStatus = EscrowRunStatus(phase = EscrowRunPhase.ERROR, error = "escrow-failed", retryable = false, role = role)
    }
}

/**
 * The owner's room was asked for on a team member's session ([LiveTradeGraph.roomFor], [LiveTradeGraph.factory]): refused,
 * so the owner's escrow (run, wallet, stored record) never opens there. [LiveTradeGraph.openRoom] never meets it.
 */
class OwnerRoomRefused : IllegalStateException("a member's session: the owner's room is refused")
