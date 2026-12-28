@file:OptIn(ExperimentalKaitApi::class)

package dev.ryvn.kait

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.TimeoutCancellationException
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.emitAll
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.isActive
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import java.util.concurrent.atomic.AtomicInteger
import kotlin.coroutines.AbstractCoroutineContextElement
import kotlin.coroutines.CoroutineContext
import kotlin.time.Duration
import kotlin.time.Duration.Companion.seconds

/**
 * Experimental: what a port says it enforces on each call, one flag per check; a plain class. The port's author
 * declares the flags and nothing verifies them: the constructor is public, so any port can claim [Managed]. A host
 * must not treat them as proof; trust them only for ports whose code it knows, such as a run scope's own ports.
 */
@ExperimentalKaitApi
public class ExecutionGuarantees(
    /** Usage counts toward the run's usage and enclosing withBudget scopes. */
    public val metered: Boolean,
    /** Tool ports: [Tool.admit] (decoding, allow check, idempotency key) runs first; model ports ignore it. */
    public val admission: Boolean,
    /** Tool ports: the agent's restrictTools rules run first and fail closed; model ports ignore it. */
    public val restrictions: Boolean,
    /**
     * Middleware runs: wrapToolCall on a tool port; beforeModel, wrapModelCall and afterModel on a model port, with
     * state built from the port request, so `budgetMiddleware` limits, input guardrails and summarization apply.
     */
    public val middleware: Boolean,
    /** Run timeout, modelCallTimeout and maxProviderAttempts apply. */
    public val deadlineBound: Boolean,
    /** Cancelling the caller cancels the call. */
    public val cancellable: Boolean,
) {
    override fun equals(other: Any?): Boolean =
        other is ExecutionGuarantees &&
            metered == other.metered &&
            admission == other.admission &&
            restrictions == other.restrictions &&
            middleware == other.middleware &&
            deadlineBound == other.deadlineBound &&
            cancellable == other.cancellable

    override fun hashCode(): Int =
        listOf(metered, admission, restrictions, middleware, deadlineBound, cancellable).hashCode()

    override fun toString(): String =
        "ExecutionGuarantees(metered=$metered, admission=$admission, restrictions=$restrictions, " +
            "middleware=$middleware, deadlineBound=$deadlineBound, cancellable=$cancellable)"

    /** Built-in guarantee sets. */
    public companion object {
        /** Inside a run: metered, admission, restrictions and wrap middleware on, bounded, and cancellable. */
        public val Managed: ExecutionGuarantees = ExecutionGuarantees(
            metered = true, admission = true, restrictions = true, middleware = true,
            deadlineBound = true, cancellable = true,
        )

        /** Plain Kotlin outside a run: only cancellation. */
        public val Unmanaged: ExecutionGuarantees = ExecutionGuarantees(
            metered = false, admission = false, restrictions = false, middleware = false,
            deadlineBound = false, cancellable = true,
        )
    }
}

/**
 * Experimental: one call through a [ModelPort]; a plain class. It offers no tools and uses the
 * port's temperature until [withTools] and [withTemperature] say otherwise.
 */
@ExperimentalKaitApi
public class ModelPortRequest private constructor(
    /** Conversation sent to the model. */
    public val messages: List<Message>,
    /** Tools offered to the model on this call; empty by default. */
    public val tools: List<ToolSpec>,
    /** Sampling temperature for this call, or null for the port's own. */
    public val temperature: Double?,
) {
    /** Request for [messages] with no tools and the port's temperature. */
    public constructor(messages: List<Message>) : this(messages, tools = emptyList(), temperature = null)

    /** Returns a copy sending [messages]. */
    public fun withMessages(messages: List<Message>): ModelPortRequest = ModelPortRequest(messages, tools, temperature)

    /** Returns a copy offering [tools]. */
    public fun withTools(tools: List<ToolSpec>): ModelPortRequest = ModelPortRequest(messages, tools, temperature)

    /** Returns a copy with [temperature]; null uses the port's own. */
    public fun withTemperature(temperature: Double?): ModelPortRequest = ModelPortRequest(messages, tools, temperature)

    override fun equals(other: Any?): Boolean =
        other is ModelPortRequest &&
            messages == other.messages &&
            tools == other.tools &&
            temperature == other.temperature

    override fun hashCode(): Int = listOf(messages, tools, temperature).hashCode()

    override fun toString(): String = "ModelPortRequest(messages=$messages, tools=$tools, temperature=$temperature)"
}

