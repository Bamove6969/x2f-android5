package com.x2f.demo.core.escrow

import com.x2f.demo.core.crypto.AttestationContext
import com.x2f.demo.core.crypto.ChatIdentity
import com.x2f.demo.core.crypto.ChatProtocolV2
import com.x2f.demo.core.crypto.ChatRole
import com.x2f.demo.core.crypto.VerifiedAttestation
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Deferred
import kotlinx.coroutines.Job
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.JsonObject

/**
 * runParty's loop around an [EscrowParty] over the relay ([EscrowTransport], e.g. RelayTransport on
 * channelFor(code, 'escrow')): start (or resume), each relay frame in turn, the resend timer every
 * resendMs, and a resend on every reconnect. One step at a time (a mutex: the web's promise chain).
 * The party closes the transport itself when it fails; a transport that ends for good fails the party.
 */
class EscrowPartyChannel private constructor(private val transport: EscrowTransport, private val resendMs: Long) {
    private val mutex = Mutex()
    private var jobs: List<Job> = emptyList()

    lateinit var party: EscrowParty
        private set

    @Volatile
    private var stopped = false

    private suspend fun step(fn: suspend EscrowParty.() -> Unit) {
        mutex.withLock { if (!stopped) party.fn() }
    }

    fun start(scope: CoroutineScope) {
        check(jobs.isEmpty()) { "party: already started" }
        transport.onReconnect { scope.launch { step { reconnected() } } }
        jobs = listOf(
            // Undispatched: the start step holds the mutex before start() returns, so a read (funds()) or a
            // settle() called right after queues behind it, never meets a party that has not started.
            scope.launch(start = CoroutineStart.UNDISPATCHED) {
                step { start() }
                while (isActive && !stopped && party.failure == null) {
                    val raw = try {
                        transport.next()
                    } catch (e: CancellationException) {
                        throw e
                    } catch (e: Exception) {
                        step { transportEnded(e) }
                        jobs.forEach { if (it !== coroutineContext[Job]) it.cancel() }
                        return@launch
                    }
                    step { onFrame(raw) }
                }
            },
            scope.launch {
                while (isActive && !stopped && party.failure == null) {
                    delay(resendMs)
                    step { tick() }
                }
            },
        )
    }

    /**
     * party.ts stop(): no step starts after this; the transport closes (ending a pending read), a step
     * already running finishes, and only then does the party fail with `stopped` (under the same mutex,
     * so it never races that step over the failure or ready()'s settling). Never call it from inside a
     * step (a [PartyListener] callback): it waits for that step.
     *
     * The wait and the fail run NonCancellable: a caller cancelled while a step is still running (a room
     * closed mid-setup) still gets the party failed with `stopped`, so a pending ready() is refused
     * ([PartyListener.onReadyRefused]) rather than left hanging, as the web's stop() never abandons it.
     */
    suspend fun stop() {
        stopped = true
        party.requestStop() // at once, as the web's stop(): a settle() or read queued behind the running step never runs
        transport.close()
        withContext(NonCancellable) {
            mutex.withLock { party.stop() }
            jobs.forEach { it.cancel() }
        }
    }

    /**
     * party.ts settle(), queued behind the step in progress. Pass only an outcome [EscrowSettlePolicy] allowed.
     * The result completes as the web's promise settles (a step later, possibly); after [stop] it fails with
     * `stopped`.
     */
    suspend fun settle(o: Outcome): Deferred<String?> {
        settleGate?.invoke(o)
        return mutex.withLock {
            if (stopped) CompletableDeferred<String?>().also { it.completeExceptionally(PartyError(PartyError.STOPPED)) } else party.settle(o)
        }
    }

    /**
     * Tests only (null in the app): awaited at the start of [settle], before its step is queued, so a test can hold a
     * hand-off between the runtime's checks and the party (a commit that races it).
     */
    @Volatile internal var settleGate: (suspend (Outcome) -> Unit)? = null

    /**
     * party.ts funds(): answers after the relay ended too (the wallet stays open until [stop]: review M1);
     * refuses after a [PartyError] (which closed the wallet) or [stop].
     */
    suspend fun funds(): Funds = mutex.withLock { notStopped(); party.funds() }

    /** party.ts landed(). */
    suspend fun landed(o: Outcome): String? = mutex.withLock { notStopped(); party.landed(o) }

    /** party.ts spendInfo(). */
    suspend fun spendInfo(): String = mutex.withLock { notStopped(); party.spendInfo() }

    /** PartyHandle.keyPays (settled proof): true / false, or null for 'unavailable'. */
    suspend fun keyPays(txHash: String, txKey: String, to: List<Payout>): Boolean? = mutex.withLock { notStopped(); party.keyPays(txHash, txKey, to) }

    /** PartyHandle.keyReceived (settled proof, bounded check). */
    suspend fun keyReceived(txHash: String, txKey: String, addresses: List<String>): TxKeyPaysResult =
        mutex.withLock { notStopped(); party.keyReceived(txHash, txKey, addresses) }

    /** PartyHandle.txHeight (settled proof): the tx's block on this device's own daemon, or null. */
    suspend fun txHeight(txHash: String): Long? = mutex.withLock { notStopped(); party.txHeight(txHash) }

    /** A call queued before [stop] that reaches the mutex after it: refused, never run (the web's run() skips it). */
    private fun notStopped() {
        if (stopped) throw PartyError(PartyError.STOPPED)
    }

    companion object {
        /** A channel around a party built by [build] (given the transport's send and close). */
        internal fun forParty(transport: EscrowTransport, resendMs: Long, build: (send: (JsonObject) -> Unit, close: () -> Unit) -> EscrowParty): EscrowPartyChannel =
            EscrowPartyChannel(transport, resendMs).also { it.party = build(transport::send, transport::close) }

        /**
         * The party for a trade whose attestation this device verified: role, participants and channel come
         * only from [attestation] (the escrow channel must be channelFor(code, 'escrow')), state from
         * [vault] (KeystoreVault, [PartyStateStore]). Throws IllegalArgumentException for a chat attestation,
         * a moderator role, an identity that is not this role's attested one, or a wrong channel.
         */
        fun forAttestation(
            attestation: VerifiedAttestation,
            me: ChatIdentity,
            engine: EscrowWalletEngine,
            vault: SignalsVault,
            transport: EscrowTransport,
            listener: PartyListener = object : PartyListener {},
            resendMs: Long = 3000,
            resendMaxMs: Long = 60_000,
            /** The saved session may open from its keys alone (a restored trade: EscrowParty.keysOnlyResume). */
            keysOnlyResume: Boolean = false,
        ): EscrowPartyChannel {
            require(attestation.context == AttestationContext.TRADE && attestation.terms != null) { "party: not a trade attestation" }
            require(attestation.role == ChatRole.BUYER || attestation.role == ChatRole.SELLER) { "party: a trader's party" }
            val channel = ChatProtocolV2.channelFor(attestation.trade, "escrow")
            require(attestation.channels["escrow"] == channel) { "party: the attested escrow channel is not channelFor(code, 'escrow')" }
            val c = EscrowPartyChannel(transport, resendMs)
            c.party = EscrowParty(
                role = attestation.role,
                channel = channel,
                me = me,
                participants = attestation.participants,
                engine = engine,
                store = PartyStateStore(vault, channel),
                sendFrame = transport::send,
                closeTransport = transport::close,
                listener = listener,
                resendMs = resendMs,
                resendMaxMs = resendMaxMs,
            ).also { it.keysOnlyResume = keysOnlyResume }
            return c
        }
    }
}
