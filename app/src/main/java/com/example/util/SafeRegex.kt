package com.example.util

import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicInteger
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.withTimeoutOrNull

/**
 * Runs regex work off the main thread.
 *
 * Android's regex engine (ICU) runs natively and cannot be interrupted, so a catastrophic
 * pattern such as `(a+)+$` would freeze the UI forever if evaluated on the main thread.
 * Here the work runs on a daemon thread and the caller simply stops waiting after [timeoutMs].
 * A runaway thread finishes (or is discarded) in the background. [MAX_IN_FLIGHT] caps how
 * many such threads may exist at once.
 */
object SafeRegex {
    private const val MAX_IN_FLIGHT = 4
    private val inFlight = AtomicInteger(0)
    private val executor = Executors.newCachedThreadPool { runnable ->
        Thread(runnable, "regex-eval").apply {
            isDaemon = true
            priority = Thread.MIN_PRIORITY
        }
    }

    /** Returns null when the work timed out or too many earlier evaluations are still running. */
    suspend fun <T> run(timeoutMs: Long = 1500L, block: () -> T): T? {
        if (inFlight.get() >= MAX_IN_FLIGHT) return null
        val result = CompletableDeferred<T>()
        inFlight.incrementAndGet()
        executor.execute {
            try {
                result.complete(block())
            } catch (t: Throwable) {
                result.completeExceptionally(t)
            } finally {
                inFlight.decrementAndGet()
            }
        }
        return withTimeoutOrNull(timeoutMs) { result.await() }
    }
}
