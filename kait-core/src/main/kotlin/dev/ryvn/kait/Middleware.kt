package dev.ryvn.kait

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import java.util.concurrent.atomic.AtomicBoolean
import kotlin.coroutines.AbstractCoroutineContextElement
import kotlin.coroutines.CoroutineContext
import kotlin.math.min
import kotlin.random.Random
import kotlin.time.Duration
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.Duration.Companion.seconds
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicInteger

public sealed interface RunEnd {
    public data class Completed(public val result: AgentResult) : RunEnd
    public data class Failed(public val error: Throwable) : RunEnd
    public data object Cancelled : RunEnd
}

/** Hooks run before* in registration order, after* in reverse, wrap* outermost-first. */
public interface AgentMiddleware<C> {
    public val middlewareName: String get() = this::class.simpleName ?: "custom"

    public val tools: List<Tool> get() = emptyList()

    public suspend fun onToolRejected(
        request: ToolCallRequest,
        error: KaitException,
        context: C,
    ) {
    }

    public suspend fun beforeAgent(state: AgentState, context: C): AgentState = state

    public suspend fun beforeModel(state: AgentState, context: C): AgentState = state

    public suspend fun wrapModelCall(
        request: ModelRequest,
        context: C,
        handler: suspend (ModelRequest) -> ModelResponse,
    ): ModelResponse = handler(request)

    public suspend fun wrapToolCall(
        request: ToolCallRequest,
        context: C,
        handler: suspend (ToolCallRequest) -> ToolResult,
    ): ToolResult = handler(request)

    public suspend fun afterModel(
        turn: ModelTurn,
        state: AgentState,
        context: C,
    ): AgentState = state

    public suspend fun afterAgent(state: AgentState, context: C): AgentState = state

    /** State replacements are adopted only when [end] is [RunEnd.Completed]. */
    public suspend fun afterAgent(
        state: AgentState,
        end: RunEnd,
        context: C,
    ): AgentState = afterAgent(state, context)
}

@KaitDsl
public class MiddlewareBuilder<C> internal constructor() {
    internal val middleware: MutableList<AgentMiddleware<C>> = mutableListOf()

    public fun use(middleware: AgentMiddleware<C>) {
        this.middleware += middleware
    }

    public fun beforeAgent(hook: suspend (AgentState) -> AgentState) {
        middleware += object : AgentMiddleware<C> {
            override val middlewareName: String = "beforeAgent"

            override suspend fun beforeAgent(state: AgentState, context: C): AgentState = hook(state)
        }
    }

    public fun beforeAgent(hook: suspend (AgentState, C) -> AgentState) {
        middleware += object : AgentMiddleware<C> {
            override val middlewareName: String = "beforeAgent"

            override suspend fun beforeAgent(state: AgentState, context: C): AgentState =
                hook(state, context)
        }
    }

    public fun beforeModel(hook: suspend (AgentState) -> AgentState) {
        middleware += object : AgentMiddleware<C> {
            override val middlewareName: String = "beforeModel"

            override suspend fun beforeModel(state: AgentState, context: C): AgentState = hook(state)
        }
    }

    public fun beforeModel(hook: suspend (AgentState, C) -> AgentState) {
        middleware += object : AgentMiddleware<C> {
            override val middlewareName: String = "beforeModel"

            override suspend fun beforeModel(state: AgentState, context: C): AgentState =
                hook(state, context)
        }
    }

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

    public fun afterAgent(hook: suspend (AgentState) -> AgentState) {
        middleware += object : AgentMiddleware<C> {
            override val middlewareName: String = "afterAgent"

            override suspend fun afterAgent(state: AgentState, context: C): AgentState = hook(state)
        }
    }

    public fun afterAgent(hook: suspend (AgentState, C) -> AgentState) {
        middleware += object : AgentMiddleware<C> {
            override val middlewareName: String = "afterAgent"

            override suspend fun afterAgent(state: AgentState, context: C): AgentState =
                hook(state, context)
        }
    }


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

public class RetryMiddleware<C>(
    public val maxRetries: Int = 3,
    public val initialBackoff: Duration = 200.milliseconds,
    public val maxBackoff: Duration = 5.seconds,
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

public fun <C> retryMiddleware(
    maxRetries: Int = 3,
    initialBackoff: Duration = 200.milliseconds,
    maxBackoff: Duration = 5.seconds,
    maxRetryAfter: Duration = 60.seconds,
): AgentMiddleware<C> =
    RetryMiddleware(maxRetries, initialBackoff, maxBackoff, maxRetryAfter)

public fun <C> modelCallLimitMiddleware(limit: Int): AgentMiddleware<C> =
    ModelCallLimitMiddleware(limit)

public fun <C> toolCallLimitMiddleware(limit: Int): AgentMiddleware<C> =
    ToolCallLimitMiddleware(limit)

/** Limits logical model calls per run; safe to share across runs. */
public class ModelCallLimitMiddleware<C>(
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

/** Per-run scope installed by the agent; read it in middleware and tools via `currentCoroutineContext()[KaitRun]`. */
public class KaitRun internal constructor(
    public val id: String,
) : AbstractCoroutineContextElement(KaitRun) {
    @ExperimentalKaitApi
    public val attributes: ConcurrentHashMap<String, Any> = ConcurrentHashMap()
    internal val providerAttempts = AtomicInteger(0)
    private val counters = ConcurrentHashMap<String, AtomicInteger>()

    public fun providerAttemptCount(): Int = providerAttempts.get()

    public fun counter(name: String): AtomicInteger =
        counters.computeIfAbsent(name) { AtomicInteger(0) }

    public companion object Key : CoroutineContext.Key<KaitRun>
}

internal class StreamEmission :
    AbstractCoroutineContextElement(StreamEmission) {
    val emitted = AtomicBoolean(false)

    public companion object Key : CoroutineContext.Key<StreamEmission>
}

@KaitDsl
public class ModelTurn internal constructor() {
    internal var feedback: String? = null
    internal var misuse: String? = null
    internal var closed: Boolean = false

    @ExperimentalKaitApi
    public fun reask(feedback: String): Nothing {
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
