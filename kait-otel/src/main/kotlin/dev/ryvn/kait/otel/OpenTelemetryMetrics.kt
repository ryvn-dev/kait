@file:OptIn(ExperimentalKaitApi::class)

package dev.ryvn.kait.otel

import dev.ryvn.kait.ExperimentalKaitApi
import dev.ryvn.kait.KaitRun
import dev.ryvn.kait.RunEnd
import dev.ryvn.kait.middleware.AgentListener
import dev.ryvn.kait.middleware.ModelCallRecord
import dev.ryvn.kait.middleware.RunSummary
import dev.ryvn.kait.middleware.ToolCallRecord
import dev.ryvn.kait.middleware.ToolRefusalRecord
import io.opentelemetry.api.common.AttributeKey
import io.opentelemetry.api.common.Attributes
import io.opentelemetry.api.common.AttributesBuilder
import io.opentelemetry.api.metrics.DoubleHistogram
import io.opentelemetry.api.metrics.LongCounter
import io.opentelemetry.api.metrics.LongHistogram
import io.opentelemetry.api.metrics.Meter
import kotlinx.coroutines.currentCoroutineContext
import java.util.UUID
import java.util.concurrent.atomic.AtomicLong
import kotlin.time.Duration
import kotlin.time.DurationUnit
import kotlin.time.TimeMark
import kotlin.time.TimeSource

/**
 * Experimental: a listener for `listenerMiddleware` that records model calls, tokens, tool calls and runs with [meter].
 * The names, units and bucket boundaries follow release v0.1.0 of the OpenTelemetry semantic conventions for generative
 * AI, which are still in development and may change.
 *
 * - `gen_ai.client.inference.duration`, one measurement per model call, its retries inside it; none for a call that a
 *   cancellation of the run cut off, or that a middleware makes with [KaitRun.callModel].
 * - `gen_ai.client.inference.usage.input_tokens` and `gen_ai.client.inference.usage.output_tokens`, the tokens the
 *   provider reported, summed; a call without them adds nothing.
 * - `gen_ai.client.inference.operation.input_tokens` and `gen_ai.client.inference.operation.output_tokens`, the same
 *   tokens as one measurement per model call; a call whose provider reported none records none.
 * - `gen_ai.execute_tool.duration`, one per tool call that [openTelemetryListener] has a span for, with
 *   `kait.tool.outcome`.
 * - `gen_ai.invoke_agent.duration`, `gen_ai.invoke_agent.inference_calls` and `gen_ai.invoke_agent.tool_calls`, one each
 *   per run that ended. A run that pauses for approval records none of the three, and neither does its resumed part; the
 *   model and tool calls of both are recorded.
 * - `kait.tool.refusals`, a counter of Kait's own, for which the conventions have no name: one per tool call that a check,
 *   a person or a limit refused before it ran, with `kait.tool.refusal.reason`, the name of its
 *   [dev.ryvn.kait.ToolRefusedBy].
 *
 * [names] is for a dashboard built for the older names. With [GenAiMetricNames.V1_41] none of the `gen_ai` metrics above
 * is recorded, and these are instead:
 *
 * - `gen_ai.client.operation.duration`, one measurement per model call and one per tool call, told apart by
 *   `gen_ai.operation.name`: `chat` or `execute_tool`. It has no agent name, tool name or outcome.
 * - `gen_ai.client.token.usage`, the reported tokens of a model call as two measurements, told apart by
 *   `gen_ai.token.type`: `input` or `output`.
 *
 * Nothing is recorded of a run then, and `kait.tool.refusals` is recorded as it is above.
 *
 * A duration of something that failed has `error.type`, with the values [openTelemetryListener] gives it; a cancelled run
 * or call has none. Run, conversation and call ids, prompts, replies, tool arguments and results, and error messages are
 * never read into an attribute. Tool names are, and one that is not 1 to 128 ASCII letters, digits, `_`, `.` or `-` is
 * left off its measurement.
 *
 * [provider], [agentName] and [model] have the rules of [openTelemetryListener]; anything else throws
 * [IllegalArgumentException]. Use both listeners for spans and metrics, each in a `listenerMiddleware` of its own. What
 * the meter throws is handled by `listenerMiddleware`, whose default lets the run go on.
 */
