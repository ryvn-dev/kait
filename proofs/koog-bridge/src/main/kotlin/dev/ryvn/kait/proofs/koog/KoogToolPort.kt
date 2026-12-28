@file:OptIn(ExperimentalKaitApi::class)

package dev.ryvn.kait.proofs.koog

import ai.koog.agents.core.tools.ToolBase
import ai.koog.agents.core.tools.ToolCallMetadata
import ai.koog.serialization.JSONSerializer
import ai.koog.serialization.kotlinx.KotlinxSerializer
import ai.koog.serialization.kotlinx.toKoogJSONObject
import dev.ryvn.kait.ExecutionGuarantees
import dev.ryvn.kait.ExperimentalKaitApi
import dev.ryvn.kait.InterruptedWriteRecorder
import dev.ryvn.kait.KaitConfigurationException
import dev.ryvn.kait.Tool
import dev.ryvn.kait.ToolAdmission
import dev.ryvn.kait.ToolCall
import dev.ryvn.kait.ToolCallOutcome
import dev.ryvn.kait.ToolDecision
import dev.ryvn.kait.ToolDeniedException
import dev.ryvn.kait.ToolException
import dev.ryvn.kait.ToolPort
import dev.ryvn.kait.ToolResult
import dev.ryvn.kait.ToolSpec
import dev.ryvn.kait.ToolsBuilder
import dev.ryvn.kait.UnknownToolOutcomeException
import dev.ryvn.kait.WriteRepeat
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.TimeoutCancellationException
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.isActive
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import kotlinx.serialization.json.JsonObject
import kotlin.coroutines.AbstractCoroutineContextElement
import kotlin.coroutines.CoroutineContext
import kotlin.time.Duration

/** [ToolCallMetadata] keys under which [KoogToolPort] passes Kait's identities to a Koog tool. */
public object KaitToolCallMetadata {
    /** Kait operation id of this call, `runId:step:index` from the caller, so a replay repeats it. */
    public const val OPERATION_ID: String = "dev.ryvn.kait.operationId"

    /** Key that names the logical write: the tool's declared idempotency key, else the operation id. */
    public const val IDEMPOTENCY_KEY: String = "dev.ryvn.kait.idempotencyKey"
}

/** Kait operation id passed by [KoogToolPort], or null when the call did not come through it. */
public val ToolCallMetadata.kaitOperationId: String? get() = this[KaitToolCallMetadata.OPERATION_ID] as? String

/** Idempotency key passed by [KoogToolPort], or null when the call did not come through it. */
public val ToolCallMetadata.kaitIdempotencyKey: String? get() = this[KaitToolCallMetadata.IDEMPOTENCY_KEY] as? String

/**
 * Kait [ToolPort] over Koog tools. Kait decides every call first with [Tool.admit] (allow check and
 * idempotency key); only an admitted call reaches the Koog tool. Build it with [koogToolPort].
 */
public class KoogToolPort internal constructor(
    kaitTools: List<Tool>,
    private val context: Any?,
    private val runId: String,
    private val toolTimeout: Duration?,
) : ToolPort {
    /** Admission only: restrictions and wrapToolCall do not run, and no run bounds or meters the call. */
    override val guarantees: ExecutionGuarantees = ExecutionGuarantees(
        metered = false,
        admission = true,
        restrictions = false,
        middleware = false,
        deadlineBound = false,
        cancellable = true,
    )

    override val tools: List<ToolSpec> = kaitTools.map { it.spec }

    private val byName: Map<String, Tool> = kaitTools.associateBy { it.name }

    override suspend fun call(call: ToolCall, step: Int, index: Int): ToolResult {
        require(step >= 0 && index >= 0) { "step and index must not be negative; got step $step, index $index." }
        val id = call.id
        val name = call.name
        if (call.argumentsError != null) {
            return ToolResult(
                id,
                "Error: Arguments for tool '$name' were not valid JSON (${call.argumentsError}), so the tool was not executed. " +
                    "Call the tool again with arguments matching its schema.",
                isError = true,
            ).withOutcome(ToolCallOutcome.Rejected)
        }
        val tool = byName[name] ?: return ToolResult(
            id,
            "Error: Unknown tool '$name'. Call one of: ${byName.keys.sorted().joinToString()}.",
            isError = true,
        ).withOutcome(ToolCallOutcome.Rejected)
        val admitted = when (val admission = tool.admit(call.arguments, context)) {
            is ToolAdmission.Denied -> return rejected(id, admission.error)
            is ToolAdmission.NeedsApproval ->
                return rejected(id, ToolDeniedException(tool.name, "it needs a person's approval, which this port cannot ask for"))
            is ToolAdmission.Admitted -> admission
        }
        val operationId = "$runId:$step:$index"
        val key = admitted.declaredIdempotencyKey ?: operationId
        return try {
            ToolResult(id, withContext(KoogCall(operationId)) { bounded { admitted.execute(key) } })
        } catch (e: TimeoutCancellationException) {
            if (!currentCoroutineContext().isActive) {
                recordIfWrite(tool, call, key, e)
                throw e
            }
            if (tool.writes) {
                unknown(id, UnknownToolOutcomeException(name, key, cause = e))
            } else {
                ToolResult(id, "Error: Tool '$name' timed out after $toolTimeout; it is a read, so it may be retried.", isError = true)
            }
        } catch (e: CancellationException) {
            recordIfWrite(tool, call, key, e)
            throw e
        } catch (e: UnknownToolOutcomeException) {
            unknown(id, e)
        } catch (e: ToolDeniedException) {
            rejected(id, e)
        } catch (e: KaitConfigurationException) {
            throw e
        } catch (e: ToolException) {
            ToolResult(id, "Error: ${e.message}", isError = true)
        } catch (e: Exception) {
            if (tool.writes) {
                unknown(id, UnknownToolOutcomeException(name, key, cause = e))
            } else {
                ToolResult(id, "Error: Tool '$name' failed: ${e.message ?: e::class.simpleName}", isError = true)
            }
        }
    }

    private suspend fun recordIfWrite(tool: Tool, call: ToolCall, key: String, cancellation: CancellationException) {
        if (!tool.writes) return
        val recorder = currentCoroutineContext()[InterruptedWriteRecorder] ?: return
        recorder.record(call, unknown(call.id, UnknownToolOutcomeException(tool.name, key, cause = cancellation)), cancellation)
    }

    private suspend fun bounded(block: suspend () -> String): String =
        if (toolTimeout == null) block() else withTimeout(toolTimeout) { block() }

    private fun rejected(toolCallId: String, error: Exception): ToolResult {
        val text = if (error is ToolDeniedException) "Error: tool call denied: ${error.reason}" else "Error: ${error.message}"
        return ToolResult(toolCallId, text, isError = true).withOutcome(ToolCallOutcome.Rejected)
    }

    private fun unknown(toolCallId: String, error: UnknownToolOutcomeException): ToolResult =
        ToolResult(toolCallId, "Error: ${error.forTheModel}", isError = true).withOutcome(ToolCallOutcome.Unknown)
}

