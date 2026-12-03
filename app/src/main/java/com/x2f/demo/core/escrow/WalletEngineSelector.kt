package com.x2f.demo.core.escrow

/**
 * The requested [WalletEngineMode] cannot run in this build.
 */
class WalletEngineUnavailableException(
    val mode: WalletEngineMode,
    reason: String,
) : IllegalStateException("Wallet engine $mode unavailable: $reason")

/**
 * Builds the [EscrowWalletEngine] for [mode].
 *
 * - [WalletEngineMode.STAGING_TEST] needs [stagingEngineFactory], which is non-null only in
 *   debug builds ([StagingEngineProvider] in `app/src/debug/`). In release it is null and
 *   this throws [WalletEngineUnavailableException]: the staging wallet is not even compiled in.
 * - [WalletEngineMode.NATIVE_MONERO_JNI] always returns a [NativeMoneroWalletEngine]. When
 *   `libx2f_monero.so` is not packaged (default builds) that engine fails closed per call;
 *   it never falls back to the staging engine. Its multisig sessions need [nativeWalletPasswords]
 *   (KeystoreVault); without them they refuse with `unsupported`.
 */
fun selectEscrowWalletEngine(
    mode: WalletEngineMode,
    stagingEngineFactory: (() -> EscrowWalletEngine)? = StagingEngineProvider.factory,
    nativeBridge: MoneroNativeBridge = JniMoneroNativeBridge,
    nativeWalletPasswords: NativeWalletPasswords? = null,
    /** The monerod native settlement uses; null (no daemon configured yet) refuses settlement with `unsupported`. */
    nativeDaemonUri: String? = null,
    /** PEM CA bundle for an https [nativeDaemonUri] (native OpenSSL has no CA store on Android). */
    nativeDaemonCaFile: String? = null,
): EscrowWalletEngine = when (mode) {
    WalletEngineMode.STAGING_TEST ->
        stagingEngineFactory?.invoke()
            ?: throw WalletEngineUnavailableException(mode, "staging test wallet is excluded from release builds")
    WalletEngineMode.NATIVE_MONERO_JNI -> NativeMoneroWalletEngine(bridge = nativeBridge, walletPasswords = nativeWalletPasswords, daemonUri = nativeDaemonUri, daemonCaFile = nativeDaemonCaFile)
}
