# Streamed events

`agent.stream(...)` returns a cold `Flow<AgentEvent>`: collecting it
starts one run, and collecting it again starts another run. Events
are `Token` (text delta), `ToolStarted`, `ToolFinished` (exactly one
terminal event per tool call, with its `ToolCallOutcome`), the
experimental `Custom` (a third-party type/payload pair; the core
does not emit it yet), and `Completed` (final text, usage, and
`finishReason` — check it for `Length` truncation). A failed run
throws a typed `KaitException` from the flow instead of emitting
`Completed`; tool failures arrive as `ToolFinished(isError = true)`.

## The envelope

Every event a stream emits carries four envelope fields:

| Field | Meaning |
|---|---|
| `runId` | Id of the run that emitted the event. One stream, one run id. |
| `eventId` | `"$runId:$sequence"`, unique within the run. |
| `sequence` | Position in the run, starting at 0, increasing by 1 per event. |
| `schemaVersion` | Event payload schema version. Current version is 2. |

Events constructed by hand, outside a stream, have empty ids,
sequence 0, and schema version 2 until a stream stamps them. The
envelope fields are body properties, not constructor parameters, so
they do not take part in `equals`/`hashCode` of the event data
classes.

## Ordering

Within one stream, events arrive in sequence order: the producer
stamps each event as it is emitted, including the final `Completed`.
Token text is in model order; with `streamOnlyAcceptedText` it is
held until `afterModel` accepts the answer. Tool events for parallel
read tools may interleave, but each `ToolStarted` still precedes its
own `ToolFinished`, and sequence numbers reflect emission order, not
start order. There is no ordering guarantee across different runs
or different streams.

## De-duplicating and resuming

Kait does not replay a stream. There is no event store and no
resume-by-sequence API: if a client disconnects, collecting again
starts a new run with a new run id, and its tools may run again.
Do not treat re-collection as resuming a transaction.

What the envelope gives a client that keeps its own log:

- De-duplicate on `eventId` (equivalently `runId` + `sequence`).
  The same event delivered twice by your transport has the same id;
  two different events never share one within a run.
- Detect loss inside one run: a gap in `sequence` means events
  were dropped between producer and client. There is no way to ask
  Kait for the missing ones; the run's final text is in
  `Completed`, and conversation history, when a checkpointer is
  configured, holds the committed turn.
- Correlate with other records: `runId` matches the run id in
  results, errors, and listener records for the same run.

Over HTTP, `kait-ktor` sends the same fields in each SSE payload
(`token`, `tool_started`, `tool_finished`, `custom`, `completed`),
plus heartbeat comments and one terminal `error` event on failure.
Tool arguments and results are hidden in SSE unless
`exposeToolPayloads = true`. A disconnect cancels the run; the
client cannot reconnect to it. See
[docs/ktor-errors.md](ktor-errors.md) for the error event shape.

## Encoding and schema versions

The experimental `encodeAgentEvent` / `decodeAgentEvent` pair
converts an event to and from a JSON envelope:

```json
{"runId":"r1","eventId":"r1:3","sequence":3,"schemaVersion":2,
 "type":"token","text":"Hel"}
```

`type` is one of `token`, `tool_started`, `tool_finished`,
`custom`, `completed`, with the event's own fields beside the
envelope. An unknown `type` decodes as `AgentEvent.Custom` carrying
the whole payload, so a newer producer's event kind survives an
older reader instead of being dropped.

Schema version 1 payloads predate the envelope: they have a `type`
and event fields but no `runId`, `eventId`, `sequence`, or
`schemaVersion`. The version 2 reader accepts them and decodes them
with empty ids, sequence 0, and `schemaVersion = 1`, so a stored
version 1 log stays readable; those events cannot be de-duplicated
or gap-checked, because they never had ids. A payload claiming a
schema version above 2 fails loudly, naming the supported versions,
rather than being guessed at. A payload with no `type` field also
fails. Encoding always writes schema version 2.
