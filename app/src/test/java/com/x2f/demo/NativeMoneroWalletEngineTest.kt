package com.x2f.demo

import com.x2f.demo.core.escrow.JniMoneroNativeBridge
import com.x2f.demo.core.escrow.MoneroNativeBridge
import com.x2f.demo.core.escrow.NATIVE_ERR_MALFORMED
import com.x2f.demo.core.escrow.NATIVE_ERR_NOT_BUILT
import com.x2f.demo.core.escrow.NativeCallResult
import com.x2f.demo.core.escrow.NativeLoadState
import com.x2f.demo.core.escrow.NativeMoneroException
import com.x2f.demo.core.escrow.NativeMoneroWalletEngine
import com.x2f.demo.core.escrow.REFUSED_NATIVE_MALFORMED
import com.x2f.demo.core.escrow.REFUSED_NATIVE_UNAVAILABLE
import com.x2f.demo.core.escrow.SignTxResult
import com.x2f.demo.core.escrow.StagingEscrowWalletEngine
import com.x2f.demo.core.escrow.WalletEngineMode
import com.x2f.demo.core.escrow.WalletEngineUnavailableException
import com.x2f.demo.core.escrow.decodeNativeResult
import com.x2f.demo.core.escrow.selectEscrowWalletEngine
import com.x2f.demo.core.security.EscrowOutcome
import com.x2f.demo.core.security.PayoutOutput
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test

private const val BASE58 = "123456789ABCDEFGHJKLMNPQRSTUVWXYZabcdefghijkmnopqrstuvwxyz"

class NativeMoneroWalletEngineTest {

    private val tradeCode = "X2F-9910-ABCD-4242"
    private val buyerAddress = "4" + BASE58.repeat(2).take(94)
    private val sellerAddress = "4" + BASE58.reversed().repeat(2).take(94)
    private val escrowAddress = "8" + BASE58.repeat(2).drop(3).take(94)
    private val unsignedTxHex = "deadbeef0102030405060708090a0b0c"
    private val pubKeyHex = "ab".repeat(32)
    private val txHash = "cd".repeat(32)

    private class FakeBridge(
        var state: NativeLoadState = NativeLoadState.Loaded,
        var prepareResult: NativeCallResult = NativeCallResult.Err(NATIVE_ERR_NOT_BUILT, "stub"),
        var makeResult: NativeCallResult = NativeCallResult.Err(NATIVE_ERR_NOT_BUILT, "stub"),
        var signResult: NativeCallResult = NativeCallResult.Err(NATIVE_ERR_NOT_BUILT, "stub"),
    ) : MoneroNativeBridge {
        val calls = mutableListOf<String>()
        var lastMakeArgs: Triple<String, List<String>, Int>? = null
        var lastSignArgs: List<Any>? = null

        override fun loadState(): NativeLoadState = state

        override fun prepareMultisig(tradeCode: String): NativeCallResult {
            calls += "prepare:$tradeCode"
            return prepareResult
        }

        override fun makeMultisig(
            tradeCode: String,
            peerMultisigInfos: List<String>,
            threshold: Int,
        ): NativeCallResult {
            calls += "make"
            lastMakeArgs = Triple(tradeCode, peerMultisigInfos, threshold)
            return makeResult
        }

        override fun signMultisigTxHex(
            tradeCode: String,
            escrowAddress: String,
            unsignedTxHex: String,
            payoutAddresses: List<String>,
            payoutAtomicAmounts: List<Long>,
        ): NativeCallResult {
            calls += "sign"
            lastSignArgs = listOf(tradeCode, escrowAddress, unsignedTxHex, payoutAddresses, payoutAtomicAmounts)
            return signResult
        }
    }

    private suspend fun NativeMoneroWalletEngine.allowedBuyerRelease(): SignTxResult = cosignTransaction(
        tradeCode = tradeCode,
        escrowAddress = escrowAddress,
        outcome = EscrowOutcome.RELEASE,
        ownRole = "buyer",
        ownPayoutAddress = buyerAddress,
        payoutPinned = true,
        outputs = listOf(PayoutOutput(buyerAddress, 1_500_000_000_000L), PayoutOutput(sellerAddress, 7L)),
        ruling = null,
        firstRecordedWinner = null,
        unsignedTxHex = unsignedTxHex,
    )

