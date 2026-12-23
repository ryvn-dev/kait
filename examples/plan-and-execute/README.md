# Plan-and-execute example

Plan-and-execute written as one plain Kotlin function on Kait's public
API, in [`PlanAndExecute.kt`](src/main/kotlin/dev/ryvn/kait/examples/planexecute/PlanAndExecute.kt).
There is no framework and no strategy type: copy the file and change it.

- A planner agent returns a typed `Plan` through structured output
  (`invokeStructured<Plan>`), with a validator that rejects long plans.
- An executor agent carries out one step at a time with a read tool
  (`check_stock`) and a write tool (`place_order`) guarded by `allow`.
  A denied order never runs; the model is told why.
- When a step fails, the planner replans the remaining steps, at most
  `maxReplans` times.
- The whole strategy runs inside one experimental `runScope { }` on
  the executor agent, under one `withDeadline(timeout)` (default
  120 seconds) and one `withBudget { }`: planner, executor, and
  replans share a single deadline and token ceiling, instead of each
  invoke restarting its own timeout. The planner and executor agents
  therefore set `timeout = null`; the strategy deadline is the bound.
  Expiry throws `KaitTimeoutException`.
- It is an ordinary suspend function: cancelling the caller cancels the
  model call or tool in flight, and nothing runs afterwards.
- It returns a typed `PlanResult` with every step and the total usage.

## Run

```bash
./gradlew :examples:plan-and-execute:run
./gradlew :examples:plan-and-execute:test
```

With `OPENAI_API_KEY` set the agents call OpenAI (default model
`gpt-6-luna`, `OPENAI_MODEL` to override). Without it a scripted
`FakeModel` runs the demo: the first order asks for too many units, is
denied, and the planner replans. The tests use `FakeModel` and need no
network or key.

## Adapting it

- Replace `Store` and the two tools with your own reads and writes; put
  every authorization rule in `allow`, never only in a prompt.
- Change `Plan` and `StepOutcome` to the fields your steps need; the
  JSON schema follows the data classes.
- Use separate models for planner and executor by passing two
  `ChatModel`s, for example a stronger one for planning.
- Tune `maxReplans` and `maxTokens`, or pass `maxCost` and `pricing`
  to `withBudget` to cap spend in money.
- The order tool derives its `idempotencyKey` from the id of the
  restock the shopper works on, the item and the quantity, and the
  store places an order once per key, so a rerun of the same restock
  does not order twice. A new HTTP request or run for that restock
  must pass the same id.
- Tune the whole-strategy bound with `planAndExecute(..., timeout = ...)`;
  it covers planning, every step, and replans together.
