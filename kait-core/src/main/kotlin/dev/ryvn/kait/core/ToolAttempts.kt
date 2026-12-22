@file:OptIn(ExperimentalKaitApi::class)

package dev.ryvn.kait.core

import dev.ryvn.kait.ExperimentalKaitApi
import dev.ryvn.kait.KaitConfigurationException
import dev.ryvn.kait.KaitException
import dev.ryvn.kait.KaitTimeoutException
import dev.ryvn.kait.ToolAdmission
import dev.ryvn.kait.ToolCallRequest
import dev.ryvn.kait.ToolDeniedException
import dev.ryvn.kait.ToolException
import dev.ryvn.kait.ToolRetryPolicy
import dev.ryvn.kait.ToolTimeoutException
import dev.ryvn.kait.UnknownToolOutcomeException
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.isActive
import kotlinx.coroutines.withTimeoutOrNull
import java.util.concurrent.atomic.AtomicBoolean
import kotlin.coroutines.AbstractCoroutineContextElement
import kotlin.coroutines.CoroutineContext
import kotlin.time.Duration
import kotlin.time.TimeSource

/**
 * The attempts of one logical tool call: at most [limit], which is 1 unless the call may retry under a
 * [ToolRetryPolicy.Transient], and then its `maxAttempts`. Only the attempts are counted here: a retry is not another
 * provider attempt, another call for a tool call limit or another start event.
 */
internal class ToolAttempts(val limit: Int) {
    var started: Int = 0
        private set

    /** Counts the attempt about to run and returns its number, the first being 1. */
    fun enter(): Int = ++started

    /** True while fewer than [limit] attempts have started. */
    fun remaining(): Boolean = started < limit
}

/**
 * Runs [admitted], retrying under [ToolRetryPolicy.Transient] after a [toolRetryDelay]: from `initialBackoff`,
 * doubling, jittered and capped. Every attempt reuses the gate's idempotency key. A write retries only when its tool declares a
 * key; without one it runs once. Denials, configuration errors, an [UnknownToolOutcomeException] the handler throws
 * itself, cancellation and fatal JVM errors end the call at once, and a failure [attemptRetryable] refuses is not
 * retried. A write that ends in anything
 * other than a [ToolException] is [UnknownToolOutcomeException] (KAIT-E123): it started, so it may have taken
 * effect. An admission runs once, so each retry is admitted again by [readmit], the tool's allow check, and then
 * checked by [restrict], the agent's tool restrictions: a retry either denies is not run, and ends the call with
 * that denial, or Unknown for a write whose earlier attempt may have landed. Each attempt runs within [limit], the
 * agent's `toolCallTimeout`, as [withinAttemptLimit] describes.
 */
internal suspend fun executeWithRetry(
    request: ToolCallRequest,
    admitted: ToolAdmission.Admitted,
    readmit: suspend () -> ToolAdmission,
    restrict: suspend () -> ToolDeniedException?,
    exhausted: () -> Unit,
    trace: ToolTrace? = null,
    limit: Duration? = null,
): String {
    val policy = (request.tool.retry as? ToolRetryPolicy.Transient)
        ?.takeIf { !request.tool.writes || request.declaredIdempotencyKey != null }
    val attempts = ToolAttempts(policy?.maxAttempts ?: 1)
    var mayHaveLanded = false
    var current = admitted
    // A write whose earlier attempt may have landed has an unknown outcome when its record fails; otherwise the
    // failure to record is thrown, and the attempt it was for does not run.
    fun unrecorded(e: Throwable): Throwable =
        if (request.tool.writes && mayHaveLanded && !isFatal(e) && e !is CancellationException) {
            UnknownToolOutcomeException(request.name, request.idempotencyKey, cause = e)
        } else {
            e
        }
    while (true) {
        val attempt = attempts.enter()
        val started = try {
            trace?.attemptStarted(attempt)
        } catch (e: Throwable) {
            throw unrecorded(e)
        }
        val returned: String? = try {
            val running = current
            withinAttemptLimit(limit, request.name) { running.execute(request.idempotencyKey) }
        } catch (e: Throwable) {
            if (started != null) trace?.attemptFailed(attempt, started, e)
            if (e is CancellationException || e is UnknownToolOutcomeException || e is ToolDeniedException ||
                e is KaitConfigurationException || isFatal(e)
            ) {
                throw e
            }
            val retryable = attemptRetryable(e)
            if (policy == null || !retryable || !attempts.remaining()) {
                if (policy != null && retryable) {
                    logToolRetriesExhausted(request.runId, request.name, e, attempt)
                    trace?.retryAbandoned(attempt, e)
                    exhausted()
                }
                // A ToolException says only that its own attempt did nothing; an earlier attempt may have landed.
                if (!request.tool.writes || (e is ToolException && !mayHaveLanded)) throw e
                if (e is ToolTimeoutException) throw timedOutWrite(request, e)
                throw UnknownToolOutcomeException(request.name, request.idempotencyKey, cause = e)
            }
            if (e !is ToolException) mayHaveLanded = true
            val wait = toolRetryDelay(policy.initialBackoff, attempt)
            logToolRetry(request.runId, request.name, e, attempt, wait)
            try {
                trace?.retryScheduled(attempt, wait, e)
            } catch (failure: Throwable) {
                throw unrecorded(failure).also { it.addSuppressed(e) }
            }
            delay(wait)
            fun refused(error: KaitException): Nothing {
                if (request.tool.writes && mayHaveLanded) {
                    throw UnknownToolOutcomeException(request.name, request.idempotencyKey, cause = error)
                }
                throw error
            }
            try {
                currentCoroutineContext()[RunLeaseCheck]?.check()
            } catch (lost: dev.ryvn.kait.ExecutionConflictException) {
                refused(lost)
            }
            current = when (val again = readmit()) {
                is ToolAdmission.Admitted -> restrict()?.let { refused(it) } ?: again
                is ToolAdmission.Denied -> refused(again.error)
                is ToolAdmission.NeedsApproval -> throw approvalNeededError(request.name, "a retry")
            }
            null
        }
        if (returned != null) {
            if (started != null) {
                try {
                    trace?.attemptCompleted(attempt, started)
                } catch (e: Throwable) {
                    // The attempt ran: a write that cannot be shown to have ended has an unknown outcome.
                    mayHaveLanded = true
                    throw unrecorded(e)
                }
            }
            return returned
        }
    }
}