    // --- mode selection ---

    @Test
    fun selectorReturnsNativeEngineForNativeMode() {
        val engine = selectEscrowWalletEngine(WalletEngineMode.NATIVE_MONERO_JNI, nativeBridge = FakeBridge())
        assertTrue(engine is NativeMoneroWalletEngine)
        assertEquals(WalletEngineMode.NATIVE_MONERO_JNI, engine.mode)
    }

    @Test
    fun selectorReturnsStagingEngineInDebugBuild() {
        val engine = selectEscrowWalletEngine(WalletEngineMode.STAGING_TEST)
        assertTrue(engine is StagingEscrowWalletEngine)
        assertEquals(WalletEngineMode.STAGING_TEST, engine.mode)
    }

    @Test
    fun selectorRefusesStagingWhenExcludedAsInReleaseBuild() {
        try {
            selectEscrowWalletEngine(WalletEngineMode.STAGING_TEST, stagingEngineFactory = null)
            fail("Expected WalletEngineUnavailableException")
        } catch (e: WalletEngineUnavailableException) {
            assertEquals(WalletEngineMode.STAGING_TEST, e.mode)
        }
    }

    @Test
    fun selectorNeverFallsBackToStagingWhenNativeUnavailable() {
        val engine = selectEscrowWalletEngine(
            WalletEngineMode.NATIVE_MONERO_JNI,
            nativeBridge = FakeBridge(state = NativeLoadState.Unavailable("no lib")),
        )
        assertTrue(engine is NativeMoneroWalletEngine)
        assertFalse((engine as NativeMoneroWalletEngine).isNativeAvailable)
    }

    // --- fail closed when the library is missing ---

    @Test
    fun realJniBridgeIsUnavailableWithoutNativeLibrary() = runBlocking {
        val state = JniMoneroNativeBridge.loadState()
        assertTrue("Expected Unavailable on JVM, got $state", state is NativeLoadState.Unavailable)
        val direct = JniMoneroNativeBridge.prepareMultisig(tradeCode)
        assertTrue(direct is NativeCallResult.Err)

        val engine = NativeMoneroWalletEngine()
        assertFalse(engine.isNativeAvailable)
        try {
            engine.prepareMultisig(tradeCode)
            fail("Expected NativeMoneroException.Unavailable")
        } catch (e: NativeMoneroException.Unavailable) {
            assertEquals(REFUSED_NATIVE_UNAVAILABLE, e.code)
        }
        assertEquals(SignTxResult.Refused(REFUSED_NATIVE_UNAVAILABLE), engine.allowedBuyerRelease())
    }

    @Test
    fun unavailableBridgeFailsClosedWithoutCallingNative() = runBlocking {
        val bridge = FakeBridge(
            state = NativeLoadState.Unavailable("library-not-loaded"),
            // Even a "successful" native answer must never be reached.
            signResult = NativeCallResult.Ok(listOf("aa", txHash)),
        )
        val engine = NativeMoneroWalletEngine(bridge = bridge)

        try {
            engine.prepareMultisig(tradeCode)
            fail("Expected Unavailable from prepareMultisig")
        } catch (e: NativeMoneroException.Unavailable) {
            assertEquals("library-not-loaded", e.reason)
        }
        try {
            engine.makeMultisig(tradeCode, listOf("MultisigxV2R1a", "MultisigxV2R1b"))
            fail("Expected Unavailable from makeMultisig")
        } catch (_: NativeMoneroException.Unavailable) {
            // Expected
        }
        assertEquals(SignTxResult.Refused(REFUSED_NATIVE_UNAVAILABLE), engine.allowedBuyerRelease())
        assertTrue("Bridge must not be called, got ${bridge.calls}", bridge.calls.isEmpty())
    }

    @Test
    fun notBuiltStubErrorIsTypedAndNeverSuccess() = runBlocking {
        val engine = NativeMoneroWalletEngine(bridge = FakeBridge())
        try {
            engine.prepareMultisig(tradeCode)
            fail("Expected NativeError")
        } catch (e: NativeMoneroException.NativeError) {
            assertEquals(NATIVE_ERR_NOT_BUILT, e.nativeCode)
            assertEquals("native-error:NOT_BUILT", e.code)
        }
        assertEquals(SignTxResult.Refused("native-error:NOT_BUILT"), engine.allowedBuyerRelease())
    }

