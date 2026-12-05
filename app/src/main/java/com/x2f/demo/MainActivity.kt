package com.x2f.demo

import android.os.Bundle
import androidx.activity.ComponentActivity
import androidx.activity.compose.BackHandler
import androidx.activity.compose.setContent
import androidx.lifecycle.viewModelScope
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.List
import androidx.compose.material.icons.filled.AddCircle
import androidx.compose.material.icons.filled.Home
import androidx.compose.material.icons.filled.Lock
import androidx.compose.material.icons.filled.Menu
import androidx.compose.material.icons.filled.Search
import androidx.compose.material.icons.filled.Settings
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.Icon
import androidx.compose.material3.ModalBottomSheet
import androidx.compose.material3.NavigationBar
import androidx.compose.material3.NavigationBarItem
import androidx.compose.material3.NavigationBarItemDefaults
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.OutlinedTextFieldDefaults
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.rememberModalBottomSheetState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableStateListOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.runtime.saveable.Saver
import androidx.compose.runtime.saveable.listSaver
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.snapshots.SnapshotStateList
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.x2f.demo.model.DemoFixtures
import com.x2f.demo.model.DemoRoute
import com.x2f.demo.model.DemoSection
import com.x2f.demo.model.EscrowStage
import com.x2f.demo.ui.screens.LiveEscrowRouteBlocked
import com.x2f.demo.ui.screens.AccountFrozenScreen
import com.x2f.demo.ui.screens.AlertsScreen
import com.x2f.demo.ui.screens.AppealNoticeScreen
import com.x2f.demo.ui.screens.BadgeSettingsScreen
import com.x2f.demo.ui.screens.BanNoticeScreen
import com.x2f.demo.ui.screens.BecomeVendorScreen
import com.x2f.demo.ui.screens.BlockedUsersScreen
import com.x2f.demo.ui.screens.BrowseScreen
import com.x2f.demo.ui.screens.BuyerPaidWaitingScreen
import com.x2f.demo.ui.screens.BuyerPayScreen
import com.x2f.demo.ui.screens.CancelRequestScreen
import com.x2f.demo.ui.screens.CantDoThatScreen
import com.x2f.demo.ui.screens.CompromisedScreen
import com.x2f.demo.ui.screens.DeleteAccountScreen
import com.x2f.demo.ui.screens.DevicesScreen
import com.x2f.demo.ui.screens.DisputeOpenScreen
import com.x2f.demo.ui.screens.DisputeRoomScreen
import com.x2f.demo.ui.screens.DisputeRulingScreen
import com.x2f.demo.ui.screens.FaqScreen
import com.x2f.demo.ui.screens.FeedbackScreen
import com.x2f.demo.ui.screens.FlexOfferPostScreen
import com.x2f.demo.ui.screens.FlexOfferQuoteScreen
import com.x2f.demo.ui.screens.GiftCardBrandScreen
import com.x2f.demo.ui.screens.HoldChangeScreen
import com.x2f.demo.ui.screens.HoldMemberScreen
import com.x2f.demo.ui.screens.JabberEventsScreen
import com.x2f.demo.ui.screens.JabberSetupScreen
import com.x2f.demo.ui.screens.LandingScreen
import com.x2f.demo.ui.screens.LienNoticeScreen
import com.x2f.demo.ui.screens.LiensScreen
import com.x2f.demo.ui.screens.LoginApproveScreen
import com.x2f.demo.ui.screens.LoginBackupScreen
import com.x2f.demo.ui.screens.LoginScreen
import com.x2f.demo.ui.screens.LiveLoginScreen
import com.x2f.demo.ui.screens.LiveBadgeSettingsScreen
import com.x2f.demo.ui.screens.LivePublicRecordScreen
import com.x2f.demo.ui.screens.LiveQuoteBlock
import com.x2f.demo.ui.screens.LiveRecordExportScreen
import com.x2f.demo.ui.screens.TraderNotesPanel
import com.x2f.demo.ui.screens.LiveBackupLoginScreen
import com.x2f.demo.ui.screens.LiveRecoveryCodeScreen
import com.x2f.demo.ui.screens.LiveSignupScreen
import com.x2f.demo.ui.screens.LiveTotpScreen
import com.x2f.demo.ui.screens.liveAuthRouteFor
import com.x2f.demo.ui.screens.rememberLiveAuth
import com.x2f.demo.core.state.LiveAuthPhase
import com.x2f.demo.ui.screens.MaintenanceScreen
import com.x2f.demo.ui.screens.MemberApprovalScreen
import com.x2f.demo.ui.screens.MemberPermissionsScreen
import com.x2f.demo.ui.screens.ModCaseScreen
import com.x2f.demo.ui.screens.ModQueueScreen
import com.x2f.demo.ui.screens.MyOffersScreen
import com.x2f.demo.ui.screens.MyTradesScreen
import com.x2f.demo.ui.screens.NewsScreen
import com.x2f.demo.ui.screens.OfferAdScreen
import com.x2f.demo.ui.screens.OfferQuoteScreen
import com.x2f.demo.ui.screens.OwnerKeysScreen
import com.x2f.demo.ui.screens.OwnerSetupScreen
import com.x2f.demo.ui.screens.PaymentDetailsScreen
import com.x2f.demo.ui.screens.PostOfferScreen
import com.x2f.demo.ui.screens.ProfileVisibilityScreen
import com.x2f.demo.ui.screens.RecoveryCodeScreen
import com.x2f.demo.ui.screens.RecoveryHoldScreen
import com.x2f.demo.ui.screens.RefundedScreen
import com.x2f.demo.ui.screens.ReviewScreen
import com.x2f.demo.ui.screens.ReviewsScreen
import com.x2f.demo.ui.screens.SelfDestructScreen
import com.x2f.demo.ui.screens.SellerConfirmScreen
import com.x2f.demo.ui.screens.SellerRefundScreen
import com.x2f.demo.ui.screens.SessionExtendScreen
import com.x2f.demo.ui.screens.SessionLengthScreen
import com.x2f.demo.ui.screens.SettingsScreen
import com.x2f.demo.ui.screens.SetupBackupScreen
import com.x2f.demo.ui.screens.SetupPasswordScreen
import com.x2f.demo.ui.screens.SetupPgpChallengeScreen
import com.x2f.demo.ui.screens.SetupPgpKeyScreen
import com.x2f.demo.ui.screens.SetupTermsScreen
import com.x2f.demo.ui.screens.SetupUsernameScreen
import com.x2f.demo.ui.screens.SetupWalletScreen
import com.x2f.demo.ui.screens.SetupWelcomeScreen
import com.x2f.demo.ui.screens.SignupSecurityScreen
import com.x2f.demo.ui.screens.StaffBanScreen
import com.x2f.demo.ui.screens.StaffImportVerifyScreen
import com.x2f.demo.ui.screens.StaffInviteScreen
import com.x2f.demo.ui.screens.StaffListScreen
import com.x2f.demo.ui.screens.StaffLogScreen
import com.x2f.demo.ui.screens.StaffLoginScreen
import com.x2f.demo.ui.screens.StaffMyPayScreen
import com.x2f.demo.ui.screens.StaffOverviewScreen
import com.x2f.demo.ui.screens.StaffPaySetupScreen
import com.x2f.demo.ui.screens.StaffPerformanceScreen
import com.x2f.demo.ui.screens.StaffSettingsScreen
import com.x2f.demo.ui.screens.SupportScreen
import com.x2f.demo.ui.screens.TeamChatScreen
import com.x2f.demo.ui.screens.TeamRefusalScreen
import com.x2f.demo.ui.screens.TeamScreen
import com.x2f.demo.ui.screens.TradeFundScreen
import com.x2f.demo.ui.screens.TradeRoomScreen
import com.x2f.demo.ui.screens.TradeTechIssueScreen
import com.x2f.demo.ui.screens.TraderProfileScreen
import com.x2f.demo.ui.screens.WalletsScreen
import com.x2f.demo.ui.screens.WarnPaidScreen
import com.x2f.demo.ui.screens.WarnReleaseScreen
import androidx.compose.runtime.collectAsState
import androidx.lifecycle.viewmodel.compose.viewModel
import androidx.compose.runtime.LaunchedEffect
import com.x2f.demo.core.state.TradeRoomPane
import com.x2f.demo.core.state.hasTraderSession
import com.x2f.demo.core.state.liveSecureRoute
import com.x2f.demo.core.state.EscrowRouteGate
import com.x2f.demo.core.state.escrowRouteGateOf
import com.x2f.demo.core.state.tradeRoomPaneOf
import com.x2f.demo.ui.screens.LiveTradeRoomPlaceholder
import com.x2f.demo.ui.screens.LiveTradeRoomWaiting
import com.x2f.demo.ui.screens.LiveTradeRoomNoSession
import com.x2f.demo.ui.screens.MemberTradeRoomScreen
import com.x2f.demo.ui.screens.LiveTradeStartPlaceholder
import com.x2f.demo.ui.screens.LiveAddWalletPlaceholder
import com.x2f.demo.ui.screens.LiveTradeStartScreen
import com.x2f.demo.ui.screens.LiveOffersScreen
import com.x2f.demo.ui.screens.LiveQuoteScreen
import com.x2f.demo.ui.screens.AddWalletScreen
import com.x2f.demo.ui.screens.rememberAddWalletViewModel
import com.x2f.demo.core.state.liveAddWalletOffered
import com.x2f.demo.core.state.quoteDraftPicking
import com.x2f.demo.core.state.liveAddWalletShown
import com.x2f.demo.core.state.LiveOffersQuery
import com.x2f.demo.core.state.LiveQuoteTarget
import com.x2f.demo.core.state.LiveQuoteViewModel
import com.x2f.demo.core.state.asLiveQuoteApi
import com.x2f.demo.core.state.requoteCodeOf
import com.x2f.demo.core.state.asReviewApi
import com.x2f.demo.core.state.asBlockedApi
import com.x2f.demo.core.state.BlockedUsersViewModel
import com.x2f.demo.core.state.FrozenShown
import com.x2f.demo.core.state.FrozenWatch
import com.x2f.demo.core.state.asAccountHoldsApi
import com.x2f.demo.ui.screens.LiveAccountFrozenRoute
import com.x2f.demo.ui.screens.LiveBanNoticeRoute
import com.x2f.demo.ui.screens.LiveBlockedUsersScreen
import com.x2f.demo.ui.screens.LiveProfileScreen
import com.x2f.demo.ui.screens.LiveDisputeReviewScreen
import com.x2f.demo.core.state.LiveProfileFlow
import com.x2f.demo.core.state.DisputeReviewFlow
import com.x2f.demo.core.state.asProfileApi
import com.x2f.demo.core.state.BadgeSettingsFlow
import com.x2f.demo.core.state.ProfileBlockFlow
import com.x2f.demo.core.state.PublicRecordFlow
import com.x2f.demo.core.state.RecordExportFlow
import com.x2f.demo.core.state.TraderNotesFlow
import com.x2f.demo.core.state.asBadgeSettingsApi
import com.x2f.demo.core.state.asRecordApi
import com.x2f.demo.core.state.asTraderNotesApi
import com.x2f.demo.core.state.notesAccessOf
import com.x2f.demo.core.state.refusalExtraOf
import com.x2f.demo.core.state.liveTradeStartReturnsToQuote
import androidx.compose.runtime.DisposableEffect
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import com.x2f.demo.core.state.LiveTradeStartBack
import com.x2f.demo.core.state.LiveTradeStartEntry
import com.x2f.demo.core.state.LiveTradeStartPane
import com.x2f.demo.core.state.LiveTradeStartState
import com.x2f.demo.core.state.LiveSessionKey
import com.x2f.demo.core.state.QuoteDraft
import com.x2f.demo.core.state.quoteDraftFields
import com.x2f.demo.core.state.quoteDraftOf
import com.x2f.demo.core.state.liveQuoteActive
import com.x2f.demo.core.state.liveQuoteTargetKept
import com.x2f.demo.core.state.liveAccountOf
import com.x2f.demo.core.state.LiveTradeStartViewModel
import com.x2f.demo.core.state.TakeQuote
import com.x2f.demo.core.state.backStackAfterHandoff
import com.x2f.demo.core.state.backStackAfterRedirect
import com.x2f.demo.core.state.backStackAfterSignIn
import com.x2f.demo.core.state.LiveAccount
import com.x2f.demo.core.state.LiveRoomOpen
import com.x2f.demo.core.state.liveRoomWaitFailed
import com.x2f.demo.core.state.liveRouteOf
import com.x2f.demo.core.state.liveTradeStartBackOf
import com.x2f.demo.core.state.liveTradeStartEntryOf
import com.x2f.demo.core.state.liveTradeStartHandoffOf
import com.x2f.demo.core.state.liveTradeStartPaneOf
import com.x2f.demo.core.state.liveTradeStartRedirectOf
import kotlinx.coroutines.delay
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.produceState
import com.x2f.demo.core.network.X2fApiException
import com.x2f.demo.ui.screens.LiveTradesListState
import com.x2f.demo.ui.screens.LiveTradesScreen
import kotlinx.coroutines.CancellationException
import com.x2f.demo.core.security.SecureScreenEffect
import com.x2f.demo.ui.components.AdaptiveTwoPane
import com.x2f.demo.ui.components.foldLayoutOf
import com.x2f.demo.ui.components.rememberFoldSignals
import com.x2f.demo.ui.components.secureRouteFor
import com.x2f.demo.ui.components.tradeRoomKey
import com.x2f.demo.core.state.ConnectionState
import com.x2f.demo.core.state.X2fAppViewModel
import com.x2f.demo.ui.theme.LocalX2fColors
import com.x2f.demo.ui.theme.X2fTheme
import java.util.Locale

