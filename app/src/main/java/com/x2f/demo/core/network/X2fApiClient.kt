package com.x2f.demo.core.network

import io.ktor.client.HttpClient
import io.ktor.client.call.body
import io.ktor.client.HttpClientConfig
import io.ktor.client.engine.HttpClientEngine
import io.ktor.client.engine.okhttp.OkHttp
import io.ktor.client.plugins.HttpTimeout
import io.ktor.client.plugins.contentnegotiation.ContentNegotiation
import io.ktor.client.request.get
import io.ktor.client.request.header
import io.ktor.http.HttpHeaders
import io.ktor.http.isSuccess
import io.ktor.serialization.kotlinx.json.json
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json

@Serializable
data class ApiHealthResponse(
    val ok: Boolean = true,
    val status: String = "ok",
    val version: String? = null,
)

@Serializable
data class ApiOfferDto(
    val id: String = "",
    val side: String = "buy",
    val method: String = "Interac e-Transfer",
    val priceCad: Double = 250.0,
    val spreadPct: Double = 0.0,
    val minCad: Int = 50,
    val maxCad: Int = 2000,
    val traderName: String = "trader",
)

@Serializable
data class ApiOffersEnvelope(
    val offers: List<ApiOfferDto> = emptyList(),
)

/**
 * Native Kotlin Ktor client targeting `@x2f/api`.
 * Supports switching seamlessly between Offline Demo Mode and any live/staging `@x2f/api` URL.
 */
class X2fApiClient(
    private val baseUrlProvider: () -> String,
    /**
     * The `Cookie` header for the exact request URL, read from the shared [X2fCookieJar]
     * ([X2fCookieJar.cookieHeaderFor]). The URL and the header come from one base-URL read per request.
     */
    private val sessionCookieProvider: (requestUrl: String) -> String?,
    /** For tests (Ktor MockEngine); null uses OkHttp. */
    engine: HttpClientEngine? = null,
) {
    private val jsonConfig = Json {
        ignoreUnknownKeys = true
        isLenient = true
        coerceInputValues = true
    }

    private val configure: HttpClientConfig<*>.() -> Unit = {
        install(ContentNegotiation) {
            json(jsonConfig)
        }
        install(HttpTimeout) {
            requestTimeoutMillis = 8_000
            connectTimeoutMillis = 5_000
            socketTimeoutMillis = 8_000
        }
    }

    private val client = if (engine != null) HttpClient(engine, configure) else HttpClient(OkHttp, configure)

    private fun normalizedBase(): String = baseUrlProvider().trim().trimEnd('/')

    suspend fun checkHealth(): Result<ApiHealthResponse> = runCatching {
        val url = "${normalizedBase()}/health"
        val response = client.get(url) {
            sessionCookieProvider(url)?.let { header(HttpHeaders.Cookie, it) }
        }
        if (!response.status.isSuccess()) {
            error("HTTP ${response.status.value} from $url")
        }
        runCatching { response.body<ApiHealthResponse>() }
            .getOrElse { ApiHealthResponse(ok = true, status = "HTTP ${response.status.value}") }
    }

    suspend fun fetchOffers(): Result<List<ApiOfferDto>> = runCatching {
        val url = "${normalizedBase()}/v1/offers"
        val response = client.get(url) {
            sessionCookieProvider(url)?.let { header(HttpHeaders.Cookie, it) }
        }
        if (!response.status.isSuccess()) {
            error("HTTP ${response.status.value} from $url")
        }
        response.body<ApiOffersEnvelope>().offers
    }

    fun close() {
        client.close()
    }
}
