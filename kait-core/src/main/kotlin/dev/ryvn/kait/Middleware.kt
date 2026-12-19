package dev.ryvn.kait

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicReference
import kotlin.coroutines.AbstractCoroutineContextElement
import kotlin.coroutines.CoroutineContext
import kotlin.math.min
import kotlin.random.Random
import kotlin.time.Duration
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.Duration.Companion.seconds
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicInteger

/** How a run ended, reported to afterAgent hooks. */
public sealed interface RunEnd {
    /** Run completed successfully, or the successful run end. */
    public data class Completed(public val result: AgentResult) : RunEnd
    /** Run failed with [error]. */
    public data class Failed(public val error: Throwable) : RunEnd
    /** Run was cancelled by the caller. */
    public data object Cancelled : RunEnd
}

/** Hooks run before* in registration order, after* in reverse, wrap* outermost-first. */
public interface AgentMiddleware<C> {
    /** Name used in diagnostics; defaults to the class simple name. */
    public val middlewareName: String get() = this::class.simpleName ?: "custom"

    /** Tools this middleware contributes; empty by default. */
    public val tools: List<Tool> get() = emptyList()

    /** Called when a tool call is denied at the gate; default does nothing. */
    public suspend fun onToolRejected(
        request: ToolCallRequest,
        error: KaitException,
        context: C,
    ) {
    }

    /** Runs before the loop; returned state replaces the run state. */
    public suspend fun beforeAgent(state: AgentState, context: C): AgentState = state

    /** Runs before each model call; returned state shapes the request. */
    public suspend fun beforeModel(state: AgentState, context: C): AgentState = state

    /** Wraps one logical model call; call [handler] to proceed. */
    public suspend fun wrapModelCall(
        request: ModelRequest,
        context: C,
        handler: suspend (ModelRequest) -> ModelResponse,
    ): ModelResponse = handler(request)

    /** Wraps one gated tool call; calling [handler] more than once fails. */
    public suspend fun wrapToolCall(
        request: ToolCallRequest,
        context: C,
        handler: suspend (ToolCallRequest) -> ToolResult,
    ): ToolResult = handler(request)

    /** Runs after each model response; may rewrite state or reask. */
    public suspend fun afterModel(
        turn: ModelTurn,
        state: AgentState,
        context: C,
    ): AgentState = state

    /** Runs after the run ends; replacements apply only on completion. */
    public suspend fun afterAgent(state: AgentState, context: C): AgentState = state

    /** State replacements are adopted only when [end] is [RunEnd.Completed]. */
    public suspend fun afterAgent(
        state: AgentState,
        end: RunEnd,
        context: C,
    ): AgentState = afterAgent(state, context)
}

@KaitDsl
/** Builder registering middleware and individual hooks. */
public class MiddlewareBuilder<C> internal constructor() {
    internal val middleware: MutableList<AgentMiddleware<C>> = mutableListOf()

    /** Registers [middleware]; before hooks run in registration order, after in reverse. */
    public fun use(middleware: AgentMiddleware<C>) {
        this.middleware += middleware
    }

    /** Runs before the loop; returned state replaces the run state. */
    public fun beforeAgent(hook: suspend (AgentState) -> AgentState) {
        middleware += object : AgentMiddleware<C> {
            override val middlewareName: String = "beforeAgent"

            override suspend fun beforeAgent(state: AgentState, context: C): AgentState = hook(state)
        }
    }

    /** Runs before the loop; returned state replaces the run state. */
    public fun beforeAgent(hook: suspend (AgentState, C) -> AgentState) {
        middleware += object : AgentMiddleware<C> {
            override val middlewareName: String = "beforeAgent"

            override suspend fun beforeAgent(state: AgentState, context: C): AgentState =
                hook(state, context)
        }
    }

    /** Runs before each model call; returned state shapes the request. */
    public fun beforeModel(hook: suspend (AgentState) -> AgentState) {
        middleware += object : AgentMiddleware<C> {
            override val middlewareName: String = "beforeModel"

            override suspend fun beforeModel(state: AgentState, context: C): AgentState = hook(state)
        }
    }

    /** Runs before each model call; returned state shapes the request. */
    public fun beforeModel(hook: suspend (AgentState, C) -> AgentState) {
        middleware += object : AgentMiddleware<C> {
            override val middlewareName: String = "beforeModel"

            override suspend fun beforeModel(state: AgentState, context: C): AgentState =
                hook(state, context)
        }
    }