/** Experimental: model operations a capability calls; [guarantees] says what the runtime enforces. */
@ExperimentalKaitApi
public interface ModelPort {
    /** What this port enforces on each call. */
    public val guarantees: ExecutionGuarantees

    /** One model call offering exactly [ModelPortRequest.tools]. */
    public suspend fun complete(request: ModelPortRequest): ModelResponse

    /**
     * One streamed model call offering exactly [ModelPortRequest.tools], as a cold flow: each collection is a new
     * model call, so collecting twice calls the model twice. Chunks follow [ChatModel.stream]: text arrives as
     * [ModelChunk.textDelta]s and the last chunk that carries tool calls carries all of them. The default calls
     * [complete] once per collection and emits one chunk with the whole reply, so a port that cannot stream still
     * answers; a chunk has no field for [Message.Assistant.parts], so that chunk drops them.
     */
    public fun stream(request: ModelPortRequest): Flow<ModelChunk> = flow {
        val response = complete(request)
        emit(
            ModelChunk(response.message.text, response.message.toolCalls, response.usage, response.finishReason)
                .withRefusalDelta(response.refusal),
        )
    }
}

/**
 * Experimental: tool operations a capability calls; denials, failures and unknown write outcomes return error
 * results, whatever the agent's `throwOnToolError`. Configuration errors (KAIT-E2xx), call limits and cancellation
 * still throw.
 * The caller names each call: the result answers [ToolCall.id], and the operation id
 * `runId:step:index` (a write's idempotency key under [WriteRepeat.NewWrite]) comes from the
 * caller's step and index, so a replayed run repeats it; a run scope's port names a call inside
 * a durable step `runId:<step id>@<version>:step:index`. '%', ':' and '@' in an id are written
 * `%25`, `%3A` and `%40`. Ports mint no ids.
 * [Tool] and [ToolAdmission] constructors stay internal: a port over another framework's tools
 * registers each one with [ToolsBuilder.externalTool] and calls [Tool.admit] before running it.
 */
@ExperimentalKaitApi
public interface ToolPort {
    /** What this port enforces on each call. */
    public val guarantees: ExecutionGuarantees

    /** Specs of the tools callable through this port. */
    public val tools: List<ToolSpec>

    /**
     * Runs [call] as the [index]th tool call (from 0) of model step [step] (from 0). A write that
     * started and then crashed or timed out returns a [ToolCallOutcome.Unknown] result; one cancelled
     * with its caller goes to the [InterruptedWriteRecorder] in the caller's context as Unknown, and
     * the cancellation is rethrown. On a run scope's port, one step and index name one call: calling
     * it again with the same tool and arguments repeats that call with the same key, and naming a
     * different tool or different arguments throws [KaitConfigurationException] KAIT-E215. That check
     * lives in memory: on a scope with an execution store, a write tool declared with
     * [WriteRepeat.NewWrite] is refused outside [KaitRunScope.durableStep] before it runs, with KAIT-E218, since a resumed
     * run could name a different write at the same step and index. Inside
     * [KaitRunScope.durableStep], an Unknown result is returned, not thrown, and the step is left
     * started when its block returns (KAIT-E123), never recorded completed. A run scope's port refuses unrun a call
     * whose id a [FinishReason.Length] reply of model step [step] carried, as a `Rejected` result (KAIT-E114): its
     * arguments may be cut off.
     */
    public suspend fun call(call: ToolCall, step: Int, index: Int): ToolResult
}

private val INTERRUPTED_WRITE_BOUND: Duration = 10.seconds

/**
 * Experimental: receives the [ToolCallOutcome.Unknown] result of a write a [ToolPort] started and
 * that was then cancelled, before the port rethrows the cancellation. Add it to the caller's
 * coroutine context; without it the cancellation still propagates and nothing is recorded.
 */
