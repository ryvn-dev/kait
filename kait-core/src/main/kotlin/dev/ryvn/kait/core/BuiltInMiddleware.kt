package dev.ryvn.kait.core

import dev.ryvn.kait.AgentMiddleware
import dev.ryvn.kait.ExperimentalKaitApi
import dev.ryvn.kait.FailureRules
import dev.ryvn.kait.KaitConfigurationException
import dev.ryvn.kait.KaitRun
import dev.ryvn.kait.KaitTimeoutException
import dev.ryvn.kait.LimitExceededException
import dev.ryvn.kait.ModelRequest
import dev.ryvn.kait.ModelResponse
import dev.ryvn.kait.ProviderException
import dev.ryvn.kait.RateLimitException
import dev.ryvn.kait.ToolCallRequest
import dev.ryvn.kait.ToolResult
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.delay
import kotlinx.coroutines.currentCoroutineContext
import kotlin.time.Duration
import kotlin.time.Duration.Companion.seconds
import java.util.concurrent.atomic.AtomicBoolean
import kotlin.coroutines.AbstractCoroutineContextElement
import kotlin.coroutines.CoroutineContext
import kotlin.time.Duration.Companion.milliseconds
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicLong

private const val BACKOFF_FIX = "Pass a positive duration such as 200.milliseconds, or maxRetries = 0 to turn retries off."

/** Retries retryable provider failures with jittered exponential backoff, or after the wait the provider asked for. */
public class RetryMiddleware<C>(
    /** Maximum retries after the first attempt; default 3, must not be negative (else KAIT-E214). */
    public val maxRetries: Int = 3,
    /** First retry delay before jitter; default 200 milliseconds, must be positive and finite (else KAIT-E214). */
    public val initialBackoff: Duration = 200.milliseconds,
    /** Cap on retry delay; default 5 seconds, must be finite and at least [initialBackoff] (else KAIT-E214). */
    public val maxBackoff: Duration = 5.seconds,
    /**
     * Longest wait the provider may ask for, which replaces the backoff, zero included; default 60 seconds, must be
     * positive and finite (else KAIT-E214). A failure that asks for more is thrown at once, not retried early.
     */
    public val maxRetryAfter: Duration = 60.seconds,
) : AgentMiddleware<C> {
    init {
        if (maxRetries < 0) {
            invalid("Retry maxRetries must not be negative, but was $maxRetries", "Pass 0 to turn retries off.")
        }
        requirePositive("maxRetryAfter", maxRetryAfter, "Pass a cap such as 60.seconds.")
        requirePositive("initialBackoff", initialBackoff, BACKOFF_FIX)
        requirePositive("maxBackoff", maxBackoff, BACKOFF_FIX)
        if (maxBackoff < initialBackoff) {
            invalid(
                "Retry maxBackoff must be at least initialBackoff, but $maxBackoff is less than $initialBackoff",
                "Raise maxBackoff, or lower initialBackoff.",
            )
        }
    }

    private fun requirePositive(name: String, value: Duration, fix: String) {
        if (value.isPositive() && value.isFinite()) return
        invalid("Retry $name must be positive and finite, but was $value", fix)
    }

    private fun invalid(problem: String, fix: String): Nothing =
        throw KaitConfigurationException("KAIT-E214", "$problem, so the retry middleware was not built. $fix")

    override suspend fun wrapModelCall(
        request: ModelRequest,
        context: C,
        handler: suspend (ModelRequest) -> ModelResponse,
    ): ModelResponse {
        val earlier = mutableListOf<Exception>()
        while (true) {
            try {
                return handler(request)
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                val emitted = currentCoroutineContext()[StreamEmission]?.emitted?.get() == true
                if (emitted || !isRetryable(e)) throw e.after(earlier)
                val attempt = earlier.size + 1
                val runId = currentCoroutineContext()[KaitRun]?.runId
                val trace = currentCoroutineContext()[ModelCallTrace]?.trace
                if (attempt > maxRetries) {
                    if (maxRetries > 0) {
                        logModelRetriesExhausted(runId, e, attempt)
                        trace?.retryAbandoned(e)
                    }
                    throw e.after(earlier)
                }
                val hint = retryHint(e)
                val wait = hint ?: retryDelay(initialBackoff, maxBackoff, attempt)
                if ((hint != null && hint > maxRetryAfter) || outlivesRun(wait)) {
                    logModelRetrySkipped(runId, e, attempt, wait)
                    trace?.retryAbandoned(e)
                    throw e.after(earlier)
                }
                logModelRetry(runId, e, attempt, wait)
                try {
                    trace?.retryScheduled(wait, if (hint != null) "header" else "policy", e)
                } catch (failure: Throwable) {
                    failure.addSuppressed(e)
                    throw failure
                }
                earlier += e
                delay(wait)
            }
        }
    }

    @OptIn(ExperimentalKaitApi::class)
    private fun isRetryable(e: Exception): Boolean =
        !retryVetoed(e) && if (e is KaitTimeoutException) e.perModelCall else FailureRules.transient(e)

    /** The wait the provider asked for, zero included, on a failure [isRetryable] already accepted; null if it named none. */
    @OptIn(ExperimentalKaitApi::class)
    private fun retryHint(e: Exception): Duration? = when (e) {
        is RateLimitException -> e.retryAfter
        is ProviderException -> e.retryAfter
        else -> null
    }?.takeUnless { it.isNegative() }
}

