package com.x2f.demo.core.escrow

/**
 * The Monero daemon the escrow wallets settle through, and the network they are made for: the web's
 * `workerConfig` (Bamove6969/X2F apps/web/src/escrow/worker.ts), `daemonUri: need('VITE_NODE_PROXY_URL')` and
 * `VITE_MONERO_NETWORK`.
 *
 * As the web:
 *  - **Where the URL comes from:** the build only (`-Px2f.nodeProxyUrl`, BuildConfig.X2F_NODE_PROXY_URL). It is
 *    X2F's node proxy (apps/node-proxy), which forwards an allowlist of monerod paths and json_rpc methods to one
 *    `--restricted-rpc` node. There is no server-sent URL, no user setting, no list of public nodes and no failover.
 *  - **The network:** the build only (`-Px2f.moneroNetwork`): `mainnet` or `stagenet`. The web's third value,
 *    `regtest`, is its demo and test network; an app build refuses it (and so does a library built for the app:
 *    only a host test build accepts network code 3), so it is not accepted here.
 *  - **Missing or bad values fail closed:** [parse] answers null and the escrow party never runs (web: the runtime
 *    never starts). Nothing falls back to another node or network.
 *
 * The URL must also pass the native transport rules of [isDaemonAddress] (https with certificate and host-name
 * verification; http only to `localhost` or a canonical 127.0.0.0/8 literal; .onion refused until SOCKS is wired),
 * and be a bare origin with no user info, path, query or fragment (the web: "monero-ts drops any path in a
 * daemon URI, so VITE_NODE_PROXY_URL must be a bare origin"; wallet2 likewise takes only host and port).
 */
class EscrowDaemonConfig private constructor(
    /** The node proxy's origin, as given (wallet2 `init` gets it unchanged). */
    val uri: String,
    val network: MoneroNetwork,
) {
    override fun equals(other: Any?): Boolean = other is EscrowDaemonConfig && other.uri == uri && other.network == network
    override fun hashCode(): Int = uri.hashCode() * 31 + network.hashCode()
    override fun toString(): String = "EscrowDaemonConfig($uri, ${network.name.lowercase(java.util.Locale.ROOT)})"

    companion object {
        /** The web's VITE_MONERO_NETWORK values an app build runs on. */
        private val NETWORKS = mapOf("mainnet" to MoneroNetwork.MAINNET, "stagenet" to MoneroNetwork.STAGENET)

        /** The network [value] names exactly (`mainnet` or `stagenet`), or null. */
        fun networkOf(value: String): MoneroNetwork? = NETWORKS[value]

        /**
         * The build's network (`-Px2f.moneroNetwork`) for address entry outside the escrow party (the payout wallet
         * form); mainnet when the build names none. The escrow party itself never defaults: it needs [parse].
         */
        fun buildNetwork(value: String = com.x2f.demo.BuildConfig.X2F_MONERO_NETWORK): MoneroNetwork =
            networkOf(value.trim()) ?: MoneroNetwork.MAINNET

        /**
         * The config for [nodeProxyUrl] and [network] (build values), or null when either is missing or refused.
         * Both are taken exactly as given: a value with spaces, another case or a path is refused, not repaired.
         */
        fun parse(nodeProxyUrl: String, network: String): EscrowDaemonConfig? {
            val net = networkOf(network) ?: return null
            if (!isDaemonAddress(nodeProxyUrl)) return null
            return EscrowDaemonConfig(nodeProxyUrl, net)
        }
    }
}
