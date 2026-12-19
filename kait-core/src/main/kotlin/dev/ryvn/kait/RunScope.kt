package dev.ryvn.kait

import kotlinx.coroutines.TimeoutCancellationException
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.isActive
import kotlinx.coroutines.withTimeout
import kotlinx.serialization.KSerializer
import kotlinx.serialization.serializer
import kotlin.time.Duration

/**
 * Experimental run scope: plain Kotlin strategies use managed model/tool
 * operations without entering the ReAct loop. Agent-level before/after hooks
 * do not run; wrapModelCall/wrapToolCall, gate, budget, timeout, retries,
 * provider-attempt limits, and usage accounting do.
 */
@ExperimentalKaitApi
public abstract class KaitRunScope<C> {
    /** Identity of this run scope. */
    public abstract val runId: String

    /** Model operations; [ModelPort.guarantees] says what the runtime enforces. */
    public abstract val model: ModelPort

    /** Tool operations; [ToolPort.guarantees] says what the runtime enforces. */
    public abstract val tools: ToolPort

    /** Usage recorded by managed model calls in this scope so far. */
    public abstract fun usage(): Usage

    /** Child scope: new run id, same managed operations and usage meter. */
    @ExperimentalKaitApi
    public abstract suspend fun <T> child(block: suspend KaitRunScope<C>.() -> T): T

    /**
     * Experimental durable step: records intent in the execution store before
     * running [block], then its confirmed result or failure. A completed step
     * returns the stored result without running [block] again; a failed step
     * rethrows [DurableStepFailedException]; a step left started has an unknown
     * outcome and throws [ExecutionConflictException] instead of running again.
     * Cancellation mid-block leaves the step started. Requires a scope opened
     * with an execution store and a stable run id.
     */
    @ExperimentalKaitApi
    public abstract suspend fun <T> durableStep(
        id: String,
        version: Int,
        serializer: KSerializer<T>,
        block: suspend KaitRunScope<C>.() -> T,
    ): T

    /** Experimental durable step with the serializer for [T] inferred; see the serializer overload. */
    @ExperimentalKaitApi
    public suspend inline fun <reified T> durableStep(
        id: String,
        version: Int,
        noinline block: suspend KaitRunScope<C>.() -> T,
    ): T = durableStep(id, version, serializer<T>(), block)

    /** Bounds [block] by [timeout]; expiry throws [KaitTimeoutException]. */
    @ExperimentalKaitApi
    public suspend fun <T> withDeadline(
        timeout: Duration,
        block: suspend KaitRunScope<C>.() -> T,
    ): T = try {
        withTimeout(timeout) { block() }
    } catch (e: TimeoutCancellationException) {
        if (!currentCoroutineContext().isActive) throw e
        throw KaitTimeoutException(timeout)
    }
}
