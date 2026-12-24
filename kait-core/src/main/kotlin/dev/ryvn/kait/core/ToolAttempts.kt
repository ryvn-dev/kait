@file:OptIn(ExperimentalKaitApi::class)

package dev.ryvn.kait.core

import dev.ryvn.kait.ExperimentalKaitApi
import dev.ryvn.kait.KaitConfigurationException
import dev.ryvn.kait.ToolAdmission
import dev.ryvn.kait.ToolCallRequest
import dev.ryvn.kait.ToolContent
import dev.ryvn.kait.ToolFiles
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
 * that denial. A write whose earlier attempt may have landed ends Unknown whatever ends the call, a later attempt's
 * own refusal included, with that as the cause; so does one whose handler ran a write that landed before it failed, or
 * a write that ended unknown, which its return does not settle and after which it is not retried. Each attempt runs within [limit], the
 * tool's own timeout or else the agent's `toolCallTimeout`, as [withinAttemptLimit] describes. No attempt runs once
 * its call was [settled], because the middleware around it ended first.
 */
internal suspend fun executeWithRetry(
    request: ToolCallRequest,
    admitted: ToolAdmission.Admitted,
    readmit: suspend () -> ToolAdmission,
    restrict: suspend () -> ToolDeniedException?,
    exhausted: () -> Unit,
    trace: ToolTrace? = null,
    limit: Duration? = null,
    settled: () -> Boolean = { false },
    files: ToolFiles? = null,
): ToolContent {
    val policy = (request.tool.retry as? ToolRetryPolicy.Transient)
        ?.takeIf { !request.tool.writes || request.declaredIdempotencyKey != null }
    val attempts = ToolAttempts(policy?.maxAttempts ?: 1)
    val earlier = mutableListOf<Throwable>()
    val watch = if (request.tool.writes) EffectWatch(request.runId, currentCoroutineContext()[EffectWatch]) else null
    var openAttempt = false
    fun mayHaveLanded(): Boolean = openAttempt || watch?.unknownWrite != null || watch?.landedWrite != null
    var current = admitted
    // What a call that ends on [e] throws. A write whose earlier attempt may have landed has an unknown outcome
    // whatever ends it: a refusal, a failed check or a failed record says nothing about that attempt. A cancellation
    // and a fatal error keep their type, and the pipeline reports the write unknown.
    fun ending(e: Throwable): Throwable =
        if (request.tool.writes && mayHaveLanded() && !isFatal(e) && e !is CancellationException && e !is UnknownToolOutcomeException) {
            unknownWrite(request, watch, e)
        } else {
            e
        }
    while (true) {
        val attempt = attempts.enter()
        val started = try {
            trace?.attemptStarted(attempt)
        } catch (e: Throwable) {
            throw ending(e)
        }
        if (settled()) throw unknownWrite(request, watch, earlier.lastOrNull())
        val returned: ToolContent? = try {
            val running = current
            withinAttemptLimit(limit, request.name) {
                val called: suspend () -> ToolContent = { running.executeForContent(request.idempotencyKey) }
                val handler: suspend () -> ToolContent = if (files == null) called else ({ withElement(files, called) })
                if (watch == null) handler() else watch.watching(handler)
            }
        } catch (e: Throwable) {
            started?.let { trace?.attemptFailed(it, e) }
            if (e is CancellationException || e is UnknownToolOutcomeException || e is ToolDeniedException ||
                e is KaitConfigurationException || isFatal(e)
            ) {
                throw ending(e)
            }
            val retryable = attemptRetryable(e) && watch?.unknownWrite == null && watch?.newKeyWrite != true && !settled()
            val wait = policy?.takeIf { retryable && attempts.remaining() }?.let { toolRetryDelay(it.initialBackoff, attempt) }
            if (wait == null || outlivesRun(wait)) {
                e.after(earlier)
                if (policy != null && retryable) {
                    logToolRetriesExhausted(request.runId, request.name, e, attempt)
                    started?.let { trace?.retryAbandoned(it, e) }
                    exhausted()
                }
                // A ToolException says only that its own attempt did nothing; an earlier attempt may have landed.
                if (!request.tool.writes || (e is ToolException && !mayHaveLanded())) throw e
                if (e is ToolTimeoutException) throw timedOutWrite(request, e)
                throw unknownWrite(request, watch, e)
            }
            if (e !is ToolException) openAttempt = true
            logToolRetry(request.runId, request.name, e, attempt, wait)
            try {
                started?.let { trace?.retryScheduled(it, wait, e) }
            } catch (failure: Throwable) {
                throw ending(failure).also { it.addSuppressed(e) }
            }
            earlier += e
            delay(wait)
            current = try {
                currentCoroutineContext()[RunLeaseCheck]?.check()
                when (val again = readmit()) {
                    is ToolAdmission.Admitted -> restrict()?.let { throw it } ?: again
                    is ToolAdmission.Denied -> throw again.error
                    is ToolAdmission.NeedsApproval -> throw approvalNeededError(request.name, "a retry")
                }
            } catch (e: Throwable) {
                throw ending(e)
            }
            if (settled()) throw unknownWrite(request, watch, e)
            currentCoroutineContext().ensureActive()
            null
        }
        if (returned != null) {
            if (started != null) {
                try {
                    trace?.attemptCompleted(started)
                } catch (e: Throwable) {
                    // The attempt ran: a write that cannot be shown to have ended has an unknown outcome.
                    openAttempt = true
                    throw ending(e)
                }
            }
            if (watch?.unknownWrite != null) throw unknownWrite(request, watch, cause = null)
            return returned
        }
    }
}

