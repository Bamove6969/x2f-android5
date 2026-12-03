package com.x2f.demo

import com.x2f.demo.core.escrow.CheckedTxSet
import com.x2f.demo.core.escrow.JniMoneroNativeBridge
import com.x2f.demo.core.escrow.MAX_NETWORK_FEE_ATOMIC
import com.x2f.demo.core.escrow.MoneroBase58
import com.x2f.demo.core.escrow.MoneroNativeBridge
import com.x2f.demo.core.escrow.NATIVE_ERR_MALFORMED
import com.x2f.demo.core.escrow.NATIVE_ERR_NOT_BUILT
import com.x2f.demo.core.escrow.NativeCallResult
import com.x2f.demo.core.escrow.NativeLoadState
import com.x2f.demo.core.escrow.NativeMoneroException
import com.x2f.demo.core.escrow.NativeMoneroWalletEngine
import com.x2f.demo.core.escrow.REFUSED_NATIVE_MALFORMED
import com.x2f.demo.core.escrow.REFUSED_NATIVE_TXSET_UNVERIFIED
import com.x2f.demo.core.escrow.REFUSED_NATIVE_UNAVAILABLE
import com.x2f.demo.core.escrow.SignTxResult
import com.x2f.demo.core.escrow.TxSetCheckResult
import com.x2f.demo.core.escrow.TxSetDescription
import com.x2f.demo.core.escrow.WalletEngineMode
import com.x2f.demo.core.escrow.WalletEngineUnavailableException
import com.x2f.demo.core.escrow.decodeNativeResult
import com.x2f.demo.core.escrow.kexSignerKey
import com.x2f.demo.core.escrow.selectEscrowWalletEngine
import com.x2f.demo.core.security.EscrowOutcome
import com.x2f.demo.core.security.PayoutOutput
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test

private const val BASE58 = "123456789ABCDEFGHJKLMNPQRSTUVWXYZabcdefghijkmnopqrstuvwxyz"

/** A well-formed round-1 kex message whose signer key (bytes 32..64) is filled with [signerByte]. */
private fun kexInfo(signerByte: Int, filler: Int = 7): String {
    val body = ByteArray(128) { filler.toByte() }
    for (i in 32 until 64) body[i] = signerByte.toByte()
    return "MultisigxV2R1" + MoneroBase58.encode(body)
}

class NativeMoneroWalletEngineTest {

    private val tradeCode = "X2F-9910-ABCD-4242"
    private val buyerAddress = "4" + BASE58.repeat(2).take(94)
    private val sellerAddress = "4" + BASE58.reversed().repeat(2).take(94)
    private val escrowAddress = "8" + BASE58.repeat(2).drop(3).take(94)
    private val unsignedTxHex = "deadbeef0102030405060708090a0b0c"
    private val pubKeyHex = "ab".repeat(32)
    private val txHash = "cd".repeat(32)
    private val fee = 30_000_000L
    private val releaseOutputs = listOf(PayoutOutput(buyerAddress, 1_500_000_000_000L), PayoutOutput(sellerAddress, 7L))

    /** Native describe fields for a tx paying exactly [outputs] with [fee]. */
    private fun describeFields(
        outputs: List<PayoutOutput> = releaseOutputs,
        txCount: Int = 1,
        txFee: Long = fee,
        unlockTime: Long = 0L,
        change: Long = 0L,
        inputSum: Long = outputs.sumOf { it.atomicAmount } + txFee + change,
    ): List<String> = buildList {
        add(txCount.toString())
        add(txFee.toString())
        add(unlockTime.toString())
        add(change.toString())
        add(inputSum.toString())
        for (o in outputs) {
            add(o.address)
            add(o.atomicAmount.toString())
        }
    }