private enum class BottomTab(
    val label: String,
    val route: DemoRoute,
    val icon: ImageVector,
) {
    BROWSE("Browse", DemoRoute.BROWSE, Icons.Filled.Home),
    TRADES("Trades", DemoRoute.MY_TRADES, Icons.AutoMirrored.Filled.List),
    OFFERS("Offers", DemoRoute.MY_OFFERS, Icons.Filled.AddCircle),
    WALLETS("Wallets", DemoRoute.WALLETS, Icons.Filled.Lock),
    MORE("More", DemoRoute.SETTINGS, Icons.Filled.Settings),
}

class MainActivity : ComponentActivity() {
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContent {
            X2fDemoApp()
        }
    }
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun X2fDemoApp(appViewModel: X2fAppViewModel = viewModel()) {
    val appState by appViewModel.uiState.collectAsState()
    var nightTheme by remember { mutableStateOf(true) }
    var showDirectory by remember { mutableStateOf(false) }
    var directoryQuery by remember { mutableStateOf("") }
    var directorySection by remember { mutableStateOf<DemoSection?>(null) }

    // Saved across Activity recreation (uiMode, locale, font scale), so a recreation keeps the screen.
    val backStack = rememberSaveable(saver = BACK_STACK_SAVER) { mutableStateListOf(DemoRoute.BROWSE) }
    val currentRoute = backStack.lastOrNull() ?: DemoRoute.BROWSE

    val foldSignals = rememberFoldSignals()
    val foldLayout = foldLayoutOf(foldSignals)

    SecureScreenEffect(
        route = liveSecureRoute(secureRouteFor(currentRoute, foldLayout), appState.liveMode),
        enforceFlagSecure = appState.enforceFlagSecure,
    )

    var selectedOffer by remember { mutableStateOf(DemoFixtures.offers.first()) }
    var activeTrade by remember { mutableStateOf(DemoFixtures.initialTrade) }
    var selectedModCase by remember { mutableStateOf(DemoFixtures.modCases.first()) }
    val myOffers = remember { mutableStateListOf(*DemoFixtures.myOffers.toTypedArray()) }
    val trades = remember { mutableStateListOf(*DemoFixtures.tradeHistory.toTypedArray()) }
    // Live API mode: the selected real trade (null: none) and the caller's trades from the API. The list
    // reloads on a tap, on a server URL change (after typing settles) and when the session comes or goes.
    var liveTradeCode by rememberSaveable { mutableStateOf<String?>(null) }
    var liveTradesReload by remember { mutableIntStateOf(0) }
    val cookieRevision by appViewModel.cookies.revision.collectAsState()
    val signedIn = remember(cookieRevision, appState.serverUrl) { hasTraderSession(appViewModel.cookies, appState.serverUrl) }
    // The live offers list's side, currency and method, and the live quote open now (LiveQuoteViewModel).
    var liveOffersQuery by rememberSaveable(stateSaver = LIVE_OFFERS_QUERY_SAVER) { mutableStateOf(LiveOffersQuery()) }
    var liveQuoteTarget by rememberSaveable(stateSaver = LIVE_QUOTE_TARGET_SAVER) { mutableStateOf<LiveQuoteTarget?>(null) }
    // What was typed and picked on the quote, kept across a recreation and a trip to the room and back.
    var liveQuoteDraft by rememberSaveable(stateSaver = QUOTE_DRAFT_SAVER) { mutableStateOf<QuoteDraft?>(null) }
    // Each opening of Add a new address is a new form (AddWalletViewModel.open); a rotation keeps the one on screen.
    var addWalletSession by rememberSaveable { mutableStateOf(0) }
    // Gap 12: the live profile opened from an offer card (null: my own), and the review of mine being disputed.
    var liveProfileName by rememberSaveable { mutableStateOf<String?>(null) }
    var liveReviewDisputeId by rememberSaveable { mutableStateOf<String?>(null) }
    var livePublicRecordName by rememberSaveable { mutableStateOf<String?>(null) }
    // The target lives while the quote is in the back stack; its view model (price and site loops) only while
    // the quote or its trade start is on top (liveQuoteActive), so nothing polls behind the room or My Trades.
    val liveQuoteKept = liveQuoteTargetKept(backStack)
    LaunchedEffect(liveQuoteKept) {
        if (!liveQuoteKept) {
            liveQuoteTarget = null
            liveQuoteDraft = null
        }
    }
    val liveQuoteOn = liveQuoteActive(backStack, appState.liveMode)
    val liveQuoteVm = remember(liveQuoteTarget, signedIn, appState.serverUrl, liveQuoteOn) {
        liveQuoteTarget?.takeIf { liveQuoteOn }?.let { t ->
            LiveQuoteViewModel(
                api = appViewModel.endpoints.asLiveQuoteApi(),
                adSide = t.adSide,
                methodId = t.methodId,
                currency = t.currency,
                offerId = t.offerId,
                signedIn = signedIn,
                records = appViewModel.walletRecords,
                scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate),
                draft = liveQuoteDraft,
                pendingTakes = appViewModel.pendingTakes,
                reviews = appViewModel.endpoints.asReviewApi(),
            )
        }
    }
    DisposableEffect(liveQuoteVm) { onDispose { liveQuoteVm?.close() } }
    LaunchedEffect(liveQuoteVm) {
        val vm = liveQuoteVm ?: return@LaunchedEffect
        vm.state.collect { liveQuoteDraft = vm.draft(it) }
    }
    // The open live trade start (LiveTradeStartNav.kt). The graph (in the app ViewModel) holds it, so after an
    // Activity recreation this binds the same flow again, mid-take or not.
    var tradeStartVm by remember { mutableStateOf(appViewModel.liveTrade.tradeStart) }
    val liveTradesList by produceState<LiveTradesListState>(
        LiveTradesListState.Loading, appState.liveMode, liveTradesReload, appState.serverUrl, signedIn,
    ) {
        value = LiveTradesListState.Loading
        if (!appState.liveMode) return@produceState
        delay(LIVE_LIST_SETTLE_MS)
        value = try {
            LiveTradesListState.Loaded(appViewModel.liveTrade.listTrades())
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            LiveTradesListState.Failed((e as? X2fApiException)?.error?.code ?: "network")
        }
    }

    fun navigate(route: DemoRoute) {
        if (backStack.lastOrNull() != route) {
            backStack.add(route)
        }
    }

    fun navigateRoot(route: DemoRoute) {
        backStack.clear()
        backStack.add(route)
    }

    fun popBack() {
        if (backStack.size > 1) {
            backStack.removeAt(backStack.lastIndex)
        } else {
            navigateRoot(DemoRoute.BROWSE)
        }
    }

    BackHandler(enabled = backStack.size > 1) {
        popBack()
    }

    fun replaceBackStack(next: List<DemoRoute>) {
        backStack.clear()
        backStack.addAll(next)
    }

    /**
     * Trade on a live quote that names a take: a new start flow (one take per flow), then the take. A flow
     * still busy is shown again instead (the graph keeps it; its take() refuses), never a second take.
     */
    fun openLiveTradeStart(quote: TakeQuote) {
        val vm = appViewModel.liveTrade.openTradeStart()
        tradeStartVm = vm
        navigate(DemoRoute.LIVE_TRADE_START)
        vm?.take(quote)
    }

    /**
     * The person is sent away from the live quote (to log in, or to Add a wallet with none usable): the quote
     * records its pending take first (Quote.tsx `resumeHref`), its nonce goes into the saved draft, then [then].
     */
    fun sendQuoteAway(then: () -> Unit) {
        val vm = liveQuoteVm
        if (vm == null) {
            then()
            return
        }
        vm.sendAway(appViewModel.viewModelScope) { d ->
            liveQuoteDraft = d
            then()
        }
    }

    /** The start handed over to the room: the room shows [code]; the stack changes only if the start is on top. */
    fun handOffToRoom(code: String) {
        liveTradeCode = code
        backStackAfterHandoff(backStack.toList())?.let(::replaceBackStack)
        appViewModel.liveTrade.releaseTradeStart()
        tradeStartVm = null
    }

    // The start's state drives the hand-off to the room (web useTake.tsx: navigate('/trade/:code') once
    // recorded) and the redirects for who the person is (401 → log in), as the web's quote does.
    val tradeStartState = (tradeStartVm?.state ?: NO_TRADE_START).collectAsState().value
    LaunchedEffect(tradeStartState, appState.liveMode) {
        val s = tradeStartState ?: return@LaunchedEffect
        if (!appState.liveMode) return@LaunchedEffect
        val code = liveTradeStartHandoffOf(s)
        if (code != null) {
            handOffToRoom(code)
            return@LaunchedEffect
        }
        if (backStack.lastOrNull() != DemoRoute.LIVE_TRADE_START) return@LaunchedEffect
        val target = liveTradeStartRedirectOf(s)?.let(::liveRouteOf) ?: return@LaunchedEffect
        // useTake.tsx: a 401 goes to log in with the quote's resumeHref (a pending take), as Trade signed out.
        if (target == DemoRoute.LOGIN) {
            // Review of #45 (L): the write may land after the person has left the start; only then is log in skipped.
            sendQuoteAway {
                if (backStack.lastOrNull() == DemoRoute.LIVE_TRADE_START) replaceBackStack(backStackAfterRedirect(backStack.toList(), target))
            }
        } else {
            replaceBackStack(backStackAfterRedirect(backStack.toList(), target))
        }
    }

    /** Back on the start screen: to the quote before any trade, held while the take is in flight, else My Trades. */
    fun liveTradeStartBack() {
        val s = tradeStartState
        when (if (s == null) LiveTradeStartBack.ToQuote else liveTradeStartBackOf(s)) {
            LiveTradeStartBack.Hold -> Unit
            LiveTradeStartBack.ToQuote -> {
                // A moved price, lien or owed fee: the quote reads them again and shows why (Quote.tsx onTakeRefused).
                s?.let(::requoteCodeOf)?.let { liveQuoteVm?.takeRefused(it, refusalExtraOf(s)) }
                appViewModel.liveTrade.releaseTradeStart()
                tradeStartVm = null
                popBack()
            }
            LiveTradeStartBack.ToMyTrades -> navigateRoot(DemoRoute.MY_TRADES)
        }
    }
    // useTake.tsx: a refused take (or a moved quote) stays on the quote, which shows why (CantDoThat, the
    // rate-first sheet, the moved price); the start goes back to it by itself.
    LaunchedEffect(tradeStartState, appState.liveMode) {
        val s = tradeStartState ?: return@LaunchedEffect
        if (!appState.liveMode || backStack.lastOrNull() != DemoRoute.LIVE_TRADE_START) return@LaunchedEffect
        if (liveTradeStartReturnsToQuote(s)) liveTradeStartBack()
    }
    val liveTradeStartPane = liveTradeStartPaneOf(appState.liveMode, tradeStartVm != null)
    BackHandler(enabled = currentRoute == DemoRoute.LIVE_TRADE_START && liveTradeStartPane == LiveTradeStartPane.Flow) {
        liveTradeStartBack()
    }

    // Live sign-up / sign-in (core/state/LiveAuthViewModel.kt). A phase that shows a secret is drawn
    // only on its FLAG_SECURE route; a finished sign-in leaves the onboarding screens.
    val liveAuth = rememberLiveAuth(appViewModel.endpoints)
    val liveAuthState by liveAuth.state.collectAsState()
    // The live session the open room and trade start belong to: the mode, the server, the session cookie and
    // the account signed in here (liveAccountOf). A logout, a 401 or a login stage is a change, and so is the
    // account after it; a refresh from Unknown into the same account is not (sameLiveSession), but a sign-in or
    // sign-up begun from Unknown is (signInAttempts: whoever signs in may be someone else). On a change both
    // are released (a busy start finishes the step it sent first) and hidden; an Activity recreation binds the
    // same key and rebinds the same flow.
    val liveSessionKey = LiveSessionKey(
        appState.liveMode, appState.serverUrl, signedIn, liveAccountOf(liveAuthState.phase), liveAuthState.signInAttempts,
    )
    LaunchedEffect(liveSessionKey) {
        val bound = appViewModel.liveTrade.rebind(liveSessionKey)
        if (bound.dropTradeCode) liveTradeCode = null
        tradeStartVm = bound.tradeStart
    }
    // Re-checked on every route change too, so no route ever strands a secret phase off its secure screen.
    LaunchedEffect(liveAuthState.phase, appState.liveMode, currentRoute) {
        if (!appState.liveMode) return@LaunchedEffect
        val secure = liveAuthRouteFor(liveAuthState.phase)
        if (secure != null && currentRoute != secure) navigate(secure)
    }
    LaunchedEffect(liveAuthState.phase, appState.liveMode) {
        if (appState.liveMode && liveAuthState.phase is LiveAuthPhase.SignedIn && currentRoute.section == DemoSection.ONBOARDING) {
            // Setup's returnTo: back to the live quote the person left to log in (its pending take resumes there).
            replaceBackStack(backStackAfterSignIn(backStack.toList()))
        }
    }
    // Back on a secure screen while its secret is shown: the TOTP enrolment is cancelled in place; the
    // recovery code stays until "I wrote it down".
    BackHandler(enabled = appState.liveMode && liveAuthState.phase.showsSecret && currentRoute == liveAuthRouteFor(liveAuthState.phase)) {
        liveAuth.cancelTotp()
    }

    // The account's holds (web AccountFrozen.tsx, AccountBanned.tsx): any trader route's 403 `banned` opens the ban
    // notice (web api/client.ts), and after a login the account owner's frozen state opens its notice once per
    // freeze, never over a trade page (FrozenWatch).
    val holdsApi = remember(appViewModel.endpoints) { appViewModel.endpoints.asAccountHoldsApi() }
    LaunchedEffect(appState.liveMode) {
        if (!appState.liveMode) return@LaunchedEffect
        var seen = appViewModel.endpoints.bannedSignals.value
        appViewModel.endpoints.bannedSignals.collect { n ->
            if (n > seen) {
                seen = n
                if (backStack.lastOrNull() != DemoRoute.BAN_NOTICE) navigate(DemoRoute.BAN_NOTICE)
            }
        }
    }
    val frozenWatchOwner = (liveAuthState.phase as? LiveAuthPhase.SignedIn)?.me?.takeIf { it.kind == "trader" && it.isOwner }?.tradeTag
    val frozenWatch = remember(appState.liveMode, appState.serverUrl, frozenWatchOwner) {
        if (appState.liveMode && frozenWatchOwner != null) {
            FrozenWatch({ holdsApi.freeze() }, FrozenShown.since) { navigate(DemoRoute.ACCOUNT_FROZEN) }
        } else {
            null
        }
    }
    LaunchedEffect(frozenWatch) { frozenWatch?.check { backStack.lastOrNull() ?: DemoRoute.BROWSE } }
    LaunchedEffect(frozenWatch, currentRoute) { frozenWatch?.onRoute(currentRoute) }

    X2fTheme(night = nightTheme) {
        val x2f = LocalX2fColors.current
        val isStaffSection = currentRoute.section == DemoSection.STAFF ||
            currentRoute.section == DemoSection.TEAM_OWNER

        Scaffold(
            containerColor = x2f.ground,
            topBar = {
                Surface(
                    color = x2f.surface,
                    shadowElevation = 2.dp,
                ) {
                    Row(
                        modifier = Modifier
                            .fillMaxWidth()
                            .padding(horizontal = 14.dp, vertical = 10.dp),
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.SpaceBetween,
                    ) {
                        Row(
                            verticalAlignment = Alignment.CenterVertically,
                            modifier = Modifier.weight(1f),
                        ) {
                            Surface(
                                shape = RoundedCornerShape(8.dp),
                                color = if (isStaffSection) x2f.mod else x2f.monero,
                                modifier = Modifier.clickable { navigateRoot(DemoRoute.LANDING) },
                            ) {
                                Text(
                                    text = "X2F",
                                    fontFamily = FontFamily.Monospace,
                                    fontWeight = FontWeight.ExtraBold,
                                    fontSize = 13.sp,
                                    color = x2f.onMonero,
                                    modifier = Modifier.padding(horizontal = 8.dp, vertical = 4.dp),
                                )
                            }
                            Spacer(Modifier.width(10.dp))
                            Column {
                                Text(
                                    text = currentRoute.title,
                                    fontSize = 15.sp,
                                    fontWeight = FontWeight.SemiBold,
                                    color = x2f.ink,
                                    maxLines = 1,
                                    overflow = TextOverflow.Ellipsis,
                                )
                                Text(
                                    text = currentRoute.section.label,
                                    fontSize = 11.sp,
                                    color = if (isStaffSection) x2f.mod else x2f.inkMuted,
                                    maxLines = 1,
                                    overflow = TextOverflow.Ellipsis,
                                )
                            }
                        }

                        Row(
                            verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.spacedBy(8.dp),
                        ) {
                            Surface(
                                shape = RoundedCornerShape(999.dp),
                                color = x2f.surfaceRaised,
                                border = BorderStroke(1.dp, x2f.line.copy(alpha = 0.25f)),
                                modifier = Modifier.clickable { nightTheme = !nightTheme },
                            ) {
                                Text(
                                    text = if (nightTheme) "Night" else "Day",
                                    fontSize = 12.sp,
                                    fontWeight = FontWeight.SemiBold,
                                    color = x2f.ink,
                                    modifier = Modifier.padding(horizontal = 10.dp, vertical = 6.dp),
                                )
                            }

                            Surface(
                                shape = RoundedCornerShape(999.dp),
                                color = x2f.monero.copy(alpha = 0.16f),
                                border = BorderStroke(1.dp, x2f.monero.copy(alpha = 0.45f)),
                                modifier = Modifier.clickable { showDirectory = true },
                            ) {
                                Row(
                                    modifier = Modifier.padding(horizontal = 10.dp, vertical = 6.dp),
                                    verticalAlignment = Alignment.CenterVertically,
                                    horizontalArrangement = Arrangement.spacedBy(4.dp),
                                ) {
                                    Icon(
                                        imageVector = Icons.Filled.Menu,
                                        contentDescription = "All ${DemoRoute.entries.size} screens",
                                        tint = x2f.moneroInk,
                                        modifier = Modifier.size(14.dp),
                                    )
                                    Text(
                                        text = "${DemoRoute.entries.size}",
                                        fontFamily = FontFamily.Monospace,
                                        fontSize = 12.sp,
                                        fontWeight = FontWeight.Bold,
                                        color = x2f.moneroInk,
                                    )
                                }
                            }
                        }
                    }
                }
            },
            bottomBar = {
                NavigationBar(containerColor = x2f.surface) {
                    BottomTab.entries.forEach { tab ->
                        val selected = when (tab) {
                            BottomTab.BROWSE -> currentRoute == DemoRoute.BROWSE ||
                                currentRoute == DemoRoute.OFFER_QUOTE ||
                                currentRoute == DemoRoute.LIVE_TRADE_START ||
                                currentRoute == DemoRoute.LIVE_QUOTE ||
                                currentRoute == DemoRoute.LIVE_ADD_WALLET ||
                                currentRoute == DemoRoute.TRADER_PROFILE ||
                                currentRoute == DemoRoute.LIVE_PUBLIC_RECORD ||
                                currentRoute == DemoRoute.FLEX_OFFER_QUOTE
                            BottomTab.TRADES -> currentRoute == DemoRoute.MY_TRADES ||
                                currentRoute.section == DemoSection.ESCROW
                            BottomTab.OFFERS -> currentRoute == DemoRoute.MY_OFFERS ||
                                currentRoute == DemoRoute.POST_OFFER ||
                                currentRoute == DemoRoute.FLEX_OFFER_POST ||
                                currentRoute == DemoRoute.OFFER_AD ||
                                currentRoute == DemoRoute.BECOME_VENDOR
                            BottomTab.WALLETS -> currentRoute == DemoRoute.WALLETS ||
                                currentRoute == DemoRoute.LIENS
                            BottomTab.MORE -> currentRoute == DemoRoute.SETTINGS ||
                                currentRoute.section == DemoSection.ACCOUNT && currentRoute != DemoRoute.WALLETS && currentRoute != DemoRoute.LIENS ||
                                currentRoute.section == DemoSection.SECURITY ||
                                currentRoute.section == DemoSection.STAFF ||
                                currentRoute.section == DemoSection.TEAM_OWNER ||
                                currentRoute.section == DemoSection.ONBOARDING
                        }
                        NavigationBarItem(
                            selected = selected,
                            onClick = { navigateRoot(tab.route) },
                            icon = { Icon(tab.icon, contentDescription = tab.label) },
                            label = { Text(tab.label, fontSize = 11.sp) },
                            colors = NavigationBarItemDefaults.colors(
                                selectedIconColor = x2f.moneroInk,
                                selectedTextColor = x2f.moneroInk,
                                unselectedIconColor = x2f.inkMuted,
                                unselectedTextColor = x2f.inkMuted,
                                indicatorColor = x2f.monero.copy(alpha = 0.14f),
                            ),
                        )
                    }
                }
            },
        ) { innerPadding ->
            Box(
                modifier = Modifier
                    .fillMaxSize()
                    .padding(innerPadding)
                    .background(x2f.ground),
            ) {
                // Live API mode never renders a demo escrow screen (fixture deposit address, escrow state).
                if (escrowRouteGateOf(currentRoute, appState.liveMode) == EscrowRouteGate.BlockedInLiveMode) {
                    LiveEscrowRouteBlocked(onOpenMyTrades = { navigateRoot(DemoRoute.MY_TRADES) })
                } else when (currentRoute) {
                    // 1. Onboarding & Auth (12)
                    DemoRoute.LANDING -> LandingScreen(
                        onStartSignup = { navigate(DemoRoute.SETUP_WELCOME) },
                        onSignIn = { navigate(DemoRoute.LOGIN) },
                        onBrowseOffers = { navigateRoot(DemoRoute.BROWSE) },
                    )
                    DemoRoute.SETUP_WELCOME -> SetupWelcomeScreen(
                        onContinue = { navigate(DemoRoute.SETUP_USERNAME) },
                        onBack = { popBack() },
                    )
                    DemoRoute.SETUP_USERNAME -> if (appState.liveMode) {
                        LiveSignupScreen(liveAuth, liveAuthState, onBack = { popBack() })
                    } else {
                        SetupUsernameScreen(
                            onNext = { navigate(DemoRoute.SIGNUP_SECURITY) },
                            onBack = { popBack() },
                        )
                    }
                    DemoRoute.SIGNUP_SECURITY -> SignupSecurityScreen(
                        onNext = { navigate(DemoRoute.RECOVERY_CODE) },
                        onBack = { popBack() },
                    )
                    DemoRoute.SETUP_PASSWORD -> SetupPasswordScreen(::navigate, ::popBack)
                    DemoRoute.SETUP_PGP_KEY -> SetupPgpKeyScreen(::navigate, ::popBack)
                    DemoRoute.SETUP_PGP_CHALLENGE -> SetupPgpChallengeScreen(::navigate, ::popBack)
                    DemoRoute.SETUP_WALLET -> SetupWalletScreen(::navigate, ::popBack)
                    DemoRoute.SETUP_BACKUP -> SetupBackupScreen(::navigate, ::popBack)
                    DemoRoute.SETUP_TERMS -> SetupTermsScreen(::navigate, ::popBack)
                    DemoRoute.RECOVERY_CODE -> if (appState.liveMode) {
                        LiveRecoveryCodeScreen(liveAuth, liveAuthState)
                    } else {
                        RecoveryCodeScreen(
                            onDone = { navigateRoot(DemoRoute.BROWSE) },
                            onBack = { popBack() },
                        )
                    }
                    DemoRoute.SETUP_AUTHENTICATOR -> LiveTotpScreen(liveAuth, liveAuthState, onBack = { popBack() })
                    DemoRoute.LOGIN -> if (appState.liveMode) {
                        LiveLoginScreen(liveAuth, liveAuthState, onBack = { popBack() }, onUseRecoveryCode = { navigate(DemoRoute.LOGIN_BACKUP) })
                    } else {
                        LoginScreen(
                            onSignedIn = { navigateRoot(DemoRoute.BROWSE) },
                            onBack = { popBack() },
                        )
                    }

                    // 2. Marketplace & Offers (16)
                    DemoRoute.BROWSE, DemoRoute.OFFER_QUOTE -> AdaptiveTwoPane(
                        showDetail = currentRoute == DemoRoute.OFFER_QUOTE,
                        signals = foldSignals,
                        list = {
                            if (appState.liveMode) {
                                // Live: the API's own offers for a side, currency and method; a tap opens the live quote.
                                LiveOffersScreen(
                                    query = liveOffersQuery,
                                    onQuery = { liveOffersQuery = it },
                                    loadMethods = { side, currency -> appViewModel.endpoints.market.methods(side, currency, "az") },
                                    loadOffers = { q -> appViewModel.endpoints.offers.list(q.adSide, q.methodId!!, q.currency, sort = "best") },
                                    onOpenOffer = { q, offerId ->
                                        liveQuoteTarget = LiveQuoteTarget(q.adSide, q.methodId!!, q.currency, offerId)
                                        liveQuoteDraft = null
                                        navigate(DemoRoute.LIVE_QUOTE)
                                    },
                                    onOpenProfile = { name ->
                                        liveProfileName = name
                                        navigate(DemoRoute.TRADER_PROFILE)
                                    },
                                )
                            } else BrowseScreen(
                                offers = appState.liveOffers,
                                onSelectOffer = { offer ->
                                    selectedOffer = offer
                                    navigate(DemoRoute.OFFER_QUOTE)
                                },
                            )
                        },
                        detail = {
                            // The quote on screen names no take in live mode yet: Android's quote is built from the
                            // legacy offer list (no method id, wallet pick or lien / owed-fee preview), so live
                            // Trade opens the start only once a live quote hands over a TakeQuote.
                            val liveQuote: TakeQuote? = null
                            val entry = liveTradeStartEntryOf(appState.liveMode, signedIn, liveQuote)
                            OfferQuoteScreen(
                                offer = selectedOffer,
                                // Live mode never builds a demo trade from a real offer.
                                onStartTrade = when (entry) {
                                    // Signed out, Trade goes to log in first (web: /setup?returnTo=<the quote>).
                                    LiveTradeStartEntry.LogIn -> { _, _ -> navigate(DemoRoute.LOGIN) }
                                    LiveTradeStartEntry.NoLiveQuote -> null
                                    is LiveTradeStartEntry.Open -> { _, _ -> openLiveTradeStart(entry.quote) }
                                    LiveTradeStartEntry.DemoEscrow -> { fiatCad, xmr ->
                                    val created = DemoFixtures.initialTrade.copy(
                                        code = "X2F-${(1000..9999).random()}-Q",
                                        counterparty = selectedOffer.traderName,
                                        xmrAmount = String.format(Locale.US, "%.4f", xmr),
                                        fiatAmount = String.format(Locale.US, "$%.2f CAD", fiatCad),
                                        paymentMethod = selectedOffer.method,
                                        stage = EscrowStage.SECURED,
                                        sellerSigned = false,
                                        buyerSigned = false,
                                        confirmations = 0,
                                    )
                                    activeTrade = created
                                    trades.add(0, created)
                                    navigate(DemoRoute.TRADE_FUND)
                                    }
                                },
                                onOpenProfile = { navigate(DemoRoute.TRADER_PROFILE) },
                                onBack = { popBack() },
                            )
                        },
                    )
                    DemoRoute.LIVE_QUOTE -> {
                        val vm = liveQuoteVm
                        if (vm == null) {
                            LiveTradeStartPlaceholder(onBack = { popBack() })
                        } else {
                            LiveQuoteScreen(
                                vm = vm,
                                signedIn = signedIn,
                                onTrade = { tq ->
                                    // The live quote is takeable once signed in, so signed out Trade goes to log in
                                    // first (web: /setup?returnTo=<the quote>); signed in, only a TakeQuote opens the start.
                                    if (!signedIn) {
                                        sendQuoteAway { navigate(DemoRoute.LOGIN) }
                                    } else when (val e = liveTradeStartEntryOf(appState.liveMode, signedIn, tq)) {
                                        is LiveTradeStartEntry.Open -> openLiveTradeStart(e.quote)
                                        LiveTradeStartEntry.LogIn, LiveTradeStartEntry.NoLiveQuote, LiveTradeStartEntry.DemoEscrow -> Unit
                                    }
                                },
                                // Quote.tsx `canAddAddress`: the account's own owner (a known team member is not offered it;
                                // the API decides either way). Opens Add a new address; the quote picks a wallet that works now.
                                onAddWallet = if (signedIn && liveAddWalletOffered(liveAuthState.phase)) {
                                    { resume ->
                                        val open = {
                                            addWalletSession += 1
                                            navigate(DemoRoute.LIVE_ADD_WALLET)
                                        }
                                        if (resume) sendQuoteAway(open) else open()
                                    }
                                } else {
                                    null
                                },
                                onBack = { popBack() },
                                myTradeTag = (liveAccountOf(liveAuthState.phase) as? LiveAccount.Known)?.tradeTag,
                                onBlockedUsers = { navigate(DemoRoute.BLOCKED_USERS) },
                                // No live feedback form or ban notice on Android yet: the popups' lines stay plain text.
                                onLink = null,
                            )
                        }
                    }
                    DemoRoute.LIVE_ADD_WALLET -> if (!liveAddWalletShown(appState.liveMode, signedIn, liveQuoteTarget != null)) {
                        // Only from a live quote, signed in (the screen directory, a stale back stack: nothing to add to).
                        LiveAddWalletPlaceholder(onBack = { popBack() })
                    } else {
                        val vm = rememberAddWalletViewModel(appViewModel.endpoints, appViewModel.walletRecords)
                        LaunchedEffect(addWalletSession) { vm.open(addWalletSession) }
                        AddWalletScreen(
                            vm = vm,
                            session = addWalletSession,
                            onUsable = { id ->
                                // Back on the quote (a new view model reads the list again), this wallet picked for the trade.
                                liveQuoteDraft = quoteDraftPicking(liveQuoteDraft, liveQuoteTarget, id)
                                popBack()
                            },
                            onWaits = { popBack() },
                            onBack = { popBack() },
                        )
                    }
                    DemoRoute.LIVE_TRADE_START -> {
                        val vm = tradeStartVm
                        if (vm == null || liveTradeStartPane != LiveTradeStartPane.Flow) {
                            LiveTradeStartPlaceholder(onBack = { popBack() })
                        } else {
                            LiveTradeStartScreen(
                                state = tradeStartState ?: vm.state.value,
                                onRetry = { vm.retry() },
                                onRequote = { liveTradeStartBack() },
                                onLogIn = { sendQuoteAway { replaceBackStack(backStackAfterRedirect(backStack.toList(), DemoRoute.LOGIN)) } },
                                onOpenRoom = { code -> handOffToRoom(code) },
                                onBack = { liveTradeStartBack() },
                            )
                        }
                    }
                    DemoRoute.MY_OFFERS -> MyOffersScreen(
                        offers = myOffers,
                        onTogglePause = { offerId ->
                            val idx = myOffers.indexOfFirst { it.id == offerId }
                            if (idx >= 0) {
                                val current = myOffers[idx]
                                val nowPaused = !current.paused
                                myOffers[idx] = current.copy(
                                    paused = nowPaused,
                                    hiddenReason = if (nowPaused) "Paused by you — resume to list in Browse" else null,
                                )
                            }
                        },
                        onPostNew = { navigate(DemoRoute.POST_OFFER) },
                    )
                    DemoRoute.POST_OFFER -> PostOfferScreen(
                        onCreated = { offer ->
                            myOffers.add(0, offer)
                            navigateRoot(DemoRoute.MY_OFFERS)
                        },
                        onBack = { popBack() },
                    )
                    DemoRoute.FLEX_OFFER_POST -> FlexOfferPostScreen(::navigate, ::popBack)
                    DemoRoute.FLEX_OFFER_QUOTE -> FlexOfferQuoteScreen(::navigate, ::popBack)
                    DemoRoute.GIFT_CARD_BRAND -> GiftCardBrandScreen(::navigate, ::popBack)
                    DemoRoute.OFFER_AD -> OfferAdScreen(::navigate, ::popBack)
                    DemoRoute.PAYMENT_DETAILS -> PaymentDetailsScreen(::navigate, ::popBack)
                    DemoRoute.BECOME_VENDOR -> BecomeVendorScreen(::navigate, ::popBack)
                    DemoRoute.MY_TRADES, DemoRoute.TRADE_ROOM -> AdaptiveTwoPane(
                        showDetail = currentRoute == DemoRoute.TRADE_ROOM,
                        signals = foldSignals,
                        list = {
                            if (appState.liveMode) {
                                LiveTradesScreen(
                                    state = liveTradesList,
                                    onOpenTrade = { code ->
                                        liveTradeCode = code
                                        navigate(DemoRoute.TRADE_ROOM)
                                    },
                                    onRetry = { liveTradesReload++ },
                                )
                            } else MyTradesScreen(
                                trades = trades,
                                onOpenTrade = { trade ->
                                    activeTrade = trade
                                    navigate(DemoRoute.TRADE_ROOM)
                                },
                                onOpenFund = { navigate(DemoRoute.TRADE_FUND) },
                                onOpenDispute = { navigate(DemoRoute.DISPUTE_ROOM) },
                            )
                        },
                        detail = {
                            // Keyed to the trade: picking another trade in the list pane must drop the
                            // open room's chat draft and hold-to-release progress, or a hold started on
                            // one trade could finish and release the other.
                            when (val pane = tradeRoomPaneOf(appState.liveMode, liveTradeCode, appViewModel.liveTrade.config)) {
                                // A real trade in live API mode: the one running live room (LiveTradeGraph.roomFor), or a
                                // team member's room (memberRoomFor), which never opens the escrow. Until the session is
                                // known neither starts (web TradeRoom: the owner's escrow never boots on a member's device).
                                is TradeRoomPane.Live -> key(pane.tradeCode) {
                                    // OWNER only for a full session that is not a member's (LiveTradeGraph.openRoom):
                                    // a member's session passing through Terms, a second method or a 401 opens nothing.
                                    // A session seen as a member's stays one until it changes (LiveTradeGraph.roomKind).
                                    val kind = appViewModel.liveTrade.roomKind(liveAuthState.phase)
                                    when (val open = remember(pane.tradeCode, kind) { appViewModel.liveTrade.openRoom(pane.tradeCode, liveAuthState.phase) }) {
                                        LiveRoomOpen.Wait -> {
                                            LaunchedEffect(Unit) { liveAuth.launch { refresh() } }
                                            LiveTradeRoomWaiting(
                                                failed = liveRoomWaitFailed(liveAuthState),
                                                onRetry = { liveAuth.launch { refresh() } },
                                            )
                                        }
                                        LiveRoomOpen.None -> LiveTradeRoomNoSession()
                                        is LiveRoomOpen.Member -> MemberTradeRoomScreen(viewModel = open.vm)
                                        is LiveRoomOpen.Owner -> TradeRoomScreen(
                                            viewModel = open.vm,
                                            confirmUser = (liveAccountOf(liveAuthState.phase) as? LiveAccount.Known)?.tradeTag,
                                        )
                                    }
                                }
                                TradeRoomPane.PickATrade, TradeRoomPane.UnconfiguredBuild -> LiveTradeRoomPlaceholder(pane)
                                TradeRoomPane.Demo -> key(tradeRoomKey(activeTrade)) {
                                    TradeRoomScreen(
                                        trade = activeTrade,
                                        onReleaseConfirmed = {
                                            activeTrade = activeTrade.copy(
                                                stage = EscrowStage.RELEASED,
                                                sellerSigned = true,
                                                buyerSigned = true,
                                            )
                                        },
                                        onResetDemo = { activeTrade = DemoFixtures.initialTrade },
                                        onMarkPaid = { navigate(DemoRoute.WARN_PAID) },
                                        onOpenDispute = { navigate(DemoRoute.DISPUTE_ROOM) },
                                        onOpenRefund = { navigate(DemoRoute.REFUNDED) },
                                        onLeaveReview = { navigate(DemoRoute.REVIEW) },
                                    )
                                }
                            }
                        },
                    )
                    DemoRoute.TRADER_PROFILE, DemoRoute.REVIEWS -> if (appState.liveMode) {
                        // Web /u/:name (from an offer card) or /profile (my own, by my public Trade Tag): read anew each
                        // time the screen opens, so a review disputed meanwhile shows "Under review".
                        val myTag = (liveAccountOf(liveAuthState.phase) as? LiveAccount.Known)?.tradeTag
                        val name = (if (currentRoute == DemoRoute.TRADER_PROFILE) liveProfileName else null) ?: myTag
                        if (name == null) {
                            LiveTradeStartPlaceholder(onBack = { popBack() })
                        } else {
                            val flow = remember(name, appState.serverUrl) {
                                LiveProfileFlow(name, appViewModel.endpoints.asProfileApi(), CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate))
                            }
                            DisposableEffect(flow) {
                                flow.start()
                                onDispose { flow.close() }
                            }
                            LiveProfileScreen(
                                flow = flow,
                                onDispute = { id ->
                                    liveReviewDisputeId = id
                                    navigate(DemoRoute.LIVE_REVIEW_DISPUTE)
                                },
                                onBack = { popBack() },
                                onChooseBadges = { navigate(DemoRoute.BADGE_SETTINGS) },
                                onRecordSettings = { navigate(DemoRoute.LIVE_RECORD_EXPORT) },
                                onPublicRecord = { who ->
                                    livePublicRecordName = who
                                    navigate(DemoRoute.LIVE_PUBLIC_RECORD)
                                },
                                theirActions = { p ->
                                    // Profile.tsx their-links: Block <name>, then the account's private notes on them.
                                    val block = remember(p.tradeTag, appState.serverUrl) {
                                        ProfileBlockFlow(p.tradeTag, appViewModel.endpoints.asBlockedApi(), CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate))
                                    }
                                    val me = (liveAuthState.phase as? LiveAuthPhase.SignedIn)?.me
                                    val notes = remember(p.tradeTag, me, appState.serverUrl) {
                                        TraderNotesFlow(p.tradeTag, notesAccessOf(me), appViewModel.endpoints.asTraderNotesApi(), CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate))
                                    }
                                    DisposableEffect(block, notes) {
                                        onDispose {
                                            block.close()
                                            notes.close()
                                        }
                                    }
                                    val blockUi by block.state.collectAsState()
                                    LiveQuoteBlock(
                                        name = p.tradeTag,
                                        ui = blockUi,
                                        onAsk = { block.ask() },
                                        onCancel = { block.cancel() },
                                        onBlock = { note -> block.block(note) },
                                        onRefusedClosed = { block.refusedClosed() },
                                        onBlockedUsers = { navigate(DemoRoute.BLOCKED_USERS) },
                                        onLink = null,
                                    )
                                    TraderNotesPanel(notes, p.tradeTag)
                                },
                            )
                        }
                    } else if (currentRoute == DemoRoute.REVIEWS) {
                        ReviewsScreen(::navigate, ::popBack)
                    } else {
                        TraderProfileScreen(
                            offer = selectedOffer,
                            onStartTrade = { navigate(DemoRoute.OFFER_QUOTE) },
                            onBlockTrader = { navigate(DemoRoute.BLOCKED_USERS) },
                            onBack = { popBack() },
                        )
                    }
                    DemoRoute.LIVE_REVIEW_DISPUTE -> {
                        // Web /profile/reviews/:id/dispute: my own review, found on my own profile.
                        val myTag = (liveAccountOf(liveAuthState.phase) as? LiveAccount.Known)?.tradeTag
                        val id = liveReviewDisputeId.orEmpty()
                        val flow = remember(id, myTag, appState.serverUrl) {
                            DisputeReviewFlow(id, myTag, appViewModel.endpoints.asProfileApi(), CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate))
                        }
                        DisposableEffect(flow) {
                            flow.start()
                            onDispose { flow.close() }
                        }
                        LiveDisputeReviewScreen(flow = flow, onBack = { popBack() })
                    }
                    DemoRoute.BADGE_SETTINGS -> if (appState.liveMode) {
                        // Web /settings/badges (BadgeSettings.tsx): read anew each time the screen opens.
                        val myTag = (liveAccountOf(liveAuthState.phase) as? LiveAccount.Known)?.tradeTag
                        val flow = remember(myTag, appState.serverUrl) {
                            BadgeSettingsFlow(appViewModel.endpoints.asBadgeSettingsApi(), CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate))
                        }
                        DisposableEffect(flow) {
                            if (signedIn) flow.start()
                            onDispose { flow.close() }
                        }
                        LiveBadgeSettingsScreen(flow = flow, name = myTag.orEmpty(), onBack = { popBack() })
                    } else {
                        BadgeSettingsScreen(::navigate, ::popBack)
                    }
                    DemoRoute.LIVE_RECORD_EXPORT -> if (appState.liveMode && signedIn) {
                        val myTag = (liveAccountOf(liveAuthState.phase) as? LiveAccount.Known)?.tradeTag
                        val flow = remember(myTag, appState.serverUrl) {
                            RecordExportFlow(myTag, appViewModel.endpoints.asRecordApi(), CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate))
                        }
                        DisposableEffect(flow) {
                            flow.start()
                            onDispose { flow.close() }
                        }
                        LiveRecordExportScreen(flow = flow, onBack = { popBack() })
                    } else {
                        LiveTradeStartPlaceholder(onBack = { popBack() })
                    }
                    DemoRoute.LIVE_PUBLIC_RECORD -> {
                        val who = livePublicRecordName
                        if (!appState.liveMode || who == null) {
                            LiveTradeStartPlaceholder(onBack = { popBack() })
                        } else {
                            val flow = remember(who, appState.serverUrl) {
                                PublicRecordFlow(who, appViewModel.endpoints.asRecordApi(), CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate))
                            }
                            DisposableEffect(flow) {
                                flow.start()
                                onDispose { flow.close() }
                            }
                            LivePublicRecordScreen(
                                flow = flow,
                                name = who,
                                onOpenProfile = {
                                    liveProfileName = who
                                    navigate(DemoRoute.TRADER_PROFILE)
                                },
                                onBack = { popBack() },
                            )
                        }
                    }
                    DemoRoute.PROFILE_VISIBILITY -> ProfileVisibilityScreen(::navigate, ::popBack)
                    DemoRoute.FEEDBACK -> FeedbackScreen(::navigate, ::popBack)

                    // 3. Escrow & Disputes (17)
                    DemoRoute.TRADE_FUND -> TradeFundScreen(
                        trade = activeTrade,
                        onFunded = {
                            activeTrade = activeTrade.copy(
                                stage = EscrowStage.PAID,
                                confirmations = 10,
                            )
                            navigate(DemoRoute.TRADE_ROOM)
                        },
                        onBack = { popBack() },
                    )
                    DemoRoute.BUYER_PAY -> BuyerPayScreen(activeTrade, ::navigate, ::popBack)
                    DemoRoute.BUYER_PAID_WAITING -> BuyerPaidWaitingScreen(activeTrade, ::navigate, ::popBack)
                    DemoRoute.WARN_PAID -> WarnPaidScreen(
                        trade = activeTrade,
                        onConfirmPaid = {
                            activeTrade = activeTrade.copy(stage = EscrowStage.PAID)
                            navigate(DemoRoute.TRADE_ROOM)
                        },
                        onBack = { popBack() },
                    )
                    DemoRoute.SELLER_CONFIRM -> SellerConfirmScreen(activeTrade, ::navigate, ::popBack)
                    DemoRoute.WARN_RELEASE -> WarnReleaseScreen(activeTrade, ::navigate, ::popBack)
                    DemoRoute.CANCEL_REQUEST -> CancelRequestScreen(activeTrade, ::navigate, ::popBack)
                    DemoRoute.SELLER_REFUND -> SellerRefundScreen(activeTrade, ::navigate, ::popBack)
                    DemoRoute.DISPUTE_OPEN -> DisputeOpenScreen(activeTrade, ::navigate, ::popBack)
                    DemoRoute.DISPUTE_ROOM -> DisputeRoomScreen(
                        trade = activeTrade,
                        onOpenRuling = { navigate(DemoRoute.DISPUTE_RULING) },
                        onBack = { popBack() },
                    )
                    DemoRoute.DISPUTE_RULING -> DisputeRulingScreen(
                        trade = activeTrade,
                        onAppeal = { navigate(DemoRoute.APPEAL_NOTICE) },
                        onOpenRefunded = { navigate(DemoRoute.REFUNDED) },
                        onBack = { popBack() },
                    )
                    DemoRoute.APPEAL_NOTICE -> AppealNoticeScreen(activeTrade, ::navigate, ::popBack)
                    DemoRoute.LIEN_NOTICE -> LienNoticeScreen(activeTrade, ::navigate, ::popBack)
                    DemoRoute.TRADE_TECH_ISSUE -> TradeTechIssueScreen(activeTrade, ::navigate, ::popBack)
                    DemoRoute.REFUNDED -> RefundedScreen(
                        trade = activeTrade,
                        onDone = { navigateRoot(DemoRoute.MY_TRADES) },
                    )
                    DemoRoute.REVIEW -> ReviewScreen(
                        counterparty = activeTrade.counterparty,
                        onSubmitted = { navigateRoot(DemoRoute.MY_TRADES) },
                        onBack = { popBack() },
                    )

                    // 4. Security, Auth & Status (16)
                    DemoRoute.LOGIN_APPROVE -> LoginApproveScreen(::navigate, ::popBack)
                    DemoRoute.LOGIN_BACKUP -> if (appState.liveMode) {
                        LiveBackupLoginScreen(liveAuth, liveAuthState, onBack = { popBack() })
                    } else {
                        LoginBackupScreen(::navigate, ::popBack)
                    }
                    DemoRoute.DEVICES -> DevicesScreen(::navigate, ::popBack)
                    DemoRoute.SESSION_LENGTH -> SessionLengthScreen(::navigate, ::popBack)
                    DemoRoute.SESSION_EXTEND -> SessionExtendScreen(::navigate, ::popBack)
                    DemoRoute.JABBER_SETUP -> JabberSetupScreen(::navigate, ::popBack)
                    DemoRoute.JABBER_EVENTS -> JabberEventsScreen(::navigate, ::popBack)
                    DemoRoute.RECOVERY_HOLD -> RecoveryHoldScreen(::navigate, ::popBack)
                    DemoRoute.HOLD_CHANGE -> HoldChangeScreen(::navigate, ::popBack)
                    DemoRoute.ACCOUNT_FROZEN -> if (appState.liveMode) {
                        LiveAccountFrozenRoute(
                            api = holdsApi,
                            key = appState.serverUrl to signedIn,
                            onNone = { navigateRoot(DemoRoute.BROWSE) },
                            onDispute = { code ->
                                // The dispute shows inside the live room (web /trade/:code/dispute).
                                liveTradeCode = code
                                navigate(DemoRoute.TRADE_ROOM)
                            },
                            onHome = { navigateRoot(DemoRoute.BROWSE) },
                        )
                    } else {
                        AccountFrozenScreen(::navigate, ::popBack)
                    }
                    DemoRoute.BAN_NOTICE -> if (appState.liveMode) {
                        LiveBanNoticeRoute(
                            api = holdsApi,
                            key = appState.serverUrl to signedIn,
                            onNone = { navigateRoot(DemoRoute.BROWSE) },
                            onOpenTrade = { code ->
                                liveTradeCode = code
                                navigate(DemoRoute.TRADE_ROOM)
                            },
                        )
                    } else {
                        BanNoticeScreen(::navigate, ::popBack)
                    }
                    DemoRoute.COMPROMISED -> CompromisedScreen(::navigate, ::popBack)
                    DemoRoute.DELETE_ACCOUNT -> DeleteAccountScreen(::navigate, ::popBack)
                    DemoRoute.SELF_DESTRUCT -> SelfDestructScreen(::navigate, ::popBack)
                    DemoRoute.MAINTENANCE -> MaintenanceScreen(::navigate, ::popBack)
                    DemoRoute.CANT_DO_THAT -> CantDoThatScreen(::navigate, ::popBack)
                    DemoRoute.ESCROW_BACKUP -> if (!appState.liveMode || !signedIn) {
                        // Backups are the live account owner's (the API answers a member's session 403 owner-only).
                        LiveTradeStartPlaceholder(onBack = { popBack() })
                    } else {
                        val model = remember(appState.serverUrl) { com.x2f.demo.core.state.EscrowBackupModel(appViewModel.escrowBackup) }
                        com.x2f.demo.ui.screens.EscrowBackupScreen(model = model, onBack = { popBack() })
                    }

                    // 5. Wallets, Liens & Account (8)
                    DemoRoute.WALLETS -> WalletsScreen(
                        nightTheme = nightTheme,
                        onToggleTheme = { nightTheme = it },
                    )
                    DemoRoute.LIENS -> LiensScreen(
                        liens = DemoFixtures.liens,
                        onBack = { popBack() },
                    )
                    DemoRoute.ALERTS -> AlertsScreen(::navigate, ::popBack)
                    DemoRoute.SETTINGS -> SettingsScreen(
                        nightTheme = nightTheme,
                        onToggleTheme = { nightTheme = it },
                        onNavigate = { route -> navigate(route) },
                    )
                    DemoRoute.BLOCKED_USERS -> if (appState.liveMode) {
                        // Settings, Blocked users (web Blocked.tsx): a new list for each signed-in state.
                        val vm = remember(signedIn, appState.serverUrl) {
                            BlockedUsersViewModel(
                                appViewModel.endpoints.asBlockedApi(),
                                signedIn,
                                CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate),
                            )
                        }
                        DisposableEffect(vm) { onDispose { vm.close() } }
                        LiveBlockedUsersScreen(vm = vm, signedIn = signedIn, onLogIn = { navigate(DemoRoute.LOGIN) }, onBack = { popBack() })
                    } else {
                        BlockedUsersScreen(onBack = { popBack() })
                    }
                    DemoRoute.NEWS -> NewsScreen(onBack = { popBack() })
                    DemoRoute.FAQ -> FaqScreen(::navigate, ::popBack)
                    DemoRoute.SUPPORT -> SupportScreen(onBack = { popBack() })

                    // 6. Staff & Moderation (13)
                    DemoRoute.STAFF_LOGIN -> StaffLoginScreen(::navigate, ::popBack)
                    DemoRoute.STAFF_OVERVIEW -> StaffOverviewScreen(
                        onOpenQueue = { navigate(DemoRoute.MOD_QUEUE) },
                        onSwitchToTrader = { navigateRoot(DemoRoute.BROWSE) },
                    )
                    DemoRoute.MOD_QUEUE -> ModQueueScreen(
                        cases = DemoFixtures.modCases,
                        onOpenCase = { caseItem ->
                            selectedModCase = caseItem
                            navigate(DemoRoute.MOD_CASE)
                        },
                        onBack = { popBack() },
                    )
                    DemoRoute.MOD_CASE -> ModCaseScreen(
                        caseItem = selectedModCase,
                        onBack = { popBack() },
                    )
                    DemoRoute.STAFF_LIST -> StaffListScreen(::navigate, ::popBack)
                    DemoRoute.STAFF_INVITE -> StaffInviteScreen(::navigate, ::popBack)
                    DemoRoute.STAFF_BAN -> StaffBanScreen(::navigate, ::popBack)
                    DemoRoute.STAFF_LOG -> StaffLogScreen(::navigate, ::popBack)
                    DemoRoute.STAFF_MY_PAY -> StaffMyPayScreen(::navigate, ::popBack)
                    DemoRoute.STAFF_PAY_SETUP -> StaffPaySetupScreen(::navigate, ::popBack)
                    DemoRoute.STAFF_PERFORMANCE -> StaffPerformanceScreen(::navigate, ::popBack)
                    DemoRoute.STAFF_SETTINGS -> StaffSettingsScreen(::navigate, ::popBack)
                    DemoRoute.STAFF_IMPORT_VERIFY -> StaffImportVerifyScreen(::navigate, ::popBack)

                    // 7. Team & Owner Controls (8)
                    DemoRoute.OWNER_SETUP -> OwnerSetupScreen(::navigate, ::popBack)
                    DemoRoute.OWNER_KEYS -> OwnerKeysScreen(::navigate, ::popBack)
                    DemoRoute.TEAM -> TeamScreen(::navigate, ::popBack)
                    DemoRoute.TEAM_CHAT -> TeamChatScreen(::navigate, ::popBack)
                    DemoRoute.TEAM_REFUSAL -> TeamRefusalScreen(::navigate, ::popBack)
                    DemoRoute.MEMBER_APPROVAL -> MemberApprovalScreen(::navigate, ::popBack)
                    DemoRoute.MEMBER_PERMISSIONS -> MemberPermissionsScreen(::navigate, ::popBack)
                    DemoRoute.HOLD_MEMBER -> HoldMemberScreen(::navigate, ::popBack)
                }
            }
        }

        if (showDirectory) {
            val sheetState = rememberModalBottomSheetState(skipPartiallyExpanded = true)
            val q = directoryQuery.trim().lowercase(Locale.US)
            val sectionsToShow = if (directorySection != null) {
                listOf(directorySection!!)
            } else {
                DemoSection.entries
            }

            ModalBottomSheet(
                onDismissRequest = { showDirectory = false },
                sheetState = sheetState,
                containerColor = x2f.surface,
            ) {
                Column(
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(horizontal = 16.dp),
                ) {
                    Text(
                        text = "X2F Demo Directory (${DemoRoute.entries.size} screens)",
                        fontSize = 20.sp,
                        fontWeight = FontWeight.Bold,
                        color = x2f.ink,
                    )
                    Text(
                        text = "Search or jump directly to any screen in Kotlin + Jetpack Compose",
                        fontSize = 13.sp,
                        color = x2f.inkMuted,
                    )
                    Spacer(Modifier.height(10.dp))

                    Surface(
                        shape = RoundedCornerShape(12.dp),
                        color = x2f.surfaceRaised,
                        border = BorderStroke(1.dp, x2f.line.copy(alpha = 0.25f)),
                        modifier = Modifier.fillMaxWidth(),
                    ) {
                        Column(
                            modifier = Modifier.padding(10.dp),
                            verticalArrangement = Arrangement.spacedBy(8.dp),
                        ) {
                            Row(
                                modifier = Modifier.fillMaxWidth(),
                                horizontalArrangement = Arrangement.SpaceBetween,
                                verticalAlignment = Alignment.CenterVertically,
                            ) {
                                Text(
                                    text = appState.connectionMessage,
                                    fontSize = 11.sp,
                                    fontWeight = FontWeight.SemiBold,
                                    color = when (appState.connectionState) {
                                        ConnectionState.CONNECTED -> x2f.good
                                        ConnectionState.ERROR -> x2f.danger
                                        ConnectionState.CHECKING -> x2f.caution
                                        ConnectionState.OFFLINE_DEMO -> x2f.escrow
                                    },
                                    maxLines = 1,
                                    overflow = TextOverflow.Ellipsis,
                                    modifier = Modifier.weight(1f),
                                )
                                Spacer(Modifier.width(8.dp))
                                FilterChipPill(
                                    label = if (appState.enforceFlagSecure) "FLAG_SECURE: ON" else "FLAG_SECURE: OFF",
                                    selected = appState.enforceFlagSecure,
                                    onClick = { appViewModel.setEnforceFlagSecure(!appState.enforceFlagSecure) },
                                )
                            }
                            Row(
                                modifier = Modifier.fillMaxWidth(),
                                verticalAlignment = Alignment.CenterVertically,
                                horizontalArrangement = Arrangement.spacedBy(6.dp),
                            ) {
                                OutlinedTextField(
                                    value = appState.serverUrl,
                                    onValueChange = { appViewModel.updateServerUrl(it) },
                                    placeholder = { Text("https://staging.x2f.example", fontSize = 12.sp, color = x2f.inkMuted) },
                                    singleLine = true,
                                    modifier = Modifier.weight(1f),
                                    shape = RoundedCornerShape(8.dp),
                                    colors = OutlinedTextFieldDefaults.colors(
                                        focusedBorderColor = x2f.escrow,
                                        unfocusedBorderColor = x2f.line.copy(alpha = 0.3f),
                                        focusedTextColor = x2f.ink,
                                        unfocusedTextColor = x2f.ink,
                                    ),
                                )
                                FilterChipPill(
                                    label = "Ping",
                                    selected = appState.liveMode,
                                    onClick = { appViewModel.pingServerAndRefreshOffers() },
                                )
                            }
                        }
                    }
                    Spacer(Modifier.height(10.dp))

                    OutlinedTextField(
                        value = directoryQuery,
                        onValueChange = { directoryQuery = it },
                        placeholder = { Text("Search 90 screens (e.g. Escrow, PGP, Staff…)", fontSize = 13.sp, color = x2f.inkMuted) },
                        leadingIcon = { Icon(Icons.Filled.Search, contentDescription = null, tint = x2f.inkMuted) },
                        singleLine = true,
                        modifier = Modifier.fillMaxWidth(),
                        shape = RoundedCornerShape(10.dp),
                        colors = OutlinedTextFieldDefaults.colors(
                            focusedBorderColor = x2f.monero,
                            unfocusedBorderColor = x2f.line.copy(alpha = 0.3f),
                            focusedTextColor = x2f.ink,
                            unfocusedTextColor = x2f.ink,
                        ),
                    )
                    Spacer(Modifier.height(8.dp))

                    Row(
                        modifier = Modifier
                            .fillMaxWidth()
                            .horizontalScroll(rememberScrollState()),
                        horizontalArrangement = Arrangement.spacedBy(6.dp),
                    ) {
                        FilterChipPill(
                            label = "All (${DemoRoute.entries.size})",
                            selected = directorySection == null,
                            onClick = { directorySection = null },
                        )
                        DemoSection.entries.forEach { sec ->
                            val count = DemoRoute.entries.count { it.section == sec }
                            FilterChipPill(
                                label = "${sec.label.substringBefore(" &").substringBefore(",")} ($count)",
                                selected = directorySection == sec,
                                onClick = { directorySection = if (directorySection == sec) null else sec },
                            )
                        }
                    }
                    Spacer(Modifier.height(10.dp))

                    LazyColumn(
                        modifier = Modifier
                            .fillMaxWidth()
                            .height(480.dp),
                        verticalArrangement = Arrangement.spacedBy(6.dp),
                    ) {
                        sectionsToShow.forEach { section ->
                            val routes = DemoRoute.entries.filter { route ->
                                route.section == section &&
                                    (q.isEmpty() ||
                                        route.title.lowercase(Locale.US).contains(q) ||
                                        route.name.lowercase(Locale.US).contains(q) ||
                                        section.label.lowercase(Locale.US).contains(q))
                            }
                            if (routes.isNotEmpty()) {
                                item(key = "header_${section.name}") {
                                    Text(
                                        text = "${section.label.uppercase(Locale.US)} (${routes.size})",
                                        fontSize = 11.sp,
                                        fontWeight = FontWeight.Bold,
                                        letterSpacing = 0.8.sp,
                                        color = if (section == DemoSection.STAFF || section == DemoSection.TEAM_OWNER) x2f.mod else x2f.escrow,
                                        modifier = Modifier.padding(top = 8.dp, bottom = 2.dp),
                                    )
                                }
                                items(routes, key = { it.name }) { route ->
                                    val isCurrent = route == currentRoute
                                    Surface(
                                        shape = RoundedCornerShape(10.dp),
                                        color = if (isCurrent) x2f.monero.copy(alpha = 0.16f) else x2f.surfaceRaised,
                                        border = BorderStroke(
                                            1.dp,
                                            if (isCurrent) x2f.monero else x2f.line.copy(alpha = 0.2f),
                                        ),
                                        modifier = Modifier
                                            .fillMaxWidth()
                                            .clickable {
                                                showDirectory = false
                                                // Each opening of Add a new address is a new form (never an earlier one's wallet).
                                                if (route == DemoRoute.LIVE_ADD_WALLET) addWalletSession += 1
                                                navigate(route)
                                            },
                                    ) {
                                        Row(
                                            modifier = Modifier
                                                .fillMaxWidth()
                                                .padding(horizontal = 14.dp, vertical = 11.dp),
                                            horizontalArrangement = Arrangement.SpaceBetween,
                                            verticalAlignment = Alignment.CenterVertically,
                                        ) {
                                            Text(
                                                text = route.title,
                                                fontSize = 14.sp,
                                                fontWeight = if (isCurrent) FontWeight.Bold else FontWeight.Medium,
                                                color = if (isCurrent) x2f.moneroInk else x2f.ink,
                                            )
                                            if (isCurrent) {
                                                Text(
                                                    text = "ACTIVE",
                                                    fontFamily = FontFamily.Monospace,
                                                    fontSize = 11.sp,
                                                    fontWeight = FontWeight.Bold,
                                                    color = x2f.moneroInk,
                                                )
                                            }
                                        }
                                    }
                                }
                            }
                        }
                        item { Spacer(Modifier.height(24.dp)) }
                    }
                }
            }
        }
    }
}

