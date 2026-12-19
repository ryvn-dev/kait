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
that endpoint). `PORT` overrides the port and `HOST` the bind
address (default `127.0.0.1`).

## API

- `POST /chat` with `{"message": "..."}` streams Server-Sent
  Events, one JSON object per step: `run_started`, `model_step`,
  `model_responded`, `token`, `tool_started`, `tool_finished`,
  `approval_required`, `approval_decided`, `completed`, `error`
  (with the KAIT code and a generic message). The response carries
  the run's `X-Approval-Token` header. Tokens are the answer; the other events
  are the middle state a frontend renders as a step timeline.
- `GET /runs/{id}` returns the current run snapshot: status
  (`running`, `awaiting_approval`, `completed`, `failed`), what it
  is waiting for, the answer so far, the pending approval, and all
  steps so far. This is the inspect surface: current state without
  replaying events.
- `POST /runs/{id}/approval` with `{"approved": true|false}` and the
  run's `X-Approval-Token` header decides the pending purchase order;
  a missing or wrong token gets `403`. The run is paused inside the
  write tool's `allow` check until a human decides (or the wait
  times out after 110 seconds and counts as denied).

## Delivery semantics

Step events are ordered and best-effort, matching the ReAct loop
that produces them: there is no exactly-once promise. A frontend
that reconnects or misses events reads `GET /runs/{id}` for the
latest snapshot instead of replaying the stream. Answer tokens
ride the same stream; the snapshot's `answer` field holds the
text accumulated so far.

## How it maps to Kait

- `agent.stream(...)` provides tokens and tool lifecycle events.
- `beforeModel`/`afterModel` middleware records each ReAct step.
- The write tool is a `writeTool` with an `allow` check and an
  idempotency key. `allow` denies an out-of-range quantity first,
  then pauses for the human decision, fed by typed per-run context
  (`Agent<RunContext>`); each denial carries its own reason.
  `allow` runs before any `wrapToolCall` middleware, so no
  middleware can skip it.
- No new core concept: the example is ordinary Kotlin around
  today's public API.
