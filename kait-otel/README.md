# kait-otel

Experimental: any of it may change in a minor release, and it needs an opt-in to `ExperimentalKaitApi`.

Reports a Kait agent to OpenTelemetry: one span per run, model call and tool call, with names, token counts and outcomes,
and metrics of the same with a second listener, never prompts, arguments, results or ids.

## Add it

At the version of your other Kait modules. It is on Maven Central from 0.3.0-alpha.1 and is not part of `kait`.

<!-- illustrative: Gradle dependency block; versions come from the release, not from a compiled source. -->
```kotlin
dependencies {
    implementation("io.github.ryvn-dev:kait:$kaitVersion")
    implementation("io.github.ryvn-dev:kait-otel:$kaitVersion")
}
```

It brings `kait-middleware` and the OpenTelemetry API 1.69.1. The SDK and the exporter are your application's; a newer 1.x
of the API in your build is fine.

## Smallest use

<!-- snippet: examples/doc-snippets/src/test/kotlin/dev/ryvn/kait/docs/guide/tracing/Tracing.kt#traced-agent -->
```kotlin
import dev.ryvn.kait.Agent
import dev.ryvn.kait.ChatModel
import dev.ryvn.kait.ExperimentalKaitApi
import dev.ryvn.kait.core.createAgent
import dev.ryvn.kait.middleware.listenerMiddleware
import dev.ryvn.kait.otel.openTelemetryListener
import io.opentelemetry.api.OpenTelemetry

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
```

For metrics, pass `openTelemetryMetrics(meter, provider, agentName, model)` to a `listenerMiddleware`.
For a dashboard built for the older metric names, also pass `names = GenAiMetricNames.V1_41`.

The spans, the metrics, their attributes and what they leave out: [Tracing with OpenTelemetry](../docs/guide/tracing.md).
