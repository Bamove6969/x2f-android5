package com.x2f.demo

import com.x2f.demo.core.network.X2fApiClient
import io.ktor.client.engine.mock.MockEngine
import io.ktor.client.engine.mock.respond
import io.ktor.http.HttpHeaders
import io.ktor.http.HttpStatusCode
import io.ktor.http.headersOf
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Test

class X2fApiClientTest {
    @Test
    fun cookieProviderGetsTheExactRequestUrlFromOneBaseRead() = runBlocking {
        val seen = mutableListOf<Pair<String, String?>>()
        val engine = MockEngine { request ->
            seen += request.url.toString() to request.headers[HttpHeaders.Cookie]
            respond("""{"offers":[]}""", HttpStatusCode.OK, headersOf(HttpHeaders.ContentType, "application/json"))
        }
        val bases = ArrayDeque(listOf("https://a.example/ ", "https://b.example"))
        val cookieUrls = mutableListOf<String>()
        val client = X2fApiClient(
            baseUrlProvider = { bases.removeFirst() },
            sessionCookieProvider = { url -> cookieUrls += url; "c=${url.substringAfter("//").substringBefore('/')}" },
            engine = engine,
        )
        client.checkHealth().getOrThrow()
        client.fetchOffers().getOrThrow()
        assertEquals(listOf("https://a.example/health", "https://b.example/v1/offers"), cookieUrls)
        assertEquals(
            listOf("https://a.example/health" to "c=a.example", "https://b.example/v1/offers" to "c=b.example"),
            seen,
        )
        client.close()
    }
}
