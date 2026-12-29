package dev.ryvn.kait.docs.guide.tracing

import dev.ryvn.kait.Agent
import dev.ryvn.kait.ChatModel
import dev.ryvn.kait.ExperimentalKaitApi
import dev.ryvn.kait.core.createAgent
import dev.ryvn.kait.middleware.listenerMiddleware
import dev.ryvn.kait.otel.openTelemetryListener
import dev.ryvn.kait.otel.openTelemetryMetrics
import io.opentelemetry.api.OpenTelemetry

// region traced-agent
@OptIn(ExperimentalKaitApi::class)
fun tracedAgent(model: ChatModel, openTelemetry: OpenTelemetry): Agent<Unit> = createAgent {
    this.model = model
    middleware {
        // First, so that it wraps the middleware below it.
        use(
            listenerMiddleware(
                openTelemetryListener(
                    tracer = openTelemetry.getTracer("booking-service"),
                    provider = "openai",
                    agentName = "booking-agent",
                    model = "gpt-6-luna",
                ),
            ),
        )
    }
}
// endregion

// region measured-agent
@OptIn(ExperimentalKaitApi::class)
fun measuredAgent(model: ChatModel, openTelemetry: OpenTelemetry): Agent<Unit> = createAgent {
    this.model = model
    middleware {
        use(
            listenerMiddleware(
                openTelemetryMetrics(
                    meter = openTelemetry.getMeter("booking-service"),
                    provider = "openai",
                    agentName = "booking-agent",
                    model = "gpt-6-luna",
                ),
            ),
        )
    }
}
// endregion