    /** Wraps one logical model call; call [handler] to proceed. */
    public fun wrapModelCall(
        hook: suspend (ModelRequest, suspend (ModelRequest) -> ModelResponse) -> ModelResponse,
    ) {
        middleware += object : AgentMiddleware<C> {
            override val middlewareName: String = "wrapModelCall"

            override suspend fun wrapModelCall(
                request: ModelRequest,
                context: C,
                handler: suspend (ModelRequest) -> ModelResponse,
            ): ModelResponse = hook(request, handler)
        }
    }

    /** Wraps one logical model call; call [handler] to proceed. */
    public fun wrapModelCall(
        hook: suspend (ModelRequest, C, suspend (ModelRequest) -> ModelResponse) -> ModelResponse,
    ) {
        middleware += object : AgentMiddleware<C> {
            override val middlewareName: String = "wrapModelCall"

            override suspend fun wrapModelCall(
                request: ModelRequest,
                context: C,
                handler: suspend (ModelRequest) -> ModelResponse,
            ): ModelResponse = hook(request, context, handler)
        }
    }

    /** Wraps one gated tool call; calling [handler] more than once fails. */
    public fun wrapToolCall(
        hook: suspend (ToolCallRequest, suspend (ToolCallRequest) -> ToolResult) -> ToolResult,
    ) {
        middleware += object : AgentMiddleware<C> {
            override val middlewareName: String = "wrapToolCall"

            override suspend fun wrapToolCall(
                request: ToolCallRequest,
                context: C,
                handler: suspend (ToolCallRequest) -> ToolResult,
            ): ToolResult = hook(request, handler)
        }
    }

    /** Wraps one gated tool call; calling [handler] more than once fails. */
    public fun wrapToolCall(
        hook: suspend (ToolCallRequest, C, suspend (ToolCallRequest) -> ToolResult) -> ToolResult,
    ) {
        middleware += object : AgentMiddleware<C> {
            override val middlewareName: String = "wrapToolCall"

            override suspend fun wrapToolCall(
                request: ToolCallRequest,
                context: C,
                handler: suspend (ToolCallRequest) -> ToolResult,
            ): ToolResult = hook(request, context, handler)
        }
    }

    /** Runs after each model response; may rewrite state or reask. */
    public fun afterModel(hook: suspend ModelTurn.(AgentState) -> AgentState) {
        middleware += object : AgentMiddleware<C> {
            override val middlewareName: String = "afterModel"

            override suspend fun afterModel(
                turn: ModelTurn,
                state: AgentState,
                context: C,
            ): AgentState = turn.hook(state)
        }
    }

    /** Runs after each model response; may rewrite state or reask. */
    public fun afterModel(hook: suspend ModelTurn.(AgentState, C) -> AgentState) {
        middleware += object : AgentMiddleware<C> {
            override val middlewareName: String = "afterModel"

            override suspend fun afterModel(
                turn: ModelTurn,
                state: AgentState,
                context: C,
            ): AgentState = turn.hook(state, context)
        }
    }

    /** Runs after the run ends; replacements apply only on completion. */
    public fun afterAgent(hook: suspend (AgentState) -> AgentState) {
        middleware += object : AgentMiddleware<C> {
            override val middlewareName: String = "afterAgent"

            override suspend fun afterAgent(state: AgentState, context: C): AgentState = hook(state)
        }
    }

    /** Runs after the run ends; replacements apply only on completion. */
    public fun afterAgent(hook: suspend (AgentState, C) -> AgentState) {
        middleware += object : AgentMiddleware<C> {
            override val middlewareName: String = "afterAgent"

            override suspend fun afterAgent(state: AgentState, context: C): AgentState =
                hook(state, context)
        }
    }


    /** Runs after the run ends; replacements apply only on completion. */
    public fun afterAgent(hook: suspend (AgentState, RunEnd, C) -> AgentState) {
        middleware += object : AgentMiddleware<C> {
            override val middlewareName: String = "afterAgent"

            override suspend fun afterAgent(
                state: AgentState,
                end: RunEnd,
                context: C,
            ): AgentState = hook(state, end, context)
        }
    }
}

