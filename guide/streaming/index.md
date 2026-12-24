# Streaming

> Kait 0.3.0-alpha.1. All pages: https://ryvn-dev.github.io/kait/llms.txt

`agent.stream(message)` returns a `Flow<AgentEvent>`: `Token` for each piece of text, `ToolStarted` and `ToolFinished`
around each tool call, and `Completed` at the end of a successful run. Every snippet on this page compiles in the
repository's build. `agent` is an agent from `createAgent { }` as in the [quickstart](https://ryvn-dev.github.io/kait/quickstart/index.md#your-first-agent).

## Stream tokens and tool events

To print tokens and tool calls as they happen, collect the flow:

```kotlin
import dev.ryvn.kait.AgentEvent

agent.stream("Write a haiku about Kotlin.").collect { event ->
    when (event) {
        is AgentEvent.Token -> print(event.text)
        is AgentEvent.ToolStarted -> println("\n[calling ${event.name}]")
        is AgentEvent.Completed -> println("\n[done: ${event.usage}]")
        else -> Unit
    }
}
```

> **Warning:** Collecting a stream starts one run. Collect it once: a second collection runs the agent (and its tools)
> again.

`else -> Unit` skips the events this collector does not print, such as `ToolFinished`. Tool events carry the provider
call `id`, so that parallel calls of one tool can be paired.

`AgentEvent.Completed` carries `text`, `usage` and `finishReason`, and nothing else from `AgentResult`
([what a call returns](https://ryvn-dev.github.io/kait/production/index.md#what-a-call-returns)). For the envelope every event carries (`runId`, `eventId`,
`sequence`, `schemaVersion`), ordering and de-duplication, see [Streamed events](https://ryvn-dev.github.io/kait/events/index.md).

## At a glance

| To | Remember |
|---|---|
| [Print tokens and tool calls](#stream-tokens-and-tool-events) | Collect a stream once. |
| [Handle a failure](#when-a-stream-fails) | The flow throws a typed `KaitException`. `Completed` is emitted only on success. |
| [Know what is retried](#retries-of-a-stream) | A model call is never replayed after its first chunk has been emitted. |
| [Cancel a stream](#cancellation) | Treat a write with a `ToolStarted` and no `ToolFinished` as `Unknown`. |
| [Bound the time](#cleanup-and-deadlines) | The `timeout` of the invoke is the governing deadline. |
| [Stream over HTTP](#over-http) | The Ktor routes send server-sent events. |

## When a stream fails

If the provider fails, the flow of `agent.stream(...)` throws a typed `KaitException`, for example `ProviderException`, or
`KaitTimeoutException` when the invoke timeout fires. That includes a failure mid-stream and a stream that ends before its
terminal marker. `AgentEvent.Completed` is emitted only on success, and its `finishReason` may be `Length` for truncated
output.

### Retries of a stream

Retries never replay a streaming model call after the first chunk has been emitted. Tokens already delivered cannot be
retracted, so a mid-stream failure surfaces instead of duplicating text.

> **Note:** With the experimental `streamOnlyAcceptedText = true`, no `Token` has been emitted while text is held for
> `afterModel`. A mid-stream failure can then still retry, and only the accepted text is sent.

### Errors of your collector and of tools

Exceptions thrown by your collector propagate as-is and are not retried. Tool errors are `ToolFinished` events with
`isError = true`, not throws, unless `throwOnToolError` is set.

## Cancellation

Cancelling the collecting coroutine (for example on client disconnect) cancels the model stream and asks running tools to
stop. A handler stops at its next suspension point. One that blocks its thread runs on, and a request it already sent can
still take effect.

### A write that was running

No event reaches the cancelled collector afterwards.

> **Warning:** The `ToolFinished` of a running tool call is not delivered, so treat a write with a `ToolStarted` and no
> `ToolFinished` as `Unknown`.

A write tool's handler starts only after your collector took its `ToolStarted`, so a write you got no `ToolStarted` for
never started ([Streamed events](https://ryvn-dev.github.io/kait/events/index.md)).

### Cleanup and deadlines

`afterAgent` hooks still run to completion for cleanup, so keep them fast. The default provider HTTP client sets no
engine request timeout, so the invoke `timeout` ([defaults](https://ryvn-dev.github.io/kait/guide/production/index.md#defaults)) is the governing deadline. An
injected client's own timeouts are yours to configure.

## Over HTTP

To stream over HTTP as server-sent events, see [Ktor](https://ryvn-dev.github.io/kait/guide/ktor/index.md).