    @Test
    fun policyRefusalNeverReachesNative() = runBlocking {
        val bridge = FakeBridge(signResult = NativeCallResult.Ok(listOf("aa", txHash)))
        val engine = NativeMoneroWalletEngine(bridge = bridge)

        val unpinned = engine.cosignTransaction(
            tradeCode = tradeCode,
            escrowAddress = escrowAddress,
            outcome = EscrowOutcome.RELEASE,
            ownRole = "buyer",
            ownPayoutAddress = buyerAddress,
            payoutPinned = false,
            outputs = listOf(PayoutOutput(buyerAddress, 1L)),
            ruling = null,
            firstRecordedWinner = null,
            unsignedTxHex = unsignedTxHex,
        )
        val unverifiedDispute = engine.cosignTransaction(
            tradeCode = tradeCode,
            escrowAddress = escrowAddress,
            outcome = EscrowOutcome.DISPUTE_SELLER,
            ownRole = "buyer",
            ownPayoutAddress = buyerAddress,
            payoutPinned = true,
            outputs = listOf(PayoutOutput(sellerAddress, 1L)),
            ruling = null,
            firstRecordedWinner = null,
            unsignedTxHex = unsignedTxHex,
        )

        assertEquals(SignTxResult.Refused("payout-not-confirmed"), unpinned)
        assertEquals(SignTxResult.Refused("missing-ruling"), unverifiedDispute)
        assertTrue(bridge.calls.isEmpty())
    }

    // --- argument / result mapping ---

    @Test
    fun prepareMultisigMapsFieldsAndRejectsMalformed() = runBlocking {
        val info = "MultisigxV2R1" + "Q".repeat(40)
        val bridge = FakeBridge(prepareResult = NativeCallResult.Ok(listOf(info, pubKeyHex)))
        val engine = NativeMoneroWalletEngine(bridge = bridge)

        val result = engine.prepareMultisig(tradeCode)
        assertEquals(tradeCode, result.tradeCode)
        assertEquals(info, result.localMultisigInfo)
        assertEquals(pubKeyHex, result.localPublicKeyHex)
        assertEquals(listOf("prepare:$tradeCode"), bridge.calls)

        val malformed = listOf(
            listOf("MultisigV1legacy", pubKeyHex),
            listOf(info, "AB".repeat(32)),
            listOf(info, "ab".repeat(31)),
            listOf(info),
            listOf(info, pubKeyHex, "extra"),
        )
        for (fields in malformed) {
            bridge.prepareResult = NativeCallResult.Ok(fields)
            try {
                engine.prepareMultisig(tradeCode)
                fail("Expected MalformedResult for $fields")
            } catch (e: NativeMoneroException.MalformedResult) {
                assertEquals(REFUSED_NATIVE_MALFORMED, e.code)
            }
        }
    }

    @Test
    fun makeMultisigPassesPeersAndThresholdAndValidatesResult() = runBlocking {
        val peers = listOf("MultisigxV2R1peerB", "MultisigxV2R1peerA")
        val bridge = FakeBridge(makeResult = NativeCallResult.Ok(listOf(escrowAddress, "2", "3")))
        val engine = NativeMoneroWalletEngine(bridge = bridge)

        val result = engine.makeMultisig(tradeCode, peers)
        assertEquals(Triple(tradeCode, peers, 2), bridge.lastMakeArgs)
        assertEquals(escrowAddress, result.escrowAddress)
        assertEquals(2, result.threshold)
        assertEquals(3, result.totalSigners)

        val malformed = listOf(
            listOf(escrowAddress, "1", "3"),
            listOf(escrowAddress, "2", "2"),
            listOf(escrowAddress, "two", "3"),
            listOf("not-an-address", "2", "3"),
            listOf(escrowAddress, "2"),
        )
        for (fields in malformed) {
            bridge.makeResult = NativeCallResult.Ok(fields)
            try {
                engine.makeMultisig(tradeCode, peers)
                fail("Expected MalformedResult for $fields")
            } catch (_: NativeMoneroException.MalformedResult) {
                // Expected
            }
        }
    }

