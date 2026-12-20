# Verification

A TLA+ model of one managed tool operation with human approval, as
designed for Kait 0.2, checked with the TLC model checker.

Evidence label for everything in this folder:

> Model-checked within the stated bounds, against a model of the
> design; not yet tied to the implementation.

The Kotlin code is not proved. No conformance run exists yet: no
trace of the implementation has been replayed into the model. The
model describes the 0.2 target design, not the code on `main`. TLC
is not a build dependency.

## What is modelled

`tla/ToolOperation.tla`:

- An operation's twelve states: Proposed, Denied, AwaitingApproval,
  Rejected, Expired, Authorized, Substituted, Executing, Confirmed,
  Failed, Unknown, Cancelled.
- Approvals (Pending, Approved, Denied, Expired, Used), bound to the
  operation, the arguments hash and the approver rule, expiring on
  the store's clock, which only moves forward.
- A versioned store with compare-and-set. The version number is
  modelled as "has anything been written since this process read":
  that gives the same compare-and-set outcomes.
- Two runtime processes, either of which may start or resume the run.
- A crash at any step of either process. It loses the process's
  memory, never the store.
- A model that may propose any call with any arguments, including a
  different arguments hash under a call id it used before.
- Middleware that may answer without calling the handler, or throw
  before it.
- A counter of handler runs per operation.

The order of one call: gate, then the approval if the tool needs a
person, then middleware, then one versioned write that records
Executing and uses up the approval, then the handler, then the
recorded outcome. A resumed call asks the gate and checks the
approval again.

Not modelled: the Kotlin implementation; retries inside Executing;
durable steps; events and streaming; paths that do not go through
the managed gate; a gate that changes its answer while a run waits;
more than one approval per operation; clocks that disagree. The full
list of idealisations is at the top of the model.

## Bounds

| Bound | Value |
|---|---|
| Operations | 3: a write that needs approval, a write that needs none, a read |
| Arguments | 2 hashes per call; the gate refuses one of them for the plain write |
| Approvals | at most 1 per operation; 2 approvers, the rule accepts 1 |
| Processes | 2 |
| Clock | 0 to 2; an approval lives 1 tick |
| Crashes | at most 1, at any step (2 in `ToolOperationLarge.cfg`) |
| Proposals | at most 3 from the model (4 in `ToolOperationLarge.cfg`); resumes are not bounded |

Reachability checks, findings, the proposal and the mutants use the
bounds of `ToolOperation.cfg`.

## Properties

| Id | Claim |
|---|---|
| P1 | The handler of a write runs only for arguments the gate allows, after Executing was recorded with them and, when the tool needs a person, after an approval for them was used. |
| P2 | An approval authorises one operation once: never for other arguments, never twice, never after expiry, never decided by an approver the rule refuses. |
| P3 | A Confirmed write stays Confirmed and its handler never runs again. |
| P4 | An Unknown operation is never retried. |
| P5 | At most one process, at most once, moves an operation to Executing. |
| P6 | A middleware answer never stands for a handler run. |
| P7 | A stored result is handed back only to the same call with the same arguments. |
| Table | Every state change is an edge of the design's transition table. |

## Results

TLC 1.8.0 on 12 cores; the full record is
`evidence/tool-operation.json`.

- **Base model:** no violation of P1 to P7, the table or the type
  invariant. 5,552,418 distinct states, depth 33, about 1 minute.
  At the larger bounds: no violation, 42,024,942 distinct states,
  depth 35, about 10 minutes.
- **Reachability:** TLC finds a behaviour to each of the twelve
  states and to the happy path (a write that needs a person is
  approved, runs once and is Confirmed), so the properties do not
  pass just because nothing happens.
- **Mutants:** 12 of 13 caught, each by its own target property.