/**
 * Whether a failed attempt may run again: any failure the caller did not already end the call on, such as a
 * [ToolTimeoutException], except an argument error and a [retryVetoed] one, which another attempt would meet again.
 */
internal fun attemptRetryable(error: Throwable): Boolean =
    !(error is ToolException && error.cause is IllegalArgumentException) && !retryVetoed(error)

/** The clock that times each tool attempt against its limit; tests put a fake one in the coroutine context. */
internal class ToolAttemptClock(val source: TimeSource) : AbstractCoroutineContextElement(Key) {
    companion object Key : CoroutineContext.Key<ToolAttemptClock>
}

/**
 * Runs [attempt], one run of tool [toolName]'s handler, within [limit], or unbounded when it is null. Past the limit
 * the attempt is cancelled and fails with [ToolTimeoutException] (KAIT-E113), and whatever it returns or throws from
 * then on is dropped, a handler that blocked without suspending included. A cancellation of the caller, such as the
 * run timeout, the caller's own cancellation or a lost lease, is never turned into the timeout, and neither is a
 * timeout the handler ran into itself; it takes nothing from what the attempt returned within the limit.
 */
internal suspend fun <T : Any> withinAttemptLimit(limit: Duration?, toolName: String, attempt: suspend () -> T): T {
    if (limit == null) return attempt()
    val caller = currentCoroutineContext()
    val started = (caller[ToolAttemptClock]?.source ?: TimeSource.Monotonic).markNow()
    val cut = AtomicBoolean(false)
    fun over(): Boolean = cut.get() || started.elapsedNow() >= limit
    var result: T? = null
    val returned = try {
        withTimeoutOrNull(limit) {
            try {
                attempt().also { result = it }
            } finally {
                if (!isActive && caller.isActive) cut.set(true)
            }
        }
    } catch (e: Throwable) {
        if (isFatal(e)) throw e
        if (e is CancellationException && !caller.isActive) result?.takeUnless { over() }?.let { return it }
        caller.ensureActive()
        if (!over()) throw e
        throw ToolTimeoutException(toolName, limit).apply { addSuppressed(e) }
    }
    if (returned != null && !over()) return returned
    caller.ensureActive()
    throw ToolTimeoutException(toolName, limit)
}

/** KAIT-E123 for the write [request], ended by [cause] or by what [watch] saw of the writes its handler ran. */
private fun unknownWrite(request: ToolCallRequest, watch: EffectWatch?, cause: Throwable?): UnknownToolOutcomeException {
    val unknown = watch?.unknownWrite
    val landed = watch?.landedWrite
    val inside = when {
        unknown != null -> "the outcome of ${unknown.what.lowercase()} '${unknown.name}', which its handler ran, is unknown for intent '${unknown.intentId}'"
        landed != null -> "it failed after tool '$landed', which its handler ran, had completed"
        else -> return UnknownToolOutcomeException(request.name, request.idempotencyKey, cause = cause)
    }
    return UnknownToolOutcomeException(
        request.name,
        request.idempotencyKey,
        "Tool '${request.name}' outcome is unknown for intent '${request.idempotencyKey}': $inside. Do not retry under a " +
            "new identity; query or reconcile intent '${request.idempotencyKey}' first.",
        cause,
    )
}

private fun timedOutWrite(request: ToolCallRequest, timeout: ToolTimeoutException): UnknownToolOutcomeException {
    val own = request.tool.timeout != null
    return UnknownToolOutcomeException(
        request.name,
        request.idempotencyKey,
        "Tool '${request.name}' ran past its ${if (own) "timeout" else "toolCallTimeout"} of ${timeout.timeout}, so its outcome is unknown for " +
            "intent '${request.idempotencyKey}': it may still land. Do not retry under a new identity; query or " +
            "reconcile intent '${request.idempotencyKey}' first. To have Kait retry a timed-out write, declare an " +
            "idempotencyKey and ToolRetryPolicy.Transient on the tool, or raise " +
            "${if (own) "the tool's timeout" else "toolCallTimeout"}.",
        timeout,
    )
}

/**
 * Runs [handler], the handler of a call this process started under [lease], until the lease ends: a handler that
 * suspends is cancelled then, retries included. From the lease end on another process may report the call unknown,
 * so whatever a handler still running then returns or throws, a handler that swallowed its cancellation or blocked
 * without suspending included, the call's outcome is unknown. Without a lease it runs unbounded.
 */
internal suspend fun <T : Any> withinLease(lease: LeaseDeadline?, request: ToolCallRequest, handler: suspend () -> T): T {
    if (lease == null) return handler()
    val caller = currentCoroutineContext()
    val cut = AtomicBoolean(false)
    fun ended(): Boolean = cut.get() || lease.ends.hasPassedNow()
    var result: T? = null
    val returned = try {
        withTimeoutOrNull(lease.left) {
            try {
                handler().also { result = it }
            } finally {
                if (!isActive && caller.isActive) cut.set(true)
            }
        }
    } catch (e: Throwable) {
        // A cancellation that arrives once the handler returned takes nothing from what it returned.
        if (e is CancellationException && !caller.isActive) result?.takeUnless { ended() }?.let { return it }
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
