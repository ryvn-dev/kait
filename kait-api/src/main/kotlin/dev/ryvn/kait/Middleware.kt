@file:OptIn(ExperimentalKaitApi::class)

package dev.ryvn.kait

import kotlinx.coroutines.currentCoroutineContext
import kotlin.coroutines.AbstractCoroutineContextElement
import kotlin.coroutines.CoroutineContext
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

/** Experimental: what refused a tool call before its handler ran, as [AgentMiddleware.onToolRefused] is told. */
@ExperimentalKaitApi
public enum class ToolRefusedBy {
    /** The tool's `allow` check or a `restrictTools` rule denied the call, or threw. */
    Check,
    /** A person rejected the call, or its approval expired or no longer permits it. */
    Approval,
    /** The call was over a `limitTotal` of its tool or a `toolCallLimitMiddleware`. */
    Limit,
}

/** Hooks run before* in registration order, after* in reverse, wrap* outermost-first. */
public interface AgentMiddleware<C> {
    /**
     * Name in the agent manifest and diagnostics; defaults to the class simple name, or `custom` for an anonymous
     * object. A `middleware { }` hook is named after the hook, such as `beforeModel`. The manifest numbers repeated
     * names: the second `beforeModel` is `beforeModel#2`.
     */
    public val middlewareName: String get() = this::class.simpleName ?: "custom"

    /**
     * Experimental: false when this middleware does not override [afterAgent]; true by default, because Kait cannot see
     * that by itself. A turn that saved its conversation and stopped before it was recorded as finished is finished by a
     * `resume` when no middleware has an afterAgent hook. With one, the hook may have run, and `resume` throws KAIT-E106.
     */
    @ExperimentalKaitApi
    public val runsAfterAgent: Boolean get() = true

    /** Tools this middleware contributes; empty by default. */
    public val tools: List<Tool> get() = emptyList()

    /**
     * Called when a tool call is denied at the gate, or when a turn does not send a write because an earlier request for it is
     * not settled; the tool never ran. Default does nothing.
     */
    public suspend fun onToolRejected(
        request: ToolCallRequest,
        error: KaitException,
        context: C,
    ) {
    }

    /**
     * Experimental: called once for each tool call that ended without its handler because [by] refused it, before the model
     * reads why. A resume that reads the refusal back from the store does not call it again. Default does nothing.
     *
     * [onToolRejected] is not called for [ToolRefusedBy.Approval] and [ToolRefusedBy.Limit]. Not told here are calls that
     * ended before a check refused them, as an unknown tool, arguments or a key that cannot be used, or a tool the request
     * did not offer; a write held back because an earlier request for it is not settled; and a call that a middleware
     * refused by itself.
     */
    @ExperimentalKaitApi
    public suspend fun onToolRefused(request: ToolCallRequest, by: ToolRefusedBy, context: C) {
    }

    /** Runs before the loop; returned state replaces the run state. */
    public suspend fun beforeAgent(state: AgentState, context: C): AgentState = state

    /** Runs before each model call; returned state shapes the request. */
    public suspend fun beforeModel(state: AgentState, context: C): AgentState = state

    /**
     * Wraps one logical model call; call [handler] to proceed, more than once to ask again. The returned response's
     * message is what the run uses, but a [FinishReason.Length] or a refusal of the last provider response [handler]
     * returned stands, so a rebuilt response cannot run a truncated tool call or hide a refusal; usage is metered
     * from the provider responses. A response returned without calling [handler] stands as it is.
     */
    public suspend fun wrapModelCall(
        request: ModelRequest,
        context: C,
        handler: suspend (ModelRequest) -> ModelResponse,
    ): ModelResponse = handler(request)

    /**
     * Wraps one gated tool call; calling [handler] more than once fails (KAIT-E120). Returning without calling
     * [handler] short-circuits: the tool does not run and the returned result stands as it is, outcome included. Once
     * [handler] was called, the runtime owns the outcome: the returned text is what the model, the events and the
     * caller see, but an `Unknown` outcome stays `Unknown`, and a write keeps the outcome it ran with (a completed
     * write cannot become `Failed`, nor a failed one `Completed`), its error flag following that outcome. That
     * outcome is what durable steps, approval calls, [AgentEvent.ToolFinished], the unknown-write check and the result
     * an outer middleware's [handler] returns carry. Only a read's error flag and outcome are the middleware's to
     * change. A middleware that throws after a write ran fails the call, and its `ToolFinished` still carries the
     * write's outcome; a write cancelled while it ran is `Unknown`. So is a write still running when the middleware
     * returns or throws, whatever its handler does later, and a handler that has not started by then never starts:
     * return only after [handler] returned. The result answers the wrapped call whatever [ToolResult.toolCallId] the
     * middleware returns.
     */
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

