# Verification

Three TLA+ models, as designed for Kait 0.2, checked with the TLC model
checker: one managed tool operation with human approval
(`tla/ToolOperation.tla`, the sections below), the durable steps
of one run under a run lease (`tla/DurableStep.tla`,
[Durable steps under a run lease](#durable-steps-under-a-run-lease)),
and one run that hands a task to a child run (`tla/ChildRun.tla`,
[A child run under two leases](#a-child-run-under-two-leases)).

Evidence label for everything in this folder:

> Model-checked within the stated bounds, against a model of the
> design; not yet tied to the implementation.

No claim is made about the Kotlin code. No conformance run exists
yet: no trace of the implementation has been replayed into the model.
The model describes the 0.2 target design, not the code on `main`.
TLC is not a build dependency.

## What is modelled

`tla/ToolOperation.tla`:

- An operation's twelve states: Proposed, Denied, AwaitingApproval,
  Rejected, Expired, Authorized, Substituted, Executing, Confirmed,
  Failed, Unknown, Cancelled.
- Approvals (Pending, Approved, Denied, Expired, Used), bound to the
  operation, the arguments hash and the approver rule, expiring on
  the store's clock, which only moves forward.
- Approval with changed arguments. The approver of an editable call
  may approve it with other arguments; the approval keeps the
  requested ones and records the approved ones. A process that reads
  the approval runs the call with the approved arguments, and the gate
  is asked about them again. One argument value is never proposed by
  the model and is refused by the gate for the editable write, so
  only an approver's change can name it.
- The expiry sweep: one versioned write that finishes the run while
  an operation waits for a person, none is Executing, and every
  approval expired at least a grace period ago. A finished run is
  never resumed and its approvals are never decided.
- A versioned store with compare-and-set. The version number is
  modelled as "has anything been written since this process read":
  that gives the same compare-and-set outcomes.
- An owner lease on Executing. The write that records Executing also
  records its owner and a lease end on the store's clock. Only the
  owner calls the handler, and only while its lease is live; an owner
  whose lease ended first gives up without calling. Another process
  that finds the operation Executing records Unknown only after the
  lease ended, and until then leaves the call to its owner. The write
  that moves the operation on from Executing releases the owner and
  the lease.
- A handler call in two steps: the call, with the lease end as its
  deadline, then its effect landing with its result. In between the
  clock may move and the other process may act. The handler may time
  out and be cancelled, and its process may crash while it runs.
- Two runtime processes, either of which may start or resume the run.
- A crash at any step of either process. It loses the process's
  memory, never the store.
- A model that may propose any call with any arguments, including a
  different arguments hash under a call id it used before.
- Middleware that may answer without calling the handler, or throw
  before it.
- Counters of handler calls and of landed effects per operation.

The order of one call: gate, then the approval if the tool needs a
person, then middleware, then one versioned write that records
Executing, uses up the approval and records the owner and its lease
end, then the handler call by the owner, then the recorded outcome. A
resumed call asks the gate and checks the approval again; after an
approval with changed arguments, it does so for the changed ones.

In the model a tool either needs a person or does not. A condition
on the approval (`requireApproval(onlyWhen = ...)`) and the answer a
turn keeps for it, and one that counts the turn's earlier calls, are
not modelled; tests cover them (`ConditionalApprovalTest`,
`CumulativeApprovalTest`, `CumulativeLimitCrashTest`).

Not modelled: the Kotlin implementation; retries inside Executing;
durable steps; events and streaming; paths that do not go through
the managed gate; a gate that changes its answer while a run waits;
more than one approval per operation; clocks that disagree; the
listing of approvals; the sweep's further condition that no process
holds the run, which only narrows when it may run. The owner
is recorded as the process; a process that restarts after a crash
holds no lease, since its memory is lost. The full list of
idealisations is at the top of the model.

## Bounds

| Bound | Value |
|---|---|
| Operations | 3: a write that needs approval, a write that needs none, a read |
| Arguments | 2 hashes per call; the gate refuses one of them for the plain write |
| Approvals | at most 1 per operation; 2 approvers, the rule accepts 1 |
| Edits | the approver of the write that needs approval may change its arguments to any of 3 hashes; the model never proposes the third, and the gate refuses it for that write |
| Sweep | may finish the run 1 tick after its last approval expired |
| Processes | 2 |
| Clock | 0 to 2; an approval lives 1 tick, the owner's lease 1 tick |
| Crashes | at most 1, at any step (2 in `ToolOperationLarge.cfg`) |
| Proposals | at most 3 from the model (4 in `ToolOperationLarge.cfg`); resumes are not bounded |
| Assumptions | A1 and A2 hold (below) |

Reachability checks, findings and the mutants use the bounds of
`ToolOperation.cfg`.

## Assumptions

Two assumptions about the handler are constants of the model, so that
no result depends on them silently. Both are `TRUE` in
`ToolOperation.cfg` and `ToolOperationLarge.cfg`; each finding sets
one of them `FALSE`.

| Id | Constant | Assumption |
|---|---|---|
| A1 | `TimeoutWithinLease` | The handler's timeout, counted from the call, ends before the owner's lease does on the store's clock, so a call still running when the lease ends has been cancelled. |
| A2 | `CancelStopsHandler` | A handler that is cancelled, at its timeout or because its process crashed, has no effect afterwards. |

P8 needs both (findings F2 and F3 below). For the runtime this means:
the deadline given to the handler is the earlier of its timeout and
the lease end, with room for any difference between the process's
clock and the store's (not modelled); and the tool's effect stops when
the handler is cancelled or its process dies. A tool that sends a
request to another system that may still act on it after the
cancellation does not meet A2. For such a tool P8 cannot hold under
this design, and Unknown has to be read as "the effect may still
land".

## Properties

| Id | Claim |
|---|---|
| P1 | A handler is called only by the owner, in the attempt that recorded Executing with these arguments and while its lease is live; for a write, only for arguments the gate allows and, when the tool needs a person, after an approval for them was used. |
| P2 | An approval authorises one operation once: never for other arguments, never twice, never after expiry, never decided by an approver the rule refuses. |
| P3 | A Confirmed write stays Confirmed and its handler is never called or lands again. |
| P4 | An Unknown operation is never retried, and a handler is never called more often than its operation was moved to Executing. |
| P5 | At most one process, at most once, moves an operation to Executing. |
| P6 | A middleware answer never stands for a handler run: Substituted means no call and no effect, Confirmed means an effect landed. |
| P7 | A stored result is handed back only to the same call with the same arguments. |
| P8 | No handler effect lands after the operation was recorded Unknown. |
| P9 | No call gets an answer before the gate ran for it: a handler call, a middleware answer and a recorded Substituted, Failed or Confirmed come only from a process whose attempt passed the gate for that call and those arguments. |
| P10 | An approval never authorises arguments other than the ones it recorded: a call that needs a person runs only with the arguments its approver approved, the requested ones or, for an editable call only, the ones the approver changed them to; and the requested arguments stay recorded. |
| P11 | The expiry sweep finishes a run only while no operation is Executing and every approval expired at least the grace period before, and after it no operation or approval changes and no handler is called. |
| Table | Every state change is an edge of the design's transition table. |

A stored result read on resume does not pass the gate again; P7 binds
it to the call and arguments it ran with, and P1 and P9 held for that
run.

## Results

TLC 1.8.0 with 6 workers; the full record is
`evidence/tool-operation.json`.

- **Base model:** no violation of P1 to P11, the table or the type
  invariant. 46,649,487 distinct states, depth 36, about 13 minutes
  (with another build running beside it). At the larger bounds:
  no violation, 460,410,797 distinct states, depth 38, 4 hours 13
  minutes with `TLC_HEAP=6g` (the machine paused for part of it). TLC estimates the chance that two
  distinct states shared a fingerprint, so that some states went
  unchecked, at 6.8E-5 for the base run and 0.0095 for the larger
  one (from the actual fingerprints). Before approval with changed
  arguments and the sweep were added, the base run had 23,459,365
  distinct states and the larger one 223,560,329.
- **Reachability:** TLC finds a behaviour to each of the twelve
  states, to the happy path (a write that needs a person is approved,
  runs once and is Confirmed) and to the hazard of P8 (the operation
  is recorded Unknown while its owner's handler call is still in
  flight), to a call whose approver changed its arguments that runs
  once with them and is Confirmed (12 states), to a changed call the
  gate refuses (7 states) and to the sweep finishing the run (7
  states), so the properties do not pass just because nothing
  happens.
- **Findings:** both reproduced; each drops one assumption and TLC
  reports a violation of P8.
- **Mutants:** 23 of 23 caught, each by its own target property; the
  control run of M03b finds no violation of P2 (66,211,891 distinct
  states, about 15 minutes).

| Mutant | Defect | Caught by |
|---|---|---|
| M01a | skip the gate when a cached result exists: a recorded Authorized verdict is reused | P1 |
| M01b | skip the gate when a cached result exists: a middleware cache answers before the gate | P9 |
| M02 | accept an approval for a different arguments hash | P2 |
| M03a | start a Failed operation again and accept a used approval again | P2 |
| M03b | start a Failed operation again, the Used check kept | P5 (P2 holds) |
| M04 | use an approval after expiry | P2 |
| M05 | write Executing after dispatch instead of before | P1 |
| M06 | retry an Unknown | P4 |
| M07 | let any approver decide | P2 |
| M08 | record Confirmed for a substituted answer | P6 |
| M09 | read a Confirmed result under another binding | P7 |
| M10 | reuse one operation id for two calls | P7 |
| M11 | drop the version check on store writes | P5 |
| M12 | start a resumed Confirmed write again | P3 |
| M13 | a process that is not the owner calls the handler | P1 |
| M14 | another process records Unknown while the owner's lease is live | P8 |
| M15 | the owner calls the handler after its lease ended | P1 |
| M16 | check an approval with changed arguments against the requested ones and run those | P10 |
| M17 | ask the gate about the requested arguments, not the changed ones | P1 |
| M18 | sweep as soon as the approvals expired, without the grace period | P11 |
| M19 | let an approver change the arguments of a call whose tool does not allow it | P10 |
| M20 | sweep a run while an operation is Executing | P11 |
| M21 | resume a run the sweep finished, and decide its approvals | P11 |

### M03: using an approval twice

The earlier M03 accepted an approval that was already used and changed
nothing else. It was equivalent to the base model: an approval is used
in the same write that moves its operation to Executing, which happens
at most once (P5), so a second use was never attempted, and the mutant
had exactly the base model's states. It is not counted as a missed
mutant; it is replaced by a pair that shows what the Used state
guards.

- M03a drops two guards together: only Authorized is startable (so an
  operation reaches Executing at most once), and the Used check. A
  Failed write that needs a person is started again and its approval
  authorises the second run. P2 catches it.
- M03b drops only the first guard. A plain write runs a second time,
  and P5 catches it. Its control run checks M03b against P2 and finds
  no violation: with the Used check in place the second start of the
  write that needs a person is refused. That run stops exploring once
  a plain write or a read reaches Executing a second time
  (constraint `M03b_PlainCallsStartAtMostOnce`), so that it ends; the
  write that needs a person is not bounded by the constraint.

So the Used state is redundant while an operation reaches Executing
at most once, and is the only guard of P2 once it can be started
again.

### Why the lease: the counterexample before it

Before the lease, a process that found an operation Executing
recorded Unknown at once. TLC found this counterexample, 9 states,
against the then design and the rule "no handler effect lands after
the operation was recorded Unknown":

1. Process p1 gets a plain write, records Proposed; the gate allows
   it and p1 records Authorized; middleware passes it on.
2. p1 records Executing.
3. Process p2 is handed the same call (a resume, or the model
   repeating it) and reads Executing.
4. p2 records Unknown. Its versioned write succeeds, because nothing
   was written since it read.
5. p1 calls the handler. The effect happens after the store already
   says Unknown.

p1's outcome write then failed on the version and its real outcome
was dropped. A person who acted on that Unknown before step 5 saw no
effect yet and could redo the action by hand; step 5 then made it
happen twice. The version separates two writers that race from the
same read; it cannot tell a resumer whether the process that wrote
Executing is still alive. The owner lease was added to the design
because of this trace, and the rule became P8. Mutant M14 lets another
process record Unknown while the lease is live, as before the lease,
and P8 catches it in 10 states: p1 calls the handler, p2 records
Unknown at once, and the effect lands. With Unknown before the call,
as in the trace above, p1 does not call in M14: the Unknown write
released the lease, so p1's owner check at the call fails.

### Findings: what P8 depends on

`run.sh findings` checks the design with one assumption dropped. Both
are counterexamples to P8, so P8 cannot hold without A1 and A2.

**F2, without A1** (`findings/F2_HandlerOutlivesLease.tla`), 11
states: p1 records Executing for a plain write, with the lease ending
at tick 1, and calls the handler at tick 0. The handler is slow. The
clock reaches 1 while the call is still running, so the lease has
ended. p2, handed the same call, reads Executing and records Unknown,
as the design allows after the lease end. Then the handler's effect
lands.

**F3, without A2** (`findings/F3_CancelDoesNotStopHandler.tla`), 10
states: p1 calls the handler for a plain write, the handler times out
and is cancelled, and p1 records Unknown. The cancelled call's effect
lands afterwards. The lease plays no part: the owner's own Unknown is
already wrong when cancelling does not stop the effect.

## Durable steps under a run lease

`tla/DurableStep.tla` models the durable steps of one run while
workers take turns holding its run lease: acquire, renewal, release
and expiry of the lease; the start of a step with the lease's number
(epoch), the check of the lease before the block is entered, and the
recorded outcome; replay of a recorded outcome, compared by binding
first; and an operator who reconciles a started step under a fresh
lease. Workers crash at any step and lose their memory and their
lease, never the store. One clock, the store's, only moves forward.
The full list of idealisations is at the top of the model; among
them, external effects are not state: an entered block may cause its
effect at any later time, also after its worker crashed or lost the
lease, so the properties count entries into a block, which the
runtime controls, and never effects. The worker's local watchdog,
clocks that disagree, the reservation of a run id, the approval lease
of `callAfterApproval` and progress (liveness) are not modelled.

| Bound | `DurableStep.cfg` | `DurableStepLarge.cfg` |
|---|---|---|
| Workers | 2 | 3 |
| Steps | 1 | 2 |
| Bindings per step | 2 | 2 |
| Lease life (ticks) | 2 | 2 |
| Clock | 0 to 4 | 0 to 6 |
| Lease epochs | at most 2 | at most 3 |
| Crashes | at most 1 | at most 2 |
| Run versions (writes) | at most 4 | at most 8 |

| Id | Claim |
|---|---|
| D1 | At most one worker holds a live lease, and a lease that ended, by expiry, release or replacement, is never live again. |
| D2 | Every accepted write was made under the lease the store's lease row holds, while it was live. |
| D3 | A step's block is entered at most once, whatever crashes and takeovers happen. |
| D4 | A Completed or Failed step never changes again. |
| D5 | A recorded outcome is handed only to a call with the binding it was recorded for. |
| D6 | A started step is reconciled only after the lease that started it ended. |
| D7 | Every accepted write compared the run version the writer read, and the version only grows. |

The model has no retry inside a step: it describes a step with the
default `retry = ToolRetryPolicy.Never`. A step declared with
`ToolRetryPolicy.Transient` may enter its block again within its one
recorded start, on the author's word that the block is safe to repeat,
so D3 does not describe such a step; tests cover that path
(`DurableStepRetryTest`), the model does not.

Results, TLC 1.8.0 with 6 workers; the full record is
`evidence/durable-step.json`:

- **Base model:** no violation of D1 to D7 or the type invariant;
  53,437 distinct states, depth 17, about 1 second. At the larger
  bounds: no violation, 145,643,461 distinct states, depth 27, 24
  minutes with `TLC_HEAP=6g`. TLC estimates the chance that two
  distinct states shared a fingerprint at 7.7E-11 for the base run and
  6.8E-4 for the larger one (from the actual fingerprints).
- **Reachability:** TLC finds a behaviour to a takeover before a step
  started, a crash after the block was entered, a reconciliation, a
  rejected write of an ended lease, a replay, and to a step Started,
  Completed and Failed. The length of the trace it reports for one
  varies from run to run and with the number of workers; the evidence
  file holds the lengths of the recorded run.
- **Mutants:** 9 of 9 caught, each by its own target property.

| Mutant | Defect | Caught by |
|---|---|---|
| DM1 | acquire ignores a live lease, so two workers hold the run at once | D1 |
| DM2 | the start records no epoch, so a step reads as started by an earlier lease | D6 |
| DM3 | a renewal at the lease end extends it, although equality expires | D1 |
| DM4 | a step an earlier lease left Started is started and entered again | D3 |
| DM5 | reconciliation also overwrites a Completed or Failed step | D4 |
| DM6 | a recorded outcome is replayed whatever binding the call has | D5 |
| DM7 | an operator reconciles without a fresh lease, while the starting lease may be live | D6 |
| DM8 | store writes do not compare the run version the worker read | D7 |
| DM9 | a block's outcome is recorded without checking that its lease is still live | D2 |

## A child run under two leases

`tla/ChildRun.tla` models one call of a child agent: a root run links
itself to a child run, creates it, and the child asks its model, waits
for a person before each of its writes, enters the writes and finishes
with a receipt, whose text the root saves as the call's result.
Workers take the root's lease and then the child's, crash at any step,
lose a lease, and take over from each other. Before the child asks its
model, starts a write or saves its state, the worker checks that it
still holds the root's lease; the check and the write are two steps,
because they concern two runs. A person decides a child's approval
through the alias the root shows. The full list of idealisations is
at the top of the model. Among them: every store write is made by the
holder of its run's lease, so the compare-and-set on the run version,
which the durable step model has, is left out; one level of
delegation; an approval never expires and is never rejected; and
external effects are not state, so the properties count entries into a
write's handler and never effects. Progress (liveness) is not
modelled.

| Bound | `ChildRun.cfg` | `ChildRunLarge.cfg` |
|---|---|---|
| Workers | 2 | 3 |
| Child ids | 2: the derived one, and one a mutant may name | 2 |
| Writes of the child | 2, each needing a person | 2 |
| Answers of the child | 2 | 2 |
| Lease life (ticks) | 2 | 2 |
| Clock | 0 to 3 | 0 to 4 |
| Lease epochs of each run | at most 4 | at most 5 |
| Crashes | at most 1 | at most 2 |
| Model attempts of the child | at most 4 | at most 5 |

| Id | Claim |
|---|---|
| C1 | A delegation never has more than one child run, whatever crashes and takeovers happen. |
| C2 | A worker whose lease of the root ended makes at most the one guarded child write it had already checked. |
| C3 | A child's write is entered at most once, whatever crashes and takeovers happen. |
| C4 | The link to the child never names another run once it is saved. |
| C5 | The root's result of the call is the receipt of its finished child. |
| C6 | No attempt a child sent is ever given back: the child counts every one, and the root what the child counted. |
| C7 | A child's write starts only under the approval that was requested for it and decided through the root. |

C2 is weaker than D2 of the durable step model on purpose. The root's
lease and the child's write are in two rows, and the design does not
read one while it writes the other, so a write already checked may
land after the root's lease ended (the witness LateWrite, 8 states).
That write is still made under the child's own live lease, so C3
holds, and the next one is refused.

Results, TLC 1.8.0 with 6 workers; the full record is
`evidence/child-run.json`:

- **Base model:** no violation of C1 to C7 or the type invariant;
  219,434 distinct states, depth 55, about 3 seconds. At the larger
  bounds: no violation, 5,305,845 distinct states, depth 63, about 41
  seconds.
- **Reachability:** TLC finds a behaviour to the whole delegation (43
  states), to a delegation that finishes after a crash inside the
  child (48) and after a crash between the receipt and the root's
  result (47), to a worker that lost the root's lease while it held
  the child's (7), to a checked write that lands after it (8), and to
  a write a crash left started (19).
- **Mutants:** 7 of 7 caught, each by its own target property.

| Mutant | Defect | Caught by |
|---|---|---|
| CM1 | a resumed root links its call to a child id of its own making | C4 |
| CM2 | the child writes without checking the lease of the root above it | C2 |
| CM3 | the root saves the call's result before its child finished with a receipt | C5 |
| CM4 | a child resumed after a crash counts its model attempts from zero | C6 |
| CM5 | a write starts under an approval decided for another write of the child | C7 |
| CM6 | a write a crash left started is started and entered again | C3 |
| CM7 | a resumed root that did not record its child as created links the call to a new one | C1 |

## How to run

Needs Docker and curl. From the repository root:

    verification/run.sh            # everything, about 4 to 5 hours; writes evidence/tool-operation.json
    verification/run.sh base       # the model against every property, about 13 minutes
    verification/run.sh large      # the same at the larger bounds, about 4 hours with TLC_HEAP=6g
    verification/run.sh reach      # each state and each witness (happy path, hazard of P8, edit, sweep) is reachable
    verification/run.sh findings   # each finding still reproduces
    verification/run.sh mutants    # every mutant is caught by its target; control runs find nothing
    verification/run.sh evidence   # rewrite the evidence file from the last run's logs

The durable step suite takes the suite name first and the same
commands after it; `run.sh durable` runs all of them, about 25
minutes with `TLC_HEAP=6g`, and writes `evidence/durable-step.json`:

    verification/run.sh durable base
    verification/run.sh durable large
    verification/run.sh durable reach
    verification/run.sh durable mutants
    verification/run.sh durable evidence

So does the child run suite, which takes about 2 minutes and writes
`evidence/child-run.json`:

    verification/run.sh child

`./gradlew correctnessReport`, part of `preflight`, reads the three
evidence files and `suites.json` and writes
`build/reports/correctness.md`: it fails when a property, witness or
mutant the manifest lists is missing, failed or not caught, when the
model changed since the evidence was written, or when an input's
SHA-256 no longer matches the one the evidence recorded.

TLC runs with 6 worker threads, the most `run.sh` allows
(`TLC_WORKERS` may lower it). `TLC_HEAP=6g` gives TLC a 6 GB heap,
half of it for fingerprints, so that the larger run spills less to
disk; the evidence file records the heap of each run. `run.sh` downloads `tla2tools.jar` from
the TLA+ v1.8.0 release into `tools/` (not committed) and checks its
SHA-256,
`b6cd3c359d6b9f5ee8af6699fb8e0e87606cbbff644954fbe79fd8f4b68da6f7`.
It prints PASS only if the base model has no violation at both bounds,
every state and every witness above is reached, both
findings reproduce, every mutant is caught by its target and the
control run finds no violation. After the jar is in place, the base
check alone is:

    docker run --rm -v "$PWD/verification":/v -w /v/tla eclipse-temurin:21-jdk \
      java -cp /v/tools/tla2tools.jar tlc2.TLC -workers 6 -config ToolOperation.cfg ToolOperation.tla
