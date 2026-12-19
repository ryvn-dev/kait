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
- Everything runs inside one `withBudget { }`, so planner and executor
  calls share one token ceiling.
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
- For writes that must not repeat on a rerun, declare an
  `idempotencyKey` on `writeTool`.
- `timeout` bounds each invoke, not the whole function; wrap the call
  in `withTimeoutOrNull` if the whole plan needs a deadline.
