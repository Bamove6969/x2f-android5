package com.x2f.demo

import com.x2f.demo.core.escrow.EscrowDaemonConfig
import com.x2f.demo.core.escrow.EscrowEngineException
import com.x2f.demo.core.escrow.MoneroNetwork
import com.x2f.demo.core.escrow.MultisigChainProofs
import com.x2f.demo.core.escrow.NativeWalletPasswords
import com.x2f.demo.core.escrow.SystemCaBundle
import com.x2f.demo.core.escrow.TxKeyPaysUnavailable
import com.x2f.demo.core.escrow.selectLiveEscrowWalletEngine
import com.x2f.demo.core.state.FeeWallets
import com.x2f.demo.core.state.LiveTradeConfig
import java.io.ByteArrayInputStream
import java.nio.file.Files
import java.security.cert.CertificateFactory
import java.security.cert.X509Certificate
import java.util.Base64
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test

/** The escrow daemon (web workerConfig: VITE_NODE_PROXY_URL, VITE_MONERO_NETWORK) and its wiring to the native wallets. */
class EscrowDaemonConfigTest {

    @Test
    fun theNodeProxyIsTakenOnlyAsAnHttpsOriginOrAnHttpLoopbackOne() {
        for (ok in listOf(
            "https://node.x2f.example",
            "https://node.x2f.example/",
            "https://node.x2f.example:18089",
            "http://127.0.0.1:18081",
            "http://127.4.5.6",
            "http://localhost:8789",
        )) {
            assertEquals(ok, EscrowDaemonConfig.parse(ok, "mainnet")?.uri)
        }
        for (bad in listOf(
            "",
            " https://node.x2f.example",
            "https://node.x2f.example ",
            "http://node.x2f.example", // clear text off loopback
            "http://10.0.2.2:18081",
            "http://127.1",
            "http://127.0.0.01",
            "http://localhost.:8789",
            "https://abcdefghijklmnop.onion",
            "https://node.onion.",
            "http://xyz.ONION",
            "https://node.x2f.example/node", // a path (monero-ts and wallet2 drop it)
            "https://node.x2f.example/?x=1",
            "https://node.x2f.example#f",
            "https://user:pw@node.x2f.example",
            "https://node.x2f.example:0",
            "https://node.x2f.example:65536",
            "wss://node.x2f.example",
            "ftp://node.x2f.example",
            "node.x2f.example",
            "https://[::1]:18081",
            "https://node.x2f.example:18089" + "/".repeat(1) + "x".repeat(300),
        )) {
            assertNull(bad, EscrowDaemonConfig.parse(bad, "mainnet"))
        }
    }

    @Test
    fun theNetworkIsMainnetOrStagenetAsWrittenAndNothingElse() {
        val uri = "https://node.x2f.example"
        assertEquals(MoneroNetwork.MAINNET, EscrowDaemonConfig.parse(uri, "mainnet")?.network)
        assertEquals(MoneroNetwork.STAGENET, EscrowDaemonConfig.parse(uri, "stagenet")?.network)
        for (bad in listOf("", "regtest", "testnet", "Mainnet", "MAINNET", " mainnet", "stagenet ", "0", "2")) {
            assertNull(bad, EscrowDaemonConfig.parse(uri, bad))
        }
    }

    @Test
    fun theEscrowPartyRunsOnlyWithADaemonAsWellAsTheRestOfTheBuildConfig() {
        val base = LiveTradeConfig("0".repeat(64), FeeWallets("fee", "payroll"), relayUrl = "wss://relay.x2f.example")
        val daemon = EscrowDaemonConfig.parse("https://node.x2f.example", "stagenet")!!
        assertFalse(base.escrowRunnable)
        assertTrue(base.copy(daemon = daemon).escrowRunnable)
        assertFalse(base.copy(daemon = daemon, relayUrl = "").escrowRunnable)
        assertFalse(base.copy(daemon = daemon, modSigningPublicHex = "").escrowRunnable)
    }