@ExperimentalKaitApi
public class InterruptedWriteRecorder(
    private val onInterrupted: suspend (call: ToolCall, result: ToolResult) -> Unit,
) : AbstractCoroutineContextElement(Key) {
    /**
     * Hands [result] for [call] over though the caller is cancelled, for at most 10 seconds; a failure, or running
     * over, is suppressed into [cancellation].
     */
    public suspend fun record(call: ToolCall, result: ToolResult, cancellation: CancellationException) {
        try {
            withContext(NonCancellable) { withTimeoutOrNull(INTERRUPTED_WRITE_BOUND) { onInterrupted(call, result) } }
                ?: throw IllegalStateException(
                    "InterruptedWriteRecorder was stopped after $INTERRUPTED_WRITE_BOUND, so the unknown outcome of tool " +
                        "'${call.name}' may not be recorded. Keep the callback short, such as one insert.",
                )
        } catch (e: Throwable) {
            if (e !== cancellation) cancellation.addSuppressed(e)
        }
    }

    /** Coroutine-context key for the recorder. */
    public companion object Key : CoroutineContext.Key<InterruptedWriteRecorder>
}

/**
 * Experimental: told each time the handler of a write tool is about to run in the coroutines under it, with the
 * tool's name and the idempotency key it gets, by the runtime and by [asUnmanagedPort]. Add it to the caller's
 * coroutine context to learn whether a failed request may already have taken effect: the built-in Ktor routes do, and
 * then never mark the failure retryable. [onWriteCalled] runs on the tool's coroutine before the handler and must not
 * suspend or throw; without the recorder nothing is told.
 */
@ExperimentalKaitApi
public class WriteCallRecorder(
    private val onWriteCalled: (toolName: String, idempotencyKey: String) -> Unit,
) : AbstractCoroutineContextElement(Key) {
    /** Tells the recorder that write [toolName] is about to run with [idempotencyKey]; a failure is not thrown. */
    public fun record(toolName: String, idempotencyKey: String) {
        try {
            onWriteCalled(toolName, idempotencyKey)
        } catch (e: Exception) {
            // A recorder that throws must not stop or fail the write it was told about.
        }
    }

    /** Coroutine-context key for the recorder. */
    public companion object Key : CoroutineContext.Key<WriteCallRecorder>
}

/**
 * Experimental: plain Kotlin model port with no run; each call, and each collection of [ModelPort.stream], sends
 * the next step number, and [temperature] when the request sets none. Its stream is [ChatModel.stream] unchanged.
 */
@ExperimentalKaitApi
public fun ChatModel.asUnmanagedPort(temperature: Double? = null): ModelPort =
    UnmanagedModelPort(this, temperature)

/**
 * Experimental: plain Kotlin tool port with no run, for the caller's run [runId]. Calls still
 * pass [Tool.admit] (allow check and idempotency key), so it declares `admission = true`;
 * restrictions and middleware do not run. A tool failure becomes the same result as on a run
 * scope's port; configuration errors, cancellation and fatal JVM errors (VirtualMachineError
 * other than StackOverflowError, LinkageError) still throw.
 */
@ExperimentalKaitApi
public fun List<Tool>.asUnmanagedPort(context: Any?, runId: String): ToolPort =
    UnmanagedToolPort(this, context, runId)

private class UnmanagedModelPort(
    private val model: ChatModel,
    private val temperature: Double?,
) : ModelPort {
    private val step = AtomicInteger(0)

    override val guarantees: ExecutionGuarantees = ExecutionGuarantees.Unmanaged

    override suspend fun complete(request: ModelPortRequest): ModelResponse {
        currentCoroutineContext().ensureActive()
        return model.complete(modelRequest(request))
    }

    override fun stream(request: ModelPortRequest): Flow<ModelChunk> = flow {
        currentCoroutineContext().ensureActive()
        emitAll(model.stream(modelRequest(request)))
    }

    private fun modelRequest(request: ModelPortRequest): ModelRequest =
        ModelRequest(model = model, messages = request.messages)
            .withTools(request.tools)
            .withStep(step.getAndIncrement())
            .withTemperature(request.temperature ?: temperature)
}

