package com.x2f.demo

import com.x2f.demo.core.network.X2fActiveBaseUrl
import com.x2f.demo.core.network.X2fCookieJar
import com.x2f.demo.core.network.X2fCookiePersistence
import io.ktor.http.Cookie
import io.ktor.http.Url
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class X2fActiveBaseUrlTest {

    private val changes = mutableListOf<Pair<String, String>>()
    private val saved = mutableListOf<String>()

    private fun tracker(initial: String?) =
        X2fActiveBaseUrl(initial, onHostChanged = { o, n -> changes += o to n }, persist = { saved += it })

    @Test
    fun hostChangedComparesHostsOnly() {
        assertFalse(X2fActiveBaseUrl.hostChanged("https://x2f.example", "http://X2F.example:8443/api/"))
        assertTrue(X2fActiveBaseUrl.hostChanged("https://x2f.example", "https://other.example"))
    }

    @Test
    fun typingWithoutARequestClearsNothing() {
        val t = tracker("https://x2f.example")
        // Field edits never call use(); only requests do. Typing another host then the original back:
        t.use("https://x2f.example")
        assertTrue(changes.isEmpty())
        assertTrue(saved.isEmpty())
        assertEquals("https://x2f.example", t.current)
    }

    @Test
    fun firstRequestToANewHostClearsOnceAndIsPersisted() {
        val t = tracker("https://x2f.example")
        assertEquals("https://new.example ", t.use("https://new.example "))
        t.use("https://new.example")
        assertEquals(listOf("https://x2f.example" to "https://new.example"), changes)
        assertEquals(listOf("https://new.example"), saved)
        assertEquals("https://new.example", t.current)
    }

    @Test
    fun sameHostDifferentPortIsRememberedWithoutClearing() {
        val t = tracker("https://x2f.example")
        t.use("https://x2f.example:8443/")
        assertTrue(changes.isEmpty())
        assertEquals(listOf("https://x2f.example:8443/"), saved)
    }

    @Test
    fun firstRunHasNothingToClear() {
        val t = tracker(null)
        t.use("https://x2f.example")
        assertTrue(changes.isEmpty())
        assertEquals(listOf("https://x2f.example"), saved)
    }

    @Test
    fun persistFailureDoesNotBreakTheRequest() {
        val t = X2fActiveBaseUrl("https://x2f.example", onHostChanged = { _, _ -> }, persist = { error("vault") })
        assertEquals("https://new.example", t.use("https://new.example"))
        assertEquals("https://new.example", t.current)
    }

    @Test
    fun wiredToTheJarClearsTheOldHostOnlyOnUse() = runBlocking {
        val jar = X2fCookieJar(X2fCookiePersistence.InMemory()) { 1_800_000_000_000L }
        val old = Url("https://x2f.example/v1/trades")
        jar.addCookie(old, Cookie("__Host-x2f_session", "s", maxAge = 60, path = "/", secure = true))
        val t = X2fActiveBaseUrl("https://x2f.example", onHostChanged = jar::onBaseUrlChanged)
        var field = "https://other.example" // user typed another host...
        field = "https://x2f.example" // ...and back, before any request
        t.use(field)
        assertEquals("__Host-x2f_session=s", jar.cookieHeader(old))
        t.use("https://other.example")
        assertNull(jar.cookieHeader(old))
    }
}