    private fun cert(b64: String): X509Certificate =
        CertificateFactory.getInstance("X.509").generateCertificate(ByteArrayInputStream(Base64.getDecoder().decode(b64))) as X509Certificate

    @Test
    fun theCaBundleHoldsOnlyThePlatformsOwnCas() {
        val a = cert(CA_A)
        val b = cert(CA_B)
        val pem = SystemCaBundle.pem(mapOf("user:b" to b, "system:a" to a, "systemish:b" to b))
        val back = CertificateFactory.getInstance("X.509").generateCertificates(ByteArrayInputStream(pem.toByteArray())).toList()
        assertEquals(listOf(a), back)
        assertEquals("", SystemCaBundle.pem(mapOf("user:a" to a)))
        val both = SystemCaBundle.pem(mapOf("system:b" to b, "system:a" to a))
        assertEquals(listOf(a, b), CertificateFactory.getInstance("X.509").generateCertificates(ByteArrayInputStream(both.toByteArray())).toList())

        val dir = Files.createTempDirectory("ca").toFile()
        try {
            assertNull(SystemCaBundle.write(dir, mapOf("user:a" to a)))
            val path = SystemCaBundle.write(dir, mapOf("system:a" to a))!!
            assertTrue(path.startsWith("/"))
            assertEquals(pem, java.io.File(path).readText())
            assertEquals(listOf(SystemCaBundle.FILE_NAME), dir.list()!!.toList())
        } finally {
            dir.deleteRecursively()
        }
        // A bundle that cannot take its place is no bundle (never a path to something else), and leaves nothing.
        val blocked = Files.createTempDirectory("ca").toFile()
        try {
            java.io.File(blocked, SystemCaBundle.FILE_NAME).mkdirs()
            java.io.File(blocked, SystemCaBundle.FILE_NAME + "/x").writeText("x")
            assertNull(SystemCaBundle.write(blocked, mapOf("system:a" to a)))
            assertEquals(listOf(SystemCaBundle.FILE_NAME), blocked.list()!!.toList())
        } finally {
            blocked.deleteRecursively()
        }
    }

    private suspend fun connectOnce(bridge: FakeWallet2Bridge, daemon: EscrowDaemonConfig?, caAsks: MutableList<Unit>) {
        val engine = selectLiveEscrowWalletEngine(daemon, NativeWalletPasswords(MemoryPasswordVault()), { caAsks += Unit; "/data/ca.pem" }, bridge)
        val session = engine.createMultisigSession()
        try {
            // A chain proof read connects the wallet to its daemon first (no multisig setup needed).
            val r = (session as MultisigChainProofs).txKeyPays("a".repeat(64), "1" + "0".repeat(63), listOf("4" + "A".repeat(94)), null)
            assertEquals(TxKeyPaysUnavailable, r)
        } finally {
            session.close()
        }
    }

    @Test
    fun theLiveWalletsAreMadeForTheBuildsNetworkAndReachOnlyItsNodeProxy() = runBlocking {
        val https = EscrowDaemonConfig.parse("https://node.x2f.example:18089", "stagenet")!!
        val bridge = FakeWallet2Bridge()
        val asks = mutableListOf<Unit>()
        connectOnce(bridge, https, asks)
        assertEquals(listOf(MoneroNetwork.STAGENET.code), bridge.createdNetworks)
        assertEquals(listOf("https://node.x2f.example:18089"), bridge.daemons)
        assertEquals(listOf<String?>("/data/ca.pem"), bridge.caFiles)
        assertEquals(1, asks.size)

        // A loopback http proxy needs no CA bundle (none is written or passed).
        val local = EscrowDaemonConfig.parse("http://127.0.0.1:18081", "mainnet")!!
        val b2 = FakeWallet2Bridge()
        val asks2 = mutableListOf<Unit>()
        connectOnce(b2, local, asks2)
        assertEquals(listOf(MoneroNetwork.MAINNET.code), b2.createdNetworks)
        assertEquals(listOf("http://127.0.0.1:18081"), b2.daemons)
        assertEquals(listOf<String?>(null), b2.caFiles)
        assertTrue(asks2.isEmpty())
    }

