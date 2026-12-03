package com.x2f.demo.core.network

import com.x2f.demo.core.security.requireJsonTextDepth
import io.ktor.client.plugins.api.createClientPlugin
import io.ktor.client.plugins.cookies.CookiesStorage
import io.ktor.http.Cookie
import io.ktor.http.CookieEncoding
import io.ktor.http.HttpHeaders
import io.ktor.http.Url
import io.ktor.http.isSecure
import kotlinx.serialization.Serializable
import kotlinx.serialization.builtins.ListSerializer
import kotlinx.serialization.json.Json
import java.security.MessageDigest

/*
 * The app's one cookie jar (docs/android-auth.md §2-3, option A): the trader session
 * `__Host-x2f_session`, the staff session `__Host-x2f_staff`, the device cookie `__Host-x2f_dev`
 * (set by every login `start`, 400 days), the approval cookie `__Host-x2f_approval` (approve-on-device
 * polling) and, with device-bound sessions on, `__Host-x2f_bound`. Every X2F cookie is host-only,
 * `Secure`, `Path=/` and carries `Max-Age`; "Stay logged in" rotates the session cookie with a new
 * `Set-Cookie` (auth/sessions.ts `rotateSessionToken`), and logout / approval end clear cookies with an
 * empty value and an `Expires` in 1970 (`reply.clearCookie`).
 *
 * [X2fApiEndpoints] installs Ktor's `HttpCookies` over this storage, so every answer's `Set-Cookie` is
 * stored and every request sends the matching cookies; [X2fEventStream] and [X2fApiClient] read the
 * same jar through [X2fCookieJar.cookieHeaderFor]. Nothing else keeps a cookie.
 */

/**
 * Where the persistent part of an [X2fCookieJar] lives: one opaque string per key. Production uses
 * `KeystoreCookiePersistence` (core/security, Android Keystore AES-256-GCM, excluded from backup);
 * tests use [InMemory]. A write of null removes the key.
 */
interface X2fCookiePersistence {
    fun read(key: String): String?
    fun write(key: String, value: String?)

    /** Keeps nothing on disk: for unit tests and for a client that must forget everything on exit. */
    class InMemory : X2fCookiePersistence {
        private val map = HashMap<String, String>()
        @Synchronized override fun read(key: String): String? = map[key]
        @Synchronized override fun write(key: String, value: String?) {
            if (value == null) map.remove(key) else map[key] = value
        }
        @get:Synchronized val keys: Set<String> get() = map.keys.toSet()
        override fun toString(): String = "X2fCookiePersistence.InMemory(${map.size} keys)"
    }
}

/** One stored cookie. [value] is the secret part and never appears in [toString]. */
@Serializable
internal data class StoredCookie(
    val name: String,
    val value: String,
    /** Lower-case host (host-only) or the `Domain` attribute without a leading dot. */
    val domain: String,
    val hostOnly: Boolean,
    val path: String,
    val secure: Boolean,
    val httpOnly: Boolean,
    /** Epoch millis after which the cookie is gone; null for a session cookie (memory only). */
    val expiresAt: Long? = null,
) {
    fun isExpired(now: Long): Boolean = expiresAt != null && expiresAt <= now

    fun matches(url: Url): Boolean {
        val host = url.host.lowercase()
        val domainOk = if (hostOnly) host == domain else host == domain || host.endsWith(".$domain")
        return domainOk && pathMatches(url.encodedPath.ifEmpty { "/" }, path) && (!secure || url.protocol.isSecure())
    }

    fun sameSlot(other: StoredCookie): Boolean = name == other.name && domain == other.domain && path == other.path

    fun toKtor(): Cookie = Cookie(
        name = name,
        value = value,
        // RAW: the value goes back byte for byte as the server sent it.
        encoding = CookieEncoding.RAW,
        domain = domain,
        path = path,
        secure = secure,
        httpOnly = httpOnly,
    )

    override fun toString(): String =
        "StoredCookie(name=$name, value=<redacted>, domain=$domain, path=$path, expiresAt=$expiresAt)"
}

