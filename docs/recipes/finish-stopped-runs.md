# Finish the runs a stopped instance left

An instance stopped in the middle of its runs, in a deployment or a crash. This job finds those runs in the execution
store (experimental) and finishes them. It looks up a refund that was cut off at the bank and does not make it again.

<!-- snippet: examples/doc-snippets/src/test/kotlin/dev/ryvn/kait/docs/recipes/recovery/FinishStoppedRuns.kt -->
```kotlin
@file:OptIn(ExperimentalKaitApi::class)

import dev.ryvn.kait.Agent
import dev.ryvn.kait.ChatModel
import dev.ryvn.kait.ExecutionConflictException
import dev.ryvn.kait.ExecutionConflictReason
import dev.ryvn.kait.ExecutionStore
import dev.ryvn.kait.ExperimentalKaitApi
import dev.ryvn.kait.RunStatus
import dev.ryvn.kait.ToolDecision
import dev.ryvn.kait.TurnOwner
import dev.ryvn.kait.core.createAgent
import dev.ryvn.kait.core.reconcileCompleted
import dev.ryvn.kait.core.reconcileFailed
import dev.ryvn.kait.core.toolWrites
import dev.ryvn.kait.resume
import kotlinx.coroutines.CancellationException
import kotlinx.serialization.Serializable
import kotlin.time.Duration
import kotlin.time.Duration.Companion.minutes

@Serializable
data class Refund(val order: String, val cents: Long)

class Staff(val user: String)

/** Your client of the bank. */
interface Bank {
    suspend fun refund(order: String, cents: Long, key: String): String

    /** The answer the bank gave for [key], or null when it made no refund under it. */
    suspend fun find(key: String): String?
}

/** Your own table, one row for each run, written before the call of `start`: run id, user, time of the last call. */
interface Cases {
    /**
     * The user of run [runId], when its last call is older than [idleFor]; null otherwise. It sets the time in the same
     * statement, so of two jobs one gets the run:
     * `UPDATE cases SET last_call = now() WHERE run_id = ? AND last_call < now() - ? RETURNING staff_user`
     */
    suspend fun claim(runId: String, idleFor: Duration): String?
}

fun refundAgent(model: ChatModel, store: ExecutionStore, bank: Bank) = createAgent<Staff>(model) {
    executionStore = store
    timeout = 2.minutes // no call of start or resume works longer than this
    tools {
        writeTool<Refund>(
            "refund",
            "Refunds an order, in cents.",
            allow = { _, _ -> ToolDecision.Allow },
            idempotencyKey = { refund, _ -> "refund:${refund.order}:${refund.cents}" },
        ) { refund, _, key -> bank.refund(refund.order, refund.cents, key) }
    }
}

class StoppedRuns(
    private val agent: Agent<Staff>,
    private val store: ExecutionStore,
    private val cases: Cases,
    private val bank: Bank,
) {
    /** One pass over the store. Returns the runs it could not finish, each with the reason. */
    suspend fun finishAll(): Map<String, Exception> {
        val left = mutableMapOf<String, Exception>()
        var after: String? = null
        while (true) {
            val page = store.listResumableRuns(limit = 100, afterRunId = after)
            for (run in page) {
                if (run.status != RunStatus.Running) continue // it waits for a person
                val user = cases.claim(run.runId, idleFor = 5.minutes) ?: continue
                try {
                    finish(run.runId, user)
                } catch (e: CancellationException) {
                    throw e
                } catch (e: Exception) {
                    left[run.runId] = e
                }
            }
            after = page.lastOrNull()?.runId ?: return left
        }
    }

    private suspend fun finish(runId: String, user: String) {
        while (true) {
            try {
                agent.resume(runId, context = Staff(user), owner = TurnOwner(principal = user, tenant = "acme"))
                return
            } catch (e: ExecutionConflictException) {
                if (e.reason != ExecutionConflictReason.StepOutcomeUnknown || !reconcile(e)) throw e
            }
        }
    }

    /** Records what became of the write [e] names; false while nobody can know. */
    private suspend fun reconcile(e: ExecutionConflictException): Boolean {
        val write = store.loadRun(e.runId)?.toolWrites()?.find { it.step == e.step } ?: return false
        val key = write.idempotencyKey ?: return false
        // This bank makes a refund within a minute of the request, or never. Look at the time before you ask.
        val sentBefore = e.leaseUntil
        val settled = !e.startedHere && sentBefore != null && store.now() > sentBefore.plusSeconds(60)
        val answer = bank.find(key)
        when {
            answer != null -> store.reconcileCompleted(e.runId, write.step, answer)
            settled -> store.reconcileFailed(e.runId, write.step, "The bank made no refund.")
            else -> return false
        }
        return true
    }
}
```

Call `finishAll()` when an instance starts and then every minute, on any number of instances.

- **Which runs.** `listResumableRuns` returns every run that is not finished, by run id. `Waiting` is a run that waits
  for a person; `Running` is one that works, or whose process is gone.
- **Which id.** Pass the listed `runId` to `resume` as it is. Behind the `kaitTurns` routes it is not the id the client
  sent: write `turnRunIdFor(principalId, runId)` into your table, and take the owner from `turnOwnerFor(principalId)`
  ([Ktor](../guide/ktor.md#runs-that-are-stored)).
- **The user and the context.** The store does not keep the context. It compares the owner and does not tell it to you.
  Both come from your own table, so write the row before you call `start`, and set `last_call` before each `resume` of your
  own. Build the context as the user is now: a user who lost a right since then has lost it here too.
- **A write that was cut off.** Kait does not run it again. While its lease runs, `resume` throws KAIT-E126 with
  `StepRunning`, and after it with `StepOutcomeUnknown`. The bank knows the answer under the idempotency key.
  `reconcileCompleted` records it as the result of the tool call, `reconcileFailed` records that there was none, and the
  model reads either when the run goes on.
- **"Not found" is not yet "not made".** A request sent just before the stop can still arrive. Take the time your own
  system needs for the minute in the program.
- A run in the returned map stays as it is, and a later pass takes it up again. Alert on one that stays there.

## What it does not do

Kait has no heartbeat for a turn. The store does not say which instance runs it, or whether that instance is alive, so
this job goes by time alone: `idleFor` is longer than the agent's `timeout`. A process that was suspended, or a handler
that does not stop when it is cancelled, can still be at work after that.

If the run was alive after all, this is what happens to it:

| The live call was | `resume` in the job | The live call |
|---|---|---|
| waiting for the model | asks the model again and finishes the run | throws KAIT-E126 when the model has answered; that answer is dropped and none of its tools runs |
| inside a read | runs the read again and finishes the run | throws KAIT-E126 when the read has returned |
| inside a write, under its lease | throws KAIT-E126 with `StepRunning` and changes nothing | goes on and returns the answer |
| inside a write, after its lease | throws KAIT-E126 with `StepOutcomeUnknown` | its handler was cancelled at the end of the lease; what it had sent can still arrive |

In each row the write starts once. The model can be asked twice and a read can run twice.

- The job does not answer the user who waited: the run's answer is what `resume` returns. Send or store it there.
- A row in your table without a run in the store is a call that stopped before `start` saved anything. The job does not
  see it.

The full pages are [Execution store](../stores.md#execution-store) and
[Reconciling a started step](../durable-steps.md#reconciling-a-started-step). To let a test look for a stop your recovery
does not survive, see [a recovery that passes](../guide/verify.md#a-recovery-that-passes).
