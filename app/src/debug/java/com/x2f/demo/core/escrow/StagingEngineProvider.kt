package com.x2f.demo.core.escrow

/**
 * Debug builds only: exposes the Stage-1 staging/test wallet to [selectEscrowWalletEngine].
 * The release source set defines the same object with a null factory.
 */
internal object StagingEngineProvider {
    val factory: (() -> EscrowWalletEngine)? = { StagingEscrowWalletEngine() }
}