/**
 * Creates retry middleware with the given bounds; a negative count, a wait that is not positive and finite, or a
 * [maxBackoff] under [initialBackoff], fails with KAIT-E214.
 */
public fun <C> retryMiddleware(
    maxRetries: Int = 3,
    initialBackoff: Duration = 200.milliseconds,
    maxBackoff: Duration = 5.seconds,
    maxRetryAfter: Duration = 60.seconds,
): AgentMiddleware<C> =
    RetryMiddleware(maxRetries, initialBackoff, maxBackoff, maxRetryAfter)

/**
 * Fails the run on model call [maxModelCalls] + 1; the count includes the first call, and the built-in retries of one
 * call do not count.
 */
public fun <C> modelCallLimitMiddleware(maxModelCalls: Int): AgentMiddleware<C> =
    ModelCallLimitMiddleware(maxModelCalls)

/** Fails the run on tool call [maxToolCalls] + 1; the count includes the first call, and tool retries of one call do not count. */
public fun <C> toolCallLimitMiddleware(maxToolCalls: Int): AgentMiddleware<C> =
    ToolCallLimitMiddleware(maxToolCalls)

/**
 * Experimental: [toolCallLimitMiddleware] for the calls of [tool] alone; use one for each tool to cap. It counts like the
 * limit over all tools: over a whole turn, pauses and restarts included, a failed call too, and not a call that was refused
 * before the middleware ran or a child agent's own calls. An agent without a tool of that name is not built (KAIT-E216).
 */
@ExperimentalKaitApi
public fun <C> toolCallLimitMiddleware(tool: String, maxToolCalls: Int): AgentMiddleware<C> =
    ToolCallLimitMiddleware(maxToolCalls, tool)

/**
 * Experimental: [toolCallLimitMiddleware] for one [tool], with [because]: why the limit is there. It stands after the numbers in
 * the error of a call over it, as "The limit says: ...", and with the limit in the manifest. A blank one counts as none.
 */
@ExperimentalKaitApi
public fun <C> toolCallLimitMiddleware(tool: String, maxToolCalls: Int, because: String?): AgentMiddleware<C> =
    ToolCallLimitMiddleware(maxToolCalls, tool, statedReason(because))

/** The reason of a limit as its application gave it; a blank one counts as none, as in `limitTotal`. */
internal fun statedReason(because: String?): String? = because?.takeUnless { it.isBlank() }

/** What the error of a limit that has a reason says at its end. */
internal fun reasonText(because: String?): String = because?.let { " The limit says: $it" }.orEmpty()

/** Numbers every limit middleware instance, so each one keeps its own per-run counter. */
private val limitInstances = AtomicLong()

private const val FIND_CAUSE =
    "Find out what the calls asked for: a tool that keeps answering with an error, or a call repeated after a good result, " +
        "needs that fixed."

/** Where the limit that counts in [counter] was reached: the run, the limit's name in the manifest, and what sets it. */
private suspend fun limitPlace(counter: String, middleware: String): String {
    val run = currentCoroutineContext()[KaitRun]
    val name = (run as? LoopRun)?.limitNames?.get(counter)
    return "in run '${run?.runId}' (${if (name == null) "" else "'$name', "}set by $middleware)"
}

