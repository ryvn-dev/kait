# Run a plan

A recipe: a model writes a plan, and an agent works through it, one turn for each step. A step may write, and it may wait
for a person. `turnStep` (experimental, on a run scope) keeps each of these turns in the execution store, so the same
function called again goes on where the plan stopped, in this process or another one.

## The whole plan

Each snippet on this page shows the imports that the ones above it do not.

<!-- snippet: examples/doc-snippets/src/test/kotlin/dev/ryvn/kait/docs/guide/plan/RunAPlanTest.kt#plan -->
```kotlin
@file:OptIn(ExperimentalKaitApi::class)

import dev.ryvn.kait.ExperimentalKaitApi
import dev.ryvn.kait.Turn
import dev.ryvn.kait.TurnOwner
import dev.ryvn.kait.runScope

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
import dev.ryvn.kait.ApprovalDecision
import dev.ryvn.kait.decide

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

## After a restart or a timeout: a write that may have run

A process that dies in a write, or a call that times out, leaves a write nobody knows the outcome of. Kait does not run it
again on its own, because it may have been done: every later call throws KAIT-E126 (`StepOutcomeUnknown`), which names the
run of the turn and the step. Ask the other system by the write's idempotency key, record what it says, and go on:

<!-- snippet: examples/doc-snippets/src/test/kotlin/dev/ryvn/kait/docs/guide/plan/RunAPlanTest.kt#unknown -->
```kotlin
import dev.ryvn.kait.ExecutionConflictException
import dev.ryvn.kait.ExecutionConflictReason
import dev.ryvn.kait.RunLeases
import dev.ryvn.kait.StepKey
import dev.ryvn.kait.core.reconcileCompleted
import dev.ryvn.kait.core.toolWrites

suspend fun goOn(planId: String, goal: String, owner: TurnOwner, find: suspend (key: String) -> String?): Turn? {
    while (true) {
        try {
            return runPlan(planId, goal, owner)
        } catch (e: ExecutionConflictException) {
            if (e.reason != ExecutionConflictReason.StepOutcomeUnknown || e.startedHere) throw e
            // e.runId is the run of the turn, not the plan's. Not found is no answer yet: call goOn again later.
            if (!recordIfFound(e.runId, e.step!!, find)) throw e
        }
    }
}

private suspend fun recordIfFound(runId: String, step: StepKey, find: suspend (key: String) -> String?): Boolean =
    (store as RunLeases).withRunLease(runId) {
        val write = store.loadRun(runId)!!.toolWrites().single { it.step == step }
        val found = find(write.idempotencyKey!!) ?: return@withRunLease false
        store.reconcileCompleted(runId, step, found)
        true
    }
```

| What the other system says | What to do |
|---|---|
| It has the write | `goOn` records its answer with `reconcileCompleted`, and the plan goes on |
| "Not found", and the call may still arrive | Record nothing. `goOn` throws KAIT-E126 again; call it again later |
| "Not found", and the call can no longer arrive | Record that with `reconcileFailed`, as below, and call `goOn` again |

**Never record a failure on a first "not found".** A request already sent can take effect after you asked. If it does, your
record is wrong, and the next attempt may do the work twice. When "not found" becomes an answer is in
[when the other system has no record of it](../durable-steps.md#when-the-other-system-has-no-record-of-it). From then on,
pass the exception of `goOn` to this:

<!-- snippet: examples/doc-snippets/src/test/kotlin/dev/ryvn/kait/docs/guide/plan/RunAPlanTest.kt#never-arrived -->
```kotlin
import dev.ryvn.kait.core.reconcileFailed

suspend fun recordNeverArrived(e: ExecutionConflictException) =
    (store as RunLeases).withRunLease(e.runId) { store.reconcileFailed(e.runId, e.step!!, "It never arrived.") }
```

After it the model reads that the write failed, and may call the tool again.

- **Reconcile under the run's lease**, with `withRunLease(runId)`: a step's turn is always run by one worker at a time.
- **Leave a write alone while `startedHere` is true.** This process sent it, and it may still arrive.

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
