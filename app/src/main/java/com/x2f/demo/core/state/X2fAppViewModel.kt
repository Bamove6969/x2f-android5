package com.x2f.demo.core.state

import com.x2f.demo.core.escrow.LocalEscrowStore
import com.x2f.demo.core.escrow.asNativeWalletPasswordVault
import com.x2f.demo.core.escrow.asSignalsVault
import com.x2f.demo.core.security.EscrowBackupLedger
import com.x2f.demo.core.security.EscrowBackupPin
import com.x2f.demo.core.security.asBackupPinVault
import android.app.Application
import androidx.lifecycle.AndroidViewModel
import androidx.lifecycle.viewModelScope
import com.x2f.demo.core.network.X2fActiveBaseUrl
import com.x2f.demo.core.network.X2fApiClient
import com.x2f.demo.core.network.X2fApiEndpoints
import com.x2f.demo.core.network.X2fCookieJar
import com.x2f.demo.core.network.X2fSite
import com.x2f.demo.core.security.KeystoreCookiePersistence
import com.x2f.demo.core.security.KeystoreVault
import com.x2f.demo.core.security.WalletRecordStore
import com.x2f.demo.core.security.asWalletRecordVault
import com.x2f.demo.model.DemoFixtures
import com.x2f.demo.model.DemoOffer
import com.x2f.demo.model.TradeSide
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch

enum class ConnectionState {
    OFFLINE_DEMO,
    CHECKING,
    CONNECTED,
    ERROR,
}

data class X2fAppUiState(
    val serverUrl: String = DEFAULT_STAGING_URL,
    val liveMode: Boolean = false,
    val connectionState: ConnectionState = ConnectionState.OFFLINE_DEMO,
    val connectionMessage: String = "Offline Demo Mode (local fixtures)",
    val enforceFlagSecure: Boolean = true,
    val liveOffers: List<DemoOffer> = DemoFixtures.offers,
) {
    companion object {
        const val DEFAULT_STAGING_URL = "http://10.0.2.2:3001"
    }
}

class X2fAppViewModel(application: Application) : AndroidViewModel(application) {
    private val vault = KeystoreVault(application.applicationContext)

    private val _uiState = MutableStateFlow(
        X2fAppUiState(
            serverUrl = vault.getSecret(KeystoreVault.KEY_SERVER_URL)
                ?: X2fAppUiState.DEFAULT_STAGING_URL,
        )
    )
    val uiState: StateFlow<X2fAppUiState> = _uiState.asStateFlow()

    /**
     * The one cookie jar (session, device, approval cookies), encrypted in [vault] per host. Shared by
     * [endpoints] (which stores every `Set-Cookie`), [apiClient] and any [com.x2f.demo.core.network.X2fEventStream].
     */
    val cookies = X2fCookieJar(KeystoreCookiePersistence(vault))

    /**
     * The server URL last used for a request. Every request reads [X2fAppUiState.serverUrl] through it,
     * so the old host's cookies are cleared when a request first goes to a new host, not while typing.
     * Seeded from the vault; before this key existed, the saved server URL was the one in use.
     */
    private val activeBaseUrl = X2fActiveBaseUrl(
        initial = vault.getSecret(KeystoreVault.KEY_ACTIVE_SERVER_URL) ?: vault.getSecret(KeystoreVault.KEY_SERVER_URL),
        onHostChanged = cookies::onBaseUrlChanged,
        persist = { vault.putSecret(KeystoreVault.KEY_ACTIVE_SERVER_URL, it) },
    )

    private fun usedServerUrl(): String = activeBaseUrl.use(_uiState.value.serverUrl)

    private val apiClient = X2fApiClient(
        baseUrlProvider = ::usedServerUrl,
        sessionCookieProvider = cookies::cookieHeaderFor,
    )

    /**
     * Typed `/v1/...` endpoint groups on the same server URL setting and [cookies]. The `Origin`
     * sent on writes is derived from [X2fAppUiState.serverUrl], so changing the server URL changes it too.
     */
    val endpoints = X2fApiEndpoints(
        trader = X2fSite(baseUrlProvider = ::usedServerUrl),
        cookies = cookies,
    )

    /** The live trade room's dependencies (one stream, one PayoutPinStore), on [endpoints] and [cookies]. */
    private val liveTradeLazy = lazy {
        LiveTradeGraph.create(
            vault, endpoints, cookies, ::usedServerUrl, viewModelScope, application.noBackupFilesDir,
            backupUploader = { escrowBackup.uploader },
            // A purged trade's backup digest goes with it (the API deletes the backup itself with the trade).
            localPurges = mapOf<String, suspend (String) -> Unit>("escrow-backup" to { code -> backupLedger.forget(code) }),
        )
    }