@ExperimentalKaitApi
public fun openTelemetryMetrics(
    meter: Meter,
    provider: String,
    agentName: String,
    model: String? = null,
    names: GenAiMetricNames = GenAiMetricNames.Current,
): AgentListener<Any?> {
    requireFixedName("provider", provider, names = "metrics")
    requireFixedName("agentName", agentName, names = "metrics")
    requireModelName(model, names = "metrics")
    return OpenTelemetryMetrics(meter, provider, agentName, model, names)
}

/** Experimental: the names [openTelemetryMetrics] records under. One listener records under one of them, never both. */
@ExperimentalKaitApi
public enum class GenAiMetricNames {
    /** The names of release v0.1.0 of the semantic conventions for generative AI; the default. */
    Current,

    /**
     * The older names, as version 1.41 of the OpenTelemetry semantic conventions last had them, for a dashboard built for
     * them.
     */
    V1_41,
}

/** A metric as its convention defines it; [boundaries] is empty for a counter. */
private class Metric(val name: String, val unit: String, val description: String, val boundaries: List<Double> = emptyList())

// Both conventions give a call's duration and its tokens these boundaries.
private val callSeconds = listOf(0.01, 0.02, 0.04, 0.08, 0.16, 0.32, 0.64, 1.28, 2.56, 5.12, 10.24, 20.48, 40.96, 81.92)
private val tokensPerCall = listOf(
    1.0, 4.0, 16.0, 64.0, 256.0, 1024.0, 4096.0, 16384.0, 65536.0, 262144.0, 1048576.0, 4194304.0, 16777216.0, 67108864.0,
)

/** Every metric of [GenAiMetricNames.Current], so that a rename is one edit here. */
private object CurrentMetrics {
    private val runSeconds = listOf(
        0.1, 0.2, 0.4, 0.8, 1.6, 3.2, 6.4, 12.8, 25.6, 51.2, 102.4, 204.8, 409.6,
        900.0, 1800.0, 3600.0, 7200.0, 14400.0, 43200.0, 86400.0,
    )
    private val callsPerRun = listOf(1.0, 2.0, 4.0, 8.0, 16.0, 32.0, 64.0, 128.0)

    // open-telemetry/semantic-conventions-genai v0.1.0: model/gen-ai/metrics.yaml and token-metrics.yaml, and the
    // boundaries in docs/gen-ai/client-inference.md, gen-ai-token-metrics.md, execute-tool.md and gen-ai-metrics.md.
    val modelCallDuration = Metric("gen_ai.client.inference.duration", "s", "GenAI client inference operation duration.", callSeconds)
    val inputTokens = Metric(
        "gen_ai.client.inference.usage.input_tokens", "{token}", "The number of input (prompt) tokens used, including cached tokens.",
    )
    val outputTokens = Metric(
        "gen_ai.client.inference.usage.output_tokens", "{token}", "The number of output (completion) tokens used, including reasoning tokens.",
    )
    val inputTokensPerCall = Metric(
        "gen_ai.client.inference.operation.input_tokens", "{token}",
        "The number of input (prompt) tokens used per inference operation.", tokensPerCall,
    )
    val outputTokensPerCall = Metric(
        "gen_ai.client.inference.operation.output_tokens", "{token}",
        "The number of output (completion) tokens used per inference operation.", tokensPerCall,
    )
    val toolCallDuration = Metric("gen_ai.execute_tool.duration", "s", "The duration of a single tool execution.", callSeconds)
    val runDuration = Metric("gen_ai.invoke_agent.duration", "s", "The end-to-end duration of a single in-process agent invocation.", runSeconds)
    val runModelCalls = Metric(
        "gen_ai.invoke_agent.inference_calls", "{inference_call}", "The number of inference (model) calls of a single agent invocation.", callsPerRun,
    )
    val runToolCalls = Metric("gen_ai.invoke_agent.tool_calls", "{tool_call}", "The number of tool calls of a single agent invocation.", callsPerRun)

    val tokenModality: AttributeKey<String> = AttributeKey.stringKey("gen_ai.token.modality")
}

