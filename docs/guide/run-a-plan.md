# Run a plan

A recipe: a model writes a plan, and an agent works through it, one turn for each step. A step may write, and it may wait
for a person. `turnStep` (experimental, on a run scope) keeps each of these turns in the execution store, so the same
function called again goes on where the plan stopped, in this process or another one.

## The whole plan

<!-- snippet: examples/doc-snippets/src/test/kotlin/dev/ryvn/kait/docs/guide/plan/RunAPlanTest.kt#plan -->
```kotlin
suspend fun runPlan(planId: String, goal: String, owner: TurnOwner): Turn? = executor.runScope(store, planId) {
    val plan = readStep<List<String>>("plan", 1, boundTo = goal) { planner.invoke(goal).text.lines() }
    for ((i, step) in plan.withIndex()) {
        val turn = turnStep("step-$i", 1, step, owner)
        if (turn !is Turn.Completed) return@runScope turn // it waits for a person, or was stopped
    }
    null // every step is done
}
```

Call it until it returns null:

- It returns `Turn.AwaitingApproval` when a step waits for a person. Record the decision and call it again.
- It throws when a step fails or the process loses its database. Call it again with the same arguments.
- After a restart, call it again with the same arguments. A step that is done is read from the store and asks no model.

`runPlan` is your code, not a part of Kait: the loop is where you add a condition, a replanning or a step that is no turn.

The scope needs an [execution store](../stores.md), and `executor` has to be built with the same one
(`executionStore = store`).

## A person decides

The turn that waits has a run id of its own. Pass that one to `decide`:

<!-- snippet: examples/doc-snippets/src/test/kotlin/dev/ryvn/kait/docs/guide/plan/RunAPlanTest.kt#approve -->
```kotlin
suspend fun approve(planId: String, goal: String, owner: TurnOwner, manager: String): Turn? {
    val turn = runPlan(planId, goal, owner)
    if (turn !is Turn.AwaitingApproval) return turn
    val decisions = turn.approvals.map { ApprovalDecision.approve(it.approvalId, by = manager) }
    executor.decide(turn.runId, owner, *decisions.toTypedArray())
    return runPlan(planId, goal, owner)
}
```

A real application shows `turn.approvals` to a person and calls `decide` in a later request
([Approval by a person](approval.md)).

## What you do not choose

- **No run id for a step.** It follows from the plan's run id, the step's id and its version.
- **No start or resume.** `turnStep` starts the turn, goes on with it or reads its answer, by what is stored.
- **No binding.** A step belongs to its message and its owner. Another message under the same id is refused with KAIT-E133.
  So keep a plan that a model wrote in a `readStep`, as above: asked again, the model may write another one.

## When a write has no known outcome

A process that dies in a write leaves a write nobody knows the outcome of. Kait does not run it again: every later call
throws KAIT-E126 (`StepOutcomeUnknown`), which names the run of the turn and the step. Ask the other system by the write's
idempotency key, record what it says, and go on:

<!-- snippet: examples/doc-snippets/src/test/kotlin/dev/ryvn/kait/docs/guide/plan/RunAPlanTest.kt#unknown -->
```kotlin
suspend fun goOn(planId: String, goal: String, owner: TurnOwner, find: suspend (key: String) -> String?): Turn? {
    while (true) {
        try {
            return runPlan(planId, goal, owner)
        } catch (e: ExecutionConflictException) {
            if (e.reason != ExecutionConflictReason.StepOutcomeUnknown || e.startedHere) throw e
            reconcile(e.runId, e.step!!, find) // e.runId is the run of the turn, not the plan's
        }
    }
}

private suspend fun reconcile(runId: String, step: StepKey, find: suspend (key: String) -> String?) =
    (store as RunLeases).withRunLease(runId) {
        val write = store.loadRun(runId)!!.toolWrites().single { it.step == step }
        val found = find(write.idempotencyKey!!)
        if (found != null) store.reconcileCompleted(runId, step, found) else store.reconcileFailed(runId, step, "It never arrived.")
    }
```

- **Reconcile under the run's lease**, with `withRunLease(runId)`: a step's turn is always run by one worker at a time.
- **Leave a write alone while `startedHere` is true.** This process sent it, and it may still arrive.
- After `reconcileFailed` the model reads that the write failed, and may call the tool again.

## Rules

- **One worker runs a step.** A second one that calls the function at the same time gets KAIT-E126 (`StepRunning`).
- **A step that failed for good stays failed.** The first call throws the failure; later ones throw KAIT-E127, which
  names the writes that took effect. For a new try give the step a new version.
- **A turn read back has its answer and its run id only**, no messages and no usage.
- **A step can run on another agent**: `turnStep(id, version, agent, message, owner)`. That agent needs the same store.
- **The `timeout` of the scope's agent bounds one call of the function**, not the plan. Every turn has the limits of its
  own agent. One plan has at most 64 turn steps; the next is refused with KAIT-E126 (`LimitReached`).
- **A turn step inside a `readStep` or a `durableStep` is refused** (KAIT-E146, KAIT-E254).
- **`stopRun(planId, ...)` stops the turn too**, and its answer names the turn's writes
  ([Stopping a run](../durable-steps.md#stopping-a-run)).
- **`finishRun(planId)`** closes a plan you give up. It is refused with KAIT-E255 while a step's turn is still open; the
  message names that turn.

To ask several agents at once before the plan writes, see [Ask several, keep n](ask-several.md). Every step of a plan that
does both, stopped at each change it stores, is
[acceptance scenario 13](../acceptance-scenarios.md#scenario-13).