    private val backupLedger by lazy { EscrowBackupLedger(vault.asBackupPinVault()) }

    /** The escrow-key backup (EscrowBackupModel.kt): the pinned PGP key, the uploader and the restore, on the vault. */
    val escrowBackup: EscrowBackupService by lazy {
        EscrowBackupService(
            api = endpoints.escrowBackup,
            vault = vault.asSignalsVault(),
            passwordVault = vault.asNativeWalletPasswordVault(),
            pinStore = EscrowBackupPin(vault.asBackupPinVault()),
            ledger = backupLedger,
            codes = { EscrowBackupService.heldCodes(vault.keys().filter { it.startsWith(LocalEscrowStore.CONFIRMED_KEY_PREFIX) }) },
            scope = viewModelScope,
        )
    }
    val liveTrade: LiveTradeGraph by liveTradeLazy

    /** The payout addresses typed on this device (Keystore vault), checked against the API's wallet list by the live quote. */
    val walletRecords: WalletRecordStore by lazy { WalletRecordStore(vault.asWalletRecordVault(), liveTrade.payoutPins) }

    /**
     * Lien recovery (Liens.kt, Q2): signs "pay my recoveries to this wallet" with this device's identity from the
     * disputed trade, read from that trade's escrow record in the Keystore vault (never written here).
     */
    val recoveryAddressSigner: RecoveryAddressSigner by lazy { VaultRecoveryAddressSigner(EscrowRunStore(vault.asSignalsVault())) }

    /** The quote's single-use pending take (PendingTake.kt), in the Keystore vault so it survives process death. */
    val pendingTakes: PendingTakes by lazy { VaultPendingTakes(vault.asPendingTakeVault()) }

    fun updateServerUrl(url: String) {
        // Only the text and the saved setting change here; cookies are cleared by [activeBaseUrl] when a
        // request actually goes to a different host.
        _uiState.update { it.copy(serverUrl = url) }
        vault.putSecret(KeystoreVault.KEY_SERVER_URL, url.trim())
    }

    fun setEnforceFlagSecure(enabled: Boolean) {
        _uiState.update { it.copy(enforceFlagSecure = enabled) }
    }

    fun setLiveMode(enabled: Boolean) {
        if (!enabled) {
            _uiState.update {
                it.copy(
                    liveMode = false,
                    connectionState = ConnectionState.OFFLINE_DEMO,
                    connectionMessage = "Offline Demo Mode (local fixtures)",
                    liveOffers = DemoFixtures.offers,
                )
            }
        } else {
            _uiState.update { it.copy(liveMode = true) }
            pingServerAndRefreshOffers()
        }
    }

    fun pingServerAndRefreshOffers() {
        viewModelScope.launch {
            _uiState.update {
                it.copy(
                    connectionState = ConnectionState.CHECKING,
                    connectionMessage = "Pinging ${it.serverUrl.trim()}…",
                )
            }
            val health = apiClient.checkHealth()
            health.fold(
                onSuccess = { h ->
                    val offersRes = apiClient.fetchOffers()
                    val mapped = offersRes.getOrNull()?.mapIndexed { idx, dto ->
                        DemoOffer(
                            id = dto.id.ifBlank { "live-$idx" },
                            traderName = dto.traderName,
                            initials = dto.traderName.take(2).uppercase(),
                            side = if (dto.side.equals("sell", ignoreCase = true)) TradeSide.SELL else TradeSide.BUY,
                            method = dto.method,
                            priceCad = dto.priceCad,
                            spreadPct = dto.spreadPct,
                            minCad = dto.minCad,
                            maxCad = dto.maxCad,
                            tradesCount = 0,
                            avgReleaseMin = 5,
                            badges = listOf("Live API"),
                        )
                    }.orEmpty()
                    _uiState.update {
                        it.copy(
                            liveMode = true,
                            connectionState = ConnectionState.CONNECTED,
                            connectionMessage = "Connected (${h.status}) · ${if (mapped.isNotEmpty()) "${mapped.size} live offers" else "using demo fallback offers"}",
                            liveOffers = mapped.ifEmpty { DemoFixtures.offers },
                        )
                    }
                },
                onFailure = { err ->
                    _uiState.update {
                        it.copy(
                            connectionState = ConnectionState.ERROR,
                            connectionMessage = "Unreachable: ${err.message ?: "network error"} (demo fixtures active)",
                        )
                    }
                },
            )
        }
    }

    override fun onCleared() {
        apiClient.close()
        if (liveTradeLazy.isInitialized()) liveTrade.close()
        endpoints.close()
        super.onCleared()
    }
}
