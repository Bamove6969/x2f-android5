package com.x2f.demo

import com.x2f.demo.core.security.KeystoreVault
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.security.KeyStoreException
import java.security.ProviderException
import javax.crypto.AEADBadTagException

/** KeystoreCookiePersistence reads through getSecretOrThrow: only transient failures may throw. */
class KeystoreVaultReadTest {
    @Test
    fun permanentDecryptFailuresAreTreatedAsMissing() {
        assertTrue(KeystoreVault.isPermanentDecryptFailure(AEADBadTagException("tag mismatch")))
        assertTrue(KeystoreVault.isPermanentDecryptFailure(IllegalArgumentException("bad base-64")))
    }

    @Test
    fun keystoreErrorsAreTransientAndPropagate() {
        assertFalse(KeystoreVault.isPermanentDecryptFailure(KeyStoreException("keystore locked")))
        assertFalse(KeystoreVault.isPermanentDecryptFailure(ProviderException("keystore2 unavailable")))
        assertFalse(KeystoreVault.isPermanentDecryptFailure(IllegalStateException("not initialised")))
    }
}
