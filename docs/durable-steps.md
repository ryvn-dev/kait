# Durable steps

Experimental: `durableStep` and the execution store need
`@OptIn(ExperimentalKaitApi::class)` and may change before 1.0.
See [docs/stores.md](stores.md) for the stores themselves.

A durable step records one unit of work in an execution store before
it runs, and its confirmed result or failure after. Re-entering the
same run later — in the same process or another one — reuses the
record instead of running the work again. It is the building block
for work that must survive a restart without repeating an external
effect: a booking, a payment, a sent message.

Open a store-backed run scope with a stable run id, then wrap each
unit of work:

<!-- snippet: examples/doc-snippets/src/test/kotlin/dev/ryvn/kait/docs/durable/DurableSteps.kt#durable-step -->
```kotlin
return agent.runScope(store, "booking-42") {
    durableStep<BookingConfirmation>("book-room", 1) {
        bookRoom()
    }
}
```

The run id is yours: derive it from the business operation (an
order id, a booking intent id), not from a request. Two scopes
opened with the same run id and the same store see the same steps.
A scope opened without a store cannot run durable steps: calling
one fails with KAIT-E210 and names the fix.

## What it guarantees

Each call first loads the run (creating it, `Running`, when absent),
then acts on the stored record for `StepKey(id, version)`:

- **Completed**: the stored result is decoded and returned; the
  block does not run again. This holds across scopes and processes
  that share the store.
- **Failed**: the recorded failure is rethrown as
  `DurableStepFailedException` (KAIT-E127) with the recorded
  message; the block does not run again. Only a failure the block
  itself threw is recorded this way.
- **Started**: a previous attempt recorded its intent but no
  outcome. The outcome is unknown — the external effect may or may
  not have happened — so the call throws
  `ExecutionConflictException` (KAIT-E126, reason
  `StepOutcomeUnknown`, outcome `UnknownOutcome`) and never starts
  the step again. Reconcile with the other system first, then record
  the outcome in the store (`completeStep` or `failStep`) yourself;
  see [docs/stores.md](stores.md).
- **No record**: the intent is persisted (`startStep`) before the
  block runs, then the result (`completeStep`) or the failure
  (`failStep`) is persisted after. If the process dies in between,
  the step is left Started, which is the unknown case above — never
  a silent re-run.

Store writes from one scope are serialized and version-checked: the
scope holds one run version and every write names it. If another
writer changed the run in between, the write records nothing and
throws `ExecutionConflictException` (KAIT-E126, reason
`StaleVersion`). Kait never retries that write for you, and never
re-runs a block whose outcome it cannot prove. Child scopes share
the parent scope's durable state and run id.

## Cancellation

Cancelling the coroutine while the block runs leaves the step
Started: no failure is recorded, because cancellation says nothing
about whether the external effect happened. The next attempt sees
the unknown-outcome case above. The same applies to a timeout that
cancels the block. If you need a step to be recorded as failed,
the block must throw that failure itself, before any external
effect it cannot confirm.

## The serializer

The result is stored through a caller-supplied serializer: the
reified overload infers `serializer<T>()`, or pass a `KSerializer`
explicitly. The stored envelope is `{"v":1,"result":...}`; a
recorded failure stores `{"v":1,"type":...,"message":...}`. The
result type must round-trip through that serializer — a type that
only encodes, or whose shape changed since the result was stored,
fails when a later scope tries to decode it. Keep stored result
types small and stable, like a confirmation reference, not a whole
domain object.

## Versioning a step

`StepKey(id, version)` is the step's identity. Raise the version
when the step means something new — different inputs, a different
external call, a different result shape — so an old record is never
mistaken for the new step. Note the consequence: a bumped version
has no record, so its block runs even if the old version completed.
Only bump when running again is correct. Changing the block's code
without bumping the version means a completed record still wins and
the new code does not run for that run.

## What it does not guarantee

- It does not make the external call idempotent. If the block's
  effect happened but the result was never recorded, the step is
  unknown, not undone. Send your own idempotency key to the other
  system so reconciliation can ask what happened. The recorded
  intent currently holds only the step id and version, not a
  caller-supplied key.
- It does not resume arbitrary Kotlin code. Only the step records
  survive; your function re-enters from the top and must reach the
  same steps with the same ids. Keep step ids stable and independent
  of loop order that can change between attempts.
- It does not finish the run. The scope creates the run as
  `Running` and records steps; marking it `Finished` or `Waiting`,
  and pending approvals, are store operations you drive yourself
  for now.
- It does not coordinate two scopes racing the same step in
  different processes beyond the store's version check: one writer
  wins, the other gets KAIT-E126. It never merges or re-runs.
- The in-memory execution store loses everything on restart. Use
  the JDBC store for anything that must actually survive one; it is
  experimental and unpublished for the alpha.
