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
    /**
     * The PEM CA bundle for an https [nativeDaemonUri] (native OpenSSL has no CA store on Android), asked for on the
     * wallet lane when a wallet first connects ([MemoCaFile]); null: none is passed.
     */
    nativeDaemonCaFile: (() -> String?)? = null,
    /** The network the native wallets are made for (wallet2 network_type, address tags). */
    nativeNetwork: MoneroNetwork = MoneroNetwork.MAINNET,
): EscrowWalletEngine = when (mode) {
    WalletEngineMode.STAGING_TEST ->
        stagingEngineFactory?.invoke()
            ?: throw WalletEngineUnavailableException(mode, "staging test wallet is excluded from release builds")
    WalletEngineMode.NATIVE_MONERO_JNI -> NativeMoneroWalletEngine(
        bridge = nativeBridge,
        walletPasswords = nativeWalletPasswords,
        network = nativeNetwork,
        daemonUri = nativeDaemonUri,
        daemonCaFile = nativeDaemonCaFile,
    )
}

/**
 * The live trade room's wallet engine: native wallet2 on the build's [daemon] (X2F's node proxy and network, web
 * workerConfig). [caFile] is asked only for an https daemon (the platform CAs for OpenSSL, [SystemCaBundle]), and only
 * when a wallet first connects, on the wallet lane ([MemoCaFile]: kept once made, made again after a failure).
 * Without a [daemon] the wallets are still made (setup needs no daemon) but every settlement call refuses with
 * `unsupported` before any native call; the escrow party does not run then anyway ([com.x2f.demo.core.state.LiveTradeConfig.escrowRunnable]).
 */
fun selectLiveEscrowWalletEngine(
    daemon: EscrowDaemonConfig?,
    passwords: NativeWalletPasswords?,
    caFile: () -> String?,
    bridge: MoneroNativeBridge = JniMoneroNativeBridge,
): EscrowWalletEngine = selectEscrowWalletEngine(
    WalletEngineMode.NATIVE_MONERO_JNI,
    nativeBridge = bridge,
    nativeWalletPasswords = passwords,
    nativeDaemonUri = daemon?.uri,
    // Not made here (this runs on whatever thread first asks for the engine, often the main one): the first
    // connect makes it on the wallet lane, keeps it once made, and makes it again after a failure.
    nativeDaemonCaFile = if (daemon != null && daemon.uri.startsWith("https://")) MemoCaFile(caFile) else null,
    nativeNetwork = daemon?.network ?: MoneroNetwork.MAINNET,
)
