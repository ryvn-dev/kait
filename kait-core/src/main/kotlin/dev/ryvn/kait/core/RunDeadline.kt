package dev.ryvn.kait.core

import dev.ryvn.kait.AgentResult
import dev.ryvn.kait.KaitTimeoutException
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.DisposableHandle
import kotlinx.coroutines.Job
import kotlinx.coroutines.TimeoutCancellationException
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.isActive
import kotlinx.coroutines.job
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import kotlinx.coroutines.withTimeoutOrNull
import kotlin.coroutines.AbstractCoroutineContextElement
import kotlin.coroutines.CoroutineContext
import kotlin.time.Duration

/**
 * One deadline shared by everything inside a run scope. On expiry the runs nested in the scope are
 * cancelled first and report their own timeout; the scope body is cancelled once the last of them returned.
 */
internal class RunDeadline(
    private val cancelBody: (CancellationException) -> Unit,
) : AbstractCoroutineContextElement(Key) {
    companion object Key : CoroutineContext.Key<RunDeadline>

    private class Expiry(val cause: TimeoutCancellationException, val timeout: Duration)

    private class Holder(val onExpiry: (TimeoutCancellationException, Duration) -> Unit)

    private val holders = LinkedHashSet<Holder>()
    private var expiry: Expiry? = null
    private var bodyCancelled = false

    /** The timeout that expired this deadline, or null while it has not expired. */
    val expiredAfter: Duration? get() = synchronized(this) { expiry?.timeout }

    /** Calls [onExpiry] when the deadline expires and keeps the scope body running until the handle is disposed. */
    fun hold(onExpiry: (TimeoutCancellationException, Duration) -> Unit): DisposableHandle {
        val holder = Holder(onExpiry)
        val expired = synchronized(this) {
            holders += holder
            expiry
        }
        if (expired != null) onExpiry(expired.cause, expired.timeout)
        return DisposableHandle {
            synchronized(this) { holders -= holder }
            cancelBodyWhenIdle()
        }
    }

    fun expire(cause: TimeoutCancellationException, timeout: Duration) {
        val held = synchronized(this) {
            if (expiry != null) return
            expiry = Expiry(cause, timeout)
            holders.toList()
        }
        held.forEach { it.onExpiry(cause, timeout) }
        cancelBodyWhenIdle()
    }

    private fun cancelBodyWhenIdle() {
        val cause = synchronized(this) {
            val expired = expiry
            if (expired == null || bodyCancelled || holders.isNotEmpty()) return
            bodyCancelled = true
            expired.cause
        }
        cancelBody(cause)
    }

    /** Runs [block] as a run nested in this deadline: cancelled first on expiry, then thrown as [KaitTimeoutException]. */
    suspend fun <T> nestedRun(block: suspend () -> T): T {
        var held: DisposableHandle? = null
        try {
            return try {
                coroutineScope {
                    val run = coroutineContext.job
                    held = hold { cause, _ -> run.cancel(cause) }
                    block()
                }
            } catch (e: TimeoutCancellationException) {
                throw timedOut(e)
            }
        } finally {
            held?.dispose()
        }
    }

    /** [KaitTimeoutException] when this deadline expired and the caller is still active, else [failure] itself. */
    suspend fun timedOut(failure: TimeoutCancellationException): Throwable {
        val after = expiredAfter ?: return failure
        if (!currentCoroutineContext().isActive) return failure
        return KaitTimeoutException(after)
    }
}

/**
 * A run's own timeout. Only its expiry becomes [KaitTimeoutException]: a timeout of the caller or inside the run
 * cancels the run with someone else's [TimeoutCancellationException], which passes through unchanged.
 */
internal class RunTimeout(private val limit: Duration) {
    @Volatile
    private var caller: Job? = null

    @Volatile
    private var started = false

    suspend fun bound(block: suspend () -> AgentResult): AgentResult {
        caller = currentCoroutineContext()[Job]
        started = true
        return withTimeoutOrNull(limit) { block() } ?: throw KaitTimeoutException(limit)
    }

    /** True in the run when this timeout cancelled it: the run is cancelled while the coroutine that bounded it is not. */
    suspend fun expired(): Boolean =
        started && !currentCoroutineContext().isActive && caller?.isActive != false
}

/** Runs [block] under one deadline: [timeout] when set, and the enclosing run deadline when there is one. */
internal suspend fun <T> withRunDeadline(timeout: Duration?, block: suspend () -> T): T {
    val enclosing = currentCoroutineContext()[RunDeadline]
    if (timeout == null && enclosing == null) return block()
    var deadline: RunDeadline? = null
    var fromEnclosing: DisposableHandle? = null
    try {
        return try {
            coroutineScope {
                val body = coroutineContext.job
                val own = RunDeadline { cause -> body.cancel(cause) }
                deadline = own
                fromEnclosing = enclosing?.hold(own::expire)
                val timer = timeout?.let { limit ->
                    launch {
                        try {
                            withTimeout(limit) { awaitCancellation() }
                        } catch (e: TimeoutCancellationException) {
                            own.expire(e, limit)
                        }
                    }
                }
                try {
                    withContext(own) { block() }
                } finally {
                    timer?.cancel()
                }
            }
        } catch (e: TimeoutCancellationException) {
            throw deadline?.timedOut(e) ?: e
        }
    } finally {
        fromEnclosing?.dispose()
    }
}
