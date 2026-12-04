package com.x2f.demo.core.escrow

import java.io.File
import java.security.KeyStore
import java.security.cert.X509Certificate
import java.util.Base64

/**
 * The CA bundle native wallet2 verifies an https node proxy against. Android gives native OpenSSL no CA store, so
 * without a bundle every https connection fails verification (closed, but never working). The web's wallet gets
 * the browser's TLS, which trusts the platform's CAs; this writes the same set for OpenSSL (`SSL_CERT_FILE`).
 *
 * Only the platform's own CAs (`AndroidCAStore` aliases `system:…`) are written, never `user:…` ones: an app
 * targeting API 24+ does not trust user-installed CAs for its own TLS either, and one is how a device gets a
 * man-in-the-middle CA. A CA the user disabled is not listed by AndroidCAStore at all.
 */
object SystemCaBundle {
    const val FILE_NAME = "x2f-daemon-ca.pem"

    /** PEM of the [entries] (alias to certificate) whose alias names a system CA, in alias order; "" when none. */
    fun pem(entries: Map<String, X509Certificate>): String {
        val out = StringBuilder()
        val mime = Base64.getMimeEncoder(64, "\n".toByteArray())
        for ((alias, cert) in entries.toSortedMap()) {
            if (!alias.startsWith(SYSTEM_PREFIX)) continue
            out.append("-----BEGIN CERTIFICATE-----\n")
            out.append(mime.encodeToString(cert.encoded))
            out.append("\n-----END CERTIFICATE-----\n")
        }
        return out.toString()
    }

    /** The platform's CAs (AndroidCAStore); empty where there is none (a JVM). */
    fun platformEntries(): Map<String, X509Certificate> = try {
        val ks = KeyStore.getInstance("AndroidCAStore").apply { load(null) }
        ks.aliases().toList().mapNotNull { a -> (ks.getCertificate(a) as? X509Certificate)?.let { a to it } }.toMap()
    } catch (_: Exception) {
        emptyMap()
    }

    /**
     * Writes the bundle into [dir] (replacing the last one, atomically) and answers its absolute path, or null when
     * there is no system CA or the file could not be written: wallet2 then has no CA file and an https daemon fails
     * verification (closed).
     */
    fun write(dir: File, entries: Map<String, X509Certificate> = platformEntries()): String? {
        return try {
            // Inside the try: a certificate that cannot be encoded is no bundle, never an exception to the caller.
            val text = pem(entries)
            if (text.isEmpty()) return null
            dir.mkdirs()
            val target = File(dir, FILE_NAME)
            val tmp = File(dir, "$FILE_NAME.tmp")
            tmp.writeText(text, Charsets.US_ASCII)
            if (!tmp.renameTo(target)) {
                tmp.delete()
                return null
            }
            target.absolutePath
        } catch (_: Exception) {
            null
        }
    }

    private const val SYSTEM_PREFIX = "system:"
}

/**
 * The CA bundle path for an https node proxy, made on first use: [NativeMultisigSession] asks for it when a wallet
 * first connects, on the wallet lane (never the main thread, and never for a wallet that is not connected). A path,
 * once made, is kept for the process; a failed make (null or an exception) is not kept, so the next connect makes it
 * again. One instance is shared by every session of an engine.
 */
class MemoCaFile(private val make: () -> String?) : () -> String? {
    @Volatile private var made: String? = null

    @Synchronized
    override fun invoke(): String? {
        made?.let { return it }
        val path = try {
            make()
        } catch (_: Exception) {
            null
        }
        if (path != null) made = path
        return path
    }
}
