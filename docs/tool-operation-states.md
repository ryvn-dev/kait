# Tool call states

Every tool call the runtime manages, from the agent loop (`invoke`,
`stream`, and the experimental `start`, `resume` and `streamTurn`), a
run scope's tool port or `callAfterApproval`, moves through one internal transition
table in `kait-core` (`ToolOperation.kt`). The table is not API: tool
results and `ToolFinished` events keep reporting the stable
`ToolCallOutcome`. Denied, Rejected and Expired report `Rejected`,
Confirmed reports `Completed`, Failed, Unknown and Cancelled report
themselves, and Substituted, a `wrapToolCall` middleware that answered
without calling its handler, reports the middleware's own outcome.

The diagram is generated from the table; `ToolOperationTransitionTest`
fails when it is stale and prints the current one.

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

A move marked `*` breaks the order every other move keeps, that a call
ends Failed or Unknown only after Executing and Denied only before it.
They are what the runtime does today: a write cancelled while its
approval is read or its start is recorded ends Unknown, though its
handler did not run, and one cancelled before that ends Cancelled; a call
that throws before its handler runs,
such as a write refused with KAIT-E218 or an error thrown by a
restriction, ends Failed, unless the store may have recorded its start:
then it ends Unknown; and a handler that throws `ToolDeniedException`, or a retry
that the tool's allow check or a `restrictTools` restriction denies
when it is admitted again, ends Denied, reported as `Rejected`.

An approval call (`callAfterApproval`) records that it is executing,
the one store write that uses its approval, where the handler is
called, after every `wrapToolCall` middleware. A call that ends before
that point, Substituted, Failed from Authorized, or Expired because the
approval expired while middleware ran, started no step, so the
approval stays usable and the next call can still run the tool. A write
whose start the store may have recorded does not end Failed from
Authorized, although its handler did not run: when the store fails in
that one write, when it took the start and then refuses the run's
status, or when the lease the write recorded has already ended
by the time it returns, the call moves from Authorized to Unknown, and
a step the store did record as started is an unknown outcome for every
later call until it is reconciled (`StoreChangeOnceTest`,
`SettlementProductTest`).
A call whose start, approval request or first record the store refuses
because another worker moved the run on (`StaleVersion` or
`RunFinished`) reaches no end here: it stays Proposed, AwaitingApproval
or Authorized, nobody is told of an end, and the exception (KAIT-E126)
goes to the caller. That worker's call is the one that ends
(`StoreChangeOnceTest`, `SettlementProductTest`, `KilledWorkerTest`).
A handler still running when that lease ends is cancelled there, retries
included, and the call moves from Executing to Unknown, the move a
cancelled write already takes, whatever the handler then returns or
throws; the step stays started, an unknown outcome for every later
call. A write makes the same move when a `wrapToolCall` middleware
returned or threw while the handler was still running, and its retry
policy then starts no further attempt. A handler that had not started by then
never starts. When the start of its step was being recorded at that
moment, the step is ended as failed, since the tool did not run, and the
turn can finish. When the step was already recorded as started and the
start of the first attempt was being recorded, the write moves from
Executing to Unknown and its step stays started, although the tool did
not run (`LeftBehindWriteTest`). An approved read whose middleware throws
after the read ran moves from Executing to Failed, and its step is ended
as failed, so the next call reads that instead of running it again
(`ApprovalCallTest`).

In the agent loop, a call to a tool declared with `requireApproval`
takes the same path in a turn of `start`, `resume` or `streamTurn`
(one its `onlyWhen` needed no person for takes the path of a write
without an approval): it
is AwaitingApproval once the gate let it through, and stays there while
the turn is paused; on resume it is Authorized and starts once, ends
Rejected when the approval was denied, with the rejection's message as
its result, or when its binding changed after an earlier write of the
step ran, ends Expired when the approval expired before it was used,
and a call whose step was recorded is read back as Confirmed, Failed
or Rejected. Every approval of a step is settled before the first
write of the step runs, and once one has run the step never pauses
again, so a turn pauses before any write of the step reaches its
handler and a paused step has no call in Executing. `invoke` and
`stream` refuse such a step before any of its calls is Proposed
(KAIT-E135), and a run scope's tool port ends the call Failed from
Proposed with the same code.
