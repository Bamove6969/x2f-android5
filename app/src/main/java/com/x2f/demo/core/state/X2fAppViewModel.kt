package com.x2f.demo.core.state

import android.app.Application
import androidx.lifecycle.AndroidViewModel
import androidx.lifecycle.viewModelScope
import com.x2f.demo.core.network.X2fApiClient
import com.x2f.demo.core.network.X2fApiEndpoints
import com.x2f.demo.core.network.X2fCookieJar
import com.x2f.demo.core.network.X2fSite
import com.x2f.demo.core.security.KeystoreCookiePersistence
import com.x2f.demo.core.security.KeystoreVault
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

    private val apiClient = X2fApiClient(
        baseUrlProvider = { _uiState.value.serverUrl },
        sessionCookieProvider = cookies.cookieHeaderProvider { "${_uiState.value.serverUrl.trim().trimEnd('/')}/v1/offers" },
    )

    /**
     * Typed `/v1/...` endpoint groups on the same server URL setting and [cookies]. The `Origin`
     * sent on writes is derived from [X2fAppUiState.serverUrl], so changing the server URL changes it too.
     */
    val endpoints = X2fApiEndpoints(
        trader = X2fSite(baseUrlProvider = { _uiState.value.serverUrl }),
        cookies = cookies,
    )

    fun updateServerUrl(url: String) {
        val previous = _uiState.value.serverUrl
        _uiState.update { it.copy(serverUrl = url) }
        // A different host must not keep (or be sent) the old server's session and device cookies.
        cookies.onBaseUrlChanged(previous, url)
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
        endpoints.close()
        super.onCleared()
    }
}
