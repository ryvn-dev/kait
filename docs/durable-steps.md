# Durable steps

<!-- first-screen:start -->
Rules of `durableStep` and `readStep` (experimental):

- A completed step returns its stored result; its block does not run
  again, in any process on the same store.
- A `durableStep` left started has an unknown outcome: KAIT-E126, and
  no later call runs its block. Ask the other system by your
  idempotency key, then record the answer; until then, use no new step
  id for the work.
- In that block, throw `ToolException` only when nothing took effect:
  the step is then recorded as failed. An exception that does not say
  so leaves it started (KAIT-E123).
- `readStep` is for a model call or a lookup. It records only its end:
  until then every call runs the block again, after a crash too, and the
  model may be billed again. Without a run lease two processes may both
  run it. A write tool in it is refused (KAIT-E146); an effect of your
  own code is not seen.
- Take the run id from the business operation, not from a request, and
  pass the input as `boundTo`: a record of other input is refused
  (KAIT-E133).
- Only these steps and approval calls are recorded. After a restart a
  plain `tools.call` and every model call outside them run again.
- A record is not the effect: send your own idempotency key with a
  write, so that the other system can drop a repeat.
<!-- first-screen:end -->

Experimental: `durableStep` and the execution store need
`@OptIn(ExperimentalKaitApi::class)` and may change before 1.0.
See [Conversation and execution stores](stores.md) for the stores themselves.

Each snippet on this page shows the imports that the ones above it do not.

A durable step records one unit of work in an execution store before
it runs, and its confirmed result or failure after. Re-entering the
same run later — in the same process or another one — reuses the
record instead of running the work again. It is the building block
for work that must survive a restart without repeating an external
effect: a booking, a payment, a sent message.