/** Retries retryable provider failures with jittered backoff. */
public class RetryMiddleware<C>(
    /** Maximum retries after the first attempt; default 3. */
    public val maxRetries: Int = 3,
    /** First retry delay before jitter; default 200 milliseconds. */
    public val initialBackoff: Duration = 200.milliseconds,
    /** Cap on retry delay; default 5 seconds. */
    public val maxBackoff: Duration = 5.seconds,
    /** Cap honoured for provider retry-after hints; default 60 seconds. */
    public val maxRetryAfter: Duration = 60.seconds,
) : AgentMiddleware<C> {
    init {
        require(maxRetries >= 0) { "maxRetries must not be negative." }
        require(maxRetryAfter >= Duration.ZERO) { "maxRetryAfter must not be negative." }
    }

    override suspend fun wrapModelCall(
        request: ModelRequest,
        context: C,
        handler: suspend (ModelRequest) -> ModelResponse,
    ): ModelResponse {
        var lastError: Exception? = null
        repeat(maxRetries + 1) { attempt ->
            try {
                return handler(request)
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                val emitted = currentCoroutineContext()[StreamEmission]?.emitted?.get() == true
                if (emitted || !isRetryable(e) || attempt == maxRetries) throw e
                lastError = e
                delay(backoff(e, attempt))
            }
        }
        throw lastError!!
    }

    private fun isRetryable(e: Exception): Boolean = when (e) {
        is KaitTimeoutException -> e.perModelCall
        is RateLimitException -> true
        is ProviderException -> e.statusCode == null || e.statusCode >= 500
        else -> false
    }

    private fun backoff(e: Exception, attempt: Int): Duration {
        if (e is RateLimitException && e.retryAfter > Duration.ZERO) {
            return minOf(e.retryAfter, maxRetryAfter)
        }
        val exponential = initialBackoff.inWholeMilliseconds shl min(attempt, 10)
        val capped = min(exponential, maxBackoff.inWholeMilliseconds)
        return (capped / 2 + Random.nextLong(capped / 2 + 1)).milliseconds
    }
}

/** Creates retry middleware with the given bounds. */
public fun <C> retryMiddleware(
    maxRetries: Int = 3,
    initialBackoff: Duration = 200.milliseconds,
    maxBackoff: Duration = 5.seconds,
    maxRetryAfter: Duration = 60.seconds,
): AgentMiddleware<C> =
    RetryMiddleware(maxRetries, initialBackoff, maxBackoff, maxRetryAfter)

/** Fails the run after [limit] logical model calls. */
public fun <C> modelCallLimitMiddleware(limit: Int): AgentMiddleware<C> =
    ModelCallLimitMiddleware(limit)

/** Fails the run after [limit] tool calls. */
public fun <C> toolCallLimitMiddleware(limit: Int): AgentMiddleware<C> =
    ToolCallLimitMiddleware(limit)

/** Limits logical model calls per run; safe to share across runs. */
public class ModelCallLimitMiddleware<C>(
    /** Maximum calls allowed per run. */
    public val limit: Int,
) : AgentMiddleware<C> {
    private val counterName = "modelCalls:" + System.identityHashCode(this)
    private val unscopedCount = AtomicInteger(0)

    init {
        require(limit > 0) { "limit must be positive." }
    }

    override suspend fun wrapModelCall(
        request: ModelRequest,
        context: C,
        handler: suspend (ModelRequest) -> ModelResponse,
    ): ModelResponse {
        val run = currentCoroutineContext()[KaitRun]
        val count = run?.counter(counterName) ?: unscopedCount
        if (count.incrementAndGet() > limit) {
            throw LimitExceededException(
                "Model call limit of $limit reached for this run. " +
                    "Raise modelCallLimitMiddleware(limit) or simplify the task.",
            )
        }
        return handler(request)
    }
}

/** Limits tool calls per run; one instance is safe to share across concurrent runs. */
public class ToolCallLimitMiddleware<C>(
    /** Maximum calls allowed per run. */
    public val limit: Int,
) : AgentMiddleware<C> {
    private val counterName = "toolCalls:" + System.identityHashCode(this)
    private val unscopedCount = AtomicInteger(0)

    init {
        require(limit > 0) { "limit must be positive." }
    }

    override suspend fun wrapToolCall(
        request: ToolCallRequest,
        context: C,
        handler: suspend (ToolCallRequest) -> ToolResult,
    ): ToolResult {
        val run = currentCoroutineContext()[KaitRun]
        val count = run?.counter(counterName) ?: unscopedCount
        if (count.incrementAndGet() > limit) {
            throw LimitExceededException(
                "Tool call limit of $limit reached for this run. " +
                    "Raise toolCallLimitMiddleware(limit) or simplify the task.",
            )
        }
        return handler(request)
    }
}