/**
 * Whether a failed attempt may run again: a [ToolException] other than an argument error, a [ToolTimeoutException], a
 * provider failure that can pass, a model call over its `modelCallTimeout`, or any other exception that is not a JVM
 * [Error], not [retryVetoed] and not a Kait failure of the run itself, such as a limit, a budget, a run timeout, a
 * conflict or a guardrail, which another attempt would meet again.
 */
internal fun attemptRetryable(error: Throwable): Boolean = when {
    error is Error || retryVetoed(error) -> false
    error is ToolException -> error.cause !is IllegalArgumentException
    error is ToolTimeoutException -> true
    error is KaitTimeoutException -> error.perModelCall
    error is KaitException -> transientProvider(error)
    else -> true
}

/** The clock that times each tool attempt against `toolCallTimeout`; tests put a fake one in the coroutine context. */
internal class ToolAttemptClock(val source: TimeSource) : AbstractCoroutineContextElement(Key) {
    companion object Key : CoroutineContext.Key<ToolAttemptClock>
}

/**
 * Runs [attempt], one run of tool [toolName]'s handler, within [limit], or unbounded when it is null. Past the limit
 * the attempt is cancelled and fails with [ToolTimeoutException] (KAIT-E113), and whatever it returns or throws from
 * then on is dropped, a handler that blocked without suspending included. A cancellation of the caller, such as the
 * run timeout, the caller's own cancellation or a lost lease, is never turned into the timeout, and neither is a
 * timeout the handler ran into itself.
 */
internal suspend fun withinAttemptLimit(limit: Duration?, toolName: String, attempt: suspend () -> String): String {
    if (limit == null) return attempt()
    val caller = currentCoroutineContext()
    val started = (caller[ToolAttemptClock]?.source ?: TimeSource.Monotonic).markNow()
    val cut = AtomicBoolean(false)
    fun over(): Boolean = cut.get() || started.elapsedNow() >= limit
    val returned = try {
        withTimeoutOrNull(limit) {
            try {
                attempt()
            } finally {
                if (!isActive && caller.isActive) cut.set(true)
            }
        }
    } catch (e: Throwable) {
        if (isFatal(e)) throw e
        caller.ensureActive()
        if (!over()) throw e
        throw ToolTimeoutException(toolName, limit).apply { addSuppressed(e) }
    }
    caller.ensureActive()
    if (returned == null || over()) throw ToolTimeoutException(toolName, limit)
    return returned
}

private fun timedOutWrite(request: ToolCallRequest, timeout: ToolTimeoutException): UnknownToolOutcomeException =
    UnknownToolOutcomeException(
        request.name,
        request.idempotencyKey,
        "Tool '${request.name}' ran past its toolCallTimeout of ${timeout.timeout}, so its outcome is unknown for " +
            "intent '${request.idempotencyKey}': it may still land. Do not retry under a new identity; query or " +
            "reconcile intent '${request.idempotencyKey}' first. To have Kait retry a timed-out write, declare an " +
            "idempotencyKey and ToolRetryPolicy.Transient on the tool, or raise toolCallTimeout.",
        timeout,
    )

/**
 * Runs [handler], the handler of a call this process started under [lease], until the lease ends: a handler that
 * suspends is cancelled then, retries included. From the lease end on another process may report the call unknown,
 * so whatever a handler still running then returns or throws, a handler that swallowed its cancellation or blocked
 * without suspending included, the call's outcome is unknown. Without a lease it runs unbounded.
 */
internal suspend fun withinLease(lease: LeaseDeadline?, request: ToolCallRequest, handler: suspend () -> String): String {
    if (lease == null) return handler()
    val caller = currentCoroutineContext()
    val cut = AtomicBoolean(false)
    fun ended(): Boolean = cut.get() || lease.ends.hasPassedNow()
    val returned = try {
        withTimeoutOrNull(lease.left) {
            try {
                handler()
            } finally {
                if (!isActive && caller.isActive) cut.set(true)
            }
        }
    } catch (e: Throwable) {
        if (isFatal(e) || (e is CancellationException && !caller.isActive) || !ended()) throw e
        throw leaseEnded(lease, request, e)
    }
    if (returned == null || ended()) throw leaseEnded(lease, request, null)
    return returned
}

private fun leaseEnded(lease: LeaseDeadline, request: ToolCallRequest, cause: Throwable?): UnknownToolOutcomeException =
    UnknownToolOutcomeException(
        request.name,
        request.idempotencyKey,
        "Tool '${request.name}' was still running when its lease ended at ${lease.until}, so its outcome is unknown " +
            "for intent '${request.idempotencyKey}', whatever it returned or threw after that: it may still land if " +
            "the tool kept acting after cancellation. Do not retry under a new identity; query or reconcile intent " +
            "'${request.idempotencyKey}' first. Give a tool that can run longer a longer lease (requireApproval(lease " +
            "= ...) or callAfterApproval(lease = ...)), or a longer run timeout for a write that needs no person.",
        cause,
    )
