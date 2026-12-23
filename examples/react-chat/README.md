# ReAct chat example

A local demo: a Kotlin Ktor backend integrated with Kait that shows a
ReAct chat with its middle state visible to the frontend: streaming
answer tokens, every model/tool step, and a human approval prompt
before a write tool executes.

## Demo only

This example is not a production server. Do not deploy it or copy
its HTTP layer as is:

- There is no login. Anyone who can reach the port can start runs
  and read a run's snapshot if they know its id.
- The server binds to `127.0.0.1` by default. Setting `HOST` to
  another address exposes the unauthenticated API to that network.
- Requests whose `Host` header is not `localhost`, `127.0.0.1` or
  `[::1]` with the server's port get `403`, so a web page that
  points its own domain at your machine (DNS rebinding) cannot use
  the API. `ALLOWED_HOSTS` (comma-separated `host:port` values)
  replaces that list, for example when `HOST` is set.
- The approval endpoint only checks a per-run random token. The
  token is sent to the client that started the run, in the
  `X-Approval-Token` response header of `POST /chat`, and never
  appears in events or snapshots. A real application checks the
  authenticated user instead.
- Runs live in memory. A finished run stays readable for 5 minutes,
  then it is removed; there is no limit on the number of running
  runs and nothing survives a restart.
- A run keeps going after the client disconnects, so an approved
  order still executes.
- Errors reach the client as a generic message plus the KAIT code
  when there is one; details go to the server's standard error.
- Tool results go to the model only. The browser's `tool_finished`
  event carries the outcome, `isError`, and the result's length
  (`resultChars`), never the result text.

## Run

```bash
./gradlew :examples:react-chat:run
```

Open http://localhost:8080 and try:

> check sales and order more chicken

Without `OPENAI_API_KEY` an offline scripted model drives the demo:
it calls `get_sales`, then requests approval for
`create_purchase_order`. Approve or deny in the UI; a denied order
never executes, and the model sees why (`a human declined the
order`, or `quantity must be between 1 and 500` before any human is
asked). With a key set, the same agent runs on OpenAI
(default model `gpt-6-luna`, `OPENAI_MODEL` to override,
`KAIT_API=responses` for the Responses API when a key grants only
that endpoint). `PORT` overrides the port, `HOST` the bind
address (default `127.0.0.1`), and `ALLOWED_HOSTS` the accepted
`Host` headers.

## API

- `POST /chat` with `{"message": "..."}` streams Server-Sent
  Events, one JSON object per step: `run_started`, `model_step`,
  `model_responded`, `token`, `tool_started`, `tool_finished`,
  `approval_required`, `approval_decided`, `tokens_truncated`,
  `completed`, `error` (with the KAIT code and a generic message).
  Each event's SSE `id` is its index in the run's log. The response
  carries the run's `X-Approval-Token` header. Tokens are the answer;
  the other events are the middle state a frontend renders as a step
  timeline.
- `GET /runs/{id}/events?from=N` streams the same events again,
  starting at index `N` (default `0`), and ends after the run's last
  event.
- `GET /runs/{id}` returns the current run snapshot: status
  (`running`, `awaiting_approval`, `completed`, `failed`), what it
  is waiting for, the answer so far, the pending approvals (each
  with its `approvalId`), and all steps so far. This is the inspect surface: current state without
  replaying events.
- `POST /runs/{id}/approvals/{approvalId}` with
  `{"approved": true|false}` and the run's `X-Approval-Token` header
  decides one pending purchase order; a missing or wrong token gets
  `403`. The `approvalId` comes from the `approval_required` event or
  the snapshot. When the model orders several things in parallel,
  each call waits for its own decision. The call is paused inside the
  write tool's `allow` check until a human decides (or the wait
  times out after 110 seconds and counts as denied). Exactly one
  outcome wins: `200` means your decision was applied; `409` means
  the approval was unknown, already decided, or had timed out, and
  your decision changed nothing.

## Delivery semantics

Each run keeps an append-only event log, and every stream reads it
from its own index, so a slow client gets every event in order and
always gets the final `completed` or `error`. A client that
disconnects resumes with `GET /runs/{id}/events?from=<last id + 1>`
while the run is still in memory. To bound memory, a run logs at
most 5,000 events before it stops logging answer tokens; it then
sends one `tokens_truncated` event, and the snapshot's `answer`
field still holds the whole text. All other events are always
logged.

## How it maps to Kait

- `agent.stream(...)` provides tokens and tool lifecycle events.
- `beforeModel`/`afterModel` middleware records each ReAct step.
- With a key set, all runs share one OpenAI model and its HTTP
  client, which the app closes when it stops.
- The write tool is a `writeTool` with an `allow` check and an
  idempotency key made of the store, the item and the day, so the same
  order asked again in a new chat message has the same key. `allow`
  denies an out-of-range quantity first, then pauses for the human
  decision, fed by typed per-run context (`Agent<RunContext>`); each
  denial carries its own reason.
  `allow` runs before any `wrapToolCall` middleware, so no
  middleware can skip it.
- No new core concept: the example is ordinary Kotlin around
  today's public API.

## Snapshot prototype readout

The snapshot also carries an `inspect` object — where the run is,
why, what it waits for, the last result, and round/model/tool/
pending-approval counts — and `POST /chat` returns the run id in `X-Run-Id` so the
frontend can poll `GET /runs/{id}` and render current state
without reducing the event stream. The timeline still reads the
run's event log; tokens still ride the stream.

What this prototype shows and what it does not:

- The frontend renders progress from the snapshot alone; no
  event-reduction logic is needed for current state.
- Latest-state conflation is acceptable for `inspect` (owner
  ruling: ordered steps plus latest snapshot, not exactly-once).
  A refreshed frontend recovers current state from one snapshot
  read; it replays the log with `?from=N` only if it wants the
  timeline back.
- The example still reconstructs `inspect` itself, from stream
  events plus `beforeModel`/`afterModel` hooks. Core exposes no
  run handle or snapshot today, so every application that wants
  this state writes the same reduction. That duplication — not
  the field list — is the evidence for a future core snapshot.
- Public-safe fields are the application's choice: this demo
  exposes tool arguments in steps because it is a local demo, and
  summarizes tool results as outcome and length. A real API should expose names, counts, waiting
  reason, and approval state by default, like the built-in Ktor
  SSE routes hide tool payloads.