    @Test
    fun makeMultisigRejectsBadPeerListsBeforeNative() = runBlocking {
        val bridge = FakeBridge()
        val engine = NativeMoneroWalletEngine(bridge = bridge)
        val invalid = listOf(
            emptyList(),
            listOf("MultisigxV2R1a"),
            listOf("MultisigxV2R1a", "MultisigxV2R1b", "MultisigxV2R1c"),
            listOf("MultisigxV2R1a", " "),
            listOf("MultisigxV2R1a", "MultisigxV2R1a"),
        )
        for (peers in invalid) {
            try {
                engine.makeMultisig(tradeCode, peers)
                fail("Expected IllegalArgumentException for $peers")
            } catch (_: IllegalArgumentException) {
                // Expected
            }
        }
        assertTrue(bridge.calls.isEmpty())
    }

    @Test
    fun cosignMapsArgumentsAndValidatesSignedResult() = runBlocking {
        val signedHex = unsignedTxHex + "ee".repeat(8)
        val bridge = FakeBridge(signResult = NativeCallResult.Ok(listOf(signedHex, txHash)))
        val engine = NativeMoneroWalletEngine(bridge = bridge)

        val result = engine.allowedBuyerRelease()
        assertEquals(SignTxResult.Signed(signedTxHex = signedHex, txHash = txHash), result)
        assertEquals(
            listOf(
                tradeCode,
                escrowAddress,
                unsignedTxHex,
                listOf(buyerAddress, sellerAddress),
                listOf(1_500_000_000_000L, 7L),
            ),
            bridge.lastSignArgs,
        )

        val malformed = listOf(
            listOf(signedHex, "cd".repeat(31)),
            listOf(signedHex, txHash.uppercase()),
            listOf("", txHash),
            listOf("xyz", txHash),
            listOf(signedHex),
        )
        for (fields in malformed) {
            bridge.signResult = NativeCallResult.Ok(fields)
            assertEquals(
                "fields=$fields",
                SignTxResult.Refused(REFUSED_NATIVE_MALFORMED),
                engine.allowedBuyerRelease(),
            )
        }
    }

    @Test
    fun cosignRefusesBlankUnsignedTxWithoutNative() = runBlocking {
        val bridge = FakeBridge(signResult = NativeCallResult.Ok(listOf("aa", txHash)))
        val engine = NativeMoneroWalletEngine(bridge = bridge)
        val result = engine.cosignTransaction(
            tradeCode = tradeCode,
            escrowAddress = escrowAddress,
            outcome = EscrowOutcome.RELEASE,
            ownRole = "seller",
            ownPayoutAddress = sellerAddress,
            payoutPinned = false,
            outputs = listOf(PayoutOutput(buyerAddress, 1L)),
            ruling = null,
            firstRecordedWinner = null,
            unsignedTxHex = " ",
        )
        assertEquals(SignTxResult.Refused("missing-unsigned-tx"), result)
        assertTrue(bridge.calls.isEmpty())
    }

    @Test
    fun decodeNativeResultHandlesWireFormat() {
        assertEquals(NativeCallResult.Ok(listOf("a", "b")), decodeNativeResult(arrayOf("OK", "a", "b")))
        assertEquals(NativeCallResult.Ok(emptyList()), decodeNativeResult(arrayOf("OK")))
        assertEquals(
            NativeCallResult.Err("NOT_BUILT", "msg"),
            decodeNativeResult(arrayOf("ERR", "NOT_BUILT", "msg")),
        )
        assertEquals(NativeCallResult.Err("CODE", ""), decodeNativeResult(arrayOf("ERR", "CODE")))

        val malformed = listOf<Array<String?>?>(
            null,
            emptyArray(),
            arrayOf("ERR"),
            arrayOf("ERR", " "),
            arrayOf("ok", "a"),
            arrayOf("SUCCESS"),
            arrayOf("OK", null),
        )
        for (raw in malformed) {
            val decoded = decodeNativeResult(raw)
            assertTrue("raw=${raw?.toList()}", decoded is NativeCallResult.Err)
            assertEquals(NATIVE_ERR_MALFORMED, (decoded as NativeCallResult.Err).code)
        }
    }
}
