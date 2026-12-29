@file:OptIn(ExperimentalKaitApi::class)

package dev.ryvn.kait.otel

import dev.ryvn.kait.ExperimentalKaitApi
import dev.ryvn.kait.FinishReason
import dev.ryvn.kait.KaitException
import dev.ryvn.kait.KaitRun
import dev.ryvn.kait.RunEnd
import dev.ryvn.kait.ToolCallOutcome
import dev.ryvn.kait.middleware.AgentListener
import dev.ryvn.kait.middleware.ModelCallRecord
import dev.ryvn.kait.middleware.RunSummary
import dev.ryvn.kait.middleware.ToolCallRecord
import io.opentelemetry.api.common.AttributeKey
import io.opentelemetry.api.trace.Span
import io.opentelemetry.api.trace.SpanBuilder
import io.opentelemetry.api.trace.SpanKind
import io.opentelemetry.api.trace.StatusCode
import io.opentelemetry.api.trace.Tracer
import io.opentelemetry.context.Context
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.DisposableHandle
import kotlinx.coroutines.Job
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.TimeoutCancellationException
import kotlinx.coroutines.currentCoroutineContext
import java.time.Instant
import java.util.UUID
import kotlin.time.Duration
import kotlin.time.toJavaDuration

/**
 * Experimental: a listener for `listenerMiddleware` that reports each run to [tracer] as spans without content. The
 * names follow the OpenTelemetry semantic conventions for generative AI, which are still in development and may change.
 *
 * - `invoke_agent {agentName}` (INTERNAL), one per run: `gen_ai.operation.name`, `gen_ai.agent.name`, and at the run's
 *   end `gen_ai.usage.input_tokens` and `gen_ai.usage.output_tokens`, the run's totals, unless no usage was reported.
 * - `chat` (CLIENT), one per model call, its retries inside it: `gen_ai.operation.name`, `gen_ai.provider.name`,
 *   `gen_ai.usage.input_tokens` and `gen_ai.usage.output_tokens` when the provider reported them,
 *   `gen_ai.response.finish_reasons` when the reply had one Kait knows, and `kait.provider.attempts`.
 * - `execute_tool {tool}` (INTERNAL), one per call that passed the gate: `gen_ai.operation.name`, `gen_ai.agent.name`,
 *   `gen_ai.tool.name`, and `kait.tool.outcome`, the name of its [ToolCallOutcome]. A call refused before that has no
 *   span.
 *
 * A failure sets the status to ERROR, without a description, and `error.type`: the Kait code, the exception's class
 * name, or the outcome of a tool call that returned an error result. A cancelled run keeps the status unset. Prompts,
 * replies, tool arguments and results, error messages, and run, conversation and call ids are never read into a span.
 * Tool names are: a name from an MCP server is that server's text, so wrap this listener and leave out `onToolCall`
 * for names you did not choose. A name outside the character rule below is left off its span.
 *
 * The run's span starts under the OpenTelemetry context current where the run starts, and the other two are its
 * children. It is never made current, so spans your tools start, and the runs of agents they call, are not. A child's
 * times are taken when its call is reported, less the measured duration, and are approximate. A run that pauses for
 * approval ends its span at the pause with `kait.segment.incomplete`, as does a run whose end is never reported; the
 * resumed part has no run span, and its calls are reported under the context current then.
 *
 * Register it first, so that it wraps the other middleware. It only observes: it does not flush an exporter, and what
 * the tracer throws is handled by `listenerMiddleware`, whose default lets the run go on. [provider] (such as `openai`)
 * and [agentName] are fixed names of 1 to 128 ASCII letters, digits, `_`, `.` or `-`; anything else throws
 * [IllegalArgumentException].
 *
 * With [model], each model call's span is `chat {model}` and carries `gen_ai.request.model`. Pass the id your chat model
 * is built with, the same for every run; Kait does not read it from the model. It is not blank, at most 200 characters
 * and free of control characters, else [IllegalArgumentException]; null reports no model.
 */
@ExperimentalKaitApi
public fun openTelemetryListener(tracer: Tracer, provider: String, agentName: String, model: String? = null): AgentListener<Any?> {
    requireFixedName("provider", provider)
    requireFixedName("agentName", agentName)
    requireModelName(model)
    return OpenTelemetryListener(tracer, provider, agentName, model)
}

private const val MAX_MODEL_LENGTH = 200