| Mutant | Defect | Caught by |
|---|---|---|
| M01a | skip the gate when a cached result exists: a recorded Authorized verdict is reused | P1 |
| M01b | skip the gate when a cached result exists: a middleware cache answers before the gate | Table only |
| M02 | accept an approval for a different arguments hash | P2 |
| M03 | use an approval twice | **missed** |
| M04 | use an approval after expiry | P2 |
| M05 | write Executing after dispatch instead of before | P1 |
| M06 | retry an Unknown | P4 |
| M07 | let any approver decide | P2 |
| M08 | record Confirmed for a substituted answer | P6 |
| M09 | read a Confirmed result under another binding | P7 |
| M10 | reuse one operation id for two calls | P7 |
| M11 | drop the version check on store writes | P5 |
| M12 | start a resumed Confirmed write again | P3 |

M03 is missed because it changes nothing in this design. An approval
is bound to one operation and is used in the same write that moves
that operation to Executing, which happens at most once (P5). A
second use would need a second Executing, which no behaviour reaches,
so the mutant has exactly the base model's 5,552,418 states. The
Used state guards what the single Executing already guarantees. It
becomes the only guard if an operation can ever be started again, or
if one approval can cover several operations.

M01b is caught only by the transition table. A cached answer given
before the gate has no effect, so P1 to P7 all hold with it (checked:
6,594,354 states, no violation). None of P1 to P7 says that a call
gets no answer without passing the gate.

### Finding F1: Unknown recorded while the owner is alive

`run.sh findings` reproduces a counterexample against the design
itself, for the stricter rule F1: "no handler effect lands after the
operation was recorded Unknown". The trace, 9 states:

1. Process p1 gets a plain write, records Proposed; the gate allows
   it and p1 records Authorized; middleware passes it on.
2. p1 records Executing.
3. Process p2 is handed the same call (a resume, or the model
   repeating it) and reads Executing.
4. p2 records Unknown. Its versioned write succeeds, because nothing
   was written since it read.
5. p1 calls the handler. The effect happens after the store already
   says Unknown.

p1's outcome write then fails on the version and its real outcome is
dropped. A person who acts on that Unknown before step 5 sees no
effect yet and may redo the action by hand; step 5 then makes it
happen twice. The approval plays no part, so an approved write fares
the same. P1 to P7 as stated still hold on this trace: the call was
authorised and Executing was recorded before the handler, and nothing
was retried. The version separates two writers that race from the
same read. It cannot tell a resumer whether the process that wrote
Executing is still alive.

**Proposed change, not the design** (`tla/proposals/OwnerLease.tla`):
the Executing write also records a lease that ends on the store's
clock. Only the process that wrote Executing calls the handler, and
only while its lease is live. Another process records Unknown only
after the lease ended. In the runtime the lease must outlast the
tool timeout. With this change, F1, P1 to P7 and the table hold
within the same bounds (16,561,994 states, about 3 minutes), and the
happy path is still reached.

`run.sh` prints FAIL while M03 is missed; the miss is reported, not
hidden.

## How to run

Needs Docker and curl. From the repository root:

    verification/run.sh            # everything, about 16 minutes; writes evidence/tool-operation.json
    verification/run.sh base       # the model against every property
    verification/run.sh large      # the same at the larger bounds
    verification/run.sh reach      # each state and the happy path is reachable
    verification/run.sh findings   # known counterexamples and proposals
    verification/run.sh mutants    # every mutant must be caught by its target
    verification/run.sh evidence   # rewrite the evidence file from the last run's logs

`run.sh` downloads `tla2tools.jar` from the TLA+ v1.8.0 release
into `tools/` (not committed) and checks its SHA-256,
`b6cd3c359d6b9f5ee8af6699fb8e0e87606cbbff644954fbe79fd8f4b68da6f7`.
It prints PASS only if the base model has no violation at both
bounds, every state and the happy path are reached, and every mutant
is caught. After
the jar is in place, the base check alone is:

    docker run --rm -v "$PWD/verification":/v -w /v/tla eclipse-temurin:21-jdk \
      java -cp /v/tools/tla2tools.jar tlc2.TLC -config ToolOperation.cfg ToolOperation.tla