/** Per-run scope installed by the runtime; read it in middleware and tools via `currentCoroutineContext()[KaitRun]`. */
@SubclassOptInRequired(ExperimentalKaitApi::class)
public abstract class KaitRun(
    /** Unique id of this call, tool event, or run. */
    public val id: String,
) : AbstractCoroutineContextElement(KaitRun) {
    @ExperimentalKaitApi
    /** Experimental: per-run attribute bag for middleware state. */
    public val attributes: ConcurrentHashMap<String, Any> = ConcurrentHashMap()
    private val counters = ConcurrentHashMap<String, AtomicInteger>()

    @ExperimentalKaitApi
    /** Experimental: calls [ModelRequest.model] as part of this run, so usage, budget, provider attempts, modelCallTimeout and retries count; wrapModelCall middleware does not run. */
    public abstract suspend fun callModel(request: ModelRequest): ModelResponse

    /** Provider attempts spent so far in this run. */
    public abstract fun providerAttemptCount(): Int

    /** Returns the named per-run counter, creating it at zero when absent. */
    public fun counter(name: String): AtomicInteger =
        counters.computeIfAbsent(name) { AtomicInteger(0) }

    /** Coroutine-context key for this element. */
    public companion object Key : CoroutineContext.Key<KaitRun>
}

@OptIn(ExperimentalKaitApi::class)
internal class LoopRun(
    id: String,
    private val modelCalls: RunModelCalls? = null,
    val providerAttempts: AtomicInteger = AtomicInteger(0),
) : KaitRun(id) {
    @ExperimentalKaitApi
    override suspend fun callModel(request: ModelRequest): ModelResponse =
        (modelCalls ?: throw RunModelCalls.outsideRun(id)).call(request, id)

    override fun providerAttemptCount(): Int = providerAttempts.get()
}

internal class RunModelCalls(
    private val metered: suspend (ModelRequest) -> Pair<ModelResponse, Usage>,
) {
    private val pending = AtomicReference(Usage())

    @Volatile
    private var open = true

    suspend fun call(request: ModelRequest, runId: String): ModelResponse {
        if (!open) throw outsideRun(runId)
        val (response, usage) = metered(request)
        pending.updateAndGet { it + usage }
        return response
    }

    fun drain(): Usage = pending.getAndSet(Usage())

    fun close() {
        open = false
    }

    companion object {
        fun outsideRun(runId: String): KaitConfigurationException = KaitConfigurationException(
            "KAIT-E125",
            "KaitRun.callModel was called outside run '$runId', after the run ended, so " +
                "its usage, budget, and provider attempts could not be counted and the " +
                "model was not called. Call it while the run is active: from a hook, " +
                "wrapModelCall, wrapToolCall, or a tool, not from a coroutine that " +
                "outlives the run.",
        )
    }
}

internal class StreamEmission :
    AbstractCoroutineContextElement(StreamEmission) {
    val emitted = AtomicBoolean(false)

    /** Coroutine-context key for this element. */
    public companion object Key : CoroutineContext.Key<StreamEmission>
}

@KaitDsl
/** Handle for rejecting the current answer from afterModel. */
@SubclassOptInRequired(ExperimentalKaitApi::class)
public interface ModelTurn {
    @ExperimentalKaitApi
    /** Experimental: rejects this answer with [feedback] and asks the model again. */
    public fun reask(feedback: String): Nothing
}

@OptIn(ExperimentalKaitApi::class)
internal class LoopTurn : ModelTurn {
    var feedback: String? = null
    var misuse: String? = null
    var closed: Boolean = false

    @ExperimentalKaitApi
    override fun reask(feedback: String): Nothing {
        if (closed) {
            throw KaitConfigurationException(
                "KAIT-E122",
                "reask(feedback) was called after its afterModel hook returned. " +
                    "Call reask(feedback) inside afterModel, while judging the answer.",
            )
        }
        if (feedback.isBlank()) {
            misuse = "reask(feedback) needs the reason the answer was rejected. " +
                "Pass non-blank feedback, for example reask(\"Answer in one sentence.\")."
        } else {
            this.feedback = feedback
        }
        throw Reasked()
    }
}

internal class Reasked : RuntimeException(null, null, false, false)
