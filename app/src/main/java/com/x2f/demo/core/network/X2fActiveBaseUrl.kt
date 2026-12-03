package com.x2f.demo.core.network

/**
 * The API base URL the app last actually sent a request to, as opposed to the text in the server URL
 * field. Editing the field changes nothing here; every request reads its base URL through [use], and only
 * then, when the host differs from the last one used, [onHostChanged] runs (the cookie jar forgets the
 * old host, [X2fCookieJar.onBaseUrlChanged]) and the new URL is remembered through [persist]. So typing a
 * different host and then the original one back, without a request in between, clears nothing.
 *
 * [initial] is the last used URL from a previous run (null on first run: nothing to clear). Thread-safe.
 */
class X2fActiveBaseUrl(
    initial: String?,
    private val onHostChanged: (oldBaseUrl: String, newBaseUrl: String) -> Unit,
    private val persist: (String) -> Unit = {},
) {
    private var active: String? = initial?.trim()?.takeIf { it.isNotEmpty() }

    /** Marks [baseUrl] as used for a request and returns it unchanged. */
    @Synchronized
    fun use(baseUrl: String): String {
        val url = baseUrl.trim()
        val previous = active
        if (url == previous) return baseUrl
        if (previous != null && hostChanged(previous, url)) onHostChanged(previous, url)
        active = url
        runCatching { persist(url) }
        return baseUrl
    }

    @get:Synchronized
    val current: String? get() = active

    companion object {
        /** True when [old] and [new] name different hosts (case-insensitive; scheme, port and path ignored). */
        fun hostChanged(old: String, new: String): Boolean = hostOf(old) != hostOf(new)

        private fun hostOf(url: String): String? =
            runCatching { io.ktor.http.Url(url.trim()).host.lowercase() }.getOrNull()
    }
}
