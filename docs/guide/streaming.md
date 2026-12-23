# Streaming

`agent.stream(message)` returns a `Flow<AgentEvent>`: `Token` for each piece of text, `ToolStarted` and
`ToolFinished` around each tool call, and `Completed` at the end of a successful run. Every snippet on this page
compiles in the repository's build; `agent` is an agent from `createAgent { }` as in the
[quickstart](../quickstart.md#your-first-agent).

## Stream tokens and tool events

Stream tokens and tool events as they happen:

<!-- snippet: examples/doc-snippets/src/test/kotlin/dev/ryvn/kait/docs/readme/streaming/Streaming.kt#stream -->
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

`else -> Unit` skips the events this collector does not print, such as `ToolFinished`.

Collecting a stream starts one run; collect it once — a second
collection runs the agent (and its tools) again. Tool events carry
the provider call `id` so parallel calls of one tool can be paired.

`AgentEvent.Completed` carries `text`, `usage` and `finishReason`, and nothing else from `AgentResult`
([what a call returns](../production.md#what-a-call-returns)). The envelope every event carries (`runId`, `eventId`,
`sequence`, `schemaVersion`), ordering and de-duplication: [Streamed events](../events.md).

## When a stream fails

Streaming failure contract: `agent.stream(...)` throws a typed
`KaitException` (for example `ProviderException`, or
`KaitTimeoutException` when the invoke timeout fires) from the flow
if the provider fails, including mid-stream and on a stream that
ends before its terminal marker; `AgentEvent.Completed` is emitted
only on success, and its `finishReason` may be `Length` for
truncated output. Retries never replay a streaming model call after
the first chunk has been emitted — tokens already delivered cannot
be retracted, so a mid-stream failure surfaces instead of
duplicating text. With the experimental `streamOnlyAcceptedText = true` no `Token`
has been emitted while text is held for `afterModel`, so a
mid-stream failure can still retry and only the accepted text is
sent. Exceptions thrown by your collector propagate
as-is and are not retried. Tool errors are `ToolFinished` events
with `isError = true`, not throws, unless `throwOnToolError` is
set.

## Cancellation

Cancelling the collecting coroutine (for example on client
disconnect) cancels the model stream and asks running tools to stop.
A handler stops at its next suspension point: one that blocks its
thread runs on, and a request it already sent can still take effect.
No event reaches the cancelled collector afterwards: a running tool
call's `ToolFinished` is not delivered, so treat a write with a
`ToolStarted` and no `ToolFinished` as `Unknown`. A write tool's
handler starts only after your collector took its `ToolStarted`, so a
write you got no `ToolStarted` for never started
([Streamed events](../events.md));
`afterAgent` hooks still run to completion for cleanup, so keep
them fast. The default provider HTTP client sets no engine request
timeout, so the invoke `timeout` ([defaults](production.md#defaults)) is the governing deadline;
an injected client's own timeouts are yours to configure.

Streaming over HTTP as server-sent events: [Ktor](ktor.md).
