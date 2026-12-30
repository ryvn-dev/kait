# Approval by a person (experimental)

> Kait 0.4.0-alpha.1. All pages: https://ryvn-dev.github.io/kait/llms.txt

A write tool can wait for a person. Declare it with
`approval = requireApproval(principal, tenant, domainVersion, approvers, expiresIn)`, give the agent an
`executionStore`, and run the turn with `start` instead of `invoke`.

When the model calls the tool, the step's reads run, none of its writes does, and `start` returns
`Turn.AwaitingApproval`. Record the decision with `decide`, then go on with `resume`, in this process or another one
over the same store.

[`verifyWrites`](https://ryvn-dev.github.io/kait/guide/verify/index.md) in `kait-test` searches this write under stops, lost replies and repeats.

For a program that runs as it is, see [Approve a tool call before it runs](https://ryvn-dev.github.io/kait/recipes/approve-a-tool-call/index.md).
[Approval turns](https://ryvn-dev.github.io/kait/approval-in-the-loop/index.md) has every rule, what is stored and what is enforced where.

## Start, decide, resume

Each snippet on this page shows the imports that the ones above it do not. A later program may repeat them, so that it
can be copied alone.

```kotlin
@file:OptIn(ExperimentalKaitApi::class)

import dev.ryvn.kait.ApprovalDecision
import dev.ryvn.kait.ExperimentalKaitApi
import dev.ryvn.kait.Turn
import dev.ryvn.kait.TurnOwner
import dev.ryvn.kait.decide
import dev.ryvn.kait.resume
import dev.ryvn.kait.start

val owner = TurnOwner(principal = staff.user, tenant = "acme") // from your authenticated session
var turn = agent.start("Book the Grand for two nights", context = staff, runId = "order-42", owner = owner)
if (turn is Turn.AwaitingApproval) {
    // A manager sees turn.approvals and decides, in this request or a later one:
    agent.decide("order-42", owner, ApprovalDecision.approve(turn.approvals.single().approvalId, by = "manager-ann"))
    // The turn goes on in this process or another one with the same execution store:
    turn = agent.resume("order-42", staff, owner)
}
val answer = (turn as Turn.Completed).result.text
```

An approval lets one call run once: that run, step, tool and arguments, for that principal, tenant and domain version.
It holds before its expiry, when someone the `approvers` rule accepts decided it.

A write whose start was recorded is never run again on resume, and a turn does not complete while one has no known
outcome. `resume` then throws KAIT-E126 naming the step, and `store.runRecord(runId)` says what happened to the run
([what happened to this run](https://ryvn-dev.github.io/kait/durable-steps/index.md#what-happened-to-this-run)).

`invoke` and `stream` refuse a step that calls such a tool with `KAIT-E135`, before any of its tools runs.

Kait authenticates no one: the owner and a decision's `by` must come from your authenticated session.

A `checkpointer` keeps the conversation. An `executionStore` keeps a paused or recoverable run. Approval and
[delegation](https://ryvn-dev.github.io/kait/guide/delegation/index.md) need only the execution store. If a later turn should remember this one, add a checkpointer.

## Ask when a limit is passed

In this example, refunds of more than 100 in one turn need a manager, even when the model splits the amount over several
calls. `Refund` is a `@Serializable` class with `order` and `cents`. `Staff` is the context with the signed-in `user`.
`chatModel` is any model:

```kotlin
@file:OptIn(ExperimentalKaitApi::class)

import dev.ryvn.kait.ApprovalDecision
import dev.ryvn.kait.ExperimentalKaitApi
import dev.ryvn.kait.ToolDecision
import dev.ryvn.kait.Turn
import dev.ryvn.kait.TurnOwner
import dev.ryvn.kait.core.InMemoryExecutionStore
import dev.ryvn.kait.core.createAgent
import dev.ryvn.kait.resume
import dev.ryvn.kait.start
import kotlin.time.Duration.Companion.minutes

val agent = createAgent<Staff> {
    model = chatModel
    executionStore = InMemoryExecutionStore() // a JdbcExecutionStore to resume in another process
    tools {
        writeTool<Refund>(
            "refund",
            "Refunds an order, in cents.",
            allow = { refund, _ ->
                if (refund.cents in 1..100_000) ToolDecision.Allow else ToolDecision.Deny("A refund is 1 to 100000 cents.")
            },
            idempotencyKey = { refund, _ -> "refund:${refund.order}:${refund.cents}" },
            approval = requireApproval(
                principal = { _, staff -> staff.user },
                tenant = { _, _ -> "acme" },
                domainVersion = { _, _ -> "refund-policy@7" },
                approvers = { _, decidedBy -> decidedBy.startsWith("manager-") },
                expiresIn = 30.minutes,
                because = { refund, earlier -> "Refunds in this turn come to ${(earlier + refund).sumOf { it.cents }} cents." },
                onlyWhen = { refund, _, earlier -> (earlier + refund).sumOf { it.cents } > 10_000 },
            ),
        ) { refund, _, key -> "refunded ${refund.cents} cents of ${refund.order} ($key)" }
    }
}

// Kait authenticates no one: the owner and `by` come from your authenticated session, never a request body.
val owner = TurnOwner(principal = staff.user, tenant = "acme")
var turn = agent.start("Refund 60.00 of order-1 and of order-2", context = staff, runId = "case-42", owner = owner)
if (turn is Turn.AwaitingApproval) {
    // Show a manager each approval's arguments and `because`; later, in any process with the same store:
    val approval = turn.approvals.single()
    turn = agent.resume("case-42", staff, owner, ApprovalDecision.approve(approval.approvalId, by = "manager-ann"))
}
val answer = (turn as Turn.Completed).result.text
```

Two refunds of 60 in one reply both stay under the limit alone. The second one makes 120, so it waits for a manager, who
reads "Refunds in this turn come to 12000 cents." with its arguments. The first waits with it and runs in the same
resume. `onlyWhen` and `because` are optional: without them every call of the tool needs a person.

- `principal`, `tenant` and `domainVersion` say what the approval is bound to: on whose behalf, for which customer, and
  which version of the thing the person looked at. When one of them changed by the time the turn goes on, the approval
  is not used.
- `approvers` says who may decide, and `expiresIn` for how long.
- `because` and the arguments are text from the model: escape control characters and markup before you show them.
- The idempotency key names every field that makes a request a different one, here the order and the amount.
- Only this tool in this turn counts. For a limit per customer or per day, add `limits = listOf(limitTotal(...))` to the
  tool: [a limit over every run](https://ryvn-dev.github.io/kait/production/index.md#a-limit-over-every-run). A call over it waits for a manager too.

[A limit over the turn](https://ryvn-dev.github.io/kait/approval-in-the-loop/index.md#a-limit-over-the-turn) has the rules of the count, such as what an
earlier call that failed does to it.

## Ask for some calls only

When each call can be judged alone, `onlyWhen` gets the call and the context, and there is no `because`:

```kotlin
approval = requireApproval(
    principal = { _, staff -> staff.user },
    tenant = { _, _ -> "acme" },
    domainVersion = { _, _ -> "rate-card@7" },
    approvers = { _, decidedBy -> decidedBy.startsWith("manager-") },
    expiresIn = 30.minutes,
    onlyWhen = { booking, _ -> booking.nights > 3 },
),
```

When the condition is false, the call runs like any other write: `allow` still decides, and no one is asked. When the
condition throws, a person is asked. See
[asking only for some calls](https://ryvn-dev.github.io/kait/approval-in-the-loop/index.md#asking-only-for-some-calls).

The condition may suspend, so it can ask a scoring service or a second model about the call and return true for the
calls a person should see. Give that request a time limit of its own: a condition that throws or is cut off asks a
person. `allow` may wait for the same service, but it can only allow or deny a call, never pass it to a person.

`approval = null` asks no one, so a function that registers tools can hand on what its caller chose
([tools in a library](https://ryvn-dev.github.io/kait/guide/tools/index.md#tools-in-a-library-experimental)).

## When the next message comes first

A paused turn has saved nothing to its conversation. If the user writes again and you answer with `invoke` or `start`,
the conversation moves on and the waiting turn can no longer finish (`KAIT-E124`). Kait does not check for this. When a
turn pauses, keep its run id with its conversation, and look at it before you start the next one:

```kotlin
import dev.ryvn.kait.pendingApprovals

// waitingRun is the run id your application kept when the conversation's last turn paused, or null.
if (waitingRun != null) {
    if (agent.pendingApprovals(waitingRun, owner).isNotEmpty()) return null // tell the user what still waits
    // Every approval is decided or has expired: finish that turn first. It can pause again.
    if (agent.resume(waitingRun, staff, owner) is Turn.AwaitingApproval) return null
}
return agent.start(message, staff, runId, conversationId, owner)
```

When the new message matters more than the waiting call, reject the call and resume its turn first. See
[a new message while a call waits](https://ryvn-dev.github.io/kait/approval-in-the-loop/index.md#a-new-message-while-a-call-waits).

## Over HTTP

`kaitTurns` in `kait-ktor` serves start, decide and resume routes for the owner and an approver
([the routes](https://ryvn-dev.github.io/kait/approval-in-the-loop/index.md#over-http-with-kait-ktor)).
[`examples/approval-ktor-postgres`](https://github.com/ryvn-dev/kait/tree/v0.4.0-alpha.1/examples/approval-ktor-postgres) is a Ktor service on the JDBC execution store
(SQLite or PostgreSQL). It pauses a booking, survives a restart, lets a second person approve it and resumes.

## Turns nobody comes back to

A paused turn stays in the store, with its messages and arguments, until someone resumes or ends it. Call
`store.finishExpiredTurns(...)` from your scheduler
([expired and abandoned approvals](https://ryvn-dev.github.io/kait/approval-in-the-loop/index.md#expired-and-abandoned-approvals)).

[Guarantees](https://ryvn-dev.github.io/kait/guarantees/index.md) lists each guarantee with the tests behind it.
