# Approval in the agent loop (experimental)

<!-- first-screen:start -->
Rules of a tool declared with `requireApproval`:

- In the agent loop only `start`, `resume` and their streaming forms run
  it; `invoke` and `stream` refuse the step (KAIT-E135). The agent needs
  an `executionStore`, the turn an `owner`.
- While an approval of a step is pending, none of its writes runs; its
  reads do.
- An approval is for one call: exact arguments, principal, tenant and
  domain version, until it expires. `allow` is asked again before the
  call runs.
- Kait authenticates nobody. Take the owner and `by` from your session,
  never from a request body. A rule in `approvers` that accepts everyone
  lets people approve their own calls.
- `onlyWhen` alone sees one call, so split amounts pass it. With
  `because` it also gets `earlier`, the turn's earlier calls of the
  tool, also after a restart; if one cannot be told, a person is asked.
  This rests on the store's compare-and-set. Let `allow` refuse negative
  amounts.
- That counts one tool in one turn. Keep a limit over several turns or a
  day in your own database.
- The approver reads `because` with the arguments. Both hold text from
  the model: escape it.
- A write still running when its lease ends is `Unknown`: it may still
  land, and is not run again.
<!-- first-screen:end -->

A write tool can require a person's approval of each call before it
runs. The agent loop then pauses the turn, keeps it in the execution
store, and continues it when the approval is decided, in the same
process or another one. Everything on this page is experimental
(`@ExperimentalKaitApi`, opt-in); see
[API stability](compatibility.md#stable-and-experimental-api). For approval inside your
own code, without the agent loop, see `callAfterApproval` in
[stores](stores.md).

Kait does not authenticate anyone. A turn belongs to the owner it was
started for (`TurnOwner(principal, tenant)`), and a decision names who
made it (`by`); Kait compares them, it does not check who they are.
Take both from your application's authenticated session, never from a
request body: a `by` or owner a caller can type is a decision or a
resume anyone can make.

## Declaring a tool that needs a person

Pass `approval = requireApproval(...)` to the `writeTool` overload
that takes one, and give the agent an `executionStore`.
`requireApproval`, like `writeTool`, is a member available inside
`tools { }` and needs no import; `start`, `resume` and `decide` are
extension functions and do. In this example refunds of more than 100
in one turn need a manager, also when the model splits the amount over
several calls. `Refund` is a `@Serializable` class with `order` and
`cents`, `Staff` is the context with the signed-in `user`, and
`chatModel` is any model:

<!-- snippet: examples/doc-snippets/src/test/kotlin/dev/ryvn/kait/docs/readme/approval/TurnApproval.kt#turn-approval -->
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

Two refunds of 60 in one reply both stay under the limit alone. The
second one makes 120, so it waits for a manager, who reads "Refunds in
this turn come to 12000 cents." with its arguments; the first waits
with it and runs in the same resume. `onlyWhen` and `because` are
optional: without them every call of the tool needs a person
([asking only for some calls](#asking-only-for-some-calls)).

Text in an approval's arguments and in its `because` comes from the
model: escape control characters and markup before you show it.

The idempotency key names every field that makes a request a
different one, here the order and the amount. A field left
out makes two different approved requests share one key, and the other
system then answers the second with the first one's result.

`requireApproval` takes, from the call's input and the run context:
`principal`, on whose behalf the call acts; `tenant`; and
`domainVersion`, the version of the business object the person
approves (a quote, an order revision). An approval is bound to these
three and to the run, the model step and index of the call, the tool
and the canonical hash of its arguments; an approval of any other
binding is never used. `approvers` decides who may decide: it gets
the pending approval and the decider's principal. `expiresIn` is how
long a requested approval can be decided and used, from the execution
store's time when it is requested. `lease`, optional, bounds how long
the process that started the call may run it; without it the agent's
run timeout plus 30 seconds, or 10 minutes and 30 seconds. The same
default lease bounds every write of the turn that needs no person.
The process runs the handler under a deadline at the lease end, read
on the store's time when the call starts: a handler still running
then is cancelled, retries included, and the call's outcome is
unknown whatever the handler then returns or throws, never retried,
never `Completed` and never `Failed`; a handler that catches the
cancellation and throws, or blocks its thread and returns late, ends
unknown too. From then on every resume reports it
`StepOutcomeUnknown`. A
`toolTimeoutMiddleware` shorter than the lease ends the call first,
with its own outcome. Cancelling the handler cannot stop what the
tool already started elsewhere: for a tool whose remote side keeps
acting after cancellation, unknown means "may still land", so make
cancellation stop the effect or reconcile by the idempotency key
([limitations](limitations.md)).

Building an agent with such a tool and no `executionStore` throws
KAIT-E216, and so does an `expiresIn` or `lease` that is not positive
and finite (`Duration.INFINITE` included): an approval always expires
and a lease always ends. `start`, `resume`, `streamTurn` and
`streamResume` of an agent without an execution store throw
KAIT-E220.

Tools you register from a JSON schema with `externalTool`, or import
with `mcpTools` or `pinnedMcpTools`, take an `approval` as well; its
functions read the call's arguments as a `JsonObject`, which is also
what the approver sees (see
[the tools guide](guide/tools.md#let-a-person-approve-an-imported-write)).
Arguments an approver changed on such a tool are not checked against
its JSON schema.

### Asking only for some calls

`onlyWhen` asks a person only for the calls it is true for. It has two
forms. This one reads each call alone:

<!-- snippet: examples/doc-snippets/src/test/kotlin/dev/ryvn/kait/docs/readme/approval/OnlyWhen.kt#only-when -->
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

The other one, in the [first example](#declaring-a-tool-that-needs-a-person),
also gets the turn's earlier calls of the tool and needs a `because`;
see [a limit over the turn](#a-limit-over-the-turn). For both:

- A turn asks the condition once for each call, when the model's calls
  become known: after the tool's `allow` let the call through, before
  any tool of the step runs and before the turn pauses. The answer is
  kept with the step. A resume, in this process or another, follows
  the kept answer, even when the condition would answer otherwise by
  then; only a limit over the turn is asked again, and only to add a
  person.
- A call it is false for runs as a write of the turn that needs no
  person: `allow` and `restrictTools` still decide where it runs, its
  start is recorded, and it waits with the step's other writes while
  one of them waits for a person. A step none of whose calls needs a
  person runs in call order and does not pause.
- The condition may suspend, to read a limit from a database or a
  service. It has no time limit but the run's, so give it one of its
  own. A condition that throws, or that its own time limit cuts off,
  needs a person, and is logged as a warning. When the run is cancelled or
  times out meanwhile, the turn stays as it was and nothing of the
  reply runs. A call `allow` denies is never asked about.
- The condition is read by `start`, `resume` and their streaming forms
  only. `invoke`, `stream`, a run scope's tool port and
  `ManagedTool.call` refuse the tool whatever it says (KAIT-E135), and
  `callAfterApproval` always asks.
- An agent that resumes the turn must still declare a condition for a
  tool one of whose calls needed no person, or the resume is refused
  with KAIT-E221; what a condition on one call says there does not
  matter.

### A limit over the turn

With `because`, `onlyWhen` gets `earlier`: the inputs of the turn's
earlier calls of the same tool, oldest first, also after a pause, a
restart or in another process. A call reserves its place when the
model asks for it, so each call of a reply sees the ones before it
though none has run:

| An earlier call that | is in `earlier` |
|---|---|
| completed | yes, with the arguments it ran with, an approver's changes included |
| is running, or whose outcome is unknown | yes, until it is [reconciled](durable-steps.md#what-happened-to-this-run) as failed |
| is before this one in the same reply, let through or waiting for a person | yes, with an approver's changes once there are any |
| was recorded as failed, refused by `allow`, denied or expired | no |
| a middleware answered without the handler | no |

- Kait gives you the calls; the sum and the comparison are yours. The
  amounts are the model's, so let `allow` refuse one that is negative
  or out of range, as the example does: it would make room for the
  others, or overflow the sum.
- An approver may raise an earlier amount. So a resume asks the
  condition again before it writes anything of the step, for the calls
  it had let through. It can add a person, never remove one. An
  approval already given for a later call stays valid.
- `because` is what the approver reads as `PendingApproval.because`. It
  is asked whenever the approval is read, so it gives the total of that
  moment, and it gets no context, since an approver has none. One that
  throws or is blank is replaced by a sentence that says so.
- When a middleware shortened the history so far that an earlier call's
  arguments are gone, the total is not known: the call needs a person,
  and `because` says why.
- Only this tool in this turn counts. A limit over another tool, a child
  agent's run, several turns, turns that run at the same time, or a day
  needs a total in your own database, checked in `allow` or in the
  tool. A total read from the other system is not enough there: it
  misses a write in flight, one that was sent and whose answer did not
  come, so the next call passes the check and both can land
  (`WriteInFlightLimitsTest`). Note each amount in your own database
  before you send the write, and count it until you know the write did
  not happen or the other system's total has it. Check and note under
  one lock or transaction when runs can overlap.

What every other limit counts over:
[what each limit counts over](production.md#what-each-limit-counts-over).

## Who a turn belongs to

`start` and `streamTurn` of an agent with such a tool need
`owner = TurnOwner(principal, tenant)`, KAIT-E222 without one; the
owner is kept with the run. `resume` and `streamResume` take the
owner again and continue the run only when it is the same: a run the
store does not have and a run started for another owner both throw
`ExecutionConflictException` (KAIT-E126) with reason `RunNotFound`
and the same message, before anything is read from the run, recorded
or run.

A turn of an agent without such a tool may start with no owner, and then
has no owner check: anyone who can call `resume` with its run id goes on
with it and gets the results it recorded. Pass an owner for every turn
whose run id a user can name.

The `context` of `resume` is the requester's, as `start` took it, also
when an approver's request resumes the turn: the principal, tenant and
domain version of each call are derived from it again, so the approver's
own context changes the binding and is refused with
`ApprovalBindingMismatch`. Who decided goes into the decision's `by`.

## What pauses

`agent.start(message, context, runId, conversationId, owner)` runs the
turn as `invoke` does and returns `Turn.Completed` with the result
`invoke` would return. A turn runs a step's tool calls sequentially,
never in parallel. When a model step calls a tool that needs a person,
the step is settled before any of its writes runs, in two passes over
its calls:

- First, in call order, its read tools run, and so do calls that
  cannot run as a write (an unknown tool, arguments that do not
  parse), which get their error; each call that needs a person goes
  through its `allow` check and `restrictTools`, and one they deny
  gets the denial as its result, as in `invoke`, with no approval
  requested; for every other one an approval is requested, or an
  earlier one of the same binding is found. Writes that need no person
  are left for the second pass. So every read of the step runs before
  any of its writes, a read the model called after a write included.
- While any approval of the step is pending, the turn pauses here: no
  write of the step runs, writes that need no person included.
- Then, in call order, the writes run: each approved one under its
  approval, the others as recorded writes. The tool results go into
  the history in call order.

A step that calls no tool that needs a person runs its calls in call
order, as `invoke` does but one at a time. Below, a call that needs a person
is one of a tool with an approval, except where its
[`onlyWhen`](#asking-only-for-some-calls) said no.

The binding of every call of the step that needs a person is derived
at that point and kept with the paused turn. `resume` derives it again
for each call that has not started, before it records any decision;
when one differs (the domain version moved on while the turn waited),
it throws `ExecutionConflictException` with reason
`ApprovalBindingMismatch` and no write of the step runs. Once the
step's writes start, the step never pauses again: a write whose binding
changed after an earlier write of the same step ran is refused (its
result names KAIT-E126), not asked about again. That holds in a resume
after a stop between the two writes as well.

A call of the step that has a record is told by that record, before its
`allow` check, a restriction or its binding is asked again: what a write
did stands whatever the resuming agent would say of the call now, also
when the write moved the domain version its approval named. A write
recorded as started without an end stops the resume before any other
call of the step runs (`TurnRecordedWriteTest`, `TurnResumeOrderTest`).

If an approval is pending, `start` returns `Turn.AwaitingApproval`
with the run id and every pending approval of the step, in call order:
its id, tool call id, tool name, arguments, binding and expiry. An
approval a [child agent](guide/delegation.md#when-the-child-needs-a-person)
waits for is shown and decided through the root run in the same way,
under an id of the root run that stands for it.

`streamTurn(message, context, runId, conversationId, owner)` is the
streaming form: the run's events as `TurnEvent.Progress`, then the
`Turn`, the last item, instead of `AgentEvent.Completed`. As in
`stream`, a write's handler starts only after the collector took its
`ToolStarted`. Events of a [child agent](guide/delegation.md#streaming)
carry the child's run id; the `Turn` is the root run's.

`invoke` and `stream` never pause: a step that calls a tool needing a
person fails with KAIT-E135, whose message names `start`, before any
tool of that step runs, and nothing is saved to the conversation. A
run scope's tool port fails the same way; there, use
`callAfterApproval`.

## How to decide and resume

`agent.resume(runId, context, owner, decisions)` records each decision through
the execution store's `decideApproval`, then continues the turn:

- `ApprovalDecision.approve(approvalId, by)` approves;
  `ApprovalDecision.reject(approvalId, by, message)` rejects, and the
  model reads, as that call's result, that the approval was denied,
  followed by `message`, and never who denied it.
- `agent.streamResume(runId, context, owner, decisions)` is the streaming
  form: it records the decisions when collected, then sends the
  resumed run's events as `TurnEvent.Progress` and ends with the
  `Turn`. Collect it once; collecting it again resumes again.
- The decisions of one call are checked together before any is
  recorded: against the tool's `approvers` rule (a decider it refuses
  gets `ExecutionConflictException`, KAIT-E126, with reason
  `ApproverRefused`), against expiry (`ApprovalExpired`) and against
  an earlier decision (`ApprovalDecided`, unless it is the same
  decision by the same person, which counts as already applied). When
  one is refused, none is recorded and the approvals stay as they
  were. Then each is recorded through the store's `decideApproval`,
  which checks the rule again. If another decider records a decision
  between the check and the record, `resume` throws that conflict and
  the decisions before it stay recorded; call `resume` again with the
  rest.
- Recording a decision never writes the run's state or moves its
  version, so a process running the turn's writes at that moment is
  not disturbed. A rejection's message is kept in memory by the
  `resume` call that got it and reaches the model through the call's
  recorded denial; if that call stops before the denial is recorded,
  a later `resume` gives the model the denial without the message.
- While an approval of the paused step is still pending, nothing runs
  and `resume` returns `Turn.AwaitingApproval` again with the ones
  still pending.
- Otherwise the writes run in call order: an approved one starts once
  (the attempts of that start follow the tool's retry policy); a
  rejected one returns its rejection; one whose approval expired
  before it started returns that it expired and does not run; writes
  that need no person run; and the turn goes on with the next model
  step.
- An approval by someone the rule no longer accepts is not used, and a
  new approval is requested. When the rule changes its answer after the
  write's first attempt, the retry is refused instead: the model reads
  that the rule does not accept whoever decided, and only the
  `ToolDeniedException`'s `cause` names them.

`resume` with no decision continues a turn whose approvals were decided
directly with `ExecutionStore.decideApproval`, or one whose process
stopped. A run that finished fails with `RunFinished`.

### Approving with changed arguments

A tool declared with `requireApproval(..., editable = true)` lets the
approver approve the call with other arguments than the model's, as
other runtimes let a reviewer edit a tool call before it runs:
`ApprovalDecision.approve(approvalId, by, arguments)`. A tool is not
editable unless it says so.

- The arguments are checked before anything is recorded: a tool not
  declared editable, or arguments that do not decode as the tool's
  input (a missing or unknown field, a wrong type), is
  `KaitConfigurationException` KAIT-E140, and none of the call's
  decisions is recorded. Arguments equal to the model's are a plain
  approval.
- The store records them with the decision, in one compare-and-set on
  the pending approval (`ExecutionStore.approveWithArguments`). The
  approval keeps the binding it was requested for, the model's
  arguments hash, for audit, and `ApprovalRecord.editedArguments`;
  it then permits only `ApprovalRecord.approvedBinding`, the same
  binding with the hash of the changed arguments. It never permits
  the model's arguments.
- Where the call runs, it runs with the changed arguments: the gate
  (the tool's `allow` check, its idempotency key, the agent's tool
  restrictions) runs on them, and when it refuses them the model reads
  a note naming the changed arguments before the refusal; the call
  must derive the principal,
  tenant and domain version the approval was requested for. One that
  derives another is refused and recorded as refused: a change of
  arguments never moves a call to another principal, tenant or
  version of the business data. An agent that no longer declares the
  tool editable refuses the call too.
- The idempotency key comes from the changed arguments, since it
  names the write that runs. The step's start records the changed
  arguments' hash and the approval id, once: a resume after a crash
  reads that start back (`StepRunning`, then `StepOutcomeUnknown`)
  and runs neither the changed call again nor the model's. A step
  record is read back only when the approval it names was requested
  for the model's call and permits the arguments its intent records.
- An edit is a decision: it is refused after expiry
  (`ApprovalExpired`) and once the approval is decided
  (`ApprovalDecided`), like any other. The approval belongs to its
  step: a later step that calls the tool again, even under the same
  call id, asks a fresh approval for its own arguments.
- The model's own call stays in the history as it made it, and the
  call's result begins with a note that an approver changed the
  arguments, without naming who, and the arguments that ran, and asks the model not to
  repeat its call. The note is part of the recorded result, so a
  resume reads the same text. `ToolStarted` carries the arguments
  that ran.
- On the `kaitTurns` routes, a decision body takes them as
  `"arguments": {...}`; KAIT-E140 is 422 `arguments_rejected`.
- `callAfterApproval` passes its own arguments: an approval with
  changed arguments never permits them, and its call is refused.

To decide in one request and resume in another, as an HTTP service
does, use the experimental pair:

- `agent.pendingApprovals(runId, owner)` returns the approvals the
  paused turn still waits for, in call order, each with the call's
  arguments: pending, not expired on the execution store's time. It
  reads only.
- `agent.decide(runId, owner, decisions)` records the decisions with
  the checks `resume` makes, runs nothing, and returns the approvals
  still pending. An approval moves only the approval's state. A
  rejection also records the call's denial at once, with its message,
  so the message reaches the model when the turn is resumed later, in
  any process; that record moves the run's version, so a `resume`
  running at that moment can get `StaleVersion`.

Both answer a run the store does not have and one of another owner
with the same `RunNotFound`, and a finished run with `RunFinished`.
A `resume` whose run disappears from the store while it runs (another
resume finished the turn and the in-memory store evicted it, or its
rows were deleted) also gets `RunNotFound`, and never creates the run
again: a run created again would have none of the turn's step records,
so a write that already ran would run again.

For a person who is not the owner, such as a manager,
`agent.pendingApprovalsFor(runId, approvalId, approver)` and
`agent.decideAsApprover(runId, decisions)` do the same with the tool's
`approvers` rule as the only check. The turn is addressed by its run
id and one of its approval ids; a missing run, a missing approval and
a decider the rule refuses are the same `RunNotFound`, and nothing is
recorded.

## A new message while a call waits

A paused turn has saved nothing to its conversation. A new message on
the same conversation, with `invoke`, `stream` or another `start`, is
answered as if the paused turn had not been asked, and moves the
conversation on. The waiting turn cannot go on after that: `resume`
throws `ConversationVersionConflictException` (KAIT-E124) before it
records a decision or runs a tool, and does so each time. Its approval
stays pending until it expires, so a person can still be asked about a
call that will not run. With a `LastWriterWins` checkpointer nothing
is refused, and the resumed turn's history replaces the newer
messages.

Kait does not check for this. Keep the run id of a turn that paused
with its conversation, and ask `pendingApprovals` before you call
`invoke` or `start` with the next message:

<!-- snippet: examples/doc-snippets/src/test/kotlin/dev/ryvn/kait/docs/readme/approval/NextMessage.kt#next-message -->
```kotlin
// waitingRun is the run id your application kept when the conversation's last turn paused, or null.
if (waitingRun != null) {
    if (agent.pendingApprovals(waitingRun, owner).isNotEmpty()) return null // tell the user what still waits
    // Every approval is decided or has expired: finish that turn first. It can pause again.
    if (agent.resume(waitingRun, staff, owner) is Turn.AwaitingApproval) return null
}
return agent.start(message, staff, runId, conversationId, owner)
```

Of two messages that pass the check at the same time, one still ends
in KAIT-E124. When the new message matters more than the waiting call,
reject the call and resume its turn first.

## Expired and abandoned approvals

A turn waits for a person until someone resumes it. To find what
waits, `ExecutionStore.listApprovals(limit, after, runId, tenant,
principal, expiresBefore)` lists the approvals of runs that are not
finished, in every state, ordered by expiry, run id and approval id,
a page at a time (pass the last record as `after`). Each filter given
narrows the list: one run's approvals, those whose binding names a
tenant or a principal (the principal and tenant the tool's
`requireApproval` derived), and those that expire before an instant.
A pending approval past its expiry reads as `Expired` on the store's
time, as `loadApproval` reads it. The JDBC store answers from an index
on the expiry; a store that does not override it reads every run
`listResumableRuns` lists.

An approval found expired does not let its call run, and neither does
one whose turn nobody resumed before it expired. The expiry is checked
on the store's time immediately before the call's step is started, and
starting the step is a store call of its own. An approval that expires
between the two, while the `approvers` rule is asked and the store
takes the start, still lets its call run
([limitations](limitations.md#paused-turns-and-approvals)).

A turn whose approvals expired still holds its history, calls and
arguments, and a later `resume` would end those calls as expired and
ask the model again. To end the turns nobody will come back to, as
other runtimes time out a task nobody completes, call
`store.finishExpiredTurns(grace, limit)` from kait-core:

- It finishes each turn that waits (no `resume` holds it), none of
  whose calls has a start without an outcome, and every approval of
  which expired more than `grace` before the store's time, decided or
  not. A turn with one approval still live, or one inside the grace,
  is left.
- Each is saved finished in one compare-and-set at the version it
  read, with its history, calls and arguments dropped as a completed
  turn's are; a turn that a resume changed meanwhile is left for a
  later call. It returns the run ids it finished, at most `limit`.
- A later `resume`, `decide`, `pendingApprovals` or decision on such a
  turn gets `ExecutionConflictException` with reason `RunFinished`
  (409 `run_finished` on the `kaitTurns` routes), as for any finished
  turn. `listApprovals` no longer lists its approvals; `loadRun` still
  reads them, so an audit sees what expired.
- Kait starts no thread or timer for it: call it from the
  application's scheduler, as often as it needs, from one process or
  several; each turn is finished once. Choose `grace` as how long a
  person may still come back to an expired turn and resume it.
- A turn that waits for a [child agent's](guide/delegation.md)
  approval is finished with every run below it, under the same rule
  over all their approvals, the root run first; the ids returned are
  the root's. A run left waiting below a finished root is finished by
  the next call.
- It never finishes a run that is not a turn, such as one
  `callAfterApproval` waits in, a turn being resumed, or one with a
  started call whose outcome is unknown: reconcile that one first
  ([durable steps](durable-steps.md)).

## Over HTTP with kait-ktor

The experimental `kaitTurns(agent, context = { call -> ... }, path =
"/turns", approvalsPath = "/approvals")` registers, inside your
`authenticate { }` block:

| Route | Who may call it | Does |
|---|---|---|
| `POST /turns/{runId}` | any principal; it becomes the owner | `start` with a chat body `{"message", "conversationId"?}`; answers the turn as JSON |
| `POST /turns/{runId}/stream` | as above | `streamTurn`; the run's SSE events, then one `turn` event |
| `GET /turns/{runId}/approvals` | the owner | `pendingApprovals`: the approvals still waiting, with arguments when `exposeToolPayloads` is set |
| `POST /turns/{runId}/decisions` | the owner, if the approver rule accepts them | `decide` with `{"approvalId", "decision": "approve"}` or `{"approvalId", "decision": "reject", "message"}`; runs nothing |
| `POST /turns/{runId}/resume` | the owner | `resume`; answers the turn as JSON |
| `POST /turns/{runId}/resume/stream` | the owner | `streamResume`; SSE as above |
| `GET /approvals/{approvalRef}` | any principal of the turn's tenant the approver rule accepts | `pendingApprovalsFor`: the waiting approvals the rule accepts that principal for, with arguments |
| `POST /approvals/{approvalRef}/decisions` | as above | `decideAsApprover`, same body as the owner's, for the approval the reference names only (400 for another); runs nothing |

A turn answers `{"runId", "status": "awaiting_approval", "approvals":
[{"approvalId", "toolCallId", "toolName", "arguments", "because",
"expiresAt", "approvalRef"}]}` or `{"runId", "status": "completed",
"text", "finishReason", "usage"}`. `because` is the reason the tool's
rule gives, null for a tool without one. On the owner's routes
`arguments` and `because` are null
unless the plugin's `exposeToolPayloads` is set, as for tool payloads
over SSE; the approver routes always show an accepted approver
both, since deciding needs them. Their items carry two more
fields, which no owner's answer has: `requestedBy`, the authenticated
principal the turn belongs to (null for a turn your own code started
under a run id that `runIdFor` or `turnRunIdFor` did not make), and
`domainVersion`, the version the approval is bound to.

Identity comes only from the plugin's `principalId`, and the tenant
from its experimental `tenantOf`, never from the request body: the
owner is `turnOwnerFor(principal, tenant)` and the decider of every
decision is the principal itself (a `by` field in the body is
ignored). Without `tenantOf` every turn has the tenant `kait-ktor`;
with it, a request whose tenant resolves to nothing is 401. A request
without a principal is 401, also when `allowAnonymous` is set. The run
id and the conversation id are namespaced under the principal and,
with `tenantOf`, under the tenant, every tenant one named `kait-ktor`
included, as `runIdFor(principal, runId, tenant)` and
`conversationIdFor(principal, conversationId, tenant)` do; the agent
checks the owner again, so another principal's turn or conversation,
or the same principal id's in another tenant, answers 404 `not_found`
with the same body as a turn that does not exist.

The person who decides need not be the owner. Each pending approval
carries an `approvalRef`, the reference the execution store issued for
it when it was requested (`PendingApproval.reference`,
`ExecutionStore.approvalReference`), as other runtimes hand out a task
token: 32 random bytes, base64url-encoded, that the store maps to the
approval and that reveal nothing about it, its run, its tool, its
arguments or its owner. The application hands it to whoever should
decide, such as a manager, who calls the `/approvals` routes with it;
the route resolves it through `agent.approvalByReference`, and a
reference the store did not issue, one of another store, and one whose
turn belongs to another tenant all get the same 404, before the
approver rule is asked. A store that issues no reference (the
interface's default) gives `"approvalRef": null`, and its turns cannot
be decided on the approver routes. The JDBC store keeps the reference
in the approvals table, under a unique index; the in-memory store
forgets it with the evicted run. A decision posted with it decides exactly the approval it names: a
body that names another approval of the turn is 400 `bad_request`
and nothing is recorded. On those routes the tool's `approvers` rule is the only
check: a principal it refuses gets the same 404 as for a reference
that names no turn and never sees arguments, and a principal it
accepts sees the pending approvals it may decide, with arguments, who
requested them and their domain version.
With a rule that accepts everyone, anyone of the turn's tenant who
holds the reference may see and decide. The
owner keeps the listing and the resume; whether the owner may decide
is the rule's answer too, and an owner it refuses gets 403
`approver_refused` on the owner's route. Cross-tenant approval is not
supported: with `tenantOf`, a decider whose tenant differs from the
turn's gets the same 404 as for a missing reference on both approver
routes, before the rule is asked, and never sees arguments; the
owner's routes never reach another tenant's turn at all. There is no
option to open this in this release. Failures map as
[Ktor errors](ktor-errors.md#turn-routes) lists;
`examples/approval-ktor-postgres` is a runnable service with a
requester and an approver.

## What is stored

The turn's run is kept in the agent's execution store under the run
id: `start` creates it (a run id used before fails with
`ExecutionConflictException`), and the run's opaque state holds the
turn's checkpoint, format 5, with the turn's owner:

- until the first model request, the message and conversation id;
- before each provider attempt, the request's messages as they are
  sent, system messages included, with that attempt already counted;
- from the moment a step's tool calls are known, the history up to
  that step (including a rejected answer and its `reask` feedback, which
  stay out of saved history), the step's calls, the results of the
  calls that already have one (the reads, the denied calls), which calls
  an [`onlyWhen`](#asking-only-for-some-calls) needed no person for, the
  step number, usage, provider attempts, the count of each
  `modelCallLimitMiddleware` and `toolCallLimitMiddleware` and the
  conversation version it was loaded at. A resumed turn counts on from
  them, so the step limit, usage, provider attempts and those two limits
  apply to the whole turn, not to each call of `start` and `resume`. A
  limit finds its count by its place among the limits of its kind (a cap
  on one tool, among the caps on that tool), so another middleware added
  before it does not reset the count. A new limit of the same kind goes
  after those already there: put first, it takes the count of the old
  one, which then starts from zero. Other counters a middleware keeps
  with `KaitRun.counter(name)` start from zero on a resume;
- while a step's call works through a [child
  agent](guide/delegation.md), the link to the child's run: its run id,
  the tool and call, how the approvals it waits for are named in this
  run, and what of its usage is already charged here;
- for a turn with a conversation, once its answer was accepted, the
  answer, and whether the conversation was saved.

A turn that stopped goes on from the last of these. After a failed
model request a resume sends the same messages again without another
`beforeAgent` or `beforeModel`. While a write of the step before has an
unknown outcome, the turn stays at that step instead: a resume fails with
KAIT-E126 until the write is reconciled, and then reads that outcome. The
write is found by the call's place in the turn, its tool and its
arguments, so a hook that reworded the unknown result does not hide it. The
model may have gone on to later steps after such a write. A resume of
that turn fails with KAIT-E126 too, before anything is recorded and
before a model or tool is asked: with reason `StepRunning` while the
lease of the write's start is live, and `StepOutcomeUnknown` after it
(`ResumeOverOpenStepTest`).
Tools are not kept with the request: they are the resuming agent's own.
State in format 2, 3 or 4, which earlier builds wrote, is still read;
in format 2 and 3 every call of a tool with an approval needs a person.
Its next save is in format 5, and a build that knows only an earlier
format refuses format 5 with KAIT-E138, so finish the turns that are
open, or move every process that resumes them, before you go back to an
older build.

A turn with a conversation that stopped while it saved it does not ask
the model again. If the conversation is still at the version the turn
loaded, the answer is saved, once. If it moved, the resume reads it back.
When it holds exactly the messages this turn was saving, that save had
landed before the stop, and the turn finishes without another save. Any
other content is another writer's, or was changed since: the resume fails
with KAIT-E124 and saves nothing. A checkpointer without compare-and-set
has no version to compare. There the turn also finishes when the
conversation holds exactly its messages, and otherwise the resume fails
with KAIT-E106 and saves nothing. A turn with an `afterAgent` hook that
stopped once its conversation was saved, while the hook ran or before
the finish of the run was stored, also gives KAIT-E106 with the answer in
`exception.result`: the hooks do not run twice.

Kait cannot see whether a middleware class of your own overrides
`afterAgent`, so it counts as one that does. Override `runsAfterAgent`
(experimental) with `false` in a class that does not, and a resume
finishes its turns. A hook written in `middleware { }` and the middleware
of `kait-middleware` need nothing; of these only `afterAgent { }` and
`listenerMiddleware` count (`FailedFinishTest`).

KAIT-E106 does not end the turn. After a save that failed under a
compare-and-set checkpointer, a resume finishes the turn as above,
without asking the model again. In the last two cases above every resume
gives KAIT-E106 again: check the conversation and what the hooks did,
then end the turn with `finishRun`. KAIT-E124 does not end the turn
either: `finishRun(runId)` closes it.

A turn without a conversation, the run of a child agent included, has no
such step: its answer is recorded only when the run is finished. If it
stops before that, a resume asks the model for the last answer again and
runs its `afterAgent` hooks again.

A turn whose answer came in time, and whose conversation, if it has one,
was saved, is finished though its `timeout` expires or its caller is
cancelled while the `afterAgent` hooks and the last store calls run. Each
of those store calls then has at most `cleanupTimeout`. A conversation
save that is cut off leaves the turn open for a resume.

A turn does not end over a write without a known outcome. When the model
has answered, or the turn has failed for good, while a write step of the
run is still started, `start` and `resume` throw KAIT-E126 with reason
`StepOutcomeUnknown`, which names that step (the failure, if there was
one, is suppressed into it). They do so before the conversation is saved
and before `afterAgent` runs with a completed answer, at once and not at
the end of the call's lease. The other system may still be working on the
call then, so its "not found" is not yet an answer
([durable steps](durable-steps.md#when-the-other-system-has-no-record-of-it)).
The turn keeps its state: reconcile the step
([durable steps](durable-steps.md#reconciling-a-started-step)) and
resume, and the model reads what you recorded (`UnsettledTurnTest`). So
a `Turn.Completed` never stands over a write whose outcome Kait does not
know.

Each call's approval is an approval record of the run, and each write
of the turn is a step record, `tool-call:<step>:<index>` version 0,
whose intent holds the tool, the arguments hash, the idempotency key,
the approval id for a call that needed one, the owner process and the
lease. A write whose handler completed is recorded completed, and one
whose handler said nothing took effect is recorded failed, also when the
call then throws, as with `throwOnToolError` or a `wrapToolCall`
middleware that fails after the handler returned. The run is `Waiting`
while paused and `Finished` once the answer was returned and the
conversation saved. The conversation is saved only when the turn
completes, as `invoke` saves it.

### Data at rest

While a turn is paused, its run's state holds the turn's history (the
user's message included), the step's calls with their arguments, the
results the step already has and the owner, as plain JSON in the
execution store. Between model requests, and after a failure that keeps
the turn, the state holds the messages of the last request in the same
way. The step records hold each write's result text, or
its failure or denial text, which carries the rejection's message; the approval records hold each binding, with the
arguments as a hash, and who decided. Kait encrypts none of it.

When the turn completes or fails for good, its run is marked
`Finished` and its state is replaced by `kaitTurn`, `phase` and the
owner only, after `afterAgent` returned. The run of a [child
agent](guide/delegation.md) also keeps the answer it returned, as plain
text, with its usage and attempts and, for each write under it that took
effect or may have, the run id, tool name, step id and outcome, because
the parent's resume reads them there. A child finished because a resume
[refused its delegation](guide/delegation.md#what-happens-when-it-stops)
keeps its usage, attempts and writes, and no answer. The answer's text
stays, also after the root run finished, until the application removes
the child's run, so treat it as sensitive as the conversation.

Failing for good is any failure but these, after which the run keeps its
state for a resume, a reconciler or the application:

- a cancellation or timeout, and a time limit or cancelled job of a
  callback's own that cut it off
  ([limitations](limitations.md));
- a provider failure that can pass: a rate limit, KAIT-E302, or KAIT-E301
  with no status, 408, 409, a 5xx, any the provider said to retry, or a
  429 it said not to retry now;
- credentials the provider refused (KAIT-E301 with 401 or 403, never
  retried by itself: fix them, then resume);
- `ExecutionConflictException` (KAIT-E126), an unknown write outcome
  (KAIT-E123), a conversation that moved on (KAIT-E124) or could not be
  saved (KAIT-E106);
- a call of the execution store or of the conversation's checkpointer
  that failed, whatever exception it threw (KAIT-E143 from
  `JdbcExecutionStore`);
- any failure while a write step of the run is still started, or while a
  child agent's run is still open.

A resume goes on from the recorded state: a write that
already ran answers from its record and does not run again. The approval and step records
always stay, as the run's record of what was decided and done.

A turn that is never resumed stays as it is until the application
finishes it. To drop an abandoned turn's history and arguments, finish
it: `finishRun` keeps only the turn's owner in its state, and a later
`resume` gets `RunFinished`. A turn with a write whose outcome is
unknown is refused, so that you reconcile it first:

<!-- snippet: examples/doc-snippets/src/test/kotlin/dev/ryvn/kait/docs/readme/approval/AbandonTurn.kt#abandon-turn -->
```kotlin
store.finishRun(runId)
```

The step results, the approvals and the run record stay with the
finished run. With a `JdbcExecutionStore`, a job of yours deletes them
with [`deleteFinishedRuns`](stores.md#deleting-finished-runs) once the
run is old enough. A child agent's run is a run of its own, whose id
starts with `kait:child:` and whose state names the run above it as
`child.parentId`: a finished one goes the same way once the run above it
is finished, and one still waiting has to be finished first, or its
history stays.

Content parts of your own `ContentPart` types do not survive a pause:
the history is stored as JSON, and a resumed turn reads such a part
back as `UnknownContentPart` with its type and payload; only text
parts come back as they were.

Resuming a run no turn started throws KAIT-E137; a turn whose state
this version cannot read, because it is damaged or was written in
another format, throws KAIT-E138 and cannot be resumed; a decision for
an approval the run does not have, or no longer waits for because the
[child agent's](guide/delegation.md) work that asked for it has ended,
throws KAIT-E139 and changes nothing. None of them runs anything. After
KAIT-E139 the turn is still open: resume it without that decision.

## What is enforced where

| Rule | Where |
|---|---|
| An approval is used, and the call recorded as executing with the owner and lease, only where the tool's handler is called, after every `wrapToolCall` middleware | the innermost tool handler |
| The approver rule | at `decideApproval` (through `resume`, `decide` or `decideAsApprover`), as the only check of `pendingApprovalsFor` and `decideAsApprover`, and again where the handler is called |
| No decision across tenants on the `kaitTurns` routes: a decider of another tenant gets the 404 of a missing reference | the approver routes, from the tenant in the run id of the approval the store resolved the reference to, before the rule is asked; the owner's routes, by the tenant in the run id |
| An `approvalRef` reveals nothing and names one approval: an unknown reference, another store's and one of the old form are the same 404 | the execution store, which issues 32 random bytes per approval and maps them back (`approvalReference`, `approvalByReference`); the approver routes, which resolve it before anything else |
| Expiry | on the execution store's time, at the decision and where the handler is called |
| A turn finished by `finishExpiredTurns` had no approval that could still let a call run, no resume holding it and no call with an unknown outcome | `finishExpiredTurns`, from `listApprovals` and `loadRun`, then one compare-and-set on the run's version |
| A recorded result is returned only under a matching binding | where a call's step record is read |
| A write whose start was recorded but not its end is never run again: `StepRunning` while its owner's lease is live, `StepOutcomeUnknown` after; the `start` or `resume` that made the call gets `StepOutcomeUnknown` at once | where a call's step record is read, and where a turn would end; never retried automatically |
| A handler runs only until its lease ends, on the store's time read when the call starts; then it is cancelled, and a handler still running at the lease end ends the call unknown whatever it returns or throws | the innermost tool handler, around the handler and its retries; not a thread that blocks without suspending, nor what the tool's remote side does after cancellation |
| Of two resumers, at most one starts a call | the store's version check on the step start |
| A resumed step runs only under the agent setup it paused under: a call whose tool is missing or declared otherwise (name, schema, write flag, whether it needs approval), a tool without `onlyWhen` whose earlier one needed no person for a call of the step, or a decision for a tool not declared with `requireApproval`, is KAIT-E221 before any decision is recorded or tool runs; a call whose step has an approval record never runs as a plain write | `resume`, before it records decisions; again where a plain write of the turn starts; not a changed description, approver rule, lease, `allow` check, expiry or handler |
| A turn with a conversation resumes only under the kind of checkpointer it loaded its history with (KAIT-E221), and under compare-and-set only while the conversation is at the version it loaded, or already holds exactly the messages the turn was saving when it stopped (otherwise `ConversationVersionConflictException`, KAIT-E124) | `resume`, before it records decisions or any tool runs; the history is saved against the same version when the turn completes |
| Every approval of a step is settled before its first write runs; a binding that changed while the turn waited refuses the step, and one that changed after an earlier write of the step refuses that call | `resume`, before it records decisions; again for each call before its write, against the bindings kept with the paused turn |
| An approval with changed arguments permits only them: the tool must be declared editable and the arguments decode as its input before the decision is recorded (KAIT-E140), and where the call runs they keep the call's principal, tenant and domain version, or the call is refused | `decide` and `resume`, before any decision is recorded; `ApprovalRecord.permits` and `Agent.admitApproved` compare `approvedBinding`; where the call's approval is read |
| Whether a call needs a person is asked once and kept: a call `onlyWhen` was false for runs without an approval, and no later answer of a rule on one call changes that; a missing answer or a condition that throws needs a person | where the step's calls become known, in the same save as the calls and before any tool of the step runs; read back by every resume; `Agent.admitUnasked`, which refuses a tool without `onlyWhen` |
| A rule with `because` gets every earlier call of its tool in the turn that took effect, may have, or still can, with the arguments it runs with; when one cannot be told, the call needs a person | where the step's calls become known, read from the turn's step records, approvals and messages; again on a resume before the first write of the step, where it can only add a person |
| Every other call of a tool with an approval runs only under an approval of exactly that call | `Tool.admit` returns `ToolAdmission.NeedsApproval`, which has no public way to run the tool. The runtime loads the approval of the call's run and step from its execution store, admits the call with it through the protected `Agent.admitApproved` where the handler is called (approved, the same binding, unexpired, a decider the rule accepts), then records the call's start in the store, checked again at the store's time and against the step's version, before the handler runs; a step started once is never started again |

Every call's state moves through the runtime's transition table
([tool call states](tool-operation-states.md)); a paused call is
`AwaitingApproval`, and a call rejected or expired ends `Rejected` or
`Expired`.

## Hooks

A turn is one run for the middleware hooks, however many calls of
`start` and `resume` it takes: `beforeAgent` runs once, when `start`
begins it, and `afterAgent` once, when the turn completes or fails,
with that `RunEnd`. A pause is not an end: no `afterAgent` runs, no
history is saved and no `AgentEvent.Completed` is sent. It is seen
only in what `start` and `resume` return, `Turn.AwaitingApproval`,
and as the last item of `streamTurn` and `streamResume`. A resumed
paused step does not run `beforeAgent` again; `beforeModel`,
`afterModel` and `wrapToolCall` run for each model call and tool call
as usual. So `beforeAgent` and `afterAgent` of one turn can run in
different processes, hours apart, and a middleware that keeps state
between them in memory loses it across a pause. The turn is marked
finished in the execution store after `afterAgent` returned, as
`invoke` sends `Completed` after it.

## What is not supported

- An approval authorises one start of one call. A decision that
  applies to later calls ("always allow") is not supported.
- The approver can change the arguments only of a tool declared
  `editable`, and only within the call's principal, tenant and domain
  version; otherwise reject with a message, and the model can call the
  tool again, which needs a new approval.
- A turn runs a step's tool calls sequentially, reads before writes
  when the step calls a tool that needs a person; `maxParallelTools`
  and parallel writes apply to `invoke` and `stream` only.
- The model reads a rejection as the call's result: that the approval
  was denied, then the rejection's message, never who denied it (`by`).
  `ApprovalDecision.reject` takes a message of at most 1000 characters
  (`MAX_MESSAGE_LENGTH`) with no control characters, line breaks
  included; the `kaitTurns` decision routes answer 400 for any other
  and record nothing.
- Not yet: an agent your own tool calls with `invoke` pausing the
  turn that called it: its `invoke` refuses a tool that needs a person
  with KAIT-E135. A [child agent](guide/delegation.md) does pause it.
- `resume` alone does not complete a turn that stopped while a write
  ran: the write is never run again, so reconcile it first.
  `runRecord(runId)` lists it under `uncertain`
  ([what happened to this run](durable-steps.md#what-happened-to-this-run)).
- There is no structured-output form of `start`.
- Kait runs no background work: expired turns stay until the
  application calls `finishExpiredTurns`.
- More in [limitations](limitations.md).