/** The current run's counter [name]; outside a run there is nothing to count in, and a shared count would never reset. */
@OptIn(ExperimentalKaitApi::class)
private suspend fun runCounter(name: String, middleware: String): AtomicInteger =
    currentCoroutineContext()[KaitRun]?.counter(name) ?: throw KaitConfigurationException(
        "KAIT-E125",
        "$middleware was called outside a Kait run, so it has no run to count calls in and the call was not made. Pass it " +
            "to an agent in createAgent { middleware { use(...) } }; do not call its hooks yourself.",
    )

/** Limits logical model calls per run; safe to share across runs. */
public class ModelCallLimitMiddleware<C>(
    /** Most model calls allowed per run, the first included; must be positive. */
    public val maxModelCalls: Int,
) : AgentMiddleware<C> {
    /** This instance's per-run counter; a paused turn keeps its count by the limit's name instead. */
    internal val counterName = "kait.modelCallLimit#" + limitInstances.incrementAndGet()

    init {
        require(maxModelCalls > 0) { "maxModelCalls must be positive." }
    }

    override suspend fun wrapModelCall(
        request: ModelRequest,
        context: C,
        handler: suspend (ModelRequest) -> ModelResponse,
    ): ModelResponse {
        if (runCounter(counterName, "modelCallLimitMiddleware").incrementAndGet() > maxModelCalls) {
            throw LimitExceededException(
                "Model call limit of $maxModelCalls reached ${limitPlace(counterName, "modelCallLimitMiddleware")}, so the " +
                    "next call was not made. $FIND_CAUSE Raise maxModelCalls in modelCallLimitMiddleware(maxModelCalls) " +
                    "only when the task needs more calls.",
            )
        }
        return handler(request)
    }
}

/** Limits tool calls per run; one instance is safe to share across concurrent runs. */
public class ToolCallLimitMiddleware<C> internal constructor(
    /** Most tool calls allowed per run, the first included; must be positive. */
    public val maxToolCalls: Int,
    /** The tool whose calls count; null when those of every tool do. */
    internal val tool: String?,
    /** Why the limit is there, or null. */
    internal val because: String? = null,
) : AgentMiddleware<C> {
    public constructor(maxToolCalls: Int) : this(maxToolCalls, null)

    /** This instance's per-run counter; a paused turn keeps its count by the limit's name instead. */
    internal val counterName = "kait.toolCallLimit#" + limitInstances.incrementAndGet()

    init {
        require(maxToolCalls > 0) { "maxToolCalls must be positive." }
    }

    override suspend fun wrapToolCall(
        request: ToolCallRequest,
        context: C,
        handler: suspend (ToolCallRequest) -> ToolResult,
    ): ToolResult {
        if (!counts(request.call.name)) return handler(request)
        val counter = runCounter(counterName, "toolCallLimitMiddleware")
        val run = currentCoroutineContext()[KaitRun] as? LoopRun
        val passed = counterName to request.operationId
        val counted = run?.alreadyCounted?.remove(passed) == true
        if (!counted) run?.passes?.merge(passed, 1, Int::plus)
        if ((if (counted) counter.get() else counter.incrementAndGet()) > maxToolCalls) {
            val place = limitPlace(counterName, "toolCallLimitMiddleware")
            throw LimitExceededException(
                if (tool == null) {
                    "Tool call limit of $maxToolCalls reached $place, so the next call did not run. $FIND_CAUSE " +
                        "Raise maxToolCalls in toolCallLimitMiddleware(maxToolCalls) only when the task needs more calls."
                } else {
                    "Tool call limit of $maxToolCalls for tool '$tool' reached $place, so its next call did not run. $FIND_CAUSE " +
                        "Raise maxToolCalls in toolCallLimitMiddleware(tool, maxToolCalls) only when the task needs more calls."
                } + reasonText(because),
            )
        }
        return handler(request)
    }

    /** Whether a call of tool [name] counts here. */
    internal fun counts(name: String): Boolean = tool == null || tool == name
}

internal class StreamEmission :
    AbstractCoroutineContextElement(StreamEmission) {
    val emitted = AtomicBoolean(false)

    /** Coroutine-context key for this element. */
    public companion object Key : CoroutineContext.Key<StreamEmission>
}