private class UnmanagedToolPort(
    tools: List<Tool>,
    private val context: Any?,
    private val runId: String,
) : ToolPort {
    private val byName: Map<String, Tool> = tools.associateBy { it.name }

    init {
        require(runId.isNotBlank()) { "runId must not be blank; pass the id of the run these tool calls belong to." }
        val duplicates = tools.groupBy { it.name }.filterValues { it.size > 1 }.keys
        require(duplicates.isEmpty()) {
            "Duplicate tool names: ${duplicates.joinToString()}. Pass each tool once to asUnmanagedPort."
        }
    }

    override val guarantees: ExecutionGuarantees = ExecutionGuarantees(
        metered = false, admission = true, restrictions = false, middleware = false,
        deadlineBound = false, cancellable = true,
    )

    override val tools: List<ToolSpec> = tools.map { it.spec }

    /** The same text as the agent loop's, for the tools of this port. */
    private fun unknownTool(name: String): String {
        val callable = when {
            tools.isEmpty() -> "There is no tool you can call."
            tools.size > 50 -> "Tools you can call: ${tools.take(50).joinToString { it.name }} and ${tools.size - 50} more."
            else -> "Tools you can call: ${tools.joinToString { it.name }}."
        }
        return "Unknown tool '$name'. $callable"
    }

    override suspend fun call(call: ToolCall, step: Int, index: Int): ToolResult {
        require(step >= 0 && index >= 0) { "step and index must not be negative; got step $step, index $index." }
        val id = call.id
        if (call.argumentsError != null) {
            return ToolResult(
                id,
                "Error: Arguments for tool '${call.name}' were not valid JSON (${call.argumentsError}), " +
                    "so the tool was not executed. Call the tool again with arguments matching its schema.",
                isError = true,
            ).withOutcome(ToolCallOutcome.Rejected)
        }
        val tool = byName[call.name] ?: return ToolResult(id, "Error: ${unknownTool(call.name)}", isError = true)
            .withOutcome(ToolCallOutcome.Rejected)
        writeRefusal(tool)?.let { throw it }
        val admitted = when (val admission = tool.admit(call.arguments, context)) {
            is ToolAdmission.Denied -> {
                val error = admission.error
                val text = if (error is ToolDeniedException) {
                    "Error: tool call denied: ${error.reason}"
                } else {
                    "Error: ${error.message}"
                }
                return ToolResult(id, text, isError = true).withOutcome(ToolCallOutcome.Rejected)
            }
            is ToolAdmission.NeedsApproval ->
                return ToolResult(id, "Error: ${approvalNeeded(tool.name, "an unmanaged tool port").message}", isError = true)
                    .withOutcome(ToolCallOutcome.Rejected)
            is ToolAdmission.Admitted -> admission
        }
        currentCoroutineContext().ensureActive()
        val key = admitted.declaredIdempotencyKey ?: "${operationIdPart(runId)}:$step:$index"
        if (tool.writes) currentCoroutineContext()[WriteCallRecorder]?.record(tool.name, key)
        return try {
            ToolResult(id, "").withContent(admitted.executeForContent(key))
        } catch (e: TimeoutCancellationException) {
            if (!tool.writes || !currentCoroutineContext().isActive) {
                recordIfWrite(tool, call, key, e)
                throw e
            }
            unknown(id, UnknownToolOutcomeException(tool.name, key, cause = e))
        } catch (e: CancellationException) {
            recordIfWrite(tool, call, key, e)
            throw e
        } catch (e: UnknownToolOutcomeException) {
            unknown(id, e)
        } catch (e: KaitConfigurationException) {
            throw e
        } catch (e: ToolDeniedException) {
            ToolResult(id, "Error: tool call denied: ${e.reason}", isError = true).withOutcome(ToolCallOutcome.Rejected)
        } catch (e: ToolException) {
            ToolResult(id, "Error: ${e.message}", isError = true)
        } catch (e: Throwable) {
            if (isFatal(e)) throw e
            if (tool.writes) {
                unknown(id, UnknownToolOutcomeException(tool.name, key, cause = e))
            } else {
                ToolResult(id, defaultToolErrorText(tool.name, e), isError = true)
            }
        }
    }

    private suspend fun recordIfWrite(tool: Tool, call: ToolCall, key: String, cancellation: CancellationException) {
        if (!tool.writes) return
        val recorder = currentCoroutineContext()[InterruptedWriteRecorder] ?: return
        recorder.record(call, unknown(call.id, UnknownToolOutcomeException(tool.name, key, cause = cancellation)), cancellation)
    }

    private fun unknown(id: String, error: UnknownToolOutcomeException): ToolResult =
        ToolResult(id, "Error: ${error.forTheModel}", isError = true).withOutcome(ToolCallOutcome.Unknown)
}

/** JVM errors no tool result can stand for; every other throwable becomes one, as in the managed port. */
private fun isFatal(error: Throwable): Boolean =
    (error is VirtualMachineError && error !is StackOverflowError) ||
        error is LinkageError ||
        error.javaClass.name == "java.lang.ThreadDeath"
