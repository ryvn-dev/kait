# Streamed events

`agent.stream(...)` returns a cold `Flow<AgentEvent>`. Collecting it starts one run, and collecting it again starts
another run.

## At a glance

| Part | What it covers |
|---|---|
| [The events](#the-events) | `Token`, `ToolStarted`, `ToolFinished`, `Custom` and `Completed` |
| [When `ToolFinished` is sent](#when-toolfinished-is-sent) | Which stream tells the end of a call, and when none does |
| [A cancelled stream](#a-cancelled-stream) | Which writes did not start, and which may have taken effect |
| [The envelope](#the-envelope) | `runId`, `eventId`, `sequence` and `schemaVersion` |
| [Ordering](#ordering) | What arrives in order, and what may interleave |
| [Events from a run scope](#events-from-a-run-scope) | What the `events` collector of `runScope` gets |
| [De-duplicating and resuming](#de-duplicating-and-resuming) | Repeated events, lost events, and a client that reconnects |
| [`RunRegistry`](#starting-a-run-once-and-observing-it) | One run that several observers watch, also over HTTP |
| [Encoding and schema versions](#encoding-and-schema-versions) | The JSON form of an event, and old payloads |

## The events

The events are:

- `Token`: a text delta.
- `ToolStarted`.
- `ToolFinished`: exactly one terminal event per tool call, with its `ToolCallOutcome`, while the collector keeps
  collecting. Tool failures arrive as `ToolFinished(isError = true)`.
- The experimental `Custom`: a third-party type/payload pair. The core does not emit it yet.
- `Completed`: the final text, usage, and `finishReason`. Check `finishReason` for `Length` truncation.

A failed run throws a typed `KaitException` from the flow instead of emitting `Completed`.

## When `ToolFinished` is sent

Where an execution store records how a call ended, as in a turn's stream, its `ToolFinished` is sent after that end was
recorded. When the store did not take the end, the outcome of a write or of a call with a step of its own is `Unknown`,
though the handler had returned (`CancelledBeforeRecordTest`). An `AgentListener` hears of the call just before the
stream does, with the same outcome (`SettlementProductTest`).

### A call to a child agent

A call to a child agent has ended once the parent's run holds how. When the child waits for a person, or it stops and
the turn stays open for a `resume`, that stream has the call's `ToolStarted` and no `ToolFinished`. The `resume` in
which the call ends sends both.

### A run another worker moved on

Nor has a call ended here when another worker moved the run on before this one called the handler, as when two processes
`resume` one turn. That stream has the call's `ToolStarted` and no `ToolFinished`, an `AgentListener` is not called, and
the stream throws KAIT-E126 with reason `StaleVersion` or `RunFinished`. The worker that has the run tells how the call
ends (`SettlementProductTest`, `KilledWorkerTest`).

### A call whose end is kept in a step of its own

A call whose end is kept in a step of its own, a write of a turn or one that a person denied, is told once, by the
stream in which it ended. A `resume` that reads its end back from the step gives the result to the model only. Its
stream has no `ToolStarted` or `ToolFinished` of that call, and an `AgentListener` is not called. So neither hears of
that end when the process stops after the store took it and before it was told, or when an operator reconciles a step.
The store holds the end: read the step with `loadRun`, or the run's record. Any other call that a `resume` makes again,
such as a read, is told again.

## A cancelled stream

Cancelling the collection cancels the run, and no event reaches the cancelled collector after that. A tool call still
running gets its outcome (`Unknown` for a started write, `Cancelled` for a read), but its `ToolFinished` is never
delivered, and `afterAgent` sees `RunEnd.Cancelled`.

A write tool's `ToolStarted` is handed to the collector before the write starts. The run waits until the collector's
emit for that event returns. When the collector is cancelled first, the write never starts (neither its `allow` check
nor its handler runs). Events of read tools are buffered and not waited for.

In a cancelled stream, therefore:

- A write tool call with no `ToolStarted` did not start.

> **Warning:** A `ToolStarted` without a `ToolFinished` is `Unknown`: the write may have taken effect, or may never have
> reached its handler. Reconcile it by its idempotency key.

### Which coroutine the wait is for

The wait is for the coroutine that collects `agent.stream(...)`. An operator that buffers or moves collection to another
coroutine before your code (`buffer`, `conflate`, `flowOn`, `produceIn`, `shareIn`) is that collector, so an event it
holds can still be lost when you cancel. On the kait-ktor SSE route the route is the collector. There a write starts
after its `ToolStarted` was written to the response, which does not show that the client read it.

## The envelope

Every event a stream emits carries four envelope fields.

| Field | Meaning |
|---|---|
| `runId` | Id of the run that emitted the event. One stream, one run id; only a child agent's events, inside its parent's stream, carry the child's. |
| `eventId` | `"$runId:$sequence"`, unique within one stream. |
| `sequence` | Position of the event among those of its `runId` in this stream, starting at 0, increasing by 1 per event. |
| `schemaVersion` | Event payload schema version. Current version is 2. |

> **Note:** On `AgentEvent` they are experimental, like the `encodeAgentEvent` / `decodeAgentEvent` codec that writes
> them, so reading them needs `@OptIn(ExperimentalKaitApi::class)`.

The kait-ktor SSE payloads and the `POST` response carry them as plain JSON fields. Those wire fields, `runId`,
`eventId`, `sequence` and `schemaVersion`, are experimental like their Kotlin counterparts: they may change in any
release.

Events constructed by hand, outside a stream, have empty ids, sequence 0, and schema version 2 until a stream stamps them.
The envelope fields are body properties, not constructor parameters, so they do not take part in `equals`/`hashCode` of
the event classes.

## Ordering

Within one stream, events arrive in sequence order. The producer stamps each event as it is emitted, including the final
`Completed`. Token text is in model order. With the experimental `streamOnlyAcceptedText`, it is held until `afterModel`
accepts the answer.

Tool events for parallel read tools may interleave, but each `ToolStarted` still precedes its own `ToolFinished`, and
sequence numbers reflect emission order, not start order. There is no ordering guarantee across different runs or
different streams.

## Events from a run scope

Each snippet from here to the end of the page shows the imports that the ones above it do not.

An experimental `runScope` returns its block's value, not a flow. To receive what its ports do as they do it, pass
`events`:

<!-- snippet: examples/doc-snippets/src/test/kotlin/dev/ryvn/kait/docs/runs/RunScopeEvents.kt#scope-events -->
```kotlin
@file:OptIn(ExperimentalKaitApi::class)

import dev.ryvn.kait.ExperimentalKaitApi
import dev.ryvn.kait.Message
import dev.ryvn.kait.ModelPortRequest
import dev.ryvn.kait.runScope
import kotlinx.coroutines.flow.toList

return agent.runScope(events = { event -> send(event) }) {
    model.stream(ModelPortRequest(listOf(Message.User("Draft a launch note."))))
        .toList()
        .joinToString("") { it.textDelta }
}
```

The collector gets:

- `ToolStarted` and `ToolFinished` for every `tools.call`, rejected calls included, as in a stream.
- `Token` for each text delta of a `model.stream` call, or, with `streamOnlyAcceptedText`, the accepted text once
  `afterModel` accepts it. `model.complete` sends no tokens.
- The envelope of a stream: the run id of the scope `runScope` opened, which child scopes keep, and one gapless
  `sequence` from 0.
- No terminal event. There is no `Completed`, and the block's return or exception ends the scope.

The collector runs inline, one event at a time, in sequence order, and an exception it throws fails the port call that
sent the event. Nested `invoke` runs, `callAfterApproval` and `KaitRun.callModel` send nothing to it.

## De-duplicating and resuming

A plain `agent.stream(...)` does not replay.

> **Warning:** If a client disconnects, collecting again starts a new run with a new run id, and its tools may run
> again. Do not treat re-collection as resuming a transaction.

To watch one run from several places, or to reconnect to it, start it once in an experimental `RunRegistry` (see
[Starting a run once and observing it](#starting-a-run-once-and-observing-it)).

A client that keeps its own log can use the envelope in these ways:

### Repeated events

De-duplicate on `eventId` (equivalently `runId` + `sequence`) within one stream. The same event delivered twice by your
transport has the same id, and two different events of one stream never share one. A resumed turn, its child runs and a
run scope opened again under the same run id count from 0 again.

> **Warning:** Keep the list of seen ids for each stream, or clear it when you start a resume, or you drop new events as
> repeats.

Observers of one `RunRegistry` run read the same events with the same ids, even after they reconnect.

### Lost events

Detect loss inside one stream. A gap in `sequence` means events were dropped between producer and client. A plain stream
cannot send the missing ones again, but an experimental `RunRegistry` can while it still keeps them. The run's final
text is in `Completed`, and conversation history, when a checkpointer is configured, holds the committed turn.

### Other records

Correlate with other records. `runId` matches the run id in results, errors, and listener records for the same run.

### The same fields over HTTP

Over HTTP, `kait-ktor` sends the same fields in each SSE payload (`token`, `tool_started`, `tool_finished`, `custom`,
`completed`), plus heartbeat comments and one terminal `error` event on failure. Tool arguments and results are hidden
in SSE unless `exposeToolPayloads = true`. On the `kaitAgent` chat routes a disconnect cancels the run and the client
cannot reconnect to it. For the error event shape, see [Ktor error mapping](ktor-errors.md).

## Starting a run once and observing it

> **Note:** `RunRegistry` is experimental.

It runs each turn once under a run id you choose and lets any number of observers watch it by that id. Observing never
runs anything.

`kaitRuns` serves a registry over HTTP:

<!-- snippet: examples/doc-snippets/src/test/kotlin/dev/ryvn/kait/docs/runs/RunObservation.kt#run-routes -->
```kotlin
import dev.ryvn.kait.RunRegistry
import dev.ryvn.kait.ktor.Kait
import dev.ryvn.kait.ktor.kaitRuns
import io.ktor.server.application.ApplicationStopping
import io.ktor.server.application.install
import io.ktor.server.auth.UserIdPrincipal
import io.ktor.server.auth.authenticate
import io.ktor.server.auth.principal
import io.ktor.server.routing.routing
import kotlinx.coroutines.runBlocking
import kotlin.time.Duration.Companion.minutes
import kotlin.time.Duration.Companion.seconds

install(Kait) {
    principalId = { call -> call.principal<UserIdPrincipal>()?.name }
}
val runs = RunRegistry(agent, scope = this, maxEventsPerRun = 1024, retention = 5.minutes)
monitor.subscribe(ApplicationStopping) { runBlocking { runs.close(grace = 10.seconds) } }
routing {
    authenticate {
        kaitRuns(
            runs,
            context = { call -> Traveller(requireNotNull(call.principal<UserIdPrincipal>()).name) },
            path = "/runs",
        )
    }
}
```

### The run routes

- `POST /runs/{runId}` with the chat body `{"message": ..., "conversationId": ...}` starts the run and answers 202
  `{"runId": ..., "started": true}`. The same request again answers 200 with `"started": false`. A different one answers
  409 `run_conflict`.
- `GET /runs/{runId}/events` streams the run as SSE. Each event has an `id:` line with its sequence. A reconnecting
  `EventSource` sends `Last-Event-ID` and gets the events after it, and `?from=N` starts at sequence N. A gap arrives as
  an `error` event with code KAIT-E128, type `event_gap`. Close the stream on `completed` or `error`.
- Run ids are scoped to the principal, like conversation ids. Another principal's run answers 404, never 403, and the same
  id from another principal starts that principal's own run.
- Payloads carry the scoped id, `runIdFor(principalId, runId)`, or `runIdFor(principalId, runId, tenant)` with the
  plugin's `tenantOf` set. Use that function to call `cancel` from your own route. There is no cancel route, and a
  disconnecting observer never cancels the run.

### `start`

`start(message, context, runId, conversationId)` starts the run in the registry's scope and returns true. The same id
with the same message and conversation id attaches and returns false. A different request under that id throws
`RunStartConflictException` (KAIT-E129, outcome `ConfigurationError`: reusing a run id for another request is misuse).
Only the first start's `context` is used.

`start` suspends so that the run is charged to every `withBudget` scope around it, even after `start` returned, as an
invoke there would be. The `kaitRuns` routes start inside the request, so a `withBudget` around the route applies.
Nothing else passes from the caller: the run has its own id, deadline and provider attempt count, and is not part of a
caller's run scope or durable step (`RunRegistryTest`, `RunObservationTest`).

### `observe`

`observe(runId, fromSequence)` returns the kept events from `fromSequence`, then live ones, and ends after `Completed`.
It returns null for an unknown run. A failed run throws its failure to every observer, after the same events. It first
tells the `WriteCallRecorder` in the observer's context each write the run called, so the `kaitRuns` routes never mark a
failure after a write retryable (`RunObservationTest`).

### `cancel`

The run executes in the registry's scope, not in a caller or an observer. It completes with nobody watching, and an
observer that stops never cancels it. Only `cancel(runId)`, `close`, or cancelling the scope, does. Observers then get
`RunCancelledException` (KAIT-E130, outcome `UnknownOutcome`: tools the run started may have taken effect).

### `close`

`close(grace)` ends the registry for a shutdown. It refuses new runs with `RunCapacityException` (KAIT-E131), waits up
to `grace` (default 10 seconds) for the unfinished ones, then cancels the rest.

> **Warning:** Without it, a server that stops cancels its runs at once, in the middle of a write if one is running.

Keep `grace` below the time your platform waits before it kills the process (`RunRegistryTest`, `RunObservationTest`).

### `maxEventsPerRun`

Each run keeps its last `maxEventsPerRun` events (default 1024). An observer that asks for, or falls behind to, an event
no longer kept gets `RunEventGapException` (KAIT-E128, outcome `BudgetExceeded`: the event limit stopped the observer,
not the run), which names the first missing sequence. Events are never skipped silently.

### `retention` and `maxRuns`

A finished run stays observable, and its id attaches, for `retention` (default 5 minutes). `retention` must be finite.

At most `maxRuns` runs (default 1000) are held. A full registry forgets its oldest finished run first. When every run is
unfinished, it refuses a start with `RunCapacityException` (KAIT-E131, outcome `BudgetExceeded`), and no run started.

### Which run id to choose

The run id goes into the run's events and its default tool idempotency keys, so derive it from the business operation,
such as a booking intent id, as for [durable steps](durable-steps.md). A runtime that implements only the plain `stream`
gets its events renamed to the run id, but its tools do not see it.

### Where the registry lives

The registry lives in one process's memory. For what that does not cover, see
[limitations](limitations.md#runs-and-durability).

## Encoding and schema versions

The experimental `encodeAgentEvent` / `decodeAgentEvent` pair converts an event to and from a JSON envelope:

```json
{"runId":"r1","eventId":"r1:3","sequence":3,"schemaVersion":2,
 "type":"token","text":"Hel"}
```

### `type`

`type` is one of `token`, `tool_started`, `tool_finished`, `custom`, `completed`, with the event's own fields beside the
envelope. An unknown `type` decodes as `AgentEvent.Custom` carrying the whole payload, so a newer producer's event kind
survives an older reader instead of being dropped. An unknown `outcome` of a `tool_finished` decodes as `Unknown`, never
as `Completed`.

### Schema versions

Schema version 1 payloads predate the envelope. They have a `type` and event fields but no `runId`, `eventId`,
`sequence`, or `schemaVersion`. The version 2 reader accepts them and decodes them with empty ids, sequence 0, and
`schemaVersion = 1`, so a stored version 1 log stays readable. Those events cannot be de-duplicated or gap-checked,
because they never had ids.

A payload claiming a schema version above 2 fails loudly, naming the supported versions, rather than being guessed at. A
payload with no `type` field also fails. Encoding always writes schema version 2.
