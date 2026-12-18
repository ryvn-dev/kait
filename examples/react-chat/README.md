# ReAct chat example

A Kotlin Ktor backend integrated with Kait, exposing a ChatGPT-like
ReAct chat API with the middle state visible to the frontend:
streaming answer tokens, every model/tool step, and a human
approval prompt before a write tool executes.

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
that endpoint). `PORT` overrides the port.

## API

- `POST /chat` with `{"message": "..."}` streams Server-Sent
  Events, one JSON object per step: `run_started`, `model_step`,
  `model_responded`, `token`, `tool_started`, `tool_finished`,
  `approval_required`, `approval_decided`, `completed`, `error`
  (with the KAIT code). Tokens are the answer; the other events
  are the middle state a frontend renders as a step timeline.
- `GET /runs/{id}` returns the current run snapshot: status
  (`running`, `awaiting_approval`, `completed`, `failed`), what it
  is waiting for, the answer so far, the pending approval, and all
  steps so far. This is the inspect surface: current state without
  replaying events.
- `POST /runs/{id}/approval` with `{"approved": true|false}`
  decides the pending purchase order. The run is paused inside the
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
