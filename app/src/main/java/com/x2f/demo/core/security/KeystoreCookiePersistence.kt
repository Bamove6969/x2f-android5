package com.x2f.demo.core.security

import com.x2f.demo.core.network.X2fCookiePersistence

/**
 * Stores the [com.x2f.demo.core.network.X2fCookieJar] in [KeystoreVault] (Android Keystore AES-256-GCM),
 * one encrypted entry per cookie domain. The vault's preferences file is excluded from cloud backup
 * and device transfer (res/xml/backup_rules.xml, res/xml/data_extraction_rules.xml): the session and
 * device cookies must never leave the device, and the Keystore key would not travel with them anyway.
 */
class KeystoreCookiePersistence(private val vault: KeystoreVault) : X2fCookiePersistence {
    override fun read(key: String): String? = vault.getSecret(key)

    override fun write(key: String, value: String?) {
        if (value == null) vault.remove(key) else vault.putSecret(key, value)
    }

    override fun toString(): String = "KeystoreCookiePersistence"
}
