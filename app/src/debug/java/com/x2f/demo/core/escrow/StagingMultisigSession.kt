package com.x2f.demo.core.escrow

import java.nio.ByteBuffer
import java.security.MessageDigest
import java.util.Base64

// Stage-1 staging/test multisig session. Debug source set only (like StagingEscrowWalletEngine): release
// builds cannot compile, reference or ship it.

/**
 * A FAKE, deterministic multisig wallet with wallet2's 2-of-3 setup flow and refusals, and NOTHING else:
 * no Monero keys, no chain. It is byte for byte the fake engine of tools/party-vectors (the web party ran
 * against it to make party-vectors.json):
 *  - signer key  = H("x2f:staging:msig:signer:v1", seed)
 *  - prepare     = "StagingMsigR1" + signer key                        (round 1, the same every time)
 *  - make        = "StagingMsigR2" + own key + H(kex, seed, "2", signers)  after checking two distinct
 *                  round-1 messages whose keys differ from the own one (`bad-multisig` otherwise)
 *  - exchange #1 = "StagingMsigR3" + own key + H(kex, seed, "3", signers, sorted peer messages), not ready
 *  - exchange #2 = ready; the address is "4" + base58 chars of H("x2f:staging:msig:address:v1", signers, i)
 *  - save        = {v: 1, keys: base64(seed), cache: base64("<round>|<signers,>|<address>")}
 * where H is SHA-256 over each part as a 4-byte big-endian length and its UTF-8 bytes, and every peer
 * message of a kex round must name one of the other two signers.
 */
class StagingMultisigSession private constructor(
    private val seed: ByteArray,
    private var round: Int,
    private var signers: List<String>,
    private var addr: String,
) : MultisigSession {
    constructor(seed: ByteArray) : this(seed.copyOf(), 0, emptyList(), "") {
        require(seed.size == SEED_BYTES) { "staging multisig: seed must be 32 bytes" }
    }

    private val seedHex: String = seed.toHex()

    private fun own(): String = hh(SIGNER_DOMAIN, seedHex)

    private fun bad(detail: String): Nothing = throw EscrowEngineException(EscrowEngineException.BAD_MULTISIG, detail)

    override suspend fun prepare(): String = R1 + own()

    override suspend fun make(peers: List<String>): String {
        if (round != 0) bad("already multisig")
        if (peers.size != 2) bad("expected 2 peers")
        val keys = peers.map { p -> if (p.startsWith(R1) && KEY.matches(p.substring(R1.length))) p.substring(R1.length) else bad("a peer setup message is not a round-1 kex message") }
        val all = listOf(own()) + keys
        if (all.toSet().size != 3) bad("two signers share a key")
        signers = all.sorted()
        round = 1
        return R2 + own() + hh(KEX_DOMAIN, seedHex, "2", signers.joinToString(","))
    }

    override suspend fun exchange(peers: List<String>): KexResult {
        if (round != 1 && round != 2) bad("not in a kex round")
        val prefix = if (round == 1) R2 else R3
        if (peers.size != 2) bad("expected 2 peers")
        val keys = peers.map { p ->
            if (p.startsWith(prefix) && p.length == prefix.length + 128 && HEX.matches(p.substring(prefix.length))) {
                p.substring(prefix.length, prefix.length + 64)
            } else {
                bad("a peer message is not of this round")
            }
        }
        val own = own()
        if (keys.any { it !in signers || it == own } || keys[0] == keys[1]) bad("a peer message names another signer")
        if (round == 1) {
            round = 2
            return KexResult(R3 + own + hh(KEX_DOMAIN, seedHex, "3", signers.joinToString(","), peers.sorted().joinToString(",")), ready = false)
        }
        round = 3
        addr = stagingAddress(signers)
        return KexResult("", ready = true)
    }

    override suspend fun address(): String {
        if (round != 3) throw EscrowEngineException(EscrowEngineException.NOT_READY)
        return addr
    }

    override suspend fun save(): SavedMultisigSession = SavedMultisigSession(
        v = 1,
        keys = Base64.getEncoder().encodeToString(seed),
        cache = Base64.getEncoder().encodeToString("$round|${signers.joinToString(",")}|$addr".toByteArray(Charsets.UTF_8)),
    )

    override fun toString(): String = "StagingMultisigSession(round=$round)"

    companion object {
        const val SEED_BYTES = 32
        private const val R1 = "StagingMsigR1"
        private const val R2 = "StagingMsigR2"
        private const val R3 = "StagingMsigR3"
        private const val SIGNER_DOMAIN = "x2f:staging:msig:signer:v1"
        private const val KEX_DOMAIN = "x2f:staging:msig:kex:v1"
        private const val ADDRESS_DOMAIN = "x2f:staging:msig:address:v1"
        private const val ALPHABET = "123456789ABCDEFGHJKLMNPQRSTUVWXYZabcdefghijkmnopqrstuvwxyz"
        private const val ADDRESS_LEN = 95
        private val KEY = Regex("^[0-9a-f]{64}$")
        private val HEX = Regex("^[0-9a-f]+$")
        private val B64_32 = Regex("^[A-Za-z0-9+/]{43}=$")
        private val ROUND = Regex("^[0-3]$")

        /** engine.ts `resume`: `bad-saved-session` for anything [save] cannot write. */
        fun resume(saved: SavedMultisigSession): StagingMultisigSession {
            fun bad(): Nothing = throw EscrowEngineException(EscrowEngineException.BAD_SAVED_SESSION)
            if (saved.v != 1 || !B64_32.matches(saved.keys)) bad()
            val seed = runCatching { Base64.getDecoder().decode(saved.keys) }.getOrNull()?.takeIf { it.size == SEED_BYTES } ?: bad()
            val text = runCatching { String(Base64.getDecoder().decode(saved.cache), Charsets.UTF_8) }.getOrNull() ?: bad()
            val parts = text.split('|')
            if (parts.size != 3 || !ROUND.matches(parts[0])) bad()
            val round = parts[0].toInt()
            val signers = if (parts[1].isEmpty()) emptyList() else parts[1].split(',')
            val addr = parts[2]
            if (signers.any { !KEY.matches(it) } || (round == 0) != signers.isEmpty() || (round > 0 && signers.size != 3)) bad()
            if (if (round == 3) addr != stagingAddress(signers) else addr != "") bad()
            return StagingMultisigSession(seed, round, signers, addr)
        }

        internal fun stagingAddress(signers: List<String>): String {
            val out = StringBuilder("4")
            var counter = 0
            while (out.length < ADDRESS_LEN) {
                for (b in h(ADDRESS_DOMAIN, signers[0], signers[1], signers[2], counter.toString())) {
                    if (out.length >= ADDRESS_LEN) break
                    out.append(ALPHABET[(b.toInt() and 0xFF) % 58])
                }
                counter++
            }
            return out.toString()
        }

        private fun h(vararg parts: String): ByteArray {
            val d = MessageDigest.getInstance("SHA-256")
            for (p in parts) {
                val b = p.toByteArray(Charsets.UTF_8)
                d.update(ByteBuffer.allocate(Int.SIZE_BYTES).putInt(b.size).array())
                d.update(b)
            }
            return d.digest()
        }

        private fun hh(vararg parts: String): String = h(*parts).toHex()

        private fun ByteArray.toHex(): String = joinToString("") { "%02x".format(it.toInt() and 0xFF) }
    }
}