/** Every metric of [GenAiMetricNames.V1_41]. */
private object OlderMetrics {
    // open-telemetry/semantic-conventions v1.41.1: model/gen-ai/metrics.yaml, and the boundaries in
    // docs/gen-ai/gen-ai-metrics.md. Version 1.42.0 no longer has them.
    val operationDuration = Metric("gen_ai.client.operation.duration", "s", "GenAI operation duration.", callSeconds)
    val tokenUsage = Metric("gen_ai.client.token.usage", "{token}", "Number of input and output tokens used.", tokensPerCall)

    val tokenType: AttributeKey<String> = AttributeKey.stringKey("gen_ai.token.type")
}

/** Kait's own metrics, the same under every [GenAiMetricNames]. */
private object KaitMetrics {
    // By the general naming rules of OpenTelemetry: a namespace, a plural noun for a counter, its unit in braces.
    val refusals = Metric("kait.tool.refusals", "{refusal}", "The number of tool calls that a check, a person or a limit refused before they ran.")
    val refusalReason: AttributeKey<String> = AttributeKey.stringKey("kait.tool.refusal.reason")
}

private fun Meter.seconds(metric: Metric): DoubleHistogram = histogramBuilder(metric.name)
    .setUnit(metric.unit)
    .setDescription(metric.description)
    .setExplicitBucketBoundariesAdvice(metric.boundaries)
    .build()

private fun Meter.counts(metric: Metric): LongHistogram = histogramBuilder(metric.name)
    .ofLongs()
    .setUnit(metric.unit)
    .setDescription(metric.description)
    .setExplicitBucketBoundariesAdvice(metric.boundaries.map(Double::toLong))
    .build()

private fun Meter.counter(metric: Metric): LongCounter =
    counterBuilder(metric.name).setUnit(metric.unit).setDescription(metric.description).build()

/** Records what happened under the names of one [GenAiMetricNames]. */
private interface Measurements {
    fun modelCall(call: ModelCallRecord)

    fun toolCall(call: ToolCallRecord)

    fun run(duration: Duration, modelCalls: Long, toolCalls: Long, errorType: String?)
}

private class CurrentMeasurements(meter: Meter, private val chat: Attributes, private val agentName: String) : Measurements {
    private val modelCallDuration = meter.seconds(CurrentMetrics.modelCallDuration)
    private val inputTokens = meter.counter(CurrentMetrics.inputTokens)
    private val outputTokens = meter.counter(CurrentMetrics.outputTokens)
    private val inputTokensPerCall = meter.counts(CurrentMetrics.inputTokensPerCall)
    private val outputTokensPerCall = meter.counts(CurrentMetrics.outputTokensPerCall)
    private val toolCallDuration = meter.seconds(CurrentMetrics.toolCallDuration)
    private val runDuration = meter.seconds(CurrentMetrics.runDuration)
    private val runModelCalls = meter.counts(CurrentMetrics.runModelCalls)
    private val runToolCalls = meter.counts(CurrentMetrics.runToolCalls)

    // Kait's usage does not say of which modality the tokens are.
    private val tokens: Attributes = chat.toBuilder().put(CurrentMetrics.tokenModality, "unknown").build()
    private val invocation: Attributes = Attributes.of(OPERATION, "invoke_agent", AGENT, agentName)

    override fun modelCall(call: ModelCallRecord) {
        val attributes = chat.withError(call.error?.let(::errorType))
        modelCallDuration.record(call.duration.inSeconds(), attributes)
        call.usage?.let { usage ->
            inputTokens.addTokens(usage.inputTokens)
            outputTokens.addTokens(usage.outputTokens)
            inputTokensPerCall.record(usage.inputTokens.toLong(), attributes)
            outputTokensPerCall.record(usage.outputTokens.toLong(), attributes)
        }
    }

    override fun toolCall(call: ToolCallRecord) {
        val attributes = ofTool(agentName, call.name).put(TOOL_OUTCOME, call.outcome.name).build()
        toolCallDuration.record(call.duration.inSeconds(), attributes.withError(toolErrorType(call)))
    }

    override fun run(duration: Duration, modelCalls: Long, toolCalls: Long, errorType: String?) {
        runDuration.record(duration.inSeconds(), invocation.withError(errorType))
        runModelCalls.record(modelCalls, invocation)
        runToolCalls.record(toolCalls, invocation)
    }

    // The convention allows only strictly positive contributions.
    private fun LongCounter.addTokens(count: Int) {
        if (count > 0) add(count.toLong(), tokens)
    }
}