    @Test
    fun withoutADaemonNoWalletIsEverConnected() = runBlocking {
        val bridge = FakeWallet2Bridge()
        val engine = selectLiveEscrowWalletEngine(null, NativeWalletPasswords(MemoryPasswordVault()), { fail("no CA asked"); null }, bridge)
        val session = engine.createMultisigSession()
        try {
            (session as MultisigChainProofs).txKeyPays("a".repeat(64), "1" + "0".repeat(63), listOf("4" + "A".repeat(94)), null)
            fail("a settlement call without a daemon must refuse")
        } catch (e: EscrowEngineException) {
            assertEquals(EscrowEngineException.UNSUPPORTED, e.code)
        } finally {
            session.close()
        }
        assertTrue(bridge.daemons.isEmpty())
        assertNotNull(bridge.calls.firstOrNull { it == "create" })
        assertFalse(bridge.calls.contains("connect"))
    }

    private companion object {
        const val CA_A = "MIIBhjCCASugAwIBAgIUc4fwHH4pW827OLXenxtykPGANjcwCgYIKoZIzj0EAwIwGDEWMBQGA1UEAwwNeDJmLXRlc3QtY2EtYTAeFw0yNjEyMDQwNTI3MTVaFw0zNjEyMDEwNTI3MTVaMBgxFjAUBgNVBAMMDXgyZi10ZXN0LWNhLWEwWTATBgcqhkjOPQIBBggqhkjOPQMBBwNCAAQZhCdn4xUUz2LJPP/3viQdbAV91n5RBDgJAukg1IPMWeTQ1JFM+Jus51/QqRSSdDDzOXX9Rw95B5Pa3XE4f8p0o1MwUTAdBgNVHQ4EFgQUQoZbvc0v2wO/zi/4eoZvKCIjSvIwHwYDVR0jBBgwFoAUQoZbvc0v2wO/zi/4eoZvKCIjSvIwDwYDVR0TAQH/BAUwAwEB/zAKBggqhkjOPQQDAgNJADBGAiEAqOZ8oaSRGDWP6UVmtsDii+0hhzuRazkvIFMvF0KnlcgCIQCcxcK0F9ZAF1XHZP60vmajeLcOQcxjII7V+Gs9IykOVw=="
        const val CA_B = "MIIBhTCCASugAwIBAgIUbTIBpgc1YFQmjLN1JEg8d0+kG2EwCgYIKoZIzj0EAwIwGDEWMBQGA1UEAwwNeDJmLXRlc3QtY2EtYjAeFw0yNjEyMDQwNTI3MTVaFw0zNjEyMDEwNTI3MTVaMBgxFjAUBgNVBAMMDXgyZi10ZXN0LWNhLWIwWTATBgcqhkjOPQIBBggqhkjOPQMBBwNCAAQZn0WNprfwqYWzFmQgfEnkxi7URnwr+tPwCtWITypTqGoqt52E27M+plTyAehBTTZe2uk0ltPmp9CKIAhNY541o1MwUTAdBgNVHQ4EFgQUI9T0/9cBbLs1YOMySIjJ8fL/VhAwHwYDVR0jBBgwFoAUI9T0/9cBbLs1YOMySIjJ8fL/VhAwDwYDVR0TAQH/BAUwAwEB/zAKBggqhkjOPQQDAgNIADBFAiEAlE5ig+6MULv2igSv1GN6iM8x0PAER5xSOBZzWv9yt+UCIDkQiJcVA64W4UBFwwueZNKvCiRHoCSD6e2QaRT2HvIQ"
    }
}