    private class FakeBridge(
        var state: NativeLoadState = NativeLoadState.Loaded,
        var prepareResult: NativeCallResult = NativeCallResult.Err(NATIVE_ERR_NOT_BUILT, "stub"),
        var makeResult: NativeCallResult = NativeCallResult.Err(NATIVE_ERR_NOT_BUILT, "stub"),
        var describeResult: NativeCallResult = NativeCallResult.Err(NATIVE_ERR_NOT_BUILT, "stub"),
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

        override fun describeMultisigTxSet(tradeCode: String, unsignedTxHex: String): NativeCallResult {
            calls += "describe:$unsignedTxHex"
            return describeResult
        }

        override fun signMultisigTxHex(
            tradeCode: String,
            escrowAddress: String,
            txSet: CheckedTxSet,
        ): NativeCallResult {
            calls += "sign"
            lastSignArgs = listOf(tradeCode, escrowAddress, txSet.unsignedTxHex, txSet.destinations, txSet.fee)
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
        outputs = releaseOutputs,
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
            describeResult = NativeCallResult.Ok(listOf("1", "1", "0", "0", "1")),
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
            engine.makeMultisig(tradeCode, listOf(kexInfo(1), kexInfo(2)))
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
        // The stub cannot describe, so cosign stops at the tx-set binding step.
        assertEquals(SignTxResult.Refused(REFUSED_NATIVE_TXSET_UNVERIFIED), engine.allowedBuyerRelease())
    }

    @Test
    fun policyRefusalNeverReachesNative() = runBlocking {
        val bridge = FakeBridge(
            describeResult = NativeCallResult.Ok(describeFields()),
            signResult = NativeCallResult.Ok(listOf("aa", txHash)),
        )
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
        val info = kexInfo(1)
        val bridge = FakeBridge(prepareResult = NativeCallResult.Ok(listOf(info, pubKeyHex)))
        val engine = NativeMoneroWalletEngine(bridge = bridge)

        val result = engine.prepareMultisig(tradeCode)
        assertEquals(tradeCode, result.tradeCode)
        assertEquals(info, result.localMultisigInfo)
        assertEquals(pubKeyHex, result.localPublicKeyHex)
        assertEquals(listOf("prepare:$tradeCode"), bridge.calls)

        val malformed = listOf(
            listOf("MultisigV1legacy", pubKeyHex),
            listOf("MultisigxV2R1" + "Q".repeat(40), pubKeyHex),
            listOf("MultisigxV2R1" + MoneroBase58.encode(ByteArray(127)), pubKeyHex),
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
        val peers = listOf(kexInfo(2), kexInfo(3))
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
            listOf(kexInfo(1)),
            listOf(kexInfo(1), kexInfo(2), kexInfo(3)),
            listOf(kexInfo(1), " "),
            listOf(kexInfo(1), kexInfo(1)),
            // Distinct strings, same signer key: equivocation must be refused.
            listOf(kexInfo(1, filler = 7), kexInfo(1, filler = 9)),
            listOf(kexInfo(1), "MultisigxV2R1notbase58!"),
            listOf(kexInfo(1), "MultisigV1legacy"),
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
        val bridge = FakeBridge(
            // Native may list destinations in any order; they must still match exactly.
            describeResult = NativeCallResult.Ok(describeFields(outputs = releaseOutputs.reversed())),
            signResult = NativeCallResult.Ok(listOf(signedHex, txHash)),
        )
        val engine = NativeMoneroWalletEngine(bridge = bridge)

        val result = engine.allowedBuyerRelease()
        assertEquals(SignTxResult.Signed(signedTxHex = signedHex, txHash = txHash), result)
        assertEquals(listOf("describe:$unsignedTxHex", "sign"), bridge.calls)
        assertEquals(
            listOf(tradeCode, escrowAddress, unsignedTxHex, releaseOutputs.reversed(), fee),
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
        val bridge = FakeBridge(
            describeResult = NativeCallResult.Ok(describeFields()),
            signResult = NativeCallResult.Ok(listOf("aa", txHash)),
        )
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
    fun cosignRefusesWhenTxSetCannotBeDescribedAndNeverSigns() = runBlocking {
        val bridge = FakeBridge(signResult = NativeCallResult.Ok(listOf("aa", txHash)))
        val engine = NativeMoneroWalletEngine(bridge = bridge)

        // Describe error (the NOT_BUILT stub), malformed fields, non-numeric amounts.
        val describes = listOf(
            NativeCallResult.Err(NATIVE_ERR_NOT_BUILT, "stub"),
            NativeCallResult.Ok(listOf("1", "1", "0")),
            NativeCallResult.Ok(listOf("1", "1", "0", "0", "2", buyerAddress)),
            NativeCallResult.Ok(listOf("1", "-5", "0", "0", "2", buyerAddress, "1")),
            NativeCallResult.Ok(listOf("1", "1", "0", "0", "2", buyerAddress, "1x")),
        )
        for (describe in describes) {
            bridge.describeResult = describe
            assertEquals(
                "describe=$describe",
                SignTxResult.Refused(REFUSED_NATIVE_TXSET_UNVERIFIED),
                engine.allowedBuyerRelease(),
            )
        }
        assertFalse("sign must never run, calls=${bridge.calls}", "sign" in bridge.calls)
    }

    @Test
    fun cosignRefusesTxSetThatDoesNotMatchPayouts() = runBlocking {
        val bridge = FakeBridge(signResult = NativeCallResult.Ok(listOf("aa", txHash)))
        val engine = NativeMoneroWalletEngine(bridge = bridge)
        val attacker = "4" + BASE58.drop(5).repeat(2).take(94)

        val hostile = listOf(
            "txset-not-single-tx" to describeFields(txCount = 2),
            "txset-change-output" to describeFields(change = 1_000L),
            "txset-unlock-time" to describeFields(unlockTime = 10L),
            "txset-fee-out-of-bounds" to describeFields(txFee = 0L),
            "txset-fee-out-of-bounds" to describeFields(txFee = MAX_NETWORK_FEE_ATOMIC + 1),
            "txset-payout-mismatch" to describeFields(outputs = listOf(PayoutOutput(attacker, 1_500_000_000_007L))),
            "txset-payout-mismatch" to describeFields(outputs = releaseOutputs + PayoutOutput(attacker, 1L)),
            "txset-payout-mismatch" to describeFields(
                outputs = listOf(PayoutOutput(buyerAddress, 1_499_999_999_999L), PayoutOutput(sellerAddress, 8L)),
            ),
            "txset-input-sum-mismatch" to describeFields(inputSum = 1L),
        )
        for ((reason, fields) in hostile) {
            bridge.describeResult = NativeCallResult.Ok(fields)
            assertEquals("fields=$fields", SignTxResult.Refused(reason), engine.allowedBuyerRelease())
        }
        assertFalse("sign must never run, calls=${bridge.calls}", "sign" in bridge.calls)
    }

    @Test
    fun checkedTxSetCheckRules() {
        val description = TxSetDescription.fromFields(describeFields())!!
        val passed = CheckedTxSet.check(unsignedTxHex, description, releaseOutputs)
        assertTrue(passed is TxSetCheckResult.Passed)
        assertEquals(unsignedTxHex, (passed as TxSetCheckResult.Passed).txSet.unsignedTxHex)

        assertEquals(
            TxSetCheckResult.Rejected("missing-unsigned-tx"),
            CheckedTxSet.check(" ", description, releaseOutputs),
        )
        assertEquals(
            TxSetCheckResult.Rejected("txset-payout-mismatch"),
            CheckedTxSet.check(unsignedTxHex, description, emptyList()),
        )
        assertEquals(
            TxSetCheckResult.Rejected("txset-fee-out-of-bounds"),
            CheckedTxSet.check(unsignedTxHex, description, releaseOutputs, maxFeeAtomic = fee - 1),
        )
        val overflow = description.copy(
            destinations = listOf(PayoutOutput(buyerAddress, Long.MAX_VALUE)),
            inputSum = Long.MAX_VALUE,
        )
        assertEquals(
            TxSetCheckResult.Rejected("txset-amount-overflow"),
            CheckedTxSet.check(unsignedTxHex, overflow, listOf(PayoutOutput(buyerAddress, Long.MAX_VALUE))),
        )
    }

    @Test
    fun makeMultisigRefusesPeerReplayingOwnSignerKey() = runBlocking {
        val own = kexInfo(5)
        val bridge = FakeBridge(
            prepareResult = NativeCallResult.Ok(listOf(own, pubKeyHex)),
            makeResult = NativeCallResult.Ok(listOf(escrowAddress, "2", "3")),
        )
        val engine = NativeMoneroWalletEngine(bridge = bridge)
        engine.prepareMultisig(tradeCode)

        try {
            engine.makeMultisig(tradeCode, listOf(kexInfo(5, filler = 3), kexInfo(6)))
            fail("Expected IllegalArgumentException for a peer reusing this device's signer key")
        } catch (_: IllegalArgumentException) {
            // Expected
        }
        assertFalse("make" in bridge.calls)
        assertEquals(escrowAddress, engine.makeMultisig(tradeCode, listOf(kexInfo(6), kexInfo(7))).escrowAddress)
    }

    @Test
    fun moneroBase58RoundTripsAndExtractsSignerKey() {
        for (size in listOf(0, 1, 7, 8, 9, 64, 128)) {
            val data = ByteArray(size) { (it * 37 + 11).toByte() }
            assertArrayEquals("size=$size", data, MoneroBase58.decode(MoneroBase58.encode(data)))
        }
        // Leading zero bytes survive.
        val zeros = ByteArray(16)
        assertArrayEquals(zeros, MoneroBase58.decode(MoneroBase58.encode(zeros)))
        // A full block of 'z' overflows 8 bytes; a 1-char tail block is not a valid size.
        assertNull(MoneroBase58.decode("zzzzzzzzzzz"))
        assertNull(MoneroBase58.decode("1"))
        assertNull(MoneroBase58.decode("0OIl"))
        // Monero address sizing: 69 bytes encode to 95 chars.
        assertEquals(95, MoneroBase58.encode(ByteArray(69) { 0x12.toByte() }).length)

        assertArrayEquals(ByteArray(32) { 9.toByte() }, kexSignerKey(kexInfo(9)))
        assertNull(kexSignerKey("MultisigV1" + MoneroBase58.encode(ByteArray(128))))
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