private class OlderMeasurements(meter: Meter, private val chat: Attributes, provider: String) : Measurements {
    private val operationDuration = meter.seconds(OlderMetrics.operationDuration)
    private val tokenUsage = meter.counts(OlderMetrics.tokenUsage)

    private val input: Attributes = chat.toBuilder().put(OlderMetrics.tokenType, "input").build()
    private val output: Attributes = chat.toBuilder().put(OlderMetrics.tokenType, "output").build()
    private val tool: Attributes = Attributes.of(OPERATION, "execute_tool", PROVIDER, provider)

    override fun modelCall(call: ModelCallRecord) {
        operationDuration.record(call.duration.inSeconds(), chat.withError(call.error?.let(::errorType)))
        call.usage?.let { usage ->
            tokenUsage.record(usage.inputTokens.toLong(), input)
            tokenUsage.record(usage.outputTokens.toLong(), output)
        }
    }

    override fun toolCall(call: ToolCallRecord) {
        operationDuration.record(call.duration.inSeconds(), tool.withError(toolErrorType(call)))
    }

    // Version 1.41 has no metric of a run.
    override fun run(duration: Duration, modelCalls: Long, toolCalls: Long, errorType: String?) = Unit
}

internal class OpenTelemetryMetrics(
    meter: Meter,
    provider: String,
    private val agentName: String,
    model: String?,
    names: GenAiMetricNames = GenAiMetricNames.Current,
    private val timeSource: TimeSource = TimeSource.Monotonic,
) : AgentListener<Any?> {
    // Instruments are built at their first use, inside a callback, so that a meter that throws is a listener's failure and
    // never the run's.
    private val measurements by lazy {
        val chat = Attributes.builder().put(OPERATION, "chat").put(PROVIDER, provider)
            .apply { model?.let { put(MODEL, it) } }
            .build()
        when (names) {
            GenAiMetricNames.Current -> CurrentMeasurements(meter, chat, agentName)
            GenAiMetricNames.V1_41 -> OlderMeasurements(meter, chat, provider)
        }
    }
    private val refusals by lazy { meter.counter(KaitMetrics.refusals) }

    // Each run's attributes belong to that run alone, so two runs with one id never share their counts.
    private val runKey = "openTelemetryMetrics:" + UUID.randomUUID()

    override suspend fun onRunStart(context: Any?) {
        currentCoroutineContext()[KaitRun]?.attributes?.computeIfAbsent(runKey) { RunCounts(timeSource.markNow()) }
    }

    override suspend fun onModelCall(call: ModelCallRecord, context: Any?) {
        counts()?.modelCalls?.incrementAndGet()
        measurements.modelCall(call)
    }

    override suspend fun onToolCall(call: ToolCallRecord, context: Any?) {
        counts()?.toolCalls?.incrementAndGet()
        measurements.toolCall(call)
    }

    override suspend fun onToolRefused(refusal: ToolRefusalRecord, context: Any?) {
        refusals.add(1, ofTool(agentName, refusal.name).put(KaitMetrics.refusalReason, refusal.by.name).build())
    }

    override suspend fun onRunEnd(run: RunSummary, context: Any?) {
        val counts = currentCoroutineContext()[KaitRun]?.attributes?.remove(runKey) as? RunCounts ?: return
        val errorType = (run.end as? RunEnd.Failed)?.let { errorType(it.error) }
        measurements.run(counts.startedAt.elapsedNow(), counts.modelCalls.get(), counts.toolCalls.get(), errorType)
    }

    private suspend fun counts(): RunCounts? = currentCoroutineContext()[KaitRun]?.attributes?.get(runKey) as? RunCounts

    private class RunCounts(val startedAt: TimeMark) {
        val modelCalls = AtomicLong()
        val toolCalls = AtomicLong()
    }
}

private fun ofTool(agentName: String, name: String): AttributesBuilder =
    Attributes.builder().put(AGENT, agentName).apply { if (FIXED_NAME.matches(name)) put(TOOL, name) }

private fun Attributes.withError(errorType: String?): Attributes =
    if (errorType == null) this else toBuilder().put(ERROR_TYPE, errorType).build()

private fun Duration.inSeconds(): Double = coerceAtLeast(Duration.ZERO).toDouble(DurationUnit.SECONDS)