@Composable
private fun FilterChipPill(
    label: String,
    selected: Boolean,
    onClick: () -> Unit,
) {
    val x2f = LocalX2fColors.current
    Surface(
        shape = RoundedCornerShape(999.dp),
        color = if (selected) x2f.monero.copy(alpha = 0.18f) else x2f.surfaceRaised,
        border = BorderStroke(1.dp, if (selected) x2f.monero else x2f.line.copy(alpha = 0.25f)),
        modifier = Modifier.clickable(onClick = onClick),
    ) {
        Text(
            text = label,
            fontSize = 12.sp,
            fontWeight = if (selected) FontWeight.Bold else FontWeight.Normal,
            color = if (selected) x2f.moneroInk else x2f.inkMuted,
            modifier = Modifier.padding(horizontal = 10.dp, vertical = 6.dp),
        )
    }
}

/** How long a server URL edit must settle before the live trades list reloads. */
private const val LIVE_LIST_SETTLE_MS = 400L

/** The trade-start state while no flow is open (collected unconditionally). */
private val NO_TRADE_START: StateFlow<LiveTradeStartState?> = MutableStateFlow(null)

/** The back stack as route names, for rememberSaveable. */
private val BACK_STACK_SAVER = listSaver<SnapshotStateList<DemoRoute>, String>(
    save = { stack -> stack.map { it.name } },
    restore = { names -> mutableStateListOf(*names.mapNotNull { n -> DemoRoute.entries.firstOrNull { it.name == n } }.ifEmpty { listOf(DemoRoute.BROWSE) }.toTypedArray()) },
)

/** The live offers list's side, currency and method, for rememberSaveable. */
private val LIVE_OFFERS_QUERY_SAVER = Saver<LiveOffersQuery, List<String>>(
    save = { listOf(it.adSide, it.currency, it.methodId.orEmpty()) },
    restore = { LiveOffersQuery(it[0], it[1], it[2].ifEmpty { null }) },
)

/** The open live quote (none is not saved, so it restores as none), for rememberSaveable. */
private val LIVE_QUOTE_TARGET_SAVER = Saver<LiveQuoteTarget?, List<String>>(
    save = { t -> t?.let { listOf(it.adSide, it.methodId, it.currency, it.offerId) } },
    restore = { LiveQuoteTarget(it[0], it[1], it[2], it[3]) },
)

/** The live quote's typed amount, unit and picked wallet (and the offer they belong to), for rememberSaveable. */
private val QUOTE_DRAFT_SAVER = Saver<QuoteDraft?, List<String>>(
    save = { d -> d?.let { quoteDraftFields(it) } },
    restore = { quoteDraftOf(it) },
)
