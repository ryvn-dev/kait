# Tool call states

> Kait 0.4.0-alpha.2. All pages: https://ryvn-dev.github.io/kait/llms.txt

Every tool call the runtime manages moves through one internal transition table in `kait-core` (`ToolOperation.kt`). The
runtime manages the calls of the agent loop (`invoke`, `stream`, and the experimental `start`, `resume` and
`streamTurn`), of a run scope's tool port and of `callAfterApproval`.

## At a glance

| Part | What it covers |
|---|---|
| [What each state reports](#what-each-state-reports) | The `ToolCallOutcome` of each state |
| [The diagram](#the-diagram) | Every state and every move |
| [Moves that break the order](#moves-that-break-the-order) | The moves marked `*` |
| [A call of `callAfterApproval`](#a-call-of-callafterapproval) | When an approval is used, and when it stays usable |
| [A start the store may have recorded](#a-start-the-store-may-have-recorded) | Why such a write ends Unknown |
| [A run another worker moved on](#a-run-another-worker-moved-on) | Which worker's call ends |
| [A handler that is still running](#a-handler-that-is-still-running) | When its lease ends, or a middleware returned |
| [An approval in a turn](#an-approval-in-a-turn) | The pause, and what happens on resume |

## What each state reports

The table is not API. Tool results and `ToolFinished` events keep reporting the stable `ToolCallOutcome`:

- Denied, Rejected and Expired report `Rejected`.
- Confirmed reports `Completed`.
- Failed, Unknown and Cancelled report themselves.
- Substituted, a `wrapToolCall` middleware that answered without calling its handler, reports the middleware's own
  outcome.

## The diagram

The diagram is generated from the table. `ToolOperationTransitionTest` fails when it is stale and prints the current one.

```mermaid
stateDiagram-v2
    [*] --> Proposed
    Proposed --> Denied: Refused
    Proposed --> Denied: GateDenied
    Proposed --> Authorized: GateAllowed
    Proposed --> AwaitingApproval: ApprovalNeeded
    Proposed --> Cancelled: EndedCancelled
    Proposed --> Failed: EndedFailed *
    Proposed --> Unknown: EndedUnknown *
    AwaitingApproval --> Authorized: ApprovalGranted
    AwaitingApproval --> Authorized: ApprovalEdited
    AwaitingApproval --> Rejected: ApprovalDenied
    AwaitingApproval --> Expired: ApprovalExpired
    AwaitingApproval --> Confirmed: ReplayedCompleted
    AwaitingApproval --> Failed: ReplayedFailed
    AwaitingApproval --> Rejected: ReplayedRejected
    AwaitingApproval --> Substituted: AnsweredWithoutHandler
    AwaitingApproval --> Cancelled: EndedCancelled
    AwaitingApproval --> Failed: EndedFailed *
    AwaitingApproval --> Unknown: EndedUnknown *
    Authorized --> Executing: HandlerCalled
    Authorized --> Substituted: AnsweredWithoutHandler
    Authorized --> Expired: ApprovalExpired
    Authorized --> Denied: EndedRejected
    Authorized --> Cancelled: EndedCancelled
    Authorized --> Failed: EndedFailed *
    Authorized --> Unknown: EndedUnknown *
    Executing --> Substituted: AnsweredWithoutHandler
    Executing --> Confirmed: EndedCompleted
    Executing --> Failed: EndedFailed
    Executing --> Unknown: EndedUnknown
    Executing --> Cancelled: EndedCancelled
    Executing --> Denied: EndedRejected *
    Denied --> [*]
    Rejected --> [*]
    Expired --> [*]
    Substituted --> [*]
    Confirmed --> [*]
    Failed --> [*]
    Unknown --> [*]
    Cancelled --> [*]
```

## Moves that break the order

Every unmarked move keeps one order: a call ends Failed or Unknown only after Executing, and Denied only before it. A
move marked `*` breaks that order. These moves are what the runtime does today:

- A write cancelled while its approval is read or its start is recorded ends Unknown, though its handler did not run. One
  cancelled before that ends Cancelled.
- A call that throws before its handler runs, such as a write refused with KAIT-E218 or an error thrown by a restriction,
  ends Failed. If the store may have recorded its start, it ends Unknown instead.
- A handler that throws `ToolDeniedException` ends Denied, reported as `Rejected`. So does a retry that the tool's allow
  check or a `restrictTools` restriction denies when it is admitted again.

## A call of `callAfterApproval`

An approval call (`callAfterApproval`) records that it is executing where the handler is called, after every
`wrapToolCall` middleware. That record is the one store write that uses its approval. A call that ends before that point
started no step, so the approval stays usable and the next call can still run the tool. Such a call is Substituted,
Failed from Authorized, or Expired because the approval expired while middleware ran.

### An approved read whose middleware throws

An approved read whose middleware throws after the read ran moves from Executing to Failed. Its step is ended as failed,
so the next call reads that instead of running it again (`ApprovalCallTest`).

## A start the store may have recorded

A write whose start the store may have recorded does not end Failed from Authorized, although its handler did not run.
The call moves from Authorized to Unknown in these cases:

- The store fails in that one write.
- The lease the write recorded has already ended by the time it returns.

A run's status that changes is saved before the start. When the store refuses it, the call does not start: no step is
recorded and nobody is told of an end (`SettlementProductTest`).

A step the store did record as started is then an unknown outcome for every later call until it is reconciled
(`StoreChangeOnceTest`, `SettlementProductTest`).

## A run another worker moved on

The store refuses a call's start, approval request or first record when another worker moved the run on (`StaleVersion`
or `RunFinished`). That call reaches no end here: it stays Proposed, AwaitingApproval or Authorized, nobody is told of
an end, and the exception (KAIT-E126) goes to the caller. The other worker's call is the one that ends
(`StoreChangeOnceTest`, `SettlementProductTest`, `KilledWorkerTest`).

## A handler that is still running

### Its lease ends

A handler still running when that lease ends is cancelled there, retries included. The call moves from Executing to
Unknown, the move a cancelled write already takes, whatever the handler then returns or throws. The step stays started,
an unknown outcome for every later call.

### A middleware returned before it

A write makes the same move when a `wrapToolCall` middleware returned or threw while the handler was still running, and
its retry policy then starts no further attempt. A handler that had not started by then never starts. What happens to its
step depends on what was being recorded at that moment (`LeftBehindWriteTest`):

- If it was the start of the step, the step is ended as failed, because the tool did not run, and the turn can finish.
- If the step was already recorded as started and it was the start of the first attempt, the write moves from Executing to
  Unknown and its step stays started, although the tool did not run.

## An approval in a turn

In the agent loop, a call to a tool declared with `requireApproval` takes the same path in a turn of `start`, `resume`
or `streamTurn`. A call its `onlyWhen` needed no person for takes the path of a write without an approval.

### The pause and the resume

A call that needs an approval is AwaitingApproval once the gate let it through, and stays there while the turn is
paused. On resume:

- It is Authorized and starts once.
- It ends Rejected when the approval was denied, with the rejection's message as its result, or when its binding changed
  after an earlier write of the step ran.
- It ends Expired when the approval expired before it was used.
- A call whose step was recorded is read back as Confirmed, Failed or Rejected.

Every approval of a step is settled before the first write of the step runs, and once one has run the step never pauses
again. A turn therefore pauses before any write of the step reaches its handler, and a paused step has no call in
Executing.

### `invoke`, `stream` and a run scope

`invoke` and `stream` refuse such a step before any of its calls is Proposed (KAIT-E135). A run scope's tool port ends
the call Failed from Proposed with the same code.
