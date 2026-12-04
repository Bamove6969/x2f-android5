package com.x2f.demo

import com.x2f.demo.core.escrow.EscrowDaemonConfig
import com.x2f.demo.core.escrow.EscrowEngineException
import com.x2f.demo.core.escrow.MemoCaFile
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

    @Test
    fun fromBuildConfigTakesEachBuildValueIntoTheConfig() {
        // The BuildConfig fields are the defaults; the values given here stand in for them (M16: the daemon and the
        // relay must come from the build values, never be left out).
        val c = LiveTradeConfig.fromBuildConfig(
            modSigningPublic = " " + "a".repeat(64) + " ",
            feeWallet = " fee ",
            payrollWallet = "payroll ",
            relayUrl = " wss://relay.x2f.example ",
            nodeProxyUrl = " https://node.x2f.example:18089 ",
            moneroNetwork = " stagenet ",
        )
        assertEquals("a".repeat(64), c.modSigningPublicHex)
        assertEquals(FeeWallets("fee", "payroll"), c.feeWallets)
        assertEquals("wss://relay.x2f.example", c.relayUrl)
        assertEquals(EscrowDaemonConfig.parse("https://node.x2f.example:18089", "stagenet"), c.daemon)
        assertTrue(c.escrowRunnable)
        val mainnet = LiveTradeConfig.fromBuildConfig(nodeProxyUrl = "http://127.0.0.1:18081", moneroNetwork = "mainnet")
        assertEquals(EscrowDaemonConfig.parse("http://127.0.0.1:18081", "mainnet"), mainnet.daemon)
        // A refused proxy or network is no daemon (fail closed), whatever else is set.
        assertNull(LiveTradeConfig.fromBuildConfig(nodeProxyUrl = "http://node.x2f.example", moneroNetwork = "mainnet").daemon)
        assertNull(LiveTradeConfig.fromBuildConfig(nodeProxyUrl = "https://node.x2f.example", moneroNetwork = "regtest").daemon)
        assertFalse(c.copy(daemon = null).escrowRunnable)
        // The defaults are this build's fields (none given to unit tests).
        val built = LiveTradeConfig.fromBuildConfig()
        assertEquals(com.x2f.demo.BuildConfig.X2F_RELAY_URL.trim(), built.relayUrl)
        assertEquals(EscrowDaemonConfig.parse(com.x2f.demo.BuildConfig.X2F_NODE_PROXY_URL.trim(), com.x2f.demo.BuildConfig.X2F_MONERO_NETWORK.trim()), built.daemon)
    }

    @Test
    fun theCaBundleReplacesTheLastOneAtomically() {
        val a = cert(CA_A)
        val b = cert(CA_B)
        val dir = Files.createTempDirectory("ca").toFile()
        try {
            val path = java.nio.file.Paths.get(SystemCaBundle.write(dir, mapOf("system:a" to a))!!)
            val firstKey = Files.readAttributes(path, java.nio.file.attribute.BasicFileAttributes::class.java).fileKey()
            // A reader that opened the old bundle (a hard link stands for it) keeps the old bytes whole: the new one
            // is a new file renamed over it, never the old file rewritten in place (M12).
            val held = java.io.File(dir, "held.pem").toPath()
            Files.createLink(held, path)
            val old = held.toFile().readText()
            assertEquals(path.toString(), SystemCaBundle.write(dir, mapOf("system:b" to b)))
            val secondKey = Files.readAttributes(path, java.nio.file.attribute.BasicFileAttributes::class.java).fileKey()
            assertNotNull(firstKey)
            assertTrue("a new file took the name", firstKey != secondKey)
            assertEquals(old, held.toFile().readText())
            assertEquals(SystemCaBundle.pem(mapOf("system:b" to b)), path.toFile().readText())
            assertFalse(java.io.File(dir, SystemCaBundle.FILE_NAME + ".tmp").exists())
        } finally {
            dir.deleteRecursively()
        }
    }

    @Test
    fun aCertificateThatCannotBeEncodedIsNoBundleNeverAnException() {
        val dir = Files.createTempDirectory("ca").toFile()
        try {
            assertNull(SystemCaBundle.write(dir, mapOf("system:a" to cert(CA_A), "system:z" to Unencodable())))
            assertFalse(java.io.File(dir, SystemCaBundle.FILE_NAME).exists())
        } finally {
            dir.deleteRecursively()
        }
    }

    /** An X509Certificate whose DER encoding fails (a broken platform store entry). */
    private class Unencodable : X509Certificate() {
        override fun getEncoded(): ByteArray = throw java.security.cert.CertificateEncodingException("broken")
        override fun checkValidity() = Unit
        override fun checkValidity(date: java.util.Date?) = Unit
        override fun getVersion(): Int = 3
        override fun getSerialNumber(): java.math.BigInteger = java.math.BigInteger.ONE
        @Deprecated("") override fun getIssuerDN(): java.security.Principal? = null
        @Deprecated("") override fun getSubjectDN(): java.security.Principal? = null
        override fun getNotBefore(): java.util.Date = java.util.Date(0)
        override fun getNotAfter(): java.util.Date = java.util.Date(0)
        override fun getTBSCertificate(): ByteArray = ByteArray(0)
        override fun getSignature(): ByteArray = ByteArray(0)
        override fun getSigAlgName(): String = "none"
        override fun getSigAlgOID(): String = "0"
        override fun getSigAlgParams(): ByteArray? = null
        override fun getIssuerUniqueID(): BooleanArray? = null
        override fun getSubjectUniqueID(): BooleanArray? = null
        override fun getKeyUsage(): BooleanArray? = null
        override fun getBasicConstraints(): Int = -1
        override fun verify(key: java.security.PublicKey?) = Unit
        override fun verify(key: java.security.PublicKey?, sigProvider: String?) = Unit
        override fun toString(): String = "Unencodable"
        override fun getPublicKey(): java.security.PublicKey? = null
        override fun hasUnsupportedCriticalExtension(): Boolean = false
        override fun getCriticalExtensionOIDs(): MutableSet<String>? = null
        override fun getNonCriticalExtensionOIDs(): MutableSet<String>? = null
        override fun getExtensionValue(oid: String?): ByteArray? = null
    }

    @Test
    fun theCaBundleIsMadeOnTheWalletLaneAtFirstConnectKeptOnceMadeAndMadeAgainAfterAFailure() = runBlocking {
        val https = EscrowDaemonConfig.parse("https://node.x2f.example", "mainnet")!!
        val bridge = FakeWallet2Bridge()
        val threads = mutableListOf<String>()
        val answers = ArrayDeque(listOf<() -> String?>({ null }, { throw IllegalStateException("disk full") }, { "/data/ca.pem" }))
        val engine = selectLiveEscrowWalletEngine(https, NativeWalletPasswords(MemoryPasswordVault()), {
            threads += Thread.currentThread().name
            answers.removeFirst().invoke()
        }, bridge)
        // Making the engine (on whatever thread asks for it, often the main one) and its sessions makes no bundle.
        val s1 = engine.createMultisigSession()
        val s2 = engine.createMultisigSession()
        assertTrue(threads.isEmpty())
        try {
            for (attempt in 1..2) {
                try {
                    (s1 as MultisigChainProofs).txKeyPays("a".repeat(64), "1" + "0".repeat(63), listOf("4" + "A".repeat(94)), null)
                    fail("no bundle: nothing connects")
                } catch (e: EscrowEngineException) {
                    assertEquals(EscrowEngineException.DAEMON_UNAVAILABLE, e.code)
                }
            }
            assertFalse(bridge.calls.contains("connect"))
            assertEquals(TxKeyPaysUnavailable, (s1 as MultisigChainProofs).txKeyPays("a".repeat(64), "1" + "0".repeat(63), listOf("4" + "A".repeat(94)), null))
            assertEquals(TxKeyPaysUnavailable, (s2 as MultisigChainProofs).txKeyPays("a".repeat(64), "1" + "0".repeat(63), listOf("4" + "A".repeat(94)), null))
            // Asked three times (two failures, then made), always on the wallet lane; the made path is kept for s2.
            assertEquals(listOf("x2f-native-wallet", "x2f-native-wallet", "x2f-native-wallet"), threads)
            assertEquals(listOf<String?>("/data/ca.pem", "/data/ca.pem"), bridge.caFiles)
        } finally {
            s1.close()
            s2.close()
        }
    }

    @Test
    fun aMemoCaFileKeepsOnlyAMadePath() {
        var n = 0
        val memo = MemoCaFile { if (++n < 3) null else "/ca/$n" }
        assertNull(memo())
        assertNull(memo())
        assertEquals("/ca/3", memo())
        assertEquals("/ca/3", memo())
        assertEquals(3, n)
    }

    private suspend fun proofAttempt(engine: com.x2f.demo.core.escrow.EscrowWalletEngine): Any {
        val session = engine.createMultisigSession()
        return try {
            (session as MultisigChainProofs).txKeyPays("a".repeat(64), "1" + "0".repeat(63), listOf("4" + "A".repeat(94)), null)
        } catch (e: Exception) {
            e
        } finally {
            session.close()
        }
    }

    @Test
    fun aDaemonOnAnotherNetworkIsRefusedAtConnectAndNothingIsAskedOfIt() = runBlocking {
        val stagenet = EscrowDaemonConfig.parse("http://127.0.0.1:38081", "stagenet")!!
        val mainnetAnswer = listOf("mainnet", "1", "0", "0")
        val stagenetAnswer = listOf("stagenet", "0", "0", "1")
        for ((daemon, answer) in listOf(stagenet to mainnetAnswer, EscrowDaemonConfig.parse("http://127.0.0.1:18081", "mainnet")!! to stagenetAnswer)) {
            val bridge = FakeWallet2Bridge().apply { daemonNetwork = answer }
            val engine = selectLiveEscrowWalletEngine(daemon, NativeWalletPasswords(MemoryPasswordVault()), { fail("no CA for http"); null }, bridge)
            val e = proofAttempt(engine)
            assertTrue("$e", e is EscrowEngineException && e.code == EscrowEngineException.UNSUPPORTED)
            assertTrue(bridge.calls.containsAll(listOf("connect", "daemonInfo")))
            assertFalse("asked a daemon of another network: ${bridge.calls}", bridge.calls.contains("checkTxKey"))
        }
        // Each part of the answer must agree: a nettype with another network's flag, or no flag, is refused too.
        for (answer in listOf(
            listOf("stagenet", "1", "0", "0"), listOf("stagenet", "1", "0", "1"), listOf("stagenet", "0", "0", "0"), listOf("stagenet", "0", "1", "1"),
            listOf("mainnet", "0", "0", "1"), listOf("testnet", "0", "1", "0"), listOf("fakechain", "0", "0", "0"),
        )) {
            val bridge = FakeWallet2Bridge().apply { daemonNetwork = answer }
            val e = proofAttempt(selectLiveEscrowWalletEngine(stagenet, NativeWalletPasswords(MemoryPasswordVault()), { null }, bridge))
            assertTrue("$answer: $e", e is EscrowEngineException && e.code == EscrowEngineException.UNSUPPORTED)
            assertFalse(bridge.calls.contains("checkTxKey"))
        }
        // Off the field contract: malformed, never a match.
        for (answer in listOf(listOf("stagenet", "0", "0"), listOf("stagenet", "0", "0", "1", "x"), listOf("stagenet", "0", "0", "true"), listOf("", "0", "0", "1"), listOf("Stagenet", "0", "0", "1"))) {
            val bridge = FakeWallet2Bridge().apply { daemonNetwork = answer }
            val e = proofAttempt(selectLiveEscrowWalletEngine(stagenet, NativeWalletPasswords(MemoryPasswordVault()), { null }, bridge))
            assertTrue("$answer: $e", e is com.x2f.demo.core.escrow.NativeMoneroException.MalformedResult)
            assertFalse(bridge.calls.contains("checkTxKey"))
        }
        // A daemon that cannot be read is asked again on the next call; once it answers its network, the call goes on.
        val bridge = FakeWallet2Bridge()
        bridge.queued["daemonInfo"] = ArrayDeque(listOf(com.x2f.demo.core.escrow.NativeCallResult.Err(com.x2f.demo.core.escrow.NATIVE_ERR_DAEMON_UNAVAILABLE, "daemon info: no OK answer")))
        val engine = selectLiveEscrowWalletEngine(stagenet, NativeWalletPasswords(MemoryPasswordVault()), { null }, bridge)
        val session = engine.createMultisigSession()
        try {
            try {
                (session as MultisigChainProofs).txKeyPays("a".repeat(64), "1" + "0".repeat(63), listOf("4" + "A".repeat(94)), null)
                fail("an unread daemon network must refuse")
            } catch (e: EscrowEngineException) {
                assertEquals(EscrowEngineException.DAEMON_UNAVAILABLE, e.code)
            }
            assertFalse(bridge.calls.contains("checkTxKey"))
            assertEquals(TxKeyPaysUnavailable, (session as MultisigChainProofs).txKeyPays("a".repeat(64), "1" + "0".repeat(63), listOf("4" + "A".repeat(94)), null))
            assertEquals(2, bridge.calls.count { it == "daemonInfo" })
            assertTrue(bridge.calls.contains("checkTxKey"))
            // Checked once per connected session: later reads do not ask again.
            (session as MultisigChainProofs).txKeyPays("a".repeat(64), "1" + "0".repeat(63), listOf("4" + "A".repeat(94)), null)
            assertEquals(2, bridge.calls.count { it == "daemonInfo" })
        } finally {
            session.close()
        }
    }

    @Test
    fun aMainnetDaemonMustAgreeInNettypeAndEveryFlag() = runBlocking {
        // Flags that disagree with nettype, or the mainnet flag alone: refused (never the mainnet flag on its own).
        val mainnet = EscrowDaemonConfig.parse("http://127.0.0.1:18081", "mainnet")!!
        for (answer in listOf(
            listOf("stagenet", "1", "0", "0"), listOf("testnet", "1", "0", "0"), listOf("fakechain", "1", "0", "0"),
            listOf("mainnet", "1", "0", "1"), listOf("mainnet", "1", "1", "0"), listOf("mainnet", "0", "0", "0"),
        )) {
            val bridge = FakeWallet2Bridge().apply { daemonNetwork = answer }
            val e = proofAttempt(selectLiveEscrowWalletEngine(mainnet, NativeWalletPasswords(MemoryPasswordVault()), { null }, bridge))
            assertTrue("$answer: $e", e is EscrowEngineException && e.code == EscrowEngineException.UNSUPPORTED)
            assertFalse(bridge.calls.contains("checkTxKey"))
        }
        // Exactly one answer matches each network.
        val flags = listOf(false, true)
        for (net in com.x2f.demo.core.escrow.MoneroNetwork.entries) {
            val matches = mutableListOf<List<Any>>()
            for (n in listOf("mainnet", "stagenet", "testnet", "fakechain")) for (m in flags) for (t in flags) for (st in flags) {
                if (com.x2f.demo.core.escrow.daemonNetworkMatches(net, n, m, t, st)) matches += listOf(n, m, t, st)
            }
            val expected = when (net) {
                com.x2f.demo.core.escrow.MoneroNetwork.MAINNET -> listOf("mainnet", true, false, false)
                com.x2f.demo.core.escrow.MoneroNetwork.STAGENET -> listOf("stagenet", false, false, true)
                com.x2f.demo.core.escrow.MoneroNetwork.REGTEST -> listOf("fakechain", false, false, false)
            }
            assertEquals(net.name, listOf(expected), matches)
        }
    }

    @Test
    fun aRefusedDaemonIsLeftNatively() = runBlocking {
        // web parity: nothing is asked of a daemon of another network, and the wallet no longer points at it.
        val stagenet = EscrowDaemonConfig.parse("http://127.0.0.1:38081", "stagenet")!!
        val bridge = FakeWallet2Bridge().apply { daemonNetwork = listOf("mainnet", "1", "0", "0") }
        val session = selectLiveEscrowWalletEngine(stagenet, NativeWalletPasswords(MemoryPasswordVault()), { null }, bridge).createMultisigSession()
        val id = (session as com.x2f.demo.core.escrow.NativeMultisigSession).walletId
        try {
            for (attempt in 1..2) {
                try {
                    (session as MultisigChainProofs).txKeyPays("a".repeat(64), "1" + "0".repeat(63), listOf("4" + "A".repeat(94)), null)
                    fail("refused")
                } catch (e: EscrowEngineException) {
                    assertEquals(EscrowEngineException.UNSUPPORTED, e.code)
                }
                assertEquals(false, bridge.isConnected(id))
                assertEquals(listOf("connect", "daemonInfo", "disconnect"), bridge.calls.filter { it in setOf("connect", "daemonInfo", "disconnect") }.takeLast(3))
            }
            // Once the daemon is on the right network, the next call connects again and goes on.
            bridge.daemonNetwork = null
            assertEquals(TxKeyPaysUnavailable, (session as MultisigChainProofs).txKeyPays("a".repeat(64), "1" + "0".repeat(63), listOf("4" + "A".repeat(94)), null))
            assertEquals(true, bridge.isConnected(id))
        } finally {
            session.close()
        }
    }

    @Test
    fun anUnreadDaemonIsLeftNativelyToo() = runBlocking {
        // get_info that cannot be read is not a pass: the wallet is taken off that daemon as for a refusal.
        val stagenet = EscrowDaemonConfig.parse("http://127.0.0.1:38081", "stagenet")!!
        val bridge = FakeWallet2Bridge().apply {
            overrides["daemonInfo"] = com.x2f.demo.core.escrow.NativeCallResult.Err(com.x2f.demo.core.escrow.NATIVE_ERR_WALLET, "get_info failed")
        }
        val session = selectLiveEscrowWalletEngine(stagenet, NativeWalletPasswords(MemoryPasswordVault()), { null }, bridge).createMultisigSession()
        val id = (session as com.x2f.demo.core.escrow.NativeMultisigSession).walletId
        try {
            val e = try {
                (session as MultisigChainProofs).txKeyPays("a".repeat(64), "1" + "0".repeat(63), listOf("5" + "A".repeat(94)), null)
                null
            } catch (e: Exception) {
                e
            }
            assertTrue("$e", e is com.x2f.demo.core.escrow.NativeMoneroException.NativeError)
            assertEquals(com.x2f.demo.core.escrow.NATIVE_ERR_WALLET, (e as com.x2f.demo.core.escrow.NativeMoneroException.NativeError).nativeCode)
            assertEquals(false, bridge.isConnected(id))
            assertEquals(listOf("connect", "daemonInfo", "disconnect"), bridge.calls.filter { it in setOf("connect", "daemonInfo", "disconnect") }.takeLast(3))
            assertFalse(bridge.calls.contains("checkTxKey"))
        } finally {
            session.close()
        }
    }

    @Test
    fun aFailedDisconnectNeverReplacesTheRefusal() = runBlocking {
        // The disconnect is best effort: whether it answers an error or throws, the refusal is what surfaces.
        val stagenet = EscrowDaemonConfig.parse("http://127.0.0.1:38081", "stagenet")!!
        val answersErr = FakeWallet2Bridge().apply {
            daemonNetwork = listOf("mainnet", "1", "0", "0")
            overrides["disconnect"] = com.x2f.demo.core.escrow.NativeCallResult.Err(com.x2f.demo.core.escrow.NATIVE_ERR_WALLET_NOT_OPEN, "gone")
        }
        val throwsFake = FakeWallet2Bridge().apply { daemonNetwork = listOf("mainnet", "1", "0", "0") }
        val throws = object : com.x2f.demo.core.escrow.MoneroNativeBridge by throwsFake {
            override fun walletDisconnect(walletId: String): com.x2f.demo.core.escrow.NativeCallResult {
                throwsFake.calls += "disconnect"
                throw IllegalStateException("disconnect blew up")
            }
        }
        for ((fake, bridge) in listOf(answersErr to answersErr, throwsFake to throws)) {
            val e = proofAttempt(selectLiveEscrowWalletEngine(stagenet, NativeWalletPasswords(MemoryPasswordVault()), { null }, bridge))
            assertTrue("$e", e is EscrowEngineException)
            assertEquals(EscrowEngineException.UNSUPPORTED, (e as EscrowEngineException).code)
            assertTrue(fake.calls.contains("disconnect"))
            assertFalse(fake.calls.contains("checkTxKey"))
        }
    }

    @Test
    fun aV4BridgeWithoutTheNetworkReadNeverConnects() = runBlocking {
        // A bridge without daemonInfo (the default answers NOT_BUILT) cannot pass connect.
        val bridge = FakeWallet2Bridge().apply { overrides["daemonInfo"] = com.x2f.demo.core.escrow.NativeCallResult.Err(com.x2f.demo.core.escrow.NATIVE_ERR_NOT_BUILT, "v4") }
        val e = proofAttempt(selectLiveEscrowWalletEngine(EscrowDaemonConfig.parse("http://localhost:18081", "mainnet")!!, NativeWalletPasswords(MemoryPasswordVault()), { null }, bridge))
        assertTrue("$e", e is com.x2f.demo.core.escrow.NativeMoneroException.NativeError)
        assertFalse(bridge.calls.contains("checkTxKey"))
        val plain = object : com.x2f.demo.core.escrow.MoneroNativeBridge {
            override fun loadState() = com.x2f.demo.core.escrow.NativeLoadState.Loaded
            override fun prepareMultisig(tradeCode: String) = error("unused")
            override fun makeMultisig(tradeCode: String, peerMultisigInfos: List<String>, threshold: Int) = error("unused")
            override fun describeMultisigTxSet(tradeCode: String, unsignedTxHex: String) = error("unused")
            override fun signMultisigTxHex(tradeCode: String, escrowAddress: String, txSet: com.x2f.demo.core.escrow.CheckedTxSet) = error("unused")
        }
        assertEquals(com.x2f.demo.core.escrow.NATIVE_ERR_NOT_BUILT, (plain.daemonInfo("w") as com.x2f.demo.core.escrow.NativeCallResult.Err).code)
    }

    private companion object {
        const val CA_A = "MIIBhjCCASugAwIBAgIUc4fwHH4pW827OLXenxtykPGANjcwCgYIKoZIzj0EAwIwGDEWMBQGA1UEAwwNeDJmLXRlc3QtY2EtYTAeFw0yNjEyMDQwNTI3MTVaFw0zNjEyMDEwNTI3MTVaMBgxFjAUBgNVBAMMDXgyZi10ZXN0LWNhLWEwWTATBgcqhkjOPQIBBggqhkjOPQMBBwNCAAQZhCdn4xUUz2LJPP/3viQdbAV91n5RBDgJAukg1IPMWeTQ1JFM+Jus51/QqRSSdDDzOXX9Rw95B5Pa3XE4f8p0o1MwUTAdBgNVHQ4EFgQUQoZbvc0v2wO/zi/4eoZvKCIjSvIwHwYDVR0jBBgwFoAUQoZbvc0v2wO/zi/4eoZvKCIjSvIwDwYDVR0TAQH/BAUwAwEB/zAKBggqhkjOPQQDAgNJADBGAiEAqOZ8oaSRGDWP6UVmtsDii+0hhzuRazkvIFMvF0KnlcgCIQCcxcK0F9ZAF1XHZP60vmajeLcOQcxjII7V+Gs9IykOVw=="
        const val CA_B = "MIIBhTCCASugAwIBAgIUbTIBpgc1YFQmjLN1JEg8d0+kG2EwCgYIKoZIzj0EAwIwGDEWMBQGA1UEAwwNeDJmLXRlc3QtY2EtYjAeFw0yNjEyMDQwNTI3MTVaFw0zNjEyMDEwNTI3MTVaMBgxFjAUBgNVBAMMDXgyZi10ZXN0LWNhLWIwWTATBgcqhkjOPQIBBggqhkjOPQMBBwNCAAQZn0WNprfwqYWzFmQgfEnkxi7URnwr+tPwCtWITypTqGoqt52E27M+plTyAehBTTZe2uk0ltPmp9CKIAhNY541o1MwUTAdBgNVHQ4EFgQUI9T0/9cBbLs1YOMySIjJ8fL/VhAwHwYDVR0jBBgwFoAUI9T0/9cBbLs1YOMySIjJ8fL/VhAwDwYDVR0TAQH/BAUwAwEB/zAKBggqhkjOPQQDAgNIADBFAiEAlE5ig+6MULv2igSv1GN6iM8x0PAER5xSOBZzWv9yt+UCIDkQiJcVA64W4UBFwwueZNKvCiRHoCSD6e2QaRT2HvIQ"
    }
}