Without an agent, `store.runScope("booking-42") { }` opens a scope with
the same steps, and `store.recordedWrite(...)` makes one write whose
outcome comes back as a value
([Record a write of your own code](guide/record-a-write.md)). A change
in the database that holds the store's tables can be one commit with
its record: [A step in your own transaction](#a-step-in-your-own-transaction).

Open a store-backed run scope with a stable run id, then wrap each
unit of work:

<!-- snippet: examples/doc-snippets/src/test/kotlin/dev/ryvn/kait/docs/durable/DurableSteps.kt#durable-step -->
```kotlin
@file:OptIn(ExperimentalKaitApi::class)

import dev.ryvn.kait.ExperimentalKaitApi
import dev.ryvn.kait.runScope
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.encodeToJsonElement

return agent.runScope(store, "booking-42") {
    durableStep<BookingConfirmation>("book-room", 1, boundTo = Json.encodeToJsonElement(request)) {
        bookRoom()
    }
}
```

The run id is yours: derive it from the business operation (an
order id, a booking intent id), not from a request. Two scopes
opened with the same run id and the same store see the same steps.
A scope opened without a store cannot run durable steps: calling
one fails with KAIT-E210 and names the fix.

A run scope is not the agent loop, but it is one run for the agent's
middleware: `beforeAgent` and `afterAgent` run around the block, and
each model port call runs between `beforeModel` and `afterModel`. Its
ports run the tool gate, every middleware hook (the input and output
guardrails, summarization and a listener included), the budget checks
and the scope's deadline; `model.stream` streams, and an `events`
collector receives the scope's tool and token events. It has no
conversation history and no checkpointer: what survives a restart is
only what durable steps and approval calls record.

## Binding a step to its input

Every `durableStep` call names the input its work is for with a
required `boundTo`: a `JsonElement` (for example
`Json.encodeToJsonElement(request)` or a tool call's arguments) or a
`String`, which binds the same as `JsonPrimitive(it)`. Kait records
`canonicalArgumentsHash({"boundTo": <boundTo>})` (`sha256:<hex>` of
the JSON with sorted keys, numbers kept as written) in the step's
intent. A step whose work depends on no input binds to a constant
that names the work.

When a record for `StepKey(id, version)` exists, its `boundTo` must
equal the call's. If it differs, or the record has none (written by
hand without it, or by an earlier alpha), the call throws
`KaitConfigurationException` KAIT-E133 before anything else: the
block does not run, no recorded result is returned, and no Started
or Failed state is reported, whatever the record says. So a run id
reused for a different order, or a step called with a changed amount,
fails instead of returning the old order's result. For new input use
a new step id or version, or a new run id; reconcile a Started step
first. This alpha does not migrate records from an earlier one:
the JDBC execution tables are schema version 7, tables of version 3 to 6
are moved to it by `migrateSchema()`
([Upgrading JDBC tables](compatibility.md#upgrading-jdbc-tables)), and
tables of version 1 and 2 are refused with KAIT-E217
([Schema checks](stores.md#schema-checks)).

## What it guarantees

Each call first loads the run (creating it, `Running`, when absent)
and checks the binding above, then acts on the stored record for
`StepKey(id, version)`:

- **Completed**: the stored result is decoded and returned; the
  block does not run again. This holds across scopes and processes
  that share the store. A recorded result that is not in the shape
  shown under [The serializer](#the-serializer), or that the step's
  serializer cannot decode, throws
  `KaitConfigurationException` (KAIT-E132); the block does not run
  again either.
- **Failed**: the recorded failure is rethrown as
  `DurableStepFailedException` (KAIT-E127) with the recorded
  message; the block does not run again. A Failed record means one of
  two things: the block threw an exception that says nothing took
  effect ([When the block throws](#when-the-block-throws)), or someone
  recorded a failure with `reconcileFailed` or `failStep` (an operator
  reconciling the step). Kait takes that word and cannot check it. Before you run the
  work again under a new step id or version, ask the other system by
  your idempotency key whether it happened.
- **Started**: a previous attempt recorded its intent but no
  outcome. The outcome is unknown — the external effect may or may
  not have happened — so the call throws
  `ExecutionConflictException` (KAIT-E126, reason
  `StepOutcomeUnknown`, outcome `UnknownOutcome`) and never starts
  the step again. Do not retry it under a new step id or version:
  that would repeat an effect that may have happened. Only a step
  whose block has [no outside effect](#a-step-without-an-outside-effect)
  may run again, under a raised version. The process
  that started it may also still be running its block, and where the
  block ended without an answer, the other system may still be working
  on what it sent. Reconcile
  with the other system first, then record the outcome yourself, by
  the procedure in
  [Reconciling a started step](#reconciling-a-started-step).
- **No record**: the intent is persisted (`startStep`) before the
  block runs, then the result (`completeStep`) or the failure
  (`failStep`) is persisted after. If the process dies in between,
  the step is left Started, which is the unknown case above — never
  a silent re-run.

### When the block throws

What the block throws decides what is recorded, by the rule a write
tool follows:

| The block throws | Recorded | The caller gets |
|---|---|---|
| `ToolException`: your code says nothing took effect | Failed | the same exception |
| `ToolDeniedException` or `KaitConfigurationException`: Kait refused a call before it ran | Failed | the same exception |
| anything else: an `IOException`, a timeout of the block's own, a model call that failed, a bug | nothing, the step stays Started | `UnknownToolOutcomeException` (KAIT-E123) with the exception as its cause |
| a Kait exception whose outcome is `UnknownOutcome`, such as KAIT-E123 from a nested run with `throwOnToolError = true` | nothing, the step stays Started | the same exception |
| cancellation of the caller while the block runs, or a fatal JVM error | nothing, the step stays Started | the same exception |

A connection that breaks after the request was sent looks the same
whether the other system acted or not, so Kait does not guess: the
step stays Started, the run record lists it as `uncertain`, and the
next call throws KAIT-E126 until you
[reconcile it](#reconciling-a-started-step) either way. The KAIT-E123
names the step as `toolName`, and its `intentId` is
`<run id>:<step id>@<version>`. Its message names the class of the
exception, never its text.

So throw `ToolException` where you know nothing happened: the other
system answered with a refusal, or a check failed before you sent
anything. That is the one way to have a block's failure recorded and
the step closed. It holds for the block's own work only: when a write
tool completed inside the block before it threw, the step stays
Started whatever the exception says, because that write did take
effect.

### Retrying the block

By default a block runs once. Where it is safe to repeat, let it run
again, within the same `durableStep` call, after a failure that leaves
its effect open:

<!-- snippet: examples/doc-snippets/src/test/kotlin/dev/ryvn/kait/docs/durable/DurableSteps.kt#step-retry -->
```kotlin
import dev.ryvn.kait.ToolRetryPolicy

return agent.runScope(store, "booking-42") {
    durableStep<BookingConfirmation>(
        "book-room", 1, boundTo = Json.encodeToJsonElement(request), retry = ToolRetryPolicy.Transient(),
    ) {
        bookRoom("booking-42") // the same idempotency key on every attempt
    }
}
```

It is the `ToolRetryPolicy` of a tool, with the same waits: 3 attempts,
the first retry after 100 to 200 ms, each later window twice as long,
at most 5 seconds. Passing `Transient` says that repeating the block
does no harm, as a write tool's key function does for its calls.

- All attempts run inside the one recorded start. An attempt that
  returns completes the step; nothing is recorded between attempts.
- The policy ends with the call. A step a crash, a cancellation or the
  last attempt left started is not run again by a later call, whatever
  its policy says: that call throws KAIT-E126 until you reconcile the
  step.
- Only the failures that would leave the step started at once are
  retried. `ToolException` and the other failures that say nothing took
  effect are not, and neither is a cancellation.
- When the attempts run out, the step stays Started and the call throws
  KAIT-E123 with the last failure as its cause and the earlier ones
  suppressed into it. It does so too when a later attempt throws
  `ToolException`: the earlier one may have taken effect.
- A wait that would outlive the run's `timeout` is not started, and
  under a [run lease](#run-leases) the lease is checked before each
  attempt.
- A write tool in the block that ended with an unknown outcome stops the
  retries. So does a `WriteRepeat.NewWrite` write that completed in a
  nested `invoke`, whose key is made of that run's random id: give such
  a tool a key function.
- The run record shows the last attempt's failure only; each retry is
  logged at DEBUG and the last failure at WARN
  ([logs](production.md#run-observability)).

The step also sees every write Kait runs inside its block, not only
the calls through its own `tools` port: writes of a nested
`agent.invoke`, `agent.stream` or structured `invoke<T>` (of this
agent or another), of a nested run scope and its durable steps, and
of coroutines the block starts (`coroutineScope { async { } }`). A
port `tools.call` never throws for an unknown write, and a nested
run with the default `throwOnToolError = false` hands it to the model
as an error result; either way the step notes it. When any such write
ended with `outcome = Unknown` and the block then returns normally,
the step is not recorded as Completed: it stays Started and the call
throws `UnknownToolOutcomeException` (KAIT-E123) with the first such
write's tool name and idempotency key as `intentId`, whatever
`throwOnToolError` says and whatever the block returns — catching the
nested run's exception does not change it. The next call throws
KAIT-E126 until you reconcile the step by that key
([Reconciling a started step](#reconciling-a-started-step)). The
block cannot close such a step itself: one that throws after the
write, `ToolException` included, gets the same KAIT-E123 with what it
threw suppressed. `wrapToolCall` middleware
cannot hide it either: the outcome is the one the write ran with,
whatever result a middleware builds from it, so a redacting
middleware that rebuilds the result with `ToolResult(id, text,
isError)` still leaves the step Started, and an approval call records
the write's own outcome (`WrapToolCallOutcomeTest`).

A durable step inside the block counts as such a write when it has no
recorded end, however it stopped, also when an earlier attempt left it
started and this block only called it again. The outer step then stays
Started and the call throws KAIT-E123, which names the inner step by its
id and by `<run id>:<step id>@<version>` as `intentId`. Reconcile both
steps (`InnerStepLeftStartedTest`).

That holds too when recording the start of the inner step failed, though
its block never ran. Kait then reads the run back: the outer step stays
Started when the inner start is stored, or when the store cannot say. It
can complete when the store refused the start or does not hold it. The
start of an approved write (`callAfterApproval`) in the block is not read
back, so any failure of it that is not a refusal keeps the outer step
Started.

Only `Unknown` keeps the step Started. A nested write that ended
`Failed` (its handler threw `ToolException`, which says nothing
happened) does not, and the step completes with whatever the block
returns. A write retried under `ToolRetryPolicy.Transient` is
`Failed` only when every attempt threw `ToolException`; one whose
earlier attempt failed some other way ends `Unknown`
(`DurableStepNestedWriteTest`). An imported MCP write the server
answers with `isError` is `Failed` on the server's word, unless the
result is marked as unknown, as a tool exported with `kaitTools` marks a
write that may have taken effect, or you named the write in
`unknownOnError` of `mcpTools`
([limitations](limitations.md#tools-and-concurrency)).

The step sees a write through the coroutine context its block runs
in. A write in a coroutine that does not inherit that context is not
seen, and the step is recorded Completed over it: a coroutine of
another `CoroutineScope` or of `GlobalScope`, and a `RunRegistry`
run, which is its own run (`DurableStepNestedWriteTest`,
`RunRegistryTest`). Nor does it see a write Kait does not run: a
`ManagedTool.call`, an unmanaged port (`asUnmanagedPort`) or your own
client call returns or throws to your code, which decides what the
block does with it. Start nested work from the block, or throw from
the block when work it waited for has an unknown outcome.

If recording a failure itself fails (for example a stale run
version), the block's failure is still the one thrown, with the
store failure attached as suppressed, and the step stays Started.

A store that fails while it records a step's result or failure, or an
event of the [run record](#what-happened-to-this-run), gets the same
call again: 3 tries in all, the first new one after 100 to 200 ms
and the second after 200 to 400 ms. A repeated
record changes nothing, so a commit whose answer was lost is not
recorded twice, and the block does not run again. When no try gets
through, `durableStep` and `callAfterApproval` throw
`StoreConnectionException` (KAIT-E143), which names the run and the
step: the work was done and is recorded nowhere, unless `loadRun`
shows that the last try did get through. The step stays Started, so
[reconcile it](#reconciling-a-started-step) once the store answers.
When it is the event of a write's end that does not get through, the
call throws KAIT-E123 with that exception as its cause, and a write's
step stays Started too.
This covers the stores that throw that exception for a failure of
their own, as `JdbcExecutionStore` does for a lost connection and for
any other failure of the database. It does not cover the start of a
step, which fails before the block runs, or any other store call:
those throw what the store throws, once. So does a store that throws an
exception of its own instead: its call is made once.

Store writes from one scope are serialized and version-checked: the
scope holds one run version and every write names it. If another
writer changed the run in between, the write records nothing and
throws `ExecutionConflictException` (KAIT-E126, reason
`StaleVersion`). Kait never retries that conflict for you, and never
runs a block again whose outcome it does not know, except within the
one call of a step you gave a [retry policy](#retrying-the-block). (The JDBC store does
re-run its own SQL when the database aborts the transaction for
contention; no block runs in between. See
[Runs and versions](stores.md#runs-and-versions).) A child scope
(`childScope`) records its durable steps in the same store run as the
scope that opened it. Its own `runId` is a new random id that labels
its model and tool calls; it is not the store run id. Its tool calls
keep the root scope's operation ids, `<store run id>:<step>:<index>`,
which are also the keys of `WriteRepeat.NewWrite` writes, so two child
scopes that name the same step and index repeat one call under one key.

## Tool calls inside a step

A call through the scope's `tools` port inside `durableStep` gets the
operation id `<store run id>:<step id>@<version>:<step>:<index>`, so
no other step, and no other version of this step, shares it. A write
tool declared with `repeat = WriteRepeat.NewWrite` gets that
operation id as its key, which is why it may run only in here in a
store-backed scope (outside a step it is refused with KAIT-E218); a
tool with a key function gets the key it derives.

The key names the write to the other system; it does not stop a
repeat. What keeps a completed step from running its write again is
the step's record in the execution store: a Completed or Failed step
never runs its block again, and a Started one throws KAIT-E126. A
step rerun under a new version runs its write again under a new key
(`ResumedOperationIdTest`).

A write in a nested run inside the block (`agent.invoke`, `stream`,
a run scope without a store) is keyed by that run, not by the step.
Under `WriteRepeat.NewWrite` its key is `<nested run id>:<step>:<index>`,
with a new random run id per run. It is not refused with KAIT-E218,
because no other run can name that key, but nothing records it
either: when the write ends Unknown, the step's KAIT-E123 names the
key as `intentId`, and the step's record does not keep it. Store the
`intentId` before the process can stop, or give a write that may run
inside a step a key function that derives its key from the request,
so you can find it again after a crash (`DurableStepNestedWriteTest`).

A step that is Completed, Failed or Started never runs its block
again, so model calls the block made, nested ones included, are not
made or billed again on resume; those of the first attempt were
billed once (`DurableStepNestedWriteTest`).

## Cancellation

Cancelling the coroutine while the block runs leaves the step
Started: no failure is recorded, because cancellation says nothing
about whether the external effect happened. The next attempt sees
the unknown-outcome case above. The same applies to a timeout that
cancels the block, the run's or one the block sets itself. If you
need a step to be recorded as failed, the block must throw a
`ToolException` itself, once it knows nothing took effect.

A cancellation that comes after the block returned, or after it threw
such an exception, no longer changes what happened, so Kait still records
that end, for at most 5 seconds. The caller gets the cancellation or the
run's timeout all the same (`CancelledBeforeRecordTest`).

## Reconciling a started step

A write that was started and gave no answer has an unknown outcome. Kait keeps it so until somebody finds out: no
resume, restart or second process makes it again or drops it. Whoever looks gets the same `WriteOutcome.Unknown`, with
`key`, `why`, `since` and `leaseUntil` (`UnknownWritesOnAStore`):

| Who looks | Where it is |
|---|---|
| the caller of `start`, `resume` or a run scope | `ExecutionConflictException.unknown`, and `unknown` of that call in `toolCalls` |
| the caller of `callAfterApproval` | `ApprovalCall.Unknown.unknown` |
| the caller of [`recordedWrite`](guide/record-a-write.md) | the outcome it returns |
| a job, or a person with a list | `store.openWrites()`, over all runs, the oldest first |
| a reader of one stored run | `unknown` of the call in `loadRun(runId)?.toolWrites()` |
| a client of the Ktor routes | `why` and `since` of the [error body](ktor-errors.md#the-why-and-since-fields), without the key |

Read it after a turn:

<!-- snippet: examples/doc-snippets/src/test/kotlin/dev/ryvn/kait/docs/durable/UnknownWrites.kt#unknown-read -->
```kotlin
import dev.ryvn.kait.ExecutionConflictException
import dev.ryvn.kait.start

try {
    agent.start("Pay order 7.", runId, owner = owner)
} catch (e: ExecutionConflictException) {
    val unknown = e.unknown ?: throw e
    println("Not confirmed: ${unknown.key}, sent at ${unknown.since}, ${unknown.why}")
}
```

List all that is open, for a person or a job that asks the other system by the key:

<!-- snippet: examples/doc-snippets/src/test/kotlin/dev/ryvn/kait/docs/durable/UnknownWrites.kt#unknown-list -->
```kotlin
import dev.ryvn.kait.core.openWrites

for (open in store.openWrites()) {
    println("${open.unknown.since} ${open.toolName ?: open.step.id} ${open.unknown.key} of run ${open.runId}")
}
```

Record what the other system says, and who found it out:

<!-- snippet: examples/doc-snippets/src/test/kotlin/dev/ryvn/kait/docs/durable/UnknownWrites.kt#unknown-settle -->
```kotlin
import dev.ryvn.kait.core.reconcileCompleted
import dev.ryvn.kait.resume

store.reconcileCompleted(runId, step, "receipt 7", by = "ann@acme", note = "On the bank's list of today.")
agent.resume(runId, owner) // the model reads "receipt 7" and the turn goes on
```

Until you settle it, a turn does not send that write again. A model that asks for it with the same arguments later in the
turn reads that the earlier request is being checked. So does one that asks for it under the same key of the tool's own
`idempotencyKey`, later in the turn or in another run, whatever the other arguments are (`RepeatAfterUnknownTest`). A call
that a person approved is sent, and `invoke` and `stream` do not look.

The model then tells the user that the earlier request is being checked. Kait checks nothing itself, so make that true: your
`onToolRejected` hook gets a `ToolDeniedException` whose `reason` names the run, step and version, and `openWrites()` lists
the write. A person or a job has to settle it with `reconcileCompleted` or `reconcileFailed`; until then each such repeat is
refused.

Or, once the request can no longer arrive, that nothing happened. A model that asks for the write again then gets it made:

<!-- snippet: examples/doc-snippets/src/test/kotlin/dev/ryvn/kait/docs/durable/UnknownWrites.kt#unknown-settle-not-done -->
```kotlin
import dev.ryvn.kait.core.reconcileFailed

store.reconcileFailed(runId, step, "The bank has no such payment.", by = "ann@acme")
```

`by` and `note` are optional, 1 to 1000 characters on one line each. They stay in the step's end with the time, and
`settledBy` of the `StepRecord` reads them back. No model reads them. Both are stored as you give them, through the
[content codec](guide/encrypt-stored-text.md) when the store has one, for as long as the run is kept: put no secret there.
The first answer recorded stands. Whoever records another one gets KAIT-E126 and has to ask the other system which is right.
From Java, use [`StoredRuns`](guide/record-a-write.md#settle-a-write-from-java).

Until it is settled, the model reads this and nothing of the key or the code, which are in the exception and the log:

<!-- snippet: examples/doc-snippets/src/test/kotlin/dev/ryvn/kait/docs/durable/UnknownWrites.kt#unknown-told -->
```kotlin
import dev.ryvn.kait.Message
import kotlin.test.assertEquals

assertEquals(
    "Error: It is not known whether this was done: it may have taken effect, or it may not. Do not do it again. " +
        "Tell the user that it is not known whether it was done, and that it has to be checked. " +
        "Do not say that it was processed or started.",
    model.requests.last().messages.filterIsInstance<Message.ToolOutput>().last().text,
)
```

`why` is `StillRunning` while another worker may still be making the write, until the lease that its start recorded ends.
After that, and for the caller that made the write itself, it is `NoCheck`. A `durableStep` records no lease and
`toolWrites()` reads no clock, so there it is always `NoCheck`. That somebody asked and the other system knew nothing, or
that asking failed, is said by the `recordedWrite` that asked and in its WARN log line. The store does not keep it.

### Before you settle a step

A Started step may belong to a process that is still running its
block. Unless the run is leased ([Run leases](#run-leases)), the
store records no owner, lease or heartbeat, so
`listResumableRuns`, `loadRun` and `StoredRun.outcomeUnknown` show
a step in progress exactly like one whose process crashed. Kait
refuses only the late writer: whoever records the step's outcome
first wins, and the other's record attempt fails with KAIT-E126.
A step `callAfterApproval` started is the exception: its intent
carries `owner` and `leaseUntil`, and its owner calls the tool only
before `leaseUntil` on the store's time and cancels the handler
there, though not what the tool already started elsewhere. Outside a
run lease Kait does not enforce that lease on what you record, so
record such a step as failed only once `ExecutionStore.now()` has passed
`leaseUntil` ([The approval lease](stores.md#the-approval-lease)).
Reconcile a started step like this:

1. Decide that the step's owner is gone. Either you know it (the
   process running that run exited or was stopped, and nothing else
   resumes the run), or you apply a time bound you choose that
   exceeds your longest step, retries and deadlines included: the
   step is past it when `StepRecord.Started.startedAt`, the store's
   clock at the start, is longer ago than the bound. `startedAt` is
   null from a store that does not record it; then only the first
   way works. Otherwise leave the step and look again later, unless the
   other system already confirms the work as done: that stays true
   whatever the owner still does, so you may record it at any time.
2. Ask the other system what happened, by the idempotency key you
   sent it. A "not found" is no answer while the call can still land:
   see [when the other system has no record of it](#when-the-other-system-has-no-record-of-it).
3. Record what you confirmed, with the two extensions of
   `ExecutionStore` in `dev.ryvn.kait.core`. After
   `reconcileCompleted(runId, step, result)` the next `durableStep` call
   returns `result`, so pass the step's own result type; after
   `reconcileFailed(runId, step, reason)` it throws
   `DurableStepFailedException` with `reason`. For a step of a tool call
   that runs after approval, the next call gets them as the tool's
   result or failure. When a turn is resumed, its model reads them in
   place of the call's unknown result, also when a hook had reworded
   that result or the tool had named a key of its own in it
   (`ResumeOverOpenStepTest`). They write the record the runtime itself
   writes, and only for a step that is still started: KAIT-E126 here means
   another writer recorded first, so load the run and start again at 1,
   or, with the reason `RunFinished`, that the run was finished over the
   started step and takes no record any more: keep the other system's
   answer in your own records. A store that fails meanwhile is tried
   again as for the runtime's own records (`ReconcileStepsTest`). What the
   step holds in a [limit over every run](production.md#a-limit-over-every-run)
   is used after `reconcileCompleted` and given back after
   `reconcileFailed`.
4. Know what happens if step 1 was wrong and the owner was alive.
   Its effect can still happen after you recorded a result. Its own
   record attempt then fails with KAIT-E126 (`StaleVersion`, outcome
   `CheckpointFailure`) and your record stays, even a Failed record
   for an effect that happened. Only the idempotency key lets the
   other system deduplicate: whoever runs the work again, under a new
   step version, in another process or by hand, must send the same
   key, so the other system returns the first result instead of
   acting twice (`SqliteLiveOwnerReconcileTest`,
   `PostgresLiveOwnerReconcileTest`).

A Failed record you write in step 3 says only that you recorded a
failure: Kait does not check it against the other system. The snippet applies steps 1 to 3 with a time bound:

<!-- snippet: examples/doc-snippets/src/test/kotlin/dev/ryvn/kait/docs/durable/DurableSteps.kt#reconcile -->
```kotlin
import dev.ryvn.kait.StepKey
import dev.ryvn.kait.StepRecord
import java.time.Duration

val longestStep = Duration.ofMinutes(15) // longer than any booking takes, retries and a late arrival included
val step = StepKey("book-room", 1)
val stored = store.loadRun("booking-42") ?: return
val started = stored.stepRecord(step) as? StepRecord.Started ?: return
val startedAt = started.startedAt ?: return // no start time: reconcile only once you know the owner is gone
if (Duration.between(startedAt, clock.instant()) > longestStep) {
    val confirmation = findBooking() // ask the hotel, by your own idempotency key
    if (confirmation != null) {
        store.reconcileCompleted("booking-42", step, confirmation)
    } else {
        store.reconcileFailed("booking-42", step, "the hotel has no booking for this request")
    }
}
```

### When the other system has no record of it

`StepOutcomeUnknown` says that Kait has no recorded end. It does not
say that the call is over at the other system. Two situations end in
it:

- **Another process started the step.** A write of a turn and a call
  after approval record a lease, so a resume gets `StepRunning` until
  the lease ended and `StepOutcomeUnknown` after it. A `durableStep`
  records none, so there the next call gets it at once.
- **The same process made the call** and got no answer, for example
  because the connection broke or a tool timeout ended the wait. A turn
  does not end over such a write: its `start` or `resume` throws
  `StepOutcomeUnknown` at once, while the lease is still live and the
  other system may still be working on the call.

`ExecutionConflictException` tells them apart: `startedHere` is true
when the `start`, `resume` or run scope that throws started the step
itself, and `leaseUntil` is the lease end the step recorded, on the
store's time, or null. A `startedHere` of false does not say that the
call is over (`UnknownOutcomeSignalTest`).

In both, a request already sent can take effect after you asked about
it. So reconcile like this:

- Ask with the same idempotency key the call sent.
- When the other system has the call, record what it says.
- When it says "not found", treat that as "not yet known": record
  nothing and ask again later. It becomes an answer only once the call
  can no longer land: after the call's own timeout if the other system
  drops a request whose caller gave up, and otherwise once the time for
  which it keeps the key has passed.

Never record "not sent" on a first "not found". If the call lands after
that, your record is wrong, and a later attempt under another key, or
after the other system forgot the key, does the work twice.

### A step without an outside effect

A step whose block only reads or asks a model has nothing to ask the
other system about. Kait cannot tell a `durableStep` of that sort from a
write, so it stays started like any other. Write such work as a
[read step](#read-steps) instead: it records no start, so nothing stays
open after a crash, and the next call runs the block again.

For a `durableStep` that is already started: when its owner is gone
(step 1 above), record it as failed and raise its version; the block
then runs again:

<!-- snippet: examples/doc-snippets/src/test/kotlin/dev/ryvn/kait/docs/durable/DurableSteps.kt#repeat-no-effect -->
```kotlin
store.reconcileFailed("report-7", StepKey("draft-summary", 1), "no outside effect: the block only asks a model")
return agent.runScope(store, "report-7") {
    durableStep<String>("draft-summary", 2, boundTo = "report-7") { draft() }
}
```

Without the first line the old version stays started, so the run cannot
be finished and its record keeps asking you to reconcile it
(`DurableReconcileTest`). Do this only when no tool, request or nested
agent in the block writes anything.

## A step in your own transaction

`transactionStep` and `transactionStepIn` of `JdbcExecutionStore`
write the record of a step in the transaction that makes the change,
so a process that stops leaves both or neither. The step is never
left started by a stop, and there is nothing to reconcile.
[A change in your own database](guide/record-a-write.md#a-change-in-your-own-database)
shows both, in plain JDBC and in Spring, with their rules.

They are functions of the store and not of a run scope. Each takes a
run id of its own, and that run holds this one step: with the run id
of a scope that is open the change is not made.
Called in the block of a `readStep` they are not refused, so do not
do that. The rows are those of a finished run with one completed
durable step, which `loadRun`, `runRecord` and `deleteFinishedRuns`
treat as any other, and which a `durableStep` with the same ids and
`boundTo` reads as its own.

A deletion cannot come between a change and its record. It removes the
rows of a run in one transaction, under the same lock that a step takes
before it reads them. So a call that comes meanwhile waits, and then
finds the whole record or none.

## Read steps

Experimental. `readStep` is for work that has no outside effect, such as
a model call or a lookup, and whose result a later step needs. It records
only how the block ended:

<!-- snippet: examples/doc-snippets/src/test/kotlin/dev/ryvn/kait/docs/durable/DurableSteps.kt#read-step -->
```kotlin
agent.runScope(store, "letter-7") {
    val draft = readStep<String>("draft", 1, boundTo = "customer-7") {
        agent.invoke("Write the renewal letter for customer 7.").text
    }
    durableStep<String>("send", 1, boundTo = draft) { send("letter-7", draft) }
}
```

Once the draft is stored, every later run of this scope sends that
draft. Until then a restart writes another one, and nothing was sent.

**The model may be billed again at every crash, without a bound across
process deaths.** Kait keeps no count of the blocks that a process
started and did not end. Within one call, `retry` bounds the attempts:
one by default, `maxAttempts` with `ToolRetryPolicy.Transient`. Use
`durableStep` for a block that must not run twice.

What the block ends with decides what is recorded and what the next call
of the step does:

| The block | Recorded | This call | The next call |
|---|---|---|---|
| returns a value | the result | returns it | returns the recorded result, also after the run finished |
| throws `ToolException` or `ToolDeniedException` | Failed, `Permanent` | the same exception | `ReadStepFailedException` (KAIT-E148) |
| fails on every attempt that `Transient` allows | Failed, `RetriesUsedUp`, without the failure's text | the last failure, the earlier ones suppressed | KAIT-E148 |
| returns a value its serializer cannot encode | Failed, `ResultNotEncodable` | KAIT-E132 | KAIT-E148 |
| fails in any other way, one attempt without a `retry` policy included | nothing | the same exception | runs the block again |
| is cancelled, or its process stops | nothing | the cancellation | runs the block again |
| ends, and the store does not take the record | nothing | `ReadStepNotStoredException` (KAIT-E147) | runs the block again |

The last row is an ending of its own: done, not stored, and it may run
again. When the store fails, Kait repeats the save, up to three tries,
and never the block. Before it says "not stored" it reads the run back,
so a save whose answer was lost still counts. When a failure of the block is what the store did not
take, you get that failure with the KAIT-E147 suppressed into it. To run
a step that is recorded as failed again, fix the cause and raise its
version (`ReadStepTest`).

### No write in the block

A write in a block that may run again would be a repeated write, so Kait
refuses it with KAIT-E146 before the write's `allow` check is asked: a
write tool called by a nested agent, through the scope's `tools` port, or
through `Tool.admit`, `ManagedTool.call` or `asUnmanagedPort`; a
[child agent](guide/delegation.md), which may write; `durableStep`; and
`callAfterApproval`. Do the write after the read step, with what it
returned. The refusal ends the call, not the step: nothing is recorded
(`ReadStepWriteTest`).

Kait sees the coroutines of the block and those it starts. It does not
see an effect of your own code, such as an HTTP request the block sends,
nor a tool called from a coroutine without the block's context:
`GlobalScope`, `runBlocking`, a `CoroutineScope` of your own, or a run in
a `RunRegistry`.

### Rules for ids, nesting and owners

- **One id is one kind of step.** The payload carries the kind, the
  version and the hash of `boundTo`. A `durableStep`, a
  `callAfterApproval`, a turn or `reconcileCompleted` that finds a read
  step's record under its id throws KAIT-E133, and so does a `readStep`
  that finds theirs. Nothing runs and the record stays as it is
  (`StepKindTest`).
- **Give each parallel branch its own id**, such as `"summary-$index"`. A
  second call of a step whose block is running in this process throws
  KAIT-E126 `StepRunning`.
- **Inside a `durableStep`** a read step keeps its own record. When the
  outer block then fails and you raise the outer step's version, the
  read step returns what it recorded. What a read step throws ends the
  outer block by [its own rule](#when-the-block-throws), so KAIT-E147,
  KAIT-E148 and a failed model call leave the outer step started.
- **Inside a `readStep`** other read steps are allowed, a `durableStep`
  is not.
- **Without a run lease a run has no owner.** Kait checks that the run is
  open and still at the version the scope knows, before the block and
  before each repeat, but two processes may both run the block. The end
  that is stored first stays, and the other process gets KAIT-E147. Under
  a [run lease](#run-leases) the lease is checked at the same places and
  guards the save, so a worker whose lease ended stores nothing
  (`ReadStepLeaseTest`, `SqliteReadStepTest`).
- A result that is returned from the record adds nothing to the scope's
  `usage`: its tokens counted in the run that made it.
- A version of Kait without read steps does not know these records. Do
  not go back to one while a run with read steps is open; what
  0.2.0-alpha.2 does with such a run is in
  [compatibility](compatibility.md#two-versions-on-one-store).

## Turn steps

Experimental. `turnStep` runs one turn of an agent as a step of the run
scope. The turn may write and wait for a person, and each later entry of
the scope calls the same `turnStep` again:

| What the store has of the turn | What the call does |
|---|---|
| nothing | starts it |
| an answer | returns `Turn.Completed` with the answer and the run id, no model call |
| approvals that wait | returns `Turn.AwaitingApproval` with the same approvals |
| approvals that are decided | goes on with the turn |
| a turn cut off on the way | goes on from what it recorded; no recorded write runs again |
| a write without a known outcome | throws KAIT-E126 `StepOutcomeUnknown` with the turn's run id and the write's step |
| a failure that ended it | throws KAIT-E127, which names the writes that took effect |
| a request to stop | returns `Turn.Stopped` |

[Run a plan](guide/run-a-plan.md) has the whole example, the rules and
how to reconcile a write. Tested in `TurnStepCases` (kait-strategies) on
the in-memory store, SQLite and PostgreSQL.

## Run leases

Experimental. An execution store that implements `RunLeases`, as
`InMemoryExecutionStore` and `JdbcExecutionStore` do, lets one
worker at a time hold a run, so another worker can continue a run
whose worker stopped without entering a started step again:

<!-- snippet: kait-core/src/test/kotlin/dev/ryvn/kait/core/DurableStepLeaseTest.kt#run-lease -->
```kotlin
val booked = store.withRunLease("booking-42") {
    agent.runScope(store, "booking-42", Unit) {
        durableStep<String>("book-room", 1, boundTo = "room-7") { "booked room-7" }
    }
}
```

- `withRunLease` takes the run's lease, runs the block and gives the
  lease up when the block ends. A lease lasts 30 seconds on the
  store's time and is renewed every 10 seconds while the block runs;
  both are fixed. While another worker holds a live lease the call
  throws KAIT-E126 `StepRunning` without a step, and nothing runs;
  `leaseUntil` of the exception is the end of that lease, on the store's
  time, when the store read it.
- `start` and `streamTurn` take it for a new turn, and `resume` for a
  turn that has one ([Recovering turns](#recovering-turns)).
- A run created inside a lease is leased for good. Every change to
  it, from `durableStep`, `callAfterApproval` or your own store
  call, is accepted only from a coroutine of a live lease of it;
  anything else gets KAIT-E126 `StaleVersion` with no expected
  version, even a record identical to one already there. Approval
  decisions and reads need no lease. A run created outside any lease
  keeps the behaviour this page describes and cannot be leased; the
  JDBC store can enrol one only while no worker runs it
  ([stores](stores.md#run-leases)).
- Each lease of a run has a number one higher than the last, and a
  step records the number of the lease it was started under. A step
  an earlier lease left started is never started or entered again:
  `durableStep` throws KAIT-E126 `StepOutcomeUnknown` for it, even
  while a later lease is live. A second call of a step whose block
  still runs in this process gets `StepRunning` instead.
- When a renewal is refused, or none succeeded for 29 seconds, the
  block is cancelled and `withRunLease` throws KAIT-E126
  `StaleVersion` with the renewal failure as a suppressed exception;
  a caller that was cancelled itself gets its cancellation. The
  steps the block started stay started.
- The runtime checks the lease after it records a step's start and
  before it enters the block, before it returns a recorded result,
  and before a managed tool handler runs and before each retry. Call
  `checkRunLease(runId)` yourself before any other effect that no
  store write guards. A run scope uses the lease it was opened under
  for all its store calls, so a scope kept past its lease never
  borrows a later one.
- A lease cannot stop a request already sent: a call that left the
  worker before its lease ended may still land after another worker
  took over. That is why a later lease reports such a step unknown
  instead of running it again.
- The renewals run on threads of their own, apart from the block. So a
  block that holds its caller's only thread keeps its lease, as a
  blocking model client does in `runBlocking` or on a single-threaded
  dispatcher of yours, and so does one that runs while blocking calls
  hold every thread of `Dispatchers.Default` and `Dispatchers.IO`
  (`InMemoryRunLeasesTest`, `SqliteRunLeasesTest`,
  `PostgresRunLeasesTest`).
- It follows that a blocking call that never returns keeps its run while
  its process lives: nobody else takes the run over, and the `timeout` of
  the agent cannot end a call that holds its thread. Give a blocking
  client a timeout of its own.

To reconcile a step another lease left started, record what the other
system confirmed, by your idempotency key, with `reconcileCompleted` or
`reconcileFailed`, as in steps 2 and 3 of
[Reconciling a started step](#reconciling-a-started-step). Both take the
lease themselves when the caller holds none, and throw `StepRunning`
while another worker holds it. The lease
answers step 1: the lease that started the step ended before yours
began. A write call of a turn, and a step `callAfterApproval` started,
has a lease of its own in its intent (`leaseUntil`): the run timeout of
the agent and 30 seconds, or the `lease` its approval sets. The store
takes `reconcileCompleted` for it at once. It refuses `reconcileFailed`
with `StepRunning` until that lease ended as well, and the exception's
`leaseUntil` says when, because a request already sent can still
arrive. The bounded model of this design and what it checks are in
[Verification](../verification/README.md).

## Finishing a run

A run scope leaves its run `Running`, so `listResumableRuns` keeps
listing it until you finish it, once its last scope returned:

<!-- snippet: examples/doc-snippets/src/test/kotlin/dev/ryvn/kait/docs/durable/DurableSteps.kt#finish-run -->
```kotlin
import dev.ryvn.kait.core.finishRun

store.finishRun(runId)
```

`finishRun` (in `dev.ryvn.kait.core`) saves the run `Finished` at the
version it read and reads it again when another writer changed it
meanwhile, five times in all; then it throws that conflict (KAIT-E126,
`StaleVersion`). The state, the steps and the approvals stay readable.
A finished run is left as it is, so a job may call it again. A run with
a started step is refused with `StepOutcomeUnknown` and the step's name,
because a finished run takes no record of what that step did: reconcile
it first, or pass `evenWithStartedSteps = true` to give up on ever
recording it. `reconcileCompleted` and `reconcileFailed` then throw
KAIT-E126 `RunFinished`, which names the step. `finishRun` takes the
lease of a leased run itself when the caller holds none; while another
worker holds it, the call throws `StepRunning` with the end of that
lease in `leaseUntil`. Tested in
`FinishRunTest`. A run with a [turn step](#turn-steps) whose turn is
still open is refused with KAIT-E255, which names that turn's run.

## Recovering turns

Experimental. On a store with [run leases](#run-leases) every new turn
runs under the lease of its run, from `start` until it returns. So a
second `resume` of a turn that is at work, from any process, throws
KAIT-E126 `StepRunning` before it asks the model, and `leaseUntil` says
when the lease ends unless its worker renews it. A turn that waits for a
person holds no lease.

`agent.recoverTurns { owner -> context }` (in `dev.ryvn.kait.core`)
resumes the turns whose worker is gone, one after another, and returns
what it found. Finished turns and turns that only wait for an approval
are left out:

| Result | When |
|---|---|
| `Resumed(turn)` | the lease was free: the turn went on, as with `resume` |
| `StillRunning(until)` | a worker holds the turn, or a write that a stopped worker sent may still take effect |
| `NeedsAPerson(openWrites)` | a write has no recorded end; it is neither sent again nor settled: [reconcile](#reconciling-a-started-step) it, and the next call goes on. A turn that went on after such a write and now waits for an approval is returned too |
| `Refused(error)` | the turn ran under another configuration or without a lease (KAIT-E221), or its context or its `resume` failed |

- Call it when the application starts and then from your scheduler, in
  one instance or in all: of two calls at once, one resumes each turn.
- `owner` is the `TurnOwner` that `start` got, which `StoredRun.turnOwner()`
  reads too. The store keeps no context, so you build it.
- Each turn keeps the hash of the configuration it runs under, which is
  what `manifest()` returns. `recoverTurns` refuses a turn of another one,
  because it may be another agent's on the same store. A release that
  changes the model, the tools, the limits or the version of Kait changes
  it too: when every turn of the store is this agent's, pass
  `evenWithChangedAgent = true`. The instructions are not in it, so give
  two agents that differ in nothing else a store each. `resume` alone
  makes no such check for a turn that is at work.
- A turn that Kait 0.3 or earlier started has no lease and is refused.
  Continue it with `resume` once the process that ran it is gone.
- A worker that cannot renew for 29 seconds, because it was suspended or
  its connection pool gave it no connection, loses its turn: `start`
  throws KAIT-E126, and a later `resume` goes on. A recorded step does
  not run again; the model may be asked again. A call that blocks its
  caller's thread does not lose the turn ([Run leases](#run-leases)).
- At most `limit` turns, by default 100, are taken up in one call.

Tested in `RecoverTurnsTest`, `SqliteTurnResumeTest` and
`PostgresTurnResumeTest`. A whole job is in
[Finish the runs a stopped instance left](recipes/finish-stopped-runs.md).

## Stopping a run

Experimental. `stopRun` (in `dev.ryvn.kait.core`) asks a stored run to
stop and says what the run has done so far. Call it from any process
that has the store:

<!-- snippet: examples/doc-snippets/src/test/kotlin/dev/ryvn/kait/docs/durable/StopRuns.kt#stop-run -->
```kotlin
import dev.ryvn.kait.core.stopRun

val stop = store.stopRun(runId, by = "ada", reason = "wrong customer")
if (!stop.stopped) println("asked; the call that is running ends first")
stop.completedWrites.forEach { println("done: ${it.toolName}") }
stop.unknownWrites.forEach { println("ask the other system: ${it.toolName} ${it.idempotencyKey}") }
stop.notStarted.forEach { println("never ran: ${it.toolName}") }
```

**A request is not a stop.** Once it is stored, the store refuses the
start of every further step of the run, whichever process runs it. A
handler that has started is left to end, and its end is recorded. The
worker reads the request before each model attempt and each read, and
stops there. `stopped` is true once the run and the runs of its [child
agents](guide/delegation.md) stand still; until then read
`store.runStop(runId)` again.

By default the run is over. With `resumable = true` it rests, and goes
on later from the same place:

<!-- snippet: examples/doc-snippets/src/test/kotlin/dev/ryvn/kait/docs/durable/StopRuns.kt#stop-resumable -->
```kotlin
store.stopRun(runId, by = "ops", reason = "deploy", resumable = true)
```

<!-- snippet: examples/doc-snippets/src/test/kotlin/dev/ryvn/kait/docs/durable/StopRuns.kt#stop-resumed -->
```kotlin
val turn = agent.resume(runId, owner)
```

| | `stopRun(runId, by)` | with `resumable = true` |
|---|---|---|
| `start` or `resume` returns | `Turn.Stopped` | `Turn.Stopped` |
| The run is then | `Finished` | `Waiting` |
| A later `resume` | is refused with `RunFinished` | goes on; the calls that never ran are made then |
| A run that waits for a person | is finished at once, and a "yes" given before runs nothing | keeps waiting; a `resume` goes on |
| A write without a recorded end | keeps the turn open: `start` or `resume` throws `StepOutcomeUnknown` and `next` is `reconcile`. [Reconcile](#reconciling-a-started-step) it, then `resume` finishes the turn without asking the model | the run rests; a `resume` is refused until the write is [reconciled](#reconciling-a-started-step) |

What the answer holds:

| Field | What it lists |
|---|---|
| `request` | who asked, why and when, and whether the run saw the request |
| `stopped`, `seenAtStep` | whether the run stands still, and the model step at which it stopped |
| `completedWrites` | the writes that took effect |
| `unknownWrites` | the writes that started and have no recorded end: ask the other system by the idempotency key |
| `notStarted` | the calls the model asked for whose handlers never ran |

Rules:

- **Asking twice** changes nothing and returns the first request. Two
  requests replace one: a request to finish replaces a resumable one,
  and a resumable one the run has already stopped for is replaced by
  the next.
- **Child agents** below the run get the same request. One asked of a
  child's own run stops that run: after a request to finish, the
  parent goes on and reads the call as failed; a resumable one rests
  the parent with it.
- **A turn step's turn** gets the request of the plan's run too, and
  `turnStep` returns `Turn.Stopped`.
- **In a run scope** the next step, read or tool call that would start
  throws `ExecutionConflictException` with `StopRequested`. The scope
  decides what to do then, and starts no further step; undo earlier
  steps under a new run id. After a request to finish, call
  `finishRun` once the scope returned.
- **A run at rest** (`Waiting`) is saved as `Running` before a resumed
  turn or a scope starts work in it, so that a stop requested
  meanwhile reaches that work. After the scope it rests again.
- **`by` and `reason`** (at most 1000 characters on one line) stay with
  the run in the store. No event and no model gets them.
- **A run whose process is gone** stays `Running`, and `stopped` false,
  until a `resume` comes to the request or you call `finishRun`.
- **A finished run** that nobody asked to stop throws KAIT-E126
  `RunFinished`; a store that takes no requests, KAIT-E252.

A worker of version 0.2 does not look for the request:
[two versions on one store](compatibility.md#two-versions-on-one-store).
Tested in `StopRunTest`, `StopRunChildTest` and `JdbcStopRunTest`.

## What happened to this run?

Experimental. A store that implements `RunRecords`, as
`InMemoryExecutionStore` and `JdbcExecutionStore` do, keeps a record
of each run: one call returns the last failure, the writes that may
have landed, what to do next, and the events behind that answer.

<!-- snippet: examples/doc-snippets/src/test/kotlin/dev/ryvn/kait/docs/durable/DurableSteps.kt#run-record -->
```kotlin
println(store.runRecord("order-7"))
```

For a run whose process stopped while its `charge-card` step was
charging the card, it prints one line:

```text
{"summary":{"status":"incomplete","lastCode":null,"next":"reconcile","uncertain":["o1"]},"read":{"atMs":1803891600000,"leaseLive":false,"stepLeaseLive":false,"awaitingDecision":false,"approvalExpired":false,"runFinished":false},"format":2,"table":2,"recordId":"3b0f6d2a-5c1e-4f7a-9d2b-8e4c1a7f0b65","coverage":"fromCreation","through":2,"events":[{"seq":0,"atMs":1803891600000,"kind":"run.created","version":1,"status":"Running"},{"seq":1,"atMs":1803891600000,"kind":"config.used","config":"b923c3ee493209f0160397db94f757209aa016eab2335a52a3c755ced83bf3a4"},{"seq":2,"atMs":1803891600000,"kind":"step.started","op":"o1","version":2,"write":true}]}
```

The summary comes first. `status` is `running`, `paused`,
`incomplete`, `failed`, `returned` or `finished`. `lastCode` is the
code of the last failure in the record, a `KAIT-E` code,
`CANCELLED`, `TIMEOUT` or `OTHER`, or null. `uncertain` lists the
writes that may have happened without a recorded outcome: here `o1`,
the step that was started and never ended. An entry leaves it when that
write ended with a known outcome, when a later call with the same
idempotency key completed, or when the durable step it ran in ended. A
repeat that failed or was refused does not take it out, since it says
nothing about the first call. `childWrites` is there only when a
[child agent](guide/delegation.md) left a write without an outcome: one
object for each, with the child's `runId`, the `tool` and the `step` to
reconcile in that run, while `uncertain` names the call that delegated.
`next` says what to do, in this order of precedence:

- `done`: the run finished and `uncertain` is empty, so there is
  nothing left to do, also while a lease of the run is still live. For a
  turn it is said only once the run is saved finished. It is also the
  answer when the last scope opened on the run returned and nothing
  below applies.
- `wait`: a live run lease or approval lease means a worker may still
  be running the run, or a write in `uncertain`, so read the record
  again once that lease ended.
- `reconcile`: a write in `uncertain` may have landed, so ask the
  other system by its idempotency key and record what it says, also
  after a durable step whose block failed with an unknown outcome, as in
  [Reconciling a started step](#reconciling-a-started-step), instead
  of running it again. A write called through the scope's `tools` port
  outside a durable step has no step to reconcile: ask the other system
  by its key, and make the same call again under that key only once it
  says that the write did not take effect. The write leaves `uncertain`
  once such a call completed.
- `inspect`: the record cannot tell what is safe, because the run was
  written before its store kept records or failed with a code that
  running it again repeats, so read the events and that code's row in
  [errors](errors.md) before you act. The same goes for a run that
  failed after one of its durable steps was recorded failed, whatever
  the code: running it again throws that step's KAIT-E127, or KAIT-E148
  for a read step, without running the block. A failed write call of a turn and a denied approval
  do not count: a resume reads those back as the tool's result.
- `decide`: the run waits for a person, so decide its pending approval
  (`decide`, or `decideApproval` on the store) and then resume it.
- `resume`: nothing is uncertain and the run did not finish, so run it
  again under the same run id, and the steps it recorded do not run
  again.

More than one of the last three can apply. A run written before its
store kept records is `inspect`. Otherwise a run whose last scope or
turn call never ended is `resume`, then a run with a pending approval is
`decide`, and only then does the code of the last failure choose between
`inspect` and `resume`.

`events` are in sequence order from 0, with no gap, each with the
store's time in epoch milliseconds (`atMs`). The store records its own
changes in the same write as the change, so a change and its event
commit or roll back together:

| Kind | Fields | Recorded when |
|---|---|---|
| `run.created` | `version`, `epoch` when leased | the run is created |
| `run.checkpoint`, `run.paused`, `run.resumed` | `version` | the run is saved: paused when it starts to wait, resumed when it stops waiting |
| `run.finished` | `version` | the run is saved finished; the record is sealed and refuses later events |
| `step.started`, `step.completed`, `step.failed` | `op`, `version`, `write` (false for the end of a [read step](#read-steps), which has no start) | a step's start, result or failure is recorded |
| `approval.requested`, `approval.approved`, `approval.denied`, `approval.expired`, `approval.used` | `op`, `approval`, `version` | an approval is requested, decided, decided after it expired, or used by the step it approved |
| `run.stopRequested` | `ending`: `finish` or `resumable` | someone asks for the run to stop; who and why are in no event, and it says that it was asked, not that the run stopped |
| `lease.acquired`, `lease.lost`, `lease.released` | `epoch` | a run lease is taken, taken over from a lease that was not given up, or given up |

The agent records what it does in a run that its store keeps, with
no setting: a turn from `start` and `resume`, and a `runScope` once
its run exists. A request to a model or a call of a handler is
recorded before it is made. Each of these events is a write of its
own, apart from the store's changes, so a process that stops between
a change and its event leaves the change without the event; that is
why a started write is read from the step events above, which the
store writes itself. `call` is a random id of one logical model or
tool call, the same for its attempts and retries:

| Kind | Fields | Recorded when |
|---|---|---|
| `config.used` | `config`, the SHA-256 of the configuration | before the first thing a `start`, a `resume` or a run scope does, as in [which configuration a run worked under](#which-configuration-a-run-worked-under) |
| `model.started`, `model.completed`, `model.failed` | `call`, `step`; `offered` when the model was offered other tools than the configuration's; token counts when completed, `code` when failed | a model call starts and ends, its retries included |
| `attempt.started`, `attempt.completed`, `attempt.failed` | `call`, `attempt`, `target` (`model` or `tool`); `durationMs` when ended; `code` and HTTP `status` when failed | one provider request or one handler run starts and ends |
| `retry.scheduled`, `retry.abandoned` | `call`, `attempt`; `delayMs`, `source` (`policy`, or `header` for a provider's retry hint) and `code` when scheduled | a failed attempt is retried after a wait, or it is not: the retries ran out, or the wait was over `maxRetryAfter` or the run's end |
| `tool.proposed` | `op`, `call`, `traversal`, `write`; `within`, the step's alias, for a call made in the block of a durable step | the model's tool call reaches the agent, one that is refused at once included, such as a call from a reply that was cut off |
| `tool.moved` | `op`, `call`, `traversal`, `from`, `event`, `to`; `outcome` when it ended; `key` on the move to `Executing` of a write that has a key function and no step of its own | the call moves through its states, as in [tool operation states](tool-operation-states.md); `HandlerCalled` is recorded before the handler runs |
| `tool.replayed`, `tool.substituted` | `op`, `call`, `outcome` | a recorded result is returned without the handler, or middleware answered without it |
| `child.linked`, `child.returned` | `op`, `childRecordId` | a call was given a [child agent's](guide/delegation.md) run, before that run starts; the child's answer became the call's result |
| `child.write` | `op`, `childRecordId`, `childRun`, `tool`, `childStep`, `outcome` | a write below the call has no known outcome (`Unknown`), or one that had none has been recorded since; for a child that failed, also each write that took effect |
| `error.raised` | `code`, `op` | a durable step's block threw, on its last attempt |
| `run.returned`, `run.failed`, `run.cancelled` | `version`; `code` when failed or cancelled | a scope returned or a turn paused; the turn or scope failed or was cancelled. A turn that completed records none of them: `run.finished` is its end |

A plain read tool call adds six events, a model call four, and each
`start`, `resume` or run scope that does something one. When an
event before a handler cannot be written the call fails and its
handler does not run. When one after a write's handler cannot be
written, a write with a step of its own, whose end that step already
holds, keeps that end and the turn fails with what the store threw; any
other write ends with KAIT-E123, since it may have landed. One that a [full record](stores.md#run-records) refuses is left
out instead when a step records the end of the call, or of the block it
ran in. Not recorded: model and tool calls a `runScope` begins before
its run exists, left out whole even when the run is created while they
run; the step and index of a tool call, and anything an agent
called inside a tool does, which goes to that agent's own record when
its run keeps one. A child agent's run has its own record, whose
`recordId` is the `childRecordId` of the events above; neither record
holds the child's text. While the child waits for
a person the root's summary says `paused` and `resume`, and the child's
says `decide`: decide through the root run all the same.

A call has one attempt open in the record at a time. When a
`wrapModelCall` middleware calls its handler twice at once, the attempt
that found another open is recorded once that one has ended, its start
and its end together: its `durationMs` is its own, but its place and
`atMs` say when it was recorded, not when its request was sent. An
attempt that still runs when its model call ends may lack its end, or be
missing.

A record holds no model text, prompt, argument, result, user,
principal, idempotency key, exception message or lease nonce, and no
conversation or approval id. It holds a run id, a tool name and a step
id in one place only: a `child.write` event, and the `childWrites` of
the summary built from it, name a child agent's write by the child's
run id, the tool's name and the step id, because that is what you need
to reconcile it, and never by its arguments or its result. The turn of
a [turn step](#turn-steps) is told of as a child agent's run is. The child's
run id is a hash (`kait:child:v1:` and 64 hex digits) and the step id
counts the model step and the call (`tool-call:0:1`). `offered` of a
`model.started` event names tools too. So names of tools are the only
words of your own in a record. Every other step or
tool call shows as `o1`, `o2`, an approval as `a1` and an idempotency
key as `k1`, numbered in the order the run first named them; the store
keeps the map from those to the real ids, and to a hash of the key, to
itself.

This version writes run record format 2. A record that 0.2.0-alpha.2
wrote is in format 1 and becomes format 2 with the first event this
version adds. An older build refuses a record with a kind or field it
does not know, such as `config.used` or `offered`, with KAIT-E228: read
it with this version or a later one.
A run that a JDBC store migrated from schema version 5 has
`coverage` `legacyPrefixMissing` and the events since the migration
only; its summary says `inspect` until it finishes. `runRecord` throws
KAIT-E126 `RunNotFound` for a run the store does not have, and
KAIT-E228 for a record it cannot replay, naming the first bad event;
it never renumbers or drops one. What the store writes for it and how
long it keeps it: [stores](stores.md#run-records).

### Which configuration a run worked under

Experimental. `agent.manifest()` says how an agent is set up: its tools
with their descriptions and schemas, restrictions, middleware, limits,
model and stores, and the version of Kait. It holds what your code
declares, and no key, URL, prompt or argument. Each `start`, `resume`
and run scope names in the run's record the manifest it works under,
before it asks a model or runs a tool, and the store keeps each
manifest once. After a deploy between a pause and its `resume`, the run
shows both:

<!-- snippet: examples/doc-snippets/src/test/kotlin/dev/ryvn/kait/docs/durable/DurableSteps.kt#run-configurations -->
```kotlin
import dev.ryvn.kait.manifest

val used = store.runConfigurations("order-7")
if (used.size > 1) println("order-7 worked under ${used.size} configurations")
if (used.lastOrNull() != agent.manifest()) println("the agent has changed since")
```

They come in the order the run used them, one that did not change once.
An entry is null for work under a configuration that was not recorded,
as all work of 0.2.0-alpha.2 is: Kait does not guess it from the agent
you have now. The list is empty for a run that has done nothing yet.
A `resume` under other tools, rules or limits is recorded and not
refused for that; what it does refuse is KAIT-E221 in
[errors](errors.md). A run scope names the store it was given.

### What an agent leaves open

Experimental. The last field of the manifest, `notEstablished`, lists
what this setup cannot tell you or does not do, so read it before you
rely on an agent that writes:

<!-- snippet: examples/doc-snippets/src/test/kotlin/dev/ryvn/kait/docs/durable/DurableSteps.kt#not-established -->
```kotlin
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject

for (row in agent.manifest().getValue("notEstablished").jsonArray) {
    println("${row.jsonObject["where"]}: ${row.jsonObject["says"]}")
}
```

`where` names the tools, the middleware or the store that a row is
about, and is empty for the whole agent. `class` is `takenOver` when
somebody else answers for it, `weaker` when it holds in part,
`cannotBeVerified` when it may hold and Kait cannot tell, and `lost`
when it does not hold. `faults` names the faults with which
[`verifyWrites`](guide/verify.md) can show it in your application, and
is empty when it cannot. The list is complete over what this version of
Kait looks at, not over your application: it is made from names and
flags, never from your code. It is about the setup, so it is the same
before and after a run. For one run,
[`allWritesCompleted`](completed-tool-calls.md#which-calls-a-run-made-and-whether-every-write-went-through)
of its result says whether its writes are known to have completed, and
its record says what became of each.

## The serializer

The result is stored through a caller-supplied serializer: the
reified overload infers `serializer<T>()`, or pass a `KSerializer`
explicitly. `durableStep` records:

| Record | Payload |
|---|---|
| intent (`startStep`) | `{"step":<id>,"version":<version>,"boundTo":"sha256:<hex>"}` |
| result (`completeStep`) | `{"v":1,"result":<the result as the step's serializer encodes it>}` |
| failure (`failStep`) | `{"v":1,"type":<exception class>,"code":<its KAIT-E code>,"message":<its message>}` |

`readStep` records no intent, so the end says what it is of:

| Record | Payload |
|---|---|
| result (`completeStep`) | `{"v":1,"kind":"read","version":<version>,"boundTo":"sha256:<hex>","result":<the encoded result>}` |
| failure (`failStep`) | `{"v":1,"kind":"read","version":<version>,"boundTo":"sha256:<hex>","end":<`Permanent`, `RetriesUsedUp` or `ResultNotEncodable`>,"type":<exception class>,"code":<its KAIT-E code>,"message":<its message, not for `RetriesUsedUp`>,"attempts":<runs of the block>}` |

`turnStep` records the run of its turn, so that a later entry finds it:

| Record | Payload |
|---|---|
| intent (`startStep`) | `{"step":<id>,"version":<version>,"boundTo":"sha256:<hex>","turn":<run id of the turn>,"limits":[<its count toward the 64 of one run>]}` |
| result (`completeStep`) | `{"v":1,"outcome":"completed","text":<the answer>}` |
| failure (`failStep`) | `{"v":1,"type":"Turn" or "Stopped","code":<the KAIT-E code that ended the turn>,"message":<what took effect in it>}` |

`reconcileCompleted` records the same result, and `reconcileFailed` the
same failure with the type `Reconciled` and no code. With `by` or `note`
the end has one more field, `settled`:

| End recorded by | Payload |
|---|---|
| `reconcileCompleted` of a durable step | `{"v":1,"result":<the encoded result>,"settled":{"by":<who>,"note":<their note>,"at":<the time>}}` |
| `reconcileFailed` of a durable step or a turn step | `{"v":1,"type":"Reconciled","message":<the reason>,"settled":{"by":<who>,"note":<their note>,"at":<the time>}}` |
| either, of a tool call; `reconcileCompleted` of a turn step | `{"v":1,"outcome":"completed" or "failed","text":<the answer or the reason>,"settled":{"by":<who>,"note":<their note>,"at":<the time>}}` |

In `settled`, `at` is always there, on the store's time and as text such
as `2026-01-05T10:00:00Z`; `by` and `note` are there when they were
given. An end that was settled without either has no `settled`, and is
byte for byte what earlier versions record. 0.3.0-alpha.1 reads an end
with it as one without it (`SettledStepsEarlierReleaseTest`).

Only the exceptions that say nothing took effect are recorded
([When the block throws](#when-the-block-throws)), so the message is
one you or Kait wrote, never a driver's or a client library's, which
may quote a parameter or a response body. A recorded failure is read
leniently: its `message` field, else its `type`, else the whole payload. A recorded result is read strictly:
a payload in another shape, or a result the serializer cannot
decode, throws KAIT-E132 instead of running the block again, because
a completed record is final. The result type must round-trip
through its serializer — a type that only encodes, or whose shape
changed since the result was stored, fails this way. Correct the
record in the store. Keep stored result types small and stable, like
a confirmation reference, not a whole domain object.

A result that is a `JsonElement` is recorded with every number as it
was written, `19.90` as `19.90`, and so are the arguments of a tool call
in a turn: an approval is bound to the spelling of its arguments, so a
call made from a recorded result still matches it. JSON inside a result
type of your own is recorded as its serializer writes it, `19.90` as
`19.9`, and an approval of one spelling does not permit the other
(`StepResultNumberSpellingTest`).

Two changes are not caught. A new field with a default decodes with
that default. And the result is encoded with the default `Json`,
which leaves out a field equal to its default, so changing a default
value (say `currency = "USD"` to `"EUR"`) changes what a replayed
step returns, with no error. Mark such fields `@EncodeDefault`
(experimental in kotlinx.serialization) so the value is stored, or
raise the step version when a default changes.

## Versioning a step

`StepKey(id, version)` is the step's identity. Raise the version
when the step means something new — a different external call, a
different result shape — so an old record is never mistaken for the
new step; different input on the same key is caught by `boundTo`
(KAIT-E133), not by the version. Note the consequence: a bumped version
has no record, so its block runs even if the old version completed.
Only bump when running again is correct. Changing the block's code
without bumping the version means a completed record still wins and
the new code does not run for that run.

## What it does not guarantee

- It does not make the external call idempotent. If the block's
  effect happened but the result was never recorded, the step is
  unknown, not undone. Send your own idempotency key to the other
  system so reconciliation can ask what happened. The recorded
  intent holds the step id, the version and the hash of `boundTo`,
  not a caller-supplied key.
- It does not resume arbitrary Kotlin code. Only the step records
  survive; your function re-enters from the top and must reach the
  same steps with the same ids. Keep step ids stable and independent
  of loop order that can change between attempts.
- It does not finish the run, because it cannot know that no other
  scope of the run follows. Call `store.finishRun(runId)` when your
  strategy is done ([Finishing a run](#finishing-a-run)). A scope
  whose run id the store does not know creates the run as `Running`
  with the state `{}`; after that the state is yours, and durable
  steps never read or change it (`DurableStepTest`).
  `callAfterApproval` only switches the status between `Running` and
  `Waiting` and keeps its approvals beside the state
  ([Conversation and execution stores](stores.md)).
- It does not coordinate two scopes racing the same step in
  different processes beyond the store's version check: one writer
  wins, the other gets KAIT-E126 or, once the winner completed, the
  recorded result. It never merges or re-runs. `TwoProcessTest` in
  kait-store-jdbc checks this with two JVMs.
- Outside a run lease it does not know whether a run's process is
  alive. There is no owner, lease or heartbeat, so a reconciler that
  records a result for a step whose owner is still running wins the
  record, and the owner's effect can still happen after it; the
  owner then gets KAIT-E126. Follow the procedure in
  [Reconciling a started step](#reconciling-a-started-step), or
  lease the run ([Run leases](#run-leases)).
- It does not carry anything else across a restart. A run scope
  records only durable steps and approval calls. In a new process:
    - the budget starts again from zero, because usage and the budget
      meters live in memory, so a run split across a restart can spend
      up to the budget in each process;
    - model calls run again and are billed again;
    - a plain `tools.call(...)` runs again, and two processes running
      one scope both run it; a `WriteRepeat.NewWrite` write is refused
      there outside a durable step (KAIT-E218), since its key
      `<run id>:<step>:<index>` could name a different write after a
      restart, so it runs again only under the key its key function
      derives (see
      [When a write can run twice](production.md#when-a-write-can-run-twice)).
- The in-memory execution store loses everything on restart. Use
  the JDBC store for anything that must actually survive one; it is
  experimental and on Maven Central from 0.2.0-alpha.2.
