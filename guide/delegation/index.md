# Delegating to another agent

> Kait 0.4.0-alpha.1. All pages: https://ryvn-dev.github.io/kait/llms.txt

With `childAgent` (experimental), the model of one agent can hand a task to another agent in one tool call: an agent as
a tool. The other agent works on the task as a run of its own, with its own instructions, model and tools. Its answer is
the call's result. A turn that stops half way is resumed with both runs as they were, and a write the child already made
is not made again.

Each snippet on this page shows the imports that the ones above it do not.

```kotlin
@file:OptIn(ExperimentalKaitApi::class)

import dev.ryvn.kait.Agent
import dev.ryvn.kait.ChatModel
import dev.ryvn.kait.ExperimentalKaitApi
import dev.ryvn.kait.RunLeases
import dev.ryvn.kait.ToolDecision
import dev.ryvn.kait.core.childAgent
import dev.ryvn.kait.core.createAgent

fun shopAgent(store: RunLeases, warehouse: Agent<Customer>, model: ChatModel): Agent<Customer> = createAgent<Customer> {
    this.model = model
    executionStore = store
    childAgent("warehouse", warehouse, "Reserves items in stock. Say which item.") { message, _ ->
        if (message.length <= 500) ToolDecision.Allow else ToolDecision.Deny("Ask for one item in a sentence.")
    }
}
```

`allow` sees each task before anything runs, as a write tool's check does, because the other agent may write. While the
other agent has work it has not started, a `resume` asks `allow` and your `restrictTools` rules again. It does not ask
them in two cases:

- Every call of the step the other agent stopped at is started or has its result.
- The other agent had started a write and stopped at a later model call. That is a limit: such an agent goes on and can
  start further writes, which only the checks of its own tools decide.

`warehouse` is an ordinary agent from `createAgent { }`. Both agents use the same execution store, such as one
`JdbcExecutionStore`.

The model calls the child as a tool with one field, `{"message": "<the whole task>"}`. The child gets that text as its
user message and nothing else of the conversation, so the task has to say everything the child needs. Any other
arguments are denied, and the model is told the shape.

To script the call in a test, script a tool call with that field and give the child a model of its own:

```kotlin
@file:OptIn(ExperimentalKaitApi::class)

import dev.ryvn.kait.ExperimentalKaitApi
import dev.ryvn.kait.Message
import dev.ryvn.kait.ToolDecision
import dev.ryvn.kait.Turn
import dev.ryvn.kait.TurnOwner
import dev.ryvn.kait.core.InMemoryExecutionStore
import dev.ryvn.kait.core.childAgent
import dev.ryvn.kait.core.createAgent
import dev.ryvn.kait.start
import dev.ryvn.kait.test.FakeModel
import dev.ryvn.kait.test.FakeStep
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertIs

class ScriptedDelegationTest {
    @Test
    fun `the shop hands the task to the warehouse`() = runBlocking {
        val store = InMemoryExecutionStore()
        val warehouseModel = FakeModel.scripted("There are 4 lamps.")
        val warehouse = createAgent {
            model = warehouseModel
            executionStore = store
        }
        val shop = createAgent {
            model = FakeModel.ofSteps(
                FakeStep.toolCall("warehouse", buildJsonObject { put("message", "How many lamps are in stock?") }),
                FakeStep.reply("We have 4 lamps."),
            )
            executionStore = store
            childAgent("warehouse", warehouse, "Knows what is in stock.") { _, _ -> ToolDecision.Allow }
        }

        val turn = shop.start("Do you have lamps?", runId = "shop-1", owner = TurnOwner(principal = "ann", tenant = "acme"))

        assertEquals("We have 4 lamps.", assertIs<Turn.Completed>(turn).result.text)
        val task = warehouseModel.requests.single().messages.filterIsInstance<Message.User>().single().text
        assertEquals("How many lamps are in stock?", task)
    }
}
```