internal val FIXED_NAME = Regex("[A-Za-z0-9_.-]{1,128}")

/** Refuses a [value] that is no fixed name; [names] is what it names in the telemetry. */
internal fun requireFixedName(parameter: String, value: String, names: String = "spans"): Unit = require(FIXED_NAME.matches(value)) {
    "$parameter must be 1 to 128 ASCII letters, digits, '_', '.' or '-', the same for every run, such as " +
        "\"openai\" or \"booking-agent\"; it names $names, so it must not carry a user's text or an id."
}

internal fun requireModelName(model: String?, names: String = "spans"): Unit =
    require(model == null || (model.isNotBlank() && model.length <= MAX_MODEL_LENGTH && model.none(Char::isISOControl))) {
        "model must be 1 to $MAX_MODEL_LENGTH characters, not blank and without control characters: the id the chat model " +
            "is built with, or null to report none; it names $names, so it must not carry a user's text or an id."
    }

internal val OPERATION: AttributeKey<String> = AttributeKey.stringKey("gen_ai.operation.name")
internal val AGENT: AttributeKey<String> = AttributeKey.stringKey("gen_ai.agent.name")
internal val PROVIDER: AttributeKey<String> = AttributeKey.stringKey("gen_ai.provider.name")
internal val MODEL: AttributeKey<String> = AttributeKey.stringKey("gen_ai.request.model")
private val FINISH_REASONS = AttributeKey.stringArrayKey("gen_ai.response.finish_reasons")
private val INPUT_TOKENS = AttributeKey.longKey("gen_ai.usage.input_tokens")
private val OUTPUT_TOKENS = AttributeKey.longKey("gen_ai.usage.output_tokens")
internal val TOOL: AttributeKey<String> = AttributeKey.stringKey("gen_ai.tool.name")
internal val ERROR_TYPE: AttributeKey<String> = AttributeKey.stringKey("error.type")
private val PROVIDER_ATTEMPTS = AttributeKey.longKey("kait.provider.attempts")
internal val TOOL_OUTCOME: AttributeKey<String> = AttributeKey.stringKey("kait.tool.outcome")
private val SEGMENT_INCOMPLETE = AttributeKey.booleanKey("kait.segment.incomplete")

