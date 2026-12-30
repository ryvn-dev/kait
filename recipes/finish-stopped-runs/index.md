# Finish the runs a stopped instance left

> Kait 0.4.0-alpha.1. All pages: https://ryvn-dev.github.io/kait/llms.txt

An instance stopped in the middle of its runs, in a deployment or a crash. This job finds those runs in the execution
store (experimental) and finishes them. It looks up a refund that was cut off at the bank and does not make it again.

```kotlin
@file:OptIn(ExperimentalKaitApi::class)

import dev.ryvn.kait.Agent
import dev.ryvn.kait.ChatModel
import dev.ryvn.kait.ExecutionStore
import dev.ryvn.kait.ExperimentalKaitApi
import dev.ryvn.kait.ToolDecision
import dev.ryvn.kait.core.RecoveredTurn
import dev.ryvn.kait.core.createAgent
import dev.ryvn.kait.core.reconcileCompleted
import dev.ryvn.kait.core.reconcileFailed
import dev.ryvn.kait.core.recoverTurns
import kotlinx.serialization.Serializable

@Serializable
data class Refund(val order: String, val cents: Long)

class Staff(val user: String)

/** What the bank says of one key: the [answer] it gave, or none, and then [closed] once no request under the key can still arrive. */
class RefundState(val answer: String?, val closed: Boolean)

/** Your client of the bank. */
interface Bank {
    suspend fun refund(order: String, cents: Long, key: String): String

    suspend fun find(key: String): RefundState
}

fun refundAgent(model: ChatModel, store: ExecutionStore, bank: Bank) = createAgent<Staff>(model) {
    executionStore = store
    tools {
        writeTool<Refund>(
            "refund",
            "Refunds an order, in cents.",
            allow = { _, _ -> ToolDecision.Allow },
            idempotencyKey = { refund, _ -> "refund:${refund.order}:${refund.cents}" },
        ) { refund, _, key -> bank.refund(refund.order, refund.cents, key) }
    }
}

/** One pass over the store, whose turns are all [agent]'s. */
suspend fun finishStoppedTurns(agent: Agent<Staff>, store: ExecutionStore, bank: Bank): List<RecoveredTurn> {
    val found = agent.recoverTurns(evenWithChangedAgent = true) { owner -> Staff(owner!!.principal) }
    for (write in found.filterIsInstance<RecoveredTurn.NeedsAPerson>().flatMap { it.openWrites }) {
        val refund = bank.find(write.idempotencyKey!!)
        if (refund.answer != null) store.reconcileCompleted(write.runId, write.step, refund.answer, by = "recovery job")
        else if (refund.closed) store.reconcileFailed(write.runId, write.step, "The bank made no refund.", by = "recovery job")
    }
    return found
}
```

Call `finishStoppedTurns` when an instance starts and then every minute, on any number of instances. It needs no table of
your own: who runs a turn and whom it belongs to are both in the store.

What it returns for a run says what to do:

| Result | What happened | What to do |
|---|---|---|
| `Resumed` | the instance that ran it is gone, and this job finished the run or brought it to an approval | send or store `turn`: the user who waited got no answer |
| `StillRunning` | an instance is working on it, or a write it sent may still take effect | nothing; `until` is the earliest time to look again |
| `NeedsAPerson` | nobody recorded whether a write of the run took effect | ask the other system, as the program does; a later pass goes on |
| `Refused` | the run was not taken up, or its `resume` failed | alert on `error` when it stays; the run is not lost |

- **How it knows that an instance is gone.** The instance that works on a run holds a lease of it, 30 seconds long, and
  renews it every 10 seconds. A run is free when its instance gave the lease up or did not renew it for 30 seconds. The
  lease is also what lets one of two jobs take a run ([Run leases](https://ryvn-dev.github.io/kait/durable-steps/index.md#run-leases)).
- **The user and the context.** The store keeps the owner that `start` got and `recoverTurns` passes it on. It does not
  keep the context. Build it as the user is now: a user who lost a right since then has lost it here too. When your
  function throws, that run is `Refused` and the others go on.
- **A write that was cut off.** Kait does not run it again. Its own lease is longer than the run's, the `timeout` of the
  agent and 30 seconds, because a request already sent can still arrive; until then the run is `StillRunning`. After it,
  the bank knows the answer under the idempotency key. `reconcileCompleted` records it as the result of the tool call,
  `reconcileFailed` records that there was none, and the model reads either when the run goes on. When two instances
  record the same write, the second gets KAIT-E126 and the first answer stays.
- **"Not found" is not yet "not made".** Set `closed` only when no request under that key can still arrive: the bank says
  so, or the time in which it handles a request has passed.
- **One agent for one store.** `evenWithChangedAgent = true` lets a new release finish what the one before it left. Leave
  it out when several agents share the store. Each run names the configuration it ran under, its model, tools, limits and
  version of Kait, and a run of another configuration is then `Refused` with KAIT-E221. So after an upgrade of Kait, or a
  release that changed the agent, every run that was at work comes back as `Refused` unless you pass
  `evenWithChangedAgent = true`.

## When the instance was not gone

A process that was suspended, or that lost its connection to the database, stops renewing its leases and is still there.
This is what happens to its run:

| The instance was | The job | The call of `start` in that instance |
|---|---|---|
| at work, and renewed the lease | gets `StillRunning` and asks no model | goes on and returns the answer |
| suspended while it waited for the model, for more than 30 seconds | asks the model again and finishes the run | throws KAIT-E126 when the model has answered; that answer is dropped and none of its tools runs |
| suspended inside a read, for more than 30 seconds | runs the read again and finishes the run | throws KAIT-E126 when the read has returned |
| suspended inside a write | gets `StillRunning` until the lease of the write ends, then `NeedsAPerson` | its handler is cancelled at the end of that lease; what it had sent can still arrive |

In each row the write starts once. The model can be asked twice and a read can run twice.

## What it does not do

- It does not take up a run that Kait 0.3 or earlier started. Such a run has no lease, so nothing tells whether it is at
  work, and it is `Refused` with KAIT-E221. Once the processes on the old version are stopped, continue it with `resume`.
- It leaves alone a run that waits for an approval and has no such write, and the run of a plan that you wrote with `runScope`: open the scope
  again for that one.
- A row in your own table without a run in the store is a call that stopped before `start` saved anything. The job does
  not see it.

The full pages are [Execution store](https://ryvn-dev.github.io/kait/stores/index.md#execution-store) and
[Reconciling a started step](https://ryvn-dev.github.io/kait/durable-steps/index.md#reconciling-a-started-step). To let a test look for a stop your recovery
does not survive, see [a recovery that passes](https://ryvn-dev.github.io/kait/guide/verify/index.md#a-recovery-that-passes).