A `checkpointer` keeps the conversation. An `executionStore` keeps a paused or recoverable run. Delegation and
[approval](https://ryvn-dev.github.io/kait/guide/approval/index.md) need only the execution store. If a later turn should remember this one, add a checkpointer to
the parent ([memory](https://ryvn-dev.github.io/kait/guide/memory/index.md)).

## When to use it

Use a child agent when the model should decide whether and what to delegate, and the work has its own instructions,
tools or model. An example is a shop agent that asks a warehouse agent to reserve stock.

- If your code already knows the next step, call the other agent from your code. A run scope keeps such calls under one
  time limit and one record ([durable steps](https://ryvn-dev.github.io/kait/durable-steps/index.md)).
- If the work is one function, make it a [tool](https://ryvn-dev.github.io/kait/guide/tools/index.md).

`childAgent` and `childScope` are different things. `childAgent` gives the model a tool, and the child is a run of its
own in the execution store, with its own steps, approvals and record. `childScope` is for your code. It is a block
inside a run scope that you start and own. Its steps are recorded in the scope's own run, and no model sees it.

## Run it, and resume it

A delegation runs in a turn (`start` or `streamTurn`), whose state the execution store keeps. In this example the
warehouse's provider refuses the API key after the reservation was made. The turn goes on once the key was replaced:

```kotlin
import dev.ryvn.kait.ProviderException
import dev.ryvn.kait.resume

val owner = TurnOwner(principal = customer.id, tenant = "acme") // from your authenticated session
val turn = try {
    shop().start("Please reserve a lamp.", customer, runId = "order-42", owner = owner)
} catch (e: ProviderException) {
    say("stopped: ${e.code}, status ${e.statusCode}; reserved so far: ${stock.reservations}")
    keyWorks = true // the key was replaced
    shop().resume("order-42", customer, owner)
}
```

The runnable program is [`examples/child-agent`](https://github.com/ryvn-dev/kait/tree/v0.4.0-alpha.1/examples/child-agent). It prints:

```text
stopped: KAIT-E301, status 401; reserved so far: [lamp (reserve:ann:lamp)]
answer: The warehouse says: Done: lamp is reserved.
reserved: [lamp (reserve:ann:lamp)]
model requests: 5
```

## What happens when it stops

| What happened | What the turn does |
|---|---|
| The process stopped, the caller cancelled, a time limit ended, or the provider was unavailable, limited the rate or refused the API key (401, 403) | Both runs keep their state. `resume` with the parent's run id finds the same child and goes on from the last recorded point. A 401 or 403 is never retried by itself. |
| The child had returned, and the parent stopped before it used the answer | `resume` reads the answer from the child's run. The child is not run again. |
| A write of the child started and its end was not recorded | The write may have happened, so Kait does not run it again on its own. Until it is [reconciled](https://ryvn-dev.github.io/kait/durable-steps/index.md#reconciling-a-started-step) in the child's run, `resume` fails with KAIT-E126: `StepRunning` while that write's lease may be live, and `StepOutcomeUnknown` after. `store.runRecord` of the parent's run names the child's run and that write. |
| The child failed for good, such as a request its provider rejects with 400 | The parent's model reads that the agent failed, with the error code and not the message, and can go on. When write tools of the child took effect, or may have, the text names them, says that the outcome of the task as a whole is unknown, and asks not to give the task again. The delegation's outcome is then `Unknown`, not `Failed`. |
| A `resume` asked your `allow` or `restrictTools` rules again and they refused, or a middleware answered the call without calling the child | The parent's model reads the refusal or that answer, and the names of the writes of the child that took effect. When there are any, the delegation's outcome is `Unknown`. With `throwOnToolError`, or when a middleware throws before it calls the child, the exception fails the turn instead. The parent's run record then has the call as `Rejected` for a refusal or a call limit, and as `Failed` for any other exception that ends the turn. If in this case the child has such a write, KAIT-E123 is thrown and both runs stay open. Otherwise the child's run and every run below it are finished. Approvals they still waited for can no longer be decided. While the parent's turn is still open, as when the process stopped right after, a decision for one of them gets KAIT-E139 and changes nothing: `resume` without it. Once the turn is finished, it gets KAIT-E126 `RunFinished`. |
| The end of such a call was recorded, and the parent stopped before its turn was finished | `resume` keeps that end. The parent's model reads it, or with `throwOnToolError` it fails the turn again. For that call, your `allow` and `restrictTools` rules and your `wrapToolCall` middleware are not asked again, and the child is not run. Lifting the refusal does not bring the call back: the task needs a new call, which is a new child run. |
| Two processes resume the same turn | One holds the run's lease and the other gets KAIT-E126 `StepRunning`. A process that lost the lease can no longer finish the child. |

A model request whose response was not recorded before a crash is sent again. Both requests count as provider attempts.
The tokens of the lost response are not counted.

## When the child needs a person

If a tool of the child needs an approval, the whole turn pauses. `start` returns `Turn.AwaitingApproval` for the
parent's run. Its `approvals` holds the child's call: the tool's name, its arguments and when the approval expires. The
reviewer sees the call that will run, not the task that led to it.

Decide it and resume with the parent's run id, as for an approval of the parent's own. The approver rule that is asked
is the one of the child's tool. The approval's id stays the same while the turn waits, even in another process. The
[turn routes](https://ryvn-dev.github.io/kait/approval-in-the-loop/index.md) of `kait-ktor` need nothing else. The child's own run id is not accepted:
`resume` and `decide` answer `RunNotFound` for it.

The parent's `AgentListener.onToolCall` is called once, when the delegation ends. It is not called at a pause, or when
the child stops and can be resumed. The duration it gets is the time the delegation took in the last `resume`.
`wrapToolCall` middleware runs again on each `resume`.

## Streaming

`streamTurn` shows the child's events between the `ToolStarted` and `ToolFinished` of the call that delegated to it.
They carry the child's `runId` and its own `sequence`, so group events by `runId`. The stream ends with one `Turn`, the
parent's. The child has no `Turn` and no `Completed` of its own. A stream in which the child pauses, or stops and can be
resumed, has no `ToolFinished` of that call: the `resume` that ends the call sends one.

## Limits

- A model step holds one delegation and no other call. When a step calls a child agent beside another tool, or two child
  agents, none of its calls runs, and the model is told to call the child alone. There are no parallel children.
- Agents nest at most 8 deep below the one you start (KAIT-E216).
- Only turns delegate. `invoke`, `stream` and a run scope's tool port refuse the step (KAIT-E135).
- Both agents come from `createAgent { }` (KAIT-E219) and share one execution store with run leases (KAIT-E216).
- The child sees the task, not the parent's conversation, and has no conversation memory. Each delegation is a new run.
- The parent's `timeout` and the child's both hold. The earlier one ends the turn, which can be resumed.
- The parent's `maxProviderAttempts` and `budgetMiddleware` count what the child sends and uses as well. By default the
  whole tree stops at 64 model requests, retries included. The parent's `maxProviderAttempts` changes that. An agent
  you call with `invoke` inside a tool has its own count.
- `modelCallLimitMiddleware` and `toolCallLimitMiddleware` count each agent's own calls only. A delegation is one tool
  call of the parent, however often it pauses and is resumed.
- The child's answer is stored as plain text in the child's run. It stays there until you remove that run from the
  store, even after the parent finished. Treat it as you treat the conversation. See
  [what is stored](https://ryvn-dev.github.io/kait/approval-in-the-loop/index.md#data-at-rest).