/** RFC 6265 §5.1.4 path-match. */
private fun pathMatches(requestPath: String, cookiePath: String): Boolean =
    requestPath == cookiePath ||
        (requestPath.startsWith(cookiePath) &&
            (cookiePath.endsWith("/") || requestPath.getOrNull(cookiePath.length) == '/'))

/**
 * An RFC 6265 cookie store for Ktor's `HttpCookies`, persisted encrypted through [persistence].
 *
 * - Keyed per host: the cookies of one domain (the trader host, the staff host) are one entry under
 *   `x2f_cookies_v1:<sha-256 of the domain>`, loaded on first use, so the hostname itself is not a
 *   plaintext preference key.
 * - Only cookies with an expiry (`Max-Age`, else `Expires`) are written to [persistence]; a cookie with
 *   neither lives in memory until the process ends, as in a browser. `Max-Age` wins over `Expires`.
 * - A `Set-Cookie` with an empty value, an `Expires` in the past, or `Max-Age` ≤ 0 (see
 *   [X2fSetCookieMaxAge]) deletes the cookie; a new value for the same name/domain/path replaces the old
 *   one (session rotation). Expired cookies are dropped on read.
 * - Browser prefix rules are enforced so a server answer cannot plant a weaker cookie under an X2F name:
 *   `Secure` cookies only from https, `__Secure-` needs `Secure`, `__Host-` needs `Secure`, `Path=/` and
 *   no `Domain`. A `Domain` that does not domain-match the answering host is refused, as is a `Domain`
 *   with no interior dot (`com`: no public-suffix list here, and every X2F cookie is host-only) or a
 *   `Domain` on an IP-literal host (RFC 6265 §5.1.3: IPs need an exact, host-only match).
 * - Values never reach [toString] or any log line.
 * - A [persistence] failure (e.g. a Keystore error) never crashes a request and never drops a cookie:
 *   the cookie stays in memory for this process and its stale disk entry is removed if possible. A domain
 *   whose read failed is not cached and its disk entry is never written this process, so a transient
 *   read error cannot wipe the stored device cookie. There is no plaintext fallback.
 * - On creation the orphaned [LEGACY_KEYS] (the pre-jar `session_cookie` vault entry) are deleted.
 *
 * Thread-safe; calls are short (one decrypt per domain on first use), so a plain monitor is used, which
 * also lets [cookieHeader] be called from non-suspending providers.
 */
