package com.x2f.demo.core.state

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.delay

/** What the room got when it asked for the trade's run ([openEscrowRunRetrying]). */
sealed interface EscrowRunOpen {
    data class Opened(val handle: EscrowRunHandle) : EscrowRunOpen

    /** The source answered: this device holds no run for the trade. */
    data object NoRun : EscrowRunOpen

    /** The room closed before any answer came. */
    data object Closed : EscrowRunOpen
}

internal const val ESCROW_OPEN_RETRY_MS = 2_000L
internal const val ESCROW_OPEN_RETRY_MAX_MS = 60_000L

/**
 * Review F1: [EscrowRunSource.open] for [code], asked again after a failure (the wait doubles from [firstMs] up to
 * [maxMs]) for as long as the room is open. A failure is never taken for "no run here": until a real answer the purge
 * keeps waiting (fail closed). [onFailure] runs after each failed open (the room shows it has no run yet); a failure
 * of its own is ignored and the loop goes on.
 */
suspend fun openEscrowRunRetrying(
    source: EscrowRunSource,
    code: String,
    closed: () -> Boolean,
    firstMs: Long = ESCROW_OPEN_RETRY_MS,
    maxMs: Long = ESCROW_OPEN_RETRY_MAX_MS,
    onFailure: suspend () -> Unit = {},
): EscrowRunOpen {
    var wait = firstMs.coerceAtLeast(1)
    while (true) {
        if (closed()) return EscrowRunOpen.Closed
        try {
            return source.open(code)?.let { EscrowRunOpen.Opened(it) } ?: EscrowRunOpen.NoRun
        } catch (e: CancellationException) {
            throw e
        } catch (_: Exception) {
            // Review N1: a failing onFailure (the room's view refresh) never ends the loop, so it is never an answer.
            try {
                onFailure()
            } catch (e: CancellationException) {
                throw e
            } catch (_: Exception) {
            }
        }
        delay(wait)
        wait = (wait * 2).coerceAtMost(maxMs.coerceAtLeast(1))
    }
}
