@file:OptIn(ExperimentalKaitApi::class)

package dev.ryvn.kait

import java.util.concurrent.atomic.AtomicInteger

/** Experimental: what a port enforces on each call, one flag per check; a plain class. */
@ExperimentalKaitApi
public class ExecutionGuarantees(
    /** Usage counts toward the run's usage and enclosing withBudget scopes. */
    public val metered: Boolean,
    /** Tool ports: [Tool.admit] (decoding, allow check, idempotency key) runs first; model ports ignore it. */
    public val admission: Boolean,
    /** Tool ports: the agent's restrictTools rules run first and fail closed; model ports ignore it. */
    public val restrictions: Boolean,
    /** Middleware runs: wrapToolCall on a tool port, wrapModelCall on a model port. */
    public val middleware: Boolean,
    /** Run timeout, modelCallTimeout and maxProviderAttempts apply. */
    public val deadline: Boolean,
    /** Cancelling the caller cancels the call. */
    public val cancellation: Boolean,
) {
    override fun equals(other: Any?): Boolean =
        other is ExecutionGuarantees &&
            metered == other.metered &&
            admission == other.admission &&
            restrictions == other.restrictions &&
            middleware == other.middleware &&
            deadline == other.deadline &&
            cancellation == other.cancellation

    override fun hashCode(): Int =
        listOf(metered, admission, restrictions, middleware, deadline, cancellation).hashCode()

    override fun toString(): String =
        "ExecutionGuarantees(metered=$metered, admission=$admission, restrictions=$restrictions, " +
            "middleware=$middleware, deadline=$deadline, cancellation=$cancellation)"

    /** Built-in guarantee sets. */
    public companion object {
        /** Inside a run: metered, every check runs, bounded, and cancellable. */
        public val Managed: ExecutionGuarantees = ExecutionGuarantees(
            metered = true, admission = true, restrictions = true, middleware = true,
            deadline = true, cancellation = true,
        )

        /** Plain Kotlin outside a run: only cancellation. */
        public val Unmanaged: ExecutionGuarantees = ExecutionGuarantees(
            metered = false, admission = false, restrictions = false, middleware = false,
            deadline = false, cancellation = true,
        )
    }
}

/** Experimental: model operations a capability calls; [guarantees] says what the runtime enforces. */
@ExperimentalKaitApi
public interface ModelPort {
    /** What this port enforces on each call. */
    public val guarantees: ExecutionGuarantees

    /** One model call with [messages]. */
    public suspend fun complete(messages: List<Message>): ModelResponse

    /** One model call with a single user [prompt]. */
    public suspend fun complete(prompt: String): ModelResponse =
        complete(listOf(Message.User(prompt)))
}

/**
 * Experimental: tool operations a capability calls; denials and failures return error results.
 * The caller names each call: the result answers [ToolCall.id], and the operation id
 * `runId:step:index` (a write's idempotency key unless the tool declares one) comes from the
 * caller's step and index, so a replayed run repeats it. Ports mint no ids.
 * [Tool] and [ToolAdmission] constructors stay internal: a port over another framework's tools
 * registers each one with [ToolsBuilder.externalTool] and calls [Tool.admit] before running it.
 */
@ExperimentalKaitApi
public interface ToolPort {
    /** What this port enforces on each call. */
    public val guarantees: ExecutionGuarantees

    /** Specs of the tools callable through this port. */
    public val tools: List<ToolSpec>

    /** Runs [call] as the [index]th tool call (from 0) of model step [step] (from 0). */
    public suspend fun call(call: ToolCall, step: Int, index: Int): ToolResult
}

/** Experimental: plain Kotlin model port with no run; each call sends the next step number. */
@ExperimentalKaitApi
public fun ChatModel.asUnmanagedPort(temperature: Double? = null): ModelPort =
    UnmanagedModelPort(this, temperature)

/**
 * Experimental: plain Kotlin tool port with no run, for the caller's run [runId]. Calls still
 * pass [Tool.admit] (allow check and idempotency key), so it declares `admission = true`;
 * restrictions and middleware do not run.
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

    override suspend fun complete(messages: List<Message>): ModelResponse =
        model.complete(
            ModelRequest(
                model = model,
                messages = messages,
            )
                .withStep(step.getAndIncrement())
                .withTemperature(temperature),
        )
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
        deadline = false, cancellation = true,
    )

    override val tools: List<ToolSpec> = tools.map { it.spec }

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
        val tool = byName[call.name] ?: return ToolResult(id, "Error: Unknown tool '${call.name}'.", isError = true)
            .withOutcome(ToolCallOutcome.Rejected)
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
            is ToolAdmission.Admitted -> admission
        }
        return try {
            ToolResult(id, admitted.execute(admitted.declaredIdempotencyKey ?: "$runId:$step:$index"))
        } catch (e: kotlinx.coroutines.CancellationException) {
            throw e
        } catch (e: UnknownToolOutcomeException) {
            ToolResult(id, "Error: ${e.message}", isError = true).withOutcome(ToolCallOutcome.Unknown)
        } catch (e: Exception) {
            ToolResult(id, "Error: ${e.message ?: e::class.simpleName}", isError = true)
        }
    }
}