class X2fCookieJar(
    private val persistence: X2fCookiePersistence = X2fCookiePersistence.InMemory(),
    private val clock: () -> Long = System::currentTimeMillis,
) : CookiesStorage {

    private val lock = Any()
    /** domain -> cookies, for every domain loaded from [persistence] or written this process. */
    private val byDomain = HashMap<String, MutableList<StoredCookie>>()
    /**
     * Domains whose latest [persistence] read threw and that have not been read since: their disk entry is
     * left untouched until a read succeeds (or an explicit clear deletes it).
     */
    private val unreadable = HashSet<String>()
    /** Memory-only cookies of [unreadable] domains; merged with the disk copy when a read succeeds. */
    private val pendingUnreadable = HashMap<String, MutableList<StoredCookie>>()
    /** Cookie names set or removed while their domain was [unreadable]: the disk copy of these is stale. */
    private val pendingTouched = HashMap<String, MutableSet<String>>()

    init {
        // The retired sessionCookieProvider kept the session cookie under its own vault key; nothing reads
        // it any more, so it must not linger on disk.
        for (key in LEGACY_KEYS) safeWrite(key, null)
    }

    private val _revision = kotlinx.coroutines.flow.MutableStateFlow(0L)

    /**
     * Bumped after every change to the jar (a cookie set or removed, a host cleared). For observers that
     * derive coarse facts from it (e.g. "has a trader session"), never cookie values.
     */
    val revision: kotlinx.coroutines.flow.StateFlow<Long> = _revision

    private fun changed() {
        _revision.value = _revision.value + 1
    }

    override suspend fun get(requestUrl: Url): List<Cookie> = matching(requestUrl).map { it.toKtor() }

    override suspend fun addCookie(requestUrl: Url, cookie: Cookie) {
        val now = clock()
        val stored = normalize(requestUrl, cookie, now) ?: return
        synchronized(lock) {
            val list = load(stored.domain)
            touch(stored.domain, stored.name)
            val before = list.size
            val hadPersistent = list.any { it.expiresAt != null }
            list.removeAll { it.sameSlot(stored) }
            val deleting = stored.value.isEmpty() || stored.isExpired(now)
            if (!deleting) list += stored
            if (hadPersistent || stored.expiresAt != null || list.size != before) save(stored.domain, list, now)
        }
        changed()
    }

    /** The `Cookie` header value for [url] (`name=value; ...`), or null when no cookie matches. */
    fun cookieHeader(url: Url): String? =
        matching(url).takeIf { it.isNotEmpty() }?.joinToString("; ") { "${it.name}=${it.value}" }

    /**
     * The `Cookie` header for the exact request URL [requestUrl], for code that sets the header itself
     * ([KtorSseConnector], [X2fApiClient]); null when it does not parse or no cookie matches.
     */
    fun cookieHeaderFor(requestUrl: String): String? =
        runCatching { Url(requestUrl.trim()) }.getOrNull()?.let(::cookieHeader)

    /** Removes the cookie [name] that [url] would send (any path), e.g. after a `Max-Age=0`. */
    fun remove(url: Url, name: String) {
        val now = clock()
        synchronized(lock) {
            for (domain in candidateDomains(url.host.lowercase())) {
                val list = load(domain)
                touch(domain, name)
                if (list.removeAll { it.name == name && it.matches(url) }) save(domain, list, now)
            }
        }
        changed()
    }

    /** Forgets every cookie on [url]'s host and its parent domains (e.g. on a server URL change). */
    fun clearHost(url: Url) = clearDomains(candidateDomains(url.host.lowercase()))

    /**
     * Call when the API base URL changes from [oldBaseUrl] to [newBaseUrl]: when the host differs, the
     * cookies the old host would send are forgotten, in memory and on disk, so an old server's session
     * never outlives the switch: its own host-only cookies (even when the old host is a parent of the new
     * one) and its `Domain` cookies, except a `Domain` cookie on a parent domain the new host also
     * domain-matches, which is shared with the new host by design. Host-only cookies of other hosts are
     * untouched. A change of scheme, port or path on the same host keeps the cookies (not port-scoped).
     */
    fun onBaseUrlChanged(oldBaseUrl: String, newBaseUrl: String) {
        val oldHost = hostOf(oldBaseUrl) ?: return
        val newHost = hostOf(newBaseUrl)
        if (oldHost == newHost) return
        val shared = newHost?.let(::candidateDomains).orEmpty().toSet()
        val now = clock()
        synchronized(lock) {
            for (domain in candidateDomains(oldHost)) {
                val list = load(domain)
                if (domain == oldHost && domain in unreadable) {
                    // Its entry could not be read, so the old session may still be on disk: delete it
                    // outright rather than let it come back once reads work again.
                    clearDomain(domain)
                    continue
                }
                val dropped = list.removeAll { c ->
                    if (c.hostOnly) domain == oldHost else domain !in shared
                }
                if (dropped) save(domain, list, now)
            }
        }
        changed()
    }

    private fun clearDomains(domains: List<String>) {
        synchronized(lock) { domains.forEach(::clearDomain) }
        changed()
    }

    /**
     * An explicit clear deletes the disk entry even when it was unreadable (deleting cannot lose a cookie
     * the caller wants kept), and caches the domain as empty so nothing comes back from disk. Caller holds [lock].
     */
    private fun clearDomain(domain: String) {
        pendingUnreadable.remove(domain)
        pendingTouched.remove(domain)
        byDomain[domain] = mutableListOf()
        if (safeWrite(keyOf(domain), null)) unreadable -= domain
    }

    /** Names (never values) of the cookies [url] would send; for diagnostics and tests. */
    fun cookieNames(url: Url): List<String> = matching(url).map { it.name }

    /** Shared with the event stream and other clients: closing one Ktor client must not drop it. */
    override fun close() = Unit

    override fun toString(): String = synchronized(lock) {
        "X2fCookieJar(${byDomain.entries.joinToString { (d, l) -> "$d=${l.map { it.name }}" }})"
    }

    private fun matching(url: Url): List<StoredCookie> {
        val now = clock()
        val host = url.host.lowercase()
        synchronized(lock) {
            val out = ArrayList<StoredCookie>()
            for (domain in candidateDomains(host)) {
                val list = load(domain)
                if (list.removeAll { it.isExpired(now) }) save(domain, list, now)
                list.filterTo(out) { it.matches(url) }
            }
            // RFC 6265 §5.4: longer paths first.
            return out.sortedByDescending { it.path.length }
        }
    }

    /** Records that [name] changed in memory while [domain] is unreadable. Caller holds [lock]. */
    private fun touch(domain: String, name: String) {
        if (domain in unreadable && domain !in byDomain) pendingTouched.getOrPut(domain) { mutableSetOf() } += name
    }

    /**
     * The cookies of [domain]. A [persistence] read that throws is not cached (the next call retries) and
     * marks [domain] [unreadable], so [save] never overwrites the entry it could not read. When a later read
     * succeeds, the domain is readable again: cookies changed meanwhile (set, rotated or deleted) replace
     * their disk copies, and the merged list is saved so the disk matches memory. Caller holds [lock].
     */
    private fun load(domain: String): MutableList<StoredCookie> {
        byDomain[domain]?.let { return it }
        val read = runCatching { persistence.read(keyOf(domain)) }
        if (read.isFailure) {
            unreadable += domain
            // Not cached: a later read may succeed. Cookies set meanwhile are kept in a memory-only list.
            return pendingUnreadable.getOrPut(domain) { mutableListOf() }
        }
        val raw = read.getOrNull()
        val loaded = raw?.let { runCatching { requireJsonTextDepth(it); json.decodeFromString(listSerializer, it) }.getOrNull() }
            ?.filter { it.domain == domain && it.expiresAt != null }
            .orEmpty()
        // Cookies set or deleted while the entry was unreadable win over the disk copy.
        val pending = pendingUnreadable.remove(domain).orEmpty()
        val touched = pendingTouched.remove(domain).orEmpty()
        val list = (loaded.filterNot { d -> d.name in touched || pending.any { it.sameSlot(d) } } + pending).toMutableList()
        byDomain[domain] = list
        if (unreadable.remove(domain) && touched.isNotEmpty()) save(domain, list, clock())
        return list
    }

    private fun save(domain: String, list: List<StoredCookie>, now: Long) {
        // Never overwrite (and so wipe) an entry this process could not read.
        if (domain in unreadable) return
        val persistent = list.filter { it.expiresAt != null && !it.isExpired(now) }
        val key = keyOf(domain)
        val value = if (persistent.isEmpty()) null else json.encodeToString(listSerializer, persistent)
        // The in-memory list is already updated, so a failed write keeps the cookie for this process. A
        // failed write must not leave the previous (e.g. pre-rotation) value on disk either: remove it.
        if (!safeWrite(key, value) && value != null) safeWrite(key, null)
    }

    /** Writes through [persistence]; false (never an exception, never a plaintext fallback) on failure. */
    private fun safeWrite(key: String, value: String?): Boolean =
        runCatching { persistence.write(key, value) }.isSuccess

    /**
     * The Set-Cookie as stored, or null when a browser would ignore it. Deletions come back with an
     * empty value or a past [StoredCookie.expiresAt].
     */
    private fun normalize(url: Url, c: Cookie, now: Long): StoredCookie? {
        if (c.name.isBlank()) return null
        val host = url.host.lowercase()
        val httpsAnswer = url.protocol.isSecure()
        if (c.secure && !httpsAnswer) return null
        val attrDomain = c.domain?.trim()?.trimStart('.')?.lowercase()?.takeIf { it.isNotEmpty() }
        if (attrDomain != null) {
            if (host != attrDomain && !host.endsWith(".$attrDomain")) return null
            // No public-suffix list: refuse a TLD-like Domain (`com`) and any Domain on an IP host.
            if (!attrDomain.trimEnd('.').contains('.') || isIpLiteral(host)) return null
        }
        val path = c.path?.takeIf { it.startsWith("/") } ?: defaultPath(url)
        if (c.name.startsWith("__Secure-") && !c.secure) return null
        if (c.name.startsWith("__Host-") && (!c.secure || attrDomain != null || path != "/")) return null
        val expiresAt = when {
            c.maxAge > 0 -> now + c.maxAge * 1000L
            else -> c.expires?.timestamp
        }
        return StoredCookie(
            name = c.name,
            value = c.value,
            domain = attrDomain ?: host,
            hostOnly = attrDomain == null,
            path = path,
            secure = c.secure,
            httpOnly = c.httpOnly,
            expiresAt = expiresAt,
        )
    }

    companion object {
        private const val KEY_PREFIX = "x2f_cookies_v1:"

        /** Vault keys of earlier cookie storage, deleted when a jar is created. */
        internal val LEGACY_KEYS = listOf("session_cookie")
        private val json = Json { ignoreUnknownKeys = true }
        private val listSerializer = ListSerializer(StoredCookie.serializer())

        internal fun keyOf(domain: String): String {
            val digest = MessageDigest.getInstance("SHA-256").digest(domain.toByteArray(Charsets.UTF_8))
            return KEY_PREFIX + digest.joinToString("") { "%02x".format(it) }
        }

        private fun hostOf(baseUrl: String): String? =
            runCatching { Url(baseUrl.trim()).host.lowercase() }.getOrNull()?.takeIf { it.isNotEmpty() }

        /** The host itself and each parent domain (`a.b.example` → `a.b.example`, `b.example`, `example`). */
        private fun candidateDomains(host: String): List<String> {
            if (host.isEmpty()) return emptyList()
            // An IP literal has no parent domains.
            if (isIpLiteral(host)) return listOf(host)
            val labels = host.split('.')
            return labels.indices.map { labels.drop(it).joinToString(".") }
        }

        private fun isIpLiteral(host: String): Boolean =
            host.all { it.isDigit() || it == '.' } || host.contains(':') || host.startsWith('[')

        /** RFC 6265 §5.1.4 default-path: the request path up to (not including) its last `/`. */
        private fun defaultPath(url: Url): String {
            val p = url.encodedPath
            if (!p.startsWith("/")) return "/"
            val i = p.lastIndexOf('/')
            return if (i <= 0) "/" else p.substring(0, i)
        }
    }
}

/**
 * Ktor 2.3 parses `Max-Age=0` (and negative values) to the same `0` as "no Max-Age", so `HttpCookies`
 * alone would keep such a cookie as a session cookie. Installed AFTER `HttpCookies` (same receive phase,
 * so it runs after the cookie was stored), this reads the raw `Set-Cookie` lines and removes every
 * cookie whose `Max-Age` is ≤ 0, as a browser would.
 */
internal fun x2fSetCookieMaxAgePlugin(jar: X2fCookieJar) = createClientPlugin("X2fSetCookieMaxAge") {
    onResponse { response ->
        val lines = response.headers.getAll(HttpHeaders.SetCookie) ?: return@onResponse
        val url = response.call.request.url
        for (line in lines) {
            val parts = line.split(';')
            val name = parts.first().substringBefore('=').trim()
            if (name.isEmpty()) continue
            val maxAge = parts.drop(1)
                .map { it.trim() }
                .firstOrNull { it.substringBefore('=').trim().equals("max-age", ignoreCase = true) }
                ?.substringAfter('=')?.trim()?.toLongOrNull()
            if (maxAge != null && maxAge <= 0) jar.remove(url, name)
        }
    }
}
