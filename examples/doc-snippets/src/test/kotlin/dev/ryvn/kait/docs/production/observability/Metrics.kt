package dev.ryvn.kait.docs.production.observability

import dev.ryvn.kait.Usage
import dev.ryvn.kait.core.createAgent
import dev.ryvn.kait.middleware.AgentListener
import dev.ryvn.kait.middleware.ModelCallRecord
import dev.ryvn.kait.middleware.RunSummary
import dev.ryvn.kait.middleware.ToolCallRecord
import dev.ryvn.kait.middleware.listenerMiddleware
import dev.ryvn.kait.openai.openAi
import kotlin.time.Duration

private val metrics = object {
    fun recordModelCall(duration: Duration, usage: Usage?, failed: Boolean) = Unit
    fun recordToolCall(name: String, duration: Duration, isError: Boolean) = Unit
    fun recordRun(steps: Int, usage: Usage) = Unit
}

// region metrics-listener
class MetricsListener : AgentListener<Unit> {
    override suspend fun onModelCall(call: ModelCallRecord, context: Unit) {
        metrics.recordModelCall(call.duration, call.usage, failed = call.error != null)
    }

    override suspend fun onToolCall(call: ToolCallRecord, context: Unit) {
        metrics.recordToolCall(call.name, call.duration, call.isError)
    }

    override suspend fun onRunEnd(run: RunSummary, context: Unit) {
        metrics.recordRun(run.steps, run.usage)
    }
}

val agent = createAgent {
    model = openAi(model = "gpt-6-luna", apiKey = System.getenv("OPENAI_API_KEY"))
    middleware { use(listenerMiddleware(MetricsListener())) }
}
// endregion
