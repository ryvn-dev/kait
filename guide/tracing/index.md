# Tracing with OpenTelemetry

> Kait 0.4.0-alpha.1. All pages: https://ryvn-dev.github.io/kait/llms.txt

`kait-otel` (experimental) reports each run to an OpenTelemetry `Tracer` as spans that carry no content, and to a `Meter`
as [metrics](#metrics). Add
`implementation("io.github.ryvn-dev:kait-otel:$kaitVersion")`, at the version of your other Kait modules.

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

### The `kait-otel` module

> **Note:** It is on Maven Central from 0.3.0-alpha.1.

It brings the OpenTelemetry API only. Your application sets up the SDK and the exporter, and a BOM of OpenTelemetry in
your build decides the version of all three.

### The names you pass

`provider` and `agentName` name spans, so they are fixed names of 1 to 128 ASCII letters, digits, `_`, `.` or `-`, never
a user's text or an id. `model` is optional. It is the id your chat model is built with, at most 200 characters and no
control characters. Kait does not read it from the model, so without it the spans name no model.

## At a glance

| To | Remember |
|---|---|
| [Choose the names](#the-names-you-pass) | Pass fixed names, never a user's text or an id. |
| [Read the spans](#what-you-see) | One span per run, per model call, and per tool call that passed its check. |
| [Find a failure](#how-a-failure-shows) | A failure sets the span's status to ERROR, and `error.type`. |
| [Know what stays out](#what-is-never-exported) | Prompts, replies, tool arguments and results stay out. Tool names are exported. |
| [Fill a dashboard](#metrics) | Add `openTelemetryMetrics`: calls, durations, tokens, error rates and runs. |
| [Know the limits](#what-to-expect) | The listener only observes: do not use the spans as an audit record. |

## What you see

| Span | Kind | One per | Attributes |
|---|---|---|---|
| `invoke_agent booking-agent` | INTERNAL | run | `gen_ai.operation.name`, `gen_ai.agent.name`, and, when the run ends, its totals in `gen_ai.usage.input_tokens` and `gen_ai.usage.output_tokens` if the provider reports usage |
| `chat gpt-6-luna`, or `chat` without a `model` | CLIENT | model call, its retries inside it | `gen_ai.operation.name`, `gen_ai.provider.name`, `gen_ai.request.model` when you pass `model`, `gen_ai.response.finish_reasons` (`stop`, `tool_calls`, `length` or `content_filter`) unless Kait does not know the reason, `gen_ai.usage.input_tokens` and `gen_ai.usage.output_tokens` when the provider reports usage, `kait.provider.attempts` |
| `execute_tool search_hotels` | INTERNAL | tool call that passed its check | `gen_ai.operation.name`, `gen_ai.agent.name`, `gen_ai.tool.name`, `kait.tool.outcome` |

> **Note:** The `gen_ai` names follow the OpenTelemetry semantic conventions for generative AI. The conventions are
> still in development, so the names may change.

`chat` and `execute_tool` are children of the run's span.

### How a failure shows

A failure sets the span's status to ERROR. It sets `error.type` to the [KAIT code](https://ryvn-dev.github.io/kait/errors/index.md), the exception's class
name, or the outcome of a tool call that returned an error result. A cancelled run, and a tool call its caller
cancelled, keep the status unset. For a write that was cut off, `kait.tool.outcome` still says `Unknown`.

## What is never exported

Kait never exports prompts, replies, tool arguments or results, error messages, or the ids of runs, conversations and
tool calls. The conventions list `gen_ai.conversation.id` and `gen_ai.tool.call.id`. Kait leaves them out on purpose.

Tool names are exported. If you [import tools](https://ryvn-dev.github.io/kait/guide/tools/index.md#mcp-tools-experimental) from an MCP server you do not control,
wrap the listener and skip `onToolCall` for names you did not choose.

## What to expect

- The run's span starts under the OpenTelemetry context that is
  current where you call the agent, so it joins your request's trace.
  It is not made current: spans your tools start, and agents they
  call, are not its children.
- A tool call refused before it runs (an unknown tool, arguments that
  do not parse, a denied `allow` check) has no span.
- Child spans are written when the call ends, from its measured
  duration, so their times are approximate.
- The listener only observes. A tracer that throws does not change the run (see
  [run observability](https://ryvn-dev.github.io/kait/production/index.md#run-observability)).

> **Warning:** Spans an exporter loses are lost: do not use them as an audit record.

### A run that pauses

A run that [pauses for approval](https://ryvn-dev.github.io/kait/approval-in-the-loop/index.md) ends its span at the pause with
`kait.segment.incomplete = true`. The resumed part has no run span. Its calls are reported under the context current
then. A [delegation](https://ryvn-dev.github.io/kait/guide/delegation/index.md) that pauses has no span at the pause. It has one `execute_tool` span when it ends,
for the time it took in the last resume.

## Metrics

`openTelemetryMetrics` (experimental) is a second listener. Use it alone, or beside `openTelemetryListener` in a
`listenerMiddleware` of its own. It takes a `Meter` and the same [names](#the-names-you-pass).

```kotlin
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
```

| Metric | Instrument, unit | Recorded | Attributes |
|---|---|---|---|
| `gen_ai.client.inference.duration` | histogram, `s` | once per model call, its retries inside it | `gen_ai.operation.name`, `gen_ai.provider.name`, `gen_ai.request.model` when you pass `model`, `error.type` on a failure |
| `gen_ai.client.inference.usage.input_tokens`, `gen_ai.client.inference.usage.output_tokens` | counter, `{token}` | the tokens of a model call, when the provider reports them | those of the model call without `error.type`, and `gen_ai.token.modality`, always `unknown` |
| `gen_ai.client.inference.operation.input_tokens`, `gen_ai.client.inference.operation.output_tokens` | histogram, `{token}` | the same tokens, once per model call whose provider reports them | those of the model call |
| `gen_ai.execute_tool.duration` | histogram, `s` | once per tool call that has a span | `gen_ai.agent.name`, `gen_ai.tool.name`, `kait.tool.outcome`, `error.type` on a failure |
| `gen_ai.invoke_agent.duration` | histogram, `s` | once per run that ended | `gen_ai.operation.name`, `gen_ai.agent.name`, `error.type` on a failure |
| `gen_ai.invoke_agent.inference_calls`, `gen_ai.invoke_agent.tool_calls` | histogram, `{inference_call}` and `{tool_call}` | once per run that ended: how many model calls and tool calls it made | `gen_ai.operation.name`, `gen_ai.agent.name` |
| `kait.tool.refusals` | counter, `{refusal}` | once per tool call that a check, a person or a limit refused before it ran | `gen_ai.agent.name`, `gen_ai.tool.name`, `kait.tool.refusal.reason` |

A histogram also counts, so the number of calls and the share that failed come from the durations: for tools, the count of
`gen_ai.execute_tool.duration` with an `error.type` over the count of all. Read total tokens from the two counters, and how
large single calls are from the two token histograms. A call whose provider reports no usage is in neither, not even as 0.

> **Note:** The `gen_ai` names, units and bucket boundaries follow release v0.1.0 of the OpenTelemetry semantic conventions
> for generative AI. The conventions are still in development, so the names may change.

- `error.type` has the values it has [on a span](#how-a-failure-shows). A cancelled run has none.
- No attribute holds a prompt, a reply, a tool's arguments or result, an error message, or the id of a run, conversation
  or call. A tool name that is not 1 to 128 ASCII letters, digits, `_`, `.` or `-` is left off, and the call is still
  measured.
- `kait.tool.refusals` is Kait's own: the conventions have no name for it. The reason is `Check` when an `allow` check or a
  `restrictTools` rule denied the call, `Approval` when a person rejected it or its approval expired, and `Limit` when it
  was over a `limitTotal` or a `toolCallLimitMiddleware`. A call over a limit is in `gen_ai.execute_tool.duration` too when
  it reached the listener, with the outcome `Rejected`. Calls to an unknown tool, or with arguments that do not parse, are
  in neither.
- A run that [pauses for approval](https://ryvn-dev.github.io/kait/approval-in-the-loop/index.md) records its model and tool calls, before the pause and after
  it, and none of the three `gen_ai.invoke_agent` metrics.
- A model call that a middleware makes itself with `KaitRun.callModel` is not recorded, and neither are its tokens. Nor is
  a model call that the cancellation of its run cut off.
- A meter that throws does not change the run.

### A dashboard built for the older names

The conventions named these metrics differently up to version 1.41 of the OpenTelemetry semantic conventions. For a
dashboard that reads those names, pass `names = GenAiMetricNames.V1_41` to `openTelemetryMetrics`. A listener records under
the current names or the older ones, never under both.

| Current name | Older name |
|---|---|
| `gen_ai.client.inference.duration` | `gen_ai.client.operation.duration` with `gen_ai.operation.name` = `chat` |
| `gen_ai.execute_tool.duration` | `gen_ai.client.operation.duration` with `gen_ai.operation.name` = `execute_tool` |
| `gen_ai.client.inference.operation.input_tokens` | `gen_ai.client.token.usage` with `gen_ai.token.type` = `input` |
| `gen_ai.client.inference.operation.output_tokens` | `gen_ai.client.token.usage` with `gen_ai.token.type` = `output` |
| `gen_ai.client.inference.usage.input_tokens`, `gen_ai.client.inference.usage.output_tokens` | not recorded; the sum of `gen_ai.client.token.usage` has the same tokens |
| `gen_ai.invoke_agent.duration`, `gen_ai.invoke_agent.inference_calls`, `gen_ai.invoke_agent.tool_calls` | not recorded |
| `kait.tool.refusals` | `kait.tool.refusals`, unchanged |

Both older metrics are histograms, in `s` and `{token}`, with `gen_ai.operation.name` and `gen_ai.provider.name`, and for a
model call `gen_ai.request.model` when you pass `model`. A duration has `error.type` on a failure. A tool call has neither
the tool's name nor its outcome there, so the older names do not tell you which tool is slow or fails.