/** Registers Koog tools for [koogToolPort]; the Kait gate is declared here, in code, per tool. */
public class KoogToolsBuilder<C> internal constructor(private val serializer: JSONSerializer) {
    internal val kaitTools: ToolsBuilder<C> = ToolsBuilder()

    /** Registers a Koog [tool] that only reads; [allow] is optional and sees the decoded Koog arguments. */
    public fun <A, R> read(tool: ToolBase<A, R>, allow: (suspend (A, C) -> ToolDecision)? = null) {
        kaitTools.externalTool(
            name = tool.name,
            description = tool.descriptor.description,
            parameters = KoogSchemas.toJsonSchema(tool.descriptor),
            writes = false,
            allow = allow?.let { gate(tool, it) },
        ) { arguments, _, key -> run(tool, arguments, key) }
    }

    /**
     * Registers a Koog [tool] that writes: [allow] is required, and so is [idempotencyKey], a function naming the
     * logical write; the overload that takes `repeat` registers one with no key derived from the call.
     */
    public fun <A, R> write(
        tool: ToolBase<A, R>,
        allow: suspend (A, C) -> ToolDecision,
        idempotencyKey: (A, C) -> String,
    ) {
        kaitTools.externalTool(
            name = tool.name,
            description = tool.descriptor.description,
            parameters = KoogSchemas.toJsonSchema(tool.descriptor),
            writes = true,
            allow = gate(tool, allow),
            idempotencyKey = { arguments, context -> idempotencyKey(decode(tool, arguments), context) },
        ) { arguments, _, key -> run(tool, arguments, key) }
    }

    /** Registers a Koog [tool] that writes with no key derived from the call: [repeat] is [WriteRepeat.NewWrite]. */
    public fun <A, R> write(
        tool: ToolBase<A, R>,
        allow: suspend (A, C) -> ToolDecision,
        repeat: WriteRepeat,
    ) {
        kaitTools.externalTool(
            name = tool.name,
            description = tool.descriptor.description,
            parameters = KoogSchemas.toJsonSchema(tool.descriptor),
            allow = gate(tool, allow),
            repeat = repeat,
        ) { arguments, _, key -> run(tool, arguments, key) }
    }

    private fun <A> gate(tool: ToolBase<A, *>, allow: suspend (A, C) -> ToolDecision): suspend (JsonObject, C) -> ToolDecision =
        { arguments, context -> allow(decode(tool, arguments), context) }

    private fun <A> decode(tool: ToolBase<A, *>, arguments: JsonObject): A =
        tool.decodeArgs(arguments.toKoogJSONObject(), serializer)

    private suspend fun <A, R> run(tool: ToolBase<A, R>, arguments: JsonObject, key: String): String {
        val args = try {
            decode(tool, arguments)
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            throw ToolException(
                tool.name,
                "Arguments for Koog tool '${tool.name}' do not match its arguments type (${e.message}), so it was not run. " +
                    "Call it with arguments matching its schema.",
                e,
            )
        }
        val operationId = currentCoroutineContext()[KoogCall]?.operationId ?: key
        val metadata = ToolCallMetadata.of(
            KaitToolCallMetadata.OPERATION_ID to operationId,
            KaitToolCallMetadata.IDEMPOTENCY_KEY to key,
        )
        return tool.encodeResultToString(tool.execute(args, metadata), serializer)
    }
}

/**
 * Builds a [KoogToolPort] whose calls run with [context] for the caller's run [runId]. Operation ids are
 * `runId:step:index` from each call; a write running past [toolTimeout] or throwing anything but Kait's
 * [ToolException] has an unknown outcome, and one cancelled with its caller goes to the caller's
 * [InterruptedWriteRecorder] as unknown before the cancellation is rethrown.
 */
public fun <C> koogToolPort(
    context: C,
    runId: String,
    toolTimeout: Duration? = null,
    serializer: JSONSerializer = KotlinxSerializer(),
    block: KoogToolsBuilder<C>.() -> Unit,
): KoogToolPort {
    require(runId.isNotBlank()) { "koogToolPort needs a non-blank runId: pass the id of the run that makes these calls." }
    val builder = KoogToolsBuilder<C>(serializer).apply(block)
    return KoogToolPort(builder.kaitTools.build(), context, runId, toolTimeout)
}

private class KoogCall(val operationId: String) : AbstractCoroutineContextElement(KoogCall) {
    companion object Key : CoroutineContext.Key<KoogCall>
}