    /**
     * Runs after the run ends, however it ended; replacements apply only on completion. The [RunEnd] overload calls
     * this one by default: override that overload instead to see how the run ended.
     */
    public suspend fun afterAgent(state: AgentState, context: C): AgentState = state

    /**
     * Runs after the run ends with how it ended; state replacements are adopted only when [end] is
     * [RunEnd.Completed]. The runtime calls this overload, and its default calls the two-argument one, so override one
     * of the two, not both.
     */
    public suspend fun afterAgent(
        state: AgentState,
        end: RunEnd,
        context: C,
    ): AgentState = afterAgent(state, context)
}

/** Builder registering middleware and individual hooks. */
@KaitDsl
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
            override val runsAfterAgent: Boolean = false

            override suspend fun beforeAgent(state: AgentState, context: C): AgentState = hook(state)
        }
    }

    /** Runs before the loop with the run context; returned state replaces the run state. */
    public fun beforeAgent(hook: suspend (AgentState, C) -> AgentState) {
        middleware += object : AgentMiddleware<C> {
            override val middlewareName: String = "beforeAgent"
            override val runsAfterAgent: Boolean = false

            override suspend fun beforeAgent(state: AgentState, context: C): AgentState =
                hook(state, context)
        }
    }

    /** Runs before each model call; returned state shapes the request. */
    public fun beforeModel(hook: suspend (AgentState) -> AgentState) {
        middleware += object : AgentMiddleware<C> {
            override val middlewareName: String = "beforeModel"
            override val runsAfterAgent: Boolean = false

            override suspend fun beforeModel(state: AgentState, context: C): AgentState = hook(state)
        }
    }

    /** Runs before each model call with the run context; returned state shapes the request. */
    public fun beforeModel(hook: suspend (AgentState, C) -> AgentState) {
        middleware += object : AgentMiddleware<C> {
            override val middlewareName: String = "beforeModel"
            override val runsAfterAgent: Boolean = false

            override suspend fun beforeModel(state: AgentState, context: C): AgentState =
                hook(state, context)
        }
    }

    /**
     * Wraps one logical model call; call the handler to proceed. A truncation or refusal the provider signalled stands
     * whatever response the hook returns, as [AgentMiddleware.wrapModelCall] says.
     */
    public fun wrapModelCall(
        hook: suspend (ModelRequest, suspend (ModelRequest) -> ModelResponse) -> ModelResponse,
    ) {
        middleware += object : AgentMiddleware<C> {
            override val middlewareName: String = "wrapModelCall"
            override val runsAfterAgent: Boolean = false

            override suspend fun wrapModelCall(
                request: ModelRequest,
                context: C,
                handler: suspend (ModelRequest) -> ModelResponse,
            ): ModelResponse = hook(request, handler)
        }
    }

    /**
     * Wraps one logical model call with the run context; call the handler to proceed. A truncation or refusal the
     * provider signalled stands whatever response the hook returns, as [AgentMiddleware.wrapModelCall] says.
     */
    public fun wrapModelCall(
        hook: suspend (ModelRequest, C, suspend (ModelRequest) -> ModelResponse) -> ModelResponse,
    ) {
        middleware += object : AgentMiddleware<C> {
            override val middlewareName: String = "wrapModelCall"
            override val runsAfterAgent: Boolean = false

            override suspend fun wrapModelCall(
                request: ModelRequest,
                context: C,
                handler: suspend (ModelRequest) -> ModelResponse,
            ): ModelResponse = hook(request, context, handler)
        }
    }

    /**
     * Called when a tool call is denied at the gate, or when a turn does not send a write because an earlier request for it is
     * not settled, before the model sees the rejection; the tool never ran.
     */
    public fun onToolRejected(hook: suspend (ToolCallRequest, KaitException) -> Unit) {
        middleware += object : AgentMiddleware<C> {
            override val middlewareName: String = "onToolRejected"
            override val runsAfterAgent: Boolean = false

            override suspend fun onToolRejected(request: ToolCallRequest, error: KaitException, context: C) {
                hook(request, error)
            }
        }
    }

    /** As the [onToolRejected] without a context, with the run context; the tool never ran. */
    public fun onToolRejected(hook: suspend (ToolCallRequest, KaitException, C) -> Unit) {
        middleware += object : AgentMiddleware<C> {
            override val middlewareName: String = "onToolRejected"
            override val runsAfterAgent: Boolean = false

            override suspend fun onToolRejected(request: ToolCallRequest, error: KaitException, context: C) {
                hook(request, error, context)
            }
        }
    }

    /**
     * Wraps one gated tool call; calling the handler more than once fails. The runtime owns the outcome of a call
     * whose handler was called, as [AgentMiddleware.wrapToolCall] says; the hook may change its text.
     */
    public fun wrapToolCall(
        hook: suspend (ToolCallRequest, suspend (ToolCallRequest) -> ToolResult) -> ToolResult,
    ) {
        middleware += object : AgentMiddleware<C> {
            override val middlewareName: String = "wrapToolCall"
            override val runsAfterAgent: Boolean = false

            override suspend fun wrapToolCall(
                request: ToolCallRequest,
                context: C,
                handler: suspend (ToolCallRequest) -> ToolResult,
            ): ToolResult = hook(request, handler)
        }
    }

    /**
     * Wraps one gated tool call with the run context; calling the handler more than once fails. The runtime owns the
     * outcome of a call whose handler was called, as [AgentMiddleware.wrapToolCall] says; the hook may change its text.
     */
    public fun wrapToolCall(
        hook: suspend (ToolCallRequest, C, suspend (ToolCallRequest) -> ToolResult) -> ToolResult,
    ) {
        middleware += object : AgentMiddleware<C> {
            override val middlewareName: String = "wrapToolCall"
            override val runsAfterAgent: Boolean = false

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
            override val runsAfterAgent: Boolean = false

            override suspend fun afterModel(
                turn: ModelTurn,
                state: AgentState,
                context: C,
            ): AgentState = turn.hook(state)
        }
    }

    /** Runs after each model response with the run context; may rewrite state or reask. */
    public fun afterModel(hook: suspend ModelTurn.(AgentState, C) -> AgentState) {
        middleware += object : AgentMiddleware<C> {
            override val middlewareName: String = "afterModel"
            override val runsAfterAgent: Boolean = false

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

    /** Runs after the run ends with the run context; replacements apply only on completion. */
    public fun afterAgent(hook: suspend (AgentState, C) -> AgentState) {
        middleware += object : AgentMiddleware<C> {
            override val middlewareName: String = "afterAgent"

            override suspend fun afterAgent(state: AgentState, context: C): AgentState =
                hook(state, context)
        }
    }


    /** Runs after the run ends with how it ended and the run context; replacements apply only on completion. */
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

/** Per-run scope installed by the runtime; read it in middleware and tools via `currentCoroutineContext()[KaitRun]`. */
@SubclassOptInRequired(ExperimentalKaitApi::class)
public abstract class KaitRun(
    /** Id of this run, the same as [AgentResult.runId]. */
    public val runId: String,
) : AbstractCoroutineContextElement(KaitRun) {
    /**
     * Experimental: per-run attribute bag for middleware state. Kait's own middleware keep their entries under keys
     * that end in a random UUID, so they never read or replace an entry another middleware put.
     */
    @ExperimentalKaitApi
    public val attributes: ConcurrentHashMap<String, Any> = ConcurrentHashMap()
    private val counters = ConcurrentHashMap<String, AtomicInteger>()

    /**
     * Experimental: calls [ModelRequest.model] as part of this run, so usage, withBudget, provider attempts,
     * modelCallTimeout and retries count. It skips every wrapModelCall middleware the agent has (listenerMiddleware,
     * outputGuardrailMiddleware and budgetMiddleware's pre-call check included); only the built-in retry wraps it.
     */
    @ExperimentalKaitApi
    public abstract suspend fun callModel(request: ModelRequest): ModelResponse

    /** Provider attempts spent so far in this run, retries and [callModel] calls included. */
    public abstract fun providerAttemptCount(): Int

    /** Experimental: returns the named per-run counter, creating it at zero when absent. */
    @ExperimentalKaitApi
    public fun counter(name: String): AtomicInteger =
        counters.computeIfAbsent(name) { AtomicInteger(0) }

    /** Coroutine-context key for this element. */
    public companion object Key : CoroutineContext.Key<KaitRun>
}

/** Handle for rejecting the current answer from afterModel. */
@KaitDsl
@SubclassOptInRequired(ExperimentalKaitApi::class)
public interface ModelTurn {
    /** Experimental: rejects this answer with [feedback] and asks the model again. */
    @ExperimentalKaitApi
    public fun reask(feedback: String): Nothing
}