private class OpenTelemetryListener(
    private val tracer: Tracer,
    private val provider: String,
    private val agentName: String,
    private val model: String?,
) : AgentListener<Any?> {
    private val chatSpan = if (model == null) "chat" else "chat $model"

    // Each run's attributes belong to that run alone, so two runs with one id never share a span.
    private val rootKey = "openTelemetryListener:" + UUID.randomUUID()

    override suspend fun onRunStart(context: Any?) {
        val coroutine = currentCoroutineContext()
        val run = coroutine[KaitRun] ?: return
        // NonCancellable never completes, so a run span could stay open on it.
        val job = coroutine[Job]?.takeIf { it !== NonCancellable } ?: return
        var started: RunSpan? = null
        run.attributes.computeIfAbsent(rootKey) { startRun().also { started = it } }
        started?.let { root -> root.jobEnd = job.invokeOnCompletion { endUnfinished(run, root) } }
    }

    private fun startRun(): RunSpan {
        val parent = Context.current()
        val startedAt = Instant.now()
        val span = tracer.spanBuilder("invoke_agent $agentName")
            .setSpanKind(SpanKind.INTERNAL)
            .setParent(parent)
            .setStartTimestamp(startedAt)
            .setAttribute(OPERATION, "invoke_agent")
            .setAttribute(AGENT, agentName)
            .startSpan()
        return RunSpan(span, parent.with(span), startedAt)
    }

    override suspend fun onModelCall(call: ModelCallRecord, context: Any?) {
        report(chatSpan, SpanKind.CLIENT, call.duration, call.error?.let(::errorType)) {
            setAttribute(OPERATION, "chat")
            setAttribute(PROVIDER, provider)
            model?.let { setAttribute(MODEL, it) }
            call.finishReason?.let(::finishReasonName)?.let { setAttribute(FINISH_REASONS, listOf(it)) }
            call.usage?.let { usage ->
                setAttribute(INPUT_TOKENS, usage.inputTokens.toLong())
                setAttribute(OUTPUT_TOKENS, usage.outputTokens.toLong())
            }
            setAttribute(PROVIDER_ATTEMPTS, call.attempts.toLong())
        }
    }

    override suspend fun onToolCall(call: ToolCallRecord, context: Any?) {
        val tool = call.name.takeIf(FIXED_NAME::matches)
        val name = if (tool == null) "execute_tool" else "execute_tool $tool"
        report(name, SpanKind.INTERNAL, call.duration, toolErrorType(call)) {
            setAttribute(OPERATION, "execute_tool")
            setAttribute(AGENT, agentName)
            tool?.let { setAttribute(TOOL, it) }
            setAttribute(TOOL_OUTCOME, call.outcome.name)
        }
    }

    override suspend fun onRunEnd(run: RunSummary, context: Any?) {
        val owner = currentCoroutineContext()[KaitRun] ?: return
        val root = owner.attributes[rootKey] as? RunSpan ?: return
        root.jobEnd?.dispose()
        endOnce(owner, root) {
            // Zero in both means that no model call reported its usage.
            if (run.usage.totalTokens > 0) {
                setAttribute(INPUT_TOKENS, run.usage.inputTokens.toLong())
                setAttribute(OUTPUT_TOKENS, run.usage.outputTokens.toLong())
            }
            (run.end as? RunEnd.Failed)?.let { failed(errorType(it.error)) }
        }
    }

    /** The run's job ended without onRunEnd, as at a pause for approval: closes the span so that it does not leak. */
    private fun endUnfinished(run: KaitRun, root: RunSpan) {
        try {
            endOnce(run, root) { setAttribute(SEGMENT_INCOMPLETE, true) }
        } catch (_: Exception) {
            // No caller is left to tell, and a throw from a completion handler would fail the application's coroutine.
        }
    }

    /** Ends [root] for whoever takes it out of [run] first, so a run end that races its job's end closes it once. */
    private fun endOnce(run: KaitRun, root: RunSpan, finish: Span.() -> Unit) {
        if (!run.attributes.remove(rootKey, root)) return
        try {
            root.span.finish()
        } finally {
            root.span.end(root.nowOrStart())
        }
    }

    /** A span for a call that just ended, [duration] long, below the run's span or, without one, the current context. */
    private suspend fun report(
        name: String,
        kind: SpanKind,
        duration: Duration,
        errorType: String?,
        describe: SpanBuilder.() -> Unit,
    ) {
        val root = currentCoroutineContext()[KaitRun]?.attributes?.get(rootKey) as? RunSpan
        val endedAt = root?.nowOrStart() ?: Instant.now()
        val startedAt = endedAt.minus(duration.coerceAtLeast(Duration.ZERO).toJavaDuration())
        val span = tracer.spanBuilder(name)
            .setSpanKind(kind)
            .setParent(root?.context ?: Context.current())
            .setStartTimestamp(if (root == null) startedAt else maxOf(startedAt, root.startedAt))
            .apply(describe)
            .startSpan()
        try {
            errorType?.let { span.failed(it) }
        } finally {
            span.end(endedAt)
        }
    }

    private class RunSpan(val span: Span, val context: Context, val startedAt: Instant) {
        @Volatile
        var jobEnd: DisposableHandle? = null

        /** Now, or [startedAt] when the wall clock was set back since. */
        fun nowOrStart(): Instant = maxOf(Instant.now(), startedAt)
    }
}

// No description: a failure's message may quote the user, the model or a tool.
private fun Span.failed(errorType: String) {
    setAttribute(ERROR_TYPE, errorType)
    setStatus(StatusCode.ERROR)
}

internal fun errorType(error: Throwable): String =
    (error as? KaitException)?.code?.takeIf(FIXED_NAME::matches) ?: error.javaClass.name

/** The convention's word for [reason], or null for a reason Kait did not recognise. */
private fun finishReasonName(reason: FinishReason): String? = when (reason) {
    FinishReason.Stop -> "stop"
    FinishReason.ToolCalls -> "tool_calls"
    FinishReason.Length -> "length"
    FinishReason.ContentFilter -> "content_filter"
    FinishReason.Unknown -> null
}

/** What failed [call], or null for none; a write its caller cancelled is no error, and its outcome says it is unknown. */
internal fun toolErrorType(call: ToolCallRecord): String? {
    val error = call.error
    if (error is CancellationException && error !is TimeoutCancellationException) return null
    return error?.let(::errorType) ?: call.outcome.name.takeIf { call.isError && call.outcome != ToolCallOutcome.Cancelled }
}
