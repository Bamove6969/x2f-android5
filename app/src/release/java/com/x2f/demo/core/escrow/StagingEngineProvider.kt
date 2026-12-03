package com.x2f.demo.core.escrow

/**
 * Release builds: the Stage-1 staging/test wallet is not compiled in, so
 * [selectEscrowWalletEngine] refuses [WalletEngineMode.STAGING_TEST].
 */
internal object StagingEngineProvider {
    val factory: (() -> EscrowWalletEngine)? = null
}
