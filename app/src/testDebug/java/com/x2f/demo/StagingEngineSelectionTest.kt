package com.x2f.demo

import com.x2f.demo.core.escrow.StagingEscrowWalletEngine
import com.x2f.demo.core.escrow.WalletEngineMode
import com.x2f.demo.core.escrow.selectEscrowWalletEngine
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/** Debug-only: the staging/test wallet exists only in the debug source set. */
class StagingEngineSelectionTest {
    @Test
    fun selectorReturnsStagingEngineInDebugBuild() {
        val engine = selectEscrowWalletEngine(WalletEngineMode.STAGING_TEST)
        assertTrue(engine is StagingEscrowWalletEngine)
        assertEquals(WalletEngineMode.STAGING_TEST, engine.mode)
    }
}
