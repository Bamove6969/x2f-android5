package com.x2f.demo.core.security

import android.content.Context
import android.security.keystore.KeyGenParameterSpec
import android.security.keystore.KeyProperties
import android.util.Base64
import java.security.KeyStore
import javax.crypto.Cipher
import javax.crypto.KeyGenerator
import javax.crypto.SecretKey
import javax.crypto.spec.GCMParameterSpec

/**
 * Hardware-backed Android Keystore (AES-256-GCM) vault for sensitive local state:
 * the cookie jar (session, device and approval cookies, via `KeystoreCookiePersistence`),
 * the buyer's pinned payout addresses (one entry per address, via `PayoutPinStore`), and server endpoint config.
 * Never writes plaintext secrets to SharedPreferences or disk.
 */
class KeystoreVault(context: Context) {
    private val prefs = context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)

    private fun getOrCreateKey(): SecretKey {
        val ks = KeyStore.getInstance(ANDROID_KEYSTORE).apply { load(null) }
        val existing = ks.getKey(KEY_ALIAS, null) as? SecretKey
        if (existing != null) return existing

        val generator = KeyGenerator.getInstance(KeyProperties.KEY_ALGORITHM_AES, ANDROID_KEYSTORE)
        val spec = KeyGenParameterSpec.Builder(
            KEY_ALIAS,
            KeyProperties.PURPOSE_ENCRYPT or KeyProperties.PURPOSE_DECRYPT,
        )
            .setBlockModes(KeyProperties.BLOCK_MODE_GCM)
            .setEncryptionPaddings(KeyProperties.ENCRYPTION_PADDING_NONE)
            .setKeySize(256)
            .build()
        generator.init(spec)
        return generator.generateKey()
    }

    /**
     * Encrypts and stores [value]. [sync] writes with `commit()` and throws when the write did not reach
     * disk (for state that must be durable before the caller goes on, e.g. the chat's replay guard);
     * otherwise `apply()`, as every caller had before.
     */
    fun putSecret(key: String, value: String, sync: Boolean = false) {
        val cipher = Cipher.getInstance(TRANSFORMATION)
        cipher.init(Cipher.ENCRYPT_MODE, getOrCreateKey())
        val iv = cipher.iv
        val ciphertext = cipher.doFinal(value.toByteArray(Charsets.UTF_8))
        val encoded = Base64.encodeToString(iv + ciphertext, Base64.NO_WRAP)
        val edit = prefs.edit().putString(key, encoded)
        if (sync) check(edit.commit()) { "vault write failed" } else edit.apply()
    }

    fun getSecret(key: String): String? {
        val encoded = prefs.getString(key, null) ?: return null
        return runCatching { decrypt(encoded) }.getOrNull()
    }

    /**
     * Like [getSecret], but tells "failed" from "missing": null when [key] is absent or its entry can never
     * be decrypted (corrupt, or sealed with a key that no longer exists), so a caller may overwrite it; throws
     * when decryption failed for another (possibly transient) reason, e.g. the Keystore being unavailable.
     */
    fun getSecretOrThrow(key: String): String? {
        val encoded = prefs.getString(key, null) ?: return null
        return try {
            decrypt(encoded)
        } catch (e: Exception) {
            if (isPermanentDecryptFailure(e)) null else throw e
        }
    }

    /** Whether an entry exists under [key], whether or not it can be decrypted. */
    fun contains(key: String): Boolean = prefs.contains(key)

    /** The names of the entries under [prefix] (names only: an entry's name is never a secret, its value is). */
    fun keys(prefix: String): List<String> = prefs.all.keys.filter { it.startsWith(prefix) }

    private fun decrypt(encoded: String): String? {
        val raw = Base64.decode(encoded, Base64.NO_WRAP)
        if (raw.size <= GCM_IV_LEN) return null
        val iv = raw.copyOfRange(0, GCM_IV_LEN)
        val ciphertext = raw.copyOfRange(GCM_IV_LEN, raw.size)
        val cipher = Cipher.getInstance(TRANSFORMATION)
        cipher.init(Cipher.DECRYPT_MODE, getOrCreateKey(), GCMParameterSpec(GCM_TAG_BITS, iv))
        return String(cipher.doFinal(ciphertext), Charsets.UTF_8)
    }

    fun remove(key: String, sync: Boolean = false) {
        val edit = prefs.edit().remove(key)
        if (sync) check(edit.commit()) { "vault write failed" } else edit.apply()
    }

    fun wipeAll() {
        prefs.edit().clear().apply()
    }

    companion object {
        private const val ANDROID_KEYSTORE = "AndroidKeyStore"
        private const val KEY_ALIAS = "x2f_vault_aes256_gcm"
        private const val PREFS_NAME = "x2f_encrypted_vault"
        private const val TRANSFORMATION = "AES/GCM/NoPadding"
        private const val GCM_IV_LEN = 12
        private const val GCM_TAG_BITS = 128

        /**
         * A decrypt failure that retrying cannot fix: a bad GCM tag (corrupt entry, or a regenerated key)
         * or undecodable Base64. Anything else (Keystore/provider errors) may be transient.
         */
        internal fun isPermanentDecryptFailure(e: Throwable): Boolean =
            e is javax.crypto.AEADBadTagException || e is IllegalArgumentException

        const val KEY_SERVER_URL = "server_url"
        /** The server URL a request last went to (X2fActiveBaseUrl); differs from [KEY_SERVER_URL] while editing. */
        const val KEY_ACTIVE_SERVER_URL = "active_server_url"
    }
}
