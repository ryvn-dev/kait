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
import kotlin.time.TimeMark
import kotlin.time.TimeSource

/**
 * One deadline shared by everything inside a run scope. On expiry the runs nested in the scope are
 * cancelled first and report their own timeout; the scope body is cancelled once the last of them returned.
 */
internal class RunDeadline(
    enclosingCalls: RunningCalls?,
    private val cancelBody: (CancellationException) -> Unit,
) : AbstractCoroutineContextElement(Key) {
    companion object Key : CoroutineContext.Key<RunDeadline>

    private class Expiry(val cause: TimeoutCancellationException, val timeout: Duration)

    private class Holder(val onExpiry: (TimeoutCancellationException, Duration) -> Unit)

    private val holders = LinkedHashSet<Holder>()
    private var expiry: Expiry? = null
    private var bodyCancelled = false

    /** What runs under this deadline; the scope body carries it in its context. */
    val calls = RunningCalls(enclosingCalls) { expired }

    val expired: Boolean get() = synchronized(this) { expiry != null }

    /** The timeout that expired this deadline, naming what it cut off, or null while it has not expired. */
    fun timeout(): KaitTimeoutException? = synchronized(this) { expiry?.timeout }?.let(calls::timeout)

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
        if (!currentCoroutineContext().isActive) return failure
        return timeout() ?: failure
    }
}

/** When the innermost time limit around this coroutine ends: a retry whose wait would end later is not worth waiting for. */
internal class RunEnds(val at: TimeMark) : AbstractCoroutineContextElement(Key) {
    companion object Key : CoroutineContext.Key<RunEnds>
}

/** The [RunEnds] of a run given [limit] from now, or the enclosing one when that comes first. */
private suspend fun runEnds(limit: Duration): RunEnds {
    val context = currentCoroutineContext()
    val enclosing = context[RunEnds]
    if (enclosing != null && -enclosing.at.elapsedNow() <= limit) return enclosing
    return RunEnds((context[ToolAttemptClock]?.source ?: TimeSource.Monotonic).markNow() + limit)
}

/** True when a wait of [wait] from now ends when the run's time limit does or later; false for a run without one. */
internal suspend fun outlivesRun(wait: Duration): Boolean =
    currentCoroutineContext()[RunEnds]?.let { wait >= -it.at.elapsedNow() } ?: false

/**
 * A run's own timeout. Only its expiry becomes [KaitTimeoutException]: a timeout of the caller or inside the run
 * cancels the run with someone else's [TimeoutCancellationException], which passes through unchanged.
 */
internal class RunTimeout(private val limit: Duration) {
    @Volatile
    private var caller: Job? = null

    @Volatile
    private var calls: RunningCalls? = null

    suspend fun bound(block: suspend () -> AgentResult): AgentResult {
        val outer = currentCoroutineContext()
        caller = outer[Job]
        return withTimeoutOrNull(limit) {
            val run = coroutineContext.job
            val running = RunningCalls(outer[RunningCalls]) { !run.isActive }
            calls = running
            withContext(running + runEnds(limit)) { block() }
        } ?: throw timeout()
    }

    /** This timeout as the run reports it, naming what it cut off. */
    fun timeout(): KaitTimeoutException = calls?.timeout(limit) ?: KaitTimeoutException(limit)

    /** True in the run when this timeout cancelled it: the run is cancelled while the coroutine that bounded it is not. */
    suspend fun expired(): Boolean =
        calls != null && !currentCoroutineContext().isActive && caller?.isActive != false
}

/**
 * What a run returns once it is over in time: [decide] is called where its outcome is known, before the afterAgent
 * hooks are told of it, and a time limit that expires while they run no longer takes the place of the value [keep] gets.
 */
internal class RunOutcome<T> {
    private class Kept<T>(val value: T)

    @Volatile
    private var inTime = false

    @Volatile
    private var kept: Kept<T>? = null

    /** The run has its value: in time when no limit cancelled it yet, or when the value is [saved] all the same. */
    suspend fun decide(saved: Boolean) {
        inTime = saved || currentCoroutineContext().isActive
    }

    /** Keeps [value], what the run returns after its hooks, and returns it. */
    fun keep(value: T): T = value.also { if (inTime) kept = Kept(it) }

    /** Runs [limited], the run under its time limits, whose expiry is thrown only when the run was not over in time. */
    suspend fun under(limited: suspend () -> T): T =
        try {
            limited()
        } catch (e: KaitTimeoutException) {
            (kept ?: throw e).value
        }
}

/** Runs [block] under one deadline: [timeout] when set, and the enclosing run deadline when there is one. */
internal suspend fun <T> withRunDeadline(timeout: Duration?, block: suspend () -> T): T {
    val outer = currentCoroutineContext()
    val enclosing = outer[RunDeadline]
    if (timeout == null && enclosing == null) return block()
    var deadline: RunDeadline? = null
    var fromEnclosing: DisposableHandle? = null
    try {
        return try {
            coroutineScope {
                val body = coroutineContext.job
                val own = RunDeadline(outer[RunningCalls]) { cause -> body.cancel(cause) }
                deadline = own
                fromEnclosing = enclosing?.hold(own::expire)
                val timer = timeout?.let { limit ->
                    launch {
                        try {
                            withTimeout(limit) { awaitCancellation() }
                        } catch (e: TimeoutCancellationException) {
                            // A time limit of the caller that cancelled the scope is not this deadline's.
                            if (!currentCoroutineContext().isActive) throw e
                            own.expire(e, limit)
                        }
                    }
                }
                try {
                    val limits = own + own.calls
                    withContext(if (timeout == null) limits else limits + runEnds(timeout)) { block() }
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
